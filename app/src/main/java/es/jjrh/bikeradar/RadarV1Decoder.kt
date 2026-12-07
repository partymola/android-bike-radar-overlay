// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlin.math.abs

/**
 * Stateful decoder for legacy-stream notifications on `6a4e3203`.
 *
 * Implements the packet layout specified in the protocol repo, which is the
 * authority for it. Where this differs from that repo, the difference is a
 * safety decision rather than style, so do not "restore" it:
 *
 *  - The Kotlin reference decoder writes `speedMs = null`; [Vehicle.speedMs]
 *    here is a non-null Float, so this writes [NO_CLOSING_SPEED] instead. That
 *    value is NOT a claim that the vehicle is stationary. It is the fail-closed
 *    sentinel: every gate that could act on closing speed asks for a NEGATIVE
 *    speed past a positive floor, so a zero can never arm one. Writing a
 *    plausible-looking guess here, or deriving one from successive distances,
 *    would arm the urgent cue off a number the radar never sent.
 *  - [Vehicle.lateralUnknown] is set on every track. The stream carries no
 *    lateral channel at all, and `lateralPos = 0f` means "same lane, dead
 *    centre" to every consumer that reads it. Without the flag, close-pass
 *    detection would score each track as a nil-clearance pass.
 *  - The protocol repo's reference decoders key a track on `vid & 0x7F` and
 *    join two bit-6 siblings only within one packet, 2 m or less apart,
 *    keeping the nearer. This also continues a track across packets (the
 *    repo suggests that rule with a 2 s window; this one uses a shorter
 *    window, below), keeps the form with a live track when it joins two in
 *    a packet, keeps two live tracks two, and of two records on one vid
 *    keeps the nearer rather than the last (`RadarV1TrackIdentityTest`).
 *    Bit 6 was read as a flag on one radar unit in its range-only mode, six
 *    rides with traffic; no capture shows whether any radar uses it as part
 *    of the id, so the two forms are joined only by the rules below.
 *
 * What this stream CAN drive: the distance-scored awareness tiers, the
 * all-clear, and the overlay's range rendering. What it cannot: the urgent
 * cue, close-pass detection, and anything lateral. `RadarV1SafetyTest` pins
 * both halves of that, and it is the test to read before widening this.
 *
 * Maintains a set of active tracks keyed by `vid & 0x7F`; each threat packet
 * refreshes the tracks it mentions, and any track unseen for [STALE_MS] is
 * dropped. A track's [Vehicle.id] and [Vehicle.bornAtMs] are fixed when it is
 * first seen, so one seen again after it was dropped is a new birth, as on
 * the full-data stream. Not thread-safe; call from a single coroutine.
 *
 * Packet layout (see the protocol repo's legacy-stream section):
 *   1 byte, low nibble = 0x2:         heartbeat (liveness only)
 *   6 bytes, byte[0] == 0x06:         sector amplitude (not decoded)
 *   1 + 3N bytes (N = 1..6):          [seq][vid, dist, flag]*N
 *     vid == 0x00                     "no vehicle" placeholder; skip
 *     vid == 0xFD, the packet's first record,
 *       dist == 0, flag == 0          skip, refreshing no track; any other
 *                                     0xFD is key 125, deliberately
 *                                     (`RadarV1SafetyTest`'s `aVid0xFDRecord*`)
 *     vid  < 0x80                     bit 7 = vehicle-present flag; skip
 *     otherwise key = vid & 0x7F; of two records on one key in a packet the
 *       nearer is kept. On the one unit captured, bit 6 sets and clears
 *       within running tracks, so a record on the sibling key (key ^ 0x40)
 *       is:
 *       - one car with the other form in its packet when 2 m or less apart,
 *         kept on the form with a live track, else the nearer (two live
 *         tracks stay two);
 *       - the sibling's track, moved to this key with its id and birth,
 *         when the packet names no record on the sibling key, the track was
 *         heard within [SIBLING_CONTINUITY_MS] and is within 10 m;
 *       - otherwise a new car, counted as `split` when the sibling key has
 *         a live track. A sibling record at distance 0xFF names its key, so
 *         it blocks continuation and the old track stays listed beside the
 *         new one until it ages out.
 *       The costs: two cars on sibling ids that never share a packet show as
 *       one when the later appears within that window and 10 m of the
 *       earlier, and the later is silent until it reaches a band above the
 *       highest the earlier was heard at, so wholly silent if the earlier
 *       was heard at 3 (`aDifferentCarOnTheSiblingIdSoonAfterIsTakenForTheFirst`);
 *       and one car unreported for longer than that window, but under
 *       [STALE_MS], that comes back on the sibling id shows as two, is
 *       announced again and counted again. A new track's id is its key, or
 *       the sibling key when the sibling's track already publishes that
 *       (`RadarV1TrackIdentityTest`)
 *     dist = uint8 metres (0xFF = "far/uncertain" sentinel; skip)
 *     flag = uint8 state flag (values 0 or 1; meaning unconfirmed, not a
 *            velocity - public write-ups calling it approach speed are wrong)
 */
