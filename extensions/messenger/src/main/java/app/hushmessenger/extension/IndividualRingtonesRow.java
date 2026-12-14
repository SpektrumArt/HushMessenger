package app.hushmessenger.extension;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Settings rows for recognized one-to-one callers. */
final class IndividualRingtonesRow {
    private static final String[] AUDIO_TYPES = {"audio/mpeg", "audio/ogg", "application/ogg", "audio/wav", "audio/*"};
    private static final ExecutorService COPIES = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "HushCallToneCopy");
        thread.setDaemon(true);
        return thread;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final SettingsActivity page;
    private LinearLayout list;
    private long pickingCaller;
    private long pendingPermissionCaller;
    private Ringtone preview;
    private Runnable stopPreview;

    IndividualRingtonesRow(SettingsActivity page) { this.page = page; }

    void addTo(LinearLayout content) {
        list = page.ui.column();
        list.setTag("individual_ringtones_list");
        page.ui.add(content, list, 0);
        page.ui.add(content, page.ui.text(page.text.get("individual_ringtones_help", IndividualRingtones.MAX_MEGABYTES),
            13, page.ui.muted, false), 8);
        fill(null);
    }

    void fill(String focusTag) {
        if (list == null) return;
        list.removeAllViews();
        List<String[]> recent = IndividualRingtones.recent();
        if (recent.isEmpty()) {
            page.ui.add(list, page.ui.text(page.text.get("individual_ringtones_empty"), 13, page.ui.muted, false), 8);
            return;
        }
        for (String[] contact : recent) addContact(contact);
        if (focusTag != null) {
            View used = list.findViewWithTag(focusTag);
            if (used != null && used.isEnabled())
                used.post(() -> used.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null));
        }
    }

    private void addContact(String[] contact) {
        long caller;
        try { caller = Long.parseLong(contact[0]); }
        catch (NumberFormatException invalid) { return; }
        Uri sound = IndividualRingtones.assignment(Settings.preferences, caller);
        boolean assigned = sound != null;
        LinearLayout row = page.ui.column();
        row.setTag("individual_ringtone_row_" + caller);
        TextView title = page.ui.text(contact[1] + " · " + page.text.get(assigned
            ? "individual_ringtones_assigned" : "individual_ringtones_messenger"), 15, page.ui.text, false);
        row.addView(title, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout buttons = page.ui.row();
        if (page.ui.largeText) buttons.setOrientation(LinearLayout.VERTICAL);
        addButton(buttons, button("individual_ringtones_choose", "individual_ringtones_choose_" + caller,
            contact[1], () -> choose(caller)));
        if (assigned) {
            addButton(buttons, button("individual_ringtones_preview", "individual_ringtones_preview_" + caller,
                contact[1], () -> play(sound)));
            addButton(buttons, button("individual_ringtones_reset", "individual_ringtones_reset_" + caller,
                contact[1], () -> reset(caller)));
        }
        page.ui.add(row, buttons, 4);
        page.ui.add(list, row, 8);
    }

    private Button button(String textKey, String tag, String name, Runnable action) {
        Button button = page.ui.button(page.text.get(textKey));
        button.setTag(tag);
        button.setContentDescription(page.text.get(textKey) + ", " + name);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void addButton(LinearLayout row, Button button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        if (row.getChildCount() > 0) {
            if (page.ui.largeText) params.topMargin = page.ui.dp(8);
            else params.setMarginStart(page.ui.dp(8));
        }
        row.addView(button, params);
    }

    private void choose(long caller) {
        String[] options = {page.text.get("individual_ringtones_system"), page.text.get("individual_ringtones_file")};
        new AlertDialog.Builder(page).setTitle(page.text.get("individual_ringtones_choose_title"))
            .setItems(options, (dialog, which) -> {
                if (which == 0) pickSystem(caller);
                else requestFile(caller);
            }).show();
    }

    private void pickSystem(long caller) {
        pickingCaller = caller;
        Intent pick = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, page.text.get("individual_ringtones_choose_title"))
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false);
        Uri current = IndividualRingtones.assignment(Settings.preferences, caller);
        if (current == null) current = RingtoneManager.getActualDefaultRingtoneUri(page, RingtoneManager.TYPE_RINGTONE);
        if (current == null) current = android.provider.Settings.System.DEFAULT_RINGTONE_URI;
        pick.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, current);
        try { page.startActivityForResult(pick, SettingsActivity.PICK_CONTACT_RINGTONE); }
        catch (RuntimeException error) { page.feedback(page.text.get("individual_ringtones_picker_failed"), Toast.LENGTH_LONG); }
    }

    private void requestFile(long caller) {
        if (Build.VERSION.SDK_INT <= 28 && page.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            pendingPermissionCaller = caller;
            page.requestPermissions(new String[] {android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, SettingsActivity.WRITE_CONTACT_AUDIO);
            return;
        }
        pickFile(caller);
    }

    void permissionResult(int request, String[] permissions, int[] results) {
        if (request != SettingsActivity.WRITE_CONTACT_AUDIO) return;
        long caller = pendingPermissionCaller;
        pendingPermissionCaller = 0;
        if (results != null && results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) pickFile(caller);
        else page.feedback(page.text.get("individual_ringtones_permission_denied"), Toast.LENGTH_LONG);
    }

    private void pickFile(long caller) {
        pickingCaller = caller;
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, AUDIO_TYPES)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { page.startActivityForResult(pick, SettingsActivity.PICK_CONTACT_AUDIO); }
        catch (RuntimeException error) { page.feedback(page.text.get("individual_ringtones_picker_failed"), Toast.LENGTH_LONG); }
    }

    void ringtoneResult(int result, Intent data) {
        long caller = pickingCaller;
        pickingCaller = 0;
        if (result != android.app.Activity.RESULT_OK || data == null || caller <= 0) return;
        Uri picked = data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
        if (picked == null) picked = android.provider.Settings.System.DEFAULT_RINGTONE_URI;
        if (IndividualRingtones.assign(page, caller, picked, false)) {
            fill("individual_ringtone_choose_" + caller);
            page.feedback(page.text.get("individual_ringtones_saved"), Toast.LENGTH_SHORT);
        } else page.feedback(page.text.get("individual_ringtones_not_saved"), Toast.LENGTH_LONG);
    }

    void fileResult(int result, Intent data) {
        long caller = pickingCaller;
        pickingCaller = 0;
        if (result != android.app.Activity.RESULT_OK || data == null || data.getData() == null || caller <= 0) return;
        Uri source = data.getData();
        WeakReference<IndividualRingtonesRow> row = new WeakReference<>(this);
        android.content.Context app = page.getApplicationContext();
        COPIES.execute(() -> {
            Uri copied = null;
            String failure = null;
            try { copied = IndividualRingtones.importAudio(app, source); }
            catch (IOException error) { failure = error.getMessage(); }
            catch (RuntimeException error) { failure = "unreadable"; }
            Uri resultUri = copied;
            String resultFailure = failure;
            MAIN.post(() -> {
                IndividualRingtonesRow current = row.get();
                if (current == null || !current.page.started || current.page.isFinishing() || current.page.isDestroyed()) {
                    if (resultUri != null) IndividualRingtones.deleteImported(app, resultUri);
                    return;
                }
                current.copyReady(caller, resultUri, resultFailure);
            });
        });
        fill(null);
    }

    private void copyReady(long caller, Uri uri, String failure) {
        if (uri == null) {
            String message = "too_large".equals(failure) ? page.text.get("individual_ringtones_too_large", IndividualRingtones.MAX_MEGABYTES)
                : "not_audio".equals(failure) ? page.text.get("individual_ringtones_invalid_audio")
                : page.text.get("individual_ringtones_unreadable");
            page.feedback(message, Toast.LENGTH_LONG);
            return;
        }
        stop();
        preview = RingtoneManager.getRingtone(page, uri);
        if (preview == null) {
            IndividualRingtones.deleteImported(page, uri);
            page.feedback(page.text.get("individual_ringtones_unreadable"), Toast.LENGTH_LONG);
            return;
        }
        preview.play();
        stopPreview = () -> stop();
        MAIN.postDelayed(stopPreview, 20_000);
        DialogInterface.OnClickListener save = (dialog, which) -> {
            stop();
            if (IndividualRingtones.assign(page, caller, uri, true)) {
                fill("individual_ringtone_choose_" + caller);
                page.feedback(page.text.get("individual_ringtones_saved"), Toast.LENGTH_SHORT);
            } else {
                IndividualRingtones.deleteImported(page, uri);
                page.feedback(page.text.get("individual_ringtones_not_saved"), Toast.LENGTH_LONG);
            }
        };
        new AlertDialog.Builder(page).setTitle(page.text.get("individual_ringtones_preview_title"))
            .setMessage(page.text.get("individual_ringtones_preview_help"))
            .setPositiveButton(page.text.get("individual_ringtones_save"), save)
            .setNegativeButton(page.text.get("individual_ringtones_cancel"), (dialog, which) -> {
                stop();
                IndividualRingtones.deleteImported(page, uri);
            }).setOnCancelListener(dialog -> {
                stop();
                IndividualRingtones.deleteImported(page, uri);
            }).show();
    }

    private void play(Uri uri) {
        stop();
        preview = RingtoneManager.getRingtone(page, uri);
        if (preview == null) {
            page.feedback(page.text.get("individual_ringtones_unreadable"), Toast.LENGTH_LONG);
            return;
        }
        preview.play();
        stopPreview = () -> stop();
        MAIN.postDelayed(stopPreview, 20_000);
    }

    private void reset(long caller) {
        stop();
        IndividualRingtones.clear(page, caller);
        fill("individual_ringtone_choose_" + caller);
        page.feedback(page.text.get("individual_ringtones_reset_done"), Toast.LENGTH_SHORT);
    }

    void stop() {
        if (stopPreview != null) MAIN.removeCallbacks(stopPreview);
        stopPreview = null;
        if (preview != null) {
            try { preview.stop(); } catch (RuntimeException ignored) { }
        }
        preview = null;
    }
}
