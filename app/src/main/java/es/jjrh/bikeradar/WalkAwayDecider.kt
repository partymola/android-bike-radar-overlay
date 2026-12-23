// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Pure-JVM decision engine for the "rider walked away, dashcam still
 * on the bike" alarm. Given the current state + config, returns the
 * action the service should take right now.
 *
 * Scenario being caught: the rider finishes a ride, turns off the
 * radar (or unclips it from the seatpost and takes it with them), and
 * walks off leaving the dashcam still mounted and recording. The
 * rider has the phone, so a local notification with sound + vibration
 * is the correct channel.
 *
 * **State-machine framing**:
 *
 *   IDLE        -- radar streaming, riding. No leave-behind possible.
 *   ARMED       -- radar just disconnected, dashcam still seen as alive.
 *                  This is the only state in which FIRE can be returned.
 *   BLANK       -- radar still off but dashcam switched off, or unheard long
 *                  enough that the rider is judged to have intentionally
 *                  packed up (or the kit died). No alarm possible until
 *                  the radar streams again on a new ride; subsequent
 *                  off-events from this state will only re-arm via the
 *                  next IDLE -> ARMED transition.
 *
 * Transitions:
 *   IDLE  -> ARMED : on radar disconnect (caller stamps), unless the radar
 *                    showed riding just before it.
 *   ARMED -> BLANK : caller observed dashcam switched off
 *                    ([Input.dashcamSwitchedOff]), or unheard for
 *                    [Config.dashcamFreshMs], with radar still off.
 *   ARMED -> IDLE  : radar streams again (next ride begins).
 *   BLANK -> IDLE  : radar streams again (caller resets `armed` to true on
 *                    the next disconnect, NOT on advert returns within
 *                    the same off-episode).
 *
 * The state machine is OWNED BY THE CALLER (`RadarLinkCoordinator`); this
 * decider just receives `armed` as a single boolean each tick and uses
 * it as the master gate. That keeps the state-management logic
 * (timestamp tracking, advert observation) co-located with the live
 * BLE state in the coordinator, while the FIRE and auto-dismiss decision rules
 * stay JVM-pure for testability.
 *
 * The decider is stateless; the caller owns all mutable fields and
 * passes them in via [Input]. That matches the project's existing
 * testable-decider pattern (see `DashcamStatusDeriver`).
 */
object WalkAwayDecider {

    enum class Action {
        /** Nothing to do this tick. */
        NONE,

        /** Post the walk-away notification. The caller must record the
         *  fire timestamp on its own state so the rate limit and auto-
         *  dismiss gates work on the next tick. */
        FIRE,

        /** Cancel a fired alarm: the dashcam was switched off. */
        AUTO_DISMISS_SWITCHED_OFF,

        /** Cancel a fired alarm: the dashcam has not been heard for
         *  [Config.dashcamFreshMs]. */
        AUTO_DISMISS_NOT_HEARD,

        /** Cancel a fired alarm: the rider no longer wants it
         *  ([Input.alarmSwitchedOff]). */
        AUTO_DISMISS_SETTING,
    }

    data class Config(
        /** False: nothing fires, and a fired alarm stops only on
         *  [Input.alarmSwitchedOff]. It also covers holds that are not the
         *  rider's, which must not cut a sounding alarm short
         *  (`RadarLinkCoordinatorTest.aCameraWhoseNameCannotBeResolvedDoesNotStopTheAlarm`). */
        val enabled: Boolean,
        /** Continuous radar-off duration required before firing. */
        val thresholdMs: Long,
        /** Minimum session-total time the radar has streamed before the
         *  decider is allowed to fire. Prevents alarms during the
         *  first few seconds after service start, where the radar is
         *  still going through the enabling sequence. */
        val coldStartRadarMs: Long = COLD_START_RADAR_MS,
        /** No new fire within this window after a previous fire. Past it, a
         *  dashcam still heard sounds again, until the rider dismisses it
         *  (`DashcamHeardWindowTest`). */
        val rateLimitMs: Long = RATE_LIMIT_MS,
        /** How long after the dashcam was last heard it still counts as on.
         *  The probe re-reads an armed episode's camera inside it
         *  ([DashcamProbe.ARMED_REFRESH_MS]). */
        val dashcamFreshMs: Long = DASHCAM_FRESH_MS,
    )

