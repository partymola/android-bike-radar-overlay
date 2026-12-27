// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Edge-tracking state machine for the post-ride summary, extracted from
 * `RideEndReporter.maybePostRideSummary` so its off<->on transitions and the
 * dwell/posted gating are unit-testable without the service.
 *
 * The DECISIONS (when a summary is meaningful, how long a gap starts a new
 * ride) live in [RideSummaryNotificationDecider]; this owns the state
 * threading, the action sequence and the rule that a return after a posted
 * summary starts a new ride too. It is pure: the caller supplies
 * the radar's off and on instants, the clock, the thresholds, and a lazy
 * [evaluatePost] that takes the stats snapshot and applies
 * [RideSummaryNotificationDecider.isMeaningful] only when invoked. The tracker
 * invokes it solely on the post path (radar off, not yet posted, past the
 * dwell), so the summary is never read right after a disconnect, when the
 * accumulator's main-thread writer can still be in its cancellation tail. The
 * checkpoint is read there ([RideCheckpointCoordinator.tick]).
 *
 * It also decides where a mid-ride restart is reported: on the summary of the
 * ride it happened in, or in a notice of its own ([Action.ReportRestart]) when
 * that ride is over or too short for a summary, so it does not land on the next
 * ride's summary (`RestartCauseServiceTest.theNextRideDoesNotReportARestartFromTheRideBefore`).
 * A restart owed by an earlier start that ran no ride, or that died itself
 * before reporting it ([RestartDebt]), goes through the same rules at the next
 * start that runs, timed from the death of the ride's own process.
 */
internal object RideSummaryEdgeTracker {

    /**
     * @property restartSinceMs the monotonic instant of the mid-ride death the
     *   service came up after, while that restart is still to be reported on a
     *   summary; null otherwise.
     * @property restartNoticed a notice has already reported that restart; the
     *   ride's own summary, if it gets one, still carries it.
     */
    data class State(
        val lastRadarOffSinceMs: Long? = null,
        val rideSummaryPosted: Boolean = false,
        val restartSinceMs: Long? = null,
        val restartNoticed: Boolean = false,
    )

    sealed interface Action {
        /** Radar reconnected after a long off-gap, after the dwell with a ride
         *  waiting to be saved, or after a summary posted: begin a fresh ride
         *  accumulator. */
        object ResetRideStats : Action

        /** Post the summary + append ride history for [snapshot]; [offInstantMs] is
         *  the monotonic ride-end instant (the radar-off moment, not "now").
         *  [reportsRestart]: the summary carries the restart item. */
        data class PostSummary(val snapshot: RideStatsSnapshot, val offInstantMs: Long, val reportsRestart: Boolean = false) : Action

        /** Report the restart on its own: its ride stopped with no summary, the
         *  radar has not streamed for a dwell since the restart, the service is
         *  stopping, or the next ride is starting. */
        object ReportRestart : Action
    }

    data class Outcome(val state: State, val actions: List<Action>)