class RadarV1Decoder(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val staleMs: Long = STALE_MS,
) {
    private data class Track(val vehicle: Vehicle, val lastSeen: Long)

    private val tracks = HashMap<Int, Track>()

    /**
     * Per-session packet tallies, for the one diagnostic line the link
     * journals when a legacy session ends.
     *
     * They exist because `sync_log`-style "the stream was live" cannot
     * separate the failure modes that matter on hardware nobody here owns.
     * A silent stream, a stream of pure heartbeats over an empty road, a
     * stream this decoder cannot parse, and a stream it parses to nothing
     * because every record hits a sentinel all look identical from outside:
     * the link is up and no targets appear. Only the counts tell them apart,
     * and only the decoder can count them, because the packet classifier is
     * private to it.
     *
     * Deliberately NOT behind the capture-log toggle: a reporter who never
     * finds that switch still sends a diagnostic bundle, and this is the line
     * that makes their report actionable.
     */
    var heartbeats: Int = 0
        private set
    var threatPackets: Int = 0
        private set

    /** Records past the skip rules, a record that lost to a nearer one of
     *  the same car in its packet included. */
    var recordsAccepted: Int = 0
        private set

    /** Tracks born on a key whose sibling key already had a live track. */
    var siblingSplits: Int = 0
        private set
    var unparsedPackets: Int = 0
        private set

    /**
     * One line naming which of the failure modes this session hit. Read by
     * the link controller when the stream ends.
     *
     * `frames` counts every payload, so `frames == heartbeats` is an empty
     * road and `frames == 0` is a radar that ACKed the subscribe and sent
     * nothing at all.
     */
    fun sessionTally(frames: Int): String = "frames=$frames hb=$heartbeats threat=$threatPackets rec=$recordsAccepted split=$siblingSplits unparsed=$unparsedPackets"

    /**
     * Feed one notification payload. Returns a new [RadarState] when the
     * visible track set changed, else null.
     *
     * A heartbeat returns null unless it aged a track out, which is correct
     * for the state bus but means the CALLER must treat every payload as
     * liveness for its watchdog rather than only the ones that return a
     * state. A silent stream and a stream of pure heartbeats are different
     * conditions and only the caller can tell them apart.
     */
    fun feed(payload: ByteArray): RadarState? {
        val now = nowMs()
        val changed = when {
            payload.size == 1 -> {
                heartbeats++
                pruneStale(now)
            }
            payload.size == 6 && payload[0] == 0x06.toByte() -> pruneStale(now)
            isThreatPacket(payload) -> {
                threatPackets++
                ingestThreat(payload, now)
            }
            else -> {
                unparsedPackets++
                pruneStale(now)
            }
        }
        return if (changed) snapshot(now) else null
    }

    /**
     * The spec's full detection rule, including the low-nibble type tag.
     *
     * The length test alone accepts any packet family whose length happens to
     * be 1+3N, and the hardware this path serves is precisely the hardware
     * nobody has a capture of. A misparsed packet becomes a phantom vehicle at
     * whatever range its bytes imply, and the born-close ghost filter cannot
     * catch it here because legacy tracks carry no birth distance
     * (`RadarV1TrackIdentityTest.aRangeOnlyTrackCarriesNoBirthDistance`).
     * The nibble is one comparison and it is what the protocol notes
     * actually specify.
     */
    private fun isThreatPacket(payload: ByteArray): Boolean = payload.size >= 4 &&
        (payload.size - 1) % 3 == 0 &&
        (payload[0].toInt() and 0x0F) == 0x02

    /** The current track set without feeding a payload, so a caller can
     *  refresh liveness on a heartbeat that changed nothing. */
    fun currentState(): RadarState = snapshot(nowMs())

    private fun ingestThreat(payload: ByteArray, now: Long): Boolean {
        val pruned = pruneStale(now)
        val named = HashSet<Int>()
        val reported = LinkedHashMap<Int, Int>()
        payload.drop(1).chunked(3).forEachIndexed { index, triple ->
            if (triple.size < 3) return@forEachIndexed
            val vid = triple[0].toInt() and 0xFF
            val dist = triple[1].toInt() and 0xFF
            // The flag byte is not a velocity, so it is not surfaced; it is
            // read only for the 0xFD skip. See the class KDoc.
            val flag = triple[2].toInt() and 0xFF
            if (vid == 0x00 || vid < 0x80) return@forEachIndexed
            if (index == 0 && vid == 0xFD && dist == 0 && flag == 0) return@forEachIndexed
            val key = vid and 0x7F
            named += key
            if (dist == 0xFF) return@forEachIndexed
            recordsAccepted++
            reported[key] = minOf(dist, reported[key] ?: dist)
        }
        val merged = HashSet<Int>()
        for ((key, dist) in reported) {
            if (key in merged) continue
            val sibling = key xor SIBLING_BIT
            val siblingDist = reported[sibling]
            val own = tracks[key]
            val other = tracks[sibling]
            when {
                own == null && siblingDist != null && abs(siblingDist - dist) <= SAME_CAR_IN_PACKET_M -> {
                    merged += sibling
                    val nearest = minOf(dist, siblingDist)
                    if (other != null) {
                        refresh(sibling, other, nearest, now)
                    } else {
                        bear(if (siblingDist < dist) sibling else key, nearest, now)
                    }
                }
                own != null -> refresh(key, own, dist, now)
                other != null &&
                    sibling !in named &&
                    now - other.lastSeen <= SIBLING_CONTINUITY_MS &&
                    abs(other.vehicle.distanceM - dist) <= CONTINUITY_M -> {
                    tracks.remove(sibling)
                    refresh(key, other, dist, now)
                }
                else -> bear(key, dist, now)
            }
        }
        return pruned || reported.isNotEmpty()
    }

    private fun refresh(key: Int, track: Track, dist: Int, now: Long) {
        tracks[key] = Track(track.vehicle.copy(distanceM = dist, heardAtMs = now), lastSeen = now)
    }

    private fun bear(key: Int, dist: Int, now: Long) {
        val sibling = tracks[key xor SIBLING_BIT]
        if (sibling != null) siblingSplits++
        tracks[key] = Track(
            vehicle = Vehicle(
                id = if (sibling?.vehicle?.id == key) key xor SIBLING_BIT else key,
                distanceM = dist,
                speedMs = NO_CLOSING_SPEED,
                size = VehicleSize.CAR,
                lateralUnknown = true,
                heardAtMs = now,
                bornAtMs = now,
            ),
            lastSeen = now,
        )
    }

    private fun pruneStale(now: Long): Boolean {
        val before = tracks.size
        tracks.values.removeAll { now - it.lastSeen > staleMs }
        return tracks.size != before
    }

    private fun snapshot(now: Long): RadarState = RadarState(
        vehicles = tracks.values.map { it.vehicle }.sortedBy { it.distanceM },
        timestamp = now,
        source = DataSource.V1,
    )

    /** Force-drop all tracks, e.g. on disconnect. */
    fun reset() {
        tracks.clear()
        // The tallies are per SESSION, and reset is what ends one. Leaving
        // them standing is harmless only while every caller builds a fresh
        // decoder per session, which is a property of the caller rather than
        // of this class; a reused decoder would then report one session's
        // counts against the next and nothing would say so.
        heartbeats = 0
        threatPackets = 0
        recordsAccepted = 0
        siblingSplits = 0
        unparsedPackets = 0
    }

    companion object {
        /** Drop a track unseen for longer than this. The threat cadence is
         *  sub-second per track in heavy traffic; 2 s smooths sparse traffic
         *  without holding vanished vehicles. */
        const val STALE_MS = 2000L

        /** The stream carries no velocity. Zero is the fail-closed sentinel,
         *  not a measurement - see the class KDoc. */
        const val NO_CLOSING_SPEED = 0f

        private const val SIBLING_BIT = 0x40
        private const val SAME_CAR_IN_PACKET_M = 2
        private const val CONTINUITY_M = 10

        /** Largest bit-6 handover gap on the one unit captured: 284 ms over
         *  63 handovers. */
        private const val SIBLING_CONTINUITY_MS = 800L
    }
}
