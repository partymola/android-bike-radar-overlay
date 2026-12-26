// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * The rear radar's tail-light auto-mode: the day or night mode set at each
 * connect, the switch at sunset or sunrise, the mode a rider's press holds, and
 * the failure report. [RadarLinkController] owns the link and calls in here;
 * [RadarLightController] issues the writes.
 *
 * What lives on this class outlasts a connection. Each connection that
 * completes its handshake gets its own [Link], never a reused one: the jobs of a
 * link that ended are cancelled, not waited for, and a granted app's write can
 * outlive its link by up to [RadarLinkController.BRIDGE_WRITE_TIMEOUT_MS].
 */
internal class RadarTailLight(
    private val context: Context,
    private val prefs: Prefs,
    private val captureLog: CaptureLogManager,
    private val notifications: ServiceNotifications,
    private val journal: (String) -> Unit,
    /** Monotonic, for the hold's time limit. */
    private val clock: () -> Long,
    /** Wall clock, for sunrise and sunset. */
    private val wallClock: () -> Long,
    private val cueSounding: () -> Flow<Boolean>,
    private val radarGattActive: () -> Boolean,
) {
    /** The mode [type] the rider last picked with the button of the radar at
     *  [mac], or that a granted app set there since. A press makes a new hold,
     *  so an app's write asked for before it moves only the old one
     *  (`aPressWhileAGrantedAppsWriteAwaitsItsAnswerWins`). */
    class LightHold(val mac: String, @Volatile var type: Int)

    // While set, auto-mode is held off, and each connect sets the held mode
    // again, unless it is Off or a type the app does not know: a radar switched
    // off and on can come back in its first one
    // (`aPressedModeIsSetAgainOnceAfterAShortOffAndOn`).
    private val hold = AtomicReference<LightHold?>()

    @Volatile private var offSinceMs: Long? = null

    // Set when a tail-light failure alert goes out, cleared by a light write
    // that lands or a connect that starts a new ride. Here, not per
    // connection, so a flapping link alerts once a ride
    // (`aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`). Written only
    // under [failLock]; the one unlocked read decides only whether a
    // report waits on the hold.
    @Volatile private var failAlerted = false

    // Light writes landed, counted so a report can tell one landed since its
    // failure. A landing and a report's post take the lock, since a granted
    // app's write lands on a binder thread.
    @Volatile private var writesLanded = 0

    private val failLock = Any()

    /** A connect that starts a new ride, called before its first frame is
     *  counted (`aNewRideIsReArmedBeforeItsFirstFrameCanReport`). */
    fun onNewRide() {
        synchronized(failLock) { failAlerted = false }
    }

    /** A connection's teardown, one that failed its handshake included. */
    fun onLinkEnded() {
        // The hold's time runs from the end of the last connection that
        // completed its handshake
        // (`aFailedAttemptDoesNotRestartThePressesTimeLimit`).
        if (offSinceMs == null) offSinceMs = clock()
    }

    /**
     * Settles the hold and plans the light for a link to the radar at [mac]
     * that completed its handshake. [autoMode] is the auto-switch as the link
     * started; [light] is null on a radar with no control service. [v2Frames]
     * counts the frames the loop has consumed.
     *
     * [linkDown] is true once the link has ended; [linkGone] also once the app
     * has asked to end it, which a watchdog teardown does up to
     * [RadarLinkController.DISCONNECT_ANSWER_MS] sooner.
     */
    fun connect(
        mac: String,
        autoMode: Boolean,
        light: RadarLightController?,
        v2Frames: StateFlow<Int>,
        linkDown: () -> Boolean,
        linkGone: () -> Boolean,
    ): Link {
        // Radar tail-light auto day/night. The radar light shares the radar's
        // connection (no separate device), so the setup job sets the mode and
        // the dusk/dawn flip is scheduled beside it. The hold is settled before
        // the decode loop can read a press. It is dropped with the auto-switch
        // off, since this link's presses then go unseen
        // (`aConnectWithTheAutoSwitchOffDropsThePressedMode`), for another
        // radar (`aRadarStartedWithNoLoopRunningGetsNoModeHeldOnAnother`), and
        // past the rider's parked time as it is now
        // (`theAutomaticModeReturnsOnceTheRadarHasBeenOffTheParkedTime`,
        // `aParkedTimePickedWhileTheRadarIsOffIsTheOneItsPressIsHeldFor`).
        val holdMin = prefs.radarLongOfflineThresholdMinutes
        val held = hold.get()?.takeIf { hold ->
            when {
                !autoMode -> journal("radar light press forgotten: auto-switch off")
                hold.mac != mac -> journal("radar light press forgotten: another radar")
                RadarLightOverrideDecider.shouldClearOverride(offSinceMs, clock(), holdMin * 60_000L) ->
                    journal("radar light press forgotten: off for $holdMin min or more")
                else -> return@takeIf true
            }
            false
        }
        hold.set(held)
        offSinceMs = null
        // Neither Off nor a type the app does not know is set again
        // (`aPressToOffIsNeverSetAgain`,
        // `aPressToAModeTheAppDoesNotKnowIsNeverSetAgain`).
        val heldMode = held?.let { RadarLightController.fromType(it.type) }?.takeIf { it != RadarLightMode.OFF }

        val autoLight = if (autoMode) light else null
        var plan: LightAutoModeDecider.Plan? = null
        val planAtMs = wallClock()
        if (autoLight != null) {
            val today = java.time.Instant.ofEpochMilli(planAtMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            // Manual coordinates (if set) -> the approximate area -> London. Log the
            // source only, never the coordinates (a manual location is the
            // rider's home).
            val resolved = RideLocationResolver.resolve(
                prefs.manualLocationLat,
                prefs.manualLocationLon,
                LocationCache.current(),
            )
            val sunriseMs = SunsetCalculator.sunriseEpochMs(today, resolved.lat, resolved.lon)
            val sunsetMs = SunsetCalculator.sunsetEpochMs(today, resolved.lat, resolved.lon)
            Log.i(TAG, "radar light location source=${resolved.source}")
            val night = SunsetCalculator.isNight(planAtMs, sunriseMs, sunsetMs)
            plan = LightAutoModeDecider.plan(planAtMs, sunriseMs, sunsetMs, night, overrideActive = held != null)
            if (held != null && heldMode == null) journal("radar light left alone: the held mode is not one the app sets again")
        }
        return Link(mac, autoMode, autoLight, held, heldMode, plan, planAtMs, v2Frames, linkDown, linkGone)
    }

    /** One connection's light, from [connect]. */
    inner class Link(
        private val mac: String,
        private val autoMode: Boolean,
        private val autoLight: RadarLightController?,
        private val held: LightHold?,
        private val heldMode: RadarLightMode?,
        private val plan: LightAutoModeDecider.Plan?,
        private val planAtMs: Long,
        private val v2Frames: StateFlow<Int>,
        private val linkDown: () -> Boolean,
        private val linkGone: () -> Boolean,
    ) {
        private var lastLightKey: Int? = null
        private val pressedThisLink = java.util.concurrent.atomic.AtomicBoolean(false)

        // Set once a granted app asks for a light mode on this connection. Its
        // choice stands: the connect-time set makes no further try after it
        // (`aGrantedAppsChoiceStandsOverTheConnectTimeSet`,
        // `aGrantedAppsChoiceStandsOverTheHeldMode`).
        private val appSetLight = java.util.concurrent.atomic.AtomicBoolean(false)

        // Only a changed answer is logged: a consumer may set the light on
        // every vehicle, and the repeats would push the rest out of the
        // journal.
        private val lastGrantedWrite = java.util.concurrent.atomic.AtomicReference<Pair<RadarLightMode, Boolean>?>()

        private fun modeFor(phase: LightAutoModeDecider.Phase) = if (phase == LightAutoModeDecider.Phase.NIGHT) prefs.radarLightNightMode else prefs.radarLightDayMode

        // Only a link end cancels a light job. The first line is for a set it
        // cuts short mid-try, or whose last try it fails, which `setLight`
        // reads after the try; the second for one whose tries had all failed
        // before it (`aLinkLostDuringTheLightSetSoundsNoLightFailure`,
        // `aLastTryTheDropFailsEndsWithTheLink`,
        // `aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds`).
        private fun endedWithTheLink(phase: String, mode: RadarLightMode) = journal("radar light $phase mode=$mode ended with the link")

        private fun failedBeforeTheLinkEnded(phase: String, mode: RadarLightMode) = journal("radar light $phase mode=$mode failed before the link ended")

        // Null when the set landed, [stop] ended it or the link's end failed
        // its last try, else the frame count and the landed-write count at its
        // failure. A press stops the retries
        // (`aPressDuringTheSecondTryEndsTheRetries`,
        // `aPressDuringTheLastTryReportsNoFailure`). A try answered after the
        // loop read a press is not taken as landed, as it may have replaced the
        // rider's choice (`aSetAnsweredAfterAPressIsNotJournalledAsApplied`,
        // `aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent`);
        // a write answered before the press is sent stays landed
        // (`aButtonPressAndTheReconnectItHoldsAreJournalled`). No test reaches
        // a press that has arrived but is not yet read. [phase] is DAY, NIGHT,
        // or [HELD] for the held mode.
        private suspend fun setLight(
            controller: RadarLightController,
            phase: String,
            mode: RadarLightMode,
            stop: () -> Boolean,
        ): Pair<Int, Int>? {
            val ok = try {
                applyWithRetry(stop) { controller.setMode(mode) }
            } catch (e: CancellationException) {
                endedWithTheLink(phase, mode)
                throw e
            }
            if (ok && pressedThisLink.get()) {
                Log.i(TAG, "radar light $phase mode=$mode answered after a press")
                journal("radar light $phase mode=$mode answered after the rider changed the light")
                return null
            }
            val landedAtFailure = writesLanded
            val stopped = !ok && stop()
            Log.i(TAG, "radar light $phase mode=$mode " + if (stopped) "stopped" else "applied=$ok")
            if (ok) {
                journal("radar light $phase mode=$mode applied=true")
                writeLanded()
            }
            if (ok || stopped) return null
            if (linkDown()) {
                endedWithTheLink(phase, mode)
                return null
            }
            return v2Frames.value to landedAtFailure
        }

        // Reported only once the radar has streamed since the failure, on a
        // link still up that the app has not ended, and only while [stop] is
        // false. With nothing holding the tone it is posted alerting at once;
        // otherwise silent, then alerting with the tone once the audio is free
        // and the same checks still pass
        // (`aFrameAfterTheAppEndedTheLinkReportsNoFailure`,
        // `aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`,
        // `aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
        // `aHoldEndingAsTheRadarDisconnectsPostsNothingMore`). After an alert,
        // until a write lands or a new ride starts, it is posted silent only,
        // at once (`aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain`,
        // `twoReportsHeldTogetherAlertOnceAndSoundOnce`). A light write landed
        // since the failure ends the report with nothing more
        // (`aSwitchThatLandsBeforeTheFrameLeavesTheFailureUnreported`,
        // `aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`,
        // `aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`).
        // An alert is journalled
        // (`aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`). linkDown is
        // set before the teardown cancels this job, and isActive covers a
        // cancel landing just as the wait returns, which no test does; nor does
        // any test reach the window while the unheld path reads quiet, or a
        // landing just before a silent post.
        private suspend fun reportFailedSet(
            phase: String,
            mode: RadarLightMode,
            framesAtFailure: Int,
            landedAtFailure: Int,
            stop: () -> Boolean,
        ) {
            fun landedSince() = writesLanded != landedAtFailure
            try {
                v2Frames.first { it > framesAtFailure }
            } catch (e: CancellationException) {
                failedBeforeTheLinkEnded(phase, mode)
                throw e
            }
            if (linkGone()) {
                failedBeforeTheLinkEnded(phase, mode)
                return
            }
            if (stop() || landedSince()) return
            journal("radar light $phase mode=$mode applied=false")
            if (!failAlerted) {
                // What it waits on and plays: LightFailAudio.kt.
                val quiet = lightFailToneQuiet(context, prefs, wallClock, cueSounding())
                if (!quiet.first()) {
                    synchronized(failLock) {
                        if (landedSince()) return
                        postFailNotification(mode, silent = true)
                    }
                    quiet.first { it }
                }
                if (!currentCoroutineContext().isActive || linkGone() || stop()) return
            }
            val alert = synchronized(failLock) {
                if (landedSince()) return
                val first = !failAlerted
                failAlerted = true
                postFailNotification(mode, silent = !first)
                first
            }
            if (alert) {
                journal("radar light $phase mode=$mode alerted")
                playLightFailTone(TAG, "tail-light")
            }
        }

        /** The light-state subscribe's outcome, [on] when it took. Called
         *  straight after it, before any other write. */
        fun onLightStateSubscribe(on: Boolean) {
            // With no subscribe, this link's presses can go unseen, so its hold
            // is not the next link's: the connect-time set still writes it
            // (`aRefusedLightStateSubscribeEndsTheHoldWithItsLink`). A press
            // that arrives all the same is kept
            // (`aPressThatArrivesThoughTheSubscribeFailedIsHeld`).
            if (autoMode && !on && !linkGone()) {
                journal("radar light state subscribe failed")
                hold.compareAndSet(held, null)
            }
        }

        /** Runs a granted app's [write] of [mode], on the app's binder thread,
         *  and returns its answer. */
        fun forGrantedApp(mode: RadarLightMode, write: () -> Boolean): Boolean {
            appSetLight.set(true)
            val asked = hold.get()
            val ok = write()
            if (ok) {
                // Held in the press's place (`aGrantedAppsModeSetAfterAPressIsTheOneSetNext`).
                asked?.type = mode.typeByte
                writeLanded()
            }
            if (lastGrantedWrite.getAndSet(mode to ok) != (mode to ok)) {
                journal("radar light set for another app mode=$mode applied=$ok")
            }
            return ok
        }

        /** Sets the held mode, else the plan's, and returns once its tries are
         *  over. A failure's report goes on in [jobs], never in the calling
         *  job: the watchdog counts only once that one ends. */
        suspend fun connectTimeSet(jobs: CoroutineScope) {
            val initial = plan?.initial
            val phase = if (heldMode != null) HELD else initial?.name
            val mode = heldMode ?: initial?.let(::modeFor)
            if (autoLight != null && phase != null && mode != null) {
                val stop = { pressedThisLink.get() || appSetLight.get() }
                // In a job of its own, so the setup ends with its writes.
                // Undispatched, so a teardown already under way still
                // reaches the wait and journals the end.
                setLight(autoLight, phase, mode, stop)?.let { (frames, landed) ->
                    jobs.launch(start = CoroutineStart.UNDISPATCHED) { reportFailedSet(phase, mode, frames, landed, stop) }
                }
            }
        }

        /** Schedules the plan's dusk/dawn switch in [jobs], if it has one, for
         *  no sooner than the end of [setup]. */
        fun launchFlip(jobs: CoroutineScope, setup: Job) {
            val flipAt = plan?.flipAtMs
            val flipTo = plan?.flipTo
            if (autoLight != null && flipAt != null && flipTo != null) {
                // A press leaves the job running, but it then writes nothing
                // (`aPressDuringADuskSwitchLeavesNoLightLine`).
                jobs.launch {
                    // A plain delay, deliberately: a streaming radar sends
                    // several frames a second, which is expected to keep the
                    // phone awake.
                    kotlinx.coroutines.delay(flipAt - planAtMs)
                    // After the initial set, which may still be retrying
                    // (`aFlipDueDuringTheInitialSetComesAfterIt`).
                    setup.join()
                    // Read again: the rider can have turned it off since the
                    // connect (`theDuskSwitchWritesNothingOnceTheAutoSwitchIsOff`).
                    if (radarGattActive() && !pressedThisLink.get() && prefs.radarLightAutoModeEnabled) {
                        val mode = modeFor(flipTo)
                        // Once it starts, only a press or the link's end stops
                        // it. An app's request does not: the switch still
                        // overwrites the app's choice, so its failure is still
                        // the rider's to hear, though an app's write that lands
                        // ends its report as any landed write does
                        // (`aDuskSwitchStillWritesAfterAGrantedAppSetTheLight`,
                        // `aGrantedAppsRequestBeforeADuskSwitchLeavesItsFailureReported`,
                        // `aGrantedAppsRequestAfterAFailedDuskSwitchLeavesItReported`,
                        // `aGrantedAppsRequestDuringTheHoldStillLeavesADuskSwitchReported`,
                        // `aPressDuringTheHoldLeavesADuskSwitchsSilentPostOnly`,
                        // `aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`).
                        val stop = { pressedThisLink.get() }
                        val (frames, landed) = setLight(autoLight, flipTo.name, mode, stop) ?: return@launch
                        reportFailedSet(flipTo.name, mode, frames, landed, stop)
                    }
                }
            }
        }

        /** A 2f14 notify, read by the decode loop. */
        fun onLightState(bytes: ByteArray) {
            // The switch as the link started, not as it is now: a press while
            // it is off for a moment still counts
            // (`aPressWhileTheAutoSwitchIsOffForPartOfALinkCounts`).
            if (autoMode) {
                RadarLightController.parseModeState(bytes)?.let { ms ->
                    val key = RadarLightOverrideDecider.key(ms.slot, ms.type)
                    // Each press moves the hold, one back to the link's first
                    // slot too (`pressesRoundToTheFirstModeSetThatOneAgain`).
                    if (RadarLightOverrideDecider.isOverride(lastLightKey, key)) {
                        hold.set(LightHold(mac, ms.type))
                        captureLog.clog("# radar_light_override (2f14 slot change) slot=${hexByte(ms.slot)} type=${hexByte(ms.type)}")
                        // Once a link (`eachPressIsCapturedAndTheLinksFirstIsJournalled`).
                        if (pressedThisLink.compareAndSet(false, true)) {
                            journal("radar light slot changed on the radar: auto-mode holds off")
                        }
                    }
                    lastLightKey = key
                }
            }
        }
    }

    /** Posts the tail-light failure notification, [silent] or alerting;
     *  `reportFailedSet` decides which and when. The radar cannot be read
     *  back, so a write it ACKs and the light then ignores goes unseen. */
    private fun postFailNotification(mode: RadarLightMode, silent: Boolean) {
        val modeName = context.getString(
            when (mode) {
                RadarLightMode.NIGHT_FLASH -> R.string.settings_lightmode_night_flash
                RadarLightMode.DAY_FLASH -> R.string.settings_lightmode_day_flash
                RadarLightMode.SOLID -> R.string.settings_lightmode_solid
                RadarLightMode.PELOTON -> R.string.settings_lightmode_peloton
                RadarLightMode.OFF -> R.string.settings_lightmode_off
            },
        )

        notifications.postRadarLightFail(modeName, silent)
    }

    /** An ACKed tail-light write, ours or a granted app's, is taken as the end
     *  of the fault: the entry leaves the shade and the next failure alerts in
     *  full (`aLandedSetTakesTheFailureOffTheShade`, `aFailureAfterALandedSetAlertsAgain`,
     *  `aGrantedAppsLandedWriteTakesTheFailureOffTheShadeAndRearmsItsAlert`).
     *  Our own write whose answer reaches the set after the loop has read a
     *  press on the light's button is not: the phone cannot tell which mode
     *  the radar ended in, so the entry stays and its alert stays spent
     *  (`aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent`). */
    private fun writeLanded() = synchronized(failLock) {
        writesLanded++
        failAlerted = false
        notifications.cancelRadarLightFail()
    }

    private companion object {
        const val TAG = "BikeRadar.Radar"

        /** The light lines' word for setting the held mode again, where an
         *  automatic set has DAY or NIGHT. */
        const val HELD = "HELD"
    }
}
