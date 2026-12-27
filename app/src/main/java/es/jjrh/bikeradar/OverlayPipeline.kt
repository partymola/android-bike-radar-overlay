// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.os.SystemClock
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.data.PrefsSnapshot
import es.jjrh.bikeradar.ipc.RadarOverlayGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Extracted overlay/alert pipeline. Owns the loop that consumes
 * [RadarStateBus] + [BatteryStateBus] + a tick flow and drives:
 *  - the on-screen [RadarOverlayView] (attach / detach / setState / battery-
 *    low badging / dashcam-status badging),
 *  - the [AlertBeeper] audio cues (proximity, urgent, clear), and the ride's
 *    record of each urgent warning once it is played,
 *  - close-pass detection (state-machine emission + HA event publish +
 *    [ClosePassStateBus] count + [RideStatsAccumulator] tally),
 *  - the per-ride dashcam status derivation,
 *  - the per-ride phone-battery sample line in the capture log.
 *
 * Side-effect boundaries ([OverlayHost], [PhoneBatterySource]) are injected
 * so the class is JVM-constructible without an Android Context - real callers
 * pass production wrappers, tests pass stubs.
 *
 * The class is service-scoped (allocated in [BikeRadarService.onCreate]) so
 * its cross-connection state (the phone-battery sample throttle) survives a
 * radar reconnect. Per-connection
 * state (overlay attach flag, decider instances, session-start timestamp,
 * dashcam-seen flag, close-pass discovery client) is allocated fresh inside
 * each [attach] call and torn down when the returned [Job] cancels.
 *
 * The loop runs on every emission of the three flows, so a tick or a battery
 * update re-sends the radar state it already had. The overlay and the dashcam
 * and battery badges run on every emission, and the HA discovery retry on
 * every emission of a frame from the radar, not a Debug scenario; ride
 * statistics, the alert decider and close-pass detection run only on a new
 * radar frame, since each treats a call as one
 * (`aCarInOneFrameIsNotAnnouncedOnTicksAlone`,
 * `aTickDoesNotArmACloseBesideTheRider`, `aStalledStreamAddsNoRideDistanceOnTicks`).
 * A frame a Debug scenario publishes is drawn and reaches no ride record,
 * alert decision or Home Assistant publish (`OverlayPipelineScenarioFrameTest`).
 *
 * Inputs that change at runtime (e.g. `cachedOverlayPrefs`, the eBike
 * snapshot) are read on each emission so the pipeline always sees the
 * latest value without bouncing through a re-subscription.
 */
