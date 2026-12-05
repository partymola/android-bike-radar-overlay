// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [RadarV2Decoder]. Packet byte layout (9 bytes per target):
 *   [0]    tid uint8
 *   [1]    class uint8  (36=CLASS_LARGE=TRUCK, else CAR, CLASS_FAINT included)
 *   [2..4] 24-bit little-endian packed range field:
 *            bits 0..10  = rangeX (11-bit signed, x0.1 m)
 *            bits 11..23 = rangeY (13-bit signed, x0.1 m)
 *          Positive rangeY = behind the bike (rear radar typical case);
 *          negative = post-overtake (target now ahead of the rider).
 *   [5]    length class template
 *   [6]    width class template
 *   [7]    speedY int8   x0.5 m/s (negative = approaching)
 *   [8]    speedX int8   x0.5 m/s; raw 0x80 = sentinel "no lateral velocity"
 *
 * Header bytes prepended to all target packets: 0x02 0x00 (non-status,
 * non-device-status). See PROTOCOL.md in the bike-radar-docs sibling repo
 * for the full spec.
 */
class RadarV2DecoderTest {

    private var now = 1_000L
    private val decoder = RadarV2Decoder(nowMs = { now })

    // ── basic snapshot ───────────────────────────────────────────────────────

    @Test fun singleTargetReturnsSnapshot() {
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE)))
        assertNotNull("target frame should emit a snapshot", state)
        assertEquals(1, state!!.vehicles.size)
        assertEquals(DataSource.V2, state.source)
    }

    @Test fun emptyTargetFrameReturnsSnapshotForLiveness() {
        // Even an empty target frame (zero targets, non-status header) must emit
        // a snapshot so RadarState.timestamp reflects V2 liveness and the
        // data-source label shows V2 rather than "none". The alert decider
        // runs on published frames only, so on an empty road these are what
        // the all-clear's grace is timed on.
        val state = decoder.feed(emptyPacket())
        assertNotNull("empty target frame must emit a snapshot for liveness", state)
        assertTrue("and it reads as an empty road", state!!.isClear)
    }

    @Test fun shortPayloadReturnsNullWhenNoTracks() {
        // A runt packet below HEADER_SIZE with nothing to prune yields null:
        // no header to decode and no stale track to flush.
        val state = decoder.feed(byteArrayOf(0x00)) // 1 byte < HEADER_SIZE
        assertNull("sub-header runt with no tracks should return null", state)
    }

    @Test fun shortPayloadEmitsSnapshotWhenItPrunesAStaleTrack() {
        // A runt packet (below HEADER_SIZE) can't decode a header, but it
        // still ages the clock: if a stale track is pruned by the arrival,
        // a snapshot must be emitted so the overlay clears. This is the
        // pruneStale-true branch of the sub-header early return.
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, speedYhalf = -50)))
        now += RadarV2Decoder.STALE_MOVING_MS + 200
        val state = decoder.feed(byteArrayOf(0x00)) // 1 byte < HEADER_SIZE
        assertNotNull("runt packet must emit a snapshot when it prunes a stale track", state)
        assertTrue("the pruned-empty snapshot must be a clear", state?.isClear == true)
    }

    // ── status frames ────────────────────────────────────────────────────────

    @Test fun statusFrameReturnsNullWhenNoStaleTracks() {
        val state = decoder.feed(byteArrayOf(0x01, 0x00)) // STATUS_FRAME_BIT
        assertNull("status frame with no tracks should return null", state)
    }

    @Test fun deviceStatusFrameAlwaysEmitsSnapshot() {
        // Always emit a snapshot so bikeSpeedMs propagates downstream even
        // when no targets are present.
        val state = decoder.feed(fullStatus(rawSpeed = 0))
        assertNotNull("device-status frame must always emit a snapshot", state)
        assertEquals(0f, state!!.bikeSpeedMs!!, 0f)
    }

    @Test fun statusFramePrunesStaleMovingTrack() {
        // Approaching at -25 m/s (speedYhalf=-50) classifies the track as moving.
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, speedYhalf = -50)))
        now += RadarV2Decoder.STALE_MOVING_MS + 200
        val state = decoder.feed(byteArrayOf(0x01, 0x00))
        assertTrue("status frame must age out stale moving tracks", state?.isClear == true)
    }

    // ── stale-window logic ───────────────────────────────────────────────────

    @Test fun movingTrackDropsAfterShortWindow() {
        // Approaching at -25 m/s (speedYhalf=-50) classifies the track as moving.
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, speedYhalf = -50)))

        now += RadarV2Decoder.STALE_MOVING_MS + 200
        val dropped = decoder.feed(emptyPacket())
        assertTrue("moving track should drop after STALE_MOVING_MS", dropped?.isClear == true)
    }

    @Test fun parkedTrackSurvivesLongDropout() {
        decoder.feed(packet(target(tid = 7, rangeY = 80, cls = RadarV2Decoder.CLASS_MODERATE)))
        // No frames reference this target for 4 s (Doppler dropout at traffic light).
        // Empty target frame (non-status header + 0 targets) always emits a snapshot
        // for liveness, but the parked vehicle must still be in the snapshot.
        now += 4_000
        val midpoint = decoder.feed(emptyPacket())
        assertNotNull("empty frame always emits snapshot", midpoint)
        assertEquals(1, decoder.tracksForTest().size)

        now += 1_500
        val dropped = decoder.feed(emptyPacket())
        assertTrue("parked track should drop after STALE_PARKED_MS", dropped?.isClear == true)
    }

    // ── vehicle properties ───────────────────────────────────────────────────

    @Test fun rangeYMapsToDistanceM() {
        // rangeY raw=50 -> 5.0 m, rounds to 5
        val state = decoder.feed(packet(target(tid = 1, rangeY = 50, cls = RadarV2Decoder.CLASS_MODERATE)))
        assertEquals(5, state!!.vehicles.single().distanceM)
    }

    @Test fun positiveRangeXIsPositiveLateral() {
        // rangeX raw=+15 -> +1.5 m, lateral = 1.5/3.0 = 0.5
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = 15)))
        val lat = state!!.vehicles.single().lateralPos
        assertTrue("positive rangeX should give positive lateralPos", lat > 0f)
        assertEquals(0.5f, lat, 0.01f)
    }

    @Test fun negativeRangeXIsNegativeLateral() {
        // rangeX raw=-10 -> -1.0 m, lateral = -1.0/3.0 = -0.333
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -10)))
        val lat = state!!.vehicles.single().lateralPos
        assertTrue("negative rangeX must give negative lateralPos", lat < 0f)
    }

    @Test fun lateralPositionClampsAtPlusOne() {
        // rangeX raw=+40 -> 4.0 m > LATERAL_FULL_M(3.0) -> clamp to +1.0
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = 40)))
        assertEquals(1f, state!!.vehicles.single().lateralPos, 0.0001f)
    }

    @Test fun lateralPositionClampsAtMinusOne() {
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -40)))
        assertEquals(-1f, state!!.vehicles.single().lateralPos, 0.0001f)
    }

    @Test fun rightMountOffsetRecentresDirectlyBehindTarget() {
        // Radar mounted 20 cm right of centre: a car directly behind the bike
        // reads ~20 cm left of the radar (raw rangeX -2 -> -0.2 m). The +20 cm
        // correction brings it back to centre (lateralPos ~0).
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 20)
        val state = d.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -2)))
        assertEquals(0f, state!!.vehicles.single().lateralPos, 0.001f)
    }

    @Test fun leftMountOffsetRecentresDirectlyBehindTarget() {
        // Radar 20 cm LEFT of centre: a centred car reads ~20 cm right of the
        // radar (raw +2 -> +0.2 m); the -20 cm correction recentres it.
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = -20)
        val state = d.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = 2)))
        assertEquals(0f, state!!.vehicles.single().lateralPos, 0.001f)
    }

    @Test fun mountOffsetShiftsBoresightTargetToTheMountSide() {
        // A target on the radar's own boresight (raw rangeX 0) is physically to
        // the mount side of the bike; a 15 cm right mount renders it +0.15 m
        // right (lateralPos = 0.15 / 3.0 = 0.05).
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 15)
        val state = d.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = 0)))
        assertEquals(0.05f, state!!.vehicles.single().lateralPos, 0.001f)
    }

    @Test fun zeroOffsetLeavesLateralUnchanged() {
        // Default (centred) mount: rangeX raw +15 -> +1.5 m -> lateral 0.5, no shift.
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 0)
        val state = d.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = 15)))
        assertEquals(0.5f, state!!.vehicles.single().lateralPos, 0.001f)
    }

    @Test fun mountOffsetLeavesBehindDistanceUnchanged() {
        // A lateral mount offset is a sideways shift; the behind-distance the
        // app alerts on is rangeY (longitudinal), measured parallel to the bike
        // axis, so it is identical from the radar or the bike centre. Only
        // rangeX shifts. Same target, two mounts, same distanceM.
        val centred = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 0)
            .feed(packet(target(tid = 1, rangeY = 150, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -8)))!!
            .vehicles.single().distanceM
        val rightMount = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 20)
            .feed(packet(target(tid = 1, rangeY = 150, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -8)))!!
            .vehicles.single().distanceM
        assertEquals("lateral mount offset must not change the behind distance", centred, rightMount)
    }

    @Test fun rightMountCorrectsOverstatedLeftClearance() {
        // Right-mounted radar over-states a left-passing car's side clearance:
        // a car reads 0.8 m left of the RADAR (raw -8). A +20 cm correction
        // restores the bike-frame clearance: -0.8 + 0.2 = -0.6 m -> lateralPos
        // -0.6 / 3.0 = -0.2.
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 20)
        val lat = d.feed(packet(target(tid = 1, rangeY = 60, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -8)))!!
            .vehicles.single().lateralPos
        assertEquals(-0.2f, lat, 0.001f)
    }

    @Test fun mountOffsetNotReappliedOnLateralUnknownCarryForward() {
        // The lateral-unknown carry-forward reuses the PREVIOUS (already-
        // corrected) lateralPos, so the mount offset must not be added twice.
        // Left mount -15 cm: frame 1 rangeX raw 24 (2.4 m) -> 2.25 m corrected
        // -> lateralPos 0.75; frame 2 rxBits=0 at far range carries 0.75 forward
        // unchanged (a double-apply would yield 0.7).
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = -15)
        d.feed(packet(target(tid = 1, rangeY = 200, rangeX = 24)))
        val v = d.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))!!.vehicles.single()
        assertTrue("carry-forward must trigger lateral-unknown", v.lateralUnknown)
        assertEquals(0.75f, v.lateralPos, 0.001f)
    }

    @Test fun rangeXmCarriesUnclampedMetres() {
        // lateralPos saturates at +/-1.0 (+/-3 m); rangeXm must keep the
        // raw magnitude - the urgent lateral gates need to tell one lane
        // over (3 m) from a parallel street (12 m). Raw -120 = -12.0 m.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 150, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -120)))
        val v = state!!.vehicles.single()
        assertEquals(-1f, v.lateralPos, 0.0001f)
        assertEquals(-12f, v.rangeXm, 0.001f)
    }

    @Test fun rangeXmGetsTheMountOffsetCorrection() {
        // Same translation as lateralPos: raw -8 (-0.8 m) + 20 cm right
        // mount = -0.6 m in the bike frame.
        val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = 20)
        val v = d.feed(packet(target(tid = 1, rangeY = 60, cls = RadarV2Decoder.CLASS_MODERATE, rangeX = -8)))!!
            .vehicles.single()
        assertEquals(-0.6f, v.rangeXm, 0.001f)
    }

    @Test fun lateralUnknownCarryForwardKeepsUnclampedRangeXm() {
        // A track beyond the +/-3 m saturation that hits the
        // lateral-unknown sentinel must carry its RAW metres forward, not
        // the clamped lateralPos re-expanded (which would teleport a
        // 12 m-out track to the 3 m clamp boundary). lateralPos itself is
        // unchanged (clamping is idempotent).
        val dec = RadarV2Decoder(nowMs = { now })
        dec.feed(packet(target(tid = 1, rangeY = 200, rangeX = -120)))
        val v = dec.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))!!.vehicles.single()
        assertTrue("carry-forward must trigger lateral-unknown", v.lateralUnknown)
        assertEquals(-1f, v.lateralPos, 0.0001f)
        assertEquals(-12f, v.rangeXm, 0.001f)
    }

    @Test fun classFaintClassifiesAsCar() {
        // A faint return means low radar cross-section or low confidence,
        // not a small vehicle. Trucks read faint for several seconds of
        // approach. Default to CAR when uncertain; the class promotion
        // plus debounce upgrades to TRUCK as confidence grows.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_FAINT)))
        assertEquals(VehicleSize.CAR, state!!.vehicles.single().size)
    }

    @Test fun classFaintAltClassifiesAsCar() {
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_FAINT_ALT)))
        assertEquals(VehicleSize.CAR, state!!.vehicles.single().size)
    }

    @Test fun classLargeClassifiesAsTruck() {
        // The wire byte itself, not the constant: every other class maps to
        // CAR, so a wrong value here would silently lose every TRUCK.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = 36)))
        assertEquals(VehicleSize.TRUCK, state!!.vehicles.single().size)
    }

    @Test fun classModerateClassifiesAsCar() {
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE)))
        assertEquals(VehicleSize.CAR, state!!.vehicles.single().size)
    }

    // ── distance / sign encoding ─────────────────────────────────────────────

    @Test fun positiveRangeYIsBehindTheBike() {
        // Positive rangeY = target behind the bike (rear radar typical case).
        val state = decoder.feed(packet(target(tid = 1, rangeY = 10)))
        assertEquals(1, state!!.vehicles.single().distanceM)
        assertFalse(
            "positive rangeY must not be flagged isBehind (post-overtake)",
            state.vehicles.single().isBehind,
        )
    }

    @Test fun negativeRangeYIsAheadAfterOvertake() {
        // Negative rangeY = target has passed the bike and is now in front.
        // isBehind flips on a single frame (no debounce).
        val state = decoder.feed(packet(target(tid = 1, rangeY = -56)))
        val v = state!!.vehicles.single()
        assertEquals(6, v.distanceM)
        assertTrue("negative rangeY must flag isBehind on first frame", v.isBehind)
    }

    @Test fun behindFlagFlipsInstantlyAfterOvertake() {
        // Approaching from behind, then post-overtake: a single negative-rangeY
        // frame flips isBehind without any debounce.
        decoder.feed(packet(target(tid = 5, rangeY = 10, speedYhalf = -6)))
        now += 200
        val state = decoder.feed(packet(target(tid = 5, rangeY = -25, speedYhalf = -6)))
        assertTrue(
            "isBehind flips on the first negative-rangeY frame",
            state!!.vehicles.single().isBehind,
        )
    }

    @Test fun behindFlagClearsInstantlyOnPositiveRangeY() {
        // After committing isBehind, a single positive-rangeY frame clears it.
        decoder.feed(packet(target(tid = 5, rangeY = -25, speedYhalf = -6)))
        now += 200
        val state = decoder.feed(packet(target(tid = 5, rangeY = 5, speedYhalf = -6)))
        assertFalse(state!!.vehicles.single().isBehind)
    }

    @Test fun rangeYAtChannelEdgeDecodesAsBehind() {
        // The most-negative value in a 13-bit signed field is -4096 → 409.6 m
        // ahead. Pick -128 (12.8 m ahead) so distance fits a small int comfortably.
        val state = decoder.feed(packet(target(tid = 1, rangeY = -128)))
        val v = state!!.vehicles.single()
        assertTrue(v.isBehind)
        assertEquals(13, v.distanceM)
    }

    @Test fun extendedTailgaterStaysBehindBike() {
        // Sustained close-range behind-bike track (close tailgater) must stay
        // not-isBehind (i.e. NOT post-overtake) and within 5 m.
        val sequence = listOf(40, 30, 20, 25, 30, 20, 25, 35, 40)
        var lastState: RadarState? = null
        for (ry in sequence) {
            now += 100
            lastState = decoder.feed(packet(target(tid = 167, rangeY = ry)))
        }
        val v = lastState!!.vehicles.single()
        assertFalse("close-following positive-rangeY track must not be isBehind", v.isBehind)
        assertTrue("close-tailgater distance must stay <=5 m", v.distanceM <= 5)
    }

    @Test fun positiveRangeYApproachIsMonotonic() {
        val samples = listOf(100, 80, 60, 40, 20, 5)
        var lastDistance: Int? = null
        for (ry in samples) {
            now += 200
            val state = decoder.feed(packet(target(tid = 9, rangeY = ry)))
            val d = state!!.vehicles.single().distanceM
            val prev = lastDistance
            if (prev != null) {
                assertTrue(
                    "distance must decrease monotonically (was $prev, now $d)",
                    d <= prev + 1,
                )
            }
            lastDistance = d
        }
        assertTrue("final approach should be close", (lastDistance ?: 999) <= 1)
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun emptyPacket(): ByteArray = byteArrayOf(0x02, 0x00)

    /** The 6-byte device-status frame: header, a typical `05 00 00` body
     *  prefix, then the rider-speed byte at payload[5]. */
    private fun fullStatus(rawSpeed: Int): ByteArray = byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x00, rawSpeed.toByte())

    /** The 5-byte sparse device-status frame, body `01 00 00`: no speed byte. */
    private fun sparseStatus(): ByteArray = byteArrayOf(0x04, 0x00, 0x01, 0x00, 0x00)

    private fun packet(vararg targets: ByteArray): ByteArray = byteArrayOf(0x02, 0x00) + targets.fold(byteArrayOf()) { a, b -> a + b }

    /**
     * Builds a 9-byte target struct matching RadarV2Decoder's byte layout.
     * [rangeY] is the 13-bit signed rangeY value in 0.1 m units
     * (-4096..+4095, i.e. +-409.5 m). Positive = behind the bike (typical
     * for a rear radar); negative = ahead of bike (post-overtake).
     * [rangeX] is the 11-bit signed rangeX value (-1024..+1023, +-102.3 m).
     * They are packed into bytes [2..4] little-endian: bits 0..10 = rangeX,
     * bits 11..23 = rangeY.
     *
     * Bytes [5] and [6] default to the observed (16, 7) class-template tuple.
     * [speedXraw] is the raw byte[8] uint8 (0..255). Default 0x80 = the
     * radar's "no lateral velocity" sentinel.
     */
    private fun target(
        tid: Int,
        rangeY: Int,
        cls: Int = RadarV2Decoder.CLASS_MODERATE,
        rangeX: Int = 0,
        speedYhalf: Int = 0,
        speedXraw: Int = 0x80,
    ): ByteArray {
        require(rangeY in -4096..4095) { "rangeY must be -4096..4095, got $rangeY" }
        require(rangeX in -1024..1023) { "rangeX must be -1024..1023, got $rangeX" }
        require(speedXraw in 0..0xFF) { "speedXraw must be 0..0xFF, got $speedXraw" }
        val rxBits = rangeX and 0x7FF // 11 bits
        val ryBits = rangeY and 0x1FFF // 13 bits
        val packed = (ryBits shl 11) or rxBits // 24-bit packed
        val b2 = packed and 0xFF
        val b3 = (packed shr 8) and 0xFF
        val b4 = (packed shr 16) and 0xFF
        return byteArrayOf(
            tid.toByte(),
            cls.toByte(),
            b2.toByte(),
            b3.toByte(),
            b4.toByte(),
            16,
            7,
            speedYhalf.toByte(),
            speedXraw.toByte(),
        )
    }

    // ── longitudinal speed (byte[7]) ─────────────────────────────────────────

    @Test fun speedMsPreservesHalfQuantum() {
        // Raw -11 -> -5.5 m/s. Pre-migration code rounded this to -5 (Int);
        // Float preserves the radar's native 0.5 m/s LSB end-to-end.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, speedYhalf = -11)))
        assertEquals(-5.5f, state!!.vehicles.single().speedMs, 0f)
    }

    @Test fun speedMsZeroForRawZero() {
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, speedYhalf = 0)))
        assertEquals(0f, state!!.vehicles.single().speedMs, 0f)
    }

    @Test fun alongsideStationaryExcludesHalfQuantumApproach() {
        // Raw -3 -> -1.5 m/s. Under the Float gate (|speedMs| <= 1f) this
        // must NOT be flagged as stationary. Pins the half-LSB tightening
        // the migration brought to STATIONARY_SPEED_MS: pre-migration code
        // rounded raw -3 to -1 (Int), which passed |..| <= 1.
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s rider
        // First frame to establish firstSeen at stationary speed.
        decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10, speedYhalf = 0)))
        now += RadarV2Decoder.ALONGSIDE_MIN_DURATION_MS + 1
        // Second frame: now at -1.5 m/s. Must not dock.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10, speedYhalf = -3)))
        assertFalse(
            "real |closing| = 1.5 m/s must not count as stationary",
            state!!.vehicles.single().isAlongsideStationary,
        )
    }

    // ── lateral speed (byte[8]) ──────────────────────────────────────────────

    @Test fun positiveSpeedXIsRightward() {
        // raw=0x14 (+20) -> +10 m/s rightward.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, speedXraw = 0x14)))
        assertEquals(10, state!!.vehicles.single().speedXMs)
    }

    @Test fun negativeSpeedXIsLeftward() {
        // raw=0xEC (-20 as signed int8) -> -10 m/s leftward.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, speedXraw = 0xEC)))
        assertEquals(-10, state!!.vehicles.single().speedXMs)
    }

    @Test fun lateralVelocitySentinelDecodesAsNull() {
        // raw=0x80 sentinel means "no lateral velocity available".
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, speedXraw = 0x80)))
        assertNull(
            "0x80 sentinel must yield null speedXMs",
            state!!.vehicles.single().speedXMs,
        )
    }

    // ── lateral-unknown sentinel (rxBits=0 at far rangeY) ────────────────────

    @Test fun lateralUnknownFiresOnSnapFromSaturated() {
        // Frame 1: target saturated to the right (rangeX raw=30 -> 3.0 m,
        // lateralPos clamped to +1.0).
        decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 30)))
        // Frame 2: rxBits=0 at rangeY=20 m with prev saturated -> sentinel.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))
        val v = state!!.vehicles.single()
        assertTrue("lateralUnknown must flag on the snap", v.lateralUnknown)
        // lateralPos must be carried forward from the previous frame, not
        // emitted as the literal 0 the radar's sentinel would imply.
        assertEquals(1.0f, v.lateralPos, 0.0001f)
    }

    @Test fun lateralUnknownDoesNotFireAtCloseRange() {
        // Below the 10 m sentinel cutoff (rangeY raw=80 -> 8.0 m), a
        // literal rxBits=0 is plausible (target dead behind), so the
        // flag must NOT fire even if the previous frame was saturated.
        decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 30)))
        val state = decoder.feed(packet(target(tid = 1, rangeY = 80, rangeX = 0)))
        assertFalse(
            "close-range rxBits=0 must not flag lateral-unknown",
            state!!.vehicles.single().lateralUnknown,
        )
    }

    @Test fun lateralUnknownDoesNotFireOnFirstFrame() {
        // No previous frame -> no discontinuity to detect; the flag must
        // not fire on track initiation, even at far range with rxBits=0.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))
        assertFalse(
            "first-frame rxBits=0 must not flag lateral-unknown",
            state!!.vehicles.single().lateralUnknown,
        )
    }

    @Test fun lateralUnknownDoesNotFireWhenPrevWasCentred() {
        // Two consecutive centred frames at far range. The second frame's
        // rxBits=0 lines up with a previous centred lateralPos, so this
        // is a consistently-centred target (not a snap) and the flag
        // must not fire. Without the prev-was-non-centred guard, every
        // centred far target would be falsely flagged as unknown and
        // close-pass arming would be silently suppressed.
        decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))
        val state = decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))
        assertFalse(
            "consistent-centred far target must not flag lateral-unknown",
            state!!.vehicles.single().lateralUnknown,
        )
    }

    @Test fun lateralUnknownFiresAtRangeYEquals10m() {
        // Boundary check: rangeY exactly at the 10 m threshold (raw=100)
        // must fire (>=  semantics), provided the other gates pass.
        decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 30)))
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, rangeX = 0)))
        assertTrue(
            "rangeY=10m exactly must fire on >= semantics",
            state!!.vehicles.single().lateralUnknown,
        )
    }

    @Test fun lateralUnknownFiresAtPrevLateralPosEquals0_5() {
        // Boundary check: prev.|lateralPos| exactly at the 0.5 threshold
        // must fire (>= semantics). rangeX=15 raw -> 1.5 m -> lateralPos
        // = 1.5 / 3.0 = exactly 0.5.
        decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 15)))
        val state = decoder.feed(packet(target(tid = 1, rangeY = 200, rangeX = 0)))
        assertTrue(
            "prev.|lateralPos|=0.5 exactly must fire on >= semantics",
            state!!.vehicles.single().lateralUnknown,
        )
    }

    // ── device-status frame (rider bike speed) ───────────────────────────────

    @Test fun deviceStatusFrameUpdatesBikeSpeedMs() {
        // raw=0x50 (80) -> 80 * 0.25 = 20 m/s (≈72 km/h).
        val state = decoder.feed(fullStatus(rawSpeed = 0x50))
        assertNotNull(state)
        assertEquals(20f, state!!.bikeSpeedMs!!, 0f)
    }

    @Test fun aFullStatusFrameScalesItsSpeedByteByAQuarterMetrePerSecond() {
        // The stationary floor and the observed ceiling (PROTOCOL.md), and a
        // byte above 127, which the spec says to read as unsigned.
        assertEquals(0.5f, decoder.feed(fullStatus(rawSpeed = 2))!!.bikeSpeedMs!!, 0f)
        assertEquals(15.75f, decoder.feed(fullStatus(rawSpeed = 63))!!.bikeSpeedMs!!, 0f)
        assertEquals(50f, decoder.feed(fullStatus(rawSpeed = 0xC8))!!.bikeSpeedMs!!, 0f)
    }

    @Test fun aFullStatusFrameWithAZeroSpeedByteSetsZero() {
        // Zero is a value a full frame can carry; only the frame's shape
        // decides whether it carries a speed.
        decoder.feed(fullStatus(rawSpeed = 20))
        assertEquals(0f, decoder.feed(fullStatus(rawSpeed = 0))!!.bikeSpeedMs!!, 0f)
    }

    @Test fun aSparseStatusFrameLeavesTheSpeedAtTheLastFullFramesValue() {
        decoder.feed(fullStatus(rawSpeed = 20)) // 5 m/s
        val state = decoder.feed(sparseStatus())
        assertEquals("a sparse frame carries no speed", 5f, state!!.bikeSpeedMs!!, 0f)
        val next = decoder.feed(packet(target(tid = 1, rangeY = 100)))
        assertEquals("and the next target frame still carries 5 m/s", 5f, next!!.bikeSpeedMs!!, 0f)
    }

    @Test fun aSparseStatusFrameBeforeAnyFullFrameLeavesTheSpeedNull() {
        val state = decoder.feed(sparseStatus())
        assertNull("no full frame yet, so no speed", state!!.bikeSpeedMs)
    }

    @Test fun aSparseStatusFrameStillReturnsASnapshotAndPrunes() {
        // The all-clear is timed on published frames, so a sparse frame
        // still publishes and still ages out a track gone stale.
        decoder.feed(packet(target(tid = 1, rangeY = 100, speedYhalf = -50)))
        now += 1_000 // past the 800 ms moving-track window
        val state = decoder.feed(sparseStatus())
        assertNotNull("a sparse frame must emit a snapshot", state)
        assertTrue("and it must have pruned the stale track", state!!.isClear)
    }

    @Test fun aThreeByteStatusFrameLeavesTheSpeedUnchanged() {
        // Spelled out, since the frame's length is what is under test.
        decoder.feed(fullStatus(rawSpeed = 20)) // 5 m/s
        val state = decoder.feed(byteArrayOf(0x04, 0x00, 0x50))
        assertEquals(5f, state!!.bikeSpeedMs!!, 0f)
    }

    @Test fun aFourByteStatusFrameLeavesTheSpeedUnchanged() {
        // Spelled out, since the frame's length is what is under test.
        decoder.feed(fullStatus(rawSpeed = 20)) // 5 m/s
        val state = decoder.feed(byteArrayOf(0x04, 0x00, 0x05, 0x50))
        assertEquals(5f, state!!.bikeSpeedMs!!, 0f)
    }

    @Test fun aSevenByteStatusFrameLeavesTheSpeedUnchanged() {
        // No documented shape is longer than 6 bytes, so none is guessed at,
        // even where byte 5 would read as a plausible speed.
        decoder.feed(fullStatus(rawSpeed = 20)) // 5 m/s
        val state = decoder.feed(byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x00, 0x28, 0x00))
        assertEquals(5f, state!!.bikeSpeedMs!!, 0f)
    }

    @Test fun bikeSpeedMsPersistsAcrossTargetFrames() {
        decoder.feed(fullStatus(rawSpeed = 0x50)) // 20 m/s
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100)))
        assertEquals(
            "subsequent target snapshots carry the last bike speed",
            20f,
            state!!.bikeSpeedMs!!,
            0f,
        )
    }

    @Test fun resetClearsBikeSpeedMs() {
        decoder.feed(fullStatus(rawSpeed = 0x50)) // 20 m/s
        decoder.reset()
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100)))
        assertNull("reset() must clear bikeSpeedMs", state!!.bikeSpeedMs)
    }

    @Test fun onlyAFullStatusFrameGivesTheDecoderABikeSpeed() {
        assertFalse(decoder.hasBikeSpeed)
        decoder.feed(packet(target(tid = 1, rangeY = 100)))
        decoder.feed(sparseStatus())
        decoder.feed(byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x00, 0x28, 0x00))
        assertFalse("a target, a sparse and a seven-byte frame carry no speed", decoder.hasBikeSpeed)
        decoder.feed(fullStatus(rawSpeed = 0))
        assertTrue("a zero speed is still a speed", decoder.hasBikeSpeed)
    }

    @Test fun noStatusFrameIsSeenBeforeOneArrives() {
        assertFalse(decoder.sawDeviceStatus)
        decoder.feed(packet(target(tid = 1, rangeY = 100)))
        decoder.feed(byteArrayOf(0x01, 0x00))
        assertFalse("a target frame and an ack are not status frames", decoder.sawDeviceStatus)
    }

    @Test fun aSparseStatusFrameIsSeen() {
        decoder.feed(sparseStatus())
        assertTrue(decoder.sawDeviceStatus)
    }

    @Test fun aSevenByteStatusFrameIsSeen() {
        decoder.feed(byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x00, 0x28, 0x00))
        assertTrue(decoder.sawDeviceStatus)
    }

    @Test fun aFullStatusFrameIsSeen() {
        decoder.feed(fullStatus(rawSpeed = 8))
        assertTrue(decoder.sawDeviceStatus)
    }

    @Test fun resetForgetsTheStatusFrame() {
        decoder.feed(sparseStatus())
        decoder.reset()
        assertFalse(decoder.sawDeviceStatus)
    }

    // ── header bits not seen on the measured radar ───────────────────────────

    @Test fun aFrameWithAnUnseenHeaderBitIsDecodedAndNoted() {
        // Low byte 0x0A: the target-frame 0x02 plus bit 3, never seen. Its
        // target is still decoded.
        val state = decoder.feed(byteArrayOf(0x0A, 0x0F) + target(tid = 1, rangeY = 100))
        assertEquals("the target is not dropped", 1, state!!.vehicles.size)
        assertEquals(0x08, decoder.unseenHeaderBits)
    }

    @Test fun everyUnseenBitIsCollectedFromEveryKindOfFrame() {
        // Bits 3 to 7 once each, across target, status and device-status
        // frames, which are still handled as their kind.
        decoder.feed(byteArrayOf(0x0A, 0x00) + target(tid = 1, rangeY = 100))
        assertNull("still an ack", decoder.feed(byteArrayOf(0x11, 0x00)))
        val status = decoder.feed(byteArrayOf(0x24, 0x00, 0x05, 0x00, 0x00, 0x08))
        assertEquals("still a device-status frame", 2f, status!!.bikeSpeedMs!!, 0f)
        decoder.feed(byteArrayOf(0x42, 0x00))
        decoder.feed(byteArrayOf(0x82.toByte(), 0x00))
        assertEquals(0xF8, decoder.unseenHeaderBits)
    }

    @Test fun theHeadersSeenOnTheRadarAreNotNoted() {
        // Every low byte measured on the radar, under high bytes that set
        // every high-byte bit between them, which are never looked at.
        decoder.feed(byteArrayOf(0x00, 0xFF.toByte()) + target(tid = 1, rangeY = 100))
        decoder.feed(byteArrayOf(0x02, 0x0F))
        decoder.feed(byteArrayOf(0x03, 0x01))
        decoder.feed(byteArrayOf(0x06, 0xF1.toByte(), 0x05, 0x00, 0x00, 0x08))
        assertEquals(0, decoder.unseenHeaderBits)
    }

    @Test fun theBitsSeenStayWhenLaterFramesLackThem() {
        decoder.feed(byteArrayOf(0x0A, 0x00))
        decoder.feed(byteArrayOf(0x0A, 0x01))
        decoder.feed(byteArrayOf(0x02, 0x02))
        assertEquals(0x08, decoder.unseenHeaderBits)
    }

    @Test fun resetForgetsTheUnseenHeaders() {
        decoder.feed(byteArrayOf(0x12, 0x00))
        assertEquals(0x10, decoder.unseenHeaderBits)
        decoder.reset()
        assertEquals(0, decoder.unseenHeaderBits)
    }

    // ── class debounce (asymmetric) ──────────────────────────────────────────

    @Test fun sizeUpgradeAppliesImmediately() {
        // CAR -> TRUCK on the very next frame, with no debounce: the class
        // is promoted as evidence accumulates and the overlay follows at
        // once. The two classes fed here must land in DIFFERENT buckets or
        // this asserts nothing.
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE)))
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_LARGE)))
        assertEquals(VehicleSize.TRUCK, state!!.vehicles.single().size)
    }

    @Test fun sizeDowngradeHoldsForSeveralFrames() {
        // TRUCK -> CAR: do not downgrade on first frame. Should stay
        // TRUCK until DOWNGRADE_FRAMES consecutive frames at the smaller
        // size. A faint return maps to CAR rather than to any smaller
        // bucket; see classFaintClassifiesAsCar.
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_LARGE)))
        for (i in 1 until RadarV2Decoder.DOWNGRADE_FRAMES) {
            val s = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_FAINT)))
            assertEquals("frame $i must still show TRUCK", VehicleSize.TRUCK, s!!.vehicles.single().size)
        }
        val finalState = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_FAINT)))
        assertEquals(VehicleSize.CAR, finalState!!.vehicles.single().size)
    }

    // ── alongside-stationary gate ────────────────────────────────────────────

    /** Helper: drive `tid` at the same fixed-stationary alongside position
     *  for ALONGSIDE_MIN_DURATION_MS+1 of wall time, then return the final
     *  vehicle snapshot. Slow rider speed must already be set. */
    private fun pinAlongside(tid: Int, rangeY: Int = 50, rangeX: Int = 10): Vehicle {
        // First frame establishes firstSeen=now.
        decoder.feed(packet(target(tid = tid, rangeY = rangeY, rangeX = rangeX)))
        // Second frame at now + duration+1 -> dwell gate should hold.
        now += RadarV2Decoder.ALONGSIDE_MIN_DURATION_MS + 1
        val state = decoder.feed(packet(target(tid = tid, rangeY = rangeY, rangeX = rangeX)))
        return state!!.vehicles.single { it.id == tid }
    }

    @Test fun alongsideStationaryFlagsParkedNextLaneCarOnSlowRider() {
        // Rider at 2 m/s (raw=8 -> 8 * 0.25 = 2.0); within ALONGSIDE_RIDER_SLOW_MS = 3.
        decoder.feed(fullStatus(rawSpeed = 8))
        // Target 5 m behind, 1 m to the right, stationary.
        val v = pinAlongside(tid = 1, rangeY = 50, rangeX = 10)
        assertTrue("dwell+slow+lateral+close+stationary must set flag", v.isAlongsideStationary)
    }

    @Test fun alongsideStationaryCanBeReachedByASentinelRunAndThatIsIntended() {
        // A run started off-axis holds an offset of at least
        // LATERAL_UNKNOWN_PREV_LATERAL_THRESHOLD * LATERAL_FULL_M = 1.5 m, which
        // clears ALONGSIDE_MIN_LATERAL_M. Before a run was allowed to continue
        // inside the range gate, a close zero read as dead centre and the dock
        // could not engage. Queue traffic beside a crawling rider is what the
        // dock is for, so a held offset reaching it is the right reading and
        // not a side effect to remove. It does mean such a track leaves the
        // beep close-set, which is the cost.
        decoder.feed(fullStatus(rawSpeed = 8)) // rider 2.0 m/s
        // Off-axis and far, so the run can begin.
        decoder.feed(packet(target(tid = 1, rangeY = 250, rangeX = 20)))
        now += 100
        decoder.feed(packet(target(tid = 1, rangeY = 150, rangeX = 0)))
        now += RadarV2Decoder.ALONGSIDE_MIN_DURATION_MS + 1
        val v = decoder.feed(packet(target(tid = 1, rangeY = 60, rangeX = 0)))!!
            .vehicles.single { it.id == 1 }
        assertTrue("the run must still read as unknown inside the gate", v.lateralUnknown)
        assertTrue("a held offset is what lets queue traffic dock", v.isAlongsideStationary)
    }

    @Test fun alongsideStationaryRequiresMinDuration() {
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s
        // Single-frame appearance -> dwell gate must reject.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10)))
        assertFalse(
            "first frame must not flag - dwell gate not yet met",
            state!!.vehicles.single().isAlongsideStationary,
        )
    }

    @Test fun alongsideStationaryRequiresSlowRider() {
        // Rider at 10 m/s (raw=40 -> 40 * 0.25 = 10) - well above gate.
        decoder.feed(fullStatus(rawSpeed = 40))
        val v = pinAlongside(tid = 1, rangeY = 50, rangeX = 10)
        assertFalse(
            "rider above ALONGSIDE_RIDER_SLOW_MS must not dock",
            v.isAlongsideStationary,
        )
    }

    @Test fun alongsideStationaryRequiresLateralOffset() {
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s
        // rangeX=0 -> dead behind, not alongside.
        val v = pinAlongside(tid = 1, rangeY = 50, rangeX = 0)
        assertFalse(
            "centred target must not dock - it might be a follower",
            v.isAlongsideStationary,
        )
    }

    @Test fun mountOffsetMovesNearBoundaryTargetOutOfAlongside() {
        // The mount correction feeds the alongside classification, not just the
        // overlay: the radar reports the target 0.6 m to the side (>= the 0.5 m
        // alongside band, so a centred mount docks it as alongside). A -20 cm
        // correction pulls it to 0.4 m, below the band, so it is NOT docked and
        // stays in the alert path.
        fun docksAsAlongside(offsetCm: Int): Boolean {
            val d = RadarV2Decoder(nowMs = { now }, lateralOffsetCm = offsetCm)
            d.feed(fullStatus(rawSpeed = 8)) // rider 2 m/s (slow)
            d.feed(packet(target(tid = 1, rangeY = 50, rangeX = 6)))
            now += RadarV2Decoder.ALONGSIDE_MIN_DURATION_MS + 1
            return d.feed(packet(target(tid = 1, rangeY = 50, rangeX = 6)))!!
                .vehicles.single().isAlongsideStationary
        }
        assertTrue("centred mount: 0.6 m side-track docks as alongside", docksAsAlongside(0))
        assertFalse("-20 cm correction pulls it below the 0.5 m band", docksAsAlongside(-20))
    }

    @Test fun alongsideStationaryRequiresClose() {
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s
        // 20 m back is well beyond ALONGSIDE_RANGE_Y_M.
        val v = pinAlongside(tid = 1, rangeY = 200, rangeX = 10)
        assertFalse(
            "target beyond ALONGSIDE_RANGE_Y_M must not dock",
            v.isAlongsideStationary,
        )
    }

    @Test fun alongsideStationaryRequiresStationarySpeed() {
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s
        // First frame at stationary position to establish firstSeen.
        decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10, speedYhalf = 0)))
        now += RadarV2Decoder.ALONGSIDE_MIN_DURATION_MS + 1
        // Second frame: now closing at -3 m/s (raw -6 -> -3 m/s). Must not dock.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10, speedYhalf = -6)))
        assertFalse(
            "non-stationary target must not dock",
            state!!.vehicles.single().isAlongsideStationary,
        )
    }

    @Test fun alongsideStationaryWithoutBikeSpeedDefaultsToFalse() {
        // No device-status frame fed -> lastBikeSpeedKmh is null. Safe
        // default is "not slow" so the dock never activates without
        // confirmation that the rider is crawling.
        val v = pinAlongside(tid = 1, rangeY = 50, rangeX = 10)
        assertFalse("null bike speed must default to not-slow", v.isAlongsideStationary)
    }

    @Test fun alongsideStationaryClearsWhenTargetStartsClosing() {
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s
        // Pin alongside long enough to set the flag.
        val docked = pinAlongside(tid = 1, rangeY = 50, rangeX = 10)
        assertTrue("precondition: must be docked", docked.isAlongsideStationary)
        // Same track, now closing at -3 m/s -> flag must drop the same frame.
        val state = decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10, speedYhalf = -6)))
        assertFalse(
            "flag must drop the moment target starts closing",
            state!!.vehicles.single().isAlongsideStationary,
        )
    }

    @Test fun alongsideStationaryClearsWhenRiderAccelerates() {
        decoder.feed(fullStatus(rawSpeed = 8)) // 2 m/s
        val docked = pinAlongside(tid = 1, rangeY = 50, rangeX = 10)
        assertTrue("precondition: must be docked", docked.isAlongsideStationary)
        // Rider speeds up - same target, but bikeSpeedMs now 10.
        decoder.feed(fullStatus(rawSpeed = 40)) // 10 m/s
        val state = decoder.feed(packet(target(tid = 1, rangeY = 50, rangeX = 10)))
        assertFalse(
            "flag must drop once rider exceeds slow threshold",
            state!!.vehicles.single().isAlongsideStationary,
        )
    }

    @Test fun downgradeCounterResetsOnUpgrade() {
        // LARGE -> MODERATE (downgrade proposal) -> LARGE (cancels it) ->
        // back to LARGE is stable; a single later MODERATE must not commit.
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_LARGE)))
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE)))
        decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_LARGE)))
        val state = decoder.feed(packet(target(tid = 1, rangeY = 100, cls = RadarV2Decoder.CLASS_MODERATE)))
        assertEquals("must still show TRUCK after interleaved flip", VehicleSize.TRUCK, state!!.vehicles.single().size)
    }

    // ── fuzz ─────────────────────────────────────────────────────────────────

    @Test fun feedNeverThrowsOnRandomBytes() {
        // Lock the property in: feed() must never throw, regardless of payload
        // shape. Decoder is currently safe (bounds-checked headers, masked & 0xFF
        // conversions, bounded HashMap, no recursion, no attacker-controlled
        // allocation), and this test catches any future edit that breaks that.
        // Three distinct seeds broaden the random walk; each is reproducible
        // because the seed is fixed.
        val seeds = longArrayOf(0xCAFEBABEL, 0xDEADBEEFL, 0x0123456789ABCDEFL)
        for (seed in seeds) {
            val rng = kotlin.random.Random(seed)
            var clock = 0L
            val fuzzDecoder = RadarV2Decoder(nowMs = { clock })
            repeat(20_000) {
                clock += 1L
                val len = rng.nextInt(0, 1024)
                val bytes = ByteArray(len) { rng.nextInt(256).toByte() }
                val st = try {
                    fuzzDecoder.feed(bytes)
                } catch (t: Throwable) {
                    throw AssertionError(
                        "feed threw on seed=$seed len=$len first16=${bytes.take(16).joinToString { "%02x".format(it) }}",
                        t,
                    )
                }
                assertVehiclesValid(st, "seed=$seed len=$len")
            }
        }
    }

    @Test fun feedNeverThrowsAcrossResets() {
        // Reset-mid-stream variant: random fuzz interleaved with reset()
        // calls, to exercise the post-reset state-rebuild path that the
        // pure-feed loop above doesn't touch.
        val rng = kotlin.random.Random(0xFEEDFACECAFEL)
        var clock = 0L
        val fuzzDecoder = RadarV2Decoder(nowMs = { clock })
        repeat(10_000) {
            clock += 1L
            if (rng.nextInt(50) == 0) fuzzDecoder.reset()
            val len = rng.nextInt(0, 512)
            val bytes = ByteArray(len) { rng.nextInt(256).toByte() }
            val st = try {
                fuzzDecoder.feed(bytes)
            } catch (t: Throwable) {
                throw AssertionError("feed threw post-reset on len=$len", t)
            }
            assertVehiclesValid(st, "post-reset len=$len")
        }
    }

    @Test fun feedNeverThrowsOnEdgeShapes() {
        // Specific shapes worth pinning explicitly so a regression won't be
        // missed in the random walk.
        val decoder = RadarV2Decoder(nowMs = { 0L })
        val edges = listOf(
            ByteArray(0),
            ByteArray(1),
            ByteArray(2),
            ByteArray(8),
            ByteArray(9),
            ByteArray(11),
            ByteArray(64) { 0x00 },
            ByteArray(64) { 0xFF.toByte() },
            ByteArray(64) { 0x80.toByte() },
            ByteArray(64) { 0x7F },
            ByteArray(2048) { 0xAA.toByte() },
            ByteArray(4096) { ((it * 31) and 0xFF).toByte() },
            // Header-shaped prefixes paired with garbage payloads.
            byteArrayOf(0x02, 0x00) + ByteArray(64) { 0xFF.toByte() },
            byteArrayOf(0x01, 0x00) + ByteArray(64) { 0x80.toByte() },
            byteArrayOf(0x04, 0x00) + ByteArray(64) { 0x55 },
        )
        for ((i, b) in edges.withIndex()) {
            val st = try {
                decoder.feed(b)
            } catch (t: Throwable) {
                throw AssertionError("feed threw on edge case index=$i len=${b.size}", t)
            }
            assertVehiclesValid(st, "edge index=$i len=${b.size}")
        }
    }
}

