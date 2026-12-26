// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.testutil.RepoFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager

/** [WakeTimer] with its delay in virtual time. The phone's clocks are not, so
 *  an alarm here fires only by hand. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WakeTimerTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val alarmManager = app.getSystemService(AlarmManager::class.java)
    private val ran = mutableListOf<String>()

    @Before
    fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.wakeTimer() = WakeTimer(alarmManager, backgroundScope, "test")

    private fun alarms() = shadowOf(alarmManager).scheduledAlarms

    /** The one alarm's callback, which Android runs on the main thread. */
    @Suppress("DEPRECATION")
    private fun callback() = requireNotNull(alarms().single().onAlarmListener)

    @Test
    fun theDelayRunsItOnceAndTakesTheAlarmAway() = runTest {
        wakeTimer().setAfter(3_600_000L) { ran += "a" }
        val alarm = callback()
        advanceTimeBy(3_600_000L)
        assertEquals(emptyList<String>(), ran)
        runCurrent()
        assertEquals(listOf("a"), ran)
        assertEquals(0, alarms().size)

        // An alarm already on its way to the main thread as the delay ended.
        alarm.onAlarm()
        assertEquals(listOf("a"), ran)
    }

    @Test
    fun theAlarmRunsItOnceAndStopsTheDelay() = runTest {
        wakeTimer().setAfter(3_600_000L) { ran += "a" }
        runCurrent()
        callback().onAlarm()
        assertEquals("inside the callback, while the phone is held awake", listOf("a"), ran)
        advanceTimeBy(7_200_000L)
        assertEquals(listOf("a"), ran)
        assertEquals(0, alarms().size)
    }

    @Test
    fun setAgainOnlyTheNewOneRuns() = runTest {
        val timer = wakeTimer()
        timer.setAfter(60_000L) { ran += "old" }
        val old = callback()
        timer.setAfter(3_600_000L) { ran += "new" }
        assertEquals(1, alarms().size)
        old.onAlarm()
        advanceTimeBy(120_000L)
        assertEquals(emptyList<String>(), ran)
        advanceTimeBy(3_600_000L)
        assertEquals(listOf("new"), ran)
    }

    @Test
    fun cancelledItNeverRunsAndCanBeSetAgain() = runTest {
        val timer = wakeTimer()
        timer.setAfter(60_000L) { ran += "a" }
        val cancelled = callback()
        timer.cancel()
        assertEquals(0, alarms().size)
        cancelled.onAlarm()
        advanceTimeBy(120_000L)
        assertEquals(emptyList<String>(), ran)

        timer.setAfter(60_000L) { ran += "b" }
        advanceTimeBy(60_001L)
        assertEquals(listOf("b"), ran)
    }

    @Test
    fun cancelledAsTheDelayEndsItDoesNotRun() {
        // The delay has ended on another thread and its block waits its turn on
        // the main one, where the service is stopping.
        val background = StandardTestDispatcher(TestCoroutineScheduler())
        val main = StandardTestDispatcher(TestCoroutineScheduler())
        Dispatchers.setMain(main)
        val timer = WakeTimer(alarmManager, CoroutineScope(background), "test")
        fun setAndLetTheDelayEnd() {
            timer.setAfter(60_000L) { ran += "a" }
            background.scheduler.advanceTimeBy(60_001L)
        }
        setAndLetTheDelayEnd()
        timer.cancel()
        main.scheduler.advanceUntilIdle()
        assertEquals(emptyList<String>(), ran)

        setAndLetTheDelayEnd()
        main.scheduler.advanceUntilIdle()
        assertEquals("not cancelled, it runs there", listOf("a"), ran)
    }

    /** Android refuses an app's alarms past a number it sets. */
    @Implements(AlarmManager::class)
    class RefusingAlarms : ShadowAlarmManager() {
        @Implementation
        public override fun setExact(type: Int, at: Long, tag: String?, listener: AlarmManager.OnAlarmListener?, handler: Handler?): Unit = throw IllegalStateException("Maximum limit of concurrent alarms 500 reached")

        @Implementation
        public override fun setWindow(type: Int, at: Long, window: Long, tag: String?, listener: AlarmManager.OnAlarmListener?, handler: Handler?): Unit = throw IllegalStateException("Maximum limit of concurrent alarms 500 reached")
    }

    @Test
    @Config(shadows = [RefusingAlarms::class], sdk = [Build.VERSION_CODES.S_V2, Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun withTheAlarmRefusedOnlyTheDelayRunsIt() = runTest {
        val timer = wakeTimer()
        timer.setAfter(60_000L) { ran += "old" }
        timer.setAfter(120_000L) { ran += "new" }
        assertEquals("refused, or this shows nothing", 0, alarms().size)
        advanceTimeBy(120_000L)
        assertEquals("neither at once nor for the timer set before", emptyList<String>(), ran)
        runCurrent()
        assertEquals(listOf("new"), ran)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE, Build.VERSION_CODES.VANILLA_ICE_CREAM])
    fun aTimeOfDayIsSetOnTheWallClockAndADurationOnTheOneSleepCounts() = runTest {
        // Android 14 and later need no permission for it.
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val timer = wakeTimer()
        assertEquals(true, timer.exact)
        val at = System.currentTimeMillis() + 3_600_000L
        timer.setAt(at) { ran += "a" }
        assertEquals(AlarmManager.RTC_WAKEUP to at, alarms().single().let { it.getType() to it.triggerAtMs })
        // No window: exact.
        assertEquals(0L, alarms().single().windowLengthMs)

        val in2Min = SystemClock.elapsedRealtime() + 120_000L
        timer.setAfter(120_000L) { ran += "b" }
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP to in2Min, alarms().single().let { it.getType() to it.triggerAtMs })
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2, Build.VERSION_CODES.TIRAMISU])
    fun onAndroid12And13WithTheExactAlarmPermissionTheAlarmIsExact() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val timer = wakeTimer()
        timer.setAfter(3_600_000L) { ran += "a" }
        assertEquals(0L, alarms().single().windowLengthMs)
        timer.setAt(System.currentTimeMillis() + 120_000L) { ran += "b" }
        assertEquals(0L, alarms().single().windowLengthMs)
    }

    @Test
    fun theExactAlarmPermissionIsAskedForOnAndroid13AndBelowOnly() {
        val manifest = RepoFiles.manifest().readText()
        val asked = Regex("""<uses-permission\s[^>]*_EXACT_ALARM"[^>]*>""").findAll(manifest).map { it.value.replace(Regex("""\s+"""), " ") }
        assertEquals(
            listOf("""<uses-permission android:name="android.permission.SCHEDULE_EXACT_ALARM" android:maxSdkVersion="33" />"""),
            asked.toList(),
        )
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2, Build.VERSION_CODES.TIRAMISU])
    fun withoutTheExactAlarmPermissionItTakesTheShortestWindowAndroidKeeps() = runTest {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val timer = wakeTimer()
        timer.setAfter(3_600_000L) { ran += "a" }
        assertEquals(600_000L, alarms().single().windowLengthMs)
        timer.setAfter(120_000L) { ran += "b" }
        assertEquals(90_000L, alarms().single().windowLengthMs)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2, Build.VERSION_CODES.TIRAMISU])
    fun beforeAndroid14AnEndAlmostHereStillGetsAWindow() = runTest {
        // Android takes a window of 0 as an exact alarm, which throws without
        // the exact-alarm permission. The shadow does not throw.
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val timer = wakeTimer()
        for (delayMs in listOf(1L, 0L, -5L)) {
            timer.setAfter(delayMs) { ran += "a" }
            assertEquals("with $delayMs ms left", 1L, alarms().single().windowLengthMs)
        }
    }
}
