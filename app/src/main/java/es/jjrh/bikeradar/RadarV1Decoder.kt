// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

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
 *  - The protocol spec describes a vid `0xFD` record seen first in the
 *    packet at 0 m with flag 0 and says to skip it; both reference decoders
 *    skip every `0xFD` wherever it appears. This skips only that shape,
 *    which refreshes no track, and decodes every other `0xFD` as track 125,
 *    deliberately. `RadarV1SafetyTest`'s `aVid0xFDRecord*` tests pin it.
 *  - The Kotlin reference decoder detects a threat packet by length alone;
 *    this also checks the spec's low-nibble type tag (see [isThreatPacket]).
 *    `RadarV1SafetyTest.aPacketOfTheRightLengthButTheWrongTypeIsNotReadAsTargets`
 *    pins it.
 *
 * What this stream CAN drive: the distance-scored awareness tiers, the
 * all-clear, and the overlay's range rendering. What it cannot: the urgent
 * cue, close-pass detection, and anything lateral. `RadarV1SafetyTest` pins
 * both halves of that, and it is the test to read before widening this.
 *
 * Maintains a set of active tracks keyed by track id; each threat packet
 * refreshes the tracks it mentions, and any track unseen for [STALE_MS] is
 * dropped. Not thread-safe; call from a single coroutine.
 *
 * Packet layout (see the protocol repo's legacy-stream section):
 *   1 byte, low nibble = 0x2:         heartbeat (liveness only)
 *   6 bytes, byte[0] == 0x06:         sector amplitude (not decoded)
 *   1 + 3N bytes (N = 1..6):          [seq][vid, dist, flag]*N
 *     vid == 0x00                     "no vehicle" placeholder; skip
 *     vid == 0xFD, first record,
 *       dist == 0, flag == 0          skip (any other 0xFD is track 125)
 *     vid  < 0x80                     bit 7 = vehicle-present flag; skip
 *     otherwise track id = vid & 0x7F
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
    var recordsAccepted: Int = 0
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
    fun sessionTally(frames: Int): String = "frames=$frames hb=$heartbeats threat=$threatPackets rec=$recordsAccepted unparsed=$unparsedPackets"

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
     * The spec's full detection rule, including the low-nibble type tag that
     * the Kotlin reference decoder omits.
     *
     * The length test alone accepts any packet family whose length happens to
     * be 1+3N, and the hardware this path serves is precisely the hardware
     * nobody has a capture of. A misparsed packet becomes a phantom vehicle at
     * whatever range its bytes imply, and the born-close ghost filter cannot
     * catch it here because legacy tracks carry no birth metadata. The nibble
     * is one comparison and it is what the protocol notes actually specify.
     */
    private fun isThreatPacket(payload: ByteArray): Boolean = payload.size >= 4 &&
        (payload.size - 1) % 3 == 0 &&
        (payload[0].toInt() and 0x0F) == 0x02

    /** The current track set without feeding a payload, so a caller can
     *  refresh liveness on a heartbeat that changed nothing. */
    fun currentState(): RadarState = snapshot(nowMs())

    private fun ingestThreat(payload: ByteArray, now: Long): Boolean {
        var changed = pruneStale(now)
        payload.drop(1).chunked(3).forEachIndexed { index, triple ->
            if (triple.size < 3) return@forEachIndexed
            val vid = triple[0].toInt() and 0xFF
            val dist = triple[1].toInt() and 0xFF
            // The flag byte is not a velocity, so it is not surfaced; it is
            // read only for the 0xFD skip. See the class KDoc.
            val flag = triple[2].toInt() and 0xFF
            if (vid == 0x00 || vid < 0x80) return@forEachIndexed
            if (index == 0 && vid == 0xFD && dist == 0 && flag == 0) return@forEachIndexed
            if (dist == 0xFF) return@forEachIndexed
            val id = vid and 0x7F
            val existing = tracks[id]?.vehicle
            tracks[id] = Track(
                vehicle = Vehicle(
                    id = id,
                    distanceM = dist,
                    speedMs = NO_CLOSING_SPEED,
                    size = existing?.size ?: VehicleSize.CAR,
                    lateralUnknown = true,
                    heardAtMs = now,
                ),
                lastSeen = now,
            )
            recordsAccepted++
            changed = true
        }
        return changed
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
    }
}