internal class OverlayPipeline(
    private val prefs: Prefs,
    /** Provider, not an instance: the service rebuilds its HaClient when
     *  the stored credentials change, and a captured instance would keep
     *  publishing with the stale token until restart. The lambda deref is
     *  free on the `isConfigured` check each emission makes (no decryption - the
     *  service hands out an already-built client). It must be the same client
     *  until the credentials change: a new one is sent the close-pass
     *  discovery (`newCredentialsMidConnectionGetOneClosePassDiscovery`). */
    private val ha: () -> HaClient,
    private val beeper: AlertBeeper,
    private val overlayHost: OverlayHost,
    private val phoneBattery: PhoneBatterySource,
    private val rideStats: () -> RideStatsAccumulator,
    private val overlayPrefsSnapshot: () -> PrefsSnapshot,
    /** Read only through its age-checked [EBikeSnapshotCoordinator.snapshot],
     *  which ages on the coordinator's own clock.
     *  `OverlayPipelineDrivingTest.aStale*` pins the reads. */
    private val ebike: EBikeSnapshotCoordinator,
    /** Turn-aware alerting: the rider's current turn state
     *  ([TurnSensorController]) - TURNING defers the all-clear, HOLD
     *  anchors the adaptive post-turn tail. Consulted per frame;
     *  additionally gated on the Settings flag so a mid-ride toggle-off
     *  takes effect immediately. */
    private val turnState: () -> TurnStateDecider.State = { TurnStateDecider.State.IDLE },
    /** Start/stop hooks for the turn sensor, tied to the overlay session
     *  so the gyroscope only runs while a ride is live and the flag is
     *  on. Injected as lambdas to keep the pipeline JVM-constructible. */
    private val turnSensorStart: () -> Unit = {},
    private val turnSensorStop: () -> Unit = {},
    private val currentRadarMac: () -> String?,
    private val macToSlug: () -> Map<String, String>,
    private val clog: (String) -> Unit,
    /** Monotonic clock (elapsedRealtime) for the in-ride cue cadence -
     *  AlertDecider's urgent-repeat gap - so a wall-clock jump can't stall or
     *  early-fire a safety cue.
     *  Wall time (each emission's `now`) is kept for the cosmetic battery /
     *  dashcam freshness gates, the capture-log lines, and the close-pass emit
     *  cooldown (whose `now` is also the emitted unix-epoch event timestamp). */
    private val clockMono: () -> Long = { SystemClock.elapsedRealtime() },
    /** Dispatcher for the HA publish calls, which do blocking network I/O
     *  off the collect loop. Injectable so a test can put them on its own
     *  scheduler: under `runTest` a real dispatcher runs on wall-clock
     *  threads while the test's `delay` advances virtual time instantly, so
     *  a test waiting on a publish can time out before the publish has had
     *  any real time to run. Typed as a dispatcher, not a bare
     *  [kotlin.coroutines.CoroutineContext]: a context carrying no dispatcher
     *  would inherit `Dispatchers.Main` from the enclosing collect loop and
     *  put blocking network I/O on the main thread with nothing to catch it. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Each radar connection, with the name its link holds. */
    private val onRadarAttached: (deviceName: String) -> Unit = {},
) {

    // Cross-connection state. Sampling cadences must NOT reset on every
    // reconnect or a flaky link would replay the cues each time.
    @Volatile private var lastPhoneBatteryLogMs: Long = 0L

    /** Whether one of the ride's cues is sounding, and true for good once the
     *  beeper is released ([AlertBeeper.cueSounding]). The tail-light and
     *  dashcam-light failure alerts wait it out (`theFailToneWaitsForACueToEnd`,
     *  `aHeldFailureIsPostedSilentlyThenAgainWithItsTone`). */
    val cueSounding: StateFlow<Boolean> get() = beeper.cueSounding

    /**
     * Start the pipeline. Returns the [Job] driving the collect loop; the
     * caller cancels it on radar disconnect. Caller is responsible for
     * passing the [CoroutineScope] (service scope) and the BLE-advertised
     * `deviceName` (used as the HA close-pass entity name + diagnostic
     * suffix, and to name the ride's radar).
     */
    fun attach(scope: CoroutineScope, deviceName: String): Job {
        return scope.launch(Dispatchers.Main) {
            var overlayAdded = false
            val view = overlayHost.createView()
            val alerts = AlertDecider(
                onTurnDefer = { tailMs -> clog("# turn clear-defer tail_ms=$tailMs") },
                onGateEvent = clog,
            )
            val closePassDetector = ClosePassDetector()
            // The ride figure starts this connection's cars afresh, as the
            // detector does (`aCarCutOffByARadarDropIsNotCountedAfterTheReconnect`),
            // and the first frame counts the gap before it as a radar drop
            // (`eachAttachIsANewConnectionOfTheRide`).
            rideStats().apply {
                dropOpenTracks()
                markNewConnection()
            }
            // The slug the radar's battery and ride summary use, so a ride
            // started on this connection names the same Home Assistant device
            // (`RideRadarSlugTest.eachAttachNamesItsRadarAndItsFramesAreTheRides`).
            val rideRadarSlug = BikeRadarService.slug(deviceName)
            // Nothing it throws ends the connection's alerts
            // (`RideRadarSlugTest.anAttachCallbackThatThrowsDoesNotEndTheConnection`).
            try {
                onRadarAttached(deviceName)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "radar attach callback threw: ${t.javaClass.simpleName}")
            }
            if (prefs.turnAwareAlertsEnabled) turnSensorStart()
            // The client the close-pass discovery went through, landed or on its
            // way; the service replaces its client on new credentials, so those
            // get one of their own
            // (`aClosePassDiscoveryInFlightWhenTheCredentialsChangeStillGoesOnceToTheNewOnes`).
            val closePassDiscoveryClient = AtomicReference<HaClient?>(null)
            val sessionStartMs = System.currentTimeMillis()
            var seenDashcamThisSession = false
            var lastLoggedDashcamStatus: DashcamStatus? = null
            var lastAttachFailure: String? = null
            var lastFrame: RadarState? = null
            val ticker = flow {
                while (true) {
                    emit(Unit)
                    delay(BikeRadarService.DASHCAM_TICK_MS)
                }
            }
            try {
                combine(RadarStateBus.state, BatteryStateBus.entries, ticker) { s, b, _ -> s to b }
                    .collect { (state, batteries) ->
                        // Wall clock for the cosmetic freshness gates and the
                        // capture-log lines; monotonic for the in-ride cue
                        // cadences so a wall-clock jump can't stall/early-fire them.
                        val now = System.currentTimeMillis()
                        val nowMono = clockMono()
                        val overlayPrefs = overlayPrefsSnapshot()

                        maybeLogPhoneBattery(now)
                        val dashcamSlug = resolveDashcamSlug()
                        val dashcamEntry = dashcamSlug?.let { batteries[it] }
                        if (dashcamEntry != null) seenDashcamThisSession = true
                        val status = DashcamStatusDeriver.derive(
                            config = DashcamStatusDeriver.Config(
                                warnWhenOff = prefs.dashcamWarnWhenOff,
                                selectedSlug = dashcamSlug,
                            ),
                            entries = batteries,
                            nowMs = now,
                            sessionStartMs = sessionStartMs,
                            seenThisSession = seenDashcamThisSession,
                            freshMs = BikeRadarService.DASHCAM_FRESH_MS,
                            coldStartMs = BikeRadarService.DASHCAM_COLD_START_MS,
                        )
                        if (status != lastLoggedDashcamStatus) {
                            Log.i(
                                TAG,
                                // No MAC: this is logcat, which a release build
                                // also writes and `adb bugreport` collects, so
                                // it leaves the device. The slug identifies the
                                // same device for anyone reading their own log,
                                // and KnownDevices maps it back on this phone.
                                "dashcam status=$status " +
                                    "warn=${prefs.dashcamWarnWhenOff} " +
                                    "slug=${dashcamSlug ?: "-"} " +
                                    "entries=${batteries.size} " +
                                    "seen=$seenDashcamThisSession " +
                                    "ageMs=${dashcamEntry?.let { now - it.readAtMs } ?: -1L} " +
                                    "sessionAgeMs=${now - sessionStartMs}",
                            )
                            lastLoggedDashcamStatus = status
                        }
                        view.setDashcamStatus(status, dashcamSlug)

                        if (state.source == DataSource.NONE) return@collect

                        // By identity: the bus drops a value equal to the one it
                        // holds, combine re-sends the same reference on a tick or
                        // a battery update, and two frames can share a
                        // millisecond (`twoFramesInOneMillisecondAreTwoFrames`).
                        // Advanced while paused too, so a frame from the pause is
                        // not decided on after it
                        // (`aFramePublishedWhilePausedIsNotCountedAfterTheResume`).
                        val newFrame = state !== lastFrame
                        lastFrame = state
                        // A Debug scenario's frame is drawn, and the Debug
                        // overlay sounds it. It is no part of the ride: no ride
                        // statistics, alert decision, cue, close pass or Home
                        // Assistant publish (`OverlayPipelineScenarioFrameTest`,
                        // `scenarioFramesRecordNothing`).
                        val rideFrame = state.scenarioTimeMs == null

                        val countingEnabled = prefs.closePassLoggingEnabled
                        // Read once: the ride figure's ghost filter and the
                        // decider's judge a car on the same turn
                        // (`theCornerSettingAlsoGovernsWhichCarsFirstSeenCloseArePassed`).
                        val turn = if (newFrame && overlayPrefs.turnAwareAlertsEnabled) {
                            turnState()
                        } else {
                            TurnStateDecider.State.IDLE
                        }
                        // Read once, so a frame, its cues and its close passes
                        // reach the ride the frame belongs to when a new ride
                        // swaps the accumulator (`aFrameThatSoundsAnUrgentReadsTheRideOnce`).
                        val stats = rideStats()
                        // Ride statistics run paused or not
                        // (`rideStatisticsStillRunWhilePaused`).
                        if (newFrame && rideFrame) {
                            // Only frames the detector can count from: none on a
                            // range-only stream (`aRangeOnlyRideIsNotCounted`).
                            val counting = countingEnabled && state.source.hasLateral && state.bikeSpeedMs != null
                            stats.observeFrame(
                                state,
                                counting,
                                turn,
                                radarSlug = rideRadarSlug,
                                ebikeSpeedMs = RidingSpeedGate.speedMs(ebike.snapshot()?.speedRaw),
                            )
                        }

                        // A granted app underneath can ask for the overlay to
                        // get out of its way. Checked on every emission, ticks
                        // included, rather than latched, so the hold being
                        // dropped - by an unbind, a crash, or the rider revoking -
                        // puts the overlay back without anything having to notice
                        // or a frame arriving
                        // (`aReleasedHoldPutsTheOverlayBackOnATick`). A call sets
                        // the hold aside: the beeper is silent then, so the
                        // overlay is the only warning Bike Radar can still give.
                        // The hold applies again after.
                        val held = RadarOverlayGate.hidden
                        val hiddenForConsumer = held && !beeper.suppressForCall()
                        if (hiddenForConsumer && overlayAdded) {
                            overlayHost.detach(view)
                            overlayAdded = false
                            clog("# overlay hidden for a granted app")
                        }

                        if (!overlayAdded && !hiddenForConsumer) {
                            // Logged when the KIND of failure changes: this branch
                            // runs on every emission while the attach keeps failing, and
                            // an addView message names a new window each attempt.
                            val failure = if (overlayHost.canDrawOverlays()) {
                                // Every attach, since the host outlives the link: a
                                // radar with lateral data after a range-only one must
                                // get its wider strip back (`OverlayWindowWidthTest`).
                                overlayHost.setRangeOnly(!state.source.hasLateral)
                                overlayHost.attach(view)?.let { it.javaClass.name to "# overlay addView failed: $it" }
                            } else {
                                "no-permission" to "# overlay: SYSTEM_ALERT_WINDOW not granted"
                            }
                            if (failure == null) {
                                overlayAdded = true
                                // Read after the attach, which is what lays the window out
                                // (`theOverlayAddedLineCarriesTheWindowsWidthAndAlpha`).
                                val window = overlayHost.appliedWidthDpAndAlpha()
                                    ?.let { (widthDp, alpha) -> " width_dp=$widthDp alpha=$alpha" }
                                    .orEmpty()
                                val line = if (held) "# overlay shown during a call over a granted app's hold" else "# overlay added"
                                clog(line + window)
                            } else if (failure.first != lastAttachFailure) {
                                clog(failure.second)
                            }
                            lastAttachFailure = failure?.first
                        }

                        view.setVisualMaxM(overlayPrefs.visualMaxDistanceM)
                        view.alpha = overlayPrefs.overlayOpacity
                        view.setHeightPercent(overlayPrefs.overlayHeightPercent)
                        view.setFadeChoice(overlayPrefs.overlayFadeDistant)
                        view.setAlertMaxM(overlayPrefs.alertMaxDistanceM)
                        view.setAdaptiveAlerts(overlayPrefs.adaptiveAlertsEnabled)
                        view.setPrecog(overlayPrefs.precogEnabled)
                        view.setState(state)

                        val lowSlugs = lowBatterySlugs(
                            entries = batteries.values,
                            lowThresholdPct = prefs.batteryLowThresholdPct,
                            nowMs = now,
                            staleAfterMs = BikeRadarService.BATTERY_STALE_MS,
                        )
                        val table = macToSlug()
                        val radarSlugs = listOfNotNull(currentRadarMac(), prefs.radarMac)
                            .mapNotNullTo(HashSet()) { table[it] ?: table[it.uppercase(Locale.ROOT)] }
                        view.setBatteryLow(
                            overlayBatterySlugs(lowSlugs, batteries, dashcamSlug, radarSlugs),
                            prefs.batteryShowLabels,
                        )

                        if (!prefs.isPaused) {
                            if (newFrame && rideFrame) fireAlertCue(state, alerts, overlayPrefs, nowMono, now, turn, stats)
                        } else {
                            alerts.reset()
                        }

                        // Close-pass detection runs on each new frame whenever
                        // the user enabled it, paused or not
                        // (`closePassesAreStillCountedWhilePaused`) - the count
                        // card, ride stats, and ride history
                        // are local features. HA is an optional egress: the
                        // discovery + event publishes below additionally
                        // require ha().isConfigured(). Discovery is published
                        // lazily once HA is configured + a radar slug is
                        // known, one at a time, and again after a failure
                        // (`aFailedClosePassDiscoveryIsSentAgainUntilItLands`).
                        val cpCfg = ClosePassDetector.Config(
                            enabled = countingEnabled,
                            riderSpeedFloorMs = prefs.closePassRiderSpeedFloorMs,
                            closingSpeedFloorMs = prefs.closePassClosingSpeedFloorMs.toFloat(),
                            emitMinRangeXM = prefs.closePassEmitMinRangeXM,
                        )
                        val radarMac = currentRadarMac()
                        val radarSlug = radarMac?.let { table[it] ?: table[it.uppercase(Locale.ROOT)] }
                        val haNow = ha()
                        if (rideFrame && cpCfg.enabled && haNow.isConfigured() && haNow !== closePassDiscoveryClient.get() && radarSlug != null) {
                            closePassDiscoveryClient.set(haNow)
                            launch(ioDispatcher) {
                                if (haNow.publishClosePassDiscovery(radarSlug, deviceName)) {
                                    HaHealthBus.reportOk(HaFamily.CLOSE_PASS) { ha() === haNow }
                                } else {
                                    closePassDiscoveryClient.compareAndSet(haNow, null)
                                    Log.w(TAG, "close-pass discovery publish failed; will retry")
                                    HaHealthBus.reportError(
                                        HaFamily.CLOSE_PASS,
                                        "close-pass discovery failed",
                                        haNow.lastFailure ?: HaFailure.UNKNOWN,
                                    ) { ha() === haNow }
                                }
                            }
                        }
                        // Wall, not nowMono: the detector's `now` doubles as the
                        // emitted Event.timestampMs, which is rendered as a unix
                        // epoch (HA event ts, ride-summary tightest_pass.ts). Its
                        // 2 s emit-dedup cooldown is the only duration use and a
                        // wall jump there is a negligible single-event edge.
                        val cpEvents = if (newFrame && rideFrame) {
                            closePassDetector.decide(
                                state.vehicles,
                                state.bikeSpeedMs,
                                now,
                                cpCfg,
                            )
                        } else {
                            emptyList()
                        }
                        if (cpEvents.isNotEmpty()) {
                            ClosePassStateBus.increment(cpEvents.size)
                            for (ev in cpEvents) stats.observeClosePass(ev)
                            if (radarSlug != null && ha().isConfigured()) {
                                launch(ioDispatcher) {
                                    for (ev in cpEvents) {
                                        // Hold the instance: ha() returns the
                                        // service's shared client, and a
                                        // credential save mid-batch swaps that
                                        // field. Publishing and reading the
                                        // failure off the same object is what
                                        // keeps the cause attributable.
                                        val client = ha()
                                        val ok = client.publishClosePassEvent(radarSlug, closePassJson(ev))
                                        if (ok) {
                                            HaHealthBus.reportOk(HaFamily.CLOSE_PASS) { ha() === client }
                                        } else {
                                            Log.w(TAG, "close-pass publish failed")
                                            HaHealthBus.reportError(
                                                HaFamily.CLOSE_PASS,
                                                "close-pass publish failed",
                                                client.lastFailure ?: HaFailure.UNKNOWN,
                                            ) { ha() === client }
                                        }
                                    }
                                }
                            }
                        }
                    }
            } finally {
                turnSensorStop()
                if (overlayAdded) {
                    overlayHost.detach(view)
                    clog("# overlay removed")
                }
            }
        }
    }

    /** [nowWallMs] is wall clock: it is stamped into the capture line as a
     *  unix epoch, so the base is part of the contract, not an implementation
     *  detail of the throttle it also drives. */
    private fun maybeLogPhoneBattery(nowWallMs: Long) {
        if (nowWallMs - lastPhoneBatteryLogMs < BikeRadarService.PHONE_BATTERY_LOG_PERIOD_MS) return
        val reading = phoneBattery.readSnapshot() ?: return
        clog(
            BikeRadarService.formatPhoneBatteryLog(
                unixMs = nowWallMs,
                level = reading.level,
                scale = reading.scale,
                tempDc = reading.tempDc,
                plugged = reading.plugged,
            ),
        )
        lastPhoneBatteryLogMs = nowWallMs
    }

    private fun resolveDashcamSlug(): String? = prefs.activeDashcamMac?.let { mac ->
        val table = macToSlug()
        table[mac]
            ?: table[mac.uppercase(Locale.ROOT)]
            ?: prefs.dashcamDisplayName?.let { BikeRadarService.slug(it) }
    }

    private fun fireAlertCue(
        state: RadarState,
        alerts: AlertDecider,
        overlayPrefs: PrefsSnapshot,
        nowMonoMs: Long,
        nowWallMs: Long,
        turn: TurnStateDecider.State,
        stats: RideStatsAccumulator,
    ) {
        val snap = ebike.snapshot()
        val preferredBikeSpeedMs = snap?.speedRaw?.let { it / 360f } ?: state.bikeSpeedMs
        val closingCeilingMs = overlayPrefs.closingSpeedCeilingMs?.toFloat()
        val ev = alerts.decide(
            vehicles = state.vehicles,
            alertMaxM = overlayPrefs.alertMaxDistanceM,
            nowMs = nowMonoMs,
            bikeSpeedMs = preferredBikeSpeedMs,
            bikeNotDriving = snap?.bikeNotDriving,
            urgentLowSpeedEnabled = overlayPrefs.urgentLowSpeedEnabled,
            urgentUnconfidentWaitEnabled = overlayPrefs.urgentUnconfidentWaitEnabled,
            turnState = turn,
            passClearanceM = overlayPrefs.urgentPassClearanceM,
            closingCeilingMs = closingCeilingMs,
        )
        if (ev !is AlertDecider.Event.None) {
            logAlertEvent(
                ev = ev,
                state = state,
                nowWallMs = nowWallMs,
                gateBikeSpeedMs = preferredBikeSpeedMs,
                gatePassClearanceM = overlayPrefs.urgentPassClearanceM,
                gateUnconfidentWait = overlayPrefs.urgentUnconfidentWaitEnabled,
                gateClosingCeilingMs = closingCeilingMs,
                gateAlertMaxM = overlayPrefs.alertMaxDistanceM,
                alerts = alerts,
            )
        }
        beeper.playCue(AlertCue.forEvent(ev))
        // After the cue is handed to the player, and nothing it throws reaches
        // the collect loop, which has no handler and would end the service
        // (`theUrgentIsHandedToThePlayerBeforeItIsRecorded`,
        // `aRecorderThatThrowsLetsThisAndTheNextWarningPlay`).
        if (ev is AlertDecider.Event.UrgentApproach) {
            try {
                stats.observeUrgent(
                    slowPath = ev.viaMovingPath,
                    distanceBehindM = ev.triggerDistanceM,
                    closingMs = ev.triggerClosingMs,
                    riderSpeedMs = preferredBikeSpeedMs,
                    onCall = beeper.suppressForCall(),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "urgent warning not kept for ride history: $t")
            }
        }
    }

    private fun logAlertEvent(
        ev: AlertDecider.Event,
        state: RadarState,
        /** Wall clock. `# alert ts=` is a unix-epoch field, and callers
         *  hold both bases, so a base-neutral name here would be one
         *  positional slip away from stamping the line with
         *  elapsedRealtime. The sole caller passes every argument by name,
         *  which is what rules the slip out; nothing downstream checks the
         *  base of this field. */
        nowWallMs: Long,
        gateBikeSpeedMs: Float?,
        gatePassClearanceM: Float,
        gateUnconfidentWait: Boolean,
        gateClosingCeilingMs: Float?,
        gateAlertMaxM: Int,
        alerts: AlertDecider,
    ) {
        val evStr = when (ev) {
            is AlertDecider.Event.Beep -> "Beep(${ev.count})"
            AlertDecider.Event.Clear -> "Clear"
            is AlertDecider.Event.UrgentApproach -> "UrgentApproach"
            AlertDecider.Event.None -> "None"
        }
        // urgent_path attributes each urgent fire to the gate that opened it
        // (low-speed moving extension vs stationary path) so post-ride
        // threshold tuning can count moving fires directly. gate_speed_mps
        // is the speed decide() actually gated on (eBike wheel speed while
        // Flow is streaming), which can differ from the radar's bike_speed_mps.
        // gate_clearance_m is the rider's pass margin as decide() was called
        // with it, so a cue reported as spurious can be told apart from one
        // the rider widened the margin into, and gate_unconf_wait says whether
        // the Experimental wait was on, so a later replay at the defaults knows
        // when it is not reproducing this ride. The trigger_* fields are the
        // vehicle that opened the urgent gate -
        // frame_closest_* below is just the nearest car, often a different,
        // slower one, so without these an urgent cannot be audited from the
        // capture log.
        val urgentPath = (ev as? AlertDecider.Event.UrgentApproach)?.let {
            " urgent_path=${if (it.viaMovingPath) "moving" else "stationary"}" +
                " gate_clearance_m=$gatePassClearanceM" +
                " gate_unconf_wait=${if (gateUnconfidentWait) "on" else "off"}" +
                " trigger_tid=${it.triggerTid} trigger_d=${it.triggerDistanceM}" +
                " trigger_closing_mps=${it.triggerClosingMs} trigger_rx=${it.triggerRangeXm}"
        } ?: ""
        // A beep's tier comes from the closest track by TRUE range, which is
        // not always the nearest by along-axis distance - and where the two
        // disagree is exactly the off-axis case worth reviewing. frame_closest_*
        // below stays as it is (nearest car, whatever the tier said), so
        // without these a tier decision cannot be audited from the log.
        // cue_rule says which rule armed the beep; tier_closing_mps is the
        // tier car's own speed, since closing_mps is the nearest car's.
        val tierTrigger = (ev as? AlertDecider.Event.Beep)?.let {
            alerts.lastTierTrigger?.let { v ->
                " tier_tid=${v.id} tier_d=${v.distanceM} tier_rx=${v.rangeXm}" +
                    " tier_true_d=${alerts.lastTierDistanceM}" +
                    " tier_closing_mps=${-v.speedMs} cue_rule=${alerts.lastBeepRule}"
            }
        } ?: ""
        // Same reason as gate_clearance_m: a cue for a fast closer may be one
        // the rider raised or removed the ceiling into.
        val ceiling = if (ev is AlertDecider.Event.Beep || ev is AlertDecider.Event.UrgentApproach) {
            " gate_ceiling_mps=${gateClosingCeilingMs ?: "none"}"
        } else {
            ""
        }
        // The envelope decide() gated on, not a fresh read: a mid-ride change
        // would otherwise name a different "closest car" here than the
        // decider actually saw, on the same line.
        val closest = state.vehicles
            .filter { !it.isBehind && !it.isAlongsideStationary && it.distanceM in 0..gateAlertMaxM }
            .minByOrNull { it.distanceM }
        clog(
            "# alert ts=$nowWallMs event=$evStr " +
                "frame_closest_tid=${closest?.id ?: -1} " +
                "frame_closest_d=${closest?.distanceM ?: -1} " +
                "closing_mps=${closest?.let { -it.speedMs } ?: -1f} " +
                "bike_speed_mps=${state.bikeSpeedMs ?: -1f} " +
                "gate_speed_mps=${gateBikeSpeedMs ?: -1f}$urgentPath$tierTrigger$ceiling",
        )
    }

    companion object {
        private const val TAG = "BikeRadar.Overlay"

        /** The capture header's record of the settings [fireAlertCue] passes
         *  the decider, as they stood when the radar connected. A setting
         *  changed mid-ride is not recorded: `# alert` lines carry only some of
         *  them, and only on some events. Not prefixed `# alert`, which
         *  readers of the log count as cue lines (`AlertSettingsHeaderTest`). */
        internal fun alertSettingsLine(s: PrefsSnapshot): String = "# settings alert_max_m=${s.alertMaxDistanceM}" +
            " turn_aware=${s.turnAwareAlertsEnabled} urgent_low_speed=${s.urgentLowSpeedEnabled}" +
            " unconf_wait=${s.urgentUnconfidentWaitEnabled} pass_clearance_m=${s.urgentPassClearanceM}" +
            " ceiling_mps=${s.closingSpeedCeilingMs ?: "none"}"

        /** Key names are kept for riders' existing Home Assistant automations:
         *  `min_range_x_m` is the pass-point clearance and `range_y_at_min_m`
         *  that frame's distance behind, whatever the names say. */
        internal fun closePassJson(ev: ClosePassDetector.Event): JSONObject = JSONObject()
            .put("ts", java.time.Instant.ofEpochMilli(ev.timestampMs).toString())
            .put("min_range_x_m", String.format(Locale.US, "%.2f", ev.clearanceM).toFloat())
            .put("side", ev.side.name.lowercase(Locale.ROOT))
            .put("range_y_at_min_m", String.format(Locale.US, "%.1f", ev.rangeYM).toFloat())
            .put("closing_speed_kmh", ev.closingSpeedKmh)
            .put("rider_speed_kmh", ev.riderSpeedKmh)
            .put("vehicle_size", ev.vehicleSize.name)
            .put("threshold_m", ev.emitThresholdM)
            .put("severity", ev.severity.name.lowercase(Locale.ROOT))
    }
}
