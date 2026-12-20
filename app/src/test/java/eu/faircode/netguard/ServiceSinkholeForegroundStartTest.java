/*
 * This file is part of TrackerControl.
 *
 * TrackerControl is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package eu.faircode.netguard;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;

import androidx.preference.PreferenceManager;

import net.kollnig.missioncontrol.R;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@LooperMode(LooperMode.Mode.PAUSED)
public class ServiceSinkholeForegroundStartTest {
    public static class TestService extends ServiceSinkhole {
        int tunnelStarts;

        @Override
        void establishTunnel() {
            tunnelStarts++;
        }
    }

    private TestService service;
    private ShadowService shadow;
    private Handler commandHandler;
    private ParcelFileDescriptor[] vpnPipe;

    @Before
    public void setUp() {
        service = Robolectric.buildService(TestService.class).get();
        shadow = Shadow.extract(service);
        denyPromotion();
        PreferenceManager.getDefaultSharedPreferences(service).edit()
                .putBoolean("enabled", true).putBoolean("screen_on", false).commit();
    }

    @After
    public void tearDown() throws Exception {
        if (commandHandler != null)
            commandHandler.removeCallbacksAndMessages(null);
        PowerManager.WakeLock wakeLock = ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance");
        if (wakeLock != null) {
            while (wakeLock.isHeld())
                wakeLock.release();
            ReflectionHelpers.setStaticField(ServiceSinkhole.class, "wlInstance", null);
        }
        if (vpnPipe != null)
            for (ParcelFileDescriptor descriptor : vpnPipe)
                descriptor.close();
    }

    private Intent command(ServiceSinkhole.Command command) {
        return new Intent(service, ServiceSinkhole.class).putExtra(ServiceSinkhole.EXTRA_COMMAND, command);
    }

    // Install only the command queue, since successful onCreate normally
    // loads JNI and starts real worker threads. Dispatch explicitly on the paused looper.
    private void initializeCommandQueue() throws Exception {
        Class<?> handlerClass = Class.forName(ServiceSinkhole.class.getName() + "$CommandHandler");
        commandHandler = (Handler) ReflectionHelpers.callConstructor(handlerClass,
                ReflectionHelpers.ClassParameter.from(ServiceSinkhole.class, service),
                ReflectionHelpers.ClassParameter.from(Looper.class, Looper.getMainLooper()));
        ReflectionHelpers.setField(service, "commandHandler", commandHandler);
        ReflectionHelpers.setField(service, "initialized", true);
    }

    private void dispatch(Intent intent) {
        assertNotNull(intent);
        assertEquals(Service.START_STICKY, service.onStartCommand(intent, 0, 1));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void beginEnforcing() throws Exception {
        initializeCommandQueue();
        shadow.setThrowInStartForeground(null);
        dispatch(command(ServiceSinkhole.Command.start));
        assertEquals(1, service.tunnelStarts);
        assertTrue(shadow.isLastForegroundNotificationAttached());
    }

    private void denyPromotion() {
        shadow.setThrowInStartForeground(new ForegroundServiceStartNotAllowedException("denied"));
    }

    private void assertResumed(int originalId) {
        assertEquals(2, service.tunnelStarts);
        assertFalse(shadow.isStoppedBySelf());
        assertFalse(shadow.isForegroundStopped());
        assertEquals(originalId, shadow.getLastForegroundNotificationId());
        assertFalse((boolean) ReflectionHelpers.getField(service, "temporarilyStopped"));
    }

    @Test
    public void resumesAfterCallWithoutGivingUpForeground() throws Exception {
        Shadows.shadowOf(service.getApplication()).grantPermissions(Manifest.permission.READ_PHONE_STATE);
        PreferenceManager.getDefaultSharedPreferences(service).edit().putBoolean("disable_on_call", true).commit();
        beginEnforcing();
        int id = shadow.getLastForegroundNotificationId();
        PhoneStateListener listener = ReflectionHelpers.getField(service, "callStateListener");
        shadow.clearStartedServices();
        listener.onCallStateChanged(TelephonyManager.CALL_STATE_OFFHOOK, null);
        dispatch(shadow.getNextStartedService());
        assertTrue((boolean) ReflectionHelpers.getField(service, "temporarilyStopped"));
        assertTrue(shadow.isLastForegroundNotificationAttached());
        denyPromotion();
        listener.onCallStateChanged(TelephonyManager.CALL_STATE_IDLE, null);
        dispatch(shadow.getNextStartedService());
        assertResumed(id);
    }

    @Test
    public void resumesWhenUserReturnsWithoutGivingUpForeground() throws Exception {
        beginEnforcing();
        int id = shadow.getLastForegroundNotificationId();
        BroadcastReceiver receiver = ReflectionHelpers.getField(service, "userReceiver");
        shadow.clearStartedServices();
        receiver.onReceive(service, new Intent(Intent.ACTION_USER_BACKGROUND));
        dispatch(shadow.getNextStartedService());
        assertTrue((boolean) ReflectionHelpers.getField(service, "temporarilyStopped"));
        assertTrue(shadow.isLastForegroundNotificationAttached());
        denyPromotion();
        receiver.onReceive(service, new Intent(Intent.ACTION_USER_FOREGROUND));
        dispatch(shadow.getNextStartedService());
        assertResumed(id);
    }

    @Test
    public void deniedCreationDoesNotRetryPromotionOrAcquireWakeLock() {
        service.onCreate();
        assertTrue(shadow.isStoppedBySelf());
        shadow.setThrowInStartForeground(new IllegalStateException("unexpected second promotion"));
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 1));
        assertNull(ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance"));
    }

    @Test
    public void deniedIdleRestartStopsWithoutQueueingOrAcquiringWakeLock() throws Exception {
        initializeCommandQueue();
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1));
        assertTrue(shadow.isStoppedBySelf());
        assertFalse(commandHandler.hasMessages(ServiceSinkhole.Command.start.ordinal()));
        assertNull(ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance"));
    }

    @Test
    public void permanentStopClearsForegroundBeforeAnotherDeniedStart() throws Exception {
        beginEnforcing();
        dispatch(command(ServiceSinkhole.Command.stop));
        assertTrue(shadow.isForegroundStopped());
        denyPromotion();
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 2));
        assertTrue(shadow.isStoppedBySelf());
        assertFalse(commandHandler.hasMessages(ServiceSinkhole.Command.start.ordinal()));
        PowerManager.WakeLock lock = ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance");
        assertFalse(lock.isHeld());
    }

    @Test
    public void deniedPromotionKeepsRunningVpnAndDeliversReloadAndStop() throws Exception {
        beginEnforcing();
        denyPromotion();
        vpnPipe = ParcelFileDescriptor.createPipe();
        ReflectionHelpers.setField(service, "vpn", vpnPipe[0]);

        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.reload), 0, 1));
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.stop), 0, 2));
        assertFalse(shadow.isStoppedBySelf());
        assertTrue(commandHandler.hasMessages(ServiceSinkhole.Command.reload.ordinal()));
        assertTrue(commandHandler.hasMessages(ServiceSinkhole.Command.stop.ordinal()));
    }

    @Test
    public void queuedStartCanSwitchFromWaitingToEnforcingWithoutAnotherPromotion() throws Exception {
        initializeCommandQueue();
        shadow.setThrowInStartForeground(null);
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 1));
        int waitingId = shadow.getLastForegroundNotificationId();
        Shadows.shadowOf(service.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        denyPromotion();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, service.tunnelStarts);
        assertEquals(waitingId, shadow.getLastForegroundNotificationId());
        Notification posted = Shadows.shadowOf(service.getSystemService(NotificationManager.class))
                .getNotification(waitingId);
        assertEquals(service.getString(R.string.msg_started), posted.extras.getCharSequence(Notification.EXTRA_TITLE));
        assertFalse(shadow.isForegroundStopped());
    }

    @Test
    public void deniedPromotionPreservesCommandsForVpnBeingEstablished() throws Exception {
        initializeCommandQueue();
        shadow.setThrowInStartForeground(null);
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 1));

        denyPromotion();
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.stop), 0, 2));
        assertFalse(shadow.isStoppedBySelf());
        assertTrue(commandHandler.hasMessages(ServiceSinkhole.Command.start.ordinal()));
        assertTrue(commandHandler.hasMessages(ServiceSinkhole.Command.stop.ordinal()));
    }

    @Test
    public void unrelatedPromotionFailureStillPropagates() throws Exception {
        initializeCommandQueue();
        IllegalStateException failure = new IllegalStateException("unexpected failure");
        shadow.setThrowInStartForeground(failure);
        RuntimeException actual = assertThrows(IllegalStateException.class,
                () -> service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 1));
        assertSame(failure, actual);
        assertNull(ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance"));
    }
}
