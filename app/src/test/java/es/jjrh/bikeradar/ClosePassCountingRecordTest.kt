// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import es.jjrh.bikeradar.ui.RideHistoryContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A ride with close-pass counting off shows no close-pass figure. */
@RunWith(RobolectricTestRunner::class)
class ClosePassCountingRecordTest {

    @get:Rule val composeRule = createComposeRule()

    private fun record(counted: Boolean?) = RideHistoryRecord(
        startedAtMs = 1_780_733_520_000L,
        endedAtMs = 1_780_733_520_000L + 30 * 60_000L,
        overtakes = 12,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = 40,
        closingSpeedP90Kmh = null,
        distanceKm = 7.4f,
        exposureSeconds = 300L,
        alertsPerKm = 1.0f,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
        closePassesCounted = counted,
    )

    /** A frame with no cars, observed with close-pass counting running or not. */
    private fun RideStatsAccumulator.frame(counting: Boolean) = observeFrame(RadarState(vehicles = emptyList(), source = DataSource.V2), counting, TurnStateDecider.State.IDLE)

    @Test fun aRideStartsUncountedUntilCountingRuns() {
        val stats = RideStatsAccumulator()
        assertFalse(stats.snapshot().closePassesCounted)
        stats.frame(counting = false)
        assertFalse(stats.snapshot().closePassesCounted)
        stats.frame(counting = true)
        assertTrue(stats.snapshot().closePassesCounted)
    }

    @Test fun aCountedPassMarksTheRideCounted() {
        val stats = RideStatsAccumulator()
        stats.observeClosePass(
            ClosePassDetector.Event(
                timestampMs = 1L,
                clearanceM = 0.8f,
                side = ClosePassDetector.Side.RIGHT,
                rangeYM = 1f,
                closingSpeedKmh = 30,
                riderSpeedKmh = 20,
                vehicleSize = VehicleSize.CAR,
                emitThresholdM = 1.0f,
                severity = ClosePassDetector.Severity.VERY_CLOSE,
            ),
        )
        assertTrue(stats.snapshot().closePassesCounted)
    }

    @Test fun aReconnectKeepsTheRideCounted() {
        val stats = RideStatsAccumulator().also { it.frame(counting = true) }
        stats.dropOpenTracks()
        assertTrue(stats.snapshot().closePassesCounted)
    }

    @Test fun onlyTheFirstCountedFrameAsksForAPublish() {
        val stats = RideStatsAccumulator()
        stats.markPublished()
        stats.frame(counting = true)
        assertTrue(stats.changedSinceLast())
        stats.markPublished()
        stats.frame(counting = true)
        assertFalse(stats.changedSinceLast())
    }

    @Test fun theStoredRideCarriesWhetherItWasCounted() {
        val counted = RideStatsAccumulator().also { it.frame(counting = true) }
        assertEquals(true, RideHistoryRecord.fromSnapshot(counted.snapshot(), endedAtMs = 1L).closePassesCounted)
        assertEquals(false, RideHistoryRecord.fromSnapshot(RideStatsAccumulator().snapshot(), endedAtMs = 1L).closePassesCounted)
        for (c in listOf(true, false)) {
            val line = record(c).toJsonLine()
            assertTrue(line, line.contains("\"close_passes_counted\":$c"))
            assertEquals(c, RideHistoryRecord.fromJsonLine(line)!!.closePassesCounted)
        }
    }

    @Test fun aRideStoredBeforeTheFieldExistedIsUnknown() {
        val base = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":0,"distance_km":1.0,"exposure_s":0"""
        assertNull(RideHistoryRecord.fromJsonLine("$base}")!!.closePassesCounted)
        assertNull(RideHistoryRecord.fromJsonLine("""$base,"close_passes_counted":null}""")!!.closePassesCounted)
    }

    // The row's stats read as one description (`RideHistoryStatsRowA11yTest`),
    // so they are found by it rather than by their text. `_` stands for the
    // no-break space the strings hold.
    private fun nb(s: String) = s.replace('_', Char(0x00A0))

    @Test fun anUncountedRideShowsNoClosePassFigure() {
        composeRule.setContent { RideHistoryContent(records = listOf(record(counted = false)), onBack = {}, onOpenAdvanced = {}) }
        composeRule.onAllNodesWithContentDescription("close pass", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(nb("12_vehicles detected behind"), substring = true).assertCountEquals(1)
    }

    @Test fun aCountedRideWithNoneSaysSo() {
        composeRule.setContent { RideHistoryContent(records = listOf(record(counted = true)), onBack = {}, onOpenAdvanced = {}) }
        composeRule.onAllNodesWithContentDescription(nb("0_close passes"), substring = true).assertCountEquals(1)
    }

    @Test fun aRideOfUnknownCountingKeepsItsFigure() {
        composeRule.setContent { RideHistoryContent(records = listOf(record(counted = null)), onBack = {}, onOpenAdvanced = {}) }
        composeRule.onAllNodesWithContentDescription(nb("0_close passes"), substring = true).assertCountEquals(1)
    }
}