    /**
     * Advance the tracker one pass. The caller makes one at each of the radar's
     * edges as well as on the walk-away tick, so every off and every return is
     * seen (`RideSaveServiceTest.aRadarBackAtTheRidersTimeSavesTheRideAndStartsAnotherWithNoTick`).
     *
     * @param radarOffSinceMs the monotonic instant the radar went off, or null if
     *   the radar is currently on.
     * @param radarOnSinceMs the monotonic instant the radar's current stream
     *   began, or null if it is not streaming. A return is judged on it, not on
     *   [nowMs], so a late pass does not lengthen the stop
     *   (`a return is judged on when the radar came back, not on the pass that sees it`).
     * @param radarUpSinceStart the radar has streamed since the service started.
     *   Until it has, a pending restart's gap is the off-episode [afterRestart]
     *   begins: a radar that never streams again has no off-instant at all.
     * @param rideWaiting the checkpoint holds a ride worth saving.
     * @param evaluatePost lazy post check: returns the snapshot to post, or null
     *   to skip. Invoked only on the post path, so it can safely take the stats
     *   snapshot inside.
     */
    fun onTick(
        prev: State,
        radarOffSinceMs: Long?,
        radarOnSinceMs: Long?,
        radarUpSinceStart: Boolean,
        nowMs: Long,
        longOffMs: Long,
        dwellMs: Long,
        rideWaiting: Boolean,
        evaluatePost: () -> RideStatsSnapshot?,
    ): Outcome {
        val restartSinceMs = prev.restartSinceMs
        val restartPending = restartSinceMs != null
        if (restartSinceMs != null && !radarUpSinceStart) {
            val due = !prev.restartNoticed && nowMs - restartSinceMs >= dwellMs
            return Outcome(
                prev.copy(restartNoticed = prev.restartNoticed || due),
                if (due) listOf(Action.ReportRestart) else emptyList(),
            )
        }

        if (radarOffSinceMs == null) {
            val wasOffSince = prev.lastRadarOffSinceMs
            if (wasOffSince == null || radarOnSinceMs == null) return Outcome(prev, emptyList())
            // Reset on a long gap (a genuinely new ride), and ALSO whenever
            // a summary was posted for the previous segment: posting has
            // already handed those totals over for the ride history, so
            // carrying the same accumulator forward makes
            // the next off-episode append a second row that counts this
            // segment's vehicles detected behind, close passes and distance
            // twice. The posted flag must never be cleared without resetting
            // the accumulator that earned it. A ride waiting to be saved ends
            // at the dwell, as it would have had a pass run then.
            val endsRideMs = if (rideWaiting) dwellMs else longOffMs
            val newRide = RideSummaryNotificationDecider.shouldStartNewRide(radarOnSinceMs - wasOffSince, endsRideMs)
            // The same ride goes on, and keeps a pending restart for its summary.
            if (!newRide && !prev.rideSummaryPosted) return Outcome(prev.copy(lastRadarOffSinceMs = null), emptyList())
            // The reset first: until it runs, the new ride's frames count for
            // neither ride.
            val actions = if (restartPending && !prev.restartNoticed) {
                listOf(Action.ResetRideStats, Action.ReportRestart)
            } else {
                listOf(Action.ResetRideStats)
            }
            return Outcome(State(), actions)
        }

        // Radar is off: track the off-instant. Skip the snapshot (and any post)
        // while already posted or still inside the dwell.
        if (prev.rideSummaryPosted || nowMs - radarOffSinceMs < dwellMs) {
            return Outcome(prev.copy(lastRadarOffSinceMs = radarOffSinceMs), emptyList())
        }
        val snapshot = evaluatePost()
        if (snapshot != null) {
            return Outcome(
                State(lastRadarOffSinceMs = radarOffSinceMs, rideSummaryPosted = true),
                listOf(Action.PostSummary(snapshot, radarOffSinceMs, reportsRestart = restartPending)),
            )
        }
        // Evaluated on every tick past the dwell, so the notice goes once.
        val notice = restartPending && !prev.restartNoticed
        return Outcome(
            prev.copy(lastRadarOffSinceMs = radarOffSinceMs, restartNoticed = prev.restartNoticed || notice),
            if (notice) listOf(Action.ReportRestart) else emptyList(),
        )
    }

    /** A service come up with a mid-ride restart to report, from a death at
     *  [diedAtMs]. The restart gap is an off-episode from the death, so the
     *  radar's first stream is judged against the new-ride gap even with no
     *  tick before it
     *  (`RestartCauseServiceTest.aRadarFirstStreamingPastTheGapWithNoTickBeforeIsANewRide`,
     *  `aDeathTheGapBeforeTheStartIsNoticedAndTheNextRideIsClean`). */
    fun afterRestart(diedAtMs: Long) = State(lastRadarOffSinceMs = diedAtMs, restartSinceMs = diedAtMs)

    /** The service is stopping: a restart not yet reported is reported now. */
    fun onStop(state: State): Outcome = if (state.restartSinceMs != null && !state.restartNoticed) {
        Outcome(state.copy(restartNoticed = true), listOf(Action.ReportRestart))
    } else {
        Outcome(state, emptyList())
    }
}
