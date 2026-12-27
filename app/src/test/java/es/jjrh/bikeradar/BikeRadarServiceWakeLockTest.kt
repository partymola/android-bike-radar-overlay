// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarOverlayGate
import es.jjrh.bikeradar.testutil.awaitCoroutines
import es.jjrh.bikeradar.testutil.destroyAndWait
import es.jjrh.bikeradar.testutil.stopLoops
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** The service's wakelocks, and what it leaves in the notification shade. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceWakeLockTest : BikeRadarServiceHarness() {

    @Test
    fun theRideNotificationFollowsAHoldAndACallUntilTheServiceStops() {
        // The service half of the notification's reposts: that onCreate starts
        // them and onDestroy ends them. What they post is pinned in
        // OverlayHoldIsExplainedInTheNotificationTest.
        RadarOverlayGate.reset()
        val nm = app.getSystemService(NotificationManager::class.java)
        fun posted() = shadowOf(nm).getNotification(ServiceNotifications.NOTIF_ID)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        // The service's own instance, which is the one its listener sits on.
        val audio = controller.get().getSystemService(AudioManager::class.java)
        var destroyed = false
        try {
            RadarOverlayGate.hide("com.example.trailbuddy")
            shadowOf(app.mainLooper).idle()
            assertEquals(
                "a hold must reach the ride notification",
                "Overlay hidden: com.example.trailbuddy",
                posted()?.extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            )

            audio.mode = AudioManager.MODE_IN_CALL
            shadowOf(app.mainLooper).idle()
            assertTrue("the ride notification must still be up", posted() != null)
            assertEquals("a call must take the line off", null, posted()!!.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))

            controller.destroy()
            destroyed = true
            nm.cancel(ServiceNotifications.NOTIF_ID)
            audio.mode = AudioManager.MODE_NORMAL
            shadowOf(app.mainLooper).idle()
            assertTrue("a stopped service must post nothing", posted() == null)
            controller.get().awaitCoroutines()
        } finally {
            if (!destroyed) controller.destroyAndWait()
            RadarOverlayGate.reset()
        }
    }

    @Test
    fun theTailLightFailureDoesNotOutliveTheService() {
        // Left in the shade after a stop, it would speak for a light nothing
        // watches any more.
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        fun lightFailurePosted() = shadowOf(nm).allNotifications.any { it.channelId == "bike_radar_light_fail" }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        ServiceNotifications(app) { Prefs(app) }.postRadarLightFail("Solid", silent = true)
        assertTrue(lightFailurePosted())
        controller.destroy()
        assertFalse("a stopped service must take the entry out of the shade", lightFailurePosted())
        controller.get().awaitCoroutines()
    }

    @Test
    fun aDropWhileRidingTakesTheRideWakeLockAndAReconnectReleasesIt() {
        // Wiring pin for the coordinator's two ride wakelock lambdas. A release
        // dropped here holds the phone awake to the cap after every short drop.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()

        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(
            "a drop with fresh riding activity must hold the ride wakelock",
            service.rideWakeLock.isHeld(),
        )

        service.radarLinkCoordinator.markConnected()
        assertFalse(
            "a reconnect must release the ride wakelock",
            service.rideWakeLock.isHeld(),
        )
        controller.destroyAndWait()
    }

    @Implements(NotificationManager::class)
    class CancelsWithAHook : ShadowNotificationManager() {
        @Implementation
        public override fun cancel(id: Int) {
            super.cancel(id)
            onCancel.also { onCancel = {} }()
        }
    }

    /** The radar drops again after its return is marked and before the return
     *  lets go of the lock, which is then the new drop's. */
    @Test
    @Config(shadows = [CancelsWithAHook::class])
    fun aReturnThatLetsGoAfterTheNextDropLeavesThatDropsRideWakeLock() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        service.stopLoops()
        val coordinator = service.radarLinkCoordinator
        fun dropWhileRiding() {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
            coordinator.markDisconnected()
        }
        coordinator.markConnected()
        dropWhileRiding()
        val first = coordinator.snapshot().radarOffSinceMs
        // The return takes the walk-away alert down on its way to the lock.
        onCancel = ::dropWhileRiding
        coordinator.markConnected()
        assertEquals("the radar is off again", first!! + 1_000L, coordinator.snapshot().radarOffSinceMs)
        assertTrue(service.rideWakeLock.isHeld())
        controller.destroyAndWait()
    }

    @Test
    fun aRadarLeftOnDropHoldsItsOwnWakeLock() {
        // Wiring pin for the four radar-left-on collaborators the coordinator
        // tests replace with doubles: the wakelock, the battery lookup, the
        // notification, and Bluetooth going off.
        BatteryStateBus.clearForTest()
        BikeRadarService.macToSlug.clear()
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        fun walkAway() {
            coordinator.markLinkOpen(RADAR_A)
            coordinator.markConnected()
            ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
            coordinator.markDisconnected(LinkLoss(3_500L, 147))
        }

        walkAway()
        assertTrue("a qualifying drop must hold its wakelock", service.radarLeftOnWakeLock.isHeld())
        assertFalse("not the ride's, which BLANK releases at 20 s", service.rideWakeLock.isHeld())

        // Bluetooth going off ends the check.
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_OFF),
        )
        shadowOf(app.mainLooper).idle()
        assertFalse(service.radarLeftOnWakeLock.isHeld())
        assertTrue(coordinator.radarLinkState.value.adapterOffInEpisode)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        shadowOf(app.mainLooper).idle()

        // A nearly flat radar, found through the service's own lookup, starts none.
        BikeRadarService.macToSlug[RADAR_A] = "tail_unit_8"
        BatteryStateBus.update(BatteryEntry("tail_unit_8", "Tail Unit 8", 5))
        walkAway()
        assertFalse("a radar at 5% must not qualify", service.radarLeftOnWakeLock.isHeld())

        // With the battery fine it sounds, through the service's notification.
        BatteryStateBus.update(BatteryEntry("tail_unit_8", "Tail Unit 8", 60))
        walkAway()
        assertTrue(service.radarLeftOnWakeLock.isHeld())
        coordinator.evaluateRadarLeftOn(android.os.SystemClock.elapsedRealtime() + 20_000L)
        val nm = app.getSystemService(NotificationManager::class.java)
        val titles = shadowOf(nm).allNotifications.map { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() }
        assertTrue("got $titles", "Radar still on?" in titles)
        assertFalse(service.radarLeftOnWakeLock.isHeld())

        // A check still running when the service stops ends with it.
        coordinator.markWalkAwayDismissed(snoozed = true)
        walkAway()
        assertTrue(service.radarLeftOnWakeLock.isHeld())
        controller.destroy()
        assertFalse("the service stopping must release it", service.radarLeftOnWakeLock.isHeld())
        service.awaitCoroutines()
        BatteryStateBus.clearForTest()
        BikeRadarService.macToSlug.clear()
    }

    @Test
    fun aRadarLeftOnDropAfterTheServiceStopsTakesNoWakeLock() {
        // The cancelled link loop's teardown can still deliver a drop after
        // onDestroy's release.
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        coordinator.markLinkOpen(RADAR_A)
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        controller.destroy()
        coordinator.markDisconnected(LinkLoss(3_500L, 147))
        assertTrue("the drop must still qualify", coordinator.radarLinkState.value.radarLeftOnQualified)
        assertFalse(service.radarLeftOnWakeLock.isHeld())
        service.awaitCoroutines()
    }

    @Test
    fun aRideDropAfterTheServiceStopsTakesNoWakeLock() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(service.rideWakeLock.isHeld())
        controller.destroy()
        assertFalse("the service stopping must release it", service.rideWakeLock.isHeld())
        service.radarLinkCoordinator.markConnected()
        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.markDisconnected()
        assertFalse("nor take it again after", service.rideWakeLock.isHeld())
        service.awaitCoroutines()
    }

    @Test
    fun theRadarLeftOnWakeLockLapsesAtItsCap() {
        // A dismissed episode never sounds, so only the cap ends the hold.
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        coordinator.markLinkOpen(RADAR_A)
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        coordinator.markDisconnected(LinkLoss(3_500L, 147))
        coordinator.markWalkAwayDismissed(snoozed = true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(34))
        assertTrue(service.radarLeftOnWakeLock.isHeld())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        assertFalse("held past 35 s", service.radarLeftOnWakeLock.isHeld())
        controller.destroyAndWait()
    }

    @Test
    fun theServicesOwnTickSoundsTheRadarLeftOnAlarm() {
        // Nothing else calls evaluateRadarLeftOn: dropped from the tick, the
        // alarm would be wired and never sound.
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val coordinator = controller.get().radarLinkCoordinator
        coordinator.markLinkOpen(RADAR_A)
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        coordinator.markDisconnected(LinkLoss(3_500L, 147))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(21))
        fun sounded() = shadowOf(nm).allNotifications.any { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Radar still on?" }
        // The loop's 2 s sleep is in real time.
        val deadline = System.currentTimeMillis() + 8_000L
        while (!sounded() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue("the tick never sounded it", sounded())
        controller.destroyAndWait()
    }

    private companion object {
        /** What [CancelsWithAHook] runs at the next cancel, once. */
        var onCancel: () -> Unit = {}
    }
}
