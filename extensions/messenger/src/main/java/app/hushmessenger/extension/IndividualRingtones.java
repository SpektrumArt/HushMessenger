package app.hushmessenger.extension;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Person;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Per-person call tones, using Messenger's incoming-call notification and its existing channel. */
public final class IndividualRingtones {
    static final String KEY = "individual_contact_ringtones";
    static final String RECENT = "individual_ringtone_recent";
    static final int RECENT_LIMIT = 50;
    static final int MAX_MEGABYTES = 5;
    static final long MAX_BYTES = MAX_MEGABYTES * 1024L * 1024L;
    static final String CHANNEL_PREFIX = "hush_call_contact_";
    static final String AUDIO_FOLDER = "Ringtones/HushMessenger";
    private static final String URI_PREFIX = "individual_ringtone_uri_";
    private static final String OWNED_PREFIX = "individual_ringtone_owned_";
    private static final String CHANNEL_ID_PREFIX = "individual_ringtone_channel_";
    private static final String CHANNEL_CREATED_PREFIX = "individual_ringtone_channel_created_";
    private static final String PERSON_PREFIX = "individual_ringtone_person_";
    private static final long NOTIFICATION_PAIR_MILLIS = 10_000;
    private static final Object LOCK = new Object();
    private static volatile long ringingCaller;
    private static volatile boolean ringingDirect;
    private static volatile long ringingAt;
    private static volatile boolean hasRingingEvent;
    private static volatile String waitingPerson;
    private static volatile String waitingName;
    private static volatile long waitingAt;

    private IndividualRingtones() {}

    /** Called beside QuietCalls' already existing incoming-call lookup. */
    public static void incoming(Collection<?> participants, long caller) {
        try {
            long now = SystemClock.elapsedRealtime();
            // Every ring decision invalidates a previous pairing, even when this control is off or this is a group call.
            ringingCaller = 0;
            ringingDirect = false;
            ringingAt = now;
            hasRingingEvent = true;
            if (!Settings.wouldUse(KEY)) {
                waitingPerson = null;
                waitingName = null;
                return;
            }
            Settings.enabled(KEY);
            boolean direct = participants != null && participants.size() == 1 && caller > 0;
            ringingCaller = direct ? caller : 0;
            ringingDirect = direct;
            String person = waitingPerson;
            String name = waitingName;
            if (!direct) {
                waitingPerson = null;
                waitingName = null;
                return;
            }
            waitingPerson = null;
            waitingName = null;
            if (name != null && now - waitingAt >= 0 && now - waitingAt <= QuietCalls.PAIR_MILLIS) {
                if (person != null) rememberPerson(person, caller);
                remember(caller, name);
            }
        } catch (RuntimeException error) {
            Settings.hookFailed(KEY, "Couldn't identify the incoming call", error);
        }
    }

    /** Pairs the notification's display name with a direct call, or keeps it until the ring decision arrives. */
    static void noteNotification(Notification notification, String name) {
        try {
            if (!Settings.wouldUse(KEY) || notification == null) return;
            String person = personKey(notification);
            long now = SystemClock.elapsedRealtime();
            if (freshEvent(now)) {
                if (ringingDirect && ringingCaller > 0 && person != null) rememberPerson(person, ringingCaller);
                if (ringingDirect && ringingCaller > 0 && name != null) remember(ringingCaller, name);
                return;
            }
            waitingPerson = person;
            waitingName = name;
            waitingAt = now;
        } catch (RuntimeException error) {
            Settings.hookFailed(KEY, "Couldn't remember the call notification", error);
        }
    }

