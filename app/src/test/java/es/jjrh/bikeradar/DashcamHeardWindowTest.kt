// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DashcamProbeHarness.Companion.DROP_MS
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The dashcam walk-away alarm against the probe's real schedule
 * ([DashcamProbeHarness]), with reads at the code's own limits rather than at
 * any measured read time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DashcamHeardWindowTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = clear()

    @After
    fun tearDown() = clear()

    private fun clear() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(DashcamProbeHarness.KNOWN_DEVICES, Context.MODE_PRIVATE).edit().clear().commit()
        BatteryStateBus.clearForTest()
    }

    // ── a camera left on, every read answering ──────────────────────────────

    @Test
    fun atFifteenSecondsACameraLeftOnSoundsAndIsNotCutShort() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L)
        h.runUntil(DROP_MS + 120_000L)
        assertEquals(1, h.posts)
        assertEquals(0, h.stops)
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        assertEquals(0, h.clogged("dashcam-stale"))
    }

    @Test
    fun atThirtySecondsACameraLeftOnSounds() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 7_999L, probePhaseMs = 1_000L)
        h.runUntil(DROP_MS + 60_000L)
        assertEquals(1, h.posts)
        assertEquals(0, h.stops)
    }

    @Test
    fun atTwoMinutesACameraLeftOnSoundsAtTheThreshold() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 120, readMs = 14_999L)
        h.runUntil(DROP_MS + 118_000L)
        assertEquals(0, h.posts)
        h.runUntil(DROP_MS + 120_000L)
        assertEquals(listOf(DROP_MS + 120_000L), h.postTimes)
    }

    /** Every probe phase, read times either side of a tick and up to the
     *  timeout, and the slider's ends and middle: the alarm sounds within two
     *  ticks of the threshold, is never cut short, and sounds again at the
     *  5 min rate limit. */
    @Test
    fun aCameraLeftOnSoundsAtTheThresholdWhateverTheReadTimeAndPhase() {
        val failures = mutableListOf<String>()
        for (thresholdSec in listOf(15, 30, 45, 120)) {
            for (readMs in listOf(100L, 1_999L, 2_001L, 7_999L, 14_999L)) {
                for (phase in 0L until 2_000L step 100L) {
                    runTest {
                        val h = DashcamProbeHarness(this, app, thresholdSec, readMs, probePhaseMs = phase)
                        val due = DROP_MS + thresholdSec * 1_000L
                        h.runUntil(due + 306_000L)
                        val first = h.postTimes.firstOrNull()
                        val ok = first != null &&
                            first >= due &&
                            first < due + 4_000L &&
                            h.postTimes.size == 2 &&
                            h.postTimes[1] - first in 300_000L until 302_000L &&
                            h.stops == 0 &&
                            h.clogged("dashcam-stale") == 0
                        if (!ok) failures += "threshold=$thresholdSec read=$readMs phase=$phase posts=${h.postTimes.map { it - DROP_MS }} stops=${h.stops}"
                    }
                    clear()
                }
            }
        }
        assertEquals("cases that went quiet or fired late:\n" + failures.joinToString("\n"), 0, failures.size)
    }

    // ── which camera the radar-left-on alarm names ──────────────────────────

    private fun bothLeftWithTheCameraLastHeard(beforeDropMs: Long) = run {
        var named = false
        runTest {
            val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
            h.runUntil(DROP_MS - beforeDropMs)
            h.cameraAnswersNow()
            h.runUntil(DROP_MS)
            named = h.coordinator.snapshot().radarLeftOnBothLeft
        }
        clear()
        named
    }

    @Test
    fun aCameraHeardWithinOneProbeCycleOfTheDropIsNamed() {
        // Read at 20 s of age on a 2 s tick, answering by the 15 s timeout.
        assertTrue(bothLeftWithTheCameraLastHeard(37_000L))
        assertFalse(bothLeftWithTheCameraLastHeard(37_001L))
    }

    // ── what keeps it going, and what ends it ───────────────────────────────

    @Test
    fun oneFastFailedReadDoesNotLoseTheAlarm() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 500L, answers = { it !in DROP_MS until DROP_MS + 1_000L })
        h.runUntil(DROP_MS + 60_000L)
        assertEquals(listOf(DROP_MS + 16_000L), h.postTimes)
        assertEquals(0, h.stops)
    }

    @Test
    fun aFailingRadarHoldingItsLinkOpenDoesNotSlowTheArmedProbe() = runTest {
        // The probe backs off while a radar link is open; with no failed read,
        // from the armed base.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L)
        h.runUntil(DROP_MS + 1_000L)
        h.coordinator.markLinkOpen(DashcamProbeHarness.RADAR)
        h.runUntil(DROP_MS + 100_000L)
        assertEquals(1, h.posts)
        assertEquals(0, h.stops)
        assertEquals(0, h.clogged("dashcam-stale"))
    }

    @Test
    fun aSlowHomeAssistantDoesNotCutTheAlarmShort() = runTest {
        // Each read's publish takes two HA timeouts.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, publishMs = 6_000L)
        h.runUntil(DROP_MS + 120_000L)
        assertEquals(1, h.posts)
        assertEquals(0, h.stops)
    }

    @Test
    fun aCameraSwitchedOffAfterItSoundedStopsItWithinTheWindow() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
        h.runUntil(DROP_MS + 5_000L)
        h.cameraAnswersNow()
        h.runUntil(DROP_MS + 24_000L)
        assertEquals(listOf(DROP_MS + 16_000L), h.postTimes)
        assertEquals(0, h.stops)
        h.runUntil(DROP_MS + 26_000L)
        assertEquals(1, h.stops)
        assertEquals("walk-away alarm stopped: dashcam no longer heard", h.journal.last())
    }

    @Test
    fun aCameraOnlyTheProbeHearsEndsSoonAfterTheMonitoringWindow() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 899_000L)
        assertEquals(0, h.stops)
        h.runUntil(DROP_MS + 1_200_000L)
        assertEquals(1, h.stops)
        assertTrue(h.postTimes.all { it < DROP_MS + 920_000L })
        assertFalse(h.coordinator.snapshot().walkAwayArmed)
    }

    @Test
    fun aRepeatDueJustAfterTheMonitoringWindowSoundsInFull() = runTest {
        // At 15 s the fourth sounding is due 916 s after the drop, 16 s past
        // the window. Its tone runs 60 s, so no stop comes before 976 s.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 1_200_000L)
        assertEquals(listOf(16_000L, 316_000L, 616_000L, 916_000L), h.postTimes.map { it - DROP_MS })
        assertEquals(1, h.stops)
        assertTrue("stop=${h.stopTimes.single() - DROP_MS}", h.stopTimes.single() in DROP_MS + 976_000L until DROP_MS + 1_000_000L)
    }

    @Test
    fun aRepeatDueWellAfterTheMonitoringWindowDoesNotSound() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = 100L)
        h.runUntil(DROP_MS + 1_200_000L)
        assertEquals(listOf(46_000L, 346_000L, 646_000L), h.postTimes.map { it - DROP_MS })
        assertEquals(0, h.launches.count { it >= DROP_MS + 900_000L })
    }

    /** Every threshold on the slider, reads fast and at the timeout: the last
     *  repeat has its whole 60 s before the alarm stops. */
    @Test
    fun noRepeatIsStoppedMidToneForACameraStillOn() {
        val failures = mutableListOf<String>()
        for (thresholdSec in 15..120 step 15) {
            for (readMs in listOf(100L, 9_999L, 14_999L)) {
                runTest {
                    val h = DashcamProbeHarness(this, app, thresholdSec, readMs)
                    h.runUntil(DROP_MS + 1_200_000L)
                    val ok = h.stops == 1 && h.stopTimes.single() - h.postTimes.last() >= 60_000L
                    if (!ok) failures += "threshold=$thresholdSec read=$readMs posts=${h.postTimes.map { it - DROP_MS }} stops=${h.stopTimes.map { it - DROP_MS }}"
                }
                clear()
            }
        }
        assertEquals("soundings cut short:\n" + failures.joinToString("\n"), 0, failures.size)
    }

    @Test
    fun aRepeatHeardOnAReadThatEndsAfterTheMonitoringWindowSoundsInFull() = runTest {
        // At 30 s the fourth sounding is due at 930 s. The read begun at 896 s
        // answers at 911 s, so the camera is still fresh then.
        val h = DashcamProbeHarness(
            this,
            app,
            thresholdSec = 30,
            readMs = 100L,
            readMsAt = { if (it == DROP_MS + 896_000L) 14_999L else null },
        )
        h.runUntil(DROP_MS + 1_200_000L)
        assertTrue(h.launches.contains(DROP_MS + 896_000L))
        assertEquals(DROP_MS + 930_000L, h.postTimes.last())
        assertEquals(1, h.stops)
        assertTrue("stop=${h.stopTimes.single() - DROP_MS}", h.stopTimes.single() >= DROP_MS + 990_000L)
    }

    @Test
    fun anAlarmSwitchedOffBeforeARepeatDoesNotKeepTheReadsGoing() = runTest {
        // Switched off, the alarm does not sound the repeat due at 916 s, and
        // its stop clears the third sounding's time; the reads end with it.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 700_000L)
        assertEquals(DROP_MS + 616_000L, h.coordinator.snapshot().lastWalkAwayFireMs)
        h.prefs.walkAwayAlarmEnabled = false
        h.runUntil(DROP_MS + 1_200_000L)
        assertEquals(DROP_MS + 616_000L, h.postTimes.last())
        assertEquals(null, h.coordinator.snapshot().lastWalkAwayFireMs)
        assertEquals(0, h.launches.count { it > DROP_MS + 920_000L })
    }

    // ── the rider's own switches ────────────────────────────────────────────

    /** Sounding since R+16 s, [change] made at R+18 s with the camera still
     *  answering: stopped on the next tick, once, and never named as the
     *  camera's doing. */
    private fun aSoundingAlarmStopsOnceAfter(change: (Prefs) -> Unit) = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 18_000L)
        assertEquals(1, h.posts)
        assertEquals(0, h.stops)
        change(h.prefs)
        h.runUntil(DROP_MS + 22_000L)
        assertEquals(listOf(DROP_MS + 20_000L), h.stopTimes)
        assertEquals(1, h.cancels)
        assertEquals("walk-away alarm stopped by a settings change", h.journal.last())
        h.runUntil(DROP_MS + 400_000L)
        assertEquals(1, h.posts)
        assertEquals(1, h.stops)
        assertEquals(1, h.cancels)
        assertEquals(1, h.journal.count { it.startsWith("walk-away alarm stopped") })
    }

    @Test
    fun switchingTheAlarmOffStopsItSounding() = aSoundingAlarmStopsOnceAfter { it.walkAwayAlarmEnabled = false }

    @Test
    fun switchingTheCameraOffInSettingsStopsItSounding() = aSoundingAlarmStopsOnceAfter { it.dashcamOwnership = DashcamOwnership.NO }

    @Test
    fun clearingTheCameraPickStopsItSounding() = aSoundingAlarmStopsOnceAfter { it.clearDashcamPick() }

    @Test
    fun settingsThatAreNotItsOwnLeaveItSounding() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 18_000L)
        assertEquals(1, h.posts)
        h.prefs.radarLeftOnAlarmEnabled = false
        h.prefs.dashcamWarnWhenOff = false
        h.prefs.autoLightModeEnabled = false
        h.prefs.pausedUntilEpochMs = Long.MAX_VALUE
        h.runUntil(DROP_MS + 100_000L)
        assertEquals(0, h.stops)
        assertEquals(0, h.cancels)
    }

    @Test
    fun switchedBackOnItSoundsAgainForACameraStillHeard() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 18_000L)
        h.prefs.walkAwayAlarmEnabled = false
        h.runUntil(DROP_MS + 30_000L)
        assertEquals(1, h.stops)
        h.prefs.walkAwayAlarmEnabled = true
        h.runUntil(DROP_MS + 40_000L)
        assertEquals(listOf(DROP_MS + 16_000L, DROP_MS + 32_000L), h.postTimes)
        assertEquals(1, h.stops)
    }

    /** A snooze from [snoozeAtMs] to [snoozeEndsAtMs] after the drop, at a 45 s
     *  wait, whose own repeats are due too late to hold the reads. */
    private fun DashcamProbeHarness.snoozeAcrossTheMonitoringWindow(snoozeAtMs: Long, snoozeEndsAtMs: Long) {
        runUntil(DROP_MS + snoozeAtMs)
        coordinator.markWalkAwayDismissed(snoozed = true)
        runUntil(DROP_MS + snoozeEndsAtMs)
        coordinator.clearWalkAwayDismissalForReArm()
        runUntil(DROP_MS + 1_300_000L)
    }

    @Test
    fun aReminderDueJustAfterTheMonitoringWindowSoundsInFull() = runTest {
        // Snoozed at 794 s, so the reminder is due at 914 s, 14 s past the window.
        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = 100L)
        h.snoozeAcrossTheMonitoringWindow(snoozeAtMs = 794_000L, snoozeEndsAtMs = 914_000L)
        assertEquals(DROP_MS + 916_000L, h.postTimes.last())
        assertEquals(1, h.stops)
        assertTrue("stop=${h.stopTimes.single() - DROP_MS}", h.stopTimes.single() >= DROP_MS + 976_000L)
    }

    @Test
    fun aReminderDueWellAfterTheMonitoringWindowStillSounds() = runTest {
        // Snoozed at 880 s: without the reads the camera would go unheard at
        // 920 s and the reminder at 1 000 s would never come.
        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = 100L)
        h.snoozeAcrossTheMonitoringWindow(snoozeAtMs = 880_000L, snoozeEndsAtMs = 1_000_000L)
        assertEquals(DROP_MS + 1_002_000L, h.postTimes.last())
        assertEquals(1, h.stops)
        assertTrue("stop=${h.stopTimes.single() - DROP_MS}", h.stopTimes.single() >= DROP_MS + 1_062_000L)
    }

    /** Reads of 0.1 s, 10 s and at the timeout, each probe phase half a second
     *  apart, and the snooze ending every 0.9 s across the longest read cycle,
     *  18 s: a 15 s read, then the next on the first tick 2 s after its
     *  answer. So on and off the tick grid and at every point of a read, the
     *  reminder sounds and has its whole 60 s. */
    @Test
    fun aReminderSoundsInFullWhateverTheReadTimeAndWhenTheSnoozeEnds() {
        val failures = mutableListOf<String>()
        for (readMs in listOf(100L, 9_999L, 14_999L)) {
            for (phase in listOf(0L, 500L, 1_000L, 1_500L)) {
                for (endOffset in 0L until 18_000L step 900L) {
                    runTest {
                        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = readMs, probePhaseMs = phase)
                        val endsAt = 1_000_000L + endOffset
                        h.snoozeAcrossTheMonitoringWindow(snoozeAtMs = endsAt - 120_000L, snoozeEndsAtMs = endsAt)
                        val last = h.postTimes.last()
                        val ok = last >= DROP_MS + endsAt &&
                            last < DROP_MS + endsAt + 4_000L &&
                            h.stops == 1 &&
                            h.stopTimes.single() - last >= 60_000L
                        if (!ok) failures += "read=$readMs phase=$phase end=$endOffset posts=${h.postTimes.map { it - DROP_MS }} stops=${h.stopTimes.map { it - DROP_MS }}"
                    }
                    clear()
                }
            }
        }
        assertEquals("reminders missed or cut short:\n" + failures.joinToString("\n"), 0, failures.size)
    }

    @Test
    fun aPhoneAsleepThroughTheEndOfASnoozeStillSoundsTheReminder() = runTest {
        // Asleep from 890 s to 1 019 s, past the window and the snooze's end
        // at 1 000 s: the snooze's timer runs as the phone wakes, with the
        // last answer over two minutes old.
        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = 100L)
        h.runUntil(DROP_MS + 880_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.runUntil(DROP_MS + 890_000L)
        h.dozeUntil(DROP_MS + 1_019_000L)
        h.coordinator.clearWalkAwayDismissalForReArm()
        h.runUntil(DROP_MS + 1_300_000L)
        assertTrue("posts=${h.postTimes.map { it - DROP_MS }}", h.postTimes.last() in DROP_MS + 1_019_000L until DROP_MS + 1_026_000L)
        assertEquals(1, h.stops)
        assertTrue(h.stopTimes.single() - h.postTimes.last() >= 60_000L)
    }

    /** Sounded at R+16 s and snoozed at R+20 s, the phone asleep until the
     *  reminder's alarm wakes it at R+140 s but for one late walk-away tick
     *  at each of [lateTicksMs], then awake only while the walk-away lock is
     *  held. */
    private fun DashcamProbeHarness.remindASleepingPhone(lateTicksMs: List<Long> = emptyList()) {
        ticksOnKick = true
        runUntil(DROP_MS + 20_000L)
        coordinator.markWalkAwayDismissed(snoozed = true)
        for (at in lateTicksMs) {
            dozeUntil(DROP_MS + at)
            coordinator.tickWalkAwayState(now(), 30_000L)
        }
        dozeUntil(DROP_MS + 140_000L)
        coordinator.clearWalkAwayDismissalForReArm()
        while (walkAwayWakeLockHeld && now() < DROP_MS + 300_000L) runUntil(now() + 100L)
    }

    @Test
    fun aReminderKeepsASleepingPhoneAwakeUntilTheCameraAnswers() = runTest {
        // The first probe tick comes 2 s after the wake and its read takes
        // 14.9 s, so the answer sounds it 16.9 s after the wake.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, readMsAt = { if (it >= DROP_MS + 140_000L) 14_900L else null })
        h.remindASleepingPhone()
        assertEquals(listOf(16_000L, 156_900L), h.postTimes.map { it - DROP_MS })
        assertEquals(156_900L, h.now() - DROP_MS)
        assertEquals(30_000L, h.walkAwayWakeLockCapMs)
    }

    /** Each wake just long enough for a walk-away tick and no probe. */
    private fun remindedAfterShortWakesAt(vararg wakesMs: Long) = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.remindASleepingPhone(wakesMs.toList())
        assertEquals(listOf(16_000L, 142_100L), h.postTimes.map { it - DROP_MS })
    }

    @Test
    fun aShortWakeDuringTheSnoozeDoesNotCostTheReminder() = remindedAfterShortWakesAt(60_000L)

    @Test
    fun shortWakesDuringTheSnoozeDoNotCostTheReminder() = remindedAfterShortWakesAt(60_000L, 90_000L)

    @Test
    fun aLateTickJustBeforeTheReminderIsDueDoesNotCostIt() = remindedAfterShortWakesAt(60_000L, 140_000L)

    @Test
    fun aSlowReadAcrossTheRemindersWakeDoesNotCutItShort() = runTest {
        // Last heard 15 s before the wake, so it sounds at once, and the next
        // answer comes 16.9 s after it.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, readMsAt = { if (it >= DROP_MS + 140_000L) 14_900L else null })
        h.ticksOnKick = true
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.dozeUntil(DROP_MS + 125_000L)
        h.cameraAnswersNow()
        h.dozeUntil(DROP_MS + 140_000L)
        h.coordinator.clearWalkAwayDismissalForReArm()
        h.runUntil(DROP_MS + 200_000L)
        assertEquals(listOf(16_000L, 140_000L), h.postTimes.map { it - DROP_MS })
        assertEquals(emptyList<Long>(), h.stopTimes.map { it - DROP_MS })
    }

    @Test
    fun aReminderOnAPhoneThatStayedAwakeStopsTwentySecondsAfterTheLastHearing() = runTest {
        // Last heard at R+132.1 s, so not 20 s after the re-arm at R+140 s.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, answers = { it < DROP_MS + 136_000L })
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.runUntil(DROP_MS + 140_000L)
        h.coordinator.clearWalkAwayDismissalForReArm()
        h.runUntil(DROP_MS + 200_000L)
        assertEquals(listOf(16_000L, 142_000L), h.postTimes.map { it - DROP_MS })
        assertEquals(listOf(154_000L), h.stopTimes.map { it - DROP_MS })
    }

    @Test
    fun repeatedShortWakesAfterADismissDoNotKeepItArmed() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, answers = { it < DROP_MS + 30_000L })
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = false)
        h.runUntil(DROP_MS + 30_000L)
        h.dozeInSpells(DROP_MS + 30_000L, DROP_MS + 120_000L, 6_000L)
        assertFalse(h.coordinator.snapshot().walkAwayArmed)
    }

    @Test
    fun aReminderForACameraSwitchedOffMeanwhileLetsThePhoneSleep() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, answers = { it < DROP_MS + 20_000L })
        h.remindASleepingPhone()
        assertEquals(listOf(16_000L), h.postTimes.map { it - DROP_MS })
        assertEquals("the first tick past 20 s unheard", 162_000L, h.now() - DROP_MS)
    }

    @Test
    fun aReminderDueWithTheAlarmSwitchedOffNeitherSoundsNorHoldsThePhoneAwake() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.runUntil(DROP_MS + 140_000L)
        // Switched off only now, with the camera still counted on.
        h.prefs.walkAwayAlarmEnabled = false
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        h.coordinator.clearWalkAwayDismissalForReArm()
        assertFalse(h.walkAwayWakeLockHeld)
        h.runUntil(DROP_MS + 200_000L)
        assertEquals(1, h.posts)
    }

    @Test
    fun theRadarBackAsTheRemindersLockIsTakenLeavesItReleased() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        var taken = 0
        h.onWalkAwayWakeLockAcquire = {
            taken++
            h.coordinator.markLinkOpen(DashcamProbeHarness.RADAR)
            h.coordinator.markConnected()
        }
        h.coordinator.clearWalkAwayDismissalForReArm()
        assertEquals(1, taken)
        assertFalse(h.walkAwayWakeLockHeld)
    }

    @Test
    fun aDismissDoesNotKeepTheReadsGoingPastTheMonitoringWindow() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = 100L)
        h.runUntil(DROP_MS + 880_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = false)
        h.runUntil(DROP_MS + 1_300_000L)
        assertEquals(0, h.launches.count { it >= DROP_MS + 900_000L })
    }

    @Test
    fun aCameraThatGoesOffDuringASnoozeEndsTheReads() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 45, readMs = 100L, answers = { it < DROP_MS + 905_000L })
        h.runUntil(DROP_MS + 880_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.runUntil(DROP_MS + 1_000_000L)
        assertFalse(h.coordinator.snapshot().walkAwayArmed)
        // Held past the window by the snooze, then ended with the camera.
        assertTrue(h.launches.contains(DROP_MS + 904_000L))
        assertEquals(0, h.launches.count { it > DROP_MS + 930_000L })
    }

    @Test
    fun aRepeatSnoozedAfterTheMonitoringWindowRemindsInFull() = runTest {
        // At 15 s the fourth sounding comes at 916 s, past the window; the
        // rider snoozes it at 930 s, so the reminder is due at 1 050 s.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 930_000L)
        assertEquals(DROP_MS + 916_000L, h.postTimes.last())
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.runUntil(DROP_MS + 1_050_000L)
        assertEquals(DROP_MS + 916_000L, h.postTimes.last())
        h.coordinator.clearWalkAwayDismissalForReArm()
        h.runUntil(DROP_MS + 1_300_000L)
        assertEquals(DROP_MS + 1_052_000L, h.postTimes.last())
        assertEquals(1, h.stops)
        assertTrue("stop=${h.stopTimes.single() - DROP_MS}", h.stopTimes.single() in DROP_MS + 1_112_000L until DROP_MS + 1_140_000L)
    }

    @Test
    fun aSnoozeEndsWithTheAlarmForACameraStillOn() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L)
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.runUntil(DROP_MS + 140_000L)
        h.coordinator.clearWalkAwayDismissalForReArm()
        h.runUntil(DROP_MS + 150_000L)
        assertEquals(2, h.posts)
        assertTrue(h.postTimes[1] in DROP_MS + 140_000L until DROP_MS + 144_000L)
    }

    @Test
    fun aDismissEndsTheArmedProbing() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = false)
        h.runUntil(DROP_MS + 60_000L)
        val before = h.launches.size
        h.runUntil(DROP_MS + 120_000L)
        // Back on the 20 s cadence: three reads in a minute, not fifteen.
        assertTrue("launches=${h.launches.size - before}", h.launches.size - before <= 3)
        assertEquals(1, h.posts)
    }

    @Test
    fun aDismissInOneEpisodeLeavesTheNextArmedProbing() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 20_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = false)
        h.runUntil(DROP_MS + 40_000L)
        h.coordinator.markLinkOpen(DashcamProbeHarness.RADAR)
        h.coordinator.markConnected()
        h.runUntil(DROP_MS + 110_000L)
        h.coordinator.markDisconnected()
        val before = h.launches.size
        h.runUntil(DROP_MS + 170_000L)
        assertTrue("launches=${h.launches.size - before}", h.launches.size - before >= 10)
    }

    @Test
    fun withTheAlarmOffTheProbeKeepsItsRideCadence() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.prefs.walkAwayAlarmEnabled = false
        h.runUntil(DROP_MS + 60_000L)
        val afterDrop = h.launches.count { it >= DROP_MS }
        assertTrue("launches=$afterDrop", afterDrop <= 3)
    }

    // ── the walk-away wakelock ──────────────────────────────────────────────

    @Test
    fun anArmedDropHoldsTheWalkAwayWakeLockUntilItSounds() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 100L)
        h.runUntil(DROP_MS)
        assertTrue(h.walkAwayWakeLockHeld)
        assertEquals(45_000L, h.walkAwayWakeLockCapMs)
        h.runUntil(DROP_MS + 28_000L)
        assertTrue(h.walkAwayWakeLockHeld)
        h.runUntil(DROP_MS + 30_000L)
        assertEquals(1, h.posts)
        assertFalse(h.walkAwayWakeLockHeld)
    }

    @Test
    fun theWalkAwayWakeLockGoesWithTheBlank() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
        h.runUntil(DROP_MS + 20_000L)
        assertTrue(h.walkAwayWakeLockHeld)
        h.runUntil(DROP_MS + 22_000L)
        assertFalse(h.walkAwayWakeLockHeld)
    }

    @Test
    fun theWalkAwayWakeLockGoesWithADismissOrTheRadarBack() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 100L)
        h.runUntil(DROP_MS + 4_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        assertFalse(h.walkAwayWakeLockHeld)
        h.walkAwayWakeLockHeld = true
        h.coordinator.markLinkOpen(DashcamProbeHarness.RADAR)
        h.coordinator.markConnected()
        assertFalse(h.walkAwayWakeLockHeld)
    }

    @Test
    fun noWalkAwayWakeLockWithTheAlarmOff() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 100L)
        h.prefs.walkAwayAlarmEnabled = false
        h.runUntil(DROP_MS + 2_000L)
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        assertFalse(h.walkAwayWakeLockHeld)
        assertEquals(null, h.walkAwayWakeLockCapMs)
    }

    // ── a camera that stops answering ───────────────────────────────────────

    @Test
    fun aCameraThatStopsAnsweringBeforeTheThresholdIsNeverAnnounced() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 14_999L, answers = { false })
        h.runUntil(DROP_MS + 9_000L)
        h.cameraAnswersNow()
        h.runUntil(DROP_MS + 60_000L)
        assertEquals(0, h.posts)
    }

    @Test
    fun aCameraThatNeverAnswersGoesBlankAtTheStaleWindow() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
        h.ridingActivityMs = DROP_MS - 60_000L
        h.runUntil(DROP_MS + 20_000L)
        assertEquals(0, h.rideWakeLockReleases)
        h.runUntil(DROP_MS + 22_000L)
        assertFalse(h.coordinator.snapshot().walkAwayArmed)
        assertEquals(1, h.rideWakeLockReleases)
        assertEquals(1, h.clogged("transition_reason=dashcam-stale"))
        assertEquals(0, h.posts)
        assertEquals(1, h.journal.count { it == "walk-away alarm disarmed for the dashcam: not heard" })
    }

    @Test
    fun aFastReadThenOneAtTheTimeoutKeepsItSounding() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 0L, readMsFor = { if (it % 2 == 0) 2_001L else 14_999L })
        h.runUntil(DROP_MS + 120_000L)
        assertEquals(1, h.posts)
        assertTrue(h.postTimes[0] in DROP_MS + 30_000L until DROP_MS + 34_000L)
        assertEquals(0, h.stops)
        assertEquals(0, h.clogged("dashcam-stale"))
    }

    // ── a phone that slept ──────────────────────────────────────────────────

    @Test
    fun aLateWakeAfterTheAlarmSoundedDoesNotEndIt() = runTest {
        // Both loops asleep for 200 s with the camera on: the first tick
        // after the wake waits for a read, then it repeats on time.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 20_000L)
        assertEquals(listOf(DROP_MS + 16_000L), h.postTimes)
        h.dozeUntil(DROP_MS + 219_000L)
        h.runUntil(DROP_MS + 330_000L)
        assertEquals(0, h.stops)
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        assertEquals(listOf(DROP_MS + 16_000L, DROP_MS + 316_000L), h.postTimes)
    }

    @Test
    fun aLateWakeDuringASnoozeStillSoundsAfterIt() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 18_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        h.dozeUntil(DROP_MS + 219_000L)
        // The snooze's own timer, run as the phone wakes.
        h.coordinator.clearWalkAwayDismissalForReArm()
        h.runUntil(DROP_MS + 230_000L)
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        assertEquals(listOf(DROP_MS + 16_000L, DROP_MS + 222_000L), h.postTimes)
    }

    private fun armedAfterATickThisLate(elapsedMs: Long) = run {
        var armed = false
        runTest {
            val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
            h.runUntil(DROP_MS)
            h.dozeUntil(DROP_MS + 21_000L)
            h.coordinator.tickWalkAwayState(h.now(), elapsedMs)
            armed = h.coordinator.snapshot().walkAwayArmed
        }
        clear()
        armed
    }

    @Test
    fun aTickMoreThanTwoTicksAfterTheLastIsAWake() {
        assertFalse(armedAfterATickThisLate(4_000L))
        assertTrue(armedAfterATickThisLate(4_001L))
    }

    /** Both loops asleep [sleepMs] at a time from [fromMs] to [untilMs], each
     *  wake one tick of both. */
    private fun DashcamProbeHarness.dozeInSpells(fromMs: Long, untilMs: Long, sleepMs: Long) {
        var t = fromMs
        while (t < untilMs) {
            dozeUntil(t + sleepMs - 1_000L)
            runUntil(t + sleepMs)
            t += sleepMs
        }
    }

    @Test
    fun repeatedShortWakesDoNotHoldOffTheStopOfACameraThatWentOff() = runTest {
        // The camera stops answering at R+30 s and the phone wakes every 6 s:
        // only the first wake counts, so it stops 20 s on from it, not never.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, answers = { it < DROP_MS + 30_000L })
        h.runUntil(DROP_MS + 30_000L)
        assertEquals(listOf(DROP_MS + 16_000L), h.postTimes)
        h.dozeInSpells(DROP_MS + 30_000L, DROP_MS + 120_000L, 6_000L)
        assertEquals(listOf(DROP_MS + 60_000L), h.stopTimes)
        assertFalse(h.coordinator.snapshot().walkAwayArmed)
    }

    @Test
    fun aCameraStillAnsweringAcrossRepeatedLongSleepsSoundsItsRepeat() = runTest {
        // Each 30 s sleep is a wake after a hearing, so each one counts. A wake
        // sees a hearing 30 s old, too old to fire on, but the read it starts
        // runs the tick as the camera answers, and the repeat sounds then.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.ticksOnKick = true
        h.runUntil(DROP_MS + 20_000L)
        h.dozeInSpells(DROP_MS + 20_000L, DROP_MS + 350_000L, 30_000L)
        assertEquals(0, h.stops)
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        assertEquals(listOf(DROP_MS + 16_000L, DROP_MS + 320_100L), h.postTimes)
    }

    @Test
    fun anAnswerWakesTheTickOnlyWhileTheAlarmCanSound() = runTest {
        // The ride's reads answer with the radar streaming, and a drop in the
        // radar's first minute arms an alarm that cannot sound: no answer
        // wakes the tick in either, so the loop keeps its own cadence.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS - 30_000L)
        // The stream restarts, so 30 s have streamed this session at the drop.
        h.coordinator.markConnected()
        h.runUntil(DROP_MS - 2_000L)
        assertTrue("launches=${h.launches.size}", h.launches.size >= 2)
        assertEquals(emptyList<Long>(), h.kickTimes)
        h.runUntil(DROP_MS + 60_000L)
        assertTrue("launches=${h.launches.count { it >= DROP_MS }}", h.launches.count { it >= DROP_MS } >= 1)
        // The drop's own wake, and no answer's.
        assertEquals(listOf(DROP_MS), h.kickTimes)
    }

    // ── when it can no longer sound ─────────────────────────────────────────

    @Test
    fun theRadarLeftOnAlarmSoundingEndsTheArmedProbingAndTheLock() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 100L)
        h.prefs.setRadarLeftOnSwitchOffs(DashcamProbeHarness.RADAR, 3)
        h.dropLoss = LinkLoss(gapMs = 3_000L, status = 147)
        h.runUntil(DROP_MS + 10_000L)
        // While its check is pending, the dashcam alarm may still sound after it.
        assertTrue(h.walkAwayWakeLockHeld)
        // Every 4 s: a read ends 0.1 s in, the next starts 2 s after it.
        assertEquals(3, h.launches.count { it >= DROP_MS })
        h.runUntil(DROP_MS + 22_000L)
        assertEquals(1, h.journal.count { it == "walk-away alarm sounded: radar and dashcam left on" })
        assertFalse(h.walkAwayWakeLockHeld)
        val before = h.launches.size
        h.runUntil(DROP_MS + 82_000L)
        assertTrue("launches=${h.launches.size - before}", h.launches.size - before <= 3)
        assertEquals(0, h.posts)
    }

    @Test
    fun aDismissOnTheRideLeavesTheRadarLeftOnAlarmToSound() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 30, readMs = 100L)
        h.prefs.setRadarLeftOnSwitchOffs(DashcamProbeHarness.RADAR, 3)
        h.dropLoss = LinkLoss(gapMs = 3_000L, status = 147)
        h.runUntil(DROP_MS - 10_000L)
        h.coordinator.markWalkAwayDismissed(snoozed = false)
        h.runUntil(DROP_MS + 22_000L)
        assertEquals(1, h.journal.count { it == "walk-away alarm sounded: radar and dashcam left on" })
    }

    @Test
    fun aDropInTheRadarsFirstMinuteTakesNoLockAndNoArmedProbing() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS - 30_000L)
        // The stream restarts, so 30 s have streamed this session at the drop.
        h.coordinator.markConnected()
        h.runUntil(DROP_MS)
        assertTrue(h.coordinator.snapshot().walkAwayArmed)
        h.runUntil(DROP_MS + 60_000L)
        assertEquals(null, h.walkAwayWakeLockCapMs)
        assertTrue("launches=${h.launches.count { it >= DROP_MS }}", h.launches.count { it >= DROP_MS } <= 3)
        assertEquals(0, h.posts)
        assertEquals("walk-away alarm armed but cannot sound", h.journal.first())
    }

    @Test
    fun bluetoothOffAfterTheDropKeepsItQuiet() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
        h.runUntil(DROP_MS - 2_000L)
        h.cameraAnswersNow()
        h.runUntil(DROP_MS + 1_000L)
        assertTrue(h.walkAwayWakeLockHeld)
        h.coordinator.markAdapterOff()
        assertFalse(h.walkAwayWakeLockHeld)
        h.runUntil(DROP_MS + 30_000L)
        assertEquals(0, h.posts)
    }

    @Test
    fun aDropWithBluetoothAlreadyOffTakesNoLockAndNoArmedProbing() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS - 2_000L)
        h.coordinator.markAdapterOff()
        h.runUntil(DROP_MS + 10_000L)
        assertEquals(null, h.walkAwayWakeLockCapMs)
        assertTrue("launches=${h.launches.count { it >= DROP_MS }}", h.launches.count { it >= DROP_MS } <= 1)
        assertTrue(h.journal.contains("walk-away alarm armed but cannot sound"))
    }

    @Test
    fun bluetoothOffWhileItSoundsStillLetsItStop() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, answers = { it < DROP_MS + 17_000L })
        h.runUntil(DROP_MS + 18_000L)
        assertEquals(1, h.posts)
        h.coordinator.markAdapterOff()
        h.runUntil(DROP_MS + 40_000L)
        assertEquals(1, h.stops)
        assertEquals(1, h.posts)
    }

    // ── which camera the drop names, with sightings in between ──────────────

    @Test
    fun sightingsDoNotHoldOffTheReadsThatNameTheCamera() = runTest {
        // A sighting refreshes what the screen shows, with no contact; the
        // ride's reads go on regardless, so a camera left on is named.
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        var t = DashcamProbeHarness.CONNECT_MS + 5_000L
        while (t < DROP_MS) {
            h.runUntil(t)
            BatteryStateBus.markSeen("cam", t, t)
            t += 5_000L
        }
        h.runUntil(DROP_MS)
        assertTrue(h.coordinator.snapshot().radarLeftOnBothLeft)
    }

    // ── the probe's own bookkeeping ─────────────────────────────────────────

    @Test
    fun aLaunchSkippedForAReadInFlightIsNotCountedAsAProbe() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L)
        h.runUntil(DROP_MS + 10_000L)
        assertEquals(h.launches.last(), h.lastProbeMs[DashcamProbeHarness.CAM])
    }

    @Test
    fun theRadarBackAsTheLockIsTakenLeavesItReleased() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.onWalkAwayWakeLockAcquire = {
            h.coordinator.markLinkOpen(DashcamProbeHarness.RADAR)
            h.coordinator.markConnected()
        }
        h.runUntil(DROP_MS)
        assertFalse(h.walkAwayWakeLockHeld)
    }

    @Test
    fun aSwitchOffBlankAsTheLockIsTakenLeavesItReleased() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.onWalkAwayWakeLockAcquire = {
            h.coordinator.markDashcamSwitchedOff(DashcamProbeHarness.CAM)
            h.coordinator.tickWalkAwayState(h.now(), DashcamProbeHarness.WALK_AWAY_TICK_MS)
        }
        h.runUntil(DROP_MS)
        assertFalse(h.walkAwayWakeLockHeld)
    }

    @Test
    fun bluetoothOffAsTheLockIsTakenLeavesItReleased() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.onWalkAwayWakeLockAcquire = { h.coordinator.markAdapterOff() }
        h.runUntil(DROP_MS)
        assertFalse(h.walkAwayWakeLockHeld)
    }

    private fun lockTakenAfterStreaming(streamedMs: Long) = run {
        var taken = false
        runTest {
            val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
            h.runUntil(DROP_MS - streamedMs)
            // The stream restarts, so this much has streamed this session at the drop.
            h.coordinator.markConnected()
            h.runUntil(DROP_MS)
            taken = h.walkAwayWakeLockCapMs != null
        }
        clear()
        taken
    }

    @Test
    fun theLockNeedsTheRadarsFirstMinuteStreamed() {
        assertTrue(lockTakenAfterStreaming(60_000L))
        assertFalse(lockTakenAfterStreaming(59_999L))
    }

    // ── the journal ─────────────────────────────────────────────────────────

    @Test
    fun anArmedDropSaysSoInTheJournal() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 2_000L)
        assertEquals(listOf("walk-away alarm armed for the dashcam"), h.journal)
    }

    @Test
    fun noArmingLinesWithTheAlarmOffOrNoDashcamInUse() {
        // Each kind of drop: armed and then unheard, one while riding, one
        // with the eBike unlocked.
        val drops = listOf<(DashcamProbeHarness) -> Unit>(
            {},
            { it.ridingActivityMs = DROP_MS - 10_000L },
            {
                it.eBike = LiveDataSnapshot(systemLocked = false)
                it.eBikeAtMs = DROP_MS - 1_000L
            },
        )
        for (setUp in listOf<(Prefs) -> Unit>({ it.walkAwayAlarmEnabled = false }, { it.dashcamOwnership = DashcamOwnership.NO })) {
            for (drop in drops) {
                runTest {
                    val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L, answers = { false })
                    setUp(h.prefs)
                    drop(h)
                    h.runUntil(DROP_MS + 30_000L)
                    assertFalse(h.coordinator.snapshot().walkAwayArmed)
                    assertEquals(emptyList<String>(), h.journal)
                }
                clear()
            }
        }
    }

    @Test
    fun aSwitchOffIsNotLoggedAsUnheard() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
        h.runUntil(DROP_MS + 2_000L)
        h.coordinator.markDashcamSwitchedOff(DashcamProbeHarness.CAM)
        h.runUntil(DROP_MS + 30_000L)
        assertFalse(h.coordinator.snapshot().walkAwayArmed)
        assertEquals(0, h.journal.count { it == "walk-away alarm disarmed for the dashcam: not heard" })
    }

    // ── no dashcam in use ───────────────────────────────────────────────────

    @Test
    fun noWalkAwayWakeLockWithoutADashcamInUse() {
        for (setUp in listOf<(Prefs) -> Unit>({ it.dashcamOwnership = DashcamOwnership.NO }, { it.dashcamMac = null })) {
            runTest {
                val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L)
                setUp(h.prefs)
                h.runUntil(DROP_MS + 2_000L)
                assertTrue(h.coordinator.snapshot().walkAwayArmed)
                assertEquals(null, h.walkAwayWakeLockCapMs)
            }
            clear()
        }
    }
}
