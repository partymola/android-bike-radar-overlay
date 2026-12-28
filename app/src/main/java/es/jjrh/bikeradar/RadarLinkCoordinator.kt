// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * Owner of the rear-radar link state and the walk-away / radar-drop safety
 * state machine that watches it. Holds the single [RadarLinkState] StateFlow so
 * multi-field transitions are atomic against readers, and drives the
 * rider-facing outputs gated on it: the walk-away alarm, for a front camera
 * still heard after the radar went off and for a radar left on
 * ([evaluateRadarLeftOn]), and the dropped-radar audio cue + reconnecting
 * banner.
 *
 * Extracted off [BikeRadarService] so the transitions are unit-testable: the
 * service builds one of these in `onCreate`, hands it the side-effect
 * collaborators as constructor lambdas (clock, notifications, alarm, beeper,
 * capture-log writer, reconnect-banner toggle, dashcam-slug resolver, the eBike
 * snapshot reads), and routes the link-open, first-frame and disconnect edges
 * through it via [RadarLinkStateGateway], and the front camera's handshakes,
 * switch-offs and link ends via [DashcamLinkGateway]. The pure decisions live in [WalkAwayDecider],
 * [WalkAwayArmingGate], [RadarLeftOnDecider], [RadarDropDecider] and [RadarLinkVisualDecider]; this
 * class is the stateful orchestration that feeds them and fires the effects.
 *
 * The clock is injected as [clock] (monotonic `SystemClock.elapsedRealtime()` in
 * production) so tests can pin the off-instant, session-time integration and
 * re-fire cadences deterministically.
 */
