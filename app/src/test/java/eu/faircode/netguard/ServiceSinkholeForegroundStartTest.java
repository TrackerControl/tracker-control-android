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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;

import androidx.preference.PreferenceManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowService;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@LooperMode(LooperMode.Mode.PAUSED)
public class ServiceSinkholeForegroundStartTest {
    private ServiceSinkhole service;
    private ShadowService shadow;
    private Handler commandHandler;
    private ParcelFileDescriptor[] vpnPipe;

    @Before
    public void setUp() {
        service = Robolectric.buildService(ServiceSinkhole.class).get();
        shadow = Shadow.extract(service);
        shadow.setThrowInStartForeground(new ForegroundServiceStartNotAllowedException("denied"));
        PreferenceManager.getDefaultSharedPreferences(service).edit().putBoolean("enabled", true).commit();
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
    // loads JNI and starts real worker threads. Keep queued commands paused.
    private void initializeCommandQueue() throws Exception {
        Class<?> handlerClass = Class.forName(ServiceSinkhole.class.getName() + "$CommandHandler");
        commandHandler = (Handler) ReflectionHelpers.callConstructor(handlerClass,
                ReflectionHelpers.ClassParameter.from(ServiceSinkhole.class, service),
                ReflectionHelpers.ClassParameter.from(Looper.class, Looper.getMainLooper()));
        ReflectionHelpers.setField(service, "commandHandler", commandHandler);
        ReflectionHelpers.setField(service, "initialized", true);
    }

    private void simulateEnforcingState() {
        Enum<?> state = ReflectionHelpers.getField(service, "state");
        for (Object value : state.getDeclaringClass().getEnumConstants())
            if (value.toString().equals("enforcing"))
                ReflectionHelpers.setField(service, "state", value);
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
    public void deniedIdleStopDoesNotLeaveBackgroundService() throws Exception {
        initializeCommandQueue();
        simulateEnforcingState();
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.stop), 0, 1));
        assertTrue(shadow.isStoppedBySelf());
        assertFalse(commandHandler.hasMessages(ServiceSinkhole.Command.stop.ordinal()));
        assertNull(ReflectionHelpers.getStaticField(ServiceSinkhole.class, "wlInstance"));
    }

    @Test
    public void deniedPromotionKeepsRunningVpnAndDeliversReloadAndStop() throws Exception {
        initializeCommandQueue();
        simulateEnforcingState();
        vpnPipe = ParcelFileDescriptor.createPipe();
        ReflectionHelpers.setField(service, "vpn", vpnPipe[0]);

        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.reload), 0, 1));
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.stop), 0, 2));
        assertFalse(shadow.isStoppedBySelf());
        assertTrue(commandHandler.hasMessages(ServiceSinkhole.Command.reload.ordinal()));
        assertTrue(commandHandler.hasMessages(ServiceSinkhole.Command.stop.ordinal()));
    }

    @Test
    public void deniedPromotionPreservesCommandsForVpnBeingEstablished() throws Exception {
        initializeCommandQueue();
        shadow.setThrowInStartForeground(null);
        assertEquals(Service.START_STICKY, service.onStartCommand(command(ServiceSinkhole.Command.start), 0, 1));

        shadow.setThrowInStartForeground(new ForegroundServiceStartNotAllowedException("denied"));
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