/**
 * Fuzz invariant: every vehicle the decoder emits has in-range geometry -
 * distance within the representable 0..410 m, lateral position clamped to
 * [-1, 1] (the range check also rejects NaN), finite closing speed, and a sane
 * lateral velocity. Proves the decoder never emits garbage from adversarial
 * bytes, not just that it does not throw.
 */
private fun assertVehiclesValid(state: RadarState?, ctx: String) {
    val vehicles = state?.vehicles ?: return
    for (v in vehicles) {
        assertTrue("$ctx: distanceM out of range: ${v.distanceM}", v.distanceM in 0..410)
        assertTrue("$ctx: lateralPos out of [-1,1] or NaN: ${v.lateralPos}", v.lateralPos in -1f..1f)
        assertTrue("$ctx: speedMs not finite: ${v.speedMs}", v.speedMs.isFinite())
        val sx = v.speedXMs
        assertTrue("$ctx: speedXMs out of range: $sx", sx == null || sx in -200..200)
    }
}

private fun RadarV2Decoder.tracksForTest(): Map<Int, Any> {
    val f = RadarV2Decoder::class.java.getDeclaredField("tracks")
    f.isAccessible = true
    @Suppress("UNCHECKED_CAST")
    return f.get(this) as Map<Int, Any>
}
