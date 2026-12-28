// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.AlertDecider.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The imminent-impact cue is the action channel and must not be mutable by an
 * awareness beep. These pin [UrgentCooldown]: under the shipped default an
 * urgent fires even when a beep sounded inside the beep cooldown, and the
 * retained [UrgentCooldown.SHARED_WITH_BEEPS] value still reproduces the old
 * behaviour so the corpus A/B stays meaningful.
 *
 * Found on the road: a legitimate escalation beep landing 288 ms before an
 * imminent-impact frame silenced the warning entirely, because both cues drew
 * on one 700 ms gap.
 */
class AlertDeciderUrgentCooldownTest {

    private val alertMax = 21

    // -11 m/s clears the stricter closing floor the moving urgent path uses.
    private fun closer(id: Int, distanceM: Int, speedMs: Float = -11f) = Vehicle(id, distanceM, speedMs)

    /**
     * Drives a rider rolling at 4 m/s, inside the moving urgent path, up to
     * an imminent threat: a car sustains into
     * the close set at a mid-tier distance (earning a beep), then jumps to 5 m
     * closing hard, inside the TTC gate, a fraction of the beep cooldown later.
     * Returns the cues in order.
     */
    private fun beepThenImminent(mode: UrgentCooldown): List<Event> {
        val d = AlertDecider(urgentCooldown = mode)
        val out = mutableListOf<Event>()
        // Rider rolling, so ordinary beeps are not stationary-suppressed. The
        // car drifts in slowly at first: mid-tier, well under every urgent
        // gate, so the only cue is the awareness beep.
        out += d.decide(listOf(closer(1, 12, speedMs = -2f)), alertMax, 0L, bikeSpeedMs = 4f)
        out += d.decide(listOf(closer(1, 12, speedMs = -2f)), alertMax, 100L, bikeSpeedMs = 4f)
        // 300 ms later - well inside the 700 ms beep cooldown - the same car
        // is 5 m back closing at 11 m/s: TTC 0.45 s, the imminent-impact gate.
        out += d.decide(listOf(closer(1, 5)), alertMax, 400L, bikeSpeedMs = 4f)
        return out.filter { it != Event.None }
    }

    @Test fun `an awareness beep cannot mute the urgent cue`() {
        val cues = beepThenImminent(UrgentCooldown.EPISODE_ONLY)
        assertTrue(
            "expected a beep then an urgent, got $cues",
            cues.size == 2 && cues[0] is Event.Beep && cues[1] is Event.UrgentApproach,
        )
    }

    @Test fun `the retained SHARED_WITH_BEEPS value reproduces the old suppression`() {
        // Pins the A/B knob's contract: without it the corpus replay comparing
        // the two urgent policies would be comparing nothing.
        val cues = beepThenImminent(UrgentCooldown.SHARED_WITH_BEEPS)
        assertEquals(1, cues.size)
        assertTrue("expected only the awareness beep, got $cues", cues[0] is Event.Beep)
    }

    /**
     * The radar-only rider stopped at a light: speed comes from the radar's
     * own status field, `bikeNotDriving` is null because there is no eBike to
     * ask. The beep fires while still rolling and stamps the cooldown; the
     * urgent frame then lands 650 ms later - inside the 700 ms gap, so the
     * shared-cooldown rule would swallow it, and past the 500 ms stationary
     * dwell, so the stationary gate is open.
     */
    private fun stationaryBeepThenImminent(mode: UrgentCooldown): List<Event> {
        val d = AlertDecider(urgentCooldown = mode)
        val out = mutableListOf<Event>()
        out += d.decide(listOf(closer(1, 12, speedMs = -2f)), alertMax, 0L, bikeSpeedMs = 3f)
        out += d.decide(listOf(closer(1, 12, speedMs = -2f)), alertMax, 100L, bikeSpeedMs = 3f)
        out += d.decide(listOf(closer(1, 12, speedMs = -2f)), alertMax, 200L, bikeSpeedMs = 0f)
        out += d.decide(listOf(closer(1, 5)), alertMax, 750L, bikeSpeedMs = 0f)
        return out.filter { it != Event.None }
    }

    @Test fun `the same holds on the stationary path, with no eBike`() {
        // The moving path and the stationary path open the urgent gate by
        // different tests, and only the moving one is exercised above.
        val cues = stationaryBeepThenImminent(UrgentCooldown.EPISODE_ONLY)
        assertTrue(
            "stationary rider must still get the urgent cue, got $cues",
            cues.any { it is Event.UrgentApproach },
        )
    }

    @Test fun `on the stationary path too, SHARED_WITH_BEEPS suppresses it`() {
        // The paired half. Without this the test above would pass under either
        // mode if the timings ever drifted to the edge of the cooldown, and
        // would then be pinning nothing.
        val cues = stationaryBeepThenImminent(UrgentCooldown.SHARED_WITH_BEEPS)
        assertTrue(
            "the old rule must swallow the stationary urgent, got $cues",
            cues.none { it is Event.UrgentApproach },
        )
    }

    @Test fun `after an urgent the next car behind waits out the beep cooldown`() {
        // The yield is asymmetric on purpose: the urgent ignores the beep
        // cooldown but starts it again. A tier raise bypasses it; the car
        // behind one that passed does not.
        val d = AlertDecider()
        val behind = closer(2, 13, speedMs = -2f)
        fun at(ms: Long, first: Vehicle) = d.decide(listOf(first, behind), alertMax, ms, bikeSpeedMs = 4f)
        at(0L, closer(1, 12, speedMs = -2f))
        assertEquals(Event.Beep(2), at(100L, closer(1, 12, speedMs = -2f)))
        assertEquals(Event.None, at(1100L, closer(1, 12, speedMs = -2f)))
        val urgent = at(1200L, closer(1, 5))
        assertTrue("setup did not produce an urgent, got $urgent", urgent is Event.UrgentApproach)
        // The first car passes at 1300. The cooldown at 14 km/h is 1.4 s, so
        // the beep for the one behind lands at 2600, not at 1500.
        val passed = Vehicle(id = 1, distanceM = 2, speedMs = -11f, isBehind = true)
        assertEquals(
            List(13) { Event.None } + Event.Beep(2),
            (1300L..2600L step 100).map { at(it, passed) },
        )
    }
}
