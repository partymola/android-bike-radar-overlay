// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Is the app currently working the radar link, having no decoded frames yet?
 *
 * This answers one input to the shared device vocabulary rather than
 * returning a status of its own. It used to be a second three-state enum, so
 * the radar had two vocabularies: the Settings card said "Connected /
 * Connecting / Not in range" while the home row said "Live / Connecting / No
 * signal" about the same radar in the same instant.
 *
 * What is NOT here, deliberately: "connected" means decoded target frames are
 * arriving, which is the question the rider is actually asking, and a battery
 * reading is not evidence of it - the setup sequence publishes one on every
 * attempt that reaches its battery step, so a radar aborting and retrying
 * every 1.5 s keeps a reading permanently fresh while sending no targets at
 * all. Frame freshness is the caller's `fresh` input.
 *
 * A link that closed recently still counts as connecting for
 * [RECENT_OFF_MS]: an aborting radar cycles connect/abort with ~1.5 s gaps,
 * and without the bridge the card would flap between two states at that
 * cadence. An abort after a GATT call threw is the exception: it backs off
 * like any failed attempt (`aHandshakeWhoseGattCallThrowsBacksOff`), so the
 * card can read No signal between those attempts. The bridge reads [RadarLinkState.radarLinkClosedAtMs], which every
 * attempt that opened the link moves, not the off-episode start, which a
 * failing radar does not move (`anAbortingRadarKeepsReadingConnecting`).
 *
 * [nowMs] is elapsedRealtime - the caller must not pass wall clock, which the
 * Settings screens' own tick uses for battery freshness.
 *
 * Scope worth knowing before widening it: [RadarLinkState.radarGattActive] is
 * raised once service discovery has succeeded, so an attempt that dies earlier
 * - a null GATT, or discovery itself failing - never reads as connecting and
 * the surface falls through to "No signal". This is intentionally not covered
 * here, because the state has to come from the controller rather than be
 * inferred: covering it means publishing an "attempting" signal at connect
 * time. So a link that fails at the handshake reads Connecting and one that
 * fails earlier does not; which of those a given radar does is what the
 * stored connection probe answers, and it is the thing to read before
 * deciding the earlier signal is worth building.
 */
object RadarLinkStatus {

    /** Longer than the abort loop's quick-reconnect gap (a fixed 1.5 s plus
     *  connect and discovery time; the abort path grows no backoff unless a
     *  GATT call threw), short enough that a radar genuinely gone reads No signal within two
     *  screen ticks. Deliberately NOT sized to cover an ordinary mid-ride
     *  reconnect (corpus floor ~5.3 s): stretching this window only makes a
     *  switched-off radar lie "Connecting" for longer, and a reconnect inside
     *  it already reads Connecting, which is what is happening. Note the
     *  frame-freshness window does NOT bridge such a gap on its own - the
     *  teardown calls RadarStateBus.clear(), so dataFresh goes false as soon
     *  as the stack notices the drop rather than after RADAR_FRAME_FRESH_MS.
     *  The sibling measurement lives on RADAR_DROP_VISUAL_THRESHOLD_MS. */
    const val RECENT_OFF_MS = 5_000L

    fun isConnecting(link: RadarLinkState, nowMs: Long): Boolean {
        val closedAt = link.radarLinkClosedAtMs
        return link.radarGattActive || (closedAt != null && nowMs - closedAt < RECENT_OFF_MS)
    }

    /**
     * Whether to offer the rider the "ride is over" control.
     *
     * The control silences a safety cue, so it is offered only once the radar
     * has been down long enough that the rider has already been shown the
     * disconnected banner. An ordinary mid-ride reconnect runs to a corpus
     * median of 8.4 s, so a gate on "down at all" would put a full-width
     * control that suppresses a warning on screen during routine blips, which
     * is the mis-tap this bounds. The down time is compared against the
     * banner's own threshold so the two surfaces appear together.
     *
     * Not offered in a session that never saw the radar, nor once the bike or
     * the rider has said the ride is over ([RadarLinkState.parked]). Takes the
     * whole state so a caller cannot leave one of those out;
     * `MainScreenEndRideWiringTest` pins that the home screen hands it the
     * live state.
     *
     * [nowMs] is elapsedRealtime, like [RadarLinkState.radarOffSinceMs].
     */
    fun canEndRide(link: RadarLinkState, nowMs: Long, visualThresholdMs: Long): Boolean {
        val offSinceMs = link.radarOffSinceMs ?: return false
        return link.sessionRadarConnectedMs > 0L &&
            nowMs - offSinceMs >= visualThresholdMs &&
            !link.parked
    }
}
