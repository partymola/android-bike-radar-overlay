// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.Application
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/**
 * The dashcam walk-away alarm's wiring in the real [BikeRadarService]: its
 * wakelock and the cap it is taken with, where it learns that the camera
 * answered, and the timer of its reminder. The behaviour is
 * [DashcamHeardWindowTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
class DashcamAlarmServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        BatteryStateBus.clearForTest()
        Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            dashcamMac = CAM
            dashcamDisplayName = "Cam"
        }
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
        BatteryStateBus.clearForTest()
    }

    @Test
    fun anArmedDropHoldsTheWalkAwayWakeLock() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        coordinator.markConnected()
        // Past the alarm's cold start, so it can sound for this drop.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        assertFalse(service.walkAwayWakeLock.isHeld())
        coordinator.markDisconnected()
        assertTrue(coordinator.snapshot().walkAwayArmed)
        assertTrue(service.walkAwayWakeLock.isHeld())
        // The default 30 s wait plus 15 s.
        assertEquals(45_000L, service.walkAwayWakeLock.lastCapMs)
        coordinator.markConnected()
        assertFalse("the radar back releases it", service.walkAwayWakeLock.isHeld())
        coordinator.markDisconnected()
        assertTrue(service.walkAwayWakeLock.isHeld())
        controller.destroyAndWait()
        assertFalse("and the service stopping", service.walkAwayWakeLock.isHeld())
    }

    @Test
    fun theAlarmHearsTheAnswersTheServiceRecords() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val now = SystemClock.elapsedRealtime()
        // The map the reader writes is the one the alarm reads.
        assertSame(service.dashcamAnsweredMs, service.batteryReader.dashcamAnsweredAtMs)
        // And the reader publishes only a change, not every armed read.
        assertEquals(service.haPublisher::sendBattery, service.batteryReader.publishBattery)
        // And the camera's answer reaches the walk-away tick.
        assertEquals(service.radarLinkCoordinator::onDashcamAnswered, service.batteryReader.onDashcamAnswered)
        service.dashcamAnsweredMs[CAM] = now - 3_000L
        assertEquals(now - 3_000L, service.radarLinkCoordinator.dashcamHeardAtMs(now))
        controller.destroyAndWait()
    }

    // ── "Remind in 2 min" ───────────────────────────────────────────────────

    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))

    /** Walked away from a camera left on and snoozed, the reminder's timer set. */
    private fun startSnoozed(): ServiceController<BikeRadarService> {
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val coordinator = controller.get().radarLinkCoordinator
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        coordinator.markDisconnected()
        controller.get().send(BikeRadarService.ACTION_WALKAWAY_SNOOZE)
        return controller
    }

    private fun BikeRadarService.send(action: String) = onStartCommand(Intent().setAction(action), 0, 1)

    private fun journal() = File(File(requireNotNull(app.getExternalFilesDir(null)), LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!done() && System.nanoTime() < deadline) Thread.sleep(10)
    }

    @Test
    fun aRemindersAlarmWakesThePhoneAndTheCamerasAnswerSoundsIt() {
        val controller = startSnoozed()
        val service = controller.get()
        val snoozedAt = SystemClock.elapsedRealtime()
        assertEquals(
            "one alarm that wakes the phone two minutes on",
            listOf(AlarmManager.ELAPSED_REALTIME_WAKEUP to snoozedAt + 120_000L),
            alarms.scheduledAlarms.map { it.getType() to it.triggerAtMs },
        )
        // Last heard 30 s into the snooze, then asleep: the clock runs on with
        // the reminder's delay barely begun.
        service.dashcamAnsweredMs[CAM] = snoozedAt + 30_000L
        ShadowSystemClock.advanceBy(Duration.ofSeconds(120))
        assertFalse(service.walkAwayWakeLock.isHeld())
        alarms.fireAlarm(alarms.scheduledAlarms.single())
        shadowOf(app.mainLooper).idle()
        assertTrue("held for the camera's read", service.walkAwayWakeLock.isHeld())
        assertFalse(journal().contains("walk-away alarm sounded"))

        service.dashcamAnsweredMs[CAM] = SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.onDashcamAnswered()
        until { !service.walkAwayWakeLock.isHeld() }
        assertFalse("released as it sounds", service.walkAwayWakeLock.isHeld())
        until { journal().contains("walk-away alarm sounded: dashcam still heard") }
        assertTrue(journal().contains("walk-away alarm sounded: dashcam still heard"))
        controller.destroyAndWait()
    }

    @Test
    fun aDismissTheRadarBackOrAStopTakesTheReminderAway() {
        val ends = listOf<(ServiceController<BikeRadarService>) -> Unit>(
            { it.get().send(BikeRadarService.ACTION_WALKAWAY_DISMISS) },
            { it.get().radarLinkCoordinator.markConnected() },
            { it.destroyAndWait() },
        )
        for ((i, end) in ends.withIndex()) {
            val controller = startSnoozed()
            assertEquals(1, alarms.scheduledAlarms.size)
            end(controller)
            assertEquals("end $i", 0, alarms.scheduledAlarms.size)
            if (i < 2) controller.destroyAndWait()
        }
    }

    @Test
    fun aSecondSnoozeMovesTheReminder() {
        val controller = startSnoozed()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(50))
        controller.get().send(BikeRadarService.ACTION_WALKAWAY_SNOOZE)
        assertEquals(listOf(SystemClock.elapsedRealtime() + 120_000L), alarms.scheduledAlarms.map { it.triggerAtMs })
        controller.destroyAndWait()
    }

    private companion object {
        const val CAM = "CC:CC:CC:CC:CC:01"
    }
}
