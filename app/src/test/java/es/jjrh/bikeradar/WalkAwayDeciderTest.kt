// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test

class WalkAwayDeciderTest {

    private val config = WalkAwayDecider.Config(
        enabled = true,
        thresholdMs = 30_000L,
    )

    private fun input(
        nowMs: Long = 10 * 60_000L,
        config: WalkAwayDecider.Config = this.config,
        radarConnected: Boolean = false,
        radarOffSinceMs: Long? = 0L,
        dashcamHeardAtMs: Long = nowMs - 5_000L,
        dashcamSwitchedOff: Boolean = false,
        alarmSwitchedOff: Boolean = false,
        armed: Boolean = true,
        sessionTotalRadarConnectedMs: Long = 5 * 60_000L,
        lastFireMs: Long? = null,
        dismissedForEpisode: Boolean = false,
    ) = WalkAwayDecider.Input(
        nowMs = nowMs,
        config = config,
        radarConnected = radarConnected,
        radarOffSinceMs = radarOffSinceMs,
        dashcamHeardAtMs = dashcamHeardAtMs,
        dashcamSwitchedOff = dashcamSwitchedOff,
        alarmSwitchedOff = alarmSwitchedOff,
        armed = armed,
        sessionTotalRadarConnectedMs = sessionTotalRadarConnectedMs,
        lastFireMs = lastFireMs,
        dismissedForEpisode = dismissedForEpisode,
    )

    // ── happy path ───────────────────────────────────────────────────────────

    @Test fun `fires when all gates pass`() {
        assertEquals(WalkAwayDecider.Action.FIRE, WalkAwayDecider.decide(input()))
    }

    // ── feature toggle ───────────────────────────────────────────────────────