    data class Input(
        val nowMs: Long,
        val config: Config,
        /** True while the radar is sending data (`RadarLinkState.radarStreaming`),
         *  not merely while its link is open: a radar failing its handshake
         *  must not hold the alarm off
         *  (`RadarLinkCoordinatorTest.aFailingAttemptDoesNotHoldOffTheWalkAwayAlarm`). */
        val radarConnected: Boolean,
        /** Monotonic timestamp the current off-episode began. Null if
         *  the radar is currently streaming or has never been off
         *  this session. */
        val radarOffSinceMs: Long?,
        /** Monotonic instant the dashcam was last heard
         *  (`RadarLinkCoordinator.dashcamHeardAtMs`). A FIRE needs a hearing
         *  within [Config.dashcamFreshMs]. */
        val dashcamHeardAtMs: Long,
        /** Where a fired alarm's unheard time counts from: [dashcamHeardAtMs],
         *  or a later wake from a sleep both loops slept through, so the
         *  probe's next read can land first. Past [Config.dashcamFreshMs] of
         *  it the alarm stops at once ([Action.AUTO_DISMISS_NOT_HEARD],
         *  `DashcamHeardWindowTest.aLateWakeAfterTheAlarmSoundedDoesNotEndIt`). */
        val dashcamUnheardFromMs: Long = dashcamHeardAtMs,
        /** [RadarLinkState.dashcamSwitchedOffMac] names the selected
         *  dashcam (that field lists what clears it): it counts as off,
         *  however recent its last read. No default, so no caller can
         *  forget it and count a switched-off camera as on. */
        val dashcamSwitchedOff: Boolean,
        /** The rider switched this alarm or the camera off in the app, or
         *  cleared the pick. Never a hold of the app's own: it stops a
         *  sounding alarm. */
        val alarmSwitchedOff: Boolean,
        /** Master leave-behind state-machine bit, owned by the caller.
         *
         *  Semantics:
         *
         *    IDLE   (armed=false): radar streaming, riding. No leave-
         *           behind possible.
         *    ARMED  (armed=true): radar just disconnected with the
         *           dashcam still alive on the bike. FIRE is gated on
         *           this state.
         *    BLANK  (armed=false): radar still off but the rider has
         *           clearly packed up: dashcam switched off, or unheard
         *           for over dashcamFreshMs since radar disconnect. The rider
         *           has done something deliberate (turned the camera
         *           off, the kit died, etc.) so this off-episode is
         *           NOT a leave-behind risk. Stays BLANK until the
         *           radar streams again (next ride) and then
         *           disconnects.
         *
         *  Caller transitions:
         *    IDLE  -> ARMED : on radar disconnect (`markDisconnected`).
         *    ARMED -> BLANK : when the dashcam is switched off, or goes
         *                     unheard for longer than the freshness window
         *                     since the later of the drop and its last
         *                     hearing, during the tick
         *                     (see `RadarLinkCoordinator.tickWalkAwayState`).
         *    ARMED -> IDLE  : on the radar's first frame (`markConnected`).
         *    BLANK -> IDLE  : on the radar's first frame.
         *
         *  Critically: `armed` does NOT re-flip to true mid-off-
         *  episode even if the dashcam comes back. A rider turning
         *  the camera back on between rides should not re-arm the
         *  alarm. Re-arming requires the next radar power-on/off
         *  cycle. */
        val armed: Boolean,
        /** Running total of how long the radar has streamed this
         *  session. */
        val sessionTotalRadarConnectedMs: Long,
        /** Monotonic timestamp of the last FIRE event, or null if no
         *  fire has happened this session. */
        val lastFireMs: Long?,
        /** True when the user dismissed the last fire and the decider
         *  must not re-fire until the radar streams again (which clears
         *  this flag on the caller's side). */
        val dismissedForEpisode: Boolean,
    )

    fun decide(i: Input): Action {
        val c = i.config
        // First, so the stop is not put down to the camera, which also reads
        // as unheard once it is no longer the rider's
        // (`an alarm switched off by the rider is named as that`).
        if (i.lastFireMs != null && i.alarmSwitchedOff) return Action.AUTO_DISMISS_SETTING
        if (!c.enabled) return Action.NONE

        // A fired alarm whose reason is gone stops at once: the
        // dashcam switched off, or not heard for dashcamFreshMs.
        // Ahead of the rate limit, and switched off ahead of not heard
        // (`a switched-off dashcam long unheard is named as switched off`).
        if (i.lastFireMs != null && i.dashcamSwitchedOff) {
            return Action.AUTO_DISMISS_SWITCHED_OFF
        }
        if (i.lastFireMs != null && i.nowMs - i.dashcamUnheardFromMs > c.dashcamFreshMs) {
            return Action.AUTO_DISMISS_NOT_HEARD
        }

        // Rate limit: no second fire within the window.
        if (i.lastFireMs != null && i.nowMs - i.lastFireMs < c.rateLimitMs) {
            return Action.NONE
        }

        // User dismissed this episode via the notification action;
        // don't refire until the caller clears the flag when the radar
        // streams again.
        if (i.dismissedForEpisode) return Action.NONE

        // ── State-machine master gate ─────────────────────────────────
        // FIRE is only legal in the ARMED state. The state-machine
        // logic (IDLE -> ARMED -> BLANK -> IDLE) lives in
        // RadarLinkCoordinator; this decider treats `armed` as the master
        // gate. The BLANK state (armed=false mid-off-episode) blocks
        // a spurious alarm when the rider turns the camera back on
        // between rides without first powering the radar on. Re-arm
        // is via the radar streaming again only.
        if (!i.armed) return Action.NONE

        // Radar must be currently off, and off for long enough.
        if (i.radarConnected) return Action.NONE
        val off = i.radarOffSinceMs ?: return Action.NONE
        if (i.nowMs - off < c.thresholdMs) return Action.NONE

        // Cold-start grace: require a minimum session-connected time
        // before we'll ever fire. Prevents alarms during the initial
        // enabling sequence or if the app is started with the bike
        // already locked up next to a dashcam that's still on.
        if (i.sessionTotalRadarConnectedMs < c.coldStartRadarMs) return Action.NONE

        // Dashcam must currently be heard. While `armed` holds it has not
        // gone unheard for the window since the drop; this checks the
        // instant itself.
        if (i.nowMs - i.dashcamHeardAtMs > c.dashcamFreshMs) return Action.NONE
        if (i.dashcamSwitchedOff) return Action.NONE

        return Action.FIRE
    }

    /** [Config.coldStartRadarMs]'s default, which the coordinator also reads
     *  to tell whether the alarm can still sound. */
    const val COLD_START_RADAR_MS = 60_000L

    /** [Config.rateLimitMs]'s default, which the probe also reads to tell
     *  when the next repeat is due. */
    const val RATE_LIMIT_MS = 300_000L

    /** [Config.dashcamFreshMs]'s default, which the probe also reads
     *  ([DashcamProbe.REPEAT_AFTER_GATE_MS]). */
    const val DASHCAM_FRESH_MS = 20_000L
}
