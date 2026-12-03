// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How long a track's lateral history outlives its last MEASURED frame.
 *
 * The radar stops reporting lateral for a track it is still reporting (the
 * `rxBits == 0` sentinel), and those frames carry a held value rather than a
 * measurement, so they are correctly kept out of the fit. The history's
 * lifetime must not be measured from them either way: a live track judged on a
 * fit that has silently expired is judged on nothing, and the predicted-pass
 * veto fails OPEN.
 *
 * Two reported false urgent cues came from exactly that, both firing in the
 * first frames past `URGENT_PASS_HISTORY_RESET_MS` after their last measured
 * lateral, at 1537 ms and 1617 ms, each a phantom track the fit had already
 * judged a wide pass.
 */
class AlertDeciderPassHistoryLifetimeTest {

    private val alertMax = 21

    private fun sideCar(distanceM: Int, speedMs: Float, rangeXm: Float, lateralUnknown: Boolean = false, bornAtMs: Long = 0L, isBehind: Boolean = false) = Vehicle(id = 1, distanceM = distanceM, speedMs = speedMs, rangeXm = rangeXm, lateralUnknown = lateralUnknown, bornAtMs = bornAtMs, isBehind = isBehind)

    private class Clock(var now: Long = 0L, val dtMs: Long = 100L) {
        fun tick(): Long {
            val t = now
            now += dtMs
            return t
        }
        fun jump(deltaMs: Long) {
            now += deltaMs
        }
    }

