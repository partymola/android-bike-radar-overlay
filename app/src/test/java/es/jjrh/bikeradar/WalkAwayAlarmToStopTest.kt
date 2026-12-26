// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DashcamProbeHarness.Companion.CAM
import es.jjrh.bikeradar.DashcamProbeHarness.Companion.DROP_MS
import es.jjrh.bikeradar.DashcamProbeHarness.Companion.RADAR
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * When [RadarLinkState.walkAwayAlarmToStop] names an alarm, on the real
 * coordinator, reader and probe. The dashcam's threshold here is 15 s, so it
 * sounds on the tick 16 s after the drop and again 300 s later; the
 * radar-left-on alarm sounds once, 20 s after.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class WalkAwayAlarmToStopTest {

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

    private fun DashcamProbeHarness.toStop() = coordinator.snapshot().walkAwayAlarmToStop(now())

    private fun TestScope.dashcamLeftOn(answers: (Long) -> Boolean = { true }) = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 100L, answers = answers)

    /** The dashcam alarm sounding, 20 s after the drop. */
    private fun TestScope.dashcamSounding(answers: (Long) -> Boolean = { true }) = dashcamLeftOn(answers).apply {
        runUntil(DROP_MS + 20_000L)
        assertEquals("fixture: it sounded", 1, posts)
        assertEquals("fixture: and is named", WalkAwayAlarmKind.DASHCAM, toStop())
    }

    /** Walked away from a radar left on, 22 s after the drop. */
    private fun TestScope.radarSounding(cameraHeard: Boolean = false) = dashcamLeftOn { cameraHeard }.apply {
        prefs.setRadarLeftOnSwitchOffs(RADAR, 3)
        dropLoss = LinkLoss(gapMs = 3_500L, status = 147)
        runUntil(DROP_MS + 18_000L)
        assertNull("not before it sounds", toStop())
        runUntil(DROP_MS + 22_000L)
        val kind = if (cameraHeard) WalkAwayAlarmKind.RADAR_AND_DASHCAM else WalkAwayAlarmKind.RADAR
        assertEquals("fixture: it sounded", kind, coordinator.snapshot().walkAwayAlarmOwner)
        assertEquals(kind, toStop())
    }

    @Test
    fun itIsNamedFromTheMomentItSoundsAndThroughTheQuietMinutes() = runTest {
        val h = dashcamLeftOn()
        h.runUntil(DROP_MS + 14_000L)
        assertNull("armed, nothing sounded yet", h.toStop())
        h.runUntil(DROP_MS + 16_000L)
        assertEquals(1, h.posts)
        assertEquals(WalkAwayAlarmKind.DASHCAM, h.toStop())
        // The tone ended at 76 s; the next is due at 316 s.
        for (sec in listOf(80L, 200L, 314L, 320L)) {
            h.runUntil(DROP_MS + sec * 1_000L)
            assertEquals("$sec s", WalkAwayAlarmKind.DASHCAM, h.toStop())
        }
        assertEquals(2, h.posts)
    }

    @Test
    fun aDismissedAlarmIsGoneAndDoesNotSoundAgain() = runTest {
        val h = dashcamSounding()
        h.coordinator.markWalkAwayDismissed(snoozed = false)
        assertNull(h.toStop())
        h.runUntil(DROP_MS + 1_200_000L)
        assertNull(h.toStop())
        assertEquals(1, h.posts)
    }

    @Test
    fun aReminderHidesItUntilItSoundsAgain() = runTest {
        val h = dashcamSounding()
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        assertNull(h.toStop())
        h.runUntil(DROP_MS + 140_000L)
        h.coordinator.clearWalkAwayDismissalForReArm()
        assertNull("re-armed, not sounded", h.toStop())
        h.runUntil(DROP_MS + 142_000L)
        assertEquals(2, h.posts)
        assertEquals(WalkAwayAlarmKind.DASHCAM, h.toStop())
    }

    @Test
    fun aDashcamSwitchedOffEndsIt() = runTest {
        val h = dashcamSounding()
        h.coordinator.markDashcamSwitchedOff(CAM)
        h.runUntil(DROP_MS + 22_000L)
        assertNull(h.toStop())
    }

    @Test
    fun aDashcamNoLongerHeardEndsIt() = runTest {
        val h = dashcamSounding { it < DROP_MS + 20_000L }
        h.runUntil(DROP_MS + 60_000L)
        assertEquals("walk-away alarm stopped: dashcam no longer heard", h.journal.last())
        assertNull(h.toStop())
    }

    @Test
    fun theRadarBackEndsTheDashcamsAlarm() = runTest {
        val h = dashcamSounding()
        h.coordinator.markConnected()
        assertNull(h.toStop())
    }

    @Test
    fun theRadarBackEndsItsOwnAlarm() = runTest {
        val h = radarSounding()
        h.coordinator.markConnected()
        assertNull(h.toStop())
    }

    @Test
    fun theDashcamAlarmTurnedOffEndsIt() = runTest {
        val h = dashcamSounding()
        h.prefs.walkAwayAlarmEnabled = false
        h.runUntil(DROP_MS + 22_000L)
        assertNull(h.toStop())
    }

    @Test
    fun theRadarAlarmTurnedOffEndsIt() = runTest {
        val h = radarSounding()
        h.prefs.radarLeftOnAlarmEnabled = false
        h.runUntil(DROP_MS + 24_000L)
        assertNull(h.toStop())
    }

    /** It sounds once, for 60 s: after that there is nothing to stop. */
    @Test
    fun theRadarAlarmIsNamedOnlyWhileItsOneSoundingLasts() = runTest {
        val h = radarSounding()
        h.runUntil(DROP_MS + 78_000L)
        assertEquals(WalkAwayAlarmKind.RADAR, h.toStop())
        h.runUntil(DROP_MS + 80_000L)
        assertNull(h.toStop())
        assertEquals(0, h.posts)
    }

    @Test
    fun aRadarAndACameraLeftOnAreNamedTogether() = runTest {
        radarSounding(cameraHeard = true)
    }

    @Test
    fun aRadarAlarmAnsweredByAReminderIsNamedAgainAtItsSecondSounding() = runTest {
        val h = radarSounding()
        h.coordinator.markWalkAwayDismissed(snoozed = true)
        assertNull(h.toStop())
        h.runUntil(DROP_MS + 142_000L)
        h.coordinator.clearWalkAwayDismissalForReArm()
        assertNull(h.toStop())
        h.runUntil(DROP_MS + 144_000L)
        assertEquals(WalkAwayAlarmKind.RADAR, h.toStop())
    }
}
