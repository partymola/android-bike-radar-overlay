// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The safety argument for letting the legacy stream reach the alert path.
 *
 * That stream carries range and nothing else: no closing speed, no lateral
 * position, no rider speed. [RadarV1Decoder] therefore writes two zeroes, and
 * a zero is indistinguishable from a real measurement to every consumer
 * downstream. These tests are the reason that is safe, and they pin BOTH
 * halves: the cues that must still work on range alone, and the cues that must
 * never fire without the data they are defined on.
 *
 * If one of these goes red, the honest fix is almost never to change the test.
 * It is that something downstream started reading a zero as a measurement.
 *
 * Expected values are literals rather than references to production
 * constants, so a constant moving the wrong way fails here instead of
 * agreeing with itself.
 */
class RadarV1SafetyTest {

    /** `[seq][vid, dist, flag]` with the present bit set on each vid. */
    private fun threat(vararg idDist: Pair<Int, Int>): ByteArray {
        val out = mutableListOf<Byte>(0x02)
        idDist.forEach { (id, dist) ->
            out += (0x80 or id).toByte()
            out += dist.toByte()
            out += 0x00
        }
        return out.toByteArray()
    }

    private fun decoderAt(t: () -> Long) = RadarV1Decoder(nowMs = t)

    // ── what the stream CAN drive ──────────────────────────────────────────

    @Test
    fun decodesRangeAndTrackIdFromAThreatPacket() {
        val state = decoderAt { 1_000L }.feed(threat(3 to 42, 5 to 17))
        assertNotNull("a threat packet must produce a state", state)
        assertEquals(DataSource.V1, state!!.source)
        // Sorted nearest-first, which is what every tier consumer assumes.
        assertEquals(listOf(17, 42), state.vehicles.map { it.distanceM })
        assertEquals(listOf(5, 3), state.vehicles.map { it.id })
    }

    @Test
    fun aHeartbeatAgesTracksOutSoTheLaneGoesClear() {
        var now = 1_000L
        val d = decoderAt { now }
        assertNotNull(d.feed(threat(1 to 20)))
        now += 2_001L
        val state = d.feed(byteArrayOf(0x12))
        assertNotNull("ageing a track out is a visible change", state)
        assertTrue("the lane must read clear once the track ages out", state!!.isClear)
    }

    @Test
    fun aTrackIsHeardOnTheThreatPacketThatCarriedIt() {
        // A track the packet does not mention is held, not heard.
        var now = 1_000L
        val d = decoderAt { now }
        d.feed(threat(1 to 20))
        now = 1_500L
        val state = d.feed(threat(2 to 30))!!
        assertEquals(mapOf(1 to 1_000L, 2 to 1_500L), state.vehicles.associate { it.id to it.heardAtMs })
    }

    // ── what it must NOT be able to drive ──────────────────────────────────

    @Test
    fun everyTrackIsMarkedLateralUnknown() {
        // Close-pass detection skips these frames outright. Without the flag,
        // lateralPos 0f reads as a nil-clearance pass on every single track.
        val state = decoderAt { 1_000L }.feed(threat(1 to 12, 2 to 30))!!
        assertTrue(
            "every legacy track must declare its lateral unknown",
            state.vehicles.all { it.lateralUnknown },
        )
    }

    @Test
    fun closingSpeedIsZeroSoNoClosingGateCanArm() {
        val state = decoderAt { 1_000L }.feed(threat(1 to 5))!!
        val v = state.vehicles.single()
        assertEquals(0f, v.speedMs, 0f)
        // The gates are all of the form `speedMs <= -floor` for a POSITIVE
        // floor, so zero fails them. Asserted at the literal boundaries the
        // urgent cue and close-pass detection actually use.
        assertTrue("must not clear a 6 m/s closing floor", v.speedMs > -6f)
        assertTrue("must not clear a 10 m/s closing floor", v.speedMs > -10f)
    }