    /** Replaces only the alert channel on a confidently matched direct call. Every failure keeps Messenger's notification. */
    public static Notification route(Notification notification, Context context) {
        if (notification == null || context == null) return notification;
        try {
            if (!Settings.wouldUse(KEY) || !QuietCalls.isIncomingCall(notification)) return notification;
            SharedPreferences prefs = Settings.preferences;
            if (prefs == null) return notification;
            String person = personKey(notification);
            long caller = resolveCaller(person);
            if (caller <= 0) return notification;
            String name = QuietCalls.callerName(notification);
            if (name != null) remember(caller, name);
            Uri sound = assignment(prefs, caller);
            if (sound == null) return notification;
            Settings.enabled(KEY);

            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return notification;
            String originalId = notification.getChannelId();
            if (originalId == null || originalId.startsWith(CHANNEL_PREFIX)) return notification;
            NotificationChannel base = manager.getNotificationChannel(originalId);
            // A disabled or already-silent Messenger channel is a user choice; don't re-enable it for one contact.
            if (base == null || base.getImportance() == NotificationManager.IMPORTANCE_NONE || base.getSound() == null)
                return notification;

            String channelId = prefs.getString(CHANNEL_ID_PREFIX + caller, null);
            boolean createdBefore = prefs.getBoolean(CHANNEL_CREATED_PREFIX + caller, false);
            NotificationChannel channel = channelId == null ? null : manager.getNotificationChannel(channelId);
            if (channel == null) {
                // Android lets a channel's sound change only before its first creation. If a user removed a channel,
                // fall back to Messenger instead of silently recreating a channel they chose to remove.
                if (createdBefore) return notification;
                if (channelId == null) channelId = newChannelId(caller);
                channel = copyChannel(base, channelId, contactName(prefs, caller), sound);
                manager.createNotificationChannel(channel);
                prefs.edit().putString(CHANNEL_ID_PREFIX + caller, channelId)
                    .putBoolean(CHANNEL_CREATED_PREFIX + caller, true).apply();
            }
            return Notification.Builder.recoverBuilder(context, notification).setChannelId(channelId).build();
        } catch (RuntimeException error) {
            Settings.hookFailed(KEY, "Couldn't route the incoming call tone", error);
            return notification;
        }
    }

    private static NotificationChannel copyChannel(NotificationChannel base, String id, String name, Uri sound) {
        String label = name == null || name.trim().isEmpty() ? "Contact" : name.trim();
        if (label.length() > 80) label = label.substring(0, 80);
        NotificationChannel copy = new NotificationChannel(id, "Call ringtone · " + label, base.getImportance());
        copy.setDescription(base.getDescription());
        copy.setShowBadge(base.canShowBadge());
        copy.setLockscreenVisibility(base.getLockscreenVisibility());
        copy.setBypassDnd(base.canBypassDnd());
        copy.enableLights(base.shouldShowLights());
        copy.setLightColor(base.getLightColor());
        copy.enableVibration(base.shouldVibrate());
        long[] vibration = base.getVibrationPattern();
        if (vibration != null) copy.setVibrationPattern(vibration);
        if (base.getGroup() != null) copy.setGroup(base.getGroup());
        AudioAttributes attributes = base.getAudioAttributes();
        if (attributes == null) attributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        copy.setSound(sound, attributes);
        return copy;
    }

