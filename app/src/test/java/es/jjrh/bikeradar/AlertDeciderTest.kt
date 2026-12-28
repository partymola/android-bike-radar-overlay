// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.TurnStateDecider.State.HOLD
import es.jjrh.bikeradar.TurnStateDecider.State.TURNING
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertDeciderTest {

    /**
     * A target whose speed is not what the test is about: zero, so it neither
     * closes nor recedes.
     *
     * It carried +5 m/s, which is RECEDING (speedMs is negative toward the
     * rider), so every test using it drove the decider with a car pulling
     * away. That is invisible in a test asserting beep tiers by distance, and
     * it silently held the closing-speed gates shut underneath all of them.
     * Zero is the honest "not under test" value. Anything asserting behaviour
     * that depends on approach speed must use [closingCar] and say so.
     */
    private fun car(id: Int, distanceM: Int, isBehind: Boolean = false) = Vehicle(id = id, distanceM = distanceM, speedMs = 0f, isBehind = isBehind)

    /** A target actually approaching: pass a NEGATIVE speedMs. */
    private fun closingCar(id: Int, distanceM: Int, speedMs: Float) = Vehicle(id = id, distanceM = distanceM, speedMs = speedMs)

    private val alertMax = 21

    /** Frame time helper: each call advances `now` by `dtMs` and returns the
     *  pre-advance value, mirroring how the live loop publishes a state and
     *  then handles it. */
    private class Clock(start: Long = 0L, val dtMs: Long = 100L) {
        var now: Long = start
        fun tick(): Long {
            val t = now
            now += dtMs
            return t
        }
        fun jump(deltaMs: Long) {
            now += deltaMs
        }

        /** [decide] on every frame of the next [ms] at this clock's cadence,
         *  as a live stream keeps publishing; the events, in order. */
        fun frames(ms: Long, decide: (Long) -> AlertDecider.Event): List<AlertDecider.Event> {
            require(ms % dtMs == 0L) { "$ms is not a whole number of $dtMs ms frames" }
            return List((ms / dtMs).toInt()) { decide(tick()) }
        }
    }

    /** 2 s of frames at 100 ms after the grace began: silent, then one Clear
     *  on the frame the grace runs out. */
    private val graceThenClear = List(19) { AlertDecider.Event.None } + AlertDecider.Event.Clear

    @Test fun `empty road returns None`() {
        val d = AlertDecider()
        val c = Clock()
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
    }

    @Test fun `escalation under NONE mode honours cooldown then fires latest urgency`() {
        // escalationBypass = NONE reproduces the pre-E1 behaviour: a tier raise
        // inside the cooldown window is deferred and collapses into a single
        // beep at the closest urgency at the moment the cooldown expires.
        val d = AlertDecider(minBeepGapMs = 700, escalationBypass = EscalationCooldownBypass.NONE)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick()) // sustain frame 1
        assertEquals(
            AlertDecider.Event.Beep(1), // sustain frame 2
            d.decide(listOf(car(1, 18)), alertMax, c.tick()),
        )
        // Crosses to mid third (~100ms later) - deferred, suppressed:
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 13)), alertMax, c.tick()))
        // Crosses to near third 100ms later - still deferred:
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 6)), alertMax, c.tick()))
        c.jump(700)
        // Beep at the CURRENT urgency (3), not whatever was queued.
        assertEquals(AlertDecider.Event.Beep(3), d.decide(listOf(car(1, 4)), alertMax, c.tick()))
    }

    @Test fun `escalation bypasses cooldown and fires each tier raise same-frame (E1 ALL)`() {
        // Default escalationBypass = ALL. A car closing far->mid->near on
        // consecutive frames fires Beep(1), Beep(2), Beep(3) in real time:
        // each strict tier raise bypasses the 700ms cooldown instead of being
        // deferred and collapsed into one beep when it expires.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick()) // sustain frame 1
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 18)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 13)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.Beep(3), d.decide(listOf(car(1, 6)), alertMax, c.tick()))
    }

    @Test fun `fast closer overtaking within cooldown - ALL beeps the escalation, NONE drops it`() {
        // The safety case E1 targets: a fast closer raises a tier, then
        // overtakes before the cooldown expires. Under ALL the tier-3 raise
        // fires the same frame; under NONE it is deferred and then lost when
        // the car leaves the close set - the rider never hears it.
        val f1 = listOf(car(1, 18))
        val f2 = listOf(car(1, 18))
        val f3 = listOf(car(1, 5)) // raise to near third, ~200ms in (< 700 cooldown)
        val f4 = listOf(car(1, 2, isBehind = true)) // overtakes, leaves the close set

        val all = AlertDecider(minBeepGapMs = 700)
        val ca = Clock()
        assertEquals(AlertDecider.Event.None, all.decide(f1, alertMax, ca.tick()))
        assertEquals(AlertDecider.Event.Beep(1), all.decide(f2, alertMax, ca.tick()))
        assertEquals(AlertDecider.Event.Beep(3), all.decide(f3, alertMax, ca.tick())) // escalation heard
        assertEquals(AlertDecider.Event.None, all.decide(f4, alertMax, ca.tick())) // overtake; clear-grace

        val none = AlertDecider(minBeepGapMs = 700, escalationBypass = EscalationCooldownBypass.NONE)
        val cn = Clock()
        assertEquals(AlertDecider.Event.None, none.decide(f1, alertMax, cn.tick()))
        assertEquals(AlertDecider.Event.Beep(1), none.decide(f2, alertMax, cn.tick()))
        assertEquals(AlertDecider.Event.None, none.decide(f3, alertMax, cn.tick())) // deferred
        assertEquals(AlertDecider.Event.None, none.decide(f4, alertMax, cn.tick())) // escalation dropped
    }

    @Test fun `TOP_TIER bypasses only a raise into the near third`() {
        // escalationBypass = TOP_TIER: a 1->2 raise inside the cooldown is
        // still gated (deferred), but a raise into the near third (Beep 3 -
        // the imminent tier) bypasses and fires the same frame.
        val d = AlertDecider(minBeepGapMs = 700, escalationBypass = EscalationCooldownBypass.TOP_TIER)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 18)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 13)), alertMax, c.tick())) // 1->2 gated
        assertEquals(AlertDecider.Event.Beep(3), d.decide(listOf(car(1, 6)), alertMax, c.tick())) // ->3 bypasses
    }

    @Test fun `de-escalation does not re-fire`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 4)), alertMax, c.tick())
        d.decide(listOf(car(1, 4)), alertMax, c.tick()) // Beep(3)
        c.jump(2000)
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 18)), alertMax, c.tick()))
    }

    @Test fun `single-frame phantom blip never beeps`() {
        val d = AlertDecider()
        val c = Clock()
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 5)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
    }

    @Test fun `burst of three new entries within cooldown collapses to one beep`() {
        // Synthetic regression: at t=49..51 cars 6,7,8 enter the close zone
        // within ~1.5 s. The pre-cooldown decider fired 3+ overlapping beeps.
        //
        // Under the closest-only fix, same-tier additional entries
        // are silent regardless of cooldown - adding cars at the same
        // closest-urgency tier as the already-alerted track does NOT
        // produce a follow-on beep. The cooldown gate is unrelated; D2a
        // suppresses these entries even after cooldown expires.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()

        // Car 7 enters and sustains at ~13m → Beep(2)
        d.decide(listOf(car(7, 13)), alertMax, c.tick())
        val first = d.decide(listOf(car(7, 13)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), first)

        // Car 6 enters at ~18m a moment later - within cooldown:
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(car(6, 18), car(7, 12)), alertMax, c.tick()),
        )
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(car(6, 17), car(7, 12)), alertMax, c.tick()),
        )

        // Car 8 enters at ~18m - also within cooldown:
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(car(6, 16), car(7, 11), car(8, 18)), alertMax, c.tick()),
        )
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(car(6, 15), car(7, 11), car(8, 17)), alertMax, c.tick()),
        )

        // Cooldown expires. Closest is car 7 still at 10m (urgency 2).
        // Under D2a + per-track tier hysteresis, this is the same closest
        // tid at the same tier we already audibly fired for - silent.
        c.jump(700)
        val second = d.decide(
            listOf(car(6, 14), car(7, 10), car(8, 16)),
            alertMax,
            c.tick(),
        )
        assertEquals(AlertDecider.Event.None, second)
    }

    @Test fun `close zone emptying triggers Clear once after grace`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        // First empty frame starts the clear-grace; no Clear yet.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        // Road stays empty past the grace window -> Clear fires once.
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it) })
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
    }

    // ── clear-grace + distance-band exit hysteresis ──────────────────────
    //
    // Fix for the beep -> clear -> re-beep churn on one continuous
    // approach. The close set had a 2-frame entry debounce but a zero-frame
    // exit, so a single dropped or boundary-flapping frame fired a premature
    // Clear that wiped the per-track latch, and the re-stabilising car
    // re-beeped.

    @Test fun `band-retained track that flips isBehind leaves close and clears`() {
        // The isBehind filter runs before the distance/band test, so a
        // band-retained edge car that overtakes is ejected regardless of
        // the band and (after the grace) clears.
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 21)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 21)), alertMax, c.tick()))
        // Edge jitter to 22 m - band keeps it in close, no clear.
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 22)), alertMax, c.tick()))
        // Same track overtakes: isBehind ejects it, starting the grace.
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(car(1, 22, isBehind = true)), alertMax, c.tick()),
        )
        assertEquals(graceThenClear, c.frames(2000) { d.decide(listOf(car(1, 22, isBehind = true)), alertMax, it) })
    }

    @Test fun `different car during grace beeps and cancels the pending clear`() {
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        d.decide(listOf(car(1, 10)), alertMax, c.tick()) // Beep(2) for car 1
        // Car 1 drops out; grace pending.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        c.jump(700)
        // A DIFFERENT car enters within the grace at the tier last heard: it
        // must beep (new car, no latch) and its presence cancels the pending
        // Clear. Car 1 left 10 m back without passing, so a car arriving
        // further out would be held below that tier (AlertDeciderPassHandoverTest).
        d.decide(listOf(car(2, 10)), alertMax, c.tick())
        val ev = d.decide(listOf(car(2, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), ev)
    }

    @Test fun `car returning closer within grace re-beeps at the higher tier`() {
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick())
        d.decide(listOf(car(1, 18)), alertMax, c.tick()) // Beep(1) far - now stable
        // Drops out for one frame. The track is already stable, so the W8
        // grace preserves its sustain counter across the single gap.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        c.jump(700)
        // ...and returns materially closer (near third). The preserved counter
        // makes it stable immediately on the RETURN frame, so the higher tier
        // fires there (latch was 1; threat state changed) - one frame sooner
        // than before W8, where a single gap reset the sustain to zero.
        val ev = d.decide(listOf(car(1, 4)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(3), ev)
    }

    @Test fun `stable track reset after two dropped frames re-earns sustain`() {
        val d = AlertDecider(minBeepGapMs = 0)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick())
        d.decide(listOf(car(1, 18)), alertMax, c.tick()) // Beep(1) - stable, latch 1
        // Two consecutive dropped frames exceed the grace (GRACE_MISS_FRAMES = 2),
        // so even an already-stable track's sustain counter resets.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick())) // miss 1: preserved
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick())) // miss 2: reset
        // Returning closer must now re-earn the full sustain: the first present
        // frame is silent (rebuilding), the higher tier fires only on the second.
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 4)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.Beep(3), d.decide(listOf(car(1, 4)), alertMax, c.tick()))
    }

    @Test fun `stationary close car at zero relative speed still alerts`() {
        val d = AlertDecider()
        val c = Clock()
        val v = Vehicle(id = 4, distanceM = 5, speedMs = 0f)
        d.decide(listOf(v), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(3), d.decide(listOf(v), alertMax, c.tick()))
    }

    @Test fun `track far beyond alert max is ignored`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 50)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 50)), alertMax, c.tick()))
    }

    @Test fun `re-entering same track after a real departure re-fires after cooldown`() {
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        d.decide(listOf(car(1, 10)), alertMax, c.tick()) // Beep(2)
        // Car leaves the close zone for longer than the clear-grace: a real
        // departure, so the Clear fires and the per-track latch is wiped.
        d.decide(listOf(car(1, 50)), alertMax, c.tick()) // grace starts
        assertEquals(graceThenClear, c.frames(2000) { d.decide(listOf(car(1, 50)), alertMax, it) })
        c.jump(700)
        d.decide(listOf(car(1, 10)), alertMax, c.tick()) // re-entering, frame 1
        val ev = d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), ev)
    }

    @Test fun `reset clears all internal state`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        d.reset()
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 10)), alertMax, c.tick()))
    }

    @Test fun `flicker between frames does not accumulate sustain`() {
        val d = AlertDecider()
        val c = Clock()
        for (i in 1..6) {
            val vs = if (i % 2 == 1) listOf(car(1, 10)) else emptyList()
            assertEquals(AlertDecider.Event.None, d.decide(vs, alertMax, c.tick()))
        }
    }

    @Test fun `alongside-stationary track is excluded from close set`() {
        // Parked car next to a crawling rider would meet the close-zone
        // distance test but is gated out by the decoder's
        // isAlongsideStationary flag and must not produce a beep.
        val d = AlertDecider()
        val c = Clock()
        val parked = Vehicle(id = 1, distanceM = 5, speedMs = 0f, isAlongsideStationary = true)
        d.decide(listOf(parked), alertMax, c.tick())
        val ev = d.decide(listOf(parked), alertMax, c.tick())
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `flag dropping promotes alongside track back into alerts`() {
        // Decoder drops isAlongsideStationary when the target starts
        // closing or the rider speeds up. From the alert path's
        // perspective the track first appears as an active threat -
        // sustain frames must accrue from that point and a beep fires.
        val d = AlertDecider()
        val c = Clock()
        val docked = Vehicle(id = 1, distanceM = 5, speedMs = 0f, isAlongsideStationary = true)
        d.decide(listOf(docked), alertMax, c.tick())
        d.decide(listOf(docked), alertMax, c.tick())
        // Target now active (flag dropped). Two sustain frames -> beep.
        val active = Vehicle(id = 1, distanceM = 5, speedMs = -3f, isAlongsideStationary = false)
        d.decide(listOf(active), alertMax, c.tick())
        val ev = d.decide(listOf(active), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(3), ev)
    }

    // ── raw-presence all-clear gate ──────────────────────────────────────
    //
    // The all-clear is gated on raw physical presence behind the rider, not
    // the beep-path `close` set. A matched-speed follower docked as
    // isAlongsideStationary (or one dropped and re-acquired under a new tid)
    // is still physically behind, so it must never produce a "road clear"
    // chime - even though it is correctly silent on the beep path.

    @Test fun `docked follower fires the all-clear only after it actually leaves`() {
        // The closeEpisodeActive latch survives the long docked window (where
        // stableClose, and hence prevStableClose, were empty), so the all-clear
        // still arms and fires once the car genuinely departs.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(closingCar(1, 6, -3f)), alertMax, c.tick())
        assertEquals(
            AlertDecider.Event.Beep(3),
            d.decide(listOf(closingCar(1, 6, -3f)), alertMax, c.tick()),
        )
        val docked = Vehicle(id = 1, distanceM = 5, speedMs = 0f, isAlongsideStationary = true)
        repeat(40) { d.decide(listOf(docked), alertMax, c.tick()) } // long dock, no clear
        // Car leaves entirely (corners / turns off): grace starts now.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it) })
    }

    @Test fun `matched-speed follower re-docked under a new tid still blocks the all-clear`() {
        // Raw presence is tid-agnostic AND includes alongside-docked tracks, so a
        // follower that drops and re-appears under a NEW tid - still matched-speed
        // (re-docked as alongside) and still physically behind - keeps blocking
        // the all-clear. The OLD close-set cancel EXCLUDED alongside tracks, so
        // under the old code this fired a false Clear once the grace elapsed; the
        // test therefore fails on the old logic and passes on the raw-presence gate.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(closingCar(1, 6, -3f)), alertMax, c.tick())
        assertEquals(
            AlertDecider.Event.Beep(3),
            d.decide(listOf(closingCar(1, 6, -3f)), alertMax, c.tick()),
        )
        // Same physical car settles to matched speed and is re-docked as
        // alongside, but the radar has recycled its tid (1 -> 2). Hold it well
        // past the 2 s dwell: still physically behind -> NO all-clear ever fires.
        val redocked = Vehicle(id = 2, distanceM = 5, speedMs = 0f, isAlongsideStationary = true)
        repeat(40) {
            assertEquals(AlertDecider.Event.None, d.decide(listOf(redocked), alertMax, c.tick()))
        }
    }

    @Test fun `behindPresent band retains an edge car and withholds the all-clear`() {
        // A close car that jitters just past alertMax into the exit band
        // (alertMax 21 + band 2 = 23 m) is still physically behind, so the raw
        // presence gate holds it via prevBehindRaw and the all-clear must NOT
        // fire even past the grace. If the band clause were dropped from
        // behindPresent, the car would read "gone" at 22 m and a false Clear
        // would fire once the grace elapsed.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        // Jitter to 22 m (just past alertMax, inside the exit band) and hold
        // there for 3 s of frames, past the grace.
        assertEquals(List(30) { AlertDecider.Event.None }, c.frames(3000) { d.decide(listOf(car(1, 22)), alertMax, it) })
    }

    // ── stationary-suppress gate ─────────────────────────────────────────

    @Test fun `stationary rider suppresses beep after dwell`() {
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        // First frame with rider at 0 m/s - sets lastNotStationary to now.
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        // 2 s later, sustain + dwell both satisfied. Beep would normally
        // fire; stationary suppresses it to None.
        c.jump(2000)
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `stationary rider still hears clear`() {
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        // Establish sustain + beep while moving.
        d.decide(listOf(car(1, 10)), alertMax, c.tick(), bikeSpeedMs = 6f)
        d.decide(listOf(car(1, 10)), alertMax, c.tick(), bikeSpeedMs = 6f)
        // Rider stops; dwell completes.
        c.jump(3000)
        d.decide(listOf(car(1, 10)), alertMax, c.tick(), bikeSpeedMs = 0f)
        // Close zone empties; the clear-grace defers the Clear one frame.
        assertEquals(
            AlertDecider.Event.None,
            d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f),
        )
        // Clear must still fire after the grace even though rider is stationary.
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it, bikeSpeedMs = 0f) })
    }

    @Test fun `rider moving beeps normally with speed provided`() {
        // Positive control: passing a non-null, above-threshold bikeSpeedMs
        // must not break the normal beep path.
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 6f)
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 6f)
        assertEquals(AlertDecider.Event.Beep(1), ev)
    }

    @Test fun `stationary suppress requires dwell`() {
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        // Speed drops to 0 on frame 1; dwell clock starts now.
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        // 100 ms later - dwell not satisfied, beep must still fire.
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.Beep(1), ev)
    }

    @Test fun `null speed treated as not stationary`() {
        // No device-status frame has arrived yet; defaulting to not-stationary
        // is the safe choice so beeps aren't silenced without evidence the
        // rider has actually stopped.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = null)
        c.jump(3000)
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = null)
        assertEquals(AlertDecider.Event.Beep(1), ev)
    }

    // ── eBike bike_not_driving ground truth wins over GPS speed ────────

    @Test fun `eBike bikeNotDriving true wins over GPS that thinks moving`() {
        // Urban-canyon scenario (tall buildings both sides): wheel sensor says
        // stopped, GPS bounces around showing 6 m/s. The decider must
        // trust the wheel sensor and suppress after dwell, even though
        // bikeSpeedMs is well above the threshold.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 6f, bikeNotDriving = true)
        c.jump(2000)
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 6f, bikeNotDriving = true)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `eBike bikeNotDriving false wins over GPS that thinks stopped`() {
        // Inverse canyon scenario: GPS clamps to 0 m/s while the rider
        // is actually rolling at 4 m/s (sensor says wheel is turning).
        // The decider must beep normally; eBike ground truth means the
        // rider is not actually stationary, regardless of GPS.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f, bikeNotDriving = false)
        c.jump(3000)
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f, bikeNotDriving = false)
        assertEquals(AlertDecider.Event.Beep(1), ev)
    }

    // ── speed-aware inter-beep cooldown ─────────────────────────────

    @Test fun `effective cooldown defaults when no speed signal`() {
        // null speed (no eBike, no radar-bike-speed yet): use the base
        // minBeepGapMs unchanged. Graceful degradation contract.
        val d = AlertDecider(minBeepGapMs = 700L)
        assertEquals(700L, d.effectiveMinBeepGapMs(null))
    }

    @Test fun `cooldown is base in the 15-25 kmh band`() {
        val d = AlertDecider(minBeepGapMs = 700L)
        assertEquals(700L, d.effectiveMinBeepGapMs(5f)) // 18 km/h
        assertEquals(700L, d.effectiveMinBeepGapMs(20f / 3.6f)) // 20 km/h
    }

    @Test fun `cooldown doubles below 15 kmh (slow urban crawl)`() {
        // 2 m/s = 7.2 km/h, well into the slow band. Cooldown widens to
        // damp the flapping-beep cacophony from cars hovering at the
        // urgency-tier boundary while everyone queues.
        val d = AlertDecider(minBeepGapMs = 700L)
        assertEquals(1400L, d.effectiveMinBeepGapMs(2f))
    }

    @Test fun `cooldown halves above 25 kmh (fast descent)`() {
        // 8 m/s = 28.8 km/h. Reaction time is shorter; re-arm faster on
        // tier raises for the same closing-speed threat.
        val d = AlertDecider(minBeepGapMs = 700L)
        assertEquals(350L, d.effectiveMinBeepGapMs(8f))
    }

    @Test fun `slow cooldown actually gates a Beep in the integration path`() {
        // Pinned to NONE: under the default ALL a tier raise would bypass the
        // cooldown, so this exercises the speed-aware slow band in the mode
        // where it still gates a tier raise. Slow rider (5 km/h) gets the
        // first beep, then a fresh tier raise 800 ms later: under the slow
        // 1400 ms cooldown it must stay silent.
        val d = AlertDecider(minBeepGapMs = 700L, escalationBypass = EscalationCooldownBypass.NONE)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 5f / 3.6f)
        val first = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 5f / 3.6f)
        assertEquals(AlertDecider.Event.Beep(1), first)
        c.jump(800)
        // New tier raise (mid-zone). Cooldown not yet done at slow speed
        // (1400 ms required, only 800 ms elapsed). Must stay silent.
        val tooSoon = d.decide(listOf(car(1, 10)), alertMax, c.tick(), bikeSpeedMs = 5f / 3.6f)
        assertEquals(AlertDecider.Event.None, tooSoon)
    }

    @Test fun `platoon of new tids inside one episode fires once not per car`() {
        // The 2026-07-03 storm shape: a stopped rider beside a live lane,
        // each released car a NEW track satisfying the stationary gates
        // in turn. One episode = one warning; car identity is not new
        // threat information.
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L)
        val c = Clock()
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        val first = closingCar(id = 1, distanceM = 15, speedMs = -8f)
        d.decide(listOf(first), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(
            d.decide(listOf(first), alertMax, c.tick(), bikeSpeedMs = 0f),
        )
        // 1 s later the next car (new tid, same closing) qualifies.
        c.jump(1000)
        val second = closingCar(id = 2, distanceM = 14, speedMs = -8f)
        d.decide(listOf(second), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(second), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `markedly faster closer bypasses episode pacing`() {
        // A candidate closing >= URGENT_NEW_THREAT_CLOSING_DELTA_MS
        // faster than the episode peak is new severity - it must not
        // wait out the pacing window.
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L)
        val c = Clock()
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        val v = closingCar(id = 1, distanceM = 15, speedMs = -8f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f) // first urgent, peak 8
        c.jump(800)
        // New car closing at 10.5 m/s (>= 8 + 2 delta): immediate fire.
        val faster = closingCar(id = 2, distanceM = 14, speedMs = -10.5f)
        d.decide(listOf(faster), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(faster), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    // ── urgent lateral-plausibility vetoes ──────────────────────────────

    private fun sideCar(id: Int, distanceM: Int, speedMs: Float, rangeXm: Float, lateralUnknown: Boolean = false) = Vehicle(id = id, distanceM = distanceM, speedMs = speedMs, rangeXm = rangeXm, lateralUnknown = lateralUnknown)

    /** The urgent tests assert the event CLASS (and, for the moving-path
     *  variant, the gate attribution); the trigger-vehicle payload the event
     *  also carries is pinned once in the dedicated capture-log test, not
     *  re-asserted at every fire site. */
    private fun assertUrgent(ev: AlertDecider.Event, case: String = "") {
        assertTrue("$case expected UrgentApproach, got $ev".trimStart(), ev is AlertDecider.Event.UrgentApproach)
    }

    private fun assertUrgentMoving(ev: AlertDecider.Event, case: String = "") {
        assertTrue(
            "$case expected UrgentApproach(viaMovingPath=true), got $ev".trimStart(),
            ev is AlertDecider.Event.UrgentApproach && ev.viaMovingPath,
        )
    }

    /** Puts the decider into confirmed-stationary state at t=0..2000. */
    private fun stationaryDecider(c: Clock): AlertDecider {
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L)
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        return d
    }

    @Test fun `radar with no lateral data never has an urgent vetoed`() {
        // Graceful degradation. A lateral-free source decodes every frame
        // as dead centre (rangeXm == 0f), so the fit predicts a 0 m pass
        // on a confident window and the newest sample reads 0 m off-axis
        // on an unconfident one. Neither may veto: with no lateral truth
        // the gate must fail OPEN, or a rider whose radar reports no
        // lateral position would lose the imminent-impact cue entirely.
        // The dwell starves the recent window, so the asserted frame is
        // decided on the fallback/corroboration path; the approach before
        // it is setup, not a second assertion.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in 30 downTo 12) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 0f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        // Bunched dwell: starves the recent window, forcing the fallback.
        for (dist in intArrayOf(11, 10, 11, 10, 11, 10, 11, 10, 11, 10, 11, 10)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -0.5f, rangeXm = 0f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 10, speedMs = -8f, rangeXm = 0f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `no bike-speed signal never arms the urgent override`() {
        // Graceful degradation, and the boundary of the pass veto's reach.
        // With no eBike bonded AND no radar device-status frame yet, the
        // caller has no speed to give (bikeSpeedMs = null). Neither urgent
        // path can arm: the stationary path needs a confirmed-stopped
        // rider, the low-speed path needs a speed to compare. So the cue
        // stays silent and the lateral veto is never consulted at all -
        // pinned here because a future change that made "unknown speed"
        // read as "stopped" would arm the imminent-impact cue for a rider
        // who might be moving at any speed. Ordinary tier beeps are
        // unaffected; only the urgent override is gated on speed.
        val c = Clock()
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L)
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = null)
        c.jump(2000)
        var urgentSeen = false
        for (dist in intArrayOf(24, 20, 16, 14, 12, 10)) {
            val ev = d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -8f, rangeXm = -1f)), alertMax, c.tick(), bikeSpeedMs = null)
            if (ev is AlertDecider.Event.UrgentApproach) urgentSeen = true
        }
        assertFalse("urgent override must not arm without a speed signal", urgentSeen)
    }

    @Test fun `urgent candidate far off-axis is vetoed`() {
        // Crossing / parallel-street traffic: satisfies the TTC arithmetic
        // from 8 m off-axis (observed at 7-33 m in the 2026-07-03
        // captures). Not an impact line - no urgent.
        val c = Clock()
        val d = stationaryDecider(c)
        val v = sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = -8f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `urgent off-axis veto boundary is inclusive at the cap`() {
        // Exactly URGENT_LATERAL_MAX_M off-axis still fires (veto is
        // strictly-greater): the cap must never eat a boundary reading.
        val c = Clock()
        val d = stationaryDecider(c)
        val v = sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = AlertDecider.URGENT_LATERAL_MAX_M)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `lateral-unknown frame skips the off-axis veto`() {
        // A lateralUnknown frame carries a held-over value, not a
        // measurement - the veto must fail open and fire.
        val c = Clock()
        val d = stationaryDecider(c)
        val v = sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = -8f, lateralUnknown = true)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `track committed to a side pass is vetoed by the predicted-pass fit`() {
        // A car holding a steady 3 m lateral offset while approaching is
        // committed to the adjacent lane: the fit extrapolates a 3 m pass
        // (clear of the configured margin, 1.5 m by default) on a confident baseline
        // (5 samples spanning 8 m) - suppressed, even though distance +
        // closing satisfy the urgent gates on the firing frame. The
        // history is built while the car closes slowly (below the 6 m/s
        // floor, no urgent qualification), then it accelerates - the
        // fail-open thin-history window is exercised separately below.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(24, 22, 20, 18)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 16, speedMs = -8f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
        // And it STAYS vetoed as the pass completes.
        val ev2 = d.decide(listOf(sideCar(id = 1, distanceM = 8, speedMs = -8f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev2)
    }

    @Test fun `near-centre approach passes the predicted-pass fit and fires`() {
        // Same shape but the track holds ~1 m left - inside the
        // uncorrected firmware bias envelope, must be treated as a
        // genuine threat line and fire on the first qualifying frame.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(24, 22, 20, 18)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = -1f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 16, speedMs = -8f, rangeXm = -1f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `thin lateral history fails open and fires`() {
        // Only two sightings at the firing frame: no confident fit, the
        // veto must not engage. With the Experimental wait off, first
        // warnings are never delayed for lack of history, even on a track
        // that IS heading for a side pass (AlertDeciderUnconfidentWaitTest
        // covers the switch on).
        val c = Clock()
        val d = stationaryDecider(c)
        val v = sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = 3f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `narrow distance span fails open and fires`() {
        // Five samples but barely 2 m of approach: an intercept
        // extrapolated from that band is jitter-amplified noise, so the
        // veto stands down and the qualifying frame fires. The rangeXm
        // jitter keeps each sample distinct (identical repeats collapse
        // into one), so this exercises the span floor, not the point
        // floor.
        val c = Clock()
        val d = stationaryDecider(c)
        val laterals = floatArrayOf(3f, 3.1f, 3f, 3.1f)
        for ((i, dist) in intArrayOf(17, 17, 16, 16).withIndex()) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = laterals[i])), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `held-frame repeats do not flood the fit window`() {
        // The decoder snapshot repeats a track's HELD values on every
        // notify that didn't re-measure it, so a track that lingers
        // between measurements emits long runs of identical copies. Left
        // to accumulate, those copies fill the window and evict the older,
        // spread-out samples, collapsing the fit's distance span below its
        // confidence floor - the veto then fails open on a car plainly
        // committed to a 3 m side pass. Deduping repeats keeps the window
        // holding DISTINCT measurements, so the 8 m approach span survives
        // and the veto holds. Corpus evidence: without the dedupe, the
        // captured multi-lane urgent storm regains 2 urgents.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(24, 22, 20, 18, 16)) {
            val v = sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)
            repeat(20) { d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f) }
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `swerve toward the rider re-arms the cue after a long side-pass approach`() {
        // Reactivity regression guard: the deeper history must not blunt
        // the veto's response to a car that abandons the next lane and
        // swerves at the rider. History is grown well past
        // URGENT_PASS_RECENT_FIT_WINDOW so the fit has plenty of stale
        // wide-offset approach to chew on; the cue must still re-arm as
        // the swerve develops.
        // Scope, so the next reader does not over-credit this fixture: the
        // swerve here is wide enough that a fit over the WHOLE run also
        // lands inside the threshold, so this test alone does not prove
        // the recent-window-first ordering or the corroboration guard.
        // `stale side-pass history cannot veto a car swinging into the
        // rider` is the one that pins those - it is built so the
        // full-history fit genuinely would veto.
        val c = Clock(dtMs = 100L)
        val d = stationaryDecider(c)
        for (dist in 27 downTo 10) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val swerveD = intArrayOf(9, 9, 8, 8, 7, 6)
        val swerveX = floatArrayOf(2.5f, 2f, 1.5f, 1f, 0.6f, 0.3f)
        var urgentSeen = false
        for (i in swerveD.indices) {
            val ev = d.decide(listOf(sideCar(id = 1, distanceM = swerveD[i], speedMs = -8f, rangeXm = swerveX[i])), alertMax, c.tick(), bikeSpeedMs = 0f)
            if (ev is AlertDecider.Event.UrgentApproach) urgentSeen = true
        }
        assertTrue("swerving car must re-arm the urgent cue", urgentSeen)
    }

    /** Drives a long next-lane approach and then a span-starved dwell, so
     *  the recent window cannot judge and the pass fit must fall back to
     *  the wider history. Leaves the track ready for one final firing
     *  frame supplied by the caller. */
    private fun fallbackForcingApproach(c: Clock, d: AlertDecider) {
        for (dist in 30 downTo 12) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val dwellD = intArrayOf(11, 10, 11, 10, 11, 10, 11, 10, 11, 10, 11, 10)
        val dwellX = floatArrayOf(3f, 3.1f, 3f, 3.2f, 3f, 3.1f, 3.2f, 3f, 3.1f, 3f, 3.2f, 3.1f)
        for (i in dwellD.indices) {
            d.decide(listOf(sideCar(id = 1, distanceM = dwellD[i], speedMs = -0.5f, rangeXm = dwellX[i])), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
    }

    @Test fun `corroboration boundary - newest sample exactly at the threshold lets the stale fit veto`() {
        // Boundary of the corroboration guard, which is a strict `<`:
        // a newest reading of exactly URGENT_PASS_LATERAL_MIN_M does NOT
        // count as "inside the rider's line", so it corroborates the stale
        // side-pass fit and the veto stands.
        val c = Clock(dtMs = 100L)
        val d = stationaryDecider(c)
        fallbackForcingApproach(c, d)
        val ev = d.decide(
            listOf(sideCar(id = 1, distanceM = 10, speedMs = -8f, rangeXm = AlertDecider.URGENT_PASS_LATERAL_MIN_M)),
            alertMax,
            c.tick(),
            bikeSpeedMs = 0f,
        )
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `corroboration boundary - newest sample just inside the threshold fails open`() {
        // One jitter step closer to the rider than the test above, and the
        // verdict must flip: the freshest measurement now places the car
        // inside the threshold, refuses to corroborate the stale fit, and
        // the cue fires.
        val c = Clock(dtMs = 100L)
        val d = stationaryDecider(c)
        fallbackForcingApproach(c, d)
        val ev = d.decide(
            listOf(sideCar(id = 1, distanceM = 10, speedMs = -8f, rangeXm = AlertDecider.URGENT_PASS_LATERAL_MIN_M - 0.1f)),
            alertMax,
            c.tick(),
            bikeSpeedMs = 0f,
        )
        assertUrgent(ev)
    }

    @Test fun `lateral-unknown firing frame on a fallback-judged track still honours the side-pass fit`() {
        // The gap between the two guards. A track's history is span-starved
        // (so the verdict comes from the fallback fit) AND its firing frame
        // arrives with the unknown sentinel - a combination the radar
        // produces exactly when a car rides the cone edge, i.e. the very
        // geometry the veto exists to reject. The off-axis veto stands down
        // on an unknown frame, but the fit is built only from MEASURED
        // frames, so the wide-pass verdict must survive. The carried-forward
        // lateral value is off-axis here, so it corroborates.
        val c = Clock(dtMs = 100L)
        val d = stationaryDecider(c)
        fallbackForcingApproach(c, d)
        val ev = d.decide(
            listOf(sideCar(id = 1, distanceM = 10, speedMs = -8f, rangeXm = 3f, lateralUnknown = true)),
            alertMax,
            c.tick(),
            bikeSpeedMs = 0f,
        )
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `pass-gate decisions reach the capture log, one line per verdict`() {
        // The gate's whole point is that a rider-reported bad cue can be
        // diagnosed from a capture log afterwards, so each decision has to
        // be recorded - and recorded ONCE. The candidate search re-judges a
        // dwelling car every frame, so keying the dedupe on the formatted
        // line (which carries a ticking distance and a jittering intercept)
        // would emit a fresh line per frame and bury the log.
        val lines = mutableListOf<String>()
        val c = Clock(dtMs = 100L)
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L, onGateEvent = { lines.add(it) })
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        // A committed side pass, judged on the recent fit, held for many
        // frames while its distance and lateral reading both move.
        for (dist in intArrayOf(24, 22, 20, 18, 16)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val vetoD = intArrayOf(15, 14, 13, 12, 11, 10, 9, 8)
        val vetoX = floatArrayOf(3f, 3.1f, 3f, 3.2f, 3.1f, 3f, 3.2f, 3.1f)
        for (i in vetoD.indices) {
            d.decide(listOf(sideCar(id = 1, distanceM = vetoD[i], speedMs = -8f, rangeXm = vetoX[i])), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val vetoLines = lines.filter { it.startsWith("# gate urgent-pass-veto tid=1") }
        assertEquals("the veto must be recorded exactly once, not once a frame", 1, vetoLines.size)
        assertTrue("the line must name the window that decided", vetoLines.single().contains("fit=recent"))
        // The margin is rider-set, so a veto read back months later says
        // nothing without the threshold it was judged against. The
        // non-default case is pinned in AlertDeciderPassClearanceTest, "the
        // gate line records the margin it judged against".
        assertTrue(
            "the line must carry the margin it judged against, got ${vetoLines.single()}",
            vetoLines.single().contains("gate_clearance_m=1.5"),
        )
    }

    @Test fun `the veto line records which side the fit predicts`() {
        // min_clearance is a distance and carries no side, so a log of
        // gate decisions alone cannot show them stacking on one side -
        // which is what a mount offset looks like after a ride. Same
        // committed pass on each side; only the sign of the recorded
        // intercept may differ.
        fun interceptFieldFor(sign: Float): String {
            val lines = mutableListOf<String>()
            val c = Clock(dtMs = 100L)
            val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L, onGateEvent = { lines.add(it) })
            d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
            c.jump(2000)
            for (dist in intArrayOf(24, 22, 20, 18, 16)) {
                d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = sign * 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
            }
            d.decide(listOf(sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = sign * 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
            val veto = lines.single { it.startsWith("# gate urgent-pass-veto tid=1") }
            return veto.substringAfter("intercept=").substringBefore(" ")
        }
        assertTrue("a pass on the right must record a positive intercept", interceptFieldFor(1f).toFloat() > 0f)
        assertTrue("a pass on the left must record a negative intercept", interceptFieldFor(-1f).toFloat() < 0f)
    }

    @Test fun `a recycled track id logs the new car's own pass and veto`() {
        // With an empty frame after the gap, the stale sweep drops what was
        // logged for the old car. With none, the frame that revives the id
        // re-stamps it as seen, so only the recycle itself can.
        for (emptyFrameFirst in listOf(true, false)) {
            val lines = mutableListOf<String>()
            val c = Clock()
            val d = AlertDecider(onGateEvent = { lines.add(it) })
            d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
            c.jump(2000)

            /** Track 1 inside the margin, then outside it: logs both verdicts. */
            fun verdictsOfAStraddlingCar(): List<String> {
                fun frame(dist: Int, speedMs: Float, rangeXm: Float) = d.decide(listOf(sideCar(1, dist, speedMs, rangeXm)), alertMax, c.tick(), bikeSpeedMs = 0f)
                lines.clear()
                for (dist in intArrayOf(24, 22, 20, 18, 16)) frame(dist, -2f, 0.4f)
                frame(15, -8f, 0.4f)
                for (dist in 14 downTo 8) frame(dist, -2f, 3f)
                frame(7, -8f, 3f)
                return lines.filter { it.startsWith("# gate urgent-pass-") }.map { it.substringBefore(" fit=") }
            }
            val both = listOf("# gate urgent-pass-ok tid=1", "# gate urgent-pass-veto tid=1")
            assertEquals("the first car", both, verdictsOfAStraddlingCar())
            c.jump(2000)
            if (emptyFrameFirst) d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
            assertEquals("the next car, empty frame first: $emptyFrameFirst", both, verdictsOfAStraddlingCar())
        }
    }

    @Test fun `stale side-pass history cannot veto a car swinging into the rider`() {
        // The safety case this veto must never break, and its hardest
        // geometry. A car approaches in the next lane (steady 3 m offset),
        // then swings ACROSS into the rider's line while holding station in
        // range - the doppler still reads a hard closing speed, because the
        // radar reports range and range-rate separately (seen in ride
        // captures: a track sitting at 7-10 m while reading ~6 m/s).
        // Distance barely moves through the swing, so the recent window is
        // span-starved and the fit falls back to the wider history - which
        // is dominated by the long wide-offset approach and, left
        // unguarded, would veto a car crossing into the rider AT closing
        // speed. The newest measured sample (0.1 m off-axis, inside
        // URGENT_PASS_LATERAL_MIN_M) refuses to corroborate the stale fit,
        // so the veto stands down and the cue fires. The Experimental wait
        // must not hold it either.
        for (waitOn in listOf(false, true)) {
            val c = Clock(dtMs = 100L)
            val d = stationaryDecider(c)
            fun frame(v: Vehicle) = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f, urgentUnconfidentWaitEnabled = waitOn)
            for (dist in 30 downTo 12) frame(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f))
            // Bunched dwell beside the rider: distinct samples (the lateral
            // reading jitters), all inside a 2 m band, so they crowd the
            // recent window and starve it of the span it needs to judge.
            val dwellD = intArrayOf(11, 10, 11, 10, 11, 10, 11, 10, 11, 10, 11, 10)
            val dwellX = floatArrayOf(3f, 3.1f, 3f, 3.2f, 3f, 3.1f, 3.2f, 3f, 3.1f, 3f, 3.2f, 3.1f)
            for (i in dwellD.indices) frame(sideCar(id = 1, distanceM = dwellD[i], speedMs = -0.5f, rangeXm = dwellX[i]))
            // Swings across the rider's line at a near-constant range. The cue
            // must fire on the FIRST such frame: the corroboration guard sees
            // a newest reading already inside the threshold and stands the
            // stale fit down at once. Asserting merely that an urgent fires
            // SOMEWHERE in the swing is too weak to catch the bug - the fresh
            // samples drag the stale fit under the threshold within a few
            // frames on their own, so an unguarded fallback still fires
            // eventually, having silently withheld the warning for ~400 ms
            // while the car crossed ~3 m at closing speed.
            assertUrgent(frame(sideCar(id = 1, distanceM = 11, speedMs = -8f, rangeXm = 2.4f)), "wait on=$waitOn:")
        }
    }

    @Test fun `lateral-unknown firing frame still honours a confident side-pass fit`() {
        // A track builds a confident side-pass history, then its firing
        // frame arrives with the unknown sentinel set. Only the
        // instantaneous off-axis veto stands down: the pass-prediction fit
        // is built entirely from the track's earlier MEASURED frames, so it
        // still vetoes. Field evidence: the radar drops lateral measurement
        // exactly when a car rides the cone edge - far off-axis - so
        // "unknown" arrives correlated with the geometry this veto exists
        // to reject; failing open here fired the urgent cue for a car 12
        // measured samples had placed on a ~5.5 m-wide parallel-lane pass.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(24, 22, 20, 18, 16)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 14, speedMs = -8f, rangeXm = 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
        // And it stays vetoed on the following unknown frames of the pass.
        val ev2 = d.decide(listOf(sideCar(id = 1, distanceM = 10, speedMs = -8f, rangeXm = 3f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev2)
    }

    @Test fun `lateral-unknown firing frame with a centred fit still fires`() {
        // The over-suppression guard for the veto above: when the confident
        // fit predicts a CENTRED pass (an actual impact line), an unknown
        // firing frame must not deny the cue. Only a measured wide-pass
        // trajectory may veto.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(24, 22, 20, 18, 16)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = -1f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        val ev = d.decide(listOf(sideCar(id = 1, distanceM = 14, speedMs = -8f, rangeXm = -1f, lateralUnknown = true)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `reset re-arms the first urgent of the next session`() {
        // Ride 1 ends mid-episode (urgent fired seconds ago); reset()
        // must clear the episode state so ride 2's first urgent is
        // immediate, not paced against the previous ride's fire.
        val c = Clock()
        val d = stationaryDecider(c)
        val v = closingCar(id = 1, distanceM = 15, speedMs = -8f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(
            d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f),
        )
        d.reset()
        // New session moments later (well inside the old pacing window).
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        val next = closingCar(id = 7, distanceM = 15, speedMs = -8f)
        d.decide(listOf(next), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(next), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `recycled tid after a dead gap does not inherit the old fit`() {
        // Track id 1 builds a confident side-pass history (never
        // urgent-qualifying), drops for 2 s (past
        // URGENT_PASS_HISTORY_RESET_MS), then the id comes back as a
        // different car dead-centre and fast. The stale fit must be
        // discarded: the fresh sightings are too thin to veto, so it
        // fires. Were the old run stitched on, the 3 m intercept would
        // wrongly suppress a genuine threat.
        val c = Clock()
        val d = stationaryDecider(c)
        for (dist in intArrayOf(24, 22, 20, 18, 16, 14)) {
            d.decide(listOf(sideCar(id = 1, distanceM = dist, speedMs = -2f, rangeXm = 3f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        }
        c.jump(2000)
        // The sustain counter survives a frameless wall-clock gap, so the
        // returning sighting is stable immediately and fires on its first
        // frame - with a one-sample history, proving the stale fit (which
        // would have vetoed) was discarded.
        val back = sideCar(id = 1, distanceM = 15, speedMs = -8f, rangeXm = 0f)
        val ev = d.decide(listOf(back), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    @Test fun `episode peak ratchets on paced-out candidates not only audible fires`() {
        // The severity bar rises with every qualifying sighting, audible or
        // paced-out: after a fire at closing 8, a silently-paced 9 m/s car
        // lifts the peak to 9, so a following 10.5 m/s car (>= 8+2 but
        // < 9+2) is a creep, not a step change - it must stay paced. Were
        // the ratchet tied to audible fires only, the 10.5 car would clear
        // the stale 8+2 bar and re-open the alarm spam this pacing exists
        // to kill.
        val c = Clock()
        val d = stationaryDecider(c)
        val first = closingCar(id = 1, distanceM = 15, speedMs = -8f)
        d.decide(listOf(first), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(
            d.decide(listOf(first), alertMax, c.tick(), bikeSpeedMs = 0f),
        )
        c.jump(700)
        val middling = closingCar(id = 2, distanceM = 14, speedMs = -9f)
        d.decide(listOf(middling), alertMax, c.tick(), bikeSpeedMs = 0f)
        // Paced out (9 < 8+2), but the peak must still ratchet to 9.
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(middling), alertMax, c.tick(), bikeSpeedMs = 0f),
        )
        c.jump(700)
        val creeper = closingCar(id = 3, distanceM = 14, speedMs = -10.5f)
        d.decide(listOf(creeper), alertMax, c.tick(), bikeSpeedMs = 0f)
        // Still inside the pacing window; 10.5 < 9+2 stays silent. A
        // fires-only ratchet would compare against 8+2 and fire here.
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(creeper), alertMax, c.tick(), bikeSpeedMs = 0f),
        )
    }

    /** A car closing at 12 m/s sounds the urgent; [quietMs] later one at
     *  8 m/s does too; 1.1 s after that one at 10.5 m/s qualifies. Its event:
     *  faster than the second by enough to sound at once, slower than the
     *  first. */
    private fun thirdUrgentAfterQuiet(quietMs: Long): AlertDecider.Event {
        val d = AlertDecider()
        fun qualify(id: Int, closingMs: Float, atMs: Long): AlertDecider.Event {
            val v = listOf(closingCar(id, 15, -closingMs))
            d.decide(v, alertMax, atMs - 100, bikeSpeedMs = 0f)
            return d.decide(v, alertMax, atMs, bikeSpeedMs = 0f)
        }
        d.decide(emptyList(), alertMax, 0L, bikeSpeedMs = 0f)
        assertUrgent(qualify(1, 12f, 3000L))
        assertUrgent(qualify(2, 8f, 3000L + quietMs))
        return qualify(3, 10.5f, 4100L + quietMs)
    }

    @Test fun `over 6 s with no car that qualifies for an urgent forgets how fast the last one closed`() {
        assertUrgent(thirdUrgentAfterQuiet(6001L))
    }

    @Test fun `6 s with no car that qualifies for an urgent still remembers how fast the last one closed`() {
        assertEquals(AlertDecider.Event.None, thirdUrgentAfterQuiet(6000L))
    }

    @Test fun `fast cooldown allows a faster re-arm in the integration path`() {
        // Pinned to NONE: under the default ALL the tier raise bypasses the
        // cooldown outright, so this exercises the fast band in the mode where
        // it still governs the re-arm. Fast rider (30 km/h). At 400 ms after a
        // beep, a tier raise would be suppressed by the flat 700 ms cooldown,
        // but the fast-band 350 ms cooldown lets it through.
        val d = AlertDecider(minBeepGapMs = 700L, escalationBypass = EscalationCooldownBypass.NONE)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 30f / 3.6f)
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 30f / 3.6f)
        c.jump(400)
        // Same track raises to mid-zone tier. Fast cooldown is done at
        // 350 ms; the tier raise must fire.
        val ev = d.decide(listOf(car(1, 10)), alertMax, c.tick(), bikeSpeedMs = 30f / 3.6f)
        assertEquals(AlertDecider.Event.Beep(2), ev)
    }

    @Test fun `gate releases on stationary-to-moving transition`() {
        // After dwell+suppress, rolling off restores beeps without a
        // delayed cooldown gap (the suppressed beep must not have
        // consumed the cooldown).
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        val suppressed = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, suppressed)
        // Rider rolls off; same car still close. beepPending was preserved
        // through the suppression, so the beep fires same frame.
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 6f)
        assertEquals(AlertDecider.Event.Beep(1), ev)
    }

    @Test fun `brief speed blip mid-stop resets dwell`() {
        // Radar speed has post-stop noise up to ~0.5 m/s that the threshold
        // absorbs. A single sample clearly above threshold (2 m/s here)
        // must reset the dwell - otherwise long stops with momentary
        // wake-ups would suppress incorrectly.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(1500)
        // Blip - resets dwell.
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 2f)
        c.jump(1500)
        // Now a car appears - sustain frame 1.
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        // Sustain frame 2. Total elapsed since blip ~1700 ms < 2000 dwell,
        // so suppress must NOT fire; beep must fire instead.
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.Beep(1), ev)
    }

    @Test fun `bike speed equal to threshold counts as stationary`() {
        // Boundary check on the <= semantics: speed exactly at the
        // threshold (0.5 m/s) must count as stationary.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0.5f)
        c.jump(2000)
        val ev = d.decide(listOf(car(1, 18)), alertMax, c.tick(), bikeSpeedMs = 0.5f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    // ── stationary safety override ───────────────────────────────────────

    @Test fun `urgent override does not fire on isBehind tracks`() {
        // Negative control: an overtaken track (isBehind=true) is filtered
        // out of the close set before the stableClose computation, so it
        // can't trigger the safety override regardless of its closing
        // speed. Pins this guarantee against future filter refactors.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        val ahead = Vehicle(id = 1, distanceM = 5, speedMs = -8f, isBehind = true)
        d.decide(listOf(ahead), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(ahead), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `decelerating-into-junction with imminent threat fires urgent before full dwell`() {
        // Rider decelerating into a stop with a fast-closing vehicle at
        // near-third proximity. The 2 s ordinary stationary-suppress
        // dwell is too long here - TTC at the imminent gate is sub-2 s,
        // so waiting it out leaves the urgent tone silent during the
        // entire reaction window. The mini-dwell (URGENT_OVERRIDE_DWELL_MS,
        // 500 ms) absorbs single-frame speed noise without delaying
        // urgent past the TTC window.
        val d = AlertDecider(stationaryDwellMs = 2000L, minBeepGapMs = 700L)
        val c = Clock()
        // Rider at zero speed; mini-dwell starts ticking.
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        // 600 ms below threshold - past mini-dwell, well short of
        // 2 s ordinary suppress.
        c.jump(600)
        val v = closingCar(id = 1, distanceM = 5, speedMs = -8f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    /** The event on the second frame of a car held [distanceM] away at
     *  [closingMs], behind a rider at [riderMs]: 0 is stopped past the urgent
     *  mini-dwell but not yet long enough to suppress beeps. */
    private fun urgentAt(alertMaxM: Int, distanceM: Int, closingMs: Float, riderMs: Float): AlertDecider.Event {
        val d = AlertDecider(stationaryDwellMs = 2000L)
        d.decide(emptyList(), alertMaxM, 0L, bikeSpeedMs = riderMs)
        val v = closingCar(id = 1, distanceM = distanceM, speedMs = -closingMs)
        d.decide(listOf(v), alertMaxM, 600L, bikeSpeedMs = riderMs)
        return d.decide(listOf(v), alertMaxM, 700L, bikeSpeedMs = riderMs)
    }

    @Test fun `behind a stopped rider the urgent needs 3 s or less, 6 m per s or more, inside the alert distance`() {
        assertUrgent(urgentAt(alertMax, 18, closingMs = 6f, riderMs = 0f), "3.0 s away:")
        assertEquals("3.17 s away", AlertDecider.Event.Beep(1), urgentAt(alertMax, 19, closingMs = 6f, riderMs = 0f))
        // The driver is tracking the queue.
        assertEquals("one radar speed step under 6 m/s", AlertDecider.Event.Beep(3), urgentAt(alertMax, 5, closingMs = 5.5f, riderMs = 0f))
        assertUrgent(urgentAt(alertMax, 21, closingMs = 12f, riderMs = 0f), "at the alert distance:")
        assertEquals("past the alert distance and its exit band, 2.1 s away", AlertDecider.Event.None, urgentAt(alertMax, 25, closingMs = 12f, riderMs = 0f))
    }

    @Test fun `a near-third car at the floor closing speed fires the urgent at every slider distance`() {
        // The TTC gate alone covers the near third. Its widest edge, 13 m at
        // the 40 m top of the slider, is 13 / 6 s stopped and 13 / 10 s
        // moving, so a window below 13/6 s, or either floor raised by one
        // quantum, goes red here. The input range is the slider's own, so
        // widening the slider past 56 m turns this red as well.
        val missed = mutableListOf<String>()
        for (alertMaxM in Prefs.MIN_ALERT_MAX_DISTANCE_M..Prefs.MAX_ALERT_MAX_DISTANCE_M) {
            for (distanceM in 0..alertMaxM / 3) {
                val stopped = urgentAt(alertMaxM, distanceM, closingMs = 6f, riderMs = 0f)
                if (stopped !is AlertDecider.Event.UrgentApproach || stopped.viaMovingPath) missed += "stopped A=$alertMaxM d=$distanceM $stopped"
                val moving = urgentAt(alertMaxM, distanceM, closingMs = 10f, riderMs = 3f)
                if (moving !is AlertDecider.Event.UrgentApproach || !moving.viaMovingPath) missed += "moving A=$alertMaxM d=$distanceM $moving"
            }
        }
        assertEquals("near-third cars with no urgent", emptyList<String>(), missed)
    }

    // ── low-speed urgent extension ──────────────────────────────────────

    @Test fun `behind a moving rider the urgent needs 10 m per s or more and the rider at 15 kmh or less`() {
        // The car is outside the near third.
        assertUrgentMoving(urgentAt(alertMax, 18, closingMs = 10.5f, riderMs = 4f), "10.5 m/s, rider at 14.4 km/h:")
        assertEquals("one radar speed step under 10 m/s", AlertDecider.Event.Beep(3), urgentAt(alertMax, 5, closingMs = 9.5f, riderMs = 4f))
        // One step of the radar's rider speed over the gate.
        assertEquals("rider at 15.3 km/h", AlertDecider.Event.Beep(3), urgentAt(alertMax, 5, closingMs = 16f, riderMs = 4.25f))
    }

    @Test fun `low-speed toggle off restores stationary-only urgent behaviour`() {
        val d = AlertDecider()
        val c = Clock()
        val v = closingCar(id = 1, distanceM = 5, speedMs = -16f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 4f, urgentLowSpeedEnabled = false)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 4f, urgentLowSpeedEnabled = false)
        assertEquals(AlertDecider.Event.Beep(3), ev)
    }

    @Test fun `no speed signal keeps the moving gate closed`() {
        // bikeSpeedMs == null means no signal at all: neither the
        // stationary dwell nor the moving gate can open (fail-closed),
        // so the rider gets the ordinary beep path.
        val d = AlertDecider()
        val c = Clock()
        val v = closingCar(id = 1, distanceM = 5, speedMs = -16f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = null)
        val ev = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = null)
        assertEquals(AlertDecider.Event.Beep(3), ev)
    }

    @Test fun `just-stopped rider in the 6-10 closing band waits out the mini-dwell`() {
        // Handoff seam: a rider who has just dropped below the
        // stationary threshold is still on the MOVING path (floor 10)
        // until the 500 ms mini-dwell elapses, so a 6-10 m/s closer
        // beeps first and goes urgent only once the stationary floor
        // (6 m/s) takes over. Pins the bounded <= 500 ms delay so a
        // refactor can't silently widen it.
        val d = AlertDecider()
        val c = Clock()
        val v = closingCar(id = 1, distanceM = 5, speedMs = -8f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f) // dwell starts
        val before = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f) // ~100 ms below
        assertEquals(AlertDecider.Event.Beep(3), before)
        c.jump(700) // past URGENT_OVERRIDE_DWELL_MS and the beep cooldown
        val after = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(after)
    }

    @Test fun `held moving-path urgent repeats at episode pacing`() {
        // Repeat-while-held holds on the moving path too, at the episode
        // pacing: 4 m/s sits in the slow band whose ordinary beeps wait
        // out a doubled 1400 ms gap, but the held imminent repeat is
        // governed by URGENT_EPISODE_REPEAT_MS regardless of rider
        // speed. The re-fire also re-evaluates the moving gate on the
        // held frame, so a regression requiring a fresh
        // stationary-to-moving transition would fail here.
        val d = AlertDecider() // minBeepGapMs = 700
        val c = Clock()
        val v = closingCar(id = 1, distanceM = 5, speedMs = -10.5f)
        d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 4f)
        val first = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 4f)
        assertUrgentMoving(first)
        c.jump(AlertDecider.URGENT_EPISODE_REPEAT_MS)
        val again = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = 4f)
        assertUrgentMoving(again)
    }

    @Test fun `escalation from slow to fast triggers UrgentApproach`() {
        // Realistic scenario: a vehicle approaching slowly enough to be
        // suppressed, then suddenly closing fast (driver realises late and
        // brakes hard, or didn't see the queue). Same tid; once closing
        // crosses the threshold the override fires next frame.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        val slow = closingCar(id = 1, distanceM = 5, speedMs = -3f)
        d.decide(listOf(slow), alertMax, c.tick(), bikeSpeedMs = 0f)
        val sustainedSlow = d.decide(listOf(slow), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, sustainedSlow)
        // Same tid now closing fast.
        val fast = closingCar(id = 1, distanceM = 5, speedMs = -8f)
        val ev = d.decide(listOf(fast), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertUrgent(ev)
    }

    // ── closest-only-audio pinning tests ────────────────────────────────
    //
    // These tests pin the closest-only audio model. See the
    // AlertDecider class KDoc for the trigger semantics and why each
    // gate exists.

    @Test fun `intra-tier distance flap does NOT re-fire`() {
        // Per-track tier hysteresis: once we have audibly fired at urgency
        // N for tid T, no re-fire for the same tid at the same tier even
        // if distance jitters across the bucket boundary. alertMax=21,
        // near-third = 7. Distance flapping 6 -> 8 -> 6 -> 7 stays at the
        // (mostly) near boundary; even if a frame technically lands in
        // mid-tier (8m -> u=2), coming back to 6m (u=3) must NOT re-fire
        // for the same tid since fired[1]=3 already.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 6)), alertMax, c.tick())
        val first = d.decide(listOf(car(1, 6)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(3), first)
        c.jump(2000)
        // Drop back to mid-tier (8m, u=2), then return to near (6m, u=3).
        // Without hysteresis, the 6m re-entry would look like an
        // escalation 2 -> 3 and re-fire. With the latch, fired[1]=3 ≥ 3
        // so no fire.
        d.decide(listOf(car(1, 8)), alertMax, c.tick())
        d.decide(listOf(car(1, 8)), alertMax, c.tick())
        c.jump(2000)
        val flapped = d.decide(listOf(car(1, 6)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.None, flapped)
        val flapped2 = d.decide(listOf(car(1, 6)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.None, flapped2)
    }

    @Test fun `cacophony scenario truck pass produces at most three audible beeps`() {
        // Replays a single-truck overtake scene (~19 s, multi-track
        // cluster: tid 51 + tid 111 + transient tid 124 multipath).
        // Under a fire-on-every-new-entry model this produces 8 beeps;
        // under closest-only it should be ≤ 3.
        //
        // The rider rides above the low-speed urgent gate, so the
        // stationary suppress, the urgent override and the no-speed floor
        // lapse don't enter: this isolates the closest-only audio model.
        assertEquals(
            listOf(AlertDecider.Event.Beep(2), AlertDecider.Event.Beep(3), AlertDecider.Event.Beep(3)),
            truckPass(bikeSpeedMs = 6f),
        )
    }

    @Test fun `the truck pass with no speed reading adds one beep once the band lapses`() {
        // The same scene with no movement signal. Tid 51 vanishing at 10 m
        // is no pass, but tid 111 is reported for 2 s without it, so the
        // floor lapses and 111 is heard at its band before it reaches the
        // near one. This shows the lapse adds one beep, not when it comes
        // (AlertDeciderPassHandoverTest times it).
        assertEquals(
            listOf(
                AlertDecider.Event.Beep(2),
                AlertDecider.Event.Beep(3),
                AlertDecider.Event.Beep(2),
                AlertDecider.Event.Beep(3),
            ),
            truckPass(bikeSpeedMs = null),
        )
    }

    /** The 7 May truck overtake as frames, at alertMaxM = 30 (near third
     *  10 m, middle third 20 m); returns every audible event. */
    private fun truckPass(bikeSpeedMs: Float?): List<AlertDecider.Event> {
        val alertMaxTruck = 30
        val d = AlertDecider() // default minBeepGapMs = 700
        val audible = mutableListOf<AlertDecider.Event>()
        var t = 0L

        fun feed(vs: List<Vehicle>) {
            val ev = d.decide(vs, alertMaxTruck, t, bikeSpeedMs = bikeSpeedMs)
            if (ev !is AlertDecider.Event.None) audible.add(ev)
            t += 200
        }

        // Two-frame sustain helper.
        fun scene(vs: List<Vehicle>) {
            feed(vs)
            feed(vs)
        }
        fun gap(ms: Long) {
            t += ms
        }

        // t+0 - tid 51@16 (u=2 mid), tid 111@27 (u=1 far). Closest 51.
        scene(listOf(car(51, 16), car(111, 27)))
        // t+6 - tid 51 closes to 10 m (u=3 near), 111 still 27 m.
        // Escalation on 51: Beep(3).
        gap(5500)
        scene(listOf(car(51, 10), car(111, 27)))
        // t+9 to t+11 - tid 51 leaves close, 111 at 13 m (u=2 mid) for 2 s
        // of frames. The close set never empties (111 stays in), so latches
        // are preserved. With movement known the floor holds 111's 2 back;
        // with none it lapses on the last of these frames and 111 is heard
        // at 2.
        gap(2800)
        repeat(11) { feed(listOf(car(111, 13))) }
        // t+12 - tid 51 re-appears at 0 m, tid 111 at 9 m (u=3 near).
        // 111 escalates to the near tier: Beep(3). 51 is not yet stable
        // on that frame, and its latch of 3 keeps it silent on the next.
        gap(700)
        scene(listOf(car(51, 0), car(111, 9)))
        // t+13 - tid 124 enters at 12 m. Closest still 51 @ 0 (u=3).
        // Same-tier new entry (124 doesn't change closest urgency) - D2a
        // says silent.
        gap(900)
        scene(listOf(car(51, 0), car(111, 3), car(124, 12)))
        // t+13.7 - 51 still 0, 124 closes to 2 m (still u=3). 111
        // implied still close. Closest 51@0 - same tier, silent.
        gap(700)
        scene(listOf(car(51, 0), car(124, 2)))
        // t+15 - tid 51 only at 0 m. Cooldown long expired. Same
        // closest, same tier. Silent.
        gap(1500)
        scene(listOf(car(51, 0)))
        // t+19 - close set finally empties (truck has fully passed).
        gap(1000)
        // Close set empties; the all-clear grace has not run out.
        feed(emptyList())
        feed(emptyList())
        return audible
    }

    @Test fun `closest-only invariant - a same-tier car further back does not re-cue`() {
        // Two cars at the same tier behind the rider produce ONE cue while
        // the first stays the closest: the second, further back, changes
        // nothing the beeps describe.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        // Car 1 enters at 12 m (alertMax=21, mid-third 7..14, so u=2).
        d.decide(listOf(car(1, 12)), alertMax, c.tick())
        val first = d.decide(listOf(car(1, 12)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), first)
        c.jump(2000)
        // Car 2 enters at 13 m (also u=2), behind car 1.
        d.decide(listOf(car(1, 12), car(2, 13)), alertMax, c.tick())
        val ev = d.decide(listOf(car(1, 12), car(2, 13)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `a held imminent threat sounds again after 3 s, not before`() {
        // The urgent repeats while the threat is held, as the alarm standards
        // surveyed do (TCAS, IEC 60601-1-8, smoke T3, automotive FCW,
        // ISO 7731). There is no per-tid latch, and none may be added: the
        // episode pacing alone limits the rate, so a platoon of new tids is
        // one cue per window. No beep cooldown widens or shortens it.
        val d = AlertDecider()
        val held = listOf(closingCar(id = 1, distanceM = 5, speedMs = -8f))
        fun at(ms: Long) = d.decide(held, alertMax, ms, bikeSpeedMs = 0f)
        d.decide(emptyList(), alertMax, 0L, bikeSpeedMs = 0f)
        at(2_000L)
        assertUrgent(at(2_100L))
        for (ms in listOf(2_200L, 2_900L, 5_099L)) assertEquals("at $ms ms", AlertDecider.Event.None, at(ms))
        assertUrgent(at(5_100L))
    }

    @Test fun `UrgentApproach carries the triggering vehicle for the capture log`() {
        // The capture log's frame_closest_* fields record the NEAREST car,
        // which in the field is often a slower one than the car that opened
        // the urgent gate - making urgents unauditable post-ride. The event
        // must carry the trigger's identity, distance, closing speed, and
        // lateral offset.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        // Closest car is slow (no urgent qualification); the farther one
        // closes fast and is the actual trigger.
        val slowNear = Vehicle(id = 3, distanceM = 8, speedMs = -1f, rangeXm = 1f)
        val fastFar = Vehicle(id = 9, distanceM = 15, speedMs = -8f, rangeXm = -1f)
        d.decide(listOf(slowNear, fastFar), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(slowNear, fastFar), alertMax, c.tick(), bikeSpeedMs = 0f)
        val urgent = ev as AlertDecider.Event.UrgentApproach
        assertEquals(9, urgent.triggerTid)
        assertEquals(15, urgent.triggerDistanceM)
        assertEquals(8f, urgent.triggerClosingMs)
        assertEquals(-1f, urgent.triggerRangeXm)
        // Stationary rider: attribution must read stationary, not moving.
        assertEquals(false, urgent.viaMovingPath)
    }

    // ── the next car after a pass ────────────────────────────────────────

    @Test fun `a car passing while the closest is still behind changes nothing`() {
        // A far car overtakes the rider while the near one, already heard at
        // the near tier, is still the closest behind. Nothing the beeps
        // describe has changed, so nothing sounds.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 18), car(2, 4)), alertMax, c.tick())
        assertEquals(
            AlertDecider.Event.Beep(3),
            d.decide(listOf(car(1, 18), car(2, 4)), alertMax, c.tick()),
        )
        c.jump(2000)
        val ev = d.decide(
            listOf(car(1, 16, isBehind = true), car(2, 4)),
            alertMax,
            c.tick(),
        )
        assertEquals(AlertDecider.Event.None, ev)
    }

    @Test fun `when two cars pass at once the next car behind is heard`() {
        // The closest (heard at the near tier) and a middle-tier car pass on
        // the same frame; the next car behind, also in the near tier and never
        // heard, is the one the beeps describe now.
        val d = AlertDecider(minBeepGapMs = 700)
        val c = Clock()
        d.decide(listOf(car(1, 10), car(2, 4), car(3, 5)), alertMax, c.tick())
        assertEquals(
            AlertDecider.Event.Beep(3),
            d.decide(listOf(car(1, 10), car(2, 4), car(3, 5)), alertMax, c.tick()),
        )
        c.jump(2000)
        val ev = d.decide(
            listOf(
                car(1, 8, isBehind = true),
                car(2, 2, isBehind = true),
                car(3, 5),
            ),
            alertMax,
            c.tick(),
        )
        assertEquals(AlertDecider.Event.Beep(3), ev)
    }

    @Test fun `band-retained vehicle past alertMax does not fire the TTC gate`() {
        // The TTC gate's distance ceiling is `distanceM in 0..alertMaxM`.
        // A vehicle held in the close set only by the exit-hysteresis band
        // (alertMax < distance <= alertMax + band) is INSIDE the close set
        // but OUTSIDE the TTC envelope. Even fast-closing it must not fire
        // UrgentApproach - it sits past the rider's configured alert
        // distance. Exercises the high-bound-false leg of the TTC ceiling.
        val d = AlertDecider(stationaryDwellMs = 2000L)
        val c = Clock()
        // Establish stationary state with the car already at the edge so it
        // is in prevCloseRaw (needed for the band to retain it next frame).
        d.decide(listOf(closingCar(1, 21, -8f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(2000)
        // Now jitter to 22 m: 22 > alertMax(21) but <= alertMax + band(23),
        // so it stays in close via prevCloseRaw. TTC = 22/8 = 2.75 s (within
        // the 3 s gate) but, crucially, 22 !in 0..21, so byTtc is false -
        // the distance ceiling is the operative exclusion. -> suppressed.
        // Both frames are asserted: an urgent on the first would leave the
        // second paced to None.
        val first = d.decide(listOf(closingCar(1, 22, -8f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        val ev = d.decide(listOf(closingCar(1, 22, -8f)), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(listOf(AlertDecider.Event.None, AlertDecider.Event.None), listOf(first, ev))
    }

    // ── close-set distance-band entry/exit boundary branches ─────────────

    @Test fun `negative-distance track is excluded from the close set`() {
        // Defensive: a decoded distanceM below zero (would be a malformed
        // range field) fails the `0..alertMaxM` lower bound and must never
        // enter the close set, so it cannot beep. Exercises the low side
        // of the entry range check.
        val d = AlertDecider()
        val c = Clock()
        val bogus = Vehicle(id = 1, distanceM = -3, speedMs = 5f)
        d.decide(listOf(bogus), alertMax, c.tick())
        assertEquals(AlertDecider.Event.None, d.decide(listOf(bogus), alertMax, c.tick()))
    }

    @Test fun `prev-close track with a negative distance this frame drops out`() {
        // A track that WAS in range last frame (so its id is in
        // prevCloseRaw) but reports a negative distance this frame must
        // fail the band's RHS range on the lower bound and leave the close
        // set. Exercises the `distanceM in 0..(alertMax + band)` low-bound
        // leg with the id-in-prevCloseRaw branch already taken.
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 20)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 20)), alertMax, c.tick()))
        // id 1 is in prevCloseRaw, but distance -3 fails `-3 >= 0`, so the
        // band cannot retain it -> drops out, clear-grace starts.
        assertEquals(
            AlertDecider.Event.None,
            d.decide(listOf(Vehicle(id = 1, distanceM = -3, speedMs = 5f)), alertMax, c.tick()),
        )
        assertEquals(
            graceThenClear,
            c.frames(2000) { d.decide(listOf(Vehicle(id = 1, distanceM = -3, speedMs = 5f)), alertMax, it) },
        )
    }

    @Test fun `track in prev-close-raw beyond the exit band drops out`() {
        // A car that was in range last frame (in prevCloseRaw) but whose
        // distance this frame exceeds alertMax + band fails the RHS of the
        // close filter and leaves the set, starting the clear-grace. After
        // the grace a Clear fires. Pins the RHS-false leg of the exit band.
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 20)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 20)), alertMax, c.tick()))
        // alertMax 21 + band 2 = 23, so 24 m is the first distance past it.
        // id IS in prevCloseRaw so the RHS is evaluated and is false ->
        // excluded.
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 24)), alertMax, c.tick()))
        assertEquals(graceThenClear, c.frames(2000) { d.decide(listOf(car(1, 24)), alertMax, it) })
    }

    // ── beepPending surviving the stable set emptying mid-cooldown ───────

    @Test fun `pending beep is dropped when the stable set empties before cooldown`() {
        // A trigger sets beepPending, but the cooldown isn't done yet. When
        // the close set then empties before the cooldown elapses, the frame
        // must still yield None - a stale pending beep is never emitted onto a
        // road that has already cleared. (At this frame the cooldown-not-done
        // leg short-circuits first; the empty-stable-set isNotEmpty leg is
        // isolated by the companion test below.)
        // Pinned to NONE: under the default ALL the tier raise fires the same
        // frame and never pends, so this pending-then-emptied path is only
        // reachable in NONE mode.
        val d = AlertDecider(minBeepGapMs = 700L, escalationBypass = EscalationCooldownBypass.NONE)
        val c = Clock()
        // Car closes from far to mid quickly: first Beep(1), then a tier
        // raise sets beepPending again while still in cooldown.
        d.decide(listOf(car(1, 18)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 18)), alertMax, c.tick()))
        // Tier raise to mid third, but within the 700 ms cooldown -> pending,
        // suppressed.
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        // Car vanishes while still inside the cooldown. beepPending is still
        // set but the cooldown isn't done, so the gate yields None before the
        // empty stable set even matters.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
    }

    @Test fun `pending beep with cooldown done but empty stable set yields None`() {
        // Complements the test above for the `stableTids.isNotEmpty()` leg
        // of the beep gate: here beepPending AND cooldownDone are both TRUE
        // but the close set is empty on this frame, so the beep gate's
        // isNotEmpty leg short-circuits to None (and the freshly-opened
        // clear-grace has not yet elapsed). A stale pending beep is never
        // emitted onto an already-empty road.
        // Pinned to NONE: under the default ALL the tier raise fires the same
        // frame and never pends, so this pending-then-emptied path is only
        // reachable in NONE mode.
        val d = AlertDecider(minBeepGapMs = 700L, escalationBypass = EscalationCooldownBypass.NONE)
        val c = Clock()
        d.decide(listOf(car(1, 18)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 18)), alertMax, c.tick()))
        // Tier raise within cooldown -> beepPending set, suppressed.
        assertEquals(AlertDecider.Event.None, d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        // Cooldown now elapses while the car vanishes the same frame.
        c.jump(700)
        // beepPending still set, cooldownDone true, but stable set empty:
        // gate yields None. The clear-grace only just started this frame,
        // so no Clear yet either.
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
    }

    @Test fun `returning vehicle cancels a pending clear and stays silent`() {
        // Pins the BEHAVIOUR: a car returning within the clear-grace must cancel
        // the pending Clear and stay silent - the latch must survive (no Clear,
        // no re-beep), and no Clear may fire even after the original grace window
        // would have elapsed. The latch is what suppresses the re-beep.
        //
        // The cancel works because the Clear is gated on raw presence
        // (behindPresent): the instant the car is back in range, behindPresent is
        // true, which forces clearPending = false before the clearGraceElapsed
        // predicate runs. The surviving firedTier latch then keeps the
        // returning car silent (no re-beep at the same tier).
        val d = AlertDecider(minBeepGapMs = 700L) // clearGraceMs default 2000
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        // Drop out at t=200: clear-grace pends (clearPending true).
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        // Same car returns within the grace and stays for 2 s of frames.
        // behindPresent true -> clearPending is reset; no Clear, and the
        // surviving latch keeps it silent.
        assertEquals(List(20) { AlertDecider.Event.None }, c.frames(2000) { d.decide(listOf(car(1, 10)), alertMax, it) })
        // It leaves at t=2300 and the grace counts from there, so the Clear
        // lands at 4300: the pending Clear was cancelled, not merely deferred.
        // One left pending since t=200 would chime on the first empty frame.
        assertEquals(
            List(20) { AlertDecider.Event.None } + AlertDecider.Event.Clear,
            c.frames(2100) { d.decide(emptyList(), alertMax, it) },
        )
    }

    // ── a gap in the frames restarts the clear grace ─────────────────────
    //
    // The grace stands for 2 s of frames reporting an empty road. A gap
    // between frames longer than 800 ms is not that, so the frame that ends it
    // starts the grace again.

    /** A car heard at 10 m leaves: the grace begins on the empty frame at
     *  t=200, then empty frames run on to t=1000 with no Clear. */
    private fun deciderWithAPendingClear(c: Clock, onGateEvent: (String) -> Unit = {}): AlertDecider {
        val d = AlertDecider(onGateEvent = onGateEvent)
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        assertEquals(List(8) { AlertDecider.Event.None }, c.frames(800) { d.decide(emptyList(), alertMax, it) })
        return d
    }

    @Test fun `a gap of exactly the bound does not restart the grace`() {
        val c = Clock()
        val d = deciderWithAPendingClear(c)
        // Frames at 1000 and 1800: the grace from t=200 runs out at 2200.
        c.jump(700)
        assertEquals(
            List(4) { AlertDecider.Event.None } + AlertDecider.Event.Clear,
            c.frames(500) { d.decide(emptyList(), alertMax, it) },
        )
    }

    @Test fun `a gap one millisecond over the bound restarts the grace`() {
        val c = Clock()
        val d = deciderWithAPendingClear(c)
        // Frames at 1000 and 1801: the grace starts again at 1801 and runs
        // out at 3801, not at 2201.
        c.jump(701)
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it) })
    }

    @Test fun `gaps each within the bound do not add up to a restart`() {
        // Frames at 900, 1600 and 2300 after the grace began at 200: 2.1 s of
        // 700 ms gaps, each inside the bound, so the Clear lands at 2300.
        val c = Clock()
        val d = AlertDecider()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        assertEquals(
            List(3) { AlertDecider.Event.None } + AlertDecider.Event.Clear,
            listOf(200L, 900L, 1_600L, 2_300L).map { d.decide(emptyList(), alertMax, it) },
        )
    }

    private fun restartLines(lines: List<String>) = lines.filter { it.startsWith("# gate clear-restart") }

    @Test fun `a restart is logged once with the gap that caused it`() {
        val lines = mutableListOf<String>()
        val c = Clock()
        val d = deciderWithAPendingClear(c) { lines += it }
        c.jump(1400)
        d.decide(emptyList(), alertMax, c.tick())
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it) })
        assertEquals(listOf("# gate clear-restart gap_ms=1500"), restartLines(lines))
    }

    @Test fun `no restart is logged at exactly the bound, on a steady stream, or for a grace that begins after a gap`() {
        val atBound = mutableListOf<String>()
        val c = Clock()
        val d = deciderWithAPendingClear(c) { atBound += it }
        c.jump(700)
        d.decide(emptyList(), alertMax, c.tick())
        assertEquals(emptyList<String>(), restartLines(atBound))

        val steady = mutableListOf<String>()
        val c2 = Clock()
        val d2 = deciderWithAPendingClear(c2) { steady += it }
        assertEquals(List(11) { AlertDecider.Event.None } + AlertDecider.Event.Clear, c2.frames(1200) { d2.decide(emptyList(), alertMax, it) })
        assertEquals(emptyList<String>(), restartLines(steady))

        // The car is there until the gap, so the grace starts on the frame
        // that ends it and nothing is restarted.
        val afterGap = mutableListOf<String>()
        val c3 = Clock()
        val d3 = AlertDecider(onGateEvent = { afterGap += it })
        d3.decide(listOf(car(1, 10)), alertMax, c3.tick())
        assertEquals(AlertDecider.Event.Beep(2), d3.decide(listOf(car(1, 10)), alertMax, c3.tick()))
        c3.jump(1400)
        d3.decide(emptyList(), alertMax, c3.tick())
        assertEquals(emptyList<String>(), restartLines(afterGap))
    }

    @Test fun `a car inside the restarted grace cancels the all-clear`() {
        val c = Clock()
        val d = deciderWithAPendingClear(c)
        c.jump(1400)
        // After the gap: 1 s of empty frames, a car for three frames, then
        // empty frames again from t=3800.
        val events = c.frames(1000) { d.decide(emptyList(), alertMax, it) } +
            c.frames(300) { d.decide(listOf(car(2, 18)), alertMax, it) } +
            c.frames(1900) { d.decide(emptyList(), alertMax, it) }
        assertFalse("no all-clear while the car was there or since: $events", AlertDecider.Event.Clear in events)
        // The grace counts from the car leaving, so it runs out at 5800.
        assertEquals(
            listOf(AlertDecider.Event.None, AlertDecider.Event.Clear),
            c.frames(200) { d.decide(emptyList(), alertMax, it) },
        )
    }

    @Test fun `a gap with a car behind leaves its beeps and its later all-clear as they were`() {
        // Nothing is pending while the car is there, so the gap moves nothing.
        val c = Clock()
        val d = AlertDecider()
        d.decide(listOf(car(1, 18)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(1), d.decide(listOf(car(1, 18)), alertMax, c.tick()))
        c.jump(1400)
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        assertEquals(AlertDecider.Event.None, d.decide(emptyList(), alertMax, c.tick()))
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it) })
    }

    @Test fun `an urgent after a gap that restarted the grace sounds on its second frame`() {
        val c = Clock()
        val d = stationaryDecider(c)
        // A slow car in range, so a Clear is pending once it leaves at t=2400.
        repeat(3) { d.decide(listOf(closingCar(1, 10, -1f)), alertMax, c.tick(), bikeSpeedMs = 0f) }
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        c.jump(1400)
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 0f)
        val fast = closingCar(id = 2, distanceM = 15, speedMs = -8f)
        val first = d.decide(listOf(fast), alertMax, c.tick(), bikeSpeedMs = 0f)
        assertEquals(AlertDecider.Event.None, first)
        assertUrgent(d.decide(listOf(fast), alertMax, c.tick(), bikeSpeedMs = 0f))
    }

    // ── turn-aware clear deferral ────────────────────────────────────
    //
    // Cornering sweeps the radar's rear cone off every followed car; the
    // tracks drop mid-turn and reacquire seconds later under NEW tids.
    // While TurnStateDecider reports TURNING with a close episode live,
    // the pending Clear is cancelled (an empty frame mid-corner is a
    // blackout, not an empty road). On the first HOLD frame with the road
    // still reading empty an adaptive tail extends the deferral by the
    // follower's catch-up time - last-seen distance over rider speed,
    // clamped to TURN_TAIL_MIN_MS..TURN_TAIL_MAX_MS. Beeps are NOT gated
    // on the turn state: a reacquired follower beeps again by design.

    @Test fun `turn blackout does not fire Clear while turning`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        // Tracks vanish mid-turn. 5 s of empty frames, way past the normal
        // grace, still no Clear.
        assertEquals(
            List(50) { AlertDecider.Event.None },
            c.frames(5000) { d.decide(emptyList(), alertMax, it, turnState = TURNING) },
        )
    }

    @Test fun `adaptive tail clamps to the minimum for a close follower at speed`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 8)), alertMax, c.tick(), bikeSpeedMs = 6f)
        assertEquals(
            AlertDecider.Event.Beep(2),
            d.decide(listOf(car(1, 8)), alertMax, c.tick(), bikeSpeedMs = 6f),
        )
        // Corner blackout, then straightening with the road still empty:
        // 8 m / 6 m/s = 1.3 s, clamped up to TURN_TAIL_MIN_MS (3 s).
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 6f, turnState = TURNING)
        d.decide(emptyList(), alertMax, c.tick(), bikeSpeedMs = 6f, turnState = HOLD) // anchor at 300
        // The tail runs to 3300, where the grace arms, and the Clear lands
        // 2 s later at 5300. The raw 1.3 s tail would arm it at 1700 and
        // chime at 3700.
        assertEquals(
            List(49) { AlertDecider.Event.None } + AlertDecider.Event.Clear,
            c.frames(5000) { d.decide(emptyList(), alertMax, it, bikeSpeedMs = 6f, turnState = HOLD) },
        )
    }

    @Test fun `adaptive tail is capped for a far follower and slow rider`() {
        val d = AlertDecider()
        val c = Clock()
        val alertMax30 = 30
        d.decide(listOf(car(1, 25)), alertMax30, c.tick(), bikeSpeedMs = 2f)
        assertEquals(
            AlertDecider.Event.Beep(1),
            d.decide(listOf(car(1, 25)), alertMax30, c.tick(), bikeSpeedMs = 2f),
        )
        d.decide(emptyList(), alertMax30, c.tick(), bikeSpeedMs = 2f, turnState = TURNING)
        // Anchor: 25 m / 2 m/s = 12.5 s, capped at TURN_TAIL_MAX_MS (10 s).
        // Post-anchor frames drop back to IDLE: the anchored tail must run
        // to completion even though the HOLD state ended.
        d.decide(emptyList(), alertMax30, c.tick(), bikeSpeedMs = 2f, turnState = HOLD) // anchor at 300
        // The 10 s cap ends the tail at 10300, where the grace arms, and the
        // Clear lands at 12300. An uncapped 12.5 s tail would arm it at
        // 12800 and chime at 14800.
        assertEquals(
            List(119) { AlertDecider.Event.None } + AlertDecider.Event.Clear,
            c.frames(12_000) { d.decide(emptyList(), alertMax30, it, bikeSpeedMs = 2f) },
        )
    }

    @Test fun `returning follower cancels the tail and a later departure clears normally`() {
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        d.decide(emptyList(), alertMax, c.tick(), turnState = TURNING)
        // Anchor with no speed signal: the TURN_TAIL_MIN_SPEED_MS floor
        // sizes the tail, 10 m / 1.5 m/s = 6.7 s.
        d.decide(emptyList(), alertMax, c.tick(), turnState = HOLD)
        // The follower reappears mid-tail under a fresh tid: the tail is
        // cancelled and the reacquisition beeps, still in the post-turn hold.
        // The re-beep is intended: it re-anchors the rider after the corner.
        d.decide(listOf(car(9, 10)), alertMax, c.tick(), turnState = HOLD)
        assertEquals(
            AlertDecider.Event.Beep(2),
            d.decide(listOf(car(9, 10)), alertMax, c.tick(), turnState = HOLD),
        )
        // It then genuinely leaves on the straight: the Clear fires after
        // the normal grace, well before the cancelled 6.7 s tail would
        // have allowed.
        d.decide(emptyList(), alertMax, c.tick())
        assertEquals(graceThenClear, c.frames(2000) { d.decide(emptyList(), alertMax, it) })
    }

    @Test fun `turn states never gate beeps for a fresh episode`() {
        val d = AlertDecider()
        val c = Clock()
        // Rider corners with an empty road; a new car appears while still
        // in the post-turn window. Nothing to defer - normal beep.
        d.decide(emptyList(), alertMax, c.tick(), turnState = TURNING)
        d.decide(listOf(car(1, 10)), alertMax, c.tick(), turnState = HOLD)
        assertEquals(
            AlertDecider.Event.Beep(2),
            d.decide(listOf(car(1, 10)), alertMax, c.tick(), turnState = HOLD),
        )
    }

    @Test fun `urgent approach fires during a turn`() {
        // The turn logic touches only the clear path; the imminent-impact
        // override must fire mid-corner and on the way out of it, for a
        // stopped rider and a slow-moving one.
        for (turn in listOf(TURNING, HOLD)) {
            for ((riderMs, closingMs) in listOf(0f to 7f, 4f to 11f)) {
                val d = AlertDecider()
                val c = Clock(dtMs = 300L)
                fun decide(v: Vehicle, state: TurnStateDecider.State) = d.decide(listOf(v), alertMax, c.tick(), bikeSpeedMs = riderMs, turnState = state)
                decide(car(1, 10), TurnStateDecider.State.IDLE)
                assertEquals(AlertDecider.Event.Beep(2), decide(car(1, 10), TurnStateDecider.State.IDLE))
                c.jump(2500)
                // The second sighting is the first that can sound.
                decide(closingCar(9, 6, -closingMs), turn)
                val ev = decide(closingCar(9, 5, -closingMs), turn)
                assertTrue(
                    "rider at $riderMs m/s, $turn: $ev",
                    ev is AlertDecider.Event.UrgentApproach && ev.viaMovingPath == (riderMs > 0f),
                )
            }
        }
    }

    @Test fun `null-speed tail uses the speed floor and runs to the derived length`() {
        // With no speed signal the TURN_TAIL_MIN_SPEED_MS floor (1.5 m/s)
        // sizes the tail: 10 m / 1.5 = 6.67 s. Pins the floor constant - a
        // silent change to it moves the Clear across the probes below.
        val d = AlertDecider()
        val c = Clock()
        d.decide(listOf(car(1, 10)), alertMax, c.tick())
        assertEquals(AlertDecider.Event.Beep(2), d.decide(listOf(car(1, 10)), alertMax, c.tick()))
        d.decide(emptyList(), alertMax, c.tick(), turnState = TURNING)
        d.decide(emptyList(), alertMax, c.tick(), turnState = HOLD) // anchor at 300: 6.67 s
        // The tail ends at 6966, so the grace arms on the frame at 7000 and
        // the Clear lands at 9000. A 3 s min-clamped tail would chime at 5300.
        assertEquals(
            List(86) { AlertDecider.Event.None } + AlertDecider.Event.Clear,
            c.frames(8700) { d.decide(emptyList(), alertMax, it) },
        )
    }
}