internal class RadarLinkCoordinator(
    private val clock: () -> Long,
    private val prefs: Prefs,
    private val postWalkAwayNotification: () -> Unit,
    private val cancelWalkAwayNotification: () -> Unit,
    private val startWalkAwayAlarm: () -> Unit,
    private val stopWalkAwayAlarm: () -> Unit,
    private val alertBeeper: () -> AlertBeeper?,
    private val clog: (String) -> Unit,
    private val journal: (String) -> Unit,
    private val setReconnectBanner: (RadarLinkVisualDecider.LinkVisual) -> Unit,
    private val resolveDashcamSlug: () -> String?,
    // Monotonic instant the selected dashcam last answered a battery read, or
    // null. The walk-away alarm's only read-based proof the camera is on: the
    // battery bus is also stamped by sightings that involve no contact
    // (`aSightingWithNoContactIsNotHeard`).
    private val dashcamAnsweredAtMs: () -> Long?,
    private val eBikeSnapshot: () -> LiveDataSnapshot?,
    private val eBikeSnapshotAtMs: () -> Long,
    // When the eBike's own speed first confirmed the current ride, or null when it
    // shows no recent sustained ride (RidingSpeedGate). The radar-drop cue's eBike
    // confirmation: an unlocked bike is merely awake, and a garage power-on must
    // not read as a mid-ride radar failure. The instant dates a ride with no radar.
    private val eBikeRidingSinceMs: (Long) -> Long?,
    // A radar is paired for this bike (RadarSelection.hasLinkableRadar). With
    // none there is no radar to ask about, so the no-radar warning stays quiet.
    // Bluetooth off or its permission revoked also reads as none; the eBike
    // reader is down then too, so no ride is dated and nothing is lost.
    private val hasLinkableRadar: () -> Boolean,
    private val hasEBikeSignal: () -> Boolean,
    private val everSawTrack: () -> Boolean,
    private val postForgotToLock: () -> Unit,
    private val cancelForgotToLock: () -> Unit,
    private val cancelWalkAwaySnooze: () -> Unit,
    private val clearDashcamBackoff: () -> Unit,
    // Monotonic instant of the last decoded frame that showed real riding
    // activity (rider speed above walking pace), or null if none this session.
    // Sampled at the disconnect instant to confirm a radar-only rider was
    // mid-ride (radar-drop cue) and to decide whether to hold the ride wakelock.
    private val lastRidingActivityMs: () -> Long?,
    // Monotonic instant of the last frame from a range-only radar that showed a
    // vehicle, or null if none this session. The track-presence fallback's only
    // input: it stands in for rider speed on a stream that has none, and only
    // for a rider with no eBike (see [RadarDropDecider.trackActivityFreshAtDrop]).
    private val lastTrackActivityMs: () -> Long?,
    // Drop the track sighting when a reconnect starts a NEW RIDE. Load-bearing
    // once the rider stretches their traffic window past the new-ride gap
    // (30 min): beyond that it is what keeps the last vehicle of one ride from
    // confirming a drop on the next, and
    // `aNewRideDropsTheSightingEvenAtTheLongestWindow` pins it there. At the
    // default window it is depth, since the carried sighting is already outside
    // both freshness windows at any later drop.
    //
    // It does not close the case, and the residual is deliberate: after a stop
    // shorter than both that gap and the window, which is still the same ride,
    // pre-stop traffic still confirms. The 3-cue cap and the rider's own park
    // declaration bound that, which is the same bargain the whole fallback is
    // on.
    private val clearTrackActivity: () -> Unit,
    // Forget a lock the bike is no longer sending when a connect begins a
    // ride, so an earlier ride's lock cannot veto this ride's drop cue or hide
    // its banner when the bike never streams this ride
    // (`aNewRideForgetsTheLastRidesLock`,
    // `theFirstRadarForgetsAnEarlierLockEvenAfterAFailedAttempt`).
    private val forgetEBikeLock: () -> Unit,
    // A connect began a ride: the session's first, or one past the new-ride
    // gap. A reconnect inside the gap does not call it
    // (`BikeRadarServiceRideEndTest.aLevelFromEarlierInTheRideStillRaisesTheReminderAfterAStop`).
    // Defaulted for the fixtures that date no ride.
    private val onRideBegan: () -> Unit = {},
    // The radar went off or came back, with the state as that left it, in the
    // order they happened, so the ride's end sees every edge on a phone that
    // sleeps before its next tick
    // (`RideSaveServiceTest.aRadarBackAtTheRidersTimeSavesTheRideAndStartsAnotherWithNoTick`).
    // Called where the radar's frames wait for it, and on the main thread as a
    // pairing is removed, so it only hands the edge on
    // (`RideEndOffTheLinkTest.aHungSaveHoldsNoFrameOfAReconnect`,
    // `aPairingRemovedWritesNothingOnTheMainThread`).
    private val onRadarEdge: (RadarLinkState) -> Unit = {},
    // Wake the walk-away tick loop out of its delay so it runs at once: at the
    // drop, so it flips to the fast cadence with no up-to-30 s lag on the
    // first dead-radar evaluation, and on the other edges that call it.
    private val wakeTick: () -> Unit,
    // Bounded ride wakelock for the live-ride off-episode that began at the
    // instant it is given (see [RideWakeLock]); the release leaves another
    // episode's hold.
    private val acquireRideWakeLock: (offSinceMs: Long?) -> Unit,
    private val releaseRideWakeLock: (offSinceMs: Long?) -> Unit,
    // The radar-left-on alarm's collaborators, defaulted for the fixtures that
    // do not exercise it; the service's are pinned by
    // `BikeRadarServiceWakeLockTest.aRadarLeftOnDropHoldsItsOwnWakeLock`.
    // The radar's last battery reading, by address.
    private val radarBatteryPct: (mac: String) -> Int? = { null },
    private val postRadarLeftOnNotification: (WalkAwayAlarmKind) -> Unit = {},
    // Bounded by RADAR_LEFT_ON_WAKELOCK_CAP_MS, so the 20 s check is not
    // slept through with the screen off and no Bluetooth wakeups.
    private val acquireRadarLeftOnWakeLock: () -> Unit = {},
    private val releaseRadarLeftOnWakeLock: () -> Unit = {},
    // Taken at a drop the dashcam alarm can sound for ([dashcamAlarmCanSound])
    // with a dashcam in use, and held until it sounds, the episode goes BLANK,
    // the radar is back, the rider dismisses or snoozes it, the radar-left-on
    // alarm sounds or Bluetooth goes off, so its threshold and the probe
    // re-reads are not slept through. Taken again as a snooze runs out. Capped
    // at the threshold plus WALK_AWAY_WAKELOCK_SLACK_MS; the service's are pinned by
    // `DashcamAlarmServiceTest.anArmedDropHoldsTheWalkAwayWakeLock`.
    private val acquireWalkAwayWakeLock: (capMs: Long) -> Unit = {},
    private val releaseWalkAwayWakeLock: () -> Unit = {},
    // The forgot-to-lock reminder's [WakeTimer], for a phone asleep with no
    // tick to bring it; the service's is pinned by `ForgotToLockServiceTest`.
    private val setForgotToLockTimer: (delayMs: Long, block: () -> Unit) -> Unit = { _, _ -> },
    private val cancelForgotToLockTimer: () -> Unit = {},
) : RadarLinkStateGateway,
    DashcamLinkGateway {

    private val _radarLinkState = MutableStateFlow(RadarLinkState())
    val radarLinkState: StateFlow<RadarLinkState> = _radarLinkState

    // Held over each edge's update and its [onRadarEdge], so a pairing removed
    // as the radar's first frame comes hands the two on in the order the state
    // took them; no test interleaves there.
    private val radarEdgeGate = Any()

    // Re-fire latch for the radar-drop cue, scoped to the current off-episode
    // or ride with no radar ([radarDropLatchOffSinceMs]). Single tick-loop writer
    // ([evaluateRadarDrop]); reset lazily there on radar return.
    //
    // The single-writer property is load-bearing rather than incidental. A
    // reset written from the BLE callback thread instead raced a tick that had
    // computed its decision while the radar was still down and then wrote the
    // latch straight back, resurrecting the stale acknowledgement pulse the
    // reset exists to stop. Connect edges therefore reach this latch as flags
    // on [RadarLinkState] ([RadarLinkState.newRideAtConnect],
    // [RadarLinkState.rideEndedByRider]) that the tick consumes.
    @Volatile private var radarDropLastCueMs: Long? = null

    // Cues fired this episode; caps the latch-only confirmation path and a ride
    // with no radar (RadarDropDecider.MAX_LATCH_ONLY_CUES), so neither can
    // repeat the cue forever. Reset with the lastCue latch on radar return.
    @Volatile private var radarDropCueCount = 0

    // The episode the latch above was set for: a drop's off-instant, or the
    // start of a ride with no radar. A later drop whose return no tick saw,
    // because a pause spanned it or it was shorter than one tick, gets its own
    // count and cadence, and no "back" pulse
    // (`aSecondDropInsideThePauseStartsItsOwnCues`,
    // `aDropAfterAReturnNoTickSawStartsItsOwnCues`).
    @Volatile private var radarDropLatchOffSinceMs: Long? = null

    // The grace a ride with no radar waited for its first cue, in whole
    // seconds, so a later cue's journal line names the wait that applied
    // rather than a setting changed since (`theJournalKeepsTheGraceTheFirstCueWaited`).
    @Volatile private var appliedGraceSec = 0

    // The off-instant of the drop whose held-back alert was last logged.
    @Volatile private var radarDropSuppressLoggedFor: Long? = null

    // The same for the drop last logged as spent in a pause, for the one whose
    // alert was last logged as sounding, and for the one whose alert was last
    // logged as sounding and then could not play.
    @Volatile private var radarDropPauseLoggedFor: Long? = null

    @Volatile private var radarDropSoundedLoggedFor: Long? = null

    @Volatile private var radarDropFailedLoggedFor: Long? = null

    // The number of the last cue handed to the beeper, if it gets a line when
    // it sounds, for [onRadarLostCueFailed].
    @Volatile private var lostCueLogged: Int? = null

    // Radar-activity riding confirmation, LATCHED at the disconnect instant for
    // the current off-episode: was the rider moving above walking pace within
    // the freshness window when the radar dropped, or - on a range-only radar
    // that cannot report that, for a rider with no eBike - was a vehicle
    // reported within it? The radar stops streaming after the drop, so unlike
    // the live eBike snapshot neither can be re-read per tick; both are sampled
    // once in [markDisconnected] and reset in [markConnected] on radar return.
    @Volatile private var radarActivityFreshAtDrop = false

    // The track-presence half of the same latch, kept SEPARATE so the rider's
    // Experimental toggle can be applied per tick rather than frozen at the
    // drop, and so the drop cue knows which signal it is running on. Sampled
    // and reset on the same edges as [radarActivityFreshAtDrop].
    @Volatile private var trackFreshAtDrop = false

    // Fired-once latch for the forgot-to-lock wrist haptic, scoped to the current
    // off-episode; reset in markConnected on radar return.
    @Volatile private var forgotToLockFired = false

    // Whether that reminder's timer is set. Both are written under
    // [forgotToLockGate], since the tick, the timer, the eBike's frames and the
    // radar's edges each run on a thread of their own.
    @Volatile private var forgotToLockTimerSet = false

    private val forgotToLockGate = Any()

    // The current eBike ride, dated from its first riding confirmation (or the
    // last parked tick, if later) and held through stops, so a long light
    // neither restarts the no-radar grace nor reads as the radar coming back.
    // Ended by a park, or by no ridden tick for the new-ride gap.
    // Tick-loop only, like the cue latch.
    @Volatile private var rideStartMs: Long? = null

    @Volatile private var lastRiddenTickMs: Long? = null

    // The last tick the bike or the rider said parked. A ride is dated no
    // earlier, so riding off after a short lock waits the whole grace again
    // (`aShortLockThenRidingOnWaitsTheGraceAgain`).
    @Volatile private var lastParkedMs: Long? = null

    // The cue latch belongs to a ride the radar never joined. It then survives
    // the new-ride reset at connect, so the "back" pulse answers the warning,
    // and is closed when that ride ends with the radar still down.
    @Volatile private var latchIsNoRadarRide = false

    // When the last connect attempt ended, opened or not. A gap since then no
    // longer than [connectingStretchGapMs] is one of [markLinkOpen]'s
    // conditions for continuing the connecting stretch.
    @Volatile private var lastAttemptEndedMs: Long? = null

    // The last link open and the device it was to. A stretch is one device's
    // (`anotherRadarStartsItsOwnStretch`) and ends once no link has opened
    // for the new-ride gap (`aRadarAwayLongerThanTheNewRideGapStartsAfresh`).
    @Volatile private var lastLinkOpenMs: Long? = null

    @Volatile private var lastLinkOpenMac: String? = null

    // Bluetooth is off now. A drop while it is off, or Bluetooth going off
    // during the off-episode, silences the radar-left-on alarm.
    @Volatile private var adapterOff = false

    // The last calibration change a drop made: the radar, its count before it,
    // and when. Bluetooth going off shortly after undoes it, so that radar's
    // count does not depend on whether Android reports the link's end before
    // or after the adapter (`aBluetoothOffJustAfterADropUndoesItsCount`). A
    // different radar remembered before it is not brought back; it calibrates
    // again. The drop arrives on the Bluetooth callback thread and the adapter
    // edge on the main thread, so both take [calibrationLock].
    private class CalibrationChange(val mac: String, val before: Int, val atMs: Long)

    @Volatile private var lastCalibrationChange: CalibrationChange? = null

    private val calibrationLock = Any()

    // When the rider last dismissed the radar-left-on alarm. Until the radar
    // next shows riding, no drop qualifies, so a radar left on at the edge of
    // range does not sound again at every reconnect
    // (`aDismissHoldsUntilTheRiderRidesAgain`).
    @Volatile private var radarLeftOnDismissedAtMs: Long? = null

    // The rider dismissed this off-episode's alarm, not snoozed it. Ends the
    // dashcam probe's armed cadence; a snooze keeps it, so the camera is still
    // heard when the snooze runs out
    // (`aReminderOnAPhoneThatStayedAwakeStopsTwentySecondsAfterTheLastHearing`).
    @Volatile private var walkAwayDismissedForGood = false

    // The last walk-away tick that came more than LATE_TICK_MS after the one
    // before (both loops slept) and was honoured. The dashcam alarm's unheard
    // time counts from here when later, giving a camera still on 20 s for its
    // probe read to land before BLANK or a stop (`aLateWakeAfterTheAlarmSoundedDoesNotEndIt`).
    // Honoured once per hearing: a later wake counts only once the camera has
    // been heard since the last one, so repeated short wakes cannot hold off
    // the stop of a camera that went off
    // (`repeatedShortWakesDoNotHoldOffTheStopOfACameraThatWentOff`). The first
    // tick after a drop is late too, from the loop's 30 s idle cadence. While
    // the alarm is snoozed every wake counts, its end included, since the
    // camera may not have been asked since the last hearing
    // (`shortWakesDuringTheSnoozeDoNotCostTheReminder`,
    // `aLateTickJustBeforeTheReminderIsDueDoesNotCostIt`). The accepted price:
    // a camera that went off just before a sleeping phone's reminder counts as
    // on until 20 s after the re-arm, not after its last hearing
    // (`aSlowReadAcrossTheRemindersWakeDoesNotCutItShort`). Every wake also
    // counts once the radar-left-on switch goes off while that alarm sounds;
    // that alarm owns the off-episode, so this one cannot sound. Never a FIRE:
    // that still needs a real hearing.
    @Volatile private var lateWakeAtMs = Long.MIN_VALUE

    @Volatile private var lastWalkAwayTickMs = NOT_HEARD

    override fun snapshot(): RadarLinkState = _radarLinkState.value

    /** The service ticks at its fast cadence while this holds: the radar is
     *  down, or a ride has no radar and its warning is armed, for the rest of
     *  that ride, after the last cue too. */
    fun needsFastTick(): Boolean = _radarLinkState.value.radarOffSinceMs != null || noRadarRideActive()

    private fun noRadarRideActive(): Boolean {
        val start = rideStartMs ?: return false
        return !radarUpDuring(_radarLinkState.value, start) && noRadarWarningArmed()
    }

    private fun noRadarWarningArmed(): Boolean = prefs.noRadarRideWarningEnabled && hasLinkableRadar()

    // A streaming radar counts as up, which keeps an ordinary morning, radar
    // on well before the ride, off this path
    // (`aRadarConnectedSinceBeforeTheRideNeverWarns`). Streaming, never the
    // open link: a link opened by every failing attempt would flip this ride
    // between the two episodes and reset the cap each time
    // (`anAbortLoopDuringARideIsARideWithoutTheRadar`).
    private fun radarUpDuring(link: RadarLinkState, rideStart: Long): Boolean = link.radarStreaming ||
        (link.lastRadarUpMs ?: Long.MIN_VALUE) >= rideStart - RADAR_UP_BEFORE_RIDE_MS

    private fun trackRide(nowMs: Long, link: RadarLinkState, ridingSince: Long?) {
        // Checked first, so a ride that resumes on the first tick after a
        // sleep longer than the gap starts afresh
        // (`aRideFirstSeenAfterASleepLongerThanTheGapStartsAfresh`).
        val last = lastRiddenTickMs
        val gapMs = RideSummaryNotificationDecider.NEW_RIDE_GAP_MS
        if (last != null && nowMs - last >= gapMs) {
            // A radar that streamed before the gap ran out joined this ride
            // and is owed the warning's "back" pulse; one that started
            // streaming later belongs to another ride
            // (`aRadarConnectingLongAfterTheRideGetsNoPulse`).
            endRide(keepLatch = link.radarConnectStartMs?.let { it < last + gapMs } == true)
        }
        if (link.parked) {
            lastParkedMs = nowMs
            endRide(keepLatch = false)
        } else if (ridingSince != null) {
            if (rideStartMs == null) rideStartMs = maxOf(ridingSince, lastParkedMs ?: Long.MIN_VALUE)
            lastRiddenTickMs = nowMs
        }
    }

    private fun endRide(keepLatch: Boolean) {
        rideStartMs = null
        lastRiddenTickMs = null
        if (latchIsNoRadarRide && !keepLatch) {
            radarDropLastCueMs = null
            radarDropCueCount = 0
            latchIsNoRadarRide = false
        }
    }

    /** Rider dismissed the walk-away alarm for this off-episode.
     *
     *  [snoozed] only names which way they did it. The two are the same
     *  state change and must stay so, but they are not the same rider
     *  intent, and the re-arm line cannot tell them apart afterwards: a
     *  reconnect inside the snooze window cancels that job, so a snooze
     *  would otherwise read back as a dismissal nobody took back.
     *
     *  Required rather than defaulted: a default is the silently wrong value at
     *  whichever call site forgets it, and the two call sites are the two
     *  answers. */
    fun markWalkAwayDismissed(snoozed: Boolean) {
        val before = _radarLinkState.getAndUpdate { it.copy(walkAwayDismissed = true) }
        if (!snoozed) walkAwayDismissedForGood = true
        releaseWalkAwayWakeLock()
        if (!snoozed && before.walkAwayAlarmOwner.let { it == WalkAwayAlarmKind.RADAR || it == WalkAwayAlarmKind.RADAR_AND_DASHCAM }) {
            radarLeftOnDismissedAtMs = clock()
        }
        // Two calls rather than one with a conditional argument, so each event
        // is a literal a reader (and JournalScopeIsDisclosedTest) can see.
        if (snoozed) {
            journal("walk-away alarm snoozed by rider")
        } else {
            journal("walk-away alarm dismissed by rider")
        }
    }

    /** The rider said this off-episode is the end of a ride.
     *
     *  Every rider-facing effect follows from [RadarLinkState.rideEndedByRider]
     *  reaching BOTH `explicitParked` and the cue gate in [evaluateRadarDrop],
     *  so it carries the effects a Bosch lock already carries and no separate
     *  path of its own; only the trace below is its alone. Reaching only the
     *  first uncaps the cue rather than silencing it;
     *  `endRideSuppressesTheDropCue` pins that.
     *
     *  The tick is woken so the banner and the veto land on the next frame
     *  rather than up to one tick later. That is at most 2 s here, since the
     *  loop is already at its active cadence while the radar is off. */
    fun markRideEndedByRider() {
        val nowMs = clock()
        _radarLinkState.update { it.copy(rideEndedByRider = true, rideEndedAtMs = nowMs) }
        clog("# ride_end source=rider")
        // The line above lands in a file only in setup-transcript mode: the
        // capture writer is closed by the link teardown long before the control
        // can be offered. The journal is always on, and it is what a report
        // reads (BikeRadarServiceRideEndTest.theEndRideActionReachesTheCoordinator).
        journal("ride ended by rider")
        wakeTick()
    }

    /** Snooze window elapsed: clear both gates so the decider re-evaluates the
     *  episode cleanly rather than re-firing immediately.
     *
     *  Its caller's alarm keeps the phone awake only until this returns, so
     *  the alarm that can still sound takes its own lock again: the dashcam's
     *  while the camera answers a read, at most until it goes BLANK
     *  (`DashcamHeardWindowTest.aReminderKeepsASleepingPhoneAwakeUntilTheCameraAnswers`,
     *  `aReminderForACameraSwitchedOffMeanwhileLetsThePhoneSleep`), the
     *  radar-left-on one for the tick
     *  (`RadarLeftOnAlarmTest.aReminderHoldsASleepingPhoneAwakeForItsTick`).
     *  Taken before the re-arm, so a tick that sounds it at once releases it. */
    fun clearWalkAwayDismissalForReArm() {
        val link = _radarLinkState.value
        val dashcamCanSound = dashcamAlarmCanSound(link) && resolveDashcamSlug() != null
        if (dashcamCanSound) {
            // No tick since the phone slept: this is the wake, and the last of
            // the snooze's, which all count
            // (`aShortWakeDuringTheSnoozeDoesNotCostTheReminder`,
            // `aSlowReadAcrossTheRemindersWakeDoesNotCutItShort`).
            val nowMs = clock()
            if (nowMs - lastWalkAwayTickMs > LATE_TICK_MS) lateWakeAtMs = nowMs
            holdWalkAwayWakeLock(link.radarOffSinceMs)
        }
        val radarCanSound = radarReminderCanSound(link)
        if (radarCanSound) {
            acquireRadarLeftOnWakeLock()
            // As in [holdWalkAwayWakeLock]; no test reaches it.
            if (!radarReminderCanSound(_radarLinkState.value)) releaseRadarLeftOnWakeLock()
        }
        // The radar-left-on latch too: a snooze buys exactly one more fire
        // (`aSnoozeGivesTheRadarLeftOnAlarmOneMoreFire`).
        _radarLinkState.update { it.copy(walkAwayDismissed = false, lastWalkAwayFireMs = null, radarLeftOnFiredAtMs = null) }
        if (dashcamCanSound || radarCanSound) {
            journal("walk-away snooze over, alarm re-armed")
        } else {
            journal("walk-away snooze over, alarm no longer armed")
        }
        wakeTick()
    }

    /** The radar-left-on alarm owns the off-episode and is still wanted. */
    private fun radarReminderCanSound(link: RadarLinkState): Boolean = link.walkAwayAlarmOwner.let { it == WalkAwayAlarmKind.RADAR || it == WalkAwayAlarmKind.RADAR_AND_DASHCAM } &&
        prefs.radarLeftOnAlarmEnabled &&
        !link.adapterOffInEpisode

    /** Takes the walk-away wakelock for the off-episode that began at
     *  [offSinceMs]. The radar's first frame, a BLANK or Bluetooth going off
     *  can land between the caller's reading of the state and the acquire, and
     *  its release then ran first
     *  (`theRadarBackAsTheLockIsTakenLeavesItReleased`,
     *  `theRadarBackAsTheRemindersLockIsTakenLeavesItReleased`,
     *  `aSwitchOffBlankAsTheLockIsTakenLeavesItReleased`,
     *  `bluetoothOffAsTheLockIsTakenLeavesItReleased`). */
    private fun holdWalkAwayWakeLock(offSinceMs: Long?) {
        acquireWalkAwayWakeLock(prefs.walkAwayAlarmThresholdSec * 1_000L + WALK_AWAY_WAKELOCK_SLACK_MS)
        val current = _radarLinkState.value
        if (!dashcamAlarmCanSound(current) || current.radarOffSinceMs != offSinceMs) releaseWalkAwayWakeLock()
    }

    /** Bluetooth went off. Ends a pending radar-left-on check for this
     *  off-episode, and a drop while it stays off starts none; the dashcam
     *  alarm cannot sound for it either, and its wakelock goes
     *  (`DashcamHeardWindowTest.bluetoothOffAfterTheDropKeepsItQuiet`). A
     *  calibration change a drop made within [ADAPTER_OFF_DROP_WINDOW_MS]
     *  before it is undone, since that drop was most likely Bluetooth's. */
    fun markAdapterOff() {
        synchronized(calibrationLock) {
            adapterOff = true
            val change = lastCalibrationChange
            lastCalibrationChange = null
            if (change != null && clock() - change.atMs <= ADAPTER_OFF_DROP_WINDOW_MS) {
                prefs.setRadarLeftOnSwitchOffs(change.mac, change.before)
                journal("walk-away alarm calibration change undone: Bluetooth went off")
            }
        }
        _radarLinkState.update { if (it.radarOffSinceMs != null) it.copy(adapterOffInEpisode = true) else it }
        releaseRadarLeftOnWakeLock()
        releaseWalkAwayWakeLock()
    }

    fun markAdapterOn() {
        adapterOff = false
    }

    /** Sets [RadarLinkState.dashcamSwitchedOffMac]. Ignored once Bluetooth is
     *  reported off. A link the stack ends before that report is refused by
     *  the camera controller, which reads the adapter state at the
     *  disconnect; that relies on Android leaving STATE_ON before it tears
     *  links down, not measured on a device
     *  (`aLinkEndedAsBluetoothTurnsOffIsNotASwitchOff`). The tick is woken so
     *  a sounding alarm stops at once. */
    override fun markDashcamSwitchedOff(mac: String) {
        if (adapterOff) return
        _radarLinkState.update { it.copy(dashcamSwitchedOffMac = mac) }
        journal("walk-away alarm: dashcam counted switched off")
        wakeTick()
    }

    override fun markDashcamHeard(mac: String) {
        _radarLinkState.update { it.copy(dashcamSwitchedOffMac = null, dashcamLinkMac = mac, dashcamLinkEndedAtMs = null) }
    }

    override fun markDashcamLinkDown() {
        val nowMs = clock()
        _radarLinkState.update {
            if (it.dashcamLinkMac != null && it.dashcamLinkEndedAtMs == null) it.copy(dashcamLinkEndedAtMs = nowMs) else it
        }
    }

    override fun markDashcamLinkGone() {
        markDashcamLinkDown()
        _radarLinkState.update { if (it.dashcamSwitchedOffMac == null) it else it.copy(dashcamSwitchedOffMac = null) }
    }

    /** The rider's selected dashcam counts as switched off. */
    private fun selectedDashcamSwitchedOff(link: RadarLinkState): Boolean = link.dashcamSwitchedOffMac?.equals(prefs.activeDashcamMac, ignoreCase = true) == true

    /**
     * Monotonic instant the selected dashcam was last heard: now while its
     * light link is established, else the later of its last answered battery
     * read and the end of that link. Nothing else counts, so a sighting with
     * no contact cannot keep a switched-off camera on. Read by the dashcam
     * alarm's BLANK, its decider and the radar-left-on alarm's naming, and by
     * the probe's cadence; a switch-off ([dashcamSwitchedOffMac]) is checked
     * first by each of the three.
     */
    fun dashcamHeardAtMs(nowMs: Long, link: RadarLinkState = _radarLinkState.value): Long {
        val selected = prefs.activeDashcamMac
        val linkHeard = if (selected != null && link.dashcamLinkMac.equals(selected, ignoreCase = true)) {
            link.dashcamLinkEndedAtMs ?: nowMs
        } else {
            null
        }
        return maxOf(dashcamAnsweredAtMs() ?: NOT_HEARD, linkHeard ?: NOT_HEARD)
    }

    /** The dashcam alarm can still sound this off-episode: armed, not
     *  dismissed for good (a snooze keeps it), switched on, Bluetooth not
     *  gone since the drop, the radar-left-on alarm not the owner, and past
     *  the decider's cold start. True while a radar-left-on check is pending,
     *  since the dashcam alarm may sound after it. The probe re-reads the
     *  camera at [DashcamProbe.ARMED_REFRESH_MS] while this holds, and a drop
     *  takes the walk-away wakelock only when it does
     *  (`DashcamHeardWindowTest.theRadarLeftOnAlarmSoundingEndsTheArmedProbingAndTheLock`,
     *  `aDropInTheRadarsFirstMinuteTakesNoLockAndNoArmedProbing`). */
    fun dashcamAlarmCanSound(link: RadarLinkState = _radarLinkState.value): Boolean = link.radarOffSinceMs != null &&
        link.walkAwayArmed &&
        !walkAwayDismissedForGood &&
        prefs.walkAwayAlarmEnabled &&
        !link.adapterOffInEpisode &&
        link.walkAwayAlarmOwner.let { it == null || it == WalkAwayAlarmKind.DASHCAM } &&
        link.sessionRadarConnectedMs >= WalkAwayDecider.COLD_START_RADAR_MS

    /** The selected dashcam answered a read. While the alarm can still sound
     *  the walk-away tick runs at once, so on a phone that sleeps between
     *  reads a tick still sees the fresh hearing and the repeat can sound,
     *  provided the answer's callback keeps the phone awake that long
     *  (`DashcamHeardWindowTest.aCameraStillAnsweringAcrossRepeatedLongSleepsSoundsItsRepeat`).
     *  Never otherwise, so a ride's reads leave the tick's cadence alone
     *  (`anAnswerWakesTheTickOnlyWhileTheAlarmCanSound`). */
    fun onDashcamAnswered() {
        if (dashcamAlarmCanSound()) wakeTick()
    }

    /** Only the open-link flag ([RadarLinkState.radarGattActive] lists its
     *  readers). The off-episode and everything keyed on it wait for the first
     *  frame ([markConnected]), so a radar failing its handshake on every
     *  attempt stays down (`aFailingRadarUndoesNothingTheRiderDid`). Intended
     *  for the new-ride gap too: an abort loop is the radar being down, so a
     *  stream after a loop longer than the gap starts a new ride
     *  (`aStreamAfterAnAbortLoopLongerThanTheGapIsANewRide`). Also where the
     *  connecting stretch starts, or continues when the open is to the same
     *  device, the last attempt ended no more than [connectingStretchGapMs]
     *  ago and the last open came within the new-ride gap
     *  (`ConnectingStretchTest`). */
    override fun markLinkOpen(mac: String) {
        val nowMs = clock()
        val gapMs = connectingStretchGapMs(prefs.radarLongOfflineCapSec)
        val lastEnded = lastAttemptEndedMs
        val lastOpen = lastLinkOpenMs
        val sameDevice = lastLinkOpenMac == null || mac.equals(lastLinkOpenMac, ignoreCase = true)
        val recentOpen = lastOpen != null && nowMs - lastOpen <= RideSummaryNotificationDecider.NEW_RIDE_GAP_MS
        _radarLinkState.update { current ->
            // radarGattActive: a second open with no close between, which the
            // controller does not produce; kept so it cannot restart the stretch
            // (`aStretchStartsAtTheFirstLinkOpen`).
            val sameStretch = current.connectingSinceMs != null &&
                sameDevice &&
                (current.radarGattActive || (recentOpen && lastEnded != null && nowMs - lastEnded <= gapMs))
            current.copy(
                radarGattActive = true,
                connectingSinceMs = if (sameStretch) current.connectingSinceMs else nowMs,
            )
        }
        lastLinkOpenMs = nowMs
        lastLinkOpenMac = mac
    }

    /** Off-instant is stamped at the actual disconnect callback so it
     *  isn't tied to tick cadence (the idle tick is 30 s; that would
     *  drift the walk-away threshold by up to 30 s). Clean-reconnect
     *  cleanup likewise fires here, on the radar's first frame, not
     *  lazily on the next tick.
     *
     *  Every side effect below sits OUTSIDE the [update] lambda, which may
     *  run more than once on a CAS retry; the ones keyed to the off-episode
     *  fire exactly once per observed transition. The snapshot read of the
     *  prior state is the arbiter for whether to fire them. */
    override fun markConnected(): Boolean {
        val nowMs = clock()
        val prev = _radarLinkState.value
        // Computed from prev once, so a CAS retry cannot re-evaluate it against
        // a state this connect has already changed.
        val startsNewRide = prev.radarOffSinceMs != null &&
            RideSummaryNotificationDecider.shouldStartNewRide(
                nowMs - prev.radarOffSinceMs,
                RideSummaryNotificationDecider.NEW_RIDE_GAP_MS,
            )
        synchronized(radarEdgeGate) {
            val after = _radarLinkState.updateAndGet { current ->
                if (current.radarOffSinceMs != null) {
                    // Any → IDLE: radar is back, leave-behind tracking off.
                    // Re-arming requires the next radar disconnect. The rider's
                    // ride-end declaration is spent here too: it scopes to one
                    // off-episode.
                    current.copy(
                        radarOffSinceMs = null,
                        walkAwayArmed = false,
                        walkAwayDismissed = false,
                        lastWalkAwayFireMs = null,
                        // The drop that starts the next episode decides the rest
                        // of the radar-left-on fields.
                        radarLeftOnFiredAtMs = null,
                        walkAwayAlarmOwner = null,
                        radarConnectStartMs = nowMs,
                        radarGattActive = true,
                        connectingSinceMs = null,
                        lastRadarUpMs = nowMs,
                        rideEndedByRider = false,
                        rideEndedAtMs = null,
                        newRideAtConnect = startsNewRide,
                        // A camera switched off at the last ride's end may never
                        // complete a handshake this ride (`aNewRideClearsTheSwitchOff`).
                        dashcamSwitchedOffMac = if (startsNewRide) null else current.dashcamSwitchedOffMac,
                    )
                } else {
                    // Cleared on BOTH branches. A declaration made in the window
                    // between a reconnect and the intent being dispatched would
                    // otherwise be set while the radar is live, and nothing would
                    // clear it until the NEXT off-episode's reconnect, so it would
                    // silence one genuine mid-ride drop.
                    current.copy(
                        radarConnectStartMs = nowMs,
                        radarGattActive = true,
                        connectingSinceMs = null,
                        lastRadarUpMs = nowMs,
                        rideEndedByRider = false,
                        rideEndedAtMs = null,
                    )
                }
            }
            onRadarEdge(after)
        }
        // New radar presence episode: clear dashcam-probe backoff so the camera
        // is re-probed promptly this ride (the storm guard resets per ride).
        clearDashcamBackoff()
        // The radar streamed again, so the last ending was not Bluetooth's.
        lastCalibrationChange = null
        // A connect that begins a ride, the session's first or one past the
        // new-ride gap: a lock the bike stopped sending before it is an
        // earlier ride's. Not on every reconnect
        // (`aReconnectWithinTheSameRideKeepsTheLock`). "First" is read from
        // streamed time, because an attempt that never streams still stamps
        // an off-instant (`theFirstRadarForgetsAnEarlierLockEvenAfterAFailedAttempt`).
        val firstConnect = prev.sessionRadarConnectedMs == 0L && prev.radarConnectStartMs == null
        if (startsNewRide || firstConnect) {
            onRideBegan()
            forgetEBikeLock()
        }
        if (prev.radarOffSinceMs != null) {
            val prevState = if (prev.walkAwayArmed) "ARMED" else "BLANK"
            cancelWalkAwaySnooze()
            cancelWalkAwayNotification()
            // The tone too, or it runs on at forced maximum to its cap
            // (`theRadarComingBackStopsTheToneWithTheAlert`).
            stopWalkAwayAlarm()
            // Radar back = rider returned to the bike: clear the forgot-to-lock
            // reminder and re-arm it for the next off-episode.
            synchronized(forgotToLockGate) {
                forgotToLockFired = false
                clearForgotToLockTimer()
                cancelForgotToLock()
            }
            // Off-episode over: reset the radar-activity latch so the next drop
            // re-samples freshness, and free the ride wakelock.
            radarActivityFreshAtDrop = false
            trackFreshAtDrop = false
            // A reconnect past the new-ride gap is a NEW ride, so
            // the previous ride's traffic sighting goes with it: one ride's
            // traffic must not confirm a later ride's drop. The cue bookkeeping
            // is closed out on the tick instead, off [newRideAtConnect], to
            // keep that latch's single writer.
            //
            // Scoped to the NEW-RIDE case on purpose. Clearing the sighting on
            // every reconnect looks tidier and costs a cue: a radar that drops,
            // returns after the corpus-median 8 s and drops again over an empty
            // stretch is a genuinely mid-ride drop whose only evidence is the
            // traffic seen before the first drop. Losing that is a MISSED cue,
            // the side of the asymmetry this whole gate treats as the worse
            // error, and it would also make the code stricter than the corpus
            // figure documenting it, which was replayed without such a wipe.
            if (startsNewRide) clearTrackActivity()
            releaseRideWakeLock(prev.radarOffSinceMs)
            releaseRadarLeftOnWakeLock()
            releaseWalkAwayWakeLock()
            clog(
                "# walkaway state=IDLE transition_reason=radar-connected " +
                    "prev_state=$prevState new_ride=$startsNewRide",
            )
        }
        // Radar is back: hide the reconnecting banner now rather than waiting
        // for the next (up to 30s idle) tick of evaluateRadarDrop.
        setReconnectBanner(RadarLinkVisualDecider.LinkVisual.LIVE)
        return startsNewRide
    }

    override fun markDisconnected(loss: LinkLoss?) {
        val nowMs = clock()
        // Every attempt, including one that never opened the link, so a
        // failure before discovery does not stretch the gap between opens
        // (`attemptsThatFailBeforeTheLinkOpensDoNotBreakTheStretch`).
        lastAttemptEndedMs = nowMs
        val prev = _radarLinkState.value
        val freshOffEpisode = prev.radarOffSinceMs == null
        // Computed once from prev and reused across any CAS retries below.
        // walkAwayArmed is monotonic within an off-episode (only cleared by
        // markConnected / tickWalkAwayState BLANK), so re-evaluating
        // it per retry wouldn't change the post-state semantically.
        val armOnDisconnect = freshOffEpisode &&
            WalkAwayArmingGate.shouldArm(
                eBikeSnapshot(),
                snapshotAgeMs = nowMs - eBikeSnapshotAtMs(),
                freshMs = WALKAWAY_EBIKE_FRESH_MS,
            )
        // Sample the radar-activity riding signal ONCE, at the drop instant: the
        // radar stops streaming now, so this can't be re-read per tick. Latched
        // for the whole off-episode; reset in markConnected. Only on the first
        // disconnect of an episode (a stutter must not re-sample against a
        // now-stale last-activity instant). Both latches are pinned inside this
        // guard by aBleStutterDoesNotReSampleTheSpeedLatch and its track-latch
        // twin; hoisting either line out silences a genuine mid-ride cue.
        val lastActivityMs = lastRidingActivityMs()
        // The rider's window, sampled here with the latch it governs. Widening
        // it later in the off-episode must not make an old sighting evidence
        // that THIS drop happened mid-ride; the on/off toggle is read per tick
        // instead, because that one only ever silences.
        val trackWindowMs = prefs.radarDropTrackWindowSec * 1000L
        if (freshOffEpisode) {
            radarActivityFreshAtDrop = RadarDropDecider.activityFreshAtDrop(
                nowMs,
                lastActivityMs,
                RADAR_DROP_ACTIVITY_FRESH_MS,
            )
            // Fallback for a range-only radar with no eBike, where the speed
            // latch above can never be true. Sampled here, in the same instant
            // and for the same reason - but WITHOUT the rider's toggle, which
            // [evaluateRadarDrop] applies per tick instead. Folding the toggle
            // in here would freeze it for the whole off-episode, so a rider
            // switching it off on hearing an unwanted cue would still get the
            // rest of the episode's repeats, which is not what the setting
            // promises.
            trackFreshAtDrop = !radarActivityFreshAtDrop &&
                RadarDropDecider.trackActivityFreshAtDrop(
                    nowMs,
                    lastTrackActivityMs(),
                    trackWindowMs,
                    hasEBikeSignal = hasEBikeSignal(),
                )
            // Names the latch this drop set, not the signal a cue fired on -
            // no cue decision has been taken yet at this instant. The window
            // goes with it: the same tally means different things at 30 s and
            // at an hour, and a report cannot ask the phone which it was on.
            // The SAMPLED window, not a second read: a rider moving the slider
            // between these two statements would otherwise make the line name a
            // window this drop was not judged on, which is the one thing it
            // exists to rule out.
            if (trackFreshAtDrop) {
                clog("# radar_drop_latch source=track-presence window_s=${trackWindowMs / 1000}")
            }
        }
        // Riding is the radar's own speed latch, skipped when the eBike read
        // locked after the last riding frame (a rider who locks and walks
        // straight off drops the radar inside that window). A lock read before
        // it is an earlier stop's, whose unlock the reader may have missed
        // (`aLockReadBeforeTheRidingDoesNotSkipIt`). Never the eBike's riding
        // run, which stays open for [RidingSpeedGate.FRESH_MS] after the last
        // confirmation and would silence every eBike rider's ride-end
        // walk-away (`anEBikeRidingRunStillOpenDoesNotSilenceIt`). Both
        // walk-away alarms keep quiet for a drop it holds at
        // (`DashcamRidingGateTest`).
        // Read only on a fresh drop, through armOnDisconnect and the
        // radar-left-on decision, which is where the latch was just sampled.
        val lockedSinceRiding = eBikeSnapshot()?.systemLocked == true && eBikeSnapshotAtMs() > (lastActivityMs ?: Long.MIN_VALUE)
        val ridingAtDrop = radarActivityFreshAtDrop && !lockedSinceRiding
        val armWalkAway = armOnDisconnect && !ridingAtDrop
        val streamedMs = prev.radarConnectStartMs?.let { nowMs - it } ?: 0L
        val leftOn = if (freshOffEpisode) radarLeftOnAtDrop(nowMs, loss, armOnDisconnect, ridingAtDrop, streamedMs) else null
        var closedALink = false
        val after = synchronized(radarEdgeGate) {
            var wentOff = false
            _radarLinkState.updateAndGet { current ->
                closedALink = current.radarGattActive
                val addedMs = current.radarConnectStartMs?.let { nowMs - it } ?: 0L
                val fresh = current.radarOffSinceMs == null
                wentOff = fresh
                current.copy(
                    radarLeftOnQualified = if (fresh) leftOn?.qualified == true else current.radarLeftOnQualified,
                    radarLeftOnBothLeft = if (fresh) leftOn?.bothLeft == true else current.radarLeftOnBothLeft,
                    adapterOffInEpisode = if (fresh) adapterOff else current.adapterOffInEpisode,
                    radarGattActive = false,
                    radarLinkClosedAtMs = if (current.radarGattActive) nowMs else current.radarLinkClosedAtMs,
                    radarConnectStartMs = null,
                    sessionRadarConnectedMs = current.sessionRadarConnectedMs + addedMs,
                    lastRadarUpMs = if (current.radarConnectStartMs != null) nowMs else current.lastRadarUpMs,
                    // Off-instant is stamped on the FIRST disconnect; a stutter
                    // mid-off-episode must not refresh it.
                    radarOffSinceMs = current.radarOffSinceMs ?: nowMs,
                    // A dismiss with the radar on, as of an alert a killed process
                    // left up, is not this episode's
                    // (`aDismissWithTheRadarOnLeavesTheNextDropsAlarmToSound`).
                    walkAwayDismissed = !fresh && current.walkAwayDismissed,
                    // Consult the eBike snapshot before arming. When the bike
                    // reports system_locked=false the rider is on the bike
                    // (mid-ride radar BLE blip); arming would misfire. Nor while
                    // the radar showed riding at the drop. Any other case
                    // (locked, null systemLocked, null snapshot, eBike flag off)
                    // falls through to the existing IDLE → ARMED path.
                    walkAwayArmed = current.walkAwayArmed || armWalkAway,
                )
            }.also { if (wentOff) onRadarEdge(it) }
        }
        if (freshOffEpisode) {
            walkAwayDismissedForGood = false
            // That dismiss may have been a snooze, whose timer would re-arm
            // this episode (`aSnoozeWithTheRadarOnNeitherSilencesTheNextDropNorReArmsIt`).
            if (prev.walkAwayDismissed) cancelWalkAwaySnooze()
        }
        // Watching: the rider has the alarm on and a dashcam in use, so the
        // journal says what this drop did for it.
        val watching = prefs.walkAwayAlarmEnabled && resolveDashcamSlug() != null
        val walkAwayLockTaken = armWalkAway && watching && dashcamAlarmCanSound(after)
        if (walkAwayLockTaken) holdWalkAwayWakeLock(after.radarOffSinceMs)
        if (freshOffEpisode && watching) {
            if (walkAwayLockTaken) {
                journal("walk-away alarm armed for the dashcam")
            } else if (armWalkAway) {
                // Cold start or Bluetooth off (`aDropInTheRadarsFirstMinuteTakesNoLockAndNoArmedProbing`).
                journal("walk-away alarm armed but cannot sound")
            } else if (armOnDisconnect && ridingAtDrop) {
                journal("walk-away alarm not armed: the radar showed riding")
            } else if (!armOnDisconnect) {
                journal("walk-away alarm not armed: the eBike read unlocked")
            }
        }
        if (leftOn?.qualified == true && after.radarLeftOnQualified && !after.adapterOffInEpisode) {
            acquireRadarLeftOnWakeLock()
            journal("walk-away alarm armed: the radar may have been left on")
        }
        // A link opened during the check closed without streaming: the check
        // restarts from here, so the lock does too. Only an attempt's first
        // disconnect edge closes its link; the later ones take nothing
        // (`aLinkThatClosesAgainReArmsTheWakeLockOnce`).
        if (!freshOffEpisode && closedALink && radarLeftOnPending(after) && !after.adapterOffInEpisode) {
            releaseRadarLeftOnWakeLock()
            acquireRadarLeftOnWakeLock()
        }
        if (freshOffEpisode) {
            // Flip the walk-away tick loop to its fast cadence immediately, so the
            // first dead-radar evaluation (and the "10 s" banner) lands on time
            // instead of waiting out up to 30 s of the idle-tick delay.
            wakeTick()
            // Here, not on that tick, which the phone may sleep before.
            syncForgotToLockTimer(nowMs)
            // Hold the CPU through a live-ride off-episode so the delay() timers
            // (dead-radar cue, walk-away alarm) don't sleep past their deadlines
            // in deep Doze for a rider with no BLE wakeups. Gated on recent
            // riding activity, at the LARGER of this window and the
            // rider's own traffic window: at the default that is wider than the
            // cue's gate, which is what keeps the "parked-phone idle" concern in
            // the manifest answered, and a rider who stretches their window past
            // 120 s deliberately trades some of that away. The hold itself is
            // bounded by RIDE_WAKELOCK_CAP_MS at any setting, and released on
            // reconnect / BLANK.
            //
            // Gating this on rider speed alone left the range-only cohort with
            // a confirmed live-ride off-episode and no Doze protection - their
            // speed latch is structurally null for the whole ride, so the gate
            // could never open for precisely the rider the sentence above
            // describes, and the cue would fire late or not at all with the
            // screen off while looking correct on any bench test.
            //
            // What this does NOT deliver, so nobody reads more into it: when
            // the drop arms the walk-away alarm (no riding in the radar's last
            // 30 s, which a range-only radar never reports), a rider with no
            // dashcam heard loses the lock 20 s into the off-episode, because
            // tickWalkAwayState disarms to BLANK at dashcamFreshMs and BLANK
            // releases. A rider whose dashcam is reported switched off (the
            // Dashcam light's auto-switch on) loses it on the next tick, the
            // same way.
            // The first cue is at 60 s. Their exposure is Doze only - BLANK leaves
            // radarOffSinceMs set, so the 2 s tick cadence continues and the cue
            // is on time whenever the CPU is awake. The release path is
            // unchanged from before this fallback existed.
            //
            // The FLOOR below is deliberately not gated on the drop-cue toggle.
            // This lock protects the walk-away timers too, and a rider who
            // switched the cue off still has those; the ride's save has an alarm
            // of its own. Holding it for them costs a bounded 300 s that
            // reconnect or BLANK ends sooner; not holding it would break one
            // feature to spare another. What the rider's own window adds ON TOP
            // of that floor does go with the toggle, at the track term below.
            val liveRideAtDrop = RadarDropDecider.activityFreshAtDrop(
                nowMs,
                lastActivityMs,
                RIDE_WAKELOCK_ACTIVITY_FRESH_MS,
            ) ||
                RadarDropDecider.trackActivityFreshAtDrop(
                    nowMs,
                    lastTrackActivityMs(),
                    // A floor, not a mirror. See RIDE_WAKELOCK_ACTIVITY_FRESH_MS.
                    if (prefs.radarDropTrackFallbackEnabled) {
                        maxOf(RIDE_WAKELOCK_ACTIVITY_FRESH_MS, trackWindowMs)
                    } else {
                        RIDE_WAKELOCK_ACTIVITY_FRESH_MS
                    },
                    hasEBikeSignal = hasEBikeSignal(),
                )
            if (liveRideAtDrop) {
                acquireRideWakeLock(after.radarOffSinceMs)
                // The radar's first frame or a BLANK can land before the
                // acquire, as in [holdWalkAwayWakeLock]. A drop that armed
                // nothing keeps the lock
                // (`DashcamSwitchOffTest.theRadarBackAsTheRidesLockIsTakenLeavesItReleased`,
                // `aSwitchOffBlankAsTheRidesLockIsTakenLeavesItReleased`,
                // `DashcamRidingGateTest.aDropWhileRidingDoesNotArmIt`).
                val current = _radarLinkState.value
                val disarmed = after.walkAwayArmed && !current.walkAwayArmed
                if (disarmed || current.radarOffSinceMs != after.radarOffSinceMs) releaseRideWakeLock(after.radarOffSinceMs)
            }
            // ebike_locked + ebike_age_ms make the arming decision tunable: a
            // BLANK is always a fresh unlocked reading; an ARMED is one of
            // locked / stale-unlocked / no lock reading (no eBike, or a lock
            // forgotten when this ride began, which the journal records), told
            // apart by these two.
            val ebikeAgeMs = nowMs - eBikeSnapshotAtMs()
            if (armWalkAway) {
                clog(
                    "# walkaway state=ARMED transition_reason=radar-disconnected " +
                        "ebike_locked=${eBikeSnapshot()?.systemLocked} ebike_age_ms=$ebikeAgeMs",
                )
            } else if (armOnDisconnect) {
                clog(
                    "# walkaway state=BLANK transition_reason=radar-disconnected-while-riding " +
                        "ebike_locked=${eBikeSnapshot()?.systemLocked} ebike_age_ms=$ebikeAgeMs " +
                        "riding_age_ms=${lastActivityMs?.let { nowMs - it }}",
                )
            } else {
                clog(
                    "# walkaway state=BLANK transition_reason=radar-disconnected-but-ebike-unlocked " +
                        "ebike_age_ms=$ebikeAgeMs",
                )
            }
        }
    }

    private class LeftOnAtDrop(val qualified: Boolean, val bothLeft: Boolean)

    /**
     * The radar-left-on decision for the drop that begins an off-episode,
     * from inputs sampled now and never re-read: the arming bit goes BLANK at
     * the same 20 s the check waits, and the radar it is about is the one last
     * opened, which the next attempt can move. Also counts this ending toward
     * that radar's calibration.
     *
     * [ridingAtDrop] is the rule [markDisconnected] states, shared with the
     * dashcam alarm's arming.
     */
    private fun radarLeftOnAtDrop(nowMs: Long, loss: LinkLoss?, armed: Boolean, ridingAtDrop: Boolean, streamedMs: Long): LeftOnAtDrop {
        val mac = lastLinkOpenMac ?: return LeftOnAtDrop(qualified = false, bothLeft = false)
        val drop = RadarLeftOnDecider.classify(loss)
        // A link Bluetooth going off ended says nothing about how this radar
        // switches off. A drop reported after the adapter-off broadcast is
        // skipped here; one reported just before it is undone by
        // [markAdapterOff].
        val switchOffs = synchronized(calibrationLock) {
            val before = prefs.radarLeftOnSwitchOffs(mac)
            val counted = if (adapterOff) before else RadarLeftOnDecider.switchOffsAfter(drop, before)
            if (counted > before) {
                prefs.setRadarLeftOnSwitchOffs(mac, counted)
                journal("walk-away alarm counted a radar switch-off ($counted of ${RadarLeftOnDecider.CALIBRATION_SWITCH_OFFS})")
            } else if (counted < before) {
                prefs.setRadarLeftOnSwitchOffs(mac, counted)
                journal("walk-away alarm calibration restarted: the radar link ended unclearly")
            }
            if (counted != before) lastCalibrationChange = CalibrationChange(mac, before, nowMs)
            before
        }
        val lastRiding = lastRidingActivityMs() ?: Long.MIN_VALUE
        val dismissedAt = radarLeftOnDismissedAtMs
        val ridSinceDismiss = dismissedAt != null && lastRiding > dismissedAt
        if (ridSinceDismiss) radarLeftOnDismissedAtMs = null
        val veto = RadarLeftOnDecider.veto(
            drop = drop,
            cleanSwitchOffs = switchOffs,
            enabled = prefs.radarLeftOnAlarmEnabled,
            armed = armed,
            ridingAtDrop = ridingAtDrop,
            radarBatteryPct = radarBatteryPct(mac),
            streamedMs = streamedMs,
            dismissedUntilRide = dismissedAt != null && !ridSinceDismiss,
        )
        if (drop == RadarLeftOnDecider.Drop.WALKED_AWAY) {
            val reason = if (adapterOff) "bluetooth-off" else veto ?: "qualified"
            clog("# walkaway radar_left_on=$reason switch_offs=$switchOffs")
        }
        val qualified = veto == null
        val link = _radarLinkState.value
        val bothLeft = !selectedDashcamSwitchedOff(link) &&
            nowMs - dashcamHeardAtMs(nowMs, link) <= RADAR_LEFT_ON_CAMERA_HEARD_MS
        return LeftOnAtDrop(qualified, bothLeft)
    }

    /** This off-episode's drop qualified for the radar-left-on alarm and no
     *  alarm has sounded yet, so the dashcam alarm holds for it
     *  (`aPendingRadarCheckHoldsTheDashcamAlarm`), including while an open
     *  link holds or restarts that check
     *  (`theDashcamAlarmStaysHeldWhileTheLinkIsOpen`,
     *  `aRestartedCheckStillHoldsTheDashcamAlarm`). Once either sounds it owns
     *  the episode, so a dashcam alarm already sounding keeps its repeats and
     *  its auto-dismiss; with Bluetooth off neither sounds. */
    private fun radarLeftOnPending(link: RadarLinkState): Boolean = link.radarOffSinceMs != null &&
        link.walkAwayAlarmOwner == null &&
        link.radarLeftOnQualified &&
        prefs.radarLeftOnAlarmEnabled

    /** Sound the radar-left-on alarm once its check has run. Same race
     *  handling as the dashcam FIRE in [evaluateWalkAway], and the first of
     *  the two alarms to sound owns the off-episode. The notification stays
     *  until the radar comes back or the rider answers it, turning its switch
     *  off included (`itsSwitchTurnedOffStopsItSoundingOnce`): there is no
     *  auto-dismiss, since nothing later tells the app the radar was turned
     *  off. */
    fun evaluateRadarLeftOn(nowMs: Long) {
        val link = _radarLinkState.value
        val enabled = prefs.radarLeftOnAlarmEnabled
        val fired = link.radarLeftOnFiredAtMs != null
        if (RadarLeftOnDecider.shouldStop(enabled, fired = fired, dismissed = link.walkAwayDismissed)) {
            cancelWalkAwayNotification()
            stopWalkAwayAlarm()
            // Not radarLeftOnDismissedAtMs, which would hold the alarm until
            // the next ride (`itsSwitchTurnedOffAndOnStillSoundsTheNextDrop`),
            // and only this off-episode (`aDropAsItsSwitchStopsItStillSounds`).
            _radarLinkState.update { if (it.radarOffSinceMs == link.radarOffSinceMs) it.copy(walkAwayDismissed = true) else it }
            journal("walk-away alarm stopped by a settings change")
        }
        // The other ends of a check release in their own edges: a fire here,
        // the radar back in markConnected, Bluetooth off in markAdapterOff.
        if (link.radarLeftOnQualified && !enabled) releaseRadarLeftOnWakeLock()
        val fire = RadarLeftOnDecider.shouldFire(
            enabled = enabled,
            qualified = link.radarLeftOnQualified,
            nowMs = nowMs,
            radarOffSinceMs = link.radarOffSinceMs,
            linkOpen = link.radarGattActive,
            linkClosedAtMs = link.radarLinkClosedAtMs,
            adapterOffSinceDrop = link.adapterOffInEpisode,
            fired = fired,
            dismissed = link.walkAwayDismissed,
            otherAlarmFired = link.walkAwayAlarmOwner == WalkAwayAlarmKind.DASHCAM,
        )
        if (!fire) return
        val kind = if (link.radarLeftOnBothLeft) WalkAwayAlarmKind.RADAR_AND_DASHCAM else WalkAwayAlarmKind.RADAR
        postRadarLeftOnNotification(kind)
        startWalkAwayAlarm()
        releaseRadarLeftOnWakeLock()
        // This alarm owns the episode now, so the dashcam alarm cannot sound.
        releaseWalkAwayWakeLock()
        val offAt = link.radarOffSinceMs
        val after = _radarLinkState.updateAndGet {
            if (it.radarOffSinceMs == offAt) {
                it.copy(radarLeftOnFiredAtMs = nowMs, walkAwayAlarmOwner = it.walkAwayAlarmOwner ?: kind)
            } else {
                it
            }
        }
        if (after.radarOffSinceMs != offAt || after.walkAwayDismissed) {
            cancelWalkAwayNotification()
            stopWalkAwayAlarm()
        } else if (kind == WalkAwayAlarmKind.RADAR_AND_DASHCAM) {
            journal("walk-away alarm sounded: radar and dashcam left on")
        } else {
            journal("walk-away alarm sounded: radar left on")
        }
    }

    fun tickWalkAwayState(nowMs: Long, elapsedMs: Long) {
        // sessionRadarConnectedMs is integrated on connect→disconnect
        // transitions in [markDisconnected], not per-tick. The idle
        // tick is 30 s; a connection that ends within that window would
        // never have its duration counted under the old per-tick scheme.

        // ARMED → BLANK transition: while the radar is still off, watch
        // for the dashcam being switched off, which is BLANK at once
        // (`DashcamSwitchOffTest`), or going unheard. The "stale window" is
        // anchored at the LATER of (radarOffSinceMs, dashcamHeardAtMs):
        //   - if the dashcam has been heard since radar-off, the window
        //     starts at the most recent hearing (rider walked away from
        //     a dashcam left on, then it dropped out);
        //   - if the dashcam was already unheard at radar-off, the window
        //     starts at the disconnect itself (rider stopped with the
        //     camera already off - never was a leave-behind risk).
        // Once the window exceeds dashcamFreshMs we declare BLANK; the
        // alarm is permanently disarmed for this off-episode regardless
        // of whether the dashcam comes back later. The probe's armed
        // cadence re-reads a camera that answers inside that window
        // (`DashcamHeardWindowTest`).
        //
        // Once disarmed, the rider has packed up the bike for now;
        // re-arming requires the next ride (radar power-on then off).
        //
        // A tick this late means the phone slept through both loops, so the
        // window counts from the wake too, once per hearing or every time
        // during a snooze ([lateWakeAtMs]).
        val snapshot = _radarLinkState.value
        lastWalkAwayTickMs = nowMs
        val snoozed = snapshot.walkAwayDismissed && !walkAwayDismissedForGood
        if (elapsedMs > LATE_TICK_MS && (snoozed || lateWakeAtMs < dashcamHeardAtMs(nowMs, snapshot))) lateWakeAtMs = nowMs
        val offAt = snapshot.radarOffSinceMs
        if (offAt != null && snapshot.walkAwayArmed) {
            val anchorMs = maxOf(offAt, dashcamHeardAtMs(nowMs, snapshot), lateWakeAtMs)
            val freshMs = WalkAwayDecider.Config(
                enabled = false,
                thresholdMs = 0,
            ).dashcamFreshMs
            val switchedOff = selectedDashcamSwitchedOff(snapshot)
            if (switchedOff || nowMs - anchorMs > freshMs) {
                // Conditional disarm: if a concurrent markConnected
                // arrived between the snapshot above and this update, the
                // off-episode that motivated BLANK is already over and
                // walkAwayArmed has been cleared / a fresh episode may have
                // begun with a new offAt. Only disarm when the cluster is
                // still on the same off-episode we observed.
                val before = _radarLinkState.getAndUpdate { current ->
                    if (current.walkAwayArmed && current.radarOffSinceMs == offAt) {
                        current.copy(walkAwayArmed = false)
                    } else {
                        current
                    }
                }
                // Only a disarm that took effect is logged
                // (`DashcamSwitchOffTest.aRadarBackDuringTheDisarmingTickLogsNoDisarm`)
                // and lets go of the wakelocks, which may be a newer drop's
                // (`aRadarBackAndGoneDuringTheDisarmingTickKeepsTheNewDropArmed`).
                if (!before.walkAwayArmed || before.radarOffSinceMs != offAt) return
                // Off-episode resolved (rider has packed up): free the ride
                // wakelock - the drop cue / walk-away timers no longer need
                // guaranteed on-time ticks. A drop since the disarm keeps its
                // own ride lock
                // (`DashcamSwitchOffTest.aDropAsTheTickLetsGoOfTheOneBeforeKeepsItsRideLock`).
                // The walk-away lock names no drop, deliberately: to lose a new
                // one's, the radar would have to stream and drop again between
                // the disarm and its release, and the dead-radar alert does not
                // depend on it.
                releaseRideWakeLock(offAt)
                releaseWalkAwayWakeLock()
                val watching = prefs.walkAwayAlarmEnabled && resolveDashcamSlug() != null
                if (switchedOff) {
                    clog("# walkaway state=BLANK transition_reason=dashcam-switched-off")
                    if (watching) journal("walk-away alarm disarmed for the dashcam: switched off")
                } else {
                    clog(
                        "# walkaway state=BLANK transition_reason=dashcam-stale " +
                            "window_ms=${nowMs - anchorMs} fresh_ms=$freshMs",
                    )
                    if (watching) journal("walk-away alarm disarmed for the dashcam: not heard")
                }
            }
        }
    }

    fun evaluateWalkAway(nowMs: Long) {
        val slug = resolveDashcamSlug()
        val link = _radarLinkState.value
        val heardAtMs = dashcamHeardAtMs(nowMs, link)
        val input = WalkAwayDecider.Input(
            nowMs = nowMs,
            config = WalkAwayDecider.Config(
                // The rider's own switch only. The overlay's camera-off
                // warning is a separate choice and does not gate the alarm
                // (`theDashcamAlarmDoesNotNeedTheOverlayWarning`).
                enabled = prefs.walkAwayAlarmEnabled &&
                    slug != null &&
                    // The radar-left-on alarm sounded first this off-episode
                    // (`theRadarLeftOnAlarmKeepsTheDashcamAlarmSilent`), or is
                    // about to. It names the camera only if it was heard within
                    // RADAR_LEFT_ON_CAMERA_HEARD_MS of the drop
                    // (`aCameraLastHeardEarlierIsNotNamed`); a camera heard
                    // again only after that stays unannounced for the episode.
                    link.walkAwayAlarmOwner.let { it == null || it == WalkAwayAlarmKind.DASHCAM } &&
                    !radarLeftOnPending(link) &&
                    // Bluetooth off since the drop: nothing can be heard, so
                    // no fire. An alarm already sounding keeps its stop
                    // (`bluetoothOffWhileItSoundsStillLetsItStop`).
                    !(link.adapterOffInEpisode && link.lastWalkAwayFireMs == null),
                thresholdMs = prefs.walkAwayAlarmThresholdSec * 1000L,
            ),
            // Snapshot the cluster once so the decider sees a coherent set
            // of fields rather than a sequence of independent volatile reads.
            // Streaming, not the open link: a failing attempt must not hold
            // off the alarm (`aFailingAttemptDoesNotHoldOffTheWalkAwayAlarm`).
            radarConnected = link.radarStreaming,
            radarOffSinceMs = link.radarOffSinceMs,
            dashcamHeardAtMs = heardAtMs,
            dashcamUnheardFromMs = maxOf(heardAtMs, lateWakeAtMs),
            dashcamSwitchedOff = selectedDashcamSwitchedOff(link),
            // The rider's own switches alone, not every hold in `enabled`
            // above. The address rather than the slug, which can be missing
            // for a camera still in use.
            alarmSwitchedOff = !prefs.walkAwayAlarmEnabled || prefs.activeDashcamMac == null,
            armed = link.walkAwayArmed,
            sessionTotalRadarConnectedMs = link.sessionRadarConnectedMs,
            lastFireMs = link.lastWalkAwayFireMs,
            dismissedForEpisode = link.walkAwayDismissed,
        )
        when (WalkAwayDecider.decide(input)) {
            WalkAwayDecider.Action.FIRE -> {
                postWalkAwayNotification()
                startWalkAwayAlarm()
                releaseWalkAwayWakeLock()
                // Decided on a snapshot. The radar's first frame, or the
                // rider's Dismiss or Snooze, can land before the post and
                // start above, and its cancel and stop then ran first, so
                // undo this tick's post and start when the episode has ended
                // or been dismissed
                // (`aReconnectBetweenTheFireDecisionAndTheToneStillLeavesItStopped`,
                // `aDismissBetweenTheFireDecisionAndTheToneStillLeavesItStopped`).
                val offAt = link.radarOffSinceMs
                val after = _radarLinkState.updateAndGet {
                    if (it.radarOffSinceMs == offAt) {
                        it.copy(lastWalkAwayFireMs = nowMs, walkAwayAlarmOwner = it.walkAwayAlarmOwner ?: WalkAwayAlarmKind.DASHCAM)
                    } else {
                        it
                    }
                }
                if (after.radarOffSinceMs != offAt || after.walkAwayDismissed) {
                    cancelWalkAwayNotification()
                    stopWalkAwayAlarm()
                } else {
                    journal("walk-away alarm sounded: dashcam still heard")
                }
            }
            // A dismissed alarm keeps its fire time, so it reaches these too;
            // the rider's dismiss already has its line.
            WalkAwayDecider.Action.AUTO_DISMISS_SWITCHED_OFF -> {
                autoDismissWalkAway()
                if (!link.walkAwayDismissed) journal("walk-away alarm stopped: dashcam switched off")
            }
            WalkAwayDecider.Action.AUTO_DISMISS_NOT_HEARD -> {
                autoDismissWalkAway()
                if (!link.walkAwayDismissed) journal("walk-away alarm stopped: dashcam no longer heard")
            }
            WalkAwayDecider.Action.AUTO_DISMISS_SETTING -> {
                autoDismissWalkAway()
                if (!link.walkAwayDismissed) journal("walk-away alarm stopped by a settings change")
            }
            WalkAwayDecider.Action.NONE -> {}
        }
    }

    private fun autoDismissWalkAway() {
        cancelWalkAwayNotification()
        stopWalkAwayAlarm()
        _radarLinkState.update { it.copy(lastWalkAwayFireMs = null) }
    }

    /**
     * Radar-drop audio cue: a dropped radar link looks identical to a clear
     * road on the overlay, and the rider's eyes are on the road, so the
     * warning must be audible. Fires when the radar has been down for
     * [RADAR_DROP_THRESHOLD_MS] while riding is confirmed, then repeats every
     * [RADAR_DROP_CUE_INTERVAL_MS] - until reconnect on the live-eBike path,
     * capped at [RadarDropDecider.MAX_LATCH_ONLY_CUES] per off-episode on the
     * latch-only path, and vetoed outright by a last-known-locked bike (see
     * [RadarDropDecider.ridingConfirmed]).
     *
     * Riding-confirmed via EITHER a fresh eBike `system_locked == false` OR the
     * radar-activity latch ([radarActivityFreshAtDrop], sampled at the drop):
     * the rider was moving above walking pace just before the link dropped, or
     * - where the radar cannot report that and no eBike can either - a vehicle
     * was reported just before it. The
     * eBike path is mutually exclusive with the walk-away alarm, and so is the
     * radar-activity speed latch, which reaches the radar-only / no-eBike rider
     * without a ride-end false fire (a dismount's speed has been ~0 since the
     * stop, so the latch is stale); the track-presence path is NOT exclusive
     * (see the WALK-AWAY EXCLUSIVITY note in [RadarDropDecider], and
     * `DashcamRidingGateTest.trafficJustBeforeTheDropStillArmsIt`). Full design
     * rationale + scenario matrix there too.
     *
     * A ride the radar has not been up during takes the same cue and latch,
     * timed from the ride's start: [noRadarGraceMs] before the first cue,
     * capped at [RadarDropDecider.MAX_LATCH_ONLY_CUES], live eBike
     * confirmation only, a radar paired, and the
     * [RadarLinkVisualDecider.LinkVisual.NO_RADAR] banner from the first cue
     * while the bike still shows the ride. That covers a radar never switched
     * on and a later ride whose radar stayed off since the last one, which
     * therefore waits the grace rather than cueing on the first riding tick
     * (`RadarLinkCoordinatorTest`, riding with no radar this ride).
     */
    fun evaluateRadarDrop(nowMs: Long) {
        val snap = eBikeSnapshot()
        // Published for the home screen's parked question
        // (`theBikesLockReachesTheStateTheHomeScreenAsksFrom`).
        val bikeLocked = snap?.systemLocked == true
        var link = _radarLinkState.updateAndGet {
            if (it.bikeLocked == bikeLocked) it else it.copy(bikeLocked = bikeLocked)
        }
        val ebikeAgeMs = nowMs - eBikeSnapshotAtMs()
        val ridingSince = eBikeRidingSinceMs(nowMs)
        val ridingFresh = ridingSince != null
        // "I've parked" covers the ride it ended. A riding run that begins
        // after the tap is a new ride, which the tap must not silence
        // (`aParkedTapDoesNotSilenceTheNextRideWithoutTheRadar`).
        val tappedAt = link.rideEndedAtMs
        if (link.rideEndedByRider && ridingSince != null && tappedAt != null && ridingSince > tappedAt) {
            link = _radarLinkState.updateAndGet {
                if (it.rideEndedAtMs == tappedAt) it.copy(rideEndedByRider = false, rideEndedAtMs = null) else it
            }
        }
        // The live eBike signal alone: what dates a ride, and what keeps a cue
        // uncapped after a mid-ride drop.
        val liveEBikeConfirmed = RadarDropDecider.ridingConfirmed(
            systemLocked = snap?.systemLocked,
            snapshotAgeMs = ebikeAgeMs,
            freshMs = RADAR_DROP_EBIKE_FRESH_MS,
            eBikeRidingFresh = ridingFresh,
        )
        trackRide(nowMs, link, ridingSince.takeIf { liveEBikeConfirmed })
        val rideStart = rideStartMs
        val noRadarRide = rideStart != null && !radarUpDuring(link, rideStart)
        val warnNoRadar = noRadarRide && noRadarWarningArmed()
        // Non-null for the whole of a ride with no radar, so a stop never
        // reads as the radar coming back.
        val noRadarRideMs = rideStart?.takeIf { noRadarRide }?.let { nowMs - it }
        val downForMs = noRadarRideMs ?: link.radarOffSinceMs?.let { nowMs - it }
        // Dead-radar banner: cohort-aware + bounded (see RadarLinkVisualDecider).
        // eBike riders -> "...but bike unlocked" while unlocked, hidden once the
        // bike is locked, capped by a forgot-to-lock backstop; radar-only ->
        // plain message, retires after the short cap unless the rider opted into
        // persistence. Locked is STICKY regardless of snapshot freshness: locking
        // the bike is itself what makes it sleep and drop the eBike link, so the
        // lock reading inevitably ages out - a freshness gate here mis-reads a
        // just-parked bike as "unlocked" for minutes. A lock
        // the bike has stopped sending is forgotten when the radar begins a
        // ride (forgetEBikeLock); within one ride it stands until the bike
        // sends another reading. A last-known-UNLOCKED stale snapshot keeps the
        // banner up, which is the ambiguous mid-ride Flow+radar dropout the
        // banner must survive. Must run before the isPaused
        // early-return so a pause HIDES the banner (decide() returns LIVE when
        // paused); the eager hide on reconnect lives in markConnected.
        // Two sources, one meaning: the bike says it is locked, or the rider
        // said so on the main screen. A radar-only rider had no way to say it,
        // which is why the app was left inferring a ride end from traffic.
        val explicitParked = link.parked
        // New-ride edge, handed over by markConnected so this latch keeps one
        // writer. Consumed here: clearing the flag from the tick is safe
        // because `update` is a CAS loop, unlike a bare volatile write.
        // Not a latch from this ride's no-radar warning, whose "back" pulse is
        // due now (`theBackPulseSurvivesARadarConnectThatStartsANewRide`).
        if (link.newRideAtConnect) {
            if (!latchIsNoRadarRide) {
                radarDropLastCueMs = null
                radarDropCueCount = 0
            }
            _radarLinkState.update { it.copy(newRideAtConnect = false) }
        }
        // Ride-over reset. An explicit lock ends the ride, so this off-episode's
        // cue latch must not survive into the next power-on: the latch is what
        // arms the reconnect acknowledgement pulse, and a stale one would fire it
        // when TOMORROW's radar link comes up - a lone beep acknowledging a drop
        // the rider heard yesterday. The off-episode itself (radarOffSinceMs)
        // deliberately survives; only the cue bookkeeping is closed out.
        if (explicitParked) {
            radarDropLastCueMs = null
            radarDropCueCount = 0
            latchIsNoRadarRide = false
        }
        // A ride with no radar sets its banner after this tick's cue decision,
        // so it is up on the tick the first warning sounds; here only when it
        // stays hidden.
        if (!noRadarRide) {
            setReconnectBanner(
                RadarLinkVisualDecider.decide(
                    radarEverLive = link.sessionRadarConnectedMs > 0L,
                    everSawTrack = everSawTrack(),
                    radarDownForMs = downForMs,
                    visualThresholdMs = RADAR_DROP_VISUAL_THRESHOLD_MS,
                    paused = prefs.isPaused,
                    bikeReadsUnlocked = snap?.systemLocked == false,
                    explicitParked = explicitParked,
                    ebikeMaxMs = RADAR_BANNER_EBIKE_MAX_MS,
                    radarOnlyMaxMs = RADAR_BANNER_RADAR_ONLY_MAX_MS,
                    radarOnlyPersistent = prefs.reconnectBannerPersistent,
                ),
            )
        } else if (!warnNoRadar || prefs.isPaused) {
            setReconnectBanner(RadarLinkVisualDecider.LinkVisual.LIVE)
        }
        val downPastThreshold = !noRadarRide &&
            link.sessionRadarConnectedMs > 0L &&
            downForMs != null &&
            downForMs >= RADAR_DROP_THRESHOLD_MS
        // A radar that came back during a pause keeps its latch, so the "back"
        // pulse sounds when the pause ends: late, but still true, and it answers
        // the drop the rider last heard. Deliberate, pinned by
        // `aRadarBackDuringAPauseIsAcknowledgedWhenThePauseEnds`; do not clear
        // the latch here.
        if (prefs.isPaused) {
            // Not as a reason an alert was held back: none may have been due.
            // One of the reasons below can still hold it once the pause ends
            // (`aPauseWithTheRadarOffIsJournalledOncePerDrop`).
            if (downPastThreshold && radarDropPauseLoggedFor != link.radarOffSinceMs) {
                radarDropPauseLoggedFor = link.radarOffSinceMs
                journal("alerts paused with the radar off")
            }
            return
        }
        // The Experimental toggle is read per tick rather than at the drop, so
        // a rider who switches it off on hearing an unwanted cue silences the
        // REST of this off-episode, not merely the next one.
        val trackConfirmed = trackFreshAtDrop && prefs.radarDropTrackFallbackEnabled
        // The rider's declaration must reach the CUE gate, not just the banner.
        // Reaching only the reset above uncaps the cue instead of silencing it.
        // A ride with no radar has no drop, so the latches sampled at one say
        // nothing about it: only the live eBike confirms it.
        val ridingConfirmed = if (noRadarRide) {
            warnNoRadar &&
                RadarDropDecider.ridingConfirmed(
                    systemLocked = snap?.systemLocked,
                    snapshotAgeMs = ebikeAgeMs,
                    freshMs = RADAR_DROP_EBIKE_FRESH_MS,
                    eBikeRidingFresh = ridingFresh,
                    riderEndedRide = link.rideEndedByRider,
                )
        } else {
            RadarDropDecider.ridingConfirmed(
                systemLocked = snap?.systemLocked,
                snapshotAgeMs = ebikeAgeMs,
                freshMs = RADAR_DROP_EBIKE_FRESH_MS,
                eBikeRidingFresh = ridingFresh,
                radarActivityFreshAtDrop = radarActivityFreshAtDrop || trackConfirmed,
                riderEndedRide = link.rideEndedByRider,
            )
        }
        // Latch-only = riding is confirmed, but not by a live eBike signal:
        // that path gets the per-episode repeat cap, and so does a ride with
        // no radar (a live "unlocked" after a mid-ride drop genuinely
        // re-confirms riding every tick and stays uncapped). Hoisted: the
        // journal below needs the same answer, and the two must not drift.
        val latchOnly = !noRadarRide && ridingConfirmed && !liveEBikeConfirmed
        val episodeKey = if (noRadarRide) rideStart else link.radarOffSinceMs
        if (episodeKey != null && episodeKey != radarDropLatchOffSinceMs) {
            radarDropLastCueMs = null
            radarDropCueCount = 0
        }
        // Read once, so the grace the cue waits and the one its journal line
        // names cannot differ.
        val longOfflineCapSec = prefs.radarLongOfflineCapSec
        val decision = RadarDropDecider.decide(
            // A ride with no radar is the radar being missing, which is all
            // this gate asks, even though it has never been live.
            radarEverLive = link.sessionRadarConnectedMs > 0L || noRadarRide,
            radarDownForMs = downForMs,
            ridingConfirmed = ridingConfirmed,
            nowMs = nowMs,
            thresholdMs = if (noRadarRide) noRadarGraceMs(longOfflineCapSec) else RADAR_DROP_THRESHOLD_MS,
            cadenceMs = RADAR_DROP_CUE_INTERVAL_MS,
            lastCueMs = radarDropLastCueMs,
            capped = latchOnly || noRadarRide,
            cueCount = radarDropCueCount,
        )
        // The latch resets lazily here on the next tick that sees the radar
        // back up (downForMs == null), NOT eagerly in markConnected like
        // the walk-away state. Safe because a fresh drop re-stamps
        // radarOffSinceMs and restarts below the threshold.
        radarDropLastCueMs = decision.lastCueMs
        radarDropCueCount = decision.cueCount
        radarDropLatchOffSinceMs = episodeKey
        latchIsNoRadarRide = decision.lastCueMs != null && noRadarRide
        if (warnNoRadar) {
            // Up from the first warning, so a glance explains the sound, and
            // held through stops while the bike still shows the ride.
            val visual = if (latchIsNoRadarRide && ridingFresh) {
                RadarLinkVisualDecider.LinkVisual.NO_RADAR
            } else {
                RadarLinkVisualDecider.LinkVisual.LIVE
            }
            setReconnectBanner(visual)
        }
        if (decision.fire && noRadarRide) {
            val sounded = playRadarLost(loggedCue = decision.cueCount)
            clog("# no_radar_cue ride_ms=$downForMs system_locked=${snap?.systemLocked} cue_count=${decision.cueCount}")
            // Every cue: the path is capped, so it cannot flood the journal.
            // The ride time says whether the cue came on time. Rounded up, as
            // the grace is, so an on-time cue never reads as early
            // (`anOnTimeCueNeverReadsAsEarlierThanItsGrace`).
            val rideSec = ((noRadarRideMs ?: 0L) + 999) / 1000
            if (decision.cueCount == 1) appliedGraceSec = noRadarGraceSec(longOfflineCapSec)
            if (sounded) {
                journal("no-radar alert sounded (cue ${decision.cueCount}, $rideSec s into the ride, grace $appliedGraceSec s)")
            } else {
                journal("no-radar alert kept silent by a call (cue ${decision.cueCount}, $rideSec s into the ride, grace $appliedGraceSec s)")
            }
        } else if (decision.fire) {
            val soundedBefore = radarDropSoundedLoggedFor
            val logged = latchOnly || soundedBefore != link.radarOffSinceMs
            // Before the handover, since a failure undoes it from the beeper's
            // thread, which can be ahead of this one.
            if (logged) radarDropSoundedLoggedFor = link.radarOffSinceMs
            val sounded = playRadarLost(loggedCue = decision.cueCount.takeIf { logged })
            if (!sounded) radarDropSoundedLoggedFor = soundedBefore
            clog(
                "# radar_drop_cue down_ms=${downForMs ?: -1L} " +
                    "system_locked=${snap?.systemLocked} ebike_age_ms=$ebikeAgeMs " +
                    "cue_count=${decision.cueCount}",
            )
            // The line above reaches a file on almost no install: the capture
            // writer is closed by the link teardown before the first cue is due
            // at RADAR_DROP_THRESHOLD_MS. Without this the app records a rider
            // silencing the alert and not the alert itself, which reads as the
            // rider silencing nothing.
            // Every cue on the latch-only path; on the live eBike one the first
            // to sound, the first of all if a call kept it silent, and once a
            // drop the next after one that could not play
            // (`theFirstDeadRadarAlertToSoundAfterACallIsJournalledForAnEBikeRiderToo`,
            // `aPhoneThatCanPlayNothingJournalsTwoOfAnEBikesAlertsADrop`).
            // The asymmetry is the point: the latch-only path is
            // bounded at MAX_LATCH_ONLY_CUES by construction, and whether a
            // stop ran that cap to completion is the diagnostic the cap itself
            // was added from - the more so now the window is a rider setting
            // with nothing measured past 45 s. The live-eBike path has no cap
            // at all: it re-fires every RADAR_DROP_CUE_INTERVAL_MS for as long
            // as the bike reports unlocked, so a bike parked in range with the
            // radar off would fill the journal's trim in about a day.
            if (sounded && logged) {
                journal("dead-radar alert sounded (cue ${decision.cueCount})")
            } else if (!sounded && (latchOnly || decision.cueCount == 1)) {
                journal("dead-radar alert kept silent by a call (cue ${decision.cueCount})")
            }
        }
        // Why the alert is held back, for a report of one that never came: once
        // per drop, and at the end of most rides
        // (`anAlertHeldBackJournalsWhyOncePerDrop`,
        // `aRideWithNoRadarAfterADropDoesNotJournalItsHeldAlertAgain`).
        if (downPastThreshold && !ridingConfirmed && radarDropSuppressLoggedFor != link.radarOffSinceMs) {
            radarDropSuppressLoggedFor = link.radarOffSinceMs
            clog(
                "# radar_drop_suppressed down_ms=$downForMs reason=riding-not-confirmed " +
                    "system_locked=${snap?.systemLocked} ebike_age_ms=$ebikeAgeMs",
            )
            if (link.rideEndedByRider) {
                journal("dead-radar alert held back: the rider ended the ride")
            } else if (bikeLocked) {
                journal("dead-radar alert held back: the eBike read locked")
            } else {
                journal("dead-radar alert held back: riding not confirmed")
            }
        }
        // Reconnect acknowledgement: fires once on the tick the radar comes
        // back up, but only when a drop cue had been raised this down-episode
        // (decided in [RadarDropDecider]). Closes the ambiguity a bare silence
        // leaves after a drop cue - "back" vs "still dead".
        if (decision.fireReconnect) {
            alertBeeper()?.playRadarReconnected()
            clog("# radar_reconnect_cue")
        }
        // Reads the link again, so a reconnect that lands mid-tick (clearing
        // radarOffSinceMs after the snapshot above) can't fire on a stale
        // down-duration and re-latch past markConnected's eager reset.
        evaluateForgotToLock(nowMs)
    }

    /** False when a call keeps the cue silent: asked here for the journal, as
     *  the beeper asks again on its own thread and does not report a cue it
     *  withheld (`aDeadRadarAlertACallKeptSilentIsNotJournalledAsSounded`).
     *  Asked only once the cue is handed over, and a throw counts as no call,
     *  so nothing the journal needs can hold or lose the alert
     *  (`aCallCheckThatThrowsNeitherHoldsTheDeadRadarAlertNorEndsTheTick`).
     *  [loggedCue]: the cue's number, if it gets a line when it sounds. */
    private fun playRadarLost(loggedCue: Int?): Boolean {
        lostCueLogged = loggedCue
        val beeper = alertBeeper() ?: return true
        beeper.playRadarDropped()
        return try {
            !beeper.suppressForCall()
        } catch (_: Throwable) {
            true
        }
    }

    /** The cue [playRadarLost] last handed over failed to play. Called on the
     *  beeper's thread. Logged for each line that says the alert sounded
     *  (`anAlertThatCannotPlayIsJournalledForEachLineThatSaysItSounded`), which
     *  can come after this one, so both name the cue. An eBike rider's next
     *  alert then gets its line too, once a drop, so a phone that can play
     *  nothing does not fill the log. */
    fun onRadarLostCueFailed() {
        val cue = lostCueLogged ?: return
        if (latchIsNoRadarRide) {
            journal("no-radar alert could not play (cue $cue)")
            return
        }
        journal("dead-radar alert could not play (cue $cue)")
        val drop = radarDropSoundedLoggedFor
        if (radarDropFailedLoggedFor != drop) {
            radarDropFailedLoggedFor = drop
            radarDropSoundedLoggedFor = null
        }
    }

    /** The reminder: the rider walked off (radar down + eBike snapshot stale =
     *  out of range) with the bike's last reading unlocked, the case the
     *  walk-away alarm stays silent for. Fires the wrist haptic once per
     *  off-episode; reset + cancelled on reconnect ([markConnected]). Not
     *  reached during a pause. */
    private fun evaluateForgotToLock(nowMs: Long): Unit = synchronized(forgotToLockGate) {
        if (forgotToLockWaitMs(nowMs) == 0L) {
            forgotToLockFired = true
            clearForgotToLockTimer()
            postForgotToLock()
            val downMs = _radarLinkState.value.radarOffSinceMs?.let { nowMs - it }
            clog("# forgot_to_lock_alert down_ms=$downMs ebike_age_ms=${nowMs - eBikeSnapshotAtMs()}")
        } else {
            syncForgotToLockTimer(nowMs)
        }
    }

    /** Null while it cannot come; for a rider with no eBike, always. */
    private fun forgotToLockWaitMs(nowMs: Long): Long? {
        val link = _radarLinkState.value
        return ForgotToLockDecider.waitMs(
            enabled = prefs.forgotToLockAlertEnabled,
            radarEverLive = link.sessionRadarConnectedMs > 0L,
            radarDownForMs = link.radarOffSinceMs?.let { nowMs - it },
            systemLocked = eBikeSnapshot()?.systemLocked,
            snapshotAgeMs = nowMs - eBikeSnapshotAtMs(),
            freshMs = RADAR_DROP_EBIKE_FRESH_MS,
            downThresholdMs = FORGOT_LOCK_DOWN_THRESHOLD_MS,
            alreadyFired = forgotToLockFired,
        )
    }

    /** Sets the timer when the reminder can come and none is set, and takes it
     *  away when it cannot. A set one is never moved: readings come several a
     *  second, so one that fires early sets itself again for the time missing
     *  (`theLockTimerFollowsTheReadingsWithoutBeingSetAtEach`). Two ticks
     *  after the reminder is due, so on a phone that stays awake the tick
     *  brings it (`onAPhoneThatStaysAwakeTheTickStillBringsTheLockReminder`). */
    private fun syncForgotToLockTimer(nowMs: Long): Unit = synchronized(forgotToLockGate) {
        val waitMs = forgotToLockWaitMs(nowMs)
        if (waitMs == null) {
            clearForgotToLockTimer()
        } else if (!forgotToLockTimerSet && !prefs.isPaused) {
            forgotToLockTimerSet = true
            setForgotToLockTimer(waitMs + LATE_TICK_MS) {
                synchronized(forgotToLockGate) {
                    forgotToLockTimerSet = false
                    if (!prefs.isPaused) evaluateForgotToLock(clock())
                }
            }
        }
    }

    private fun clearForgotToLockTimer() {
        forgotToLockTimerSet = false
        cancelForgotToLockTimer()
    }

    /** The eBike sent a reading, which on a sleeping phone may be all that runs:
     *  a lock takes the reminder's timer away and an unlock sets it
     *  (`aLockTakesTheTimerAwayAndAnUnlockBringsItBack`). */
    fun onEBikeReading() {
        if (_radarLinkState.value.radarOffSinceMs == null || forgotToLockFired) return
        val unlocked = eBikeSnapshot()?.systemLocked == false
        if (unlocked != forgotToLockTimerSet) syncForgotToLockTimer(clock())
    }

    /** Called inside the alarm that ends a pause, which keeps the phone awake
     *  for nothing it queues
     *  (`ForgotToLockServiceTest.aPausesAlarmSetsTheReminders`). */
    fun onPauseEnded() = syncForgotToLockTimer(clock())

    companion object {
        /** Radar-drop cue: continuous radar-off time before the first cue.
         *  Deliberately generous so the normal end-of-ride wind-down (radar
         *  off around when the dashcam goes off) never trips it. */
        const val RADAR_DROP_THRESHOLD_MS = 60_000L

        /** Dead-radar banner: continuous radar-off time before the overlay marks
         *  the rear blind. Far shorter than the audio cue's 60s because a
         *  glanceable status banner is cheap (not an interruptive nag). 10s rides
         *  through normal reconnects (corpus median 8.4s, floor 5.3s) and marks
         *  the screen only once a drop is likely real. */
        const val RADAR_DROP_VISUAL_THRESHOLD_MS = 10_000L

        /** Radar-only banner retire cap: down-duration after which the banner
         *  hides for a rider with no eBike lock signal (~30s visible past the
         *  10s threshold). Avoids a permanent overlay; the rider can opt into
         *  persistence (`Prefs.reconnectBannerPersistent`). See
         *  [RadarLinkVisualDecider]. */
        const val RADAR_BANNER_RADAR_ONLY_MAX_MS = 40_000L

        /** eBike banner forgot-to-lock backstop: down-duration after which an
         *  eBike rider's still-unlocked banner retires anyway. Generous (5 min)
         *  because the repeating audio cue keeps warning after the visual caps,
         *  and an unlocked-but-radar-down state is a useful "you forgot to lock"
         *  hint until then. See [RadarLinkVisualDecider]. */
        const val RADAR_BANNER_EBIKE_MAX_MS = 300_000L

        /** Radar-drop cue re-fire gap while the radar stays down. */
        const val RADAR_DROP_CUE_INTERVAL_MS = 180_000L

        /** Time from the start of a ride with no radar to its first cue, at
         *  the default reconnect settings. The floor of [noRadarGraceMs]. */
        const val NO_RADAR_GRACE_MS = 90_000L

        /** How long before a ride's start a radar that was up still counts as
         *  having joined it. The start is the riding confirmation, or the last
         *  parked tick if later. The confirmation comes after the bike has been
         *  wheeled out and moving for a while, so a radar that dropped then is
         *  a drop, not a radar left off (`aDropWhileWheelingOutStaysOnTheDropPath`). */
        const val RADAR_UP_BEFORE_RIDE_MS = 120_000L

        /** Allowance for one connect attempt once the reconnect loop wakes. An
         *  estimate: how long a just-powered radar takes to connect is not
         *  measured. Read by [noRadarGraceMs] and [connectingStretchGapMs]. */
        const val NO_RADAR_CONNECT_MARGIN_MS = 30_000L

        /** The no-radar grace for a rider's long-offline reconnect cap. The loop
         *  sleeps up to that cap plus jitter between attempts, and a radar
         *  switched on mid-sleep waits for the sleep to end, so the warning
         *  outlasts the longest sleep plus [NO_RADAR_CONNECT_MARGIN_MS]. At the
         *  default 30 s cap that is [NO_RADAR_GRACE_MS]
         *  (`theGraceOutlastsALongReconnectPause`). */
        fun noRadarGraceMs(longOfflineCapSec: Int): Long {
            val capMs = longOfflineCapSec * 1_000L
            val longestSleepMs = capMs + (capMs * RECONNECT_JITTER_FRACTION).toLong()
            return maxOf(NO_RADAR_GRACE_MS, longestSleepMs + NO_RADAR_CONNECT_MARGIN_MS)
        }

        /** [noRadarGraceMs] in whole seconds, rounded up, as Settings shows it
         *  and the journal records it (`theGraceRoundsUpToTheSecond`). */
        fun noRadarGraceSec(longOfflineCapSec: Int): Int = ((noRadarGraceMs(longOfflineCapSec) + 999) / 1_000).toInt()

        /** The longest between the end of one connect attempt and the link
         *  opening on the next: the reconnect loop's longest sleep, the larger
         *  of its backoff ceiling and the parked reconnect interval plus jitter, and
         *  [NO_RADAR_CONNECT_MARGIN_MS] for the attempt. A link opened within it
         *  is one condition for continuing the connecting stretch; [markLinkOpen]
         *  lists the others (`ConnectingStretchTest`). */
        fun connectingStretchGapMs(longOfflineCapSec: Int): Long {
            val ceilingMs = maxOf(RADAR_RECONNECT_BACKOFF_MAX_MS, longOfflineCapSec * 1_000L)
            return ceilingMs + (ceilingMs * RECONNECT_JITTER_FRACTION).toLong() + NO_RADAR_CONNECT_MARGIN_MS
        }

        /** Max age of the eBike snapshot for its `system_locked` to be trusted
         *  by the radar-drop cue. Older than this means the eBike link has
         *  itself dropped (rider left), so "unlocked" can't be believed. */
        const val RADAR_DROP_EBIKE_FRESH_MS = 30_000L

        /** Min radar-down time before the forgot-to-lock reminder is considered:
         *  long enough that the rider has actually walked off, not a mid-ride
         *  radar blip. See [ForgotToLockDecider]. */
        const val FORGOT_LOCK_DOWN_THRESHOLD_MS = 30_000L

        /** Same trust window for the walk-away arming gate: a `system_locked =
         *  false` older than this is a stale reading from before the eBike link
         *  dropped and must NOT suppress arming. Separate from the radar-drop
         *  constant so the two gates can be tuned independently. */
        const val WALKAWAY_EBIKE_FRESH_MS = 30_000L

        /** Bike speed (m/s) above which a radar frame counts as riding activity
         *  for the radar-only drop-cue confirmation. 2.0 m/s (7.2 km/h) sits
         *  clearly above a walk - a rider pushing a dismounted bike (~1.3 m/s)
         *  does NOT count, so the signal falls to ~0 at a dismount. One
         *  definition, shared with the eBike cohort's [RidingSpeedGate]: the two
         *  paths must not drift to different ideas of walking pace. */
        const val RADAR_DROP_WALKING_PACE_MS = RidingSpeedGate.WALKING_PACE_MS

        /** Radar-activity freshness window for the drop cue: how recently before
         *  the drop the rider must have been moving above walking pace for the
         *  radar-only cue to fire. 30 s is the largest window that stays inside
         *  the typical 30-60 s park-then-fiddle spell that precedes a deliberate
         *  power-off, so a dismount stays silent (the hard constraint). Measured
         *  on the ride-capture corpus: at 30 s this false-fires on 4 of 76
         *  genuine ride-ends (45 s hits 11, including a real 42 s
         *  fiddle-then-power-off), still catches every genuine moving drop, and
         *  leaves only stopped spells longer than 2 minutes uncovered (~1.2% of
         *  riding time - beyond any normal traffic light). Latched at the drop
         *  instant (see [RadarDropDecider.activityFreshAtDrop]). */
        const val RADAR_DROP_ACTIVITY_FRESH_MS = 30_000L

        /* The track-presence window is the rider's own
         * ([es.jjrh.bikeradar.data.Prefs.radarDropTrackWindowSec]), read at the
         * drop in [markDisconnected]. It defaults to the same 30 s
         * [RADAR_DROP_ACTIVITY_FRESH_MS] uses and is a separate quantity: the
         * two were measured against different questions, and a rider stretching
         * one must not move the other. Both are window arguments to the same
         * pure function, so nothing but
         * `theSpeedGateKeepsItsOwnWindowWhateverTheRiderChooses` keeps them
         * apart. */

        /** Ride-wakelock acquire FLOOR: hold the CPU if the drop looks like a
         *  live ride within this window - the rider moving above walking pace,
         *  or, on a stream with no rider speed for a rider with no eBike, a
         *  vehicle reported. A floor rather than the whole rule, because the
         *  effective track window is the larger of this and the rider's own
         *  ([es.jjrh.bikeradar.data.Prefs.radarDropTrackWindowSec]); at the
         *  default 30 s that is this constant, and a rider who stretches theirs
         *  past 120 s widens the acquire with it
         *  (`aLongWindowWidensTheRideWakeLockWithIt`). So the "a radar dropping
         *  long after the rider parked does not acquire it" property holds at
         *  the default window and is a trade the rider makes above it; the hold
         *  is capped at [RIDE_WAKELOCK_CAP_MS] either way.
         *
         *  The drop-cue toggle does not gate this floor, because the lock also
         *  protects the walk-away timers of a rider who switched that cue off.
         *  It does gate the widening above it, which serves the cue alone.
         *  Wider than the cue's [RADAR_DROP_ACTIVITY_FRESH_MS] for the same
         *  reason: the wakelock covers the walk-away timers, not just the cue. */
        const val RIDE_WAKELOCK_ACTIVITY_FRESH_MS = 120_000L

        /** Hard cap on the ride wakelock (PowerManager auto-releases at this
         *  age even if every explicit release path is missed). Sized to outlast
         *  the first drop cue at [RADAR_DROP_THRESHOLD_MS] (60 s) AND its first
         *  repeat at 60 s + [RADAR_DROP_CUE_INTERVAL_MS] (240 s), with margin for
         *  tick latency, so a wedged off-episode still delivers both before the
         *  backstop fires. A reconnect or BLANK frees it sooner. */
        const val RIDE_WAKELOCK_CAP_MS = 300_000L

        /** The front camera counts as on with the radar when the phone heard
         *  it this recently before the drop ([dashcamHeardAtMs]): the most a
         *  camera answering every read ages on the ride's probe cadence, which
         *  reads at 20 s of heard age whatever sightings do to the shown one,
         *  on a 2 s tick, within the read timeout. The same sum as the
         *  overlay's camera freshness
         *  (`DashcamHeardWindowTest.aCameraHeardWithinOneProbeCycleOfTheDropIsNamed`,
         *  `sightingsDoNotHoldOffTheReadsThatNameTheCamera`). */
        const val RADAR_LEFT_ON_CAMERA_HEARD_MS = BikeRadarService.DASHCAM_FRESH_MS

        /** The walk-away wakelock's cap past the rider's threshold. */
        const val WALK_AWAY_WAKELOCK_SLACK_MS = 15_000L

        /** A walk-away tick more than this after the one before is a wake from
         *  a sleep both loops slept through: two of the 2 s ticks
         *  (`DashcamHeardWindowTest.aTickMoreThanTwoTicksAfterTheLastIsAWake`). */
        const val LATE_TICK_MS = 2 * BikeRadarService.WALKAWAY_TICK_MS

        /** "Never heard": far enough in the past that any window reads it
         *  stale, without the overflow `Long.MIN_VALUE` would give. */
        private const val NOT_HEARD = Long.MIN_VALUE / 2

        /** Cap on the radar-left-on wakelock: its check plus slack for a
         *  late tick (`theRadarLeftOnWakeLockOutlastsTheCheck`). */
        const val RADAR_LEFT_ON_WAKELOCK_CAP_MS = RadarLeftOnDecider.CHECK_MS + 15_000L

        /** A calibration change made this soon before Bluetooth goes off is
         *  taken as Bluetooth's doing and undone. An allowance, not a
         *  measurement: the stack ends its links as it turns off, moments
         *  before it reports off. The cost runs both ways for an ending this
         *  close before the rider turns Bluetooth off: a real switch-off loses
         *  its count, which only delays the alarm, and a real unclear ending
         *  keeps the count it would have reset. */
        const val ADAPTER_OFF_DROP_WINDOW_MS = 5_000L
    }
}