    /**
     * The full-screen red border cannot appear on this stream.
     *
     * The README states that to every non-820 rider as a plain limitation, so
     * it is a published claim with a test behind it rather than an assertion.
     * [RadarOverlayView] draws the border on `closingKmh >= bands.redKmh`, and
     * the comment beside that condition warns off re-keying it on
     * `ThreatLevel.DANGER` while noting that nothing pins a border meant not
     * to appear. This is that pin.
     *
     * Both sides come from production, and from DIFFERENT places: the left
     * from the decoder, the right from the band functions the view scores
     * against. That is not a constant asserted against itself, and it is what
     * makes the test able to fail - a red band moved to zero reds it here.
     * Asserting `0 < 50` against a literal could not: once `closingKmh == 0`
     * is established, no change to production code can move a literal.
     * `RadarThreatRenderTest` anchors the band values themselves against
     * literals, so the two tests compose into the whole guarantee.
     *
     * The second half reads the view's source, because the first half proves
     * the PREMISE and not the sentence. Re-keying the border on
     * `ThreatLevel.DANGER` - the one refactor the comment beside it warns
     * against by name - leaves every numeric assertion here green while the
     * README's claim becomes false for every non-820 rider.
     */
    @Test
    fun theDangerBorderCanNeverFireOnLegacyData() {
        val v = decoderAt { 1_000L }.feed(threat(1 to 3))!!.vehicles.single()
        assertEquals("a legacy track reports no closing speed", 0, v.closingKmh)

        assertTrue(
            "must sit below the fixed red band",
            v.closingKmh < FIXED_SPEED_BANDS.redKmh,
        )
        // Red is `30 + bikeKmh` coerced at 20, so a STOPPED rider gives the
        // lowest value the border is ever scored against. Measured, not read
        // off the expression: the coerce floor is unreachable for any
        // non-negative speed, so that lowest value is 30 rather than 20, and
        // mutating the floor alone leaves this green.
        assertTrue(
            "must sit below the adaptive red band for a stopped rider",
            v.closingKmh < adaptiveSpeedBands(0).redKmh,
        )

        val view = RepoFiles.mainSource("RadarOverlayView.kt").readText()
        assertTrue(
            "the border is no longer scored on closing speed, so a range-only " +
                "radar could raise it and the README's claim is false",
            view.contains("it.closingKmh >= bands.redKmh"),
        )
    }

    private val closePassCfg = ClosePassDetector.Config(
        enabled = true,
        riderSpeedFloorMs = 0f,
        closingSpeedFloorMs = 6f,
        emitMinRangeXM = 1.0f,
    )

    /** Drive a full approach, 40 m down to 2 m. On a V2 stream with real
     *  lateral data this shape is a textbook close pass. */
    private fun runApproach(bikeSpeedMs: Float?): Int {
        val detector = ClosePassDetector()
        var now = 1_000L
        val d = decoderAt { now }
        var emitted = 0
        for (dist in 40 downTo 2) {
            now += 100L
            val state = d.feed(threat(1 to dist)) ?: continue
            emitted += detector.decide(state.vehicles, bikeSpeedMs, now, closePassCfg).size
        }
        return emitted
    }

    @Test
    fun closePassDetectionNeverArmsOnLegacyTracks() {
        // The real case: a legacy state carries no rider speed, and decide()
        // returns immediately on a null.
        assertEquals("the legacy stream must never emit a close pass", 0, runApproach(null))
    }

    @Test
    fun closePassStaysClosedEvenIfRiderSpeedIsSuppliedFromElsewhere() {
        // The load-bearing one. The test above passes for a reason that could
        // evaporate: if rider speed ever arrives from another source (a phone
        // GPS, an eBike), decide() would no longer short-circuit. Three things
        // then hold the line, each sufficient alone: the closing-speed floor,
        // the lateral-unknown skip, and the raw-zero skip, which a legacy track
        // also trips since its rangeXmRaw is 0f. No legacy input can separate
        // them, so this proves them together rather than one at a time.
        assertEquals(
            "close-pass must stay closed on range-only data even with a rider speed",
            0,
            runApproach(8f),
        )
    }

    @Test
    fun aLegacyStateCarriesNoRiderSpeed() {
        // The rider-speed gate reads RadarState.bikeSpeedMs. The stream has no
        // device-status frame, so it must stay null rather than default to a
        // number a gate could clear.
        val state = decoderAt { 1_000L }.feed(threat(1 to 10))!!
        assertNull(state.bikeSpeedMs)
    }

    // ── through the real decider, which is what the claim is about ─────────

    /**
     * Drive a legacy approach through the real [AlertDecider] and collect
     * every cue.
     *
     * The tests above pin what the DECODER emits. That is not the same claim:
     * "the awareness tiers still work and the urgent cue cannot fire" is a
     * statement about the decider, and asserting `speedMs > -6f` would stay
     * green if the decider's own gate were ever loosened to `speedMs <= 0`.
     */
    private fun cuesForLegacyApproach(
        bikeSpeedMs: Float?,
        bikeNotDriving: Boolean? = null,
    ): List<AlertDecider.Event> {
        val decider = AlertDecider()
        val cues = mutableListOf<AlertDecider.Event>()
        var now = 1_000L
        val d = decoderAt { now }
        for (dist in 40 downTo 2) {
            // Two packets per range, so tracks clear the decider's
            // sustain-frames debounce the way a real stream would.
            repeat(2) {
                now += 120L
                val state = d.feed(threat(1 to dist)) ?: return@repeat
                cues += decider.decide(
                    vehicles = state.vehicles,
                    alertMaxM = 20,
                    nowMs = now,
                    bikeSpeedMs = bikeSpeedMs,
                    bikeNotDriving = bikeNotDriving,
                )
            }
        }
        return cues
    }

