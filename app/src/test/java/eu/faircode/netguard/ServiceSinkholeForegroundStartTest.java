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
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ServiceSinkholeForegroundStartTest {
    private ServiceSinkhole service;
    private ShadowService shadow;
    private int tunnelStarts;

    @Before
    public void setUp() {
        service = Robolectric.buildService(ServiceSinkhole.class).get();
        shadow = Shadow.extract(service);
        PreferenceManager.getDefaultSharedPreferences(service).edit()
                .putBoolean("enabled", true).putBoolean("screen_on", false).commit();
    }

    @After
    public void releaseWakeLock() {
        ReflectionHelpers.callStaticMethod(ServiceSinkhole.class, "releaseLock",
                ReflectionHelpers.ClassParameter.from(Context.class, service));
    }

    // Exercise the real command queue without creating a native VPN.
    private void initialise() {
        ServiceSinkhole.CommandHandler handler = service.new CommandHandler(Looper.getMainLooper()) {
            @Override
            void establishTunnel() {
                tunnelStarts++;
            }
        };
        ReflectionHelpers.setField(service, "commandHandler", handler);
        ReflectionHelpers.setField(service, "initialized", true);
    }

    private Intent command(ServiceSinkhole.Command command) {
        return new Intent(service, ServiceSinkhole.class).putExtra(ServiceSinkhole.EXTRA_COMMAND, command);
    }

    private void dispatch(Intent intent) {
        assertNotNull(intent);
        assertEquals(Service.START_STICKY, service.onStartCommand(intent, 0, 1));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void denyPromotion() {
        shadow.setThrowInStartForeground(new ForegroundServiceStartNotAllowedException("denied"));
    }

    @Test
    public void deniedCreationRejectsLateCommandWithoutRetryOrWakeLock() {
        denyPromotion();
        service.onCreate();
        assertTrue(shadow.isStoppedBySelf());
        shadow.setThrowInStartForeground(new IllegalStateException("unexpected second promotion"));
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1));
        assertNull(ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance"));
    }

    @Test
    public void deniedRestartAfterPermanentStopDoesNotQueueOrHoldWakeLock() {
        initialise();
        // An older installation may still have the retired traffic notification enabled.
        PreferenceManager.getDefaultSharedPreferences(service).edit().putBoolean("show_stats", true).commit();
        dispatch(command(ServiceSinkhole.Command.start));
        dispatch(command(ServiceSinkhole.Command.stop));
        assertTrue(shadow.isForegroundStopped());
        denyPromotion();
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2));
        assertTrue(shadow.isStoppedBySelf());
        PowerManager.WakeLock lock = ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance");
        assertFalse(lock.isHeld());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, tunnelStarts);
    }

    @Test
    public void unrelatedPromotionFailureStillPropagates() {
        initialise();
        IllegalStateException failure = new IllegalStateException("unexpected failure");
        shadow.setThrowInStartForeground(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> service.onStartCommand(null, 0, 1)));
    }

    @Test
    public void queuedStartUpdatesWaitingNotificationInPlace() {
        initialise();
        Shadows.shadowOf(service.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 1));
        int id = shadow.getLastForegroundNotificationId();
        denyPromotion();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, tunnelStarts);
        Notification posted = Shadows.shadowOf(service.getSystemService(NotificationManager.class)).getNotification(id);
        assertEquals(service.getString(R.string.msg_started), posted.extras.getCharSequence(Notification.EXTRA_TITLE));
    }

    @Test
    public void resumesAfterCall() {
        Shadows.shadowOf(service.getApplication()).grantPermissions(Manifest.permission.READ_PHONE_STATE);
        PreferenceManager.getDefaultSharedPreferences(service).edit().putBoolean("disable_on_call", true).commit();
        checkResume(paused -> {
            PhoneStateListener listener = ReflectionHelpers.getField(service, "callStateListener");
            listener.onCallStateChanged(paused ? TelephonyManager.CALL_STATE_OFFHOOK : TelephonyManager.CALL_STATE_IDLE, null);
        });
    }

    @Test
    public void resumesWhenUserReturns() {
        checkResume(paused -> {
            BroadcastReceiver receiver = ReflectionHelpers.getField(service, "userReceiver");
            receiver.onReceive(service, new Intent(paused ? Intent.ACTION_USER_BACKGROUND : Intent.ACTION_USER_FOREGROUND));
        });
    }

    private void checkResume(java.util.function.Consumer<Boolean> pause) {
        initialise();
        dispatch(command(ServiceSinkhole.Command.start));
        assertEquals(1, tunnelStarts);
        int id = shadow.getLastForegroundNotificationId();
        shadow.clearStartedServices();
        pause.accept(true);
        dispatch(shadow.getNextStartedService());
        assertTrue((boolean) ReflectionHelpers.getField(service, "temporarilyStopped"));
        assertTrue(shadow.isLastForegroundNotificationAttached());

        denyPromotion();
        pause.accept(false);
        dispatch(shadow.getNextStartedService());
        assertEquals(2, tunnelStarts);
        assertFalse(shadow.isStoppedBySelf());
        assertFalse(shadow.isForegroundStopped());
        assertEquals(id, shadow.getLastForegroundNotificationId());
    }
}
