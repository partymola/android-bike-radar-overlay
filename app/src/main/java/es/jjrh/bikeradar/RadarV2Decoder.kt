// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Stateful decoder for the V2 radar notify stream on characteristic
 * `6a4e3204`.
 *
 * Packet layout:
 *   [2-byte little-endian header] + N * [9-byte target struct]
 *
 * Header bits:
 *   0x0001 -> status/ack frame, no target payload.
 *   0x0004 -> device-status frame. Only the 6-byte full frame carries the
 *             rider's own bike speed, in payload[5], at 0.25 m/s per LSB
 *             (= 0.9 km/h per LSB). The 5-byte sparse frame has no speed
 *             byte, and no other length is documented, so any other
 *             length leaves the cached speed unchanged
 *             (`aSparseStatusFrameLeavesTheSpeedAtTheLastFullFramesValue`,
 *             `aSevenByteStatusFrameLeavesTheSpeedUnchanged`).
 *             Stationary floor is raw 2 (doppler noise floor, not true
 *             zero). Observed ceiling is raw 63 (~56.7 km/h) as a
 *             single-frame peak; bits 6-7 have never been set across
 *             6,499 device-status frames, so the field may be a 6-bit
 *             value with reserved upper bits or a plain uint8 whose
 *             range is never exercised. Accept the full uint8 range to
 *             stay robust either way. See PROTOCOL.md ("Device-status
 *             body") for the full evidence base.
 *   Anything else -> body is N consecutive 9-byte target structs.
 *
 * A frame of any kind whose header sets a bit in [UNSEEN_HEADER_BITS] is
 * handled as above and noted for the connection journal, never dropped
 * (`aFrameWithAnUnseenHeaderBitIsDecodedAndNoted`,
 * `everyUnseenBitIsCollectedFromEveryKindOfFrame`).
 *
 * Target struct (9 bytes):
 *   [0]    uint8  targetId       radar-assigned track ID (stable across frames)
 *   [1]    uint8  targetClass    see CLASS_* constants
 *   [2..4] 24-bit little-endian packed range field:
 *            bits 0..10  = rangeX (11-bit signed, x0.1 m)
 *            bits 11..23 = rangeY (13-bit signed, x0.1 m)
 *          For this rear radar, rangeY > 0 means the target is behind the
 *          bike (the dominant case); rangeY < 0 means a target that has
 *          overtaken and is now ahead of the rider. Positive rangeX = right.
 *   [5]    uint8  length         class template, x0.25 m
 *   [6]    uint8  width          class template, x0.25 m
 *   [7]    int8   speedY         signed closing speed, x0.5 m/s
 *                                 (negative = approaching).
 *   [8]    int8   speedX         signed lateral speed, x0.5 m/s; raw 0x80
 *                                 is a sentinel meaning "no lateral
 *                                 velocity available".
 *
 * See PROTOCOL.md in the bike-radar-docs sibling repo for the full spec.
 *
 * The decoder additionally annotates each emitted [Vehicle] with
 * [Vehicle.isAlongsideStationary] when it represents a near-stationary
 * vehicle next to a slow-moving rider (parked car / queued traffic in the
 * adjacent lane). The flag is recomputed every snapshot from the gating
 * constants in this class's companion.
 *
 * Not thread-safe; call from a single coroutine.
 */
class RadarV2Decoder(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Lateral mount offset of the radar from the bike centreline, in cm
     *  (positive = mounted right of centre, negative = left, 0 = centred).
     *  Added to every decoded rangeX so a target directly behind the bike
     *  reads centred even when the radar is mounted off to one side.
     *
     *  Geometry: rangeX (lateral) and rangeY (longitudinal / behind) are
     *  independent Cartesian fields in the radar's frame. A sideways mount
     *  offset is a pure translation, so it shifts only rangeX; rangeY - the
     *  behind-distance the alerts use - is measured parallel to the bike axis
     *  and is identical from the radar or the bike centre, so it needs no
     *  correction. (A car passing on the far side reads with the wrong lateral
     *  clearance pre-correction, not the wrong behind-distance.) Assumes the
     *  radar points straight back; a yawed mount would also rotate rangeY and
     *  is out of scope. */
    lateralOffsetCm: Int = 0,
) {
    private val lateralOffsetM = lateralOffsetCm / 100f

    private data class Track(
        val vehicle: Vehicle,
        val lastSeen: Long,
        /** [nowMs] the first time this tid appeared. Used by the
         *  alongside-stationary dwell-time gate and carried onto
         *  [Vehicle.bornAtMs]; never updated. */
        val firstSeen: Long,
        /** [Vehicle.distanceM] on the track's first frame; never updated. */
        val birthDistanceM: Int,
        /** Whether the birth carries physical information - see
         *  [Vehicle.bornInformative]; computed once at birth. */
        val birthInformative: Boolean,
        val staleMs: Long,
        /** VehicleSize currently committed to the overlay. Upgrades apply
         *  immediately; downgrades require [DOWNGRADE_FRAMES] consecutive
         *  frames at the smaller size. Prevents mid-overtake box-size flips
         *  when a car is briefly reclassified MODERATE_ALT<->LARGE. */
        val committedSize: VehicleSize,
        val downgradeCandidate: VehicleSize?,
        val downgradeFrames: Int,
    )

    private val tracks = HashMap<Int, Track>()

    /** Recent track deaths as (prunedAtMs, lastDistanceM), kept for
     *  [DEATH_MEMORY_MS]. A birth at similar range shortly after a death is
     *  treated as a reacquisition of the same physical vehicle (coverage
     *  gap), not an informative birth - see [Vehicle.bornInformative]. */
    private val recentDeaths = ArrayDeque<Pair<Long, Int>>()

    /** [nowMs] at the first feed() after construction or [reset]. Births in
     *  the first [BIRTH_WARMUP_MS] after this are uninformative: the world
     *  was already populated before the decoder started watching. */
    private var firstFeedAtMs = Long.MIN_VALUE

    /** Rider's own bike speed in m/s, last reported by a full 6-byte
     *  device-status frame (payload[5] x 0.25 m/s per LSB - native protocol
     *  resolution). Carried as Float so downstream Float thresholds land on
     *  raw-byte boundaries. Null until the first such frame; a sparse frame
     *  or any other length never writes it
     *  (`aSparseStatusFrameBeforeAnyFullFrameLeavesTheSpeedNull`). */
    private var lastBikeSpeedMs: Float? = null

    /** True once a full status frame has given a speed; read for the
     *  connection journal (`onlyAFullStatusFrameGivesTheDecoderABikeSpeed`). */
    val hasBikeSpeed: Boolean get() = lastBikeSpeedMs != null

    /** True once a device-status frame of any length has arrived
     *  (`aSparseStatusFrameIsSeen`, `resetForgetsTheStatusFrame`). */
    var sawDeviceStatus = false
        private set

    /** Every bit of [UNSEEN_HEADER_BITS] any frame has set, read for the
     *  connection journal (`everyUnseenBitIsCollectedFromEveryKindOfFrame`). */
    var unseenHeaderBits = 0
        private set

    /**
     * Feed one notification payload. Target frames, including heartbeats with
     * no target, and device-status frames always return a snapshot, which the
     * all-clear is timed on (`emptyTargetFrameReturnsSnapshotForLiveness`). A
     * pure-status frame or a runt returns null unless it pruned a track.
     */
    fun feed(payload: ByteArray): RadarState? {
        val now = nowMs()
        if (firstFeedAtMs == Long.MIN_VALUE) firstFeedAtMs = now
        if (payload.size < HEADER_SIZE) return if (pruneStale(now)) snapshot(now) else null
        val header = (payload[0].toInt() and 0xFF) or ((payload[1].toInt() and 0xFF) shl 8)
        unseenHeaderBits = unseenHeaderBits or (header and UNSEEN_HEADER_BITS)
        val isStatus = header and STATUS_FRAME_BIT != 0
        val isDeviceStatus = header and DEVICE_STATUS_BIT != 0
        if (isDeviceStatus) {
            // Every device-status frame emits a snapshot, a sparse one
            // included: the all-clear is timed on published frames
            // (`aSparseStatusFrameStillReturnsASnapshotAndPrunes`).
            sawDeviceStatus = true
            if (payload.size == DEVICE_STATUS_FULL_SIZE) {
                lastBikeSpeedMs = (payload[BIKE_SPEED_INDEX].toInt() and 0xFF) * 0.25f
            }
            pruneStale(now)
            return snapshot(now)
        }
        if (isStatus) {
            return if (pruneStale(now)) snapshot(now) else null
        }
        ingestTargets(payload, now)
        return snapshot(now)
    }

    private fun ingestTargets(payload: ByteArray, now: Long): Boolean {
        var changed = pruneStale(now)
        val n = (payload.size - HEADER_SIZE) / TARGET_SIZE
        repeat(n) { i ->
            val off = HEADER_SIZE + i * TARGET_SIZE
            val tid = payload[off].toInt() and 0xFF
            tracks[tid] = decodeTarget(payload, off, tid, tracks[tid], now)
            changed = true
        }
        return changed
    }

    private fun decodeTarget(payload: ByteArray, off: Int, tid: Int, prev: Track?, now: Long): Track {
        // 24-bit little-endian packed range field over bytes [2..4]:
        //   bits 0..10  = rangeX (11-bit signed, x0.1 m, -204.8..+204.7 m)
        //   bits 11..23 = rangeY (13-bit signed, x0.1 m, -409.6..+409.5 m)
        // For this rear radar, rangeY > 0 means behind the bike;
        // rangeY < 0 indicates a target that has overtaken and is now
        // in front of the rider.
        val b2 = payload[off + 2].toInt() and 0xFF
        val b3 = payload[off + 3].toInt() and 0xFF
        val b4 = payload[off + 4].toInt() and 0xFF
        val packed = (b4 shl 16) or (b3 shl 8) or b2
        val rxBits = packed and 0x07FF
        val rxSigned = if ((packed and 0x0400) != 0) rxBits - 0x0800 else rxBits
        val ryBits = (packed shr 11) and 0x1FFF
        val rySigned = if (((packed shr 11) and 0x1000) != 0) ryBits - 0x2000 else ryBits
        val rangeXSigned = rxSigned * 0.1f
        val rangeYSigned = rySigned * 0.1f

        // isBehind means "target ahead of bike" (post-overtake);
        // the overlay and alert paths filter these out because the rear
        // radar cannot reliably track once a target is in front.
        val isBehind = rangeYSigned < 0f

        val rangeY = abs(rangeYSigned)
        val effectiveDistance = rangeY.roundToInt()

        // Lateral-unknown sentinel: the radar emits rxBits = 0 on a track when
        // it loses lateral confidence. Requiring the previous frame to have a
        // non-centred lateral position confirms this is a discontinuity, not a
        // target that has actually been centred throughout. When detected,
        // carry the previous lateralPos forward so visual consumers see
        // continuity; the flag tells downstream gates (close-pass detector)
        // that the lateral data on this frame isn't usable.
        //
        // The range test guards where a run BEGINS, not where it continues: a
        // first zero inside the threshold is a plausible dead-behind
        // measurement, while a track already carrying a held-over offset does
        // not become centred by crossing it. Evidence and the run it was
        // measured on: [LATERAL_UNKNOWN_MIN_RANGE_Y_M].
        // RadarV2DecoderSentinelRunTest pins both directions.
        val continuingRun = prev != null && prev.vehicle.lateralUnknown
        val lateralUnknown = rxBits == 0 &&
            prev != null &&
            abs(prev.vehicle.lateralPos) >= LATERAL_UNKNOWN_PREV_LATERAL_THRESHOLD &&
            (continuingRun || rangeY >= LATERAL_UNKNOWN_MIN_RANGE_Y_M)

        // On a lateral-unknown frame carry the previous RAW metres, not the
        // clamped lateralPos re-expanded: for a track beyond the +/-3 m
        // saturation the re-expansion would silently teleport it to the
        // clamp boundary. lateralPos derived below is unchanged either way
        // (clamping is idempotent); only rangeXm keeps the true magnitude.
        val rangeX = if (lateralUnknown) {
            prev.vehicle.rangeXm
        } else {
            rangeXSigned + lateralOffsetM
        }
        val rangeXRaw = if (lateralUnknown) prev.vehicle.rangeXmRaw else rangeXSigned

        val speedMs = payload[off + 7].toInt() * 0.5f

        val speedXRaw = payload[off + 8].toInt() and 0xFF
        val speedXMs: Int? = if (speedXRaw == LATERAL_VELOCITY_SENTINEL) {
            null
        } else {
            (payload[off + 8].toInt() * 0.5f).roundToInt()
        }

        val rawSize = classifySize(payload[off + 1].toInt() and 0xFF)
        val lateralPos = (rangeX / LATERAL_FULL_M).coerceIn(-1f, 1f)

        val stale = if (abs(speedMs) > MOVING_SPEED_MS) STALE_MOVING_MS else STALE_PARKED_MS

        val debounced = debounceSize(prev, rawSize)

        // Birth facts are fixed on the track's first frame. A birth is
        // uninformative during the warm-up window (the road was already
        // populated before we started watching) or right after a track
        // died at similar range (coverage-gap reacquisition of the same
        // physical vehicle under a new tid).
        val birthDistanceM = prev?.birthDistanceM ?: effectiveDistance
        val birthInformative = prev?.birthInformative ?: run {
            val warmingUp = now - firstFeedAtMs < BIRTH_WARMUP_MS
            val reacquired = recentDeaths.any {
                now - it.first <= DEATH_MEMORY_MS &&
                    abs(it.second - effectiveDistance) <= REACQUIRE_RANGE_TOLERANCE_M
            }
            !warmingUp && !reacquired
        }

        return Track(
            vehicle = Vehicle(
                id = tid,
                distanceM = effectiveDistance,
                speedMs = speedMs,
                size = debounced.committed,
                templateLengthM = (payload[off + 5].toInt() and 0xFF) * 0.25f,
                templateWidthM = (payload[off + 6].toInt() and 0xFF) * 0.25f,
                lateralPos = lateralPos,
                rangeXm = rangeX,
                isBehind = isBehind,
                speedXMs = speedXMs,
                lateralUnknown = lateralUnknown,
                rangeXmRaw = rangeXRaw,
                bornAtMs = prev?.firstSeen ?: now,
                bornDistanceM = birthDistanceM,
                bornInformative = birthInformative,
                heardAtMs = now,
            ),
            lastSeen = now,
            firstSeen = prev?.firstSeen ?: now,
            birthDistanceM = birthDistanceM,
            birthInformative = birthInformative,
            staleMs = stale,
            committedSize = debounced.committed,
            downgradeCandidate = debounced.candidate,
            downgradeFrames = debounced.frames,
        )
    }

    private data class SizeDebounceResult(
        val committed: VehicleSize,
        val candidate: VehicleSize?,
        val frames: Int,
    )

    /** Upgrades commit immediately; downgrades need [DOWNGRADE_FRAMES]
     *  consecutive frames at the smaller bucket before committing. Rationale:
     *  the class is promoted as evidence accumulates (safe to follow), but
     *  brief MODERATE_ALT<->LARGE flips mid-overtake should not resize the box. */
    private fun debounceSize(prev: Track?, raw: VehicleSize): SizeDebounceResult {
        if (prev == null) return SizeDebounceResult(raw, null, 0)
        val committed = prev.committedSize
        if (sizeRank(raw) >= sizeRank(committed)) {
            return SizeDebounceResult(raw, null, 0)
        }
        // Proposed size is smaller than what's on the overlay.
        val nextFrames = if (raw == prev.downgradeCandidate) prev.downgradeFrames + 1 else 1
        return if (nextFrames >= DOWNGRADE_FRAMES) {
            SizeDebounceResult(raw, null, 0)
        } else {
            SizeDebounceResult(committed, raw, nextFrames)
        }
    }

    private fun sizeRank(s: VehicleSize): Int = when (s) {
        VehicleSize.CAR -> 0
        VehicleSize.TRUCK -> 1
    }

    private fun pruneStale(now: Long): Boolean {
        val before = tracks.size
        tracks.values.removeAll { t ->
            val dead = now - t.lastSeen > t.staleMs
            if (dead) recentDeaths.addLast(t.lastSeen to t.vehicle.distanceM)
            dead
        }
        while (recentDeaths.isNotEmpty() && now - recentDeaths.first().first > DEATH_MEMORY_MS) {
            recentDeaths.removeFirst()
        }
        return tracks.size != before
    }

    private fun snapshot(now: Long): RadarState {
        // Alongside-stationary detection is gated on rider speed too, so it
        // is computed at snapshot time (not in ingestTargets) - that way
        // each emitted snapshot reflects the most recent device-status
        // bikeSpeedMs against every track's current state. Null bike speed
        // defaults to "not slow" so the dock never activates without
        // confirmation that the rider is crawling.
        val riderSlow =
            (lastBikeSpeedMs ?: (ALONGSIDE_RIDER_SLOW_MS + 1)) <= ALONGSIDE_RIDER_SLOW_MS
        return RadarState(
            vehicles = tracks.values
                .map { t ->
                    val v = t.vehicle
                    val lateralM = abs(v.lateralPos) * LATERAL_FULL_M
                    val alongside = riderSlow &&
                        abs(v.speedMs) <= STATIONARY_SPEED_MS &&
                        v.distanceM <= ALONGSIDE_RANGE_Y_M &&
                        lateralM >= ALONGSIDE_MIN_LATERAL_M &&
                        (now - t.firstSeen) >= ALONGSIDE_MIN_DURATION_MS &&
                        !v.isBehind
                    if (alongside) v.copy(isAlongsideStationary = true) else v
                }
                .sortedBy { it.distanceM },
            timestamp = now,
            source = DataSource.V2,
            bikeSpeedMs = lastBikeSpeedMs,
        )
    }

    fun reset() {
        tracks.clear()
        lastBikeSpeedMs = null
        sawDeviceStatus = false
        unseenHeaderBits = 0
        recentDeaths.clear()
        firstFeedAtMs = Long.MIN_VALUE
    }

    /**
     * Map the wire's class byte to the size bucket the overlay and the
     * alert path use.
     *
     * The CLASS_* names describe signal strength rather than a vehicle
     * taxonomy. A faint return means low radar cross-section or low
     * confidence, and a real truck reads faint for the first seconds of
     * approach until enough returns accumulate to promote it. Default to
     * CAR when uncertain; [debounceSize] upgrades to TRUCK once the class
     * is promoted.
     *
     * The sibling docs repo's reference decoder maps the two faint classes
     * to a BIKE bucket. Do NOT port that here: a truck on acquisition reads
     * faint, so a BIKE branch took exactly the vehicles close-pass logging
     * most needs, and 0.7.0 removed it for that reason.
     * `classFaintClassifiesAsCar` and `classFaintAltClassifiesAsCar` pin it.
     */
    private fun classifySize(cls: Int): VehicleSize = when (cls) {
        CLASS_LARGE -> VehicleSize.TRUCK
        else -> VehicleSize.CAR
    }

    companion object {
        const val HEADER_SIZE = 2
        const val TARGET_SIZE = 9
        const val STATUS_FRAME_BIT = 0x0001
        const val DEVICE_STATUS_BIT = 0x0004

        /** Header low-byte bits 3-7. Observed on one RearVue 820 across about
         *  3.5 million frames, the low byte was only ever 0x00, 0x02, 0x03 or
         *  0x06; the high byte varied from frame to frame and is never
         *  looked at. A frame setting one of these is still decoded: dropping
         *  it would blank every target on a firmware that sets the bit on
         *  every frame. */
        const val UNSEEN_HEADER_BITS = 0x00F8

        /** Length of the full device-status frame, the only one that
         *  carries the rider speed. */
        private const val DEVICE_STATUS_FULL_SIZE = 6

        /** Where the rider-speed byte sits in that frame. */
        private const val BIKE_SPEED_INDEX = 5

        // Named for what the return looks like, not for any vehicle. The
        // same names and values are in the sibling docs repo's reference
        // decoder; keep the two spellings identical so a reader can move
        // between them.
        const val CLASS_UNKNOWN = 4
        const val CLASS_FAINT_ALT = 13
        const val CLASS_FAINT = 16
        const val CLASS_MODERATE = 23
        const val CLASS_MODERATE_ALT = 26
        const val CLASS_LARGE = 36

        const val MOVING_SPEED_MS = 1f
        const val STALE_MOVING_MS = 800L
        const val STALE_PARKED_MS = 5000L
        const val LATERAL_FULL_M = 3.0f

        /** Consecutive frames required at a smaller size before committing a
         *  downgrade. ~90 ms per frame observed, so 5 ~= 450 ms. */
        const val DOWNGRADE_FRAMES = 5

        /** Raw byte[8] value the radar emits when no lateral velocity is
         *  available for that target. Decoded as a null [Vehicle.speedXMs]. */
        const val LATERAL_VELOCITY_SENTINEL = 0x80

        // ── Birth informativeness (born-close alert gate support) ───────
        /** Births within this window after the first feed (or after
         *  [reset]) are uninformative: tracks appearing then describe a
         *  world that predates the decoder, not objects that just came
         *  into range. */
        const val BIRTH_WARMUP_MS = 2000L

        /** How long a track death stays relevant for reacquisition
         *  matching. The moving-track prune fires after only
         *  [STALE_MOVING_MS], so a follower briefly occluded (van
         *  between, corner blackout, notification gap) routinely dies
         *  and is reborn seconds later. */
        const val DEATH_MEMORY_MS = 3000L

        /** A birth within this range of a recent death is treated as the
         *  same physical vehicle reacquired. */
        const val REACQUIRE_RANGE_TOLERANCE_M = 5

        // ── Alongside-stationary gate ────────────────────────────────────
        // Parked / queued vehicles in the next lane while the rider crawls
        // past sit on the radar at very close range with ~zero closing
        // speed for many seconds, and their class-sized filled boxes end
        // up overlapping the rider chevron at the top of the panel.
        // Gating these into a hollow edge-docked render needs ALL of
        // these constants to hold; the moment any breaks, the next
        // snapshot reverts to a normal filled box (the visual jump is
        // the attention cue that the target has just woken up).
        /** |speedY| <= this counts as "near-stationary". With Float
         *  speedMs at the radar's native 0.5 m/s quantum, a target at
         *  real |closing| <= 1.0 m/s satisfies the gate (raw bytes -2,
         *  -1, 0, 1, 2). Same value as [MOVING_SPEED_MS] on purpose -
         *  they share the "is this thing moving" boundary. */
        const val STATIONARY_SPEED_MS = 1f

        /** Maximum rangeY (m) for the alongside dock to consider a target.
         *  Beyond this the target box is too far down the panel to ever
         *  collide with the rider chevron, so normal rendering is fine. */
        const val ALONGSIDE_RANGE_Y_M = 8

        /** Minimum |rangeX| (m) for the alongside dock. A target dead
         *  behind the rider is not the parked-car case - it might be a
         *  follower and must keep its centre-lane render. The overlay's
         *  fallback for a target the dwell has not yet docked,
         *  `RENDERER_STATIONARY_MIN_LATERAL` (RadarThreatRender.kt), is
         *  stricter on purpose, about 0.9 m: change one, read the other. */
        const val ALONGSIDE_MIN_LATERAL_M = 0.5f

        /** Rider speed (m/s) at or below which alongside-stationary
         *  docking applies. At cruising speed even truly parked cars sweep
         *  past quickly and never linger over the chevron; only crawling
         *  traffic produces the multi-second overlap that motivated this
         *  rule. 2.75 m/s catches raw bytes 0..11 inclusive, matching the
         *  prior 10 km/h gate exactly (raw 11 = 9.9 km/h rounded to 10 was
         *  at the edge; raw 12 = 10.8 km/h was just above). */
        const val ALONGSIDE_RIDER_SLOW_MS = 2.75f

        /** Minimum dwell time (ms) on a track before the dock activates.
         *  Prevents the visual mode from flipping for a brief slow target
         *  that's about to start closing. */
        const val ALONGSIDE_MIN_DURATION_MS = 3000L

        // ── Lateral-unknown sentinel ─────────────────────────────────────
        /** rangeY (m) at or above which `rangeXBits = 0` STARTS a
         *  lateral-unknown run rather than reading as a real centred target.
         *  Below it a literal zero is plausible (target directly behind), so a
         *  run cannot begin there. It can CONTINUE there: a run already
         *  carrying a held-over offset does not end because its target came
         *  close, and one captured track kept sending zero bits from 76 m down
         *  to 5 m.
         *
         *  That 71 m does not contradict the seconds-scale run lengths quoted
         *  at [AlertDecider.URGENT_PASS_UNMEASURED_MAX_MS]. The run is thirteen
         *  frames at the radar's target cadence, so about a second, and sits
         *  well inside that cap; the distance is large because the track's
         *  reported closing speed was absurd. Read the two together before
         *  concluding either is wrong.
         *  `RadarV2DecoderSentinelRunTest` pins both directions. */
        const val LATERAL_UNKNOWN_MIN_RANGE_Y_M = 10f

        /** Previous frame's |lateralPos| floor for the lateral-unknown
         *  detection. The bug shows up as a discontinuity from a
         *  saturated lateral (|pos| ~= 1.0 -> 0.0 in one frame); a
         *  threshold of 0.5 (= 1.5 m off-centre) ensures we only flag
         *  when there's a real prior lateral signal to fall back to. */
        const val LATERAL_UNKNOWN_PREV_LATERAL_THRESHOLD = 0.5f
    }
}