    @Test
    fun awarenessBeepsDoFireOnLegacyData() {
        // The feature's whole point: a rider on this hardware was shown and
        // told nothing at all. Without this, someone copying the close-pass
        // `lateralUnknown` skip into the tier path would silence every legacy
        // rider with the entire suite still green.
        val cues = cuesForLegacyApproach(bikeSpeedMs = 8f)
        assertTrue(
            "a closing legacy track must raise at least one awareness beep, got: $cues",
            cues.any { it is AlertDecider.Event.Beep },
        )
    }

    @Test
    fun theUrgentCueNeverFiresOnLegacyDataEvenWhenTheRiderIsStationary() {
        // The stationary rider is the case that ARMS the imminent-impact
        // override, so it is the one where only the closing-speed floor is
        // left holding the line. Rider speed is supplied from elsewhere, as an
        // eBike would, so the decider cannot simply bail for want of a speed.
        val cues = cuesForLegacyApproach(bikeSpeedMs = 0f, bikeNotDriving = true)
        assertTrue(
            "range-only data must never raise the urgent cue, got: $cues",
            cues.none { it is AlertDecider.Event.UrgentApproach },
        )
    }

    /**
     * A car held 10 m back for four threat packets, then heartbeats only, one
     * payload every [cadenceMs]. Each payload is decided as the legacy loop
     * publishes it, the decoder's state when it changed and its current state
     * when it did not. Returns when each all-clear sounded.
     */
    private fun legacyAllClearTimes(cadenceMs: Long, untilMs: Long): List<Long> {
        val decider = AlertDecider()
        var now = 0L
        val d = decoderAt { now }
        val clears = mutableListOf<Long>()
        var seq = 0
        while (now <= untilMs) {
            val payload = if (now < 4 * cadenceMs) threat(1 to 10) else byteArrayOf(((seq++ and 0x0F) shl 4 or 0x02).toByte())
            val state = d.feed(payload) ?: d.currentState()
            if (decider.decide(state.vehicles, alertMaxM = 20, nowMs = now) == AlertDecider.Event.Clear) clears += now
            now += cadenceMs
        }
        return clears
    }

    @Test
    fun theAllClearSoundsOnTheHeartbeatTwoSecondsAfterTheTrackAgesOut() {
        // At the protocol notes' observed heartbeat rate, about 7 Hz. The last
        // threat packet is at 429, the track ages out on the heartbeat at 2431,
        // and the grace ends on the one at 4433.
        assertEquals(listOf(4_433L), legacyAllClearTimes(cadenceMs = 143L, untilMs = 10_000L))
    }

    @Test
    fun aLegacyUnitUpdatingLessOftenThanTheGraceBoundGetsNoAllClear() {
        // A stated limit, not a goal: every 900 ms gap restarts the grace, so
        // the all-clear never sounds on such a unit.
        assertEquals(emptyList<Long>(), legacyAllClearTimes(cadenceMs = 900L, untilMs = 20_000L))
    }

    // ── which records become tracks, and which are skipped ─────────────────

    private fun tracksIn(vararg payload: Int): List<Pair<Int, Int>>? = decoderAt { 1_000L }
        .feed(ByteArray(payload.size) { payload[it].toByte() })
        ?.vehicles
        ?.map { it.id to it.distanceM }

    @Test
    fun sentinelAndPlaceholderRecordsAreSkippedAndVid0xFDIsATrack() {
        // vid 0x00 placeholder, vid without the present bit, and a 0xFF
        // "far/uncertain" distance are skipped; the vid 0xFD record, second
        // in the packet at 10 m, is track 125.
        assertEquals(
            listOf(125 to 10),
            tracksIn(0x02, 0x00, 10, 0x00, 0xFD, 10, 0x00, 0x7F, 10, 0x00, 0x81, 0xFF, 0x00),
        )
    }

    @Test
    fun aThreatPacketWhoseRecordsAreAllSkippedChangesNothing() {
        assertNull(tracksIn(0x02, 0xFD, 0, 0x00, 0x00, 10, 0x00, 0x7F, 10, 0x00, 0x81, 0xFF, 0x00))
    }