    @Test fun `disabled config is a no-op`() {
        val disabled = input(config = config.copy(enabled = false))
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(disabled))
    }

    // ── threshold gate ───────────────────────────────────────────────────────

    @Test fun `does not fire before threshold elapsed`() {
        val tooSoon = input(radarOffSinceMs = 10 * 60_000L - 10_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(tooSoon))
    }

    @Test fun `fires exactly at threshold`() {
        val atThreshold = input(radarOffSinceMs = 10 * 60_000L - 30_000L)
        assertEquals(WalkAwayDecider.Action.FIRE, WalkAwayDecider.decide(atThreshold))
    }

    // ── radar state gates ────────────────────────────────────────────────────

    @Test fun `does not fire while radar is connected`() {
        val connected = input(radarConnected = true)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(connected))
    }

    @Test fun `does not fire when radar has never been off`() {
        val neverOff = input(radarOffSinceMs = null, radarConnected = false)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(neverOff))
    }

    // ── cold-start grace ─────────────────────────────────────────────────────

    @Test fun `does not fire before cold-start grace is satisfied`() {
        val coldStart = input(sessionTotalRadarConnectedMs = 1_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(coldStart))
    }

    // ── dashcam gates ────────────────────────────────────────────────────────

    @Test fun `does not fire when armed=false (BLANK state — rider has packed up)`() {
        // The state-machine BLANK transition (armed=false during an
        // off-episode) means the rider has clearly powered things
        // down — alarm permanently disarmed for this off-episode
        // regardless of whether the dashcam comes back. See the
        // WalkAwayDecider class KDoc for the full state-machine
        // semantics.
        val packedUp = input(armed = false)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(packedUp))
    }

    @Test fun `does not fire if the dashcam was last heard over 20 s ago`() {
        val now = 10 * 60_000L
        assertEquals(WalkAwayDecider.Action.FIRE, WalkAwayDecider.decide(input(nowMs = now, dashcamHeardAtMs = now - 20_000L)))
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(input(nowMs = now, dashcamHeardAtMs = now - 20_001L)))
    }

    @Test fun `a switched-off dashcam does not fire however recent its last read`() {
        // Every other gate green, the read 5 s old.
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(input(dashcamSwitchedOff = true)))
    }

    // ── rate limit ───────────────────────────────────────────────────────────

    @Test fun `does not refire inside rate limit window`() {
        val now = 10 * 60_000L
        val recentFire = input(nowMs = now, lastFireMs = now - 60_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(recentFire))
    }

    @Test fun `can refire after rate limit window`() {
        val now = 20 * 60_000L
        val oldFire = input(
            nowMs = now,
            radarOffSinceMs = now - 60_000L,
            lastFireMs = now - 6 * 60_000L, // 6 min ago, past 5-min rate limit
        )
        assertEquals(WalkAwayDecider.Action.FIRE, WalkAwayDecider.decide(oldFire))
    }

    // ── dismissal ────────────────────────────────────────────────────────────

    @Test fun `does not fire while dismissed for episode`() {
        val dismissed = input(dismissedForEpisode = true)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(dismissed))
    }

    // ── a fired alarm ────────────────────────────────────────────────────────

    @Test fun `a fire long ago with the dashcam still heard sounds again`() {
        // No time limit: it repeats at the rate limit until the rider
        // dismisses it or the dashcam goes.
        val now = 60 * 60_000L
        val longAgo = input(nowMs = now, radarOffSinceMs = now - 50 * 60_000L, lastFireMs = now - 45 * 60_000L)
        assertEquals(WalkAwayDecider.Action.FIRE, WalkAwayDecider.decide(longAgo))
    }

    @Test fun `switching the dashcam off inside the rate limit still stops it`() {
        val now = 11 * 60_000L
        val justFired = input(nowMs = now, lastFireMs = now - 2_000L, dashcamHeardAtMs = now - 3_000L, dashcamSwitchedOff = true)
        assertEquals(WalkAwayDecider.Action.AUTO_DISMISS_SWITCHED_OFF, WalkAwayDecider.decide(justFired))
    }

    @Test fun `a switched-off dashcam long unheard is named as switched off`() {
        // Both reasons hold; the rider's own act is the one recorded.
        val now = 20 * 60_000L
        val both = input(nowMs = now, lastFireMs = now - 11 * 60_000L, dashcamHeardAtMs = now - 60_000L, dashcamSwitchedOff = true)
        assertEquals(WalkAwayDecider.Action.AUTO_DISMISS_SWITCHED_OFF, WalkAwayDecider.decide(both))
    }

    @Test fun `an alarm switched off by the rider stops, inside the rate limit too`() {
        val now = 11 * 60_000L
        val off = input(nowMs = now, config = config.copy(enabled = false), lastFireMs = now - 2_000L, alarmSwitchedOff = true)
        assertEquals(WalkAwayDecider.Action.AUTO_DISMISS_SETTING, WalkAwayDecider.decide(off))
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(off.copy(lastFireMs = null)))
    }

    @Test fun `an alarm switched off by the rider is named as that`() {
        // Every reason to stop holds at once.
        val now = 11 * 60_000L
        val all = input(
            nowMs = now,
            config = config.copy(enabled = false),
            lastFireMs = now - 60_000L,
            dashcamHeardAtMs = now - 21_000L,
            dashcamSwitchedOff = true,
            alarmSwitchedOff = true,
        )
        assertEquals(WalkAwayDecider.Action.AUTO_DISMISS_SETTING, WalkAwayDecider.decide(all))
    }

    @Test fun `a hold that is not the rider's leaves a fired alarm sounding`() {
        val now = 11 * 60_000L
        val held = input(nowMs = now, config = config.copy(enabled = false), lastFireMs = now - 2_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(held))
    }

    @Test fun `auto-dismisses when dashcam goes silent after a fire`() {
        // A fired alarm whose dashcam has gone unheard for over 20 s stops
        // at once.
        val now = 11 * 60_000L
        val firedThenSilenced = input(
            nowMs = now,
            lastFireMs = now - 60_000L,
            dashcamHeardAtMs = now - 21_000L,
        )
        assertEquals(WalkAwayDecider.Action.AUTO_DISMISS_NOT_HEARD, WalkAwayDecider.decide(firedThenSilenced))
        val stillHeard = input(nowMs = now, lastFireMs = now - 60_000L, dashcamHeardAtMs = now - 20_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(stillHeard))
    }

    @Test fun `a late wake gives a sounding alarm the window again, but never a fire`() {
        // The unheard time counts from a wake later than the last hearing, so
        // the probe's next read can land first; a fire still needs a hearing.
        val now = 11 * 60_000L
        val woke = input(nowMs = now, lastFireMs = now - 60_000L, dashcamHeardAtMs = now - 200_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(woke.copy(dashcamUnheardFromMs = now - 20_000L)))
        assertEquals(WalkAwayDecider.Action.AUTO_DISMISS_NOT_HEARD, WalkAwayDecider.decide(woke.copy(dashcamUnheardFromMs = now - 20_001L)))
        val unfired = input(nowMs = now, dashcamHeardAtMs = now - 200_000L)
        assertEquals(WalkAwayDecider.Action.NONE, WalkAwayDecider.decide(unfired.copy(dashcamUnheardFromMs = now)))
    }
}
