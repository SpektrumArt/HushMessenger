package app.hushmessenger.extension;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
public class IndividualRingtonesTest {
    private static final String BASE = "messenger_orca_749_voip_incoming@test";
    private Application app;
    private NotificationManager manager;

    @Before public void reset() {
        app = RuntimeEnvironment.getApplication();
        Settings.initialize(app);
        Settings.preferences.edit().clear().commit();
        Set<String> installed = new HashSet<>(Settings.installed);
        installed.add(IndividualRingtones.KEY);
        installed.add(QuietCalls.KEY);
        Settings.installed = Set.copyOf(installed);
        Settings.preferences.edit().putBoolean(IndividualRingtones.KEY, true).commit();
        Settings.activeAt.clear();
        CrashGuard.resetForTests();
        QuietCalls.resetForTests();
        IndividualRingtones.resetForTests();
        manager = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.deleteNotificationChannel(BASE);
        NotificationChannel base = new NotificationChannel(BASE, "Calls", NotificationManager.IMPORTANCE_HIGH);
        base.setSound(Uri.parse("content://settings/system/notification_sound"), null);
        manager.createNotificationChannel(base);
    }

    private Notification ringing(String personKey, String name) {
        PendingIntent screen = PendingIntent.getActivity(app, 0, new Intent(), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(app, BASE)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentTitle(name)
            .setFullScreenIntent(screen, true)
            .build();
        Person.Builder person = new Person.Builder().setName(name);
        if (personKey != null) person.setKey(personKey);
        notification.extras.putParcelable(QuietCalls.CALL_PERSON, person.build());
        return notification;
    }

    private Notification route(String key, String name, List<String> participants, long caller) {
        IndividualRingtones.incoming(participants, caller);
        return IndividualRingtones.route(ringing(key, name), app);
    }

    private static Uri tone(String name) { return Uri.parse("content://settings/system/" + name); }

    @Test public void twoCallersGetSeparateChannelsAndNamesCanChange() {
        assertTrue(IndividualRingtones.assign(app, 101, tone("classic"), false));
        assertTrue(IndividualRingtones.assign(app, 202, tone("piano"), false));
        Notification jarek = route("thread-jarek", "Jarek", List.of("101"), 101);
        Notification anna = route("thread-anna", "Anna", List.of("202"), 202);
        assertTrue(jarek.getChannelId().startsWith(IndividualRingtones.CHANNEL_PREFIX));
        assertTrue(anna.getChannelId().startsWith(IndividualRingtones.CHANNEL_PREFIX));
        assertNotEquals(jarek.getChannelId(), anna.getChannelId());
        assertEquals(tone("classic"), manager.getNotificationChannel(jarek.getChannelId()).getSound());
        assertEquals(tone("piano"), manager.getNotificationChannel(anna.getChannelId()).getSound());

        Notification mismatch = route("thread-jarek", "Jarek", List.of("202"), 202);
        assertEquals("A saved Person key can't override a different current caller ID", BASE, mismatch.getChannelId());

        route("thread-jarek", "Jarek Nowy", List.of("101"), 101);
        assertEquals("Jarek Nowy", IndividualRingtones.recent().get(0)[1]);
        assertEquals("101", IndividualRingtones.recent().get(0)[0]);

        Settings.initialize(app);
        assertEquals(tone("classic"), IndividualRingtones.assignment(Settings.preferences, 101));
        Settings.installed = Set.of(IndividualRingtones.KEY, QuietCalls.KEY);
        assertEquals("101", IndividualRingtones.recent().get(0)[0]);
    }

    @Test public void groupAndUnknownCallsKeepTheMessengerNotification() {
        IndividualRingtones.assign(app, 101, tone("classic"), false);
        Notification group = route("group-key", "Friends", List.of("101", "202"), 101);
        assertEquals(BASE, group.getChannelId());
        assertTrue(IndividualRingtones.recent().isEmpty());

        Notification unknown = route("unknown-key", "Unknown", Collections.singletonList("0"), 0);
        assertEquals(BASE, unknown.getChannelId());
        Notification noPerson = route(null, "No key", List.of("303"), 303);
        assertEquals(BASE, noPerson.getChannelId());
        Notification noCaller = route("missing-id", "No caller ID", List.of("303"), 0);
        assertEquals(BASE, noCaller.getChannelId());
    }

    @Test public void unassignedDirectCallerKeepsTheMessengerSound() {
        IndividualRingtones.assign(app, 101, tone("classic"), false);
        Notification piotr = route("thread-piotr", "Piotr", List.of("303"), 303);
        assertEquals(BASE, piotr.getChannelId());
        assertEquals("303", IndividualRingtones.recent().get(0)[0]);
    }

    @Test public void resettingAndADeletedChannelFallBackToMessenger() {
        IndividualRingtones.assign(app, 101, tone("classic"), false);
        Notification first = route("thread-jarek", "Jarek", List.of("101"), 101);
        String oldChannel = first.getChannelId();
        manager.deleteNotificationChannel(oldChannel);
        Notification deleted = route("thread-jarek", "Jarek", List.of("101"), 101);
        assertEquals(BASE, deleted.getChannelId());

        IndividualRingtones.clear(app, 101);
        assertNull(IndividualRingtones.assignment(Settings.preferences, 101));
        Notification reset = route("thread-jarek", "Jarek", List.of("101"), 101);
        assertEquals(BASE, reset.getChannelId());
    }

    @Test public void quietCallsStillQuietTheSameCall() {
        IndividualRingtones.assign(app, 101, tone("classic"), false);
        Settings.preferences.edit().putBoolean(QuietCalls.KEY, true).commit();
        QuietCalls.incomingCall(List.of("101"), "thread-jarek", 101);
        Notification quiet = QuietCalls.incomingNotification(ringing("thread-jarek", "Jarek"), app);
        assertEquals(QuietCalls.GROUP, quiet.getGroup());
        assertEquals(BASE, quiet.getChannelId());
    }

    @Test public void notificationFirstIsLearnedOnlyAfterTheRingDecisionIdentifiesOneCaller() {
        Notification notification = ringing("thread-mira", "Mira");
        IndividualRingtones.noteNotification(notification, "Mira");
        assertEquals(BASE, IndividualRingtones.route(notification, app).getChannelId());

        IndividualRingtones.incoming(List.of("404"), 404);
        assertEquals("404", IndividualRingtones.recent().get(0)[0]);
        assertEquals("Mira", IndividualRingtones.recent().get(0)[1]);
    }

    @Test public void callsWithoutFreshCallerIdsKeepTheMessengerSound() {
        IndividualRingtones.assign(app, 101, tone("classic"), false);
        route("thread-jarek", "Jarek", List.of("101"), 101);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(11));
        Notification prior = IndividualRingtones.route(ringing("thread-jarek", "Jarek"), app);
        assertEquals(BASE, prior.getChannelId());

        Notification group = route("thread-group", "Friends", List.of("101", "202"), 0);
        assertEquals(BASE, group.getChannelId());
        assertEquals(BASE, IndividualRingtones.route(ringing("thread-group", "Friends"), app).getChannelId());
    }

    @Test public void audioImportAcceptsOnlyTheRequiredContainerSignatures() {
        assertEquals("audio/ogg", IndividualRingtones.audioMime(new byte[] {'O', 'g', 'g', 'S'}));
        assertEquals("audio/wav", IndividualRingtones.audioMime(new byte[] {'R','I','F','F',0,0,0,0,'W','A','V','E',0}));
        assertEquals("audio/mpeg", IndividualRingtones.audioMime(new byte[] {'I','D','3',0}));
        assertNull(IndividualRingtones.audioMime(new byte[] {'n','o','p','e'}));
        try {
            IndividualRingtones.importAudio(app, Uri.parse("file:///missing-tone.mp3"));
            fail("A non-content URI must not be read");
        } catch (IOException expected) { }
        try {
            IndividualRingtones.importAudio(app, Uri.parse("content://no-such-provider/missing-tone"));
            fail("A provider that doesn't exist must not be read");
        } catch (IOException expected) { }
    }
}
