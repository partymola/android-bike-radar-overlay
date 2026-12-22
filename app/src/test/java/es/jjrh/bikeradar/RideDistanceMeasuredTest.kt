// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A ride that had no speed to measure distance by gives no distance. */
@RunWith(RobolectricTestRunner::class)
class RideDistanceMeasuredTest {

    private var monoMs = 0L
    private val stats = RideStatsAccumulator(nowMsProvider = { 700_000_000_000L }, monoMsProvider = { monoMs })

    private fun frame(source: DataSource = DataSource.V1, radarSpeedMs: Float? = null, ebikeSpeedMs: Float? = null) {
        monoMs += 1_000L
        stats.observeFrame(
            RadarState(vehicles = emptyList(), source = source, bikeSpeedMs = radarSpeedMs),
            6f,
            false,
            TurnStateDecider.State.IDLE,
            ebikeSpeedMs = ebikeSpeedMs,
        )
    }

    private fun payload() = HaClient("", "").buildRideSummaryState(stats.snapshot())

    @Test fun noSpeedOnAnyFrameMeasuresNoDistance() {
        repeat(3) { frame() }
        assertFalse(stats.snapshot().distanceMeasured)
    }

    /** Home Assistant would read a missing distance as Unknown at the start of
     *  a ride, where an automation can wait for the sensor to appear. */
    @Test fun aRadarThatReportsSpeedSendsZeroUntilItsFirstSpeed() {
        repeat(3) { frame(DataSource.V2) }
        assertEquals(0.0, payload().getDouble("distance_ridden_km"), 0.0)
    }

    @Test fun changingToARadarThatReportsSpeedSendsZeroBeforeItsFirstSpeed() {
        frame()
        frame(DataSource.V2)
        assertEquals(0.0, payload().getDouble("distance_ridden_km"), 0.0)
    }

    @Test fun aSummarySentBeforeTheFirstFrameSendsZero() {
        assertEquals(0.0, payload().getDouble("distance_ridden_km"), 0.0)
    }

    @Test fun aRadarSpeedAtItsFloorMeasuresADistanceOfZero() {
        repeat(3) { frame(DataSource.V2, radarSpeedMs = 0.5f) }
        assertTrue(stats.snapshot().distanceMeasured)
        assertEquals(0f, stats.snapshot().distanceRiddenKm, 0f)
    }

    @Test fun anEBikeSpeedOfZeroOnADistanceOnlyRadarMeasuresADistance() {
        frame(ebikeSpeedMs = 0f)
        assertTrue(stats.snapshot().distanceMeasured)
    }

    @Test fun aDistanceStaysMeasuredAfterTheEBikesDataStops() {
        frame(ebikeSpeedMs = 5f)
        repeat(3) { frame() }
        assertTrue(stats.snapshot().distanceMeasured)
    }

    @Test fun theFirstSpeedAsksForAPublishAndTheNextDoesNot() {
        frame()
        stats.markPublished()
        frame(ebikeSpeedMs = 0f)
        assertTrue(stats.changedSinceLast())
        stats.markPublished()
        frame(ebikeSpeedMs = 0f)
        assertFalse(stats.changedSinceLast())
    }

    @Test fun theLiveSummaryLeavesOutADistanceNotMeasured() {
        frame()
        assertFalse(payload().has("distance_ridden_km"))
    }

    @Test fun theLiveSummarySendsAMeasuredDistanceOfZero() {
        frame(ebikeSpeedMs = 0f)
        assertEquals(0.0, payload().getDouble("distance_ridden_km"), 0.0)
    }

    /** Older versions of the app read the stored key as required. */
    @Test fun aRideWithNoDistanceMeasuredStillStoresTheKey() {
        frame()
        val line = RideHistoryRecord.fromSnapshot(stats.snapshot(), endedAtMs = 700_000_060_000L).toJsonLine()
        assertEquals(0.0, JSONObject(line).getDouble("distance_km"), 0.0)
    }
}
