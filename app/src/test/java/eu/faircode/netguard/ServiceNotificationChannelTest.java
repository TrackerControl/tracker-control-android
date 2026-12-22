package eu.faircode.netguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {30, 33})
public class ServiceNotificationChannelTest {
    private ServiceSinkhole service;
    private NotificationManager manager;

    @Before
    public void setUp() {
        service = Robolectric.buildService(ServiceSinkhole.class).get();
        manager = service.getSystemService(NotificationManager.class);
    }

    private void removeForegroundChannel() {
        manager.deleteNotificationChannel("foreground");
        assertNull(manager.getNotificationChannel("foreground"));
    }

    private void assertPostable(Notification notification) {
        assertNotNull(notification.getSmallIcon());
        assertEquals("foreground", notification.getChannelId());
        assertNotNull(manager.getNotificationChannel(notification.getChannelId()));
    }

    @Test
    public void missingChannelIsRestoredForEachServiceNotification() {
        removeForegroundChannel();
        assertPostable(ReflectionHelpers.callInstanceMethod(service, "getWaitingNotification"));
        removeForegroundChannel();
        assertPostable(ReflectionHelpers.callInstanceMethod(service, "getEnforcingNotification",
                ClassParameter.from(int.class, -1), ClassParameter.from(int.class, -1),
                ClassParameter.from(int.class, -1)));
        removeForegroundChannel();
        assertPostable(ReflectionHelpers.callStaticMethod(ServiceExternal.class, "getForegroundNotification",
                ClassParameter.from(Context.class, service)));
    }

    @Test
    @Config(sdk = 25)
    public void olderAndroidBuildsNotificationsWithoutChannels() {
        Notification notification = ReflectionHelpers.callInstanceMethod(service, "getWaitingNotification");
        assertNotNull(notification.getSmallIcon());
        ApplicationEx.ensureTrafficNotificationChannel(service);
        assertNotNull(ApplicationEx.installNotification(service).build());
    }

    @Test
    public void installsAreSeparateFromServiceAndWarnings() {
        assertEquals("installs", ApplicationEx.installNotification(service).build().getChannelId());
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("installs").getImportance());
        assertNotNull(manager.getNotificationChannel("notify"));
        assertNotNull(manager.getNotificationChannel("foreground"));
        assertNull(manager.getNotificationChannel("access"));
    }

    @Test
    @Config(application = Application.class)
    public void firstInstallChannelInheritsOldMute() {
        manager.createNotificationChannel(new NotificationChannel("notify", "General",
                NotificationManager.IMPORTANCE_NONE));
        ApplicationEx.createInstallChannel(service, manager);
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel("installs").getImportance());
    }

    @Test
    public void mutingWarningsLaterDoesNotMuteInstalls() {
        NotificationChannel warnings = manager.getNotificationChannel("notify");
        warnings.setImportance(NotificationManager.IMPORTANCE_NONE);
        manager.createNotificationChannel(warnings);
        ApplicationEx.createInstallChannel(service, manager);
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("installs").getImportance());
    }

    @Test
    public void restoresOnlyTheMissingGeneralNotificationChannel() {
        manager.deleteNotificationChannel("notify");
        removeForegroundChannel();
        ApplicationEx.ensureTrafficNotificationChannel(service);
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("notify").getImportance());
        assertNull(manager.getNotificationChannel("foreground"));
    }

    @Test
    public void existingMutedChannelIsPreserved() {
        NotificationChannel channel = manager.getNotificationChannel("foreground");
        channel.setImportance(NotificationManager.IMPORTANCE_NONE);
        manager.createNotificationChannel(channel);
        assertPostable(ReflectionHelpers.callInstanceMethod(service, "getWaitingNotification"));
        assertEquals(NotificationManager.IMPORTANCE_NONE,
                manager.getNotificationChannel("foreground").getImportance());
    }
}
