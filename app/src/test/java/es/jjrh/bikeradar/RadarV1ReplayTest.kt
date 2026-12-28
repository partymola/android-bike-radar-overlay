// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays recorded range-only (legacy stream) windows,
 * `app/src/test/resources/replay-fixture-v1.txt`, through the real
 * [RadarV1Decoder], [AlertDecider] and [RideStatsAccumulator].
 * [RadarV1SafetyTest] pins the same claims on synthetic packets; this is the
 * recorded-bytes counterpart, so it also sees heartbeats, sector packets,
 * multi-record packets and track ids as a real unit sends them.
 *
 * Every payload is decided, the decoder's state when it changed and its
 * current state when it did not, as `RadarLinkController.runLegacyStream`
 * publishes them. The wiring is radar-only at a 20 m alert distance with no
 * rider speed, which is what a legacy radar without an eBike gives.
 *
 * The second window holds records with vid `0xFD`. One is the first record of
 * its packet at 0 m with flag 0, which the decoder skips; the rest decode as
 * track 125. [theDecoderReadsTheRecordedStreamAsRangeOnlyTracks] counts both.
 *
 * Regenerating the ledgers after an intentional cue change: run
 *   scripts/dev gradle :app:testDebugUnitTest \
 *     --tests es.jjrh.bikeradar.RadarV1ReplayTest \
 *     -Pbikeradar.cueLedgerRecord=true --no-configuration-cache
 * and paste the printed ledgers into [V1_GOLDEN] and [EBIKE_STOPPED_GOLDEN].
 * Cite the diff in review.
 */
class RadarV1ReplayTest {

    private fun describe(ev: AlertDecider.Event): String? = when (ev) {
        is AlertDecider.Event.Beep -> "Beep(${ev.count})"
        AlertDecider.Event.Clear -> "Clear"
        is AlertDecider.Event.UrgentApproach ->
            if (ev.viaMovingPath) "Urgent(moving)" else "Urgent(stationary)"
        AlertDecider.Event.None -> null
    }

    private class Replay(val ledger: List<String>, val gates: List<String>)

    private fun replay(
        bikeSpeedMs: Float? = null,
        bikeNotDriving: Boolean? = null,
        skipUnchanged: Boolean = false,
        passClearanceM: Float = 1.5f,
        closingCeilingMs: Float? = null,
        urgentLowSpeedEnabled: Boolean = true,
        urgentUnconfidentWaitEnabled: Boolean = false,
        turnState: TurnStateDecider.State = TurnStateDecider.State.IDLE,
    ): Replay {
        var clock = 0L
        val gates = ArrayList<String>()
        val decoder = RadarV1Decoder(nowMs = { clock })
        val alerts = AlertDecider(onGateEvent = { gates += "$clock $it" })
        val ledger = ArrayList<String>()
        for ((ms, bytes) in loadV1Fixture()) {
            clock = ms
            val decoded = decoder.feed(bytes)
            if (decoded == null && skipUnchanged) continue
            val state = decoded ?: decoder.currentState()
            val ev = alerts.decide(
                vehicles = state.vehicles,
                alertMaxM = 20,
                nowMs = clock,
                bikeSpeedMs = bikeSpeedMs,
                bikeNotDriving = bikeNotDriving,
                urgentLowSpeedEnabled = urgentLowSpeedEnabled,
                urgentUnconfidentWaitEnabled = urgentUnconfidentWaitEnabled,
                turnState = turnState,
                passClearanceM = passClearanceM,
                closingCeilingMs = closingCeilingMs,
            )
            describe(ev)?.let { ledger += "$clock $it" }
        }
        return Replay(ledger, gates)
    }

    private fun recordOrAssert(golden: List<String>, actual: List<String>, label: String) {
        if (System.getProperty("bikeradar.cueLedgerRecord") == "true") {
            println("=== CUE LEDGER $label BEGIN ===")
            actual.forEach { println("            \"$it\",") }
            println("=== CUE LEDGER $label END (${actual.size} cues) ===")
            return
        }
        assertEquals(
            "Cue ledger drifted for $label. If this change is intentional, regenerate " +
                "with -Pbikeradar.cueLedgerRecord=true and cite the diff in review.",
            golden,
            actual,
        )
    }

    // ── the decoder on recorded bytes ─────────────────────────────────────

