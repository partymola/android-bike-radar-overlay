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
        radarStreamedMs: Long = 0L,
        evaluatePost: () -> RideStatsSnapshot?,
    ) = RideSummaryEdgeTracker.onTick(prev, radarOffSinceMs, radarUpSinceStart, radarStreamedMs, nowMs, longOff, dwell, evaluatePost)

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

    @Test fun `a radar first streaming past the gap with no tick before it reports the restart before the new ride`() {
        val out = onTick(RideSummaryEdgeTracker.afterRestart(10_000L), radarOffSinceMs = null, nowMs = 10_000L + longOff) { snap }
        assertEquals(listOf(restart, RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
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

    @Test fun `a new ride starting before the notice reports the restart first`() {
        val prev = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 10_000L, restartSinceMs = 10_000L)
        val out = onTick(prev, radarOffSinceMs = null, nowMs = 610_000L) { snap }
        assertEquals(listOf(restart, RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(), out.state)
    }

    @Test fun `a restart's return is judged on the time the radar was off, not on the stream since`() {
        // Off at 20 s; back 1 s before the gap, streaming 2 s by this tick.
        val stopped = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 20_000L, restartSinceMs = 1_000L, restartNoticed = true)
        val now = 20_000L + longOff + 1_000L
        val out = onTick(stopped, radarOffSinceMs = null, nowMs = now, radarStreamedMs = 2_000L) { snap }
        assertTrue(out.actions.isEmpty())
        assertEquals(null, out.state.lastRadarOffSinceMs)
        assertEquals(1_000L, out.state.restartSinceMs)
    }

    @Test fun `a restart's ride streamed before its stop does not shorten the stop`() {
        val ridden = 1_800_000L
        val noticed = RideSummaryEdgeTracker.State(restartSinceMs = 1_000L, restartNoticed = true)
        val stopped = onTick(noticed, radarOffSinceMs = 1_801_000L, nowMs = 1_803_000L, radarStreamedMs = ridden) { null }
        val back = onTick(stopped.state, radarOffSinceMs = null, nowMs = 1_801_000L + longOff, radarStreamedMs = ridden) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), back.actions)
    }

    // ── a return no tick saw ─────────────────────────────────────────────────
    // The radar can come back and go off again between two ticks. Its
    // off-instant then moves, and the gap ended before the new one began.
    // That is judged only while a restart is pending; a clean rider's missed
    // return is deliberately left unjudged.

    @Test fun `a clean rider's return no tick saw starts no new ride, past the gap or inside it`() {
        for (off in listOf(620_000L, 619_999L)) {
            var calls = 0
            val out = onTick(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 20_000L), radarOffSinceMs = off, nowMs = off + 5_000L) {
                calls++
                snap
            }
            assertTrue("off at $off", out.actions.isEmpty())
            assertEquals("off at $off", RideSummaryEdgeTracker.State(lastRadarOffSinceMs = off), out.state)
            assertEquals("off at $off", 0, calls)
        }
    }

    @Test fun `a restart's missed return inside the gap that drops past it stays one ride`() {
        val stopped = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 20_000L, restartSinceMs = 1_000L, restartNoticed = true)
        // Back 1 s inside the gap, streaming 1.5 s until a drop past it, between two ticks.
        val off = 20_000L + longOff + 500L
        val missed = onTick(stopped, radarOffSinceMs = off, nowMs = off + 500L, radarStreamedMs = 1_500L) { snap }
        assertTrue(missed.actions.isEmpty())
        assertEquals(off, missed.state.lastRadarOffSinceMs)
        val summary = onTick(missed.state, radarOffSinceMs = off, nowMs = off + dwell, radarStreamedMs = 1_500L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, off, reportsRestart = true)), summary.actions)
    }

    @Test fun `a first stream past the gap that drops before a tick sees it is a new ride`() {
        val noticed = RideSummaryEdgeTracker.afterRestart(1_000L).copy(restartNoticed = true)
        val off = 1_000L + longOff + 10_000L
        val missed = onTick(noticed, radarOffSinceMs = off, nowMs = off + 5_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), missed.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = off), missed.state)
        // A short return, then a meaningful stop: this ride's own summary.
        val back = onTick(missed.state, radarOffSinceMs = null, nowMs = off + 60_000L) { snap }
        assertTrue(back.actions.isEmpty())
        val end = off + 120_000L
        val summary = onTick(back.state, radarOffSinceMs = end, nowMs = end + dwell) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, end, reportsRestart = false)), summary.actions)
    }

    @Test fun `a missed return past the gap reports a restart not yet noticed before the new ride`() {
        val off = 1_000L + longOff + 10_000L
        val out = onTick(RideSummaryEdgeTracker.afterRestart(1_000L), radarOffSinceMs = off, nowMs = off + 5_000L) { snap }
        assertEquals(listOf(restart, RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = off), out.state)
    }

    @Test fun `a missed return a gap after a stop in the restarted ride starts a new ride`() {
        val stopped = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 20_000L, restartSinceMs = 1_000L, restartNoticed = true)
        val off = 20_000L + longOff
        val out = onTick(stopped, radarOffSinceMs = off, nowMs = off + 5_000L) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.ResetRideStats), out.actions)
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = off), out.state)
    }

    @Test fun `a missed return inside the gap keeps the restart with its ride`() {
        val stopped = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 20_000L, restartSinceMs = 1_000L, restartNoticed = true)
        val off = 20_000L + longOff - 1L
        val missed = onTick(stopped, radarOffSinceMs = off, nowMs = off + 5_000L) { snap }
        assertTrue(missed.actions.isEmpty())
        assertEquals(stopped.copy(lastRadarOffSinceMs = off), missed.state)
        val summary = onTick(missed.state, radarOffSinceMs = off, nowMs = off + dwell) { snap }
        assertEquals(listOf(RideSummaryEdgeTracker.Action.PostSummary(snap, off, reportsRestart = true)), summary.actions)
    }

    @Test fun `a clean rider's missed return after a posted stop is still that stop's off-episode`() {
        // Posted at 185 s for the stop at 5 s; back and off again at 200 s
        // between two ticks. Deliberately left so for a rider with no restart:
        // the posted flag holds until a tick sees the radar on.
        var calls = 0
        val posted = RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 5_000L, rideSummaryPosted = true)
        val missed = onTick(posted, radarOffSinceMs = 200_000L, nowMs = 202_000L) {
            calls++
            snap
        }
        assertTrue(missed.actions.isEmpty())
        assertEquals(RideSummaryEdgeTracker.State(lastRadarOffSinceMs = 200_000L, rideSummaryPosted = true), missed.state)
        val next = onTick(missed.state, radarOffSinceMs = 200_000L, nowMs = 200_000L + dwell) {
            calls++
            snap
        }
        assertTrue(next.actions.isEmpty())
        assertEquals(0, calls)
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
