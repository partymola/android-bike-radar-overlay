// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Owns the eBike live-data snapshot and everything derived from it. The
 * read-only [EBikeStatusReader] (lifecycle kept by [BikeRadarService]) pushes
 * each fresh snapshot here via [onSnapshot]; this class caches it (for the
 * AlertDecider stationary override, ride distance, the radar-drop freshness
 * gate and [WalkAwayArmingGate]), logs a delta-only capture line, threads the
 * pure [RideEdgeDetector] (ride STARTED/ENDED -> HA) and [RidingSpeedGate], and
 * reports each change of the lock state it hears to [reportLock] and the drive
 * battery level to [reportBattery] for Home Assistant, which must not block:
 * they are called on the reader's loop.
 *
 * Extracted off the service so the orchestration around those detectors is
 * unit-testable without Android: the clock, capture-log writer, ride-edge,
 * lock and battery publishers, pause state and ISO-timestamp source are
 * injected. No bonded eBike / flag off / permission missing -> [onSnapshot] is
 * simply never called and [snapshot] stays null, the graceful-degradation path
 * radar-only riders take.
 */
internal class EBikeSnapshotCoordinator(
    private val clock: () -> Long,
    private val clog: (String) -> Unit,
    private val publishRideEdge: (edge: String, isoTime: String) -> Unit,
    private val nowIso: () -> String,
    private val reportLock: (locked: Boolean, isoTime: String) -> Unit = { _, _ -> },
    private val reportBattery: (pct: Int) -> Unit = {},
    private val isPaused: () -> Boolean = { false },
) {
    @Volatile private var lastSnapshot: LiveDataSnapshot? = null

    @Volatile private var lastSnapshotMs: Long = 0L

    // Absolute odometer at the first snapshot of this session; the capture log
    // writes `odo_delta_m = current - baseline` rather than the absolute
    // (privacy hardening, see EBikeCaptureFormatter).
    @Volatile private var sessionStartOdometerM: Long? = null

    // Ride-edge detector state, mutated inside onSnapshot on the reader's
    // thread, and by forget() once the reader has stopped. See RideEdgeDetector.
    @Volatile private var rideEdgeState: RideEdgeDetector.State = RideEdgeDetector.State()

    // Speed-based riding confirmation (see RidingSpeedGate). An unlocked bike is
    // merely awake - a garage power-on looks identical to a mid-ride bike on the
    // lock bit alone - so the radar-drop cue asks this instead. Written like
    // rideEdgeState.
    @Volatile private var ridingState: RidingSpeedGate.State = RidingSpeedGate.State()

    // Sticky: true once any snapshot has arrived, i.e. the rider has a Bosch
    // eBike streaming. Stays true through a Flow dropout so a momentarily-null
    // snapshot doesn't reclassify an eBike rider as radar-only; only forget()
    // clears it.
    @Volatile private var everSeen: Boolean = false

    // The last lock state passed to reportLock; guarded by this. Kept through a
    // reconnection, whose first frames carry no lock, and through
    // forgetSilentLock, so neither reports a lock the bike never changed
    // (`theSameLockHeardAfterAReconnectionIsNotReportedAgain`,
    // `droppingASilentLockDoesNotMakeTheNextLockNew`).
    private var lastLockHeard: Boolean? = null

    // The last level passed to reportBattery and when, on [clock]; guarded by
    // this. Not moved while paused, so the first frame after the pause offers
    // its level if it differs from the last offered or the heartbeat fell due
    // (`aLevelHeardDuringAPauseGoesOutAtTheFirstFrameAfterIt`,
    // `anUnchangedLevelWhoseHeartbeatFellDueDuringAPauseGoesOutAfterIt`).
    private var lastBatteryOffered: Int? = null
    private var lastBatteryOfferMs = 0L

    /** The snapshot for the alert path and ride distance: null unless one
     *  arrived within [ALERT_FRESH_MS]. Aged on [clock], the clock that
     *  stamped it, so no caller can age it on another. Null hands the decider
     *  back to the radar's own speed, the radar-only rider's path. On a radar
     *  that reports no rider speed that leaves no speed at all, and so no
     *  urgent path until Flow resumes; that is deliberate and pinned by
     *  `OverlayPipelineDrivingTest.aStaleEBikeOnARadarWithNoSpeedLeavesNoUrgentPath`.
     *  The rest is pinned by `EBikeSnapshotCoordinatorTest` and
     *  `OverlayPipelineDrivingTest.aStale*`. */
    fun snapshot(): LiveDataSnapshot? = lastSnapshot?.takeIf { isFresh() }

    /** The last snapshot however old, less any lock [forgetSilentLock] dropped,
     *  for callers that apply their own age gate against [snapshotAtMs]
     *  ([WalkAwayArmingGate], the radar-drop cue) or only display it. Never
     *  feed this to the alert path. */
    fun lastSnapshotAnyAge(): LiveDataSnapshot? = lastSnapshot

    /** Drop a lock the bike is no longer sending, and keep the rest. Called
     *  when the radar begins a ride: a silent bike's lock was read before it,
     *  and would otherwise stand through a ride on which the bike never
     *  streams. A lock the bike is still sending is live, so it stays. An
     *  unlocked reading is never dropped, because the forgot-to-lock reminder
     *  needs it; the cost is that an earlier ride's "unlocked" can outlast a
     *  silent ride. Holds the lock [onSnapshot] writes under, so a frame
     *  arriving mid-call is never overwritten by the older copy. True when a
     *  lock was dropped. */
    fun forgetSilentLock(): Boolean = synchronized(this) {
        val snap = lastSnapshot
        if (snap?.systemLocked == true && !isFresh()) {
            lastSnapshot = snap.copy(systemLocked = null)
            true
        } else {
            false
        }
    }

    /** Back to "no eBike" for a rider who switched eBike data off or unpaired
     *  the bike, so nothing that reads [lastSnapshotAnyAge] or
     *  [hasEverSeenSnapshot] with no age limit keeps acting on it. Not on a
     *  Bluetooth-off, which keeps the last reading
     *  (`BikeRadarServiceEBikeTest.switchingEBikeDataOffStopsARunningReader`).
     *  The caller must have stopped the reader first: a frame arriving after
     *  this would put the reading back. */
    fun forget() = synchronized(this) {
        lastSnapshot = null
        lastSnapshotMs = 0L
        everSeen = false
        sessionStartOdometerM = null
        lastLockHeard = null
        lastBatteryOffered = null
        lastBatteryOfferMs = 0L
        rideEdgeState = RideEdgeDetector.State()
        ridingState = RidingSpeedGate.State()
    }

    /** True once any eBike snapshot has arrived (sticky until [forget]) - i.e. this
     *  is an eBike rider, not a radar-only one. Read by the drop cue's
     *  track-presence fallback, which it withdraws from an eBike rider, and by
     *  the service's journal line when eBike data is switched off. */
    fun hasEverSeenSnapshot(): Boolean = everSeen

    /** Monotonic (elapsedRealtime) ms of the last snapshot. The radar-drop cue trusts
     *  `system_locked == false` only while this is fresh: a stale snapshot means
     *  the eBike link itself dropped (rider walked away), so "unlocked" can no
     *  longer be believed. */
    fun snapshotAtMs(): Long = lastSnapshotMs

    private fun isFresh(): Boolean = clock() - lastSnapshotMs <= ALERT_FRESH_MS

    /** When the current ride was first confirmed, or null unless the bike has
     *  recently been ridden: a sustained above-walking-pace spell within the
     *  freshness window (see [RidingSpeedGate]). The radar-drop cue's eBike
     *  confirmation, in place of the bare unlock bit, since a bike powered on
     *  in a garage is unlocked but not moving and must stay silent. The
     *  instant dates a ride with no radar. */
    fun ridingSinceMs(nowMs: Long): Long? = RidingSpeedGate.ridingSinceMs(ridingState, nowMs)

    /**
     * Handle a fresh live-data snapshot: cache it for the AlertDecider
     * stationary override, ride distance and the walk-away arming gate, append
     * a delta-only line to the capture log, and drive the riding-speed and
     * ride-edge detectors.
     */
    fun onSnapshot(snap: LiveDataSnapshot) {
        synchronized(this) {
            lastSnapshot = snap
            lastSnapshotMs = clock()
            // Under the lock, so the reports go out in the order the frames came in.
            val locked = snap.systemLocked
            if (locked != null && locked != lastLockHeard) {
                lastLockHeard = locked
                reportLock(locked, nowIso())
            }
            // Frames come several times a second; the level goes when it
            // changes and on the heartbeat (`aRepeatedLevelIsOfferedOnce`,
            // `anUnchangedLevelIsOfferedAgainAtTheHeartbeat`), and not while
            // alerts are paused (`noLevelIsOfferedWhileAlertsArePaused`).
            val soc = snap.batterySoc
            val due = soc != lastBatteryOffered || lastSnapshotMs - lastBatteryOfferMs >= HaPublisher.BATTERY_HA_HEARTBEAT_MS
            if (soc != null && soc in 0..100 && due && !isPaused()) {
                lastBatteryOffered = soc
                lastBatteryOfferMs = lastSnapshotMs
                reportBattery(soc)
            }
        }
        everSeen = true
        // Capture odometer baseline on first sighting, then log the snapshot
        // delta-only. format() returns null when every field is still
        // unobserved so we skip logging empty stubs.
        if (sessionStartOdometerM == null) {
            sessionStartOdometerM = snap.odometerM
        }
        EBikeCaptureFormatter.format(snap, sessionStartOdometerM)?.let(clog)
        // Speed-based riding confirmation for the radar-drop cue. Folded here so
        // it sees every frame (the cue's tick only samples the cached result).
        ridingState = RidingSpeedGate.next(
            prev = ridingState,
            nowMs = lastSnapshotMs,
            speedMs = RidingSpeedGate.speedMs(snap.speedRaw),
        )
        // Feed the edge detector; on STARTED / ENDED publish to HA so
        // dashboards and automations have bike-truth ride boundaries
        // (independent of GPS drift on the office side).
        val (nextState, edge) = RideEdgeDetector.next(rideEdgeState, snap)
        rideEdgeState = nextState
        if (edge != RideEdgeDetector.Edge.NONE) {
            val edgeName = if (edge == RideEdgeDetector.Edge.STARTED) "started" else "ended"
            val nowIsoTime = nowIso()
            clog("# ebike ride_edge=$edgeName t=$nowIsoTime")
            publishRideEdge(edgeName, nowIsoTime)
        }
    }

    companion object {
        /** Measured over the ride captures, timing each `ebike` line by the
         *  radar frames around it: snapshots arrive several times a second
         *  while Flow streams, and 75 of the 80 captures with eBike data never
         *  gap over 1.5 s. The other five went quiet for over 3 s, three of
         *  them for over 20 s, which is what this acts on. `CorpusReplayGate`
         *  ages the replayed snapshots by this value.
         *  The UI's status freshness, [EBIKE_DATA_FRESH_MS], is longer on
         *  purpose: a status row can wait, the alert path cannot. */
        const val ALERT_FRESH_MS = 3_000L
    }
}