    @Test
    fun aVid0xFDRecordFirstAtZeroMetresWithFlag0IsSkippedAndTheRestOfThePacketDecodes() {
        assertEquals(listOf(1 to 20), tracksIn(0x02, 0xFD, 0, 0x00, 0x81, 20, 0x00))
    }

    @Test
    fun aVid0xFDRecordFirstAtZeroMetresWithFlag1IsATrack() {
        assertEquals(listOf(125 to 0, 1 to 20), tracksIn(0x02, 0xFD, 0, 0x01, 0x81, 20, 0x00))
    }

    @Test
    fun aVid0xFDRecordSecondInThePacketAtZeroMetresWithFlag0IsATrack() {
        assertEquals(listOf(125 to 0, 1 to 20), tracksIn(0x02, 0x81, 20, 0x00, 0xFD, 0, 0x00))
    }

    @Test
    fun aVid0xFDRecordFirstPastZeroMetresWithFlag0IsATrack() {
        assertEquals(listOf(125 to 1, 1 to 20), tracksIn(0x02, 0xFD, 1, 0x00, 0x81, 20, 0x00))
    }

    @Test
    fun aVid0xFDRecordSecondBehindASkippedRecordIsATrack() {
        // "First" is the position in the packet, not the first record accepted.
        assertEquals(listOf(125 to 0, 1 to 20), tracksIn(0x02, 0x00, 10, 0x00, 0xFD, 0, 0x00, 0x81, 20, 0x00))
    }

    @Test
    fun aVid0xFDRecordInTheSkippedShapeDoesNotRefreshTrack125() {
        var now = 1_000L
        val d = decoderAt { now }
        assertEquals(listOf(125 to 1), d.feed(byteArrayOf(0x02, 0xFD.toByte(), 1, 0x00))?.vehicles?.map { it.id to it.distanceM })
        now = 1_500L
        assertNull(d.feed(byteArrayOf(0x12, 0xFD.toByte(), 0, 0x00)))
        // 2001 ms after the 1 m record, not after the skipped one.
        now = 3_001L
        assertEquals(emptyList<Pair<Int, Int>>(), d.feed(byteArrayOf(0x22))?.vehicles?.map { it.id to it.distanceM })
    }

    @Test
    fun aPacketOfTheRightLengthButTheWrongTypeIsNotReadAsTargets() {
        // The length rule alone (1 + 3N) accepts any packet family whose
        // length happens to fit, and this hardware is precisely the hardware
        // nobody has a capture of - so an unknown family is likely, not
        // hypothetical. Misparsed, its bytes become a vehicle at whatever
        // range they imply, and the born-close ghost filter cannot catch it
        // because legacy tracks carry no birth distance. The low nibble is the
        // spec's own type tag and one comparison.
        val d = decoderAt { 1_000L }
        // Same shape as a threat packet, type nibble 3 instead of 2.
        assertNull(
            "only a type-2 packet may be read as targets",
            d.feed(byteArrayOf(0x03, 0x81.toByte(), 10, 0x00)),
        )
    }

    @Test
    fun aMalformedLengthDoesNotThrow() {
        val d = decoderAt { 1_000L }
        // 5 bytes: not a heartbeat, not 1+3N, not a sector packet.
        assertNull(d.feed(byteArrayOf(0x02, 0x81.toByte(), 10, 0x00, 0x00)))
    }

    // ── the session tally, which is the only report a remote rider can send ──

    @Test
    fun theTallySeparatesTheWaysThisStreamCanFail() {
        // Four outcomes present identically from outside the app: the link is
        // up and no targets appear. Only these counts tell them apart, and on
        // hardware nobody here owns that is the whole diagnostic.
        val d = decoderAt { 1_000L }

        // Empty road: heartbeats only.
        d.feed(byteArrayOf(0x02))
        d.feed(byteArrayOf(0x02))
        assertEquals("frames=2 hb=2 threat=0 rec=0 split=0 unparsed=0", d.sessionTally(frames = 2))

        // A packet family this decoder does not recognise: right length, wrong
        // type nibble, so it is unparsed rather than a threat packet.
        d.feed(byteArrayOf(0x03, 0x81.toByte(), 10, 0x00))
        assertEquals("frames=3 hb=2 threat=0 rec=0 split=0 unparsed=1", d.sessionTally(frames = 3))

        // A threat packet whose every record hits a sentinel: parsed, accepted
        // nothing. Indistinguishable from the empty road without `threat`.
        d.feed(byteArrayOf(0x02, 0x00, 10, 0x00))
        assertEquals("frames=4 hb=2 threat=1 rec=0 split=0 unparsed=1", d.sessionTally(frames = 4))

        // And a real one.
        d.feed(threat(1 to 20))
        assertEquals("frames=5 hb=2 threat=2 rec=1 split=0 unparsed=1", d.sessionTally(frames = 5))
    }