    private static String newChannelId(long caller) {
        return CHANNEL_PREFIX + caller + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static long resolveCaller(String person) {
        long now = SystemClock.elapsedRealtime();
        if (!freshEvent(now) || !ringingDirect || ringingCaller <= 0) return 0;
        long saved = person == null ? 0 : callerForPerson(person);
        if (saved > 0 && saved != ringingCaller) return 0;
        if (person != null) rememberPerson(person, ringingCaller);
        return ringingCaller;
    }

    private static boolean freshEvent(long now) {
        return hasRingingEvent && now - ringingAt >= 0 && now - ringingAt <= NOTIFICATION_PAIR_MILLIS;
    }

    private static String personKey(Notification notification) {
        if (notification.extras == null) return null;
        try {
            Object value = notification.extras.getParcelable(QuietCalls.CALL_PERSON);
            if (!(value instanceof Person)) return null;
            String key = ((Person) value).getKey();
            return key == null || key.trim().isEmpty() ? null : key.trim();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static void rememberPerson(String person, long caller) {
        SharedPreferences prefs = Settings.preferences;
        if (prefs != null && person != null && caller > 0)
            prefs.edit().putLong(PERSON_PREFIX + person, caller).apply();
    }

    private static long callerForPerson(String person) {
        SharedPreferences prefs = Settings.preferences;
        return prefs == null ? 0 : prefs.getLong(PERSON_PREFIX + person, 0);
    }

    static void remember(long caller, String name) {
        if (caller <= 0 || name == null || !Settings.wouldUse(KEY)) return;
        SharedPreferences prefs = Settings.preferences;
        if (prefs == null) return;
        String clean = name.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
        if (clean.isEmpty()) return;
        synchronized (LOCK) {
            List<String[]> old = recent();
            StringBuilder saved = new StringBuilder().append(caller).append('\t').append(clean);
            int kept = 1;
            for (String[] row : old) {
                if (row[0].equals(Long.toString(caller)) || kept >= RECENT_LIMIT) continue;
                saved.append('\n').append(row[0]).append('\t').append(row[1]);
                kept++;
            }
            prefs.edit().putString(RECENT, saved.toString()).apply();
        }
    }

    /** Direct callers seen while this setting is active, newest first as {stable numeric id, latest name}. */
    static List<String[]> recent() {
        List<String[]> people = new ArrayList<>();
        SharedPreferences prefs = Settings.preferences;
        String value = prefs == null ? null : prefs.getString(RECENT, null);
        if (value == null) return people;
        for (String line : value.split("\n")) {
            String[] row = line.split("\t", 2);
            if (row.length != 2 || !positiveId(row[0]) || row[1].isEmpty()) continue;
            people.add(row);
        }
        return people;
    }

    private static boolean positiveId(String value) {
        try { return Long.parseLong(value) > 0; }
        catch (NumberFormatException ignored) { return false; }
    }

    static String contactName(SharedPreferences prefs, long caller) {
        if (prefs == null) return null;
        for (String[] row : recent()) if (row[0].equals(Long.toString(caller))) return row[1];
        return null;
    }

    static Uri assignment(SharedPreferences prefs, long caller) {
        String value = prefs == null ? null : prefs.getString(URI_PREFIX + caller, null);
        if (value == null || value.isEmpty()) return null;
        try { return Uri.parse(value); }
        catch (RuntimeException ignored) { return null; }
    }

    static String assignmentKey(long caller) { return URI_PREFIX + caller; }
    static String ownedKey(long caller) { return OWNED_PREFIX + caller; }

    /** Assignments and channel generations stay in local preferences. Audio bytes never do. */
    static boolean assign(Context context, long caller, Uri uri, boolean owned) {
        if (context == null || caller <= 0 || uri == null) return false;
        SharedPreferences prefs = Settings.preferences;
        if (prefs == null) return false;
        Uri previous = assignment(prefs, caller);
        boolean previousOwned = prefs.getBoolean(OWNED_PREFIX + caller, false);
        if (uri.equals(previous)) return true;
        deleteChannel(context, caller, prefs);
        String channelId = newChannelId(caller);
        prefs.edit().putString(URI_PREFIX + caller, uri.toString())
            .putBoolean(OWNED_PREFIX + caller, owned)
            .putString(CHANNEL_ID_PREFIX + caller, channelId)
            .putBoolean(CHANNEL_CREATED_PREFIX + caller, false).apply();
        if (previousOwned && previous != null && !usedByAnother(prefs, caller, previous)) deleteOwnedAudio(context, previous);
        return true;
    }

    static void clear(Context context, long caller) {
        if (context == null || caller <= 0) return;
        SharedPreferences prefs = Settings.preferences;
        if (prefs == null) return;
        Uri previous = assignment(prefs, caller);
        boolean wasOwned = prefs.getBoolean(OWNED_PREFIX + caller, false);
        deleteChannel(context, caller, prefs);
        prefs.edit().remove(URI_PREFIX + caller).remove(OWNED_PREFIX + caller)
            .remove(CHANNEL_ID_PREFIX + caller).remove(CHANNEL_CREATED_PREFIX + caller).apply();
        if (wasOwned && previous != null && !usedByAnother(prefs, caller, previous)) deleteOwnedAudio(context, previous);
    }

    private static void deleteChannel(Context context, long caller, SharedPreferences prefs) {
        String id = prefs.getString(CHANNEL_ID_PREFIX + caller, null);
        if (id == null) return;
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.deleteNotificationChannel(id);
    }

    private static boolean usedByAnother(SharedPreferences prefs, long caller, Uri uri) {
        String except = URI_PREFIX + caller;
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (!entry.getKey().equals(except) && entry.getKey().startsWith(URI_PREFIX) && uri.toString().equals(entry.getValue())) return true;
        }
        return false;
    }

    private static void deleteOwnedAudio(Context context, Uri uri) {
        if (uri == null) return;
        try { context.getContentResolver().delete(uri, null, null); }
        catch (RuntimeException ignored) { }
    }

    static void deleteImported(Context context, Uri uri) {
        if (context == null || uri == null || !"content".equals(uri.getScheme())) return;
        try { context.getContentResolver().delete(uri, null, null); }
        catch (RuntimeException ignored) { }
    }

    /** Copies a user-selected file to shared Ringtones so System UI can play it after the picker closes. */
    static Uri importAudio(Context context, Uri source) throws IOException {
        if (context == null || source == null || !"content".equals(source.getScheme())) throw new IOException("unreadable");
        byte[] bytes;
        try (InputStream input = context.getContentResolver().openInputStream(source)) {
            if (input == null) throw new IOException("unreadable");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (out.size() + count > MAX_BYTES) throw new IOException("too_large");
                out.write(buffer, 0, count);
            }
            bytes = out.toByteArray();
        } catch (SecurityException | IllegalArgumentException error) {
            throw new IOException("unreadable", error);
        }
        String mime = audioMime(bytes);
        if (mime == null || !audioDecodes(context, bytes)) throw new IOException("not_audio");

        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        String fileName = "HushMessenger call tone " + UUID.randomUUID().toString().substring(0, 8) + extension(mime);
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, AUDIO_FOLDER);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        } else {
            File folder = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_RINGTONES), "HushMessenger");
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("unreadable");
            values.put(MediaStore.MediaColumns.DATA, new File(folder, fileName).getAbsolutePath());
        }
        Uri collection = Build.VERSION.SDK_INT >= 29
            ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            : MediaStore.Audio.Media.EXTERNAL_CONTENT_URI;
        Uri saved = resolver.insert(collection, values);
        if (saved == null) throw new IOException("unreadable");
        boolean complete = false;
        try {
            try (OutputStream output = resolver.openOutputStream(saved)) {
                if (output == null) throw new IOException("unreadable");
                output.write(bytes);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues ready = new ContentValues();
                ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
                if (resolver.update(saved, ready, null, null) != 1) throw new IOException("unreadable");
            }
            complete = true;
            return saved;
        } finally {
            if (!complete) resolver.delete(saved, null, null);
        }
    }

    static String audioMime(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return null;
        if (starts(bytes, "OggS")) return "audio/ogg";
        if (bytes.length > 12 && starts(bytes, "RIFF") && starts(bytes, 8, "WAVE")) return "audio/wav";
        if (starts(bytes, "ID3") || ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xE0) == 0xE0 && (bytes[1] & 0x06) != 0))
            return "audio/mpeg";
        return null;
    }

    private static String extension(String mime) {
        if ("audio/ogg".equals(mime)) return ".ogg";
        if ("audio/wav".equals(mime)) return ".wav";
        return ".mp3";
    }

    private static boolean starts(byte[] bytes, String text) { return starts(bytes, 0, text); }
    private static boolean starts(byte[] bytes, int offset, String text) {
        if (bytes == null || bytes.length < offset + text.length()) return false;
        for (int i = 0; i < text.length(); i++) if (bytes[offset + i] != (byte) text.charAt(i)) return false;
        return true;
    }

    private static boolean audioDecodes(Context context, byte[] bytes) {
        File temp = null;
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            temp = File.createTempFile("hush-call-tone-", ".audio", context.getCacheDir());
            try (FileOutputStream out = new FileOutputStream(temp)) { out.write(bytes); }
            reader.setDataSource(temp.getAbsolutePath());
            return "yes".equals(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
        } catch (IOException | RuntimeException error) {
            return false;
        } finally {
            try { reader.release(); } catch (IOException | RuntimeException ignored) { }
            if (temp != null) temp.delete();
        }
    }

    static void resetForTests() {
        ringingCaller = 0;
        ringingDirect = false;
        ringingAt = 0;
        hasRingingEvent = false;
        waitingPerson = null;
        waitingName = null;
        waitingAt = 0;
    }
}