    @Test
    fun theDecoderReadsTheRecordedStreamAsRangeOnlyTracks() {
        var clock = 0L
        val decoder = RadarV1Decoder(nowMs = { clock })
        val frames = loadV1Fixture()
        var states = 0
        var maxDistanceM = 0
        var fdRecords = 0
        var otherSkipRecords = 0
        var records = 0
        val ids = HashSet<Int>()
        for ((ms, bytes) in frames) {
            clock = ms
            if ((bytes[0].toInt() and 0x0F) == 0x02 && bytes.size >= 4 && (bytes.size - 1) % 3 == 0) {
                for (i in 1 until bytes.size step 3) {
                    records++
                    if (bytes[i] == 0xFD.toByte()) fdRecords++
                    if ((bytes[i].toInt() and 0xFF) < 0x80 || bytes[i + 1] == 0xFF.toByte()) otherSkipRecords++
                }
            }
            val state = decoder.feed(bytes) ?: continue
            states++
            assertEquals(DataSource.V1, state.source)
            assertNull("no rider speed on this stream", state.bikeSpeedMs)
            for (v in state.vehicles) {
                assertTrue("lateral unknown on every track: $v", v.lateralUnknown)
                assertEquals("no closing speed on any track: $v", 0f, v.speedMs, 0f)
                ids += v.id
                maxDistanceM = maxOf(maxDistanceM, v.distanceM)
            }
        }
        // With no record for another skip rule, every record the decoder did
        // not accept is a vid 0xFD skip.
        assertEquals(
            "records with vid 0xFD, records with vid < 0x80 or distance 0xFF, records skipped, and track 125",
            "fd=103 other=0 skipped=1 id125=true",
            "fd=$fdRecords other=$otherSkipRecords skipped=${records - decoder.recordsAccepted} id125=${125 in ids}",
        )
        assertEquals(
            "frames=1435 hb=256 threat=1057 rec=2875 split=0 unparsed=1",
            decoder.sessionTally(frames.size),
        )
        assertEquals(
            "states returned, distinct track ids, farthest track",
            "states=1063 ids=26 max_m=150",
            "states=$states ids=${ids.size} max_m=$maxDistanceM",
        )
    }

    // ── the cue ledger ───────────────────────────────────────────────────

    @Test
    fun theRangeOnlyLedgerMatchesGolden() {
        val ledger = replay().ledger
        recordOrAssert(V1_GOLDEN, ledger, "v1(alertMax=20,no rider speed)")
        assertTrue("no urgent on range-only data: $ledger", ledger.none { "Urgent(" in it })
        assertTrue("at least one beep: $ledger", ledger.any { "Beep(" in it })
        assertTrue("at least one all-clear: $ledger", ledger.any { it.endsWith(" Clear") })
    }

    @Test
    fun aCarLostWithoutAPassLetsTheNextCarBeHeardAtItsOwnTier() {
        // The rider's movement is unknown, so the nearer car going quiet at
        // 0 m is not taken for a pass; the floor it set lapses and the car
        // behind it is heard at its own, lower tier on that same payload.
        val run = replay()
        assertEquals(
            listOf("21873", "144959"),
            run.gates.filter { "# gate floor-lapse " in it && it.endsWith(" armed=true") }.map { it.substringBefore(' ') },
        )
        assertTrue(run.ledger.toString(), "21873 Beep(1)" in run.ledger && "144959 Beep(2)" in run.ledger)
    }

    @Test
    fun decidingOnlyChangedPayloadsDelaysTheHeartbeatAllClears() {
        // The live loop publishes every payload
        // (RadarLinkLegacyStreamTest.aLegacyHeartbeatKeepsThePublishedStateFresh).
        // Decided only on changes, the two all-clears that land on heartbeats
        // wait for the next changed packet, the second into the next window.
        val skipping = replay(skipUnchanged = true).ledger
        assertTrue(skipping.toString(), "35373 Clear" !in skipping && "38518 Clear" in skipping)
        assertTrue(skipping.toString(), "69843 Clear" !in skipping && "83119 Clear" in skipping)
    }

    @Test
    fun aStoppedRiderOnEBikeDataStillGetsNoUrgent() {
        // eBike data arms the stationary urgent path; the stream's zero
        // closing speed is what must keep it shut.
        val ledger = replay(bikeSpeedMs = 0f, bikeNotDriving = true).ledger
        recordOrAssert(EBIKE_STOPPED_GOLDEN, ledger, "v1 eBike stopped")
        assertTrue("no urgent on range-only data: $ledger", ledger.none { "Urgent(" in it })
    }

    @Test
    fun theThreeUrgentControlsOnAlertsChangeNoCue() {
        // What Settings → Alerts says beside them for such a radar, each at both
        // ends of its range, riding with no speed known, stopped and slow.
        // CueLedgerReplayTest and AlertDeciderTest hold what they do on the
        // stream that carries closing speed.
        val riders = listOf<Pair<Float?, Boolean?>>(null to null, 0f to true, 3f to false)
        for ((speed, notDriving) in riders) {
            val asShipped = replay(speed, notDriving).ledger
            assertTrue("a rider at $speed m/s hears cues: $asShipped", asShipped.isNotEmpty())
            for (clearance in listOf(0.5f, 3.0f)) {
                assertEquals("clearance $clearance at $speed m/s", asShipped, replay(speed, notDriving, passClearanceM = clearance).ledger)
            }
            for (ceiling in listOf(35f, 50f)) {
                assertEquals("ceiling $ceiling at $speed m/s", asShipped, replay(speed, notDriving, closingCeilingMs = ceiling).ledger)
            }
            assertEquals("low-speed urgent off at $speed m/s", asShipped, replay(speed, notDriving, urgentLowSpeedEnabled = false).ledger)
        }
    }

