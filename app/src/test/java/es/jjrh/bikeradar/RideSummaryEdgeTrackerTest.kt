// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RideSummaryEdgeTrackerTest {

    // Any snapshot works: the tracker passes it straight through to PostSummary.
    // Injected clocks keep it deterministic without Robolectric.
    private val snap = RideStatsAccumulator(nowMsProvider = { 0L }, monoMsProvider = { 0L }).snapshot()

    private val dwell = 180_000L
    private val longOff = 600_000L // 10 min

    private fun onTick(
        prev: RideSummaryEdgeTracker.State,
        radarOffSinceMs: Long?,
        nowMs: Long,
        radarUpSinceStart: Boolean = true,
        radarOnSinceMs: Long? = if (radarOffSinceMs == null) nowMs else null,
        rideWaiting: Boolean = false,
        evaluatePost: () -> RideStatsSnapshot?,
    ) = RideSummaryEdgeTracker.onTick(prev, radarOffSinceMs, radarOnSinceMs, radarUpSinceStart, nowMs, longOff, dwell, rideWaiting, evaluatePost)

    // ── radar on ─────────────────────────────────────────────────────────────

    @Test fun `radar on with no prior off is a no-op and takes no snapshot`() {
        var calls = 0
        val out = onTick(RideSummaryEdgeTracker.State(), radarOffSinceMs = null, nowMs = 1_000L) {
            calls++
            snap
        }
        assertEquals("no post path on the radar-on branch", 0, calls)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = null, rideSummaryPosted = false), out.state)
        assertTrue(out.actions.isEmpty())
    }

    @Test fun `radar returns after a short off with nothing posted continues the ride`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 1_000L, rideSummaryPosted = false)
        // off duration 5 s, well under the 10 min new-ride threshold.
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 6_000L) { snap }
        assertTrue("short gap must not start a new ride", out.actions.isEmpty())
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = null, rideSummaryPosted = false), out.state)
    }

    @Test fun `radar returns after a short off having posted starts a new ride anyway`() {
        // Posting closes the ride out: its totals are already appended to ride
        // history and the checkpoint is cleared. Clearing the posted flag while
        // keeping the accumulator means the NEXT off-episode appends a second
        // row carrying this segment's overtakes, close passes and distance all
        // over again, with no way for a reader to see the overlap.
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 1_000L, rideSummaryPosted = true)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 6_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = null, rideSummaryPosted = false), out.state)
    }

    @Test fun `radar returns after a long off starts a new ride`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 1_000L, rideSummaryPosted = true)
        // off duration == longOff exactly (>= threshold) -> new ride.
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 1_000L + longOff) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = null, rideSummaryPosted = false), out.state)
    }

    @Test fun `a long off with nothing posted still starts a new ride`() {
        // The long-gap half of the reset, isolated. Every other reset case
        // here sets rideSummaryPosted, so the posted disjunct alone satisfies
        // them and the new-ride half went unpinned: deleting it left the whole
        // suite green. A ride short enough to post nothing, parked overnight,
        // would then carry yesterday's overtakes, close passes and distance
        // into today.
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 1_000L, rideSummaryPosted = false)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 1_000L + longOff) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = null, rideSummaryPosted = false), out.state)
    }

    @Test fun `a radar back at the dwell ends a ride waiting to be saved, and not one too small`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 1_000L)
        for ((back, waiting, ends) in listOf(
            Triple(181_000L, true, true),
            Triple(180_999L, true, false),
            Triple(181_000L, false, false),
        )) {
            val out = onTick(prev, radarOffSinceMs = null, nowMs = back, rideWaiting = waiting) { snap }
            assertEquals("back at $back, waiting=$waiting", if (ends) listOf(RideSummaryEdgeTracker.Action.ResetRideStats) else emptyList<Any>(), out.actions)
            assertEquals(RideSummaryEdgeTracker.State(), out.state)
        }
    }

    @Test fun `a return is judged on when the radar came back, not on the pass that sees it`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 1_000L)
        // The pass's clock ahead of the return, then behind it.
        val late = onTick(prev, radarOffSinceMs = null, radarOnSinceMs = 180_999L, nowMs = 190_000L, rideWaiting = true) { snap }
        assertTrue(late.actions.isEmpty())
        val early = onTick(prev, radarOffSinceMs = null, radarOnSinceMs = 181_000L, nowMs = 180_000L, rideWaiting = true) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), early.actions)
    }

    // ── radar off ────────────────────────────────────────────────────────────

    @Test fun `radar off within the dwell tracks the off-instant without snapshotting`() {
        var calls = 0
        val out = onTick(RideSummaryEdgeTracker.State(), radarOffSinceMs = 5_000L, nowMs = 5_000L + dwell - 1) {
            calls++
            snap
        }
        assertEquals("must not snapshot inside the dwell (thread-safety gate)", 0, calls)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = false), out.state)
        assertTrue(out.actions.isEmpty())
    }

    @Test fun `radar off past the dwell posts when the snapshot is meaningful`() {
        val out = onTick(RideSummaryEdgeTracker.State(), radarOffSinceMs = 5_000L, nowMs = 5_000L + dwell) { snap }
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = true), out.state)
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, offInstantMs = 5_000L)), out.actions)
    }

    @Test fun `radar off past the dwell does not post when the snapshot is not meaningful`() {
        val out = onTick(RideSummaryEdgeTracker.State(), radarOffSinceMs = 5_000L, nowMs = 5_000L + dwell) { null }
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = false), out.state)
        assertTrue(out.actions.isEmpty())
    }

    @Test fun `an already-posted off-episode does not re-post or re-snapshot`() {
        var calls = 0
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = true)
        val out = onTick(prev, radarOffSinceMs = 5_000L, nowMs = 5_000L + dwell * 2) {
            calls++
            snap
        }
        assertEquals("a posted episode must not snapshot again", 0, calls)
        assertEquals(prev, out.state)
        assertTrue(out.actions.isEmpty())
    }

    // ── a restart mid-ride ───────────────────────────────────────────────────

    private val restartPending = RideSummaryEdgeTracker.State(restartSinceMs = 1_000L)
    private val restart = RideSummaryEdgeTracker.Action.ReportRestart

    @Test fun `a leftover too short for a summary reports the restart on its own`() {
        val out = onTick(restartPending, radarOffSinceMs = 5_000L, nowMs = 185_000L) { null }
        assertEquals(listOf(restart), out.actions)
        assertEquals(
            RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = false, restartSinceMs = 1_000L, restartNoticed = true),
            out.state,
        )
    }

    @Test fun `the restart is reported once however many ticks follow`() {
        val noticed = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, restartSinceMs = 1_000L, restartNoticed = true)
        val out = onTick(noticed, radarOffSinceMs = 5_000L, nowMs = 187_000L) { null }
        assertTrue(out.actions.isEmpty())
        assertEquals(noticed, out.state)
    }

    @Test fun `inside the dwell a pending restart reports nothing and takes no snapshot`() {
        var calls = 0
        val out = onTick(restartPending, radarOffSinceMs = 5_000L, nowMs = 184_999L) {
            calls++
            null
        }
        assertEquals(0, calls)
        assertTrue(out.actions.isEmpty())
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, restartSinceMs = 1_000L), out.state)
    }

    @Test fun `a meaningful leftover carries the restart on its summary and settles it`() {
        val out = onTick(restartPending, radarOffSinceMs = 5_000L, nowMs = 185_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, 5_000L, reportsRestart = true)), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = true), out.state)
    }

    @Test fun `a ride whose restart was already noticed still carries it on its summary`() {
        // The notice went out a dwell after the restart, with the radar not
        // yet back; the rider rode on, and this summary replaces the notice in
        // the same slot.
        val noticed = RideSummaryEdgeTracker.State(restartSinceMs = 1_000L, restartNoticed = true)
        val out = onTick(noticed, radarOffSinceMs = 400_000L, nowMs = 580_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, 400_000L, reportsRestart = true)), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 400_000L, rideSummaryPosted = true), out.state)
    }

    @Test fun `a summary with no restart pending does not report one`() {
        val out = onTick(RideSummaryEdgeTracker.State(), radarOffSinceMs = 5_000L, nowMs = 185_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, 5_000L, reportsRestart = false)), out.actions)
    }

    @Test fun `a restarted service counts the restart gap as an off-episode from the restart`() {
        assertEquals(
            RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L),
            RideSummaryEdgeTracker.afterRestart(10_000L),
        )
    }

    @Test fun `a radar first streaming past the gap with no tick before it starts the new ride, then reports the restart`() {
        val out = onTick(RideSummaryEdgeTracker.afterRestart(10_000L), radarOffSinceMs = null, nowMs = 10_000L + longOff) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats, restart), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(), out.state)
    }

    @Test fun `a radar that never streams after the restart counts the restart as the ride's end`() {
        // No frame since the restart, so the radar never went off and no
        // off-episode exists.
        var calls = 0
        val prev = RideSummaryEdgeTracker.afterRestart(10_000L)
        val before = onTick(prev, radarOffSinceMs = null, nowMs = 189_999L, radarUpSinceStart = false) {
            calls++
            snap
        }
        assertTrue(before.actions.isEmpty())
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L), before.state)
        val at = onTick(before.state, radarOffSinceMs = null, nowMs = 190_000L, radarUpSinceStart = false) {
            calls++
            snap
        }
        assertEquals(listOf(restart), at.actions)
        assertEquals(
            RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L, restartNoticed = true),
            at.state,
        )
        assertEquals("no summary can be due for a ride with no radar since the restart", 0, calls)
        val after = onTick(at.state, radarOffSinceMs = null, nowMs = 192_000L, radarUpSinceStart = false) { snap }
        assertTrue(after.actions.isEmpty())
        assertEquals(at.state, after.state)
    }

    @Test fun `a failed attempt before the first frame still counts from the restart`() {
        var calls = 0
        val prev = RideSummaryEdgeTracker.afterRestart(10_000L)
        val out = onTick(prev, radarOffSinceMs = 20_000L, nowMs = 190_000L, radarUpSinceStart = false) {
            calls++
            snap
        }
        assertEquals(listOf(restart), out.actions)
        assertEquals(10_000L, out.state.lastRadarOffSinceMs)
        assertEquals(0, calls)
    }

    @Test fun `a radar streaming since the restart leaves it to the ride`() {
        val prev = RideSummaryEdgeTracker.State(restartSinceMs = 10_000L)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 190_000L, radarUpSinceStart = true) { snap }
        assertTrue(out.actions.isEmpty())
        assertEquals(prev, out.state)
    }

    @Test fun `the next ride after a noticed restart starts clean`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L, restartNoticed = true)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 610_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(), out.state)
    }

    @Test fun `a short stop keeps the restart with the ride it happened in`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L, restartNoticed = true)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 609_999L) { snap }
        assertTrue(out.actions.isEmpty())
        assertEquals(RideSummaryEdgeTracker.State(restartSinceMs = 10_000L, restartNoticed = true), out.state)
    }

    @Test fun `a new ride starting before the notice still reports the restart`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 610_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats, restart), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(), out.state)
    }

    @Test fun `stopping with the restart unreported reports it and records it noticed`() {
        assertEquals(
            RideSummaryEdgeTracker.Outcome(restartPending.copy(restartNoticed = true), listOf(restart)),
            RideSummaryEdgeTracker.onStop(restartPending),
        )
    }

    @Test fun `stopping after the notice reports nothing more`() {
        val noticed = restartPending.copy(restartNoticed = true)
        assertEquals(RideSummaryEdgeTracker.Outcome(noticed, emptyList()), RideSummaryEdgeTracker.onStop(noticed))
    }

    @Test fun `stopping with no restart reports nothing`() {
        val clean = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L)
        assertEquals(RideSummaryEdgeTracker.Outcome(clean, emptyList()), RideSummaryEdgeTracker.onStop(clean))
    }
}
