// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ConnectionLog
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.awaitCoroutines
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.io.File

/**
 * The end of a pause in the real [BikeRadarService]: its alarm set, moved and
 * taken away with it, starting the radar as it fires, and the ongoing
 * notification following. The timing itself is [WakeTimerTest]'s; what a
 * pause's end starts is in [BikeRadarServiceRadarPauseTest].
 */
@RunWith(RobolectricTestRunner::class)
class PauseEndServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = Prefs(app)
    private val journalDir = File(requireNotNull(app.getExternalFilesDir(null)), LinkEventJournal.JOURNAL_DIR)
    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        journalDir.deleteRecursively()
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice("AA:BB:CC:DD:EE:11").also { shadowOf(it).setName("RearVue8") }))
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun inAnHour() = System.currentTimeMillis() + 3_600_000L

    /** Started with a pause on, and its alarm set. */
    private fun startPaused(): ServiceController<BikeRadarService> {
        val end = inAnHour()
        prefs.pausedUntilEpochMs = end
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        until { alarmTimes().isNotEmpty() }
        assertEquals(listOf(end), alarmTimes())
        return controller
    }

    private fun until(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
    }

    private fun journal() = ConnectionLog(requireNotNull(app.getExternalFilesDir(null))).readText()

    private fun radarStarts() = journal().lines().count { it.contains("radar link start ") }

    private fun alarmTimes() = alarms.scheduledAlarms.map { it.triggerAtMs }

    /** The ongoing notification's line, posted through the manager. */
    private fun ongoingText(): String? = shadowOf(app.getSystemService(NotificationManager::class.java))
        .getNotification(ServiceNotifications.NOTIF_ID)?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun aPausesAlarmEndsItWithItsTimerStillAnHourOff() {
        // A phone asleep holds the timer back; the alarm is what wakes it.
        val controller = startPaused()
        assertEquals("nothing starts while paused, got:\n${journal()}", 0, radarStarts())
        val alarm = alarms.scheduledAlarms.single()
        assertEquals("it must wake the phone", AlarmManager.RTC_WAKEUP, alarm.getType())

        alarms.fireAlarm(alarm)
        until { radarStarts() == 1 && ongoingText() == "Active" }
        assertFalse("the alarm must end the pause", prefs.isPaused)
        assertEquals("got:\n${journal()}", 1, radarStarts())
        assertEquals("Active", ongoingText())
        assertEquals(emptyList<Long>(), alarmTimes())
        controller.destroyAndWait()
    }

    @Test
    fun aPauseMovedLeavesOneAlarmAtItsNewEnd() {
        val controller = startPaused()
        // The notification's Pause writes the pref and then asks for this.
        val moved = inAnHour() + 600_000L
        prefs.pausedUntilEpochMs = moved
        controller.get().onStartCommand(Intent().apply { action = BikeRadarService.ACTION_UPDATE_NOTIF }, 0, 2)
        until { alarmTimes() == listOf(moved) }
        assertEquals(listOf(moved), alarmTimes())
        controller.destroyAndWait()
    }

    @Test
    fun aPauseExtendedAsItsAlarmFiresIsNotEndedByIt() {
        val controller = startPaused()
        // Queued on the main thread ahead of the service seeing the new end.
        alarms.fireAlarm(alarms.scheduledAlarms.single())
        val moved = inAnHour() + 600_000L
        prefs.pausedUntilEpochMs = moved
        until { alarmTimes() == listOf(moved) }
        assertEquals(moved, prefs.pausedUntilEpochMs)
        assertEquals(listOf(moved), alarmTimes())
        controller.destroyAndWait()
    }

    @Test
    fun aResumeThatWritesOnlyThePrefTakesTheAlarmAndThePausedLineAway() {
        // As the home card's and the radar settings' do.
        val controller = startPaused()
        controller.get().onStartCommand(Intent().apply { action = BikeRadarService.ACTION_UPDATE_NOTIF }, 0, 2)
        assertEquals("Paused until", ongoingText()?.take(12))
        prefs.pausedUntilEpochMs = 0L
        until { alarmTimes().isEmpty() && ongoingText() == "Active" }
        assertEquals(emptyList<Long>(), alarmTimes())
        assertEquals("Active", ongoingText())
        controller.destroyAndWait()
    }

    /** Ends a pause with its alarm firing [lateMs] after its time on the
     *  service's clock. Returns the journal's lines about it, without their
     *  stamps. */
    private fun journalOfAPauseEnded(lateMs: Long, whileItRuns: () -> Unit = {}): List<String> {
        journalDir.deleteRecursively()
        val controller = startPaused()
        val end = prefs.pausedUntilEpochMs
        whileItRuns()
        controller.get().wallClock = { end + lateMs }
        alarms.fireAlarm(alarms.scheduledAlarms.single())
        until { prefs.pausedUntilEpochMs == 0L }
        assertEquals("the pause ended", 0L, prefs.pausedUntilEpochMs)
        val lines = journal().lines().filter { "pause" in it }.map { it.drop("1999-12-20 10:00:00 ".length) }
        controller.destroyAndWait()
        return lines
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun aPauseThatEndsLateIsJournalledWithWhetherItsAlarmWasExact() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        // Allowed only once its alarm was set, which does not make it exact.
        val lines = journalOfAPauseEnded(lateMs = 6_100L) { ShadowAlarmManager.setCanScheduleExactAlarms(true) }
        assertEquals(listOf("pause ended 6 s late (exact alarms allowed=false)"), lines)
    }

    @Test
    fun aPauseIsJournalledAsLateOnlyPastAlarmSchedulingsSlack() {
        assertEquals("5 s after", emptyList<String>(), journalOfAPauseEnded(lateMs = 5_000L))
        assertEquals("a moment more", listOf("pause ended 5 s late (exact alarms allowed=true)"), journalOfAPauseEnded(lateMs = 5_001L))
    }

    @Test
    fun aStoppedServiceLeavesNoPauseAlarm() {
        val controller = startPaused()
        controller.destroy()
        assertEquals(emptyList<Long>(), alarmTimes())
        controller.get().awaitCoroutines()
    }

    @Test
    fun aServiceStoppedWhilePausedLeavesNoNotification() {
        // Settings' stop ends the pause and then the service. Android ends the
        // foreground service before onDestroy, so a post in between is an
        // ordinary notification that nothing else takes away.
        val controller = startPaused()
        controller.get().stopForeground(Service.STOP_FOREGROUND_REMOVE)
        assertNull(ongoingText())
        prefs.pausedUntilEpochMs = 0L
        until { ongoingText() == "Active" }
        assertEquals("Active", ongoingText())
        // Another change on its way to the main thread as the service stops.
        prefs.pausedUntilEpochMs = inAnHour()
        Thread.sleep(300)
        // The looper has not run since, so a post by now came off the main
        // thread, where one could follow onDestroy.
        assertEquals("Active", ongoingText())
        controller.destroy()
        assertNull("got ${ongoingText()}", ongoingText())
        shadowOf(app.mainLooper).idle()
        assertNull("posted after the stop: ${ongoingText()}", ongoingText())
        controller.get().awaitCoroutines()
    }
}
