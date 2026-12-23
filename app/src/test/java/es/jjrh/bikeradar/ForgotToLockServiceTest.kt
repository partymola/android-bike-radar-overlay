// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The forgot-to-lock reminder's timer in the real [BikeRadarService]: the alarm
 * that wakes the phone, the eBike's frames reaching it, and what takes it away.
 * When it is set and what it then does is [RadarLinkCoordinatorTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
class ForgotToLockServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = Prefs(app)
    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        prefs.eBikeDataEnabled = true
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun BikeRadarService.frame(locked: Boolean) = onEBikeFrame(LiveDataSnapshot(systemLocked = locked))

    private fun idleUntil(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
    }

    /** The phone asleep: none of the service's loops runs again, its 2 s tick
     *  among them, so only an alarm can bring the reminder. */
    private fun BikeRadarService.sleep() {
        val loops = scope.coroutineContext.job.children.toList()
        loops.forEach { it.cancel() }
        idleUntil { loops.all { it.isCompleted } }
        assertTrue("a loop still runs", loops.all { it.isCompleted })
    }

    /** The radar streamed for a minute and is switched off by the unlocked
     *  bike, the phone asleep once [ready]. */
    private fun startAndSwitchTheRadarOff(ready: () -> Boolean = { true }): ServiceController<BikeRadarService> {
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        idleUntil(ready)
        service.sleep()
        service.radarLinkCoordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        service.frame(locked = false)
        service.radarLinkCoordinator.markDisconnected()
        return controller
    }

    private fun alarmTimes() = alarms.scheduledAlarms.filter { it.getType() == AlarmManager.ELAPSED_REALTIME_WAKEUP }.map { it.triggerAtMs }

    private fun fireTheAlarm() {
        alarms.fireAlarm(alarms.scheduledAlarms.single { it.getType() == AlarmManager.ELAPSED_REALTIME_WAKEUP })
        shadowOf(app.mainLooper).idle()
    }

    private fun reminders() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.count {
        it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == app.getString(R.string.svc_main_forgot_lock_title)
    }

    @Test
    fun anAlarmBringsTheReminderToAPhoneAsleep() {
        val controller = startAndSwitchTheRadarOff()
        val offAt = SystemClock.elapsedRealtime()
        assertEquals("one alarm that wakes the phone", listOf(offAt + 34_000L), alarmTimes())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        controller.get().frame(locked = false)
        assertEquals("a reading does not set it again", listOf(offAt + 34_000L), alarmTimes())

        ShadowSystemClock.advanceBy(Duration.ofSeconds(14))
        fireTheAlarm()
        assertEquals("the bike was heard 14 s before", 0, reminders())
        assertEquals(listOf(offAt + 54_000L), alarmTimes())

        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        fireTheAlarm()
        assertEquals(1, reminders())
        assertEquals(emptyList<Long>(), alarmTimes())
        controller.destroyAndWait()
    }

    @Test
    fun aLockTheRadarBackOrAStopTakesTheAlarmAway() {
        val ends = listOf<(ServiceController<BikeRadarService>) -> Unit>(
            { it.get().frame(locked = true) },
            { it.get().radarLinkCoordinator.markConnected() },
            { it.destroyAndWait() },
        )
        for ((i, end) in ends.withIndex()) {
            val controller = startAndSwitchTheRadarOff()
            assertEquals(1, alarmTimes().size)
            end(controller)
            assertEquals("end $i", emptyList<Long>(), alarmTimes())
            if (i < 2) controller.destroyAndWait()
        }
    }

    @Test
    fun aDropReportedAfterTheServiceStopsSetsNoAlarm() {
        // The cancelled link loop reports its end after onDestroy.
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        service.radarLinkCoordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        service.frame(locked = false)
        controller.destroyAndWait()
        service.radarLinkCoordinator.markDisconnected()
        assertEquals(emptyList<Long>(), alarmTimes())
    }

    @Test
    fun aPausesAlarmSetsTheReminders() {
        prefs.pausedUntilEpochMs = System.currentTimeMillis() + 3_600_000L
        fun pauseAlarm() = alarms.scheduledAlarms.firstOrNull { it.getType() == AlarmManager.RTC_WAKEUP }
        val controller = startAndSwitchTheRadarOff(ready = { pauseAlarm() != null })
        assertEquals("none while paused", emptyList<Long>(), alarmTimes())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        val endedAt = SystemClock.elapsedRealtime()
        alarms.fireAlarm(requireNotNull(pauseAlarm()))
        shadowOf(app.mainLooper).idle()
        // The 20 s missing and two ticks.
        assertEquals("set as the pause's alarm runs", listOf(endedAt + 24_000L), alarmTimes())
        controller.destroyAndWait()
    }

    @Test
    fun aRiderWithNoEBikeGetsNoAlarm() {
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        controller.get().radarLinkCoordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(60))
        controller.get().radarLinkCoordinator.markDisconnected()
        assertEquals(emptyList<Long>(), alarmTimes())
        controller.destroyAndWait()
    }
}
