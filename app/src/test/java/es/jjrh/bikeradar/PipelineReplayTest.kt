// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * End-to-end pipeline replay: drives [RadarV2Decoder] -> [ClosePassDetector]
 * -> [RideStatsAccumulator] from the captured fixture and asserts the ride's
 * exact counts. Catches integration regressions across the post-decode
 * pipeline that per-component tests miss, such as a change to RadarState that
 * the detector keeps accepting but the accumulator silently drops.
 *
 * The fixture, `app/src/test/resources/replay-fixture.txt`, is a set of real
 * capture windows, under two minutes in all: `relative_ms hex_bytes` per line,
 * # comments.
 */
class PipelineReplayTest {

    private data class Frame(val relMs: Long, val bytes: ByteArray)

    private fun loadFixture(): List<Frame> {
        val stream = javaClass.classLoader!!.getResourceAsStream("replay-fixture.txt")
            ?: error("replay-fixture.txt missing from test resources")
        return stream.bufferedReader().useLines { lines ->
            lines
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { line ->
                    val parts = line.split(' ', limit = 2)
                    Frame(parts[0].toLong(), parts[1].hexToBytes())
                }
                .toList()
        }
    }

    @Test
    fun theRecordedRideGivesItsVehiclePassedAndClosePassCounts() {
        var clock = 0L
        val decoder = RadarV2Decoder(nowMs = { clock })
        val detector = ClosePassDetector()
        val stats = RideStatsAccumulator(nowMsProvider = { clock }, monoMsProvider = { clock })

        // Permissive config: the fixture is under two minutes of real traffic;
        // the default emitMinRangeX of 1.0 m can be too strict on a short
        // sample. Loosen so the detector is exercised as well as gated.
        val cfg = ClosePassDetector.Config(
            enabled = true,
            riderSpeedFloorMs = 0f,
            closingSpeedFloorMs = 1f,
            emitMinRangeXM = 3.0f,
            minFramesToArm = 1,
        )

        for (frame in loadFixture()) {
            clock = frame.relMs
            val state = decoder.feed(frame.bytes) ?: continue

            // The pipeline's own counting gate.
            val counting = cfg.enabled && state.source.hasLateral && state.bikeSpeedMs != null
            stats.observeFrame(state, counting, TurnStateDecider.State.IDLE)
            val events = detector.decide(
                vehicles = state.vehicles,
                bikeSpeedMs = state.bikeSpeedMs ?: 5f,
                nowMs = clock,
                config = cfg,
            )
            for (e in events) stats.observeClosePass(e)
        }

        val snap = stats.snapshot()

        // The fixture's own counts. One id is reused by a second car, so keying
        // cars on the id alone gives 19.
        assertEquals(
            "vehicles detected behind move with the (id, birth) car key or the in-range gate; cite the diff for a change",
            20,
            snap.overtakesTotal,
        )
        assertEquals(
            "vehicles passed move with the pass rule (seen ahead, or last reported within 3 m of a moving rider); cite the diff for a change",
            8,
            snap.vehiclesPassed,
        )
        assertEquals(
            "close passes move with ClosePassDetector or the permissive config above; cite the diff for a change",
            2,
            snap.closePassCount,
        )
        assertEquals(
            "the ride's other figures",
            "grazing=0 hgv=1 peak_kmh=61 distance_m=393 exposure_s=90 start_ms=0",
            "grazing=${snap.grazingCount} hgv=${snap.hgvClosePassCount} peak_kmh=${snap.peakClosingKmh} " +
                "distance_m=${(snap.distanceRiddenKm * 1000).toInt()} exposure_s=${snap.exposureSeconds} start_ms=${snap.rideStartedAtMs}",
        )
    }
}
