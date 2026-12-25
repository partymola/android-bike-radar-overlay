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
 * the radar-off instant, the clock, the thresholds, and a lazy [evaluatePost]
 * that takes the stats snapshot and applies [RideSummaryNotificationDecider.shouldPost]
 * only when invoked. The tracker invokes it solely on the post path (radar off,
 * not yet posted, past the dwell), which preserves the original's "snapshot only
 * once the dwell could pass" thread-safety gate - the accumulator's main-thread
 * writer can still be in its cancellation tail right after a disconnect.
 *
 * It also decides where a mid-ride restart is reported: on the summary of the
 * ride it happened in, or in a notice of its own ([Action.ReportRestart]) when
 * that ride is over or too short for a summary, so it does not land on the next
 * ride's summary (`RestartCauseServiceTest.theNextRideDoesNotReportARestartFromTheRideBefore`).
 * While a restart is pending, a return is judged on the time the radar was
 * actually off since the last tick's off-instant, the streaming in between
 * taken out, so a return no tick saw counts too
 * (`a first stream past the gap that drops before a tick sees it is a new ride`,
 * `a restart's missed return inside the gap that drops past it stays one ride`).
 * With no restart pending, a return no tick saw is deliberately not judged at
 * all, so only a restart's rides are cut this way
 * (`a clean rider's return no tick saw starts no new ride, past the gap or inside it`).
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
     * @property radarStreamedMs the radar's streaming time this session as of
     *   the tick that wrote this state.
     */
    data class State(
        val lastRadarOffSinceMs: Long? = null,
        val rideSummaryPosted: Boolean = false,
        val restartSinceMs: Long? = null,
        val restartNoticed: Boolean = false,
        val radarStreamedMs: Long = 0L,
    )

    sealed interface Action {
        /** Radar reconnected after a long off-gap, or after a summary posted:
         *  begin a fresh ride accumulator. */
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
     * Advance the tracker one walk-away tick.
     *
     * @param radarOffSinceMs the monotonic instant the radar went off, or null if
     *   the radar is currently on.
     * @param radarUpSinceStart the radar has streamed since the service started.
     *   Until it has, a pending restart's gap is the off-episode [afterRestart]
     *   begins: a radar that never streams again has no off-instant at all.
     * @param radarStreamedMs the radar's streaming time this session up to
     *   [nowMs], the current stream included.
     * @param evaluatePost lazy post check: returns the snapshot to post, or null
     *   to skip. Invoked only on the post path, so it can safely take the stats
     *   snapshot inside.
     */
    fun onTick(
        prev: State,
        radarOffSinceMs: Long?,
        radarUpSinceStart: Boolean,
        radarStreamedMs: Long,
        nowMs: Long,
        longOffMs: Long,
        dwellMs: Long,
        evaluatePost: () -> RideStatsSnapshot?,
    ): Outcome {
        fun outcome(state: State, actions: List<Action> = emptyList()) = Outcome(state.copy(radarStreamedMs = radarStreamedMs), actions)

        val restartSinceMs = prev.restartSinceMs
        val restartPending = restartSinceMs != null
        if (restartSinceMs != null && !radarUpSinceStart) {
            val due = !prev.restartNoticed && nowMs - restartSinceMs >= dwellMs
            return outcome(
                prev.copy(restartNoticed = prev.restartNoticed || due),
                if (due) listOf(Action.ReportRestart) else emptyList(),
            )
        }

        val gapMs = prev.lastRadarOffSinceMs?.let { wasOffSince ->
            when {
                // A restart's return, seen (on now) or missed (the off-instant
                // moved): the span to now or to the new off-instant, less the
                // streaming in it. Both ends are read to the same nowMs, so a
                // tick whose clock trails the return cannot shorten the gap.
                restartPending -> if (radarOffSinceMs == wasOffSince) {
                    null
                } else {
                    (radarOffSinceMs ?: nowMs) - wasOffSince - (radarStreamedMs - prev.radarStreamedMs)
                }
                radarOffSinceMs == null -> nowMs - wasOffSince
                else -> null
            }
        }
        if (gapMs != null) {
            // Reset on a long gap (a genuinely new ride), and ALSO whenever
            // a summary was posted for the previous segment: posting has
            // already written those totals to ride history and cleared the
            // checkpoint, so carrying the same accumulator forward makes
            // the next off-episode append a second row that counts this
            // segment's vehicles detected behind, close passes and distance
            // twice. The posted flag must never be cleared without resetting
            // the accumulator that earned it.
            val newRide = RideSummaryNotificationDecider.shouldStartNewRide(gapMs, longOffMs)
            if (newRide || prev.rideSummaryPosted) {
                val actions = if (restartPending && !prev.restartNoticed) {
                    listOf(Action.ReportRestart, Action.ResetRideStats)
                } else {
                    listOf(Action.ResetRideStats)
                }
                // No snapshot on this tick: it would read the accumulator
                // the reset is about to replace.
                return outcome(State(lastRadarOffSinceMs = radarOffSinceMs), actions)
            }
            // The same ride goes on, and keeps a pending restart for its summary.
            if (radarOffSinceMs == null) return outcome(prev.copy(lastRadarOffSinceMs = null))
        }
        if (radarOffSinceMs == null) return outcome(prev)

        // Radar is off: track the off-instant. Skip the snapshot (and any post)
        // while already posted or still inside the dwell.
        if (prev.rideSummaryPosted || nowMs - radarOffSinceMs < dwellMs) {
            return outcome(prev.copy(lastRadarOffSinceMs = radarOffSinceMs))
        }
        val snapshot = evaluatePost()
        if (snapshot != null) {
            return outcome(
                State(lastRadarOffSinceMs = radarOffSinceMs, rideSummaryPosted = true),
                listOf(Action.PostSummary(snapshot, radarOffSinceMs, reportsRestart = restartPending)),
            )
        }
        // Evaluated on every tick past the dwell, so the notice goes once.
        val notice = restartPending && !prev.restartNoticed
        return outcome(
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

    /** The service is stopping: a restart not yet reported is reported now,
     *  and recorded so a tick landing after the stop does not report it again. */
    fun onStop(state: State): Outcome = if (state.restartSinceMs != null && !state.restartNoticed) {
        Outcome(state.copy(restartNoticed = true), listOf(Action.ReportRestart))
    } else {
        Outcome(state, emptyList())
    }
}