    private fun stationaryDecider(c: Clock): AlertDecider {
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L)
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        return d
    }

    /** A measured approach holding a steady 3 m offset: a confident, committed
     *  side pass, which is what the veto is for. */
    private fun measuredSidePassApproach(c: Clock, d: AlertDecider) {
        for (dist in intArrayOf(30, 28, 26, 24, 22)) {
            d.decide(listOf(sideCar(dist, -2f, 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
    }

    @Test fun `a live track stays vetoed through an unknown run longer than the reset window`() {
        // The artefact. The radar keeps reporting the track and it keeps
        // qualifying on distance and closing, but every frame carries the
        // lateral-unknown sentinel. The fit is built from the measured frames
        // and needs nothing from these, so the veto must hold for as long as
        // the track is there - not for 1500 ms and then no longer.
        val c = Clock()
        val d = stationaryDecider(c)
        measuredSidePassApproach(c, d)
        // 20 frames at 100 ms is 2000 ms of unknown, comfortably past
        // URGENT_PASS_HISTORY_RESET_MS, with the track closing all the way.
        var dist = 21
        val fired = mutableListOf<AlertDecider.Event>()
        repeat(20) {
            val ev = d.decide(
                listOf(sideCar(dist, -8f, 3f, lateralUnknown = true)),
                alertMax,
                c.tick(),
                bikeSpeedMs = 0f,
            )
            if (ev is AlertDecider.Event.UrgentApproach) fired += ev
            if (dist > 6) dist -= 1
        }
        assertEquals("a committed side pass must stay vetoed while it is still there, got $fired", 0, fired.size)
    }

    @Test fun `a measured frame after a long unknown run is still judged on the earlier approach`() {
        // The other exit. The recycle clear at the top of updateLateralHistory
        // measures its gap the same way, so a track that goes unknown past the
        // window and then reports a real lateral again would have its history
        // wiped there instead - same fail-open, different line.
        val c = Clock()
        val d = stationaryDecider(c)
        measuredSidePassApproach(c, d)
        repeat(20) {
            d.decide(listOf(sideCar(12, -2f, 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        // Lateral comes back, still out on the same side pass.
        val ev = d.decide(listOf(sideCar(10, -8f, 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `a car swinging in after a long unknown run still fires`() {
        // The over-suppression guard, and the direction that matters: keeping
        // the history alive must not make the veto permanent. The measured
        // frame joins the fit and pulls it inside the rider's margin, so the
        // verdict flips on the confident recent window. It does NOT exercise
        // the corroboration fail-open, which needs a span-starved window; that
        // path under a long unknown run has no test anywhere.
        val c = Clock()
        val d = stationaryDecider(c)
        measuredSidePassApproach(c, d)
        repeat(20) {
            d.decide(listOf(sideCar(12, -2f, 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(10, -8f, 0.1f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertTrue("a car crossing into the rider's line must warn, got $ev", ev is AlertDecider.Event.UrgentApproach)
    }

    @Test fun `a fit the radar has not refreshed for long enough fails open`() {
        // Keeping the history alive for a present track must not make the veto
        // permanent. A car measured wide, that then loses lateral and changes
        // lane into the rider, would otherwise be vetoed by a frozen fit for
        // the whole approach - a suppressed warning, which is the direction
        // that matters. Why the cap sits where it does, and what the corpus
        // shows about runs that outlast it: `URGENT_PASS_UNMEASURED_MAX_MS`.
        val c = Clock()
        val d = stationaryDecider(c)
        measuredSidePassApproach(c, d)
        var dist = 21
        var fired = false
        // 40 frames at 100 ms is 4 s, past the unmeasured cap.
        repeat(40) {
            val ev = d.decide(
                listOf(sideCar(dist, -8f, 3f, lateralUnknown = true)),
                alertMax,
                c.tick(),
                bikeSpeedMs = 0f,
            )
            if (ev is AlertDecider.Event.UrgentApproach) fired = true
            if (dist > 6) dist -= 1
        }
        assertTrue("a fit left unrefreshed past the cap must stop vetoing", fired)
    }

    @Test fun `the cap is measured from the last MEASURED frame, on both sides of it`() {
        // Pinned from both sides, because a cap anywhere between the two
        // durations the other tests drive would pass while failing open on the
        // longest raw zero-lateral runs the corpus holds, with nothing red.
        // The measurement: `URGENT_PASS_UNMEASURED_MAX_MS`.
        val c = Clock()
        val d = stationaryDecider(c)
        measuredSidePassApproach(c, d)
        // Last measured sample sits at t=2500; the cap fires once a frame is
        // more than three seconds past it, so t=5500 is the last vetoed frame.
        val before = mutableListOf<AlertDecider.Event>()
        repeat(30) {
            val ev = d.decide(listOf(sideCar(12, -8f, 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
            if (ev is AlertDecider.Event.UrgentApproach) before += ev
        }
        assertEquals("inside the cap the committed side pass stays vetoed, got $before", 0, before.size)
        val after = d.decide(listOf(sideCar(12, -8f, 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertTrue("the first frame past the cap must fail open, got $after", after is AlertDecider.Event.UrgentApproach)
    }

    @Test fun `a track that sat behind the rider past the window loses its fit`() {
        // An overtaken track is past the rider and its geometry says nothing
        // about a later approach, so those frames must not keep its history
        // alive. Refreshing on them instead leaves a returning track judged on
        // a wide-pass fit built before it overtook, and its cue vetoed.
        val c = Clock()
        val d = stationaryDecider(c)
        measuredSidePassApproach(c, d)
        // Overtakes and sits ahead well past the presence window.
        repeat(20) {
            d.decide(listOf(sideCar(4, -8f, 3f, isBehind = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        d.decide(listOf(sideCar(15, -8f, 0f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(sideCar(14, -8f, 0f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertTrue("a track returning in front must not inherit its pre-overtake fit, got $ev", ev is AlertDecider.Event.UrgentApproach)
    }

    @Test fun `a recycled tid does not inherit the old car's fit inside the presence window`() {
        // The gap that identifies a recycled tid is short: the decoder prunes a
        // moving track after 800 ms, so the new car can arrive well inside the
        // presence window. Track identity is what separates them, and the
        // decoder already stamps it.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(30, 28, 26, 24, 22)) {
            d.decide(listOf(sideCar(dist, -2f, 3f, bornAtMs = 100L)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        // Car A dies; the radar hands the id to a different car 900 ms later,
        // dead centre and closing fast. Its own history is one sample.
        c.jump(900)
        d.decide(listOf(sideCar(15, -8f, 0f, bornAtMs = 9_000L)), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(sideCar(14, -8f, 0f, bornAtMs = 9_000L)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertTrue("the new car must not be judged on the old one's geometry, got $ev", ev is AlertDecider.Event.UrgentApproach)
    }

    @Test fun `a fit rebuilt after the cap expires logs its verdict again`() {
        // The memos that dedupe gate lines are keyed per track, so they have to
        // go when the history does. Left behind, a rebuilt fit's first verdict
        // is deduped against one the DISCARDED history earned, and the capture
        // stops saying why a live candidate is being vetoed - which is the one
        // question a capture of this artefact has to answer.
        val c = Clock()
        val lines = mutableListOf<String>()
        val d = AlertDecider(
            stationaryDwellMs = 2000L,
            minBeepGapMs = 700L,
            onGateEvent = { lines += it },
        )
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        fun vetoLines() = lines.count { it.startsWith("# gate urgent-pass-veto") }

        // The approach frames sit beyond alertMax and close too slowly to
        // qualify, so they build the fit without reaching the gate. Two frames
        // inside the envelope then: the first only earns the sustain, the
        // second is judged.
        measuredSidePassApproach(c, d)
        repeat(2) { d.decide(listOf(sideCar(12, -8f, 3f)), alertMax, c.tick(), bikeSpeedMs = 0f) }
        assertEquals("the first veto must be logged, got $lines", 1, vetoLines())

        // The radar keeps reporting the track but stops measuring lateral,
        // past the cap, so the fit is discarded.
        repeat(40) {
            d.decide(listOf(sideCar(12, -8f, 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        // Lateral returns and a fresh fit is built from nothing. The approach
        // takes the track back out of the envelope, so the sustain is re-earned
        // the same way.
        measuredSidePassApproach(c, d)
        repeat(2) { d.decide(listOf(sideCar(12, -8f, 3f)), alertMax, c.tick(), bikeSpeedMs = 0f) }
        assertEquals("a rebuilt fit's verdict must reach the log, got $lines", 2, vetoLines())
    }

    @Test fun `an expiring fit says so while the radar is still reporting the track`() {
        // The other half: without a line at the moment the fit is dropped, a
        // capture shows a veto, then silence, then a cue, with nothing saying
        // the veto stopped applying. Only logged while the track is present,
        // because a fit expiring because its track left is not news.
        val c = Clock()
        val lines = mutableListOf<String>()
        val d = AlertDecider(
            stationaryDwellMs = 2000L,
            minBeepGapMs = 700L,
            onGateEvent = { lines += it },
        )
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        measuredSidePassApproach(c, d)
        repeat(40) {
            d.decide(listOf(sideCar(12, -8f, 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val stale = lines.filter { it.startsWith("# gate urgent-pass-stale") }
        assertEquals("exactly one line per expiry, got $lines", 1, stale.size)
        // The literal age, not just the key: the last measured sample sits at
        // t=2500 and the first frame past the cap at t=5600, so a constant
        // substituted for the subtraction has to fail here.
        assertEquals("# gate urgent-pass-stale tid=1 unmeasured_ms=3100", stale[0])
    }

    // `AlertDeciderTest`'s recycled-tid tests drive a FRAMELESS gap, so
    // `updateLateralHistory` never runs during it and both the old and the new
    // lifetime read the same number. They are not witnesses for this change -
    // they must keep passing, which is all. Every property here is pinned in
    // this file.
}