    @Test
    fun endingASessionClearsTheTally() {
        // reset() is what ends a session, so a decoder reused across two would
        // otherwise report the first session's counts against the second.
        val d = decoderAt { 1_000L }
        // Two cars on sibling ids, so every count is non-zero before the reset.
        d.feed(byteArrayOf(0x02, 0x81.toByte(), 20, 0x00, 0xC1.toByte(), 40, 0x00))
        d.feed(byteArrayOf(0x02))
        d.feed(byteArrayOf(0x03, 0x81.toByte(), 10, 0x00))
        assertEquals("frames=3 hb=1 threat=1 rec=2 split=1 unparsed=1", d.sessionTally(frames = 3))
        d.reset()

        assertEquals("frames=0 hb=0 threat=0 rec=0 split=0 unparsed=0", d.sessionTally(frames = 0))
    }

    // ── the ride record, where a zero would be published as a measurement ──

    /** Run a legacy approach through the accumulator and snapshot it. */
    private fun legacyRideStats(): RideStatsSnapshot {
        var mono = 10_000L
        val stats = RideStatsAccumulator(nowMsProvider = { 1_700_000_000_000L }, monoMsProvider = { mono })
        var now = 1_000L
        val d = decoderAt { now }
        for (dist in 30 downTo 4) {
            now += 100L
            mono += 100L
            d.feed(threat(1 to dist))?.let { stats.observeFrame(it, 6f, counting = false, turnState = TurnStateDecider.State.IDLE) }
        }
        return stats.snapshot()
    }

    @Test
    fun aLegacyRideStillGetsAVehicleCount() {
        // The whole-source skip, pointed the wrong way. Every legacy track is
        // lateralUnknown, so a skip that keys on that flag alone drops every
        // vehicle of every frame - and the rider ends a real commute holding a
        // ride record of zeroes that reads as a quiet ride rather than as data
        // the radar could not supply.
        assertEquals("one tracked vehicle over the approach", 1, legacyRideStats().overtakesTotal)
    }

    @Test
    fun aLegacyRideRecordsNoLateralClearance() {
        // The other direction, and the one that publishes a falsehood: with no
        // lateral channel every lateralPos is 0f, so an unguarded extremum
        // writes a 0.0 m clearance into ride history and into Home Assistant -
        // a rider's tightest-pass record inventing a vehicle that shaved them.
        // Null is the honest value for "never measured".
        assertNull(legacyRideStats().minLateralClearanceM)
    }

    @Test
    fun aLegacyRideAccruesExposureTime() {
        // The load-bearing one for a legacy rider's ride record, and the least
        // obvious. With no eBike, distance integrates bikeSpeedMs, which is
        // null on this source, so it stays 0 km; close passes are structurally
        // impossible. That leaves exposure as the ONLY non-zero quantity such a
        // ride produces (with an eBike, the distance comes from the bike's
        // speed) - and it is what RideSummaryNotificationDecider reads to
        // decide the ride was worth recording at all. Let the frame gate treat
        // lateralUnknown as a bad frame here rather than as a source without
        // lateral, and every legacy commute silently produces no summary and
        // no history row, with the whole suite green.
        var mono = 10_000L
        val stats = RideStatsAccumulator(nowMsProvider = { 1_700_000_000_000L }, monoMsProvider = { mono })
        val d = decoderAt { 1_000L }
        stats.observeFrame(d.feed(threat(1 to 20))!!, 6f, counting = false, turnState = TurnStateDecider.State.IDLE)
        mono += 2_000L
        stats.observeFrame(
            RadarState(vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f, lateralUnknown = true, heardAtMs = 1_100L, bornAtMs = 1_000L)), timestamp = 1_100L, source = DataSource.V1),
            6f,
            counting = false,
            turnState = TurnStateDecider.State.IDLE,
        )

        assertEquals("two seconds of observed traffic", 2L, stats.snapshot().exposureSeconds)
    }

    @Test
    fun aLegacyRideRecordsNoPeakClosingSpeed() {
        // Same class: the decoder writes 0 m/s, and the peak-closing extremum
        // only takes strictly-negative speeds, so nothing is recorded. Pinned
        // because a mutant relaxing that comparison to `<= 0` would publish a
        // measured "peak closing 0 km/h" for a ride full of overtakes.
        assertNull(legacyRideStats().peakClosingKmh)
    }
}