    /** What Settings → Experimental says beside "Hold the urgent warning for
     *  vehicles to the side" for such a radar. */
    @Test
    fun theUnconfidentWaitChangesNoCue() {
        val riders = listOf<Pair<Float?, Boolean?>>(null to null, 0f to true, 3f to false)
        for ((speed, notDriving) in riders) {
            val asShipped = replay(speed, notDriving).ledger
            assertTrue("a rider at $speed m/s hears cues: $asShipped", asShipped.isNotEmpty())
            assertEquals("wait on at $speed m/s", asShipped, replay(speed, notDriving, urgentUnconfidentWaitEnabled = true).ledger)
        }
    }

    /** What Settings → Alerts says under "Hold the all-clear in corners" for
     *  such a radar: a turn holds the all-clear, and holds back no beep for a
     *  car first seen close. */
    @Test
    fun turningHoldsTheAllClearAndNoBeepForACarFirstSeenClose() {
        val straight = replay().ledger
        val turning = replay(turnState = TurnStateDecider.State.TURNING)
        assertEquals(emptyList<String>(), turning.gates.filter { "# gate suppress " in it })
        assertTrue("no all-clear mid-turn: ${turning.ledger}", turning.ledger.none { it.endsWith(" Clear") })
        val beforeTheFirstClear = straight.takeWhile { !it.endsWith(" Clear") }
        assertEquals(beforeTheFirstClear, turning.ledger.take(beforeTheFirstClear.size))
    }

    // ── the ride record ──────────────────────────────────────────────────

    @Test
    fun theRideRecordCountsVehiclesAndInventsNoLateralOrClosingFigure() {
        var clock = 0L
        val decoder = RadarV1Decoder(nowMs = { clock })
        val detector = ClosePassDetector()
        val stats = RideStatsAccumulator(nowMsProvider = { clock }, monoMsProvider = { clock })
        val cfg = ClosePassDetector.Config(
            enabled = true,
            riderSpeedFloorMs = 0f,
            closingSpeedFloorMs = 1f,
            emitMinRangeXM = 3.0f,
            minFramesToArm = 1,
        )
        var previous: RadarState? = null
        for ((ms, bytes) in loadV1Fixture()) {
            clock = ms
            val state = decoder.feed(bytes) ?: decoder.currentState()
            // The bus drops a state equal to the one it holds.
            if (state == previous) continue
            previous = state
            val counting = state.source.hasLateral && state.bikeSpeedMs != null
            stats.observeFrame(state, counting, TurnStateDecider.State.IDLE)
            // A rider speed supplied from elsewhere, so the detector cannot
            // simply bail for want of one.
            detector.decide(state.vehicles, state.bikeSpeedMs ?: 5f, clock, cfg).forEach { stats.observeClosePass(it) }
        }
        val snap = stats.snapshot()
        assertEquals("seconds with traffic in view", 104L, snap.exposureSeconds)
        assertEquals("vehicles detected behind", 15, snap.overtakesTotal)
        assertEquals(0, snap.closePassCount)
        assertEquals(false, snap.closePassesCounted)
        assertNull("no closing speed, so no peak", snap.peakClosingKmh)
        assertNull("no lateral channel, so no passed figure", snap.vehiclesPassed)
    }

    companion object {
        /** The fixture's payloads, each with its relative time. */
        internal fun loadV1Fixture(): List<Pair<Long, ByteArray>> {
            val stream = RadarV1ReplayTest::class.java.classLoader!!.getResourceAsStream("replay-fixture-v1.txt")
                ?: error("replay-fixture-v1.txt missing from test resources")
            return stream.bufferedReader().useLines { lines ->
                lines
                    .filter { it.isNotBlank() && !it.startsWith("#") }
                    .map { line -> line.split(' ', limit = 2).let { (ms, hex) -> ms.toLong() to hex.hexToBytes() } }
                    .toList()
            }
        }

        // Generated by -Pbikeradar.cueLedgerRecord=true. Do not hand-edit;
        // regenerate and cite the diff.
        internal val V1_GOLDEN: List<String> = listOf(
            "7739 Beep(1)",
            "11966 Clear",
            "12423 Beep(1)",
            "13952 Beep(2)",
            "15566 Beep(3)",
            "21873 Beep(1)",
            "23851 Beep(2)",
            "28894 Beep(3)",
            "35373 Clear",
            "59221 Beep(1)",
            "60568 Beep(2)",
            "63815 Beep(3)",
            "69843 Clear",
            "94478 Beep(1)",
            "95181 Beep(2)",
            "96712 Beep(3)",
            "101601 Beep(3)",
            "109498 Clear",
            "131642 Beep(3)",
            "136050 Beep(3)",
            "144959 Beep(2)",
            "149283 Beep(3)",
            "155941 Beep(3)",
            "163139 Beep(3)",
            "169711 Clear",
        )

        // The same fixture with eBike data saying the rider is stopped: the
        // beeps are held at the stop and only the all-clears sound.
        private val EBIKE_STOPPED_GOLDEN: List<String> = listOf(
            "11966 Clear",
            "35373 Clear",
            "69843 Clear",
            "109498 Clear",
            "169711 Clear",
        )
    }
}
