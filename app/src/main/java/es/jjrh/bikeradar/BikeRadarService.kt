// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.data.PrefsSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class BikeRadarService : Service() {

    @androidx.annotation.VisibleForTesting
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: Prefs
    private lateinit var creds: HaCredentials

    @Volatile private lateinit var ha: HaClient

    /** Strong reference required: SharedPreferences holds listeners weakly,
     *  so an inline lambda would be collected and silently stop firing. */
    private val haCredsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            ha = HaClient(creds.baseUrl, creds.token)
            // Registered before haPublisher is built.
            if (::haPublisher.isInitialized) haPublisher.onHaCredentialsChanged()
        }

    @androidx.annotation.VisibleForTesting
    internal lateinit var haPublisher: HaPublisher
        private set
    private lateinit var notifications: ServiceNotifications

    @androidx.annotation.VisibleForTesting
    internal lateinit var walkAwayAlarm: WalkAwayAlarm
        private set

    @androidx.annotation.VisibleForTesting
    internal lateinit var radarLink: RadarLinkController
        private set

    @androidx.annotation.VisibleForTesting
    internal lateinit var cameraLink: CameraLightLinkController
        private set

    @androidx.annotation.VisibleForTesting
    internal lateinit var batteryReader: BatteryReader
        private set
    private lateinit var knownDevices: KnownDevices

    // Dashcam-probe backoff state (BatteryProbeBackoff): guards against the
    // dashcam-off connect storm that would otherwise contend with the radar link.
    // lastDashcamProbeMs = last probe-launch time; dashcamProbeFailures =
    // consecutive read-failure count. Consulted only by the dashcam ticker while
    // the radar's link is open; reset on a successful read and at ride start.
    private val lastDashcamProbeMs = ConcurrentHashMap<String, Long>()
    private val dashcamProbeFailures = ConcurrentHashMap<String, Int>()

    // When each dashcam last answered a battery read, by upper-case address:
    // written by BatteryReader, read by the walk-away alarm.
    @androidx.annotation.VisibleForTesting
    internal val dashcamAnsweredMs = ConcurrentHashMap<String, Long>()

    // Finds the rider's devices and starts their links and battery reads.
    // Allocated in onCreate.
    private lateinit var deviceStarter: DeviceStarter

    // Adapter on/off watch: a Bluetooth stack restart mid-ride orphans the
    // GATT clients and silently kills the PendingIntent scan, so the links
    // would claim "reconnecting" forever. See BluetoothStateMonitor.
    private lateinit var bluetoothStateMonitor: BluetoothStateMonitor

    // Per-ride statistics. Reset on onCreate AND when the radar reconnects
    // after the long-offline gap (the bike was parked - a new ride starts
    // with fresh numbers; see maybePostRideSummary). Published to HA via
    // the periodic loop started below and summarised in the post-ride
    // notification. @Volatile: the tick coroutine replaces the instance;
    // the overlay loop and beeper-cue closure read it from other threads.
    @androidx.annotation.VisibleForTesting
    @Volatile internal var rideStats = RideStatsAccumulator()

    // Single-slot persistence for the end-of-trip needs-attention feed
    // (bucket 3): written by each ride summary and each restart notice below,
    // read back by the home screen so the attention card survives a process
    // death. Built in onCreate.
    private lateinit var attentionStore: AttentionStore

    // A mid-ride restart still to report; onCreate says when there is one.
    @androidx.annotation.VisibleForTesting
    internal val startedFromDirtyRestart: Boolean get() = rideSummaryEdge.restartSinceMs != null

    // The latest process to die unclean before the restart was reported, and
    // when the ride was last checkpointed, for [restartCause]; set in onCreate
    // from the [RestartDebt] it reports.
    private var diedPid: Int? = null
    private var diedRideLastSeenMs = 0L

    // Alert-sound play failures observed this ride ([AlertBeeper.isCueFailure]),
    // so not a failed Debug preview, whose tag leads with `unrecorded `. Feeds
    // the end-of-trip attention feed; reset when a new ride's stats reset.
    // Written from the AlertBeeper playback thread via onCue.
    @androidx.annotation.VisibleForTesting
    @Volatile internal var cueFailedThisRide = 0
        private set

    // Ride-summary notification state: one post per radar-off episode, and the
    // restart still to report. The transitions live in the pure
    // RideSummaryEdgeTracker; this holds only its rolling state. Advanced by
    // the tick and by onDestroy, each under rideSummaryLock.
    @Volatile private var rideSummaryEdge = RideSummaryEdgeTracker.State()
    private val rideSummaryLock = Any()

    // ── Walk-away alarm state ────────────────────────────────────────────────
    // See WalkAwayDecider for the decision logic. The service owns all
    // mutable fields and samples them from a separate 2 s tick coroutine so
    // the alarm can evaluate while the radar is disconnected and no
    // RadarState is flowing.
    // The radar-link / walk-away cluster + its transition logic live in
    // [RadarLinkCoordinator], built in onCreate. It owns the single
    // MutableStateFlow so multi-field transitions are atomic against readers,
    // drives the walk-away alarm + radar-drop cue, and is the
    // [RadarLinkStateGateway] the radar GATT loop reports its link-open,
    // first-frame and disconnect edges to.
    // The snooze timer (below) stays service-owned: it's a cancellable side
    // effect, not state.
    @androidx.annotation.VisibleForTesting
    internal lateinit var radarLinkCoordinator: RadarLinkCoordinator

    // Thin read accessor for the ride summary. All other reads
    // live in the coordinator beside the transitions.
    private val radarOffSinceMs get() = radarLinkCoordinator.snapshot().radarOffSinceMs

    // ── Bosch eBike live-data snapshot ───────────────────────────────
    // The snapshot cache + everything derived from it (odometer baseline,
    // ride-edge detection, riding speed) live in [EBikeSnapshotCoordinator], fed by
    // the status reader's callback. [EBikeReaderLifecycle] keeps the reader
    // itself. snapshot()==null when the feature is off, no eBike is bonded
    // or Flow has stopped streaming - the graceful-degradation path radar-only
    // riders take.
    @androidx.annotation.VisibleForTesting
    internal lateinit var ebikeSnapshotCoordinator: EBikeSnapshotCoordinator

    // Sticky: true once the radar has decoded >=1 vehicle this session. Gates the
    // dead-radar banner - no traffic ever seen means a bench test, not a ride.
    // Set by [observeRadarFrame]; read by RadarLinkCoordinator.
    @androidx.annotation.VisibleForTesting
    @Volatile internal var sawTrack = false
        private set

    // Monotonic instant of the last decoded frame that showed real riding
    // activity (rider speed above walking pace); null until the first such
    // frame. Set by the same RadarStateBus collector; read by the coordinator
    // at the disconnect instant to confirm a radar-only rider was mid-ride and
    // to decide whether to hold the ride wakelock. See RadarDropDecider.
    @androidx.annotation.VisibleForTesting
    @Volatile internal var lastRidingActivityMs: Long? = null

    // Monotonic instant of the last frame from a radar that CANNOT report rider
    // speed and showed a vehicle; null until the first such frame. The
    // track-presence fallback's input, read by the coordinator at the disconnect
    // instant. Stamped from a source that has no speed channel only, so a radar
    // which does keeps the measured speed gate above. See RadarDropDecider.
    // Two writers: this collector stamps it, and the coordinator's
    // clearTrackActivity nulls it from the BLE callback thread when a reconnect
    // starts a new ride. A stamp landing after that clear needs the collector
    // suspended across a whole disconnect and reconnect, and the bus publishes
    // a cleared state in between, so it is left unlocked.
    @androidx.annotation.VisibleForTesting
    @Volatile internal var lastTrackActivityMs: Long? = null

    // Bounded PARTIAL_WAKE_LOCK held only during a live-ride off-episode so the
    // walk-away tick's delay() timers do not sleep past their deadlines in deep
    // Doze for a rider with no BLE wakeups. Allocated in onCreate. See RideWakeLock.
    @androidx.annotation.VisibleForTesting
    internal lateinit var rideWakeLock: RideWakeLock

    // Held from a drop that may be a radar left on until its alarm sounds or
    // the off-episode ends, so the check is not slept through with the screen
    // off. Bounded by RADAR_LEFT_ON_WAKELOCK_CAP_MS.
    @androidx.annotation.VisibleForTesting
    internal lateinit var radarLeftOnWakeLock: RideWakeLock

    // Held from a drop the dashcam alarm can sound for until it sounds or can
    // no longer sound (RadarLinkCoordinator.dashcamAlarmCanSound lists when).
    // Bounded by the threshold plus WALK_AWAY_WAKELOCK_SLACK_MS.
    @androidx.annotation.VisibleForTesting
    internal lateinit var walkAwayWakeLock: RideWakeLock

    // Held while the radar connects ([RadarConnectHold]).
    @androidx.annotation.VisibleForTesting
    internal lateinit var radarConnectWakeLock: RideWakeLock

    // The wakelocks and the forgot-to-lock timer are taken and released for
    // good under one lock, so a drop racing onDestroy, including the one the
    // cancelled link loop reports, cannot take one after its last release
    // (`aRadarLeftOnDropAfterTheServiceStopsTakesNoWakeLock`,
    // `ForgotToLockServiceTest.aDropReportedAfterTheServiceStopsSetsNoAlarm`).
    private val wakeLockGate = Any()
    private var stopping = false

    // Set when onCreate stopped before building the links; read on Main only.
    private var stoppedWithoutNearby = false

    // Wakes launchWalkAwayTick out of its delay: the instant the radar drops,
    // so the loop flips to its 2 s cadence and the first dead-radar
    // evaluation lands on time (not up to 30 s late), and on the coordinator's
    // other edges, the dashcam's answer among them. CONFLATED: a queued kick
    // during the tick body coalesces to one early wake, never a backlog.
    private val walkAwayKick = Channel<Unit>(Channel.CONFLATED)

    // Cached overlay settings so the per-frame overlay loop does not re-read
    // SharedPreferences ~6-10x a frame for values the user changes a handful
    // of times a session. Kept fresh by a prefs.flow collector in onCreate
    // (same pattern as DebugOverlayService); the getter falls back to a live
    // snapshot until the collector's first emit, so it is never stale-null.
    @Volatile private var cachedOverlayPrefs: PrefsSnapshot? = null
    private val overlayPrefs: PrefsSnapshot get() = cachedOverlayPrefs ?: prefs.snapshot()

    // Starts, stops and replaces the eBike's reader. Allocated in onCreate.
    private lateinit var ebikeReader: EBikeReaderLifecycle

    /** [EBikeReaderLifecycle.ebikeStatusReader]; only the tests write it here. */
    @androidx.annotation.VisibleForTesting
    internal var ebikeStatusReader: EBikeStatusReader?
        get() = ebikeReader.ebikeStatusReader
        set(value) {
            ebikeReader.ebikeStatusReader = value
        }

    // Monotonic instant the radar last began a ride, not moved by a reconnect
    // within one; null until it first streams.
    @Volatile private var rideBeganAtMs: Long? = null

    // The radar-link / walk-away cluster (radarOffSinceMs, sessionRadarConnectedMs,
    // walkAwayArmed, walkAwayDismissed, lastWalkAwayFireMs ...) and its
    // ARMED/BLANK/IDLE state machine live in [RadarLinkCoordinator] - re-arm
    // only via a fresh radar power-on, not via an inter-ride dashcam advert,
    // the canonical model pinned by WalkAwayDeciderTest; see [WalkAwayDecider]
    // class KDoc for the full rationale.

    /** Clears the walk-away dismissal when a snooze runs out, re-arming the
     *  decider. Set on the main thread (the notification's actions), cancelled
     *  there and from the coordinator's markConnected, and its
     *  markDisconnected for a snooze tapped with the radar on
     *  (`DashcamAlarmServiceTest.aDismissTheRadarBackOrAStopTakesTheReminderAway`,
     *  `aSecondSnoozeMovesTheReminder`,
     *  `RadarLinkCoordinatorTest.aSnoozeWithTheRadarOnNeitherSilencesTheNextDropNorReArmsIt`). */
    private lateinit var walkAwaySnooze: WakeTimer

    /** Brings the forgot-to-lock reminder to a sleeping phone; set and
     *  cancelled by the coordinator, from any thread. */
    private lateinit var forgotToLockTimer: WakeTimer

    // Overlay window + view ownership lives in AndroidOverlayHost; the
    // service forwards onConfigurationChanged so the host re-issues the
    // window parameters, keeping the window's dp width at a new density.
    @androidx.annotation.VisibleForTesting
    internal lateinit var overlayHost: AndroidOverlayHost
        private set

    // Second overlay host for the service-owned "reconnecting" banner shown
    // while the rear-radar link is down (the per-connection pipeline and its
    // view are torn down during the drop, so this is a separate surface).
    // Driven off RadarLinkVisualDecider from the walk-away tick, applied on
    // the main thread by [reconnectBanner].
    @androidx.annotation.VisibleForTesting
    internal lateinit var reconnectHost: AndroidOverlayHost
        private set

    @androidx.annotation.VisibleForTesting
    internal lateinit var reconnectBanner: ReconnectBanner
        private set

    // Pipeline orchestrates the per-frame combine(RadarStateBus +
    // BatteryStateBus + ticker) loop that drives the overlay view, the
    // beeper cues, and the close-pass detector + HA publish. Allocated in
    // onCreate; attach() is called per radar connection.
    @androidx.annotation.VisibleForTesting
    internal lateinit var overlayPipeline: OverlayPipeline
        private set

    // Turn-aware alerting: gyroscope-backed turn detector.
    // Started/stopped by OverlayPipeline's session lifecycle so the sensor
    // only runs while a ride is live and the Settings flag is on.
    private lateinit var turnSensor: TurnSensorController

    // Service-scoped AlertBeeper. Allocated in onCreate, released in
    // onDestroy. Hoisted out of overlayJob so reconnects do not pay
    // AudioTrack cold-start every time, and so audio focus + the
    // in-call guard survive across radar drops.
    @androidx.annotation.VisibleForTesting
    @Volatile internal var alertBeeper: AlertBeeper? = null
        private set

    // Capture log: owns the per-ride file lifecycle, buffered append, prune/gzip.
    // mirror echoes to logcat only in debug builds (release keeps BLE/movement
    // payloads out of logcat); onActiveName mirrors the active name to the
    // companion DebugScreen reads.
    private val captureLog = CaptureLogManager(
        externalFilesDir = { getExternalFilesDir(null) },
        captureLoggingEnabled = { prefs.captureLoggingEnabled },
        mirror = { if (BuildConfig.DEBUG) Log.d(TAG_RADAR, it) },
        onActiveName = { activeCaptureLogName = it },
    )

    // Local ride history: one JSON line per finished ride, appended the
    // moment the post-ride summary notification fires (same snapshot, same
    // meaningful-ride gate); read back by the Ride history screen, and by
    // HaPublisher, which sends Home Assistant each ride from it until it is
    // accepted.
    private val rideHistory = RideHistoryStore({ getExternalFilesDir(null) })

    // Crash checkpoint for the in-flight ride: all lifecycle logic lives in
    // RideCheckpointCoordinator (see RideCheckpoint.kt); the service only
    // wires its four one-line calls into onCreate and the walk-away tick.
    private val rideCheckpoint = RideCheckpointCoordinator(
        store = RideCheckpointStore({ getExternalFilesDir(null) }),
        appendToHistory = { rideHistory.append(it) },
        journal = { linkJournal.log(it) },
        logWarn = { Log.w(TAG, it) },
    )

    // Always-on BLE link-event journal. The capture log is opt-in and only
    // open during a live radar connection, so connection FAILURES used to
    // leave no persistent trace; the journal records the link lifecycle for
    // both BLE links and is read by the Debug screen.
    private val linkJournal = LinkEventJournal({ getExternalFilesDir(null) })

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ClosePassStateBus.reset()
        rideStats = RideStatsAccumulator()
        prefs = Prefs(this)
        // Dirty-restart detection: the marker survives a crash / system kill /
        // force-stop (only onDestroy clears it), so finding it set here means
        // the previous instance died without a clean shutdown.
        val diedUnclean = prefs.serviceRunningMarker
        val previousPid = prefs.servicePid
        if (diedUnclean) prefs.dirtyRestartCount += 1
        prefs.serviceRunningMarker = true
        prefs.servicePid = android.os.Process.myPid()
        // Service edges bracket the link events so a journal gap reads as
        // "service wasn't running", not "links were silent". The service runs
        // without Notifications, so a report of an alarm that would not stop
        // needs to say which mode it ran in. A block in system settings counts
        // as off, since below Android 13 it is the only way to refuse them.
        val notificationsShown = Permissions.notificationsGranted(this) && NotificationManagerCompat.from(this).areNotificationsEnabled()
        val notificationState = if (notificationsShown) "on" else "off"
        linkJournal.log("service started (unclean restarts=${prefs.dirtyRestartCount} notifications=$notificationState)")
        // The rider-facing "restarted mid-ride" flag needs BOTH signals: the
        // unclean death AND a ride left running (a partial checkpoint), or a
        // restart an earlier start owed and never reported ([RestartDebt]): a
        // dev reinstall or force-stop between rides also skips onDestroy, and
        // a complete checkpoint means the radar was already off when that
        // process died (`aDeathAfterTheRadarWentOffRaisesNoFlag`). The debug
        // counter above keeps counting every unclean death. Recovery must run
        // unconditionally - it is what flushes the ride to history. The debt
        // is stored before the Nearby check below, so a start that stops there
        // still leaves it for the next.
        val recovered = rideCheckpoint.recoverOnStart()
        val restart = RestartDebt.atStart(diedUnclean, recovered, previousPid, prefs.restartReportOwed) { processExit(previousPid)?.timestamp }
        if (restart != null) {
            prefs.restartReportOwed = restart
            diedPid = restart.pid
            diedRideLastSeenMs = restart.rideLastSeenMs
        }
        // Crash-path capture flush: the seconds before a crash are the ride
        // data worth keeping, and the writer buffers up to a flush window.
        CrashLogger.emergencyFlush = { captureLog.flushNow() }
        knownDevices = KnownDevices(getSharedPreferences(PREFS_THROTTLE, MODE_PRIVATE))
        attentionStore = AttentionStore(getSharedPreferences(AttentionStore.PREFS_NAME, MODE_PRIVATE))
        cachedOverlayPrefs = prefs.snapshot()
        scope.launch { prefs.flow.collect { cachedOverlayPrefs = it } }
        rideWakeLock = RideWakeLock(this)
        radarLeftOnWakeLock = RideWakeLock(this, RideWakeLock.RADAR_LEFT_ON_TAG)
        walkAwayWakeLock = RideWakeLock(this, RideWakeLock.WALK_AWAY_TAG)
        radarConnectWakeLock = RideWakeLock(this, RideWakeLock.RADAR_CONNECT_TAG)
        scope.launch { RadarStateBus.state.collect { observeRadarFrame(it) } }
        creds = HaCredentials(this)
        ha = HaClient(creds.baseUrl, creds.token)
        // Rebuild the client when the user saves new HA credentials
        // mid-session; consumers hold `{ ha }` providers, so close-pass and
        // front-mode publishes pick up the change without a service restart.
        creds.registerOnChangeListener(haCredsListener)
        notifications = ServiceNotifications(this) { prefs }

        notifications.ensureChannels()
        // Before startForeground, which on Android 14 and later throws for this
        // service type with both Nearby devices permissions gone; wherever
        // Connect is gone, the radar connection throws too. A sticky restart
        // after a revoke gets here
        // (`aServiceStartedWithoutNearbyDevicesStopsBeforeTouchingTheRadar`).
        // This repairs the walk-away alarm's leaked volume, as building that
        // alarm below would. The beeper's floor lift, which lasts under a
        // second, is deliberately left to the next full start.
        if (!Permissions.hasRequiredForService(this)) {
            linkJournal.log("service start abandoned: Nearby devices not granted")
            WalkAwayAlarm.repairLeakedOverride(this, prefs)
            stoppedWithoutNearby = true
            stopSelf()
            return
        }
        // Only a service that runs reports the restart, timed from the death,
        // not from this start, which can come long after it, carried or not
        // (`aDeathTheGapBeforeTheStartIsNoticedAndTheNextRideIsClean`,
        // `aRestartCarriedPastTheGapIsNoticedAtTheFirstTickNotOnTheNextRide`).
        if (restart != null) {
            val nowMonoMs = SystemClock.elapsedRealtime()
            val diedAtMs = RestartCause.diedAtMonoMs(restart.diedAtWallMs, nowMonoMs, System.currentTimeMillis())
            rideSummaryEdge = RideSummaryEdgeTracker.afterRestart(diedAtMs)
            val carried = RestartDebt.newDeath(diedUnclean, recovered) == null
            val diedSecs = (nowMonoMs - diedAtMs) / 1000
            val from = if (restart.diedAtWallMs == restart.rideLastSeenMs) "checkpoint" else "exit"
            linkJournal.log("service start owes a mid-ride restart (carried=$carried, died $diedSecs s before the start, from $from)")
        }
        startForeground(
            ServiceNotifications.NOTIF_ID,
            notifications.buildForeground(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )

        // The ongoing notification is the only surface that can tell a rider
        // mid-ride why their overlay went away, and it is static between posts,
        // so a hold or a call has to push a repost rather than be read on the
        // next one.
        notifications.launchReposts(scope)

        // Service-scope AlertBeeper. AudioTracks are warmed once here
        // so the first beep after any radar reconnect lands without
        // mixer / MinBuf cold-start latency.
        alertBeeper = AlertBeeper(
            audioManager = getSystemService(AUDIO_SERVICE) as AudioManager,
            // Record every cue outcome (post-suppression) in the capture log:
            // bare tags for cues that sounded, `cue_failed ...` lines for play
            // failures - so a wrong-time beep OR a silent-audio window can be
            // traced after a ride. The ride-stats tally keys on the bare
            // beep/urgent tags only, so failed cues never count as heard
            // alerts, and neither tally reads a Debug preview's line, which
            // leads with `unrecorded `. onCue runs on AlertBeeper's playback
            // thread; rideStats is otherwise written only from the
            // radar-collect (Main) context, so marshal the tally onto Main to
            // keep the accumulator single-writer.
            onCue = {
                clog("# cue $it")
                if (AlertBeeper.isCueFailure(it)) cueFailedThisRide += 1
                scope.launch(Dispatchers.Main) { rideStats.observeAlertCue(it) }
            },
            // An audioserver death-and-recovery mid-ride is worth reviewing
            // afterwards; the journal is always on, unlike the capture log.
            onTracksRebuilt = { gen -> linkJournal.log("audio tracks rebuilt after a play failure (gen=$gen)") },
            // Media-volume floor crash-repair: persist the rider's alarm
            // level while a cue burst lifts it, so a process death in that
            // sub-second window doesn't strand the alarm slider raised.
            saveAlarmFloor = { level -> prefs.alertBeeperSavedAlarmVolume = level },
            loadAlarmFloor = { prefs.alertBeeperSavedAlarmVolume },
            // WalkAwayAlarm interlock: while the walk-away alarm's force-max
            // override holds STREAM_ALARM, the floor stays off the stream and
            // hands any pending restore to walkAwayAlarm.stop(). Guarded:
            // walkAwayAlarm is constructed later in onCreate.
            walkAwayOverrideActive = { ::walkAwayAlarm.isInitialized && walkAwayAlarm.overrideActive },
        ).also { it.setVolumePct(prefs.alertVolume) }
        // After the beeper exists, so no change can land before there is one
        // to apply it to. Not per radar connection: the drop cue plays while
        // disconnected.
        scope.launch {
            prefs.flow.map { it.alertVolume }.distinctUntilChanged().collect {
                alertBeeper?.setVolumePct(it)
            }
        }

        // Seeded from the stored settings, so neither window opens at the
        // default and then jumps (`OverlayGeometryServiceTest`). The strip's
        // width also follows the radar's source, which the pipeline hands its
        // host before each attach; the layout leaves that input to the host, so
        // a settings write cannot undo it.
        val overlaySettings = overlayPrefs
        overlayHost = AndroidOverlayHost(this, OverlayGeometry.stripLayout(overlaySettings.overlayOnLeft, overlaySettings.overlayNarrow))
        reconnectHost = AndroidOverlayHost(this, OverlayGeometry.banner(overlaySettings.overlayOnLeft))
        reconnectBanner = ReconnectBanner(
            host = reconnectHost,
            radarStreaming = { radarLinkCoordinator.snapshot().radarStreaming },
            clog = ::clog,
            journal = linkJournal::log,
        )
        // On Main, the only thread the hosts may run on; the snapshots are
        // built off Main.
        scope.launch(Dispatchers.Main) {
            prefs.flow.flowOn(Dispatchers.IO).collect {
                overlayHost.setLayout(OverlayGeometry.stripLayout(it.overlayOnLeft, it.overlayNarrow))
                reconnectHost.setGeometry(OverlayGeometry.banner(it.overlayOnLeft))
            }
        }
        turnSensor = TurnSensorController(
            sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager,
            clog = ::clog,
        )
        // Before the pipeline, which holds it. Its ride-edge, lock and battery
        // publishers reach haPublisher lazily; the reader that feeds it starts
        // at the end of onCreate, after haPublisher exists.
        ebikeSnapshotCoordinator = EBikeSnapshotCoordinator(
            clock = { SystemClock.elapsedRealtime() },
            clog = ::clog,
            publishRideEdge = { edge, iso -> haPublisher.publishRideEdgeIfHa(edge, iso) },
            nowIso = { java.time.Instant.now().toString() },
            reportLock = { locked, iso -> haPublisher.offerEBikeLock(locked, iso) },
            reportBattery = { pct -> haPublisher.offerEBikeBattery(pct) },
            isPaused = { prefs.isPaused },
        )
        overlayPipeline = OverlayPipeline(
            prefs = prefs,
            ha = { ha },
            beeper = alertBeeper!!,
            overlayHost = overlayHost,
            phoneBattery = AndroidPhoneBatterySource(this),
            rideStats = { rideStats },
            overlayPrefsSnapshot = { cachedOverlayPrefs ?: prefs.snapshot() },
            ebike = ebikeSnapshotCoordinator,
            turnState = { turnSensor.state() },
            turnSensorStart = { turnSensor.start() },
            turnSensorStop = { turnSensor.stop() },
            currentRadarMac = { radarLink.currentRadarMac },
            macToSlug = { macToSlug },
            clog = { line -> clog(line) },
            clockMono = { SystemClock.elapsedRealtime() },
            onRadarAttached = { name -> haPublisher.offerRideFinalDiscovery(name) },
        )
        haPublisher = HaPublisher(
            scope = scope,
            creds = creds,
            rideStats = { rideStats },
            currentRadarMac = { radarLink.currentRadarMac },
            macToSlug = { macToSlug },
            loadKnownDevices = { knownDevices.load() },
            slug = { name -> slug(name) },
            lockMemory = object : EBikeLockMemory() {
                override var heard: EBikeLockReport?
                    get() = prefs.ebikeLockHeard
                    set(v) {
                        prefs.ebikeLockHeard = v
                    }
                override var delivered: Boolean
                    get() = prefs.ebikeLockDelivered
                    set(v) {
                        prefs.ebikeLockDelivered = v
                    }
                override var retirePending: Boolean
                    get() = prefs.ebikeLockRetirePending
                    set(v) {
                        prefs.ebikeLockRetirePending = v
                    }
                override var batterySent: Boolean
                    get() = prefs.ebikeBatterySent
                    set(v) {
                        prefs.ebikeBatterySent = v
                    }

                override fun forgetHeard() = prefs.forgetEBikeLock()
            },
            isPaused = { prefs.isPaused },
            rideHistory = { rideHistory.readAll() },
            rideFinalMemory = StoredRideFinalMemory(getSharedPreferences(Prefs.LEARNED_FILE, MODE_PRIVATE)),
        )
        walkAwayAlarm = WalkAwayAlarm(
            this,
            scope,
            // The other half of the beeper interlock: if the walk-away alarm
            // starts while a cue burst has the alarm stream lifted, capture
            // the rider's TRUE pre-lift level, not the lifted one.
            beeperAlarmBaseline = { alertBeeper?.alarmFloorBaseline() },
        )
        walkAwaySnooze = WakeTimer(getSystemService(AlarmManager::class.java), scope, "BikeRadar:walk-away-reminder")
        forgotToLockTimer = WakeTimer(getSystemService(AlarmManager::class.java), scope, "BikeRadar:forgot-to-lock")
        radarLinkCoordinator = RadarLinkCoordinator(
            clock = { SystemClock.elapsedRealtime() },
            prefs = prefs,
            postWalkAwayNotification = { notifications.postWalkAway(WalkAwayAlarmKind.DASHCAM) },
            cancelWalkAwayNotification = notifications::cancelWalkAway,
            startWalkAwayAlarm = walkAwayAlarm::start,
            stopWalkAwayAlarm = walkAwayAlarm::stop,
            alertBeeper = { alertBeeper },
            clog = ::clog,
            journal = linkJournal::log,
            setReconnectBanner = ::setReconnectBanner,
            resolveDashcamSlug = ::resolveDashcamSlug,
            dashcamAnsweredAtMs = { prefs.activeDashcamMac?.let { dashcamAnsweredMs[it.uppercase(Locale.ROOT)] } },
            eBikeSnapshot = { ebikeSnapshotCoordinator.lastSnapshotAnyAge() },
            eBikeSnapshotAtMs = { ebikeSnapshotCoordinator.snapshotAtMs() },
            eBikeRidingSinceMs = { nowMs -> ebikeSnapshotCoordinator.ridingSinceMs(nowMs) },
            hasLinkableRadar = { RadarSelection.hasLinkableRadar(RadarSelection.bondedDevices(this), prefs.radarMac) },
            hasEBikeSignal = { ebikeSnapshotCoordinator.hasEverSeenSnapshot() },
            everSawTrack = { sawTrack },
            postForgotToLock = notifications::postForgotToLock,
            cancelForgotToLock = notifications::cancelForgotToLock,
            cancelWalkAwaySnooze = walkAwaySnooze::cancel,
            clearDashcamBackoff = {
                prefs.activeDashcamMac?.let {
                    dashcamProbeFailures.remove(it)
                    lastDashcamProbeMs.remove(it)
                }
            },
            lastRidingActivityMs = { lastRidingActivityMs },
            lastTrackActivityMs = { lastTrackActivityMs },
            clearTrackActivity = { lastTrackActivityMs = null },
            onRideBegan = { rideBeganAtMs = SystemClock.elapsedRealtime() },
            forgetEBikeLock = {
                if (ebikeSnapshotCoordinator.forgetSilentLock()) linkJournal.log("ebike lock reading dropped as the ride began")
            },
            wakeTick = { walkAwayKick.trySend(Unit) },
            acquireRideWakeLock = {
                synchronized(wakeLockGate) {
                    if (!stopping) rideWakeLock.acquire(RadarLinkCoordinator.RIDE_WAKELOCK_CAP_MS)
                }
            },
            releaseRideWakeLock = { rideWakeLock.release() },
            radarBatteryPct = { mac ->
                (macToSlug[mac] ?: macToSlug[mac.uppercase(Locale.ROOT)])?.let { BatteryStateBus.entries.value[it]?.pct }
            },
            postRadarLeftOnNotification = notifications::postWalkAway,
            acquireRadarLeftOnWakeLock = {
                synchronized(wakeLockGate) {
                    if (!stopping) radarLeftOnWakeLock.acquire(RadarLinkCoordinator.RADAR_LEFT_ON_WAKELOCK_CAP_MS)
                }
            },
            releaseRadarLeftOnWakeLock = { radarLeftOnWakeLock.release() },
            acquireWalkAwayWakeLock = { capMs ->
                synchronized(wakeLockGate) {
                    if (!stopping) walkAwayWakeLock.acquire(capMs)
                }
            },
            releaseWalkAwayWakeLock = { walkAwayWakeLock.release() },
            setForgotToLockTimer = { delayMs, block ->
                synchronized(wakeLockGate) {
                    if (!stopping) forgotToLockTimer.setAfter(delayMs, block)
                }
            },
            cancelForgotToLockTimer = forgotToLockTimer::cancel,
        )
        radarLinkStateForUi = radarLinkCoordinator.radarLinkState
        flushCaptureLogForUi = { captureLog.flushNow() }
        radarLink = RadarLinkController(
            context = this,
            scope = scope,
            prefs = prefs,
            captureLog = captureLog,
            overlayPipeline = overlayPipeline,
            haPublisher = haPublisher,
            notifications = notifications,
            linkState = radarLinkCoordinator,
            macToSlug = macToSlug,
            slug = { name -> slug(name) },
            journal = linkJournal::log,
            clock = { SystemClock.elapsedRealtime() },
            // Lazily: the starter holds this link, so it is built after it, and
            // the bond receiver is registered after both.
            onBonded = { mac, name -> deviceStarter.onDeviceBonded(mac, name) },
            onBondLost = { deviceStarter.startRadarIfIdle() },
            onUnbonded = { mac -> deviceStarter.onDeviceUnbonded(mac) },
            acquireConnectWakeLock = { capMs ->
                synchronized(wakeLockGate) {
                    if (!stopping) radarConnectWakeLock.acquire(capMs)
                }
            },
            releaseConnectWakeLock = { radarConnectWakeLock.release() },
        )
        cameraLink = CameraLightLinkController(
            context = this,
            scope = scope,
            prefs = prefs,
            ha = { ha },
            haPublisher = haPublisher,
            notifications = notifications,
            macToSlug = macToSlug,
            slug = { name -> slug(name) },
            radarOffSinceMs = { radarLinkCoordinator.snapshot().radarOffSinceMs },
            journal = linkJournal::log,
            dashcamLink = radarLinkCoordinator,
            cueSounding = overlayPipeline.cueSounding,
            onLoopExit = { scope.launch { deviceStarter.startCameraIfIdle() } },
            clock = { SystemClock.elapsedRealtime() },
        )
        batteryReader = BatteryReader(
            context = this,
            scope = scope,
            prefs = prefs,
            knownDevices = knownDevices,
            publishBattery = haPublisher::sendBattery,
            macToSlug = macToSlug,
            slug = { name -> slug(name) },
            dashcamProbeFailures = dashcamProbeFailures,
            dashcamAnsweredAtMs = dashcamAnsweredMs,
            onDashcamAnswered = radarLinkCoordinator::onDashcamAnswered,
        )
        ebikeReader = EBikeReaderLifecycle(
            context = this,
            scope = scope,
            prefs = prefs,
            haPublisher = haPublisher,
            ebikeSnapshotCoordinator = ebikeSnapshotCoordinator,
            radarLinkCoordinator = radarLinkCoordinator,
            journal = linkJournal::log,
            clog = ::clog,
        )
        deviceStarter = DeviceStarter(
            context = this,
            scope = scope,
            prefs = prefs,
            knownDevices = knownDevices,
            notifications = notifications,
            radarLinkCoordinator = radarLinkCoordinator,
            radarLink = radarLink,
            cameraLink = cameraLink,
            batteryReader = batteryReader,
            ebikeReader = ebikeReader,
            slug = { name -> slug(name) },
            journal = linkJournal::log,
        )

        pruneCaptureLogs()
        pauseEnd = WakeTimer(getSystemService(AlarmManager::class.java), scope, "BikeRadar:pause-end")
        deviceStarter.registerEventScan()
        radarLink.registerBondReceiver()
        bluetoothStateMonitor = BluetoothStateMonitor(
            context = this,
            onAdapterOff = {
                linkJournal.log("bluetooth adapter off: links torn down, event scan dead")
                // Ends a radar-left-on check the stack's own disconnect may
                // already have started; the teardown below ends the link from
                // the app's side and starts none.
                radarLinkCoordinator.markAdapterOff()
                // Cancelling the link coroutines runs their cleanup paths
                // (close the orphaned GATT, mark disconnected); onAdapterOn
                // starts the links again. The scan
                // died with the adapter - only the flag needs clearing so
                // the ON path can re-register.
                radarLink.forceReconnect()
                cameraLink.stop()
                ebikeReader.stopEBikeReader()
                deviceStarter.scanRegistered = false
            },
            onAdapterOn = {
                linkJournal.log("bluetooth adapter on: scan re-registered, links kickstarted")
                radarLinkCoordinator.markAdapterOn()
                deviceStarter.registerEventScan()
                ebikeReader.maybeStartEBikeReader()
                // A loop started with Bluetooth off had no adapter-off edge to
                // end it and can be asleep in its backoff, so each starts
                // afresh (`aLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn`,
                // `DashcamSwitchOffServiceTest.aCameraLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn`).
                radarLink.forceReconnect()
                cameraLink.stop()
                // Also a radar or camera the cache replay below does not hold
                // (`bluetoothComingOnStartsAnUncachedPin`,
                // `DashcamSwitchOffServiceTest.bluetoothComingOnWaitsForAnUncachedCamera`).
                deviceStarter.startLinksIfIdle()
                scope.launch { deviceStarter.kickstartFromCache() }
            },
        )
        bluetoothStateMonitor.register()
        deviceStarter.launchRadarPinFollow()
        // The app's Resume writes only the pref as well
        // (`aPinSetWhilePausedStartsWhenThePauseEnds`, `aPauseRunningOutStartsThePin`,
        // `aRadarSightedWhilePausedLinksWhenThePauseEnds`,
        // `PauseEndServiceTest.aResumeThatWritesOnlyThePrefTakesTheAlarmAndThePausedLineAway`).
        // On Main, so it neither sets the timer nor posts after onDestroy,
        // which cancels what it posted while the service was stopping.
        scope.launch(Dispatchers.Main) {
            prefs.flow.map { it.pausedUntilEpochMs }.distinctUntilChanged().flowOn(Dispatchers.IO).collect {
                setPauseEnd()
                notifications.postForeground()
                scope.launch { deviceStarter.startLinksIfIdle() }
            }
        }
        deviceStarter.launchCameraPickFollow()
        scope.launch { deviceStarter.kickstartFromCache() }
        launchWalkAwayTick()
        launchDashcamRefresh()
        haPublisher.launchRideSummaryPublishLoop()
        // Sends what the history holds and Home Assistant has not got,
        // a ride recovered above included
        // (`RideFinalServiceTest.aRideRecoveredAtAStartGoesToItsRadarMarkedPartial`).
        haPublisher.offerRideFinal()
        ebikeReader.launchSwitchFollow()
    }

    /** Stamps the radar-activity readings (dead-radar banner, radar-drop cue,
     *  ride wakelock, both walk-away alarms) from each frame on the bus; a
     *  Debug scenario's frame stamps none (`BikeRadarServiceDebugToolsTest`). */
    @androidx.annotation.VisibleForTesting
    internal fun observeRadarFrame(state: RadarState) {
        if (state.scenarioTimeMs != null) return
        if (state.vehicles.isNotEmpty()) sawTrack = true
        if (RadarDropDecider.isRidingActivity(state.bikeSpeedMs, RadarLinkCoordinator.RADAR_DROP_WALKING_PACE_MS)) {
            lastRidingActivityMs = SystemClock.elapsedRealtime()
        }
        if (RadarDropDecider.isTrackActivity(state.source, state.vehicles.isNotEmpty())) {
            lastTrackActivityMs = SystemClock.elapsedRealtime()
        }
    }

    /** [EBikeReaderLifecycle.onEBikeFrame], for the tests. */
    @androidx.annotation.VisibleForTesting
    internal fun onEBikeFrame(snap: LiveDataSnapshot) = ebikeReader.onEBikeFrame(snap)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (stoppedWithoutNearby) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_READ_DEVICE -> {
                val mac = intent.getStringExtra(EXTRA_MAC) ?: return START_STICKY
                val name = intent.getStringExtra(EXTRA_NAME) ?: return START_STICKY
                if (prefs.isPaused) radarLink.sightedWhilePaused(mac) else deviceStarter.scheduleRead(name, mac, sighted = true)
            }
            ACTION_UPDATE_NOTIF -> notifications.postForeground()
            ACTION_FORCE_RECONNECT -> {
                Log.i(TAG_RADAR, "force reconnect requested")
                radarLink.forceReconnect()
            }
            ACTION_WALKAWAY_DISMISS -> {
                Log.i(TAG, "walk-away dismissed")
                radarLinkCoordinator.markWalkAwayDismissed(snoozed = false)
                walkAwaySnooze.cancel()
                notifications.cancelWalkAway()
                walkAwayAlarm.stop()
            }
            ACTION_END_RIDE -> {
                Log.i(TAG, "ride ended by rider")
                radarLinkCoordinator.markRideEndedByRider()
            }
            // Idempotent: maybeStartEBikeReader bails when the reader is
            // already running.
            ACTION_START_EBIKE_READER -> ebikeReader.maybeStartEBikeReader()
            ACTION_WALKAWAY_SNOOZE -> {
                Log.i(TAG, "walk-away snoozed for ${WALKAWAY_SNOOZE_MS / 1000}s")
                radarLinkCoordinator.markWalkAwayDismissed(snoozed = true)
                notifications.cancelWalkAway()
                walkAwayAlarm.stop()
                walkAwaySnooze.setAfter(WALKAWAY_SNOOZE_MS) { radarLinkCoordinator.clearWalkAwayDismissalForReArm() }
            }
            ACTION_RADAR_LIGHT_PROBE_WRITE -> {
                val hex = intent.getStringExtra(EXTRA_RADAR_LIGHT_HEX)
                if (hex != null) {
                    radarLink.probeWriteRadarRaw(hex)
                } else {
                    radarLink.probeWriteRadarLight(intent.getIntExtra(EXTRA_RADAR_LIGHT_NN, -1))
                }
            }
            // Unrecorded: an audition is no part of the ride's alert rate or
            // failed-cue count (`aPreviewCueIsNotCountedAsTheRidesFailedCue`).
            ACTION_PREVIEW_CUE -> playPreviewCue(intent.getStringExtra(EXTRA_CUE), alertBeeper?.unrecorded)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        linkJournal.log("service stopping")
        if (::creds.isInitialized) creds.unregisterOnChangeListener(haCredsListener)
        CrashLogger.emergencyFlush = null
        if (::prefs.isInitialized) prefs.serviceRunningMarker = false
        if (::pauseEnd.isInitialized) pauseEnd.cancel()
        if (::walkAwaySnooze.isInitialized) walkAwaySnooze.cancel()
        if (::cameraLink.isInitialized) cameraLink.stop()
        if (::bluetoothStateMonitor.isInitialized) bluetoothStateMonitor.unregister()
        if (::deviceStarter.isInitialized) deviceStarter.unregisterEventScan()
        if (::radarLink.isInitialized) radarLink.shutdown()
        RadarStateBus.clear()
        if (::reconnectBanner.isInitialized) reconnectBanner.remove()
        if (::walkAwayAlarm.isInitialized) walkAwayAlarm.shutdown()
        alertBeeper?.release()
        alertBeeper = null
        // Lifecycle teardown: stop the eBike status reader and tear down the
        // internal timer scope. The reader's GATT calls are wrapped in
        // try/catch so permission revocation between start and shutdown does
        // not crash here.
        if (::ebikeReader.isInitialized) ebikeReader.stopEBikeReader() else EBikeStateBus.reset()
        // A restart this service has not reported yet is reported as it stops,
        // not left for a later ride (`stoppingInsideTheDwellPostsTheNotice`).
        // Under the tick's lock, so a tick in flight cannot post that ride's
        // summary between this read and the notice; no test can pause a tick
        // there, so none pins it. A report that throws must not skip the rest
        // of the stop (`aRestartReportThatThrowsAsTheServiceStopsLeavesTheRestOfTheStopToRun`).
        synchronized(rideSummaryLock) {
            val outcome = RideSummaryEdgeTracker.onStop(rideSummaryEdge)
            rideSummaryEdge = outcome.state
            if (outcome.actions.isNotEmpty()) {
                try {
                    reportRestart()
                } catch (t: Throwable) {
                    Log.w(TAG, "could not report the restart as the service stopped: ${t.javaClass.simpleName}")
                }
            }
        }
        scope.cancel()
        synchronized(wakeLockGate) {
            stopping = true
            if (::rideWakeLock.isInitialized) rideWakeLock.release()
            if (::radarLeftOnWakeLock.isInitialized) radarLeftOnWakeLock.release()
            if (::walkAwayWakeLock.isInitialized) walkAwayWakeLock.release()
            if (::radarConnectWakeLock.isInitialized) radarConnectWakeLock.release()
            if (::forgotToLockTimer.isInitialized) forgotToLockTimer.cancel()
        }
        // After scope.cancel(), not before: the reconnect loop opens the file at
        // the top of every attempt in transcript mode, so closing it while that
        // loop can still resume from its backoff leaves a stray header-only file
        // behind. Prune clears those, but the last one written survives until
        // the next open.
        closeCaptureLog()
        // Walk-away, bond-lost and light failure notifications survive
        // stopForeground, so clear them here
        // (`theTailLightFailureDoesNotOutliveTheService`,
        // `theDashcamLightFailureDoesNotOutliveTheService`). A walk-away tick
        // already past its decision can still post after this; that alert's
        // buttons then only clear it (`InternalControlReceiverTest`). The ride
        // notification posted once Android has ended the foreground service,
        // which it does before this runs, stays as an ordinary one. Its posts
        // run on Main, so with [scope] cancelled none follows this
        // (`PauseEndServiceTest.aServiceStoppedWhilePausedLeavesNoNotification`).
        notifications.cancelForeground()
        notifications.cancelWalkAway()
        notifications.cancelBondLost()
        notifications.cancelRadarLightFail()
        notifications.cancelLightFail()
        // Companion-object cache survives across service instances within the
        // same process; clear it so Stop = clean slate for MAC->slug resolution.
        macToSlug.clear()
        radarLinkStateForUi = null
        flushCaptureLogForUi = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayHost.isInitialized) overlayHost.onConfigurationChanged()
        if (::reconnectHost.isInitialized) reconnectHost.onConfigurationChanged()
    }

    /** [DeviceStarter.scanForDevices], for the tests. */
    @androidx.annotation.VisibleForTesting
    internal suspend fun scanForDevices(timeoutMs: Long): List<Pair<String, String>> = deviceStarter.scanForDevices(timeoutMs)

    // ── capture log ───────────────────────────────────────────────────────────

    private fun closeCaptureLog() = captureLog.close()

    fun clog(msg: String) = captureLog.clog(msg)

    // ── dashcam liveness probe ───────────────────────────────────────────────

    /**
     * Periodic real-GATT probe of the configured dashcam, decoupled from
     * the radar connection's overlay coroutine. The collector inside
     * overlayJob only runs while the radar is connected; once the radar
     * disconnects, that coroutine is cancelled and its dashcam refresh
     * dies with it. The walk-away alarm (through the answers BatteryReader
     * records) and the in-app main-page glyph (which reads BatteryStateBus
     * directly) both need the camera read across the disconnect, so this
     * lives at service scope and runs from onCreate to onDestroy.
     */
    private fun launchDashcamRefresh() {
        val probe = DashcamProbe(
            prefs = prefs,
            coordinator = radarLinkCoordinator,
            dashcamSlug = ::resolveDashcamSlug,
            batteryReader = batteryReader,
            lastProbeMs = lastDashcamProbeMs,
            probeFailures = dashcamProbeFailures,
        )
        scope.launch {
            while (true) {
                probe.tick(SystemClock.elapsedRealtime())
                delay(DASHCAM_TICK_MS)
            }
        }
    }

    // ── walk-away alarm ──────────────────────────────────────────────────────

    private fun launchWalkAwayTick() {
        scope.launch {
            var prevTickMs = SystemClock.elapsedRealtime()
            while (true) {
                // Sleep for the cadence, but a kick short-circuits the wait.
                // After a radar drop (markDisconnected -> walkAwayKick) the
                // loop re-reads the cadence immediately and flips to the 2 s
                // one, instead of finishing out up to 30 s of the idle delay.
                withTimeoutOrNull(walkAwayTickDelayMs()) {
                    walkAwayKick.receive()
                }
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - prevTickMs
                prevTickMs = now
                radarLinkCoordinator.tickWalkAwayState(now, elapsed)
                radarLinkCoordinator.evaluateWalkAway(now)
                radarLinkCoordinator.evaluateRadarLeftOn(now)
                radarLinkCoordinator.evaluateRadarDrop(now)
                maybePostRideSummary(now)
            }
        }
    }

    /** Only an off-episode or a ride with no radar needs the 2 s cadence; the
     *  connected path just needs to clear stale state once after reconnect.
     *  Slow ticks 15x when idle to drop background CPU wake-ups. */
    @androidx.annotation.VisibleForTesting
    internal fun walkAwayTickDelayMs(): Long = if (radarLinkCoordinator.needsFastTick()) WALKAWAY_TICK_MS else WALKAWAY_IDLE_TICK_MS

    /** Ride-summary notification + new-ride stats reset, evaluated from the
     *  walk-away tick (the only loop that keeps running while the radar is
     *  off). Decision logic lives in [RideSummaryNotificationDecider]; this
     *  glue tracks the off-episode edges: a sustained off-episode posts the
     *  summary once, and a reconnect after the long-offline gap (the same
     *  Settings boundary the reconnect loop treats as "parked") starts a new
     *  ride with fresh stats. After a mid-ride restart it also reports the
     *  restart, on the summary or in a notice of its own
     *  ([RideSummaryEdgeTracker]). Serialised on [rideSummaryLock]: the tick
     *  and a direct caller must not both advance the tracker from one state. */
    @androidx.annotation.VisibleForTesting
    internal fun maybePostRideSummary(nowMs: Long) = synchronized(rideSummaryLock) {
        val link = radarLinkCoordinator.snapshot()
        val off = link.radarOffSinceMs
        val outcome = RideSummaryEdgeTracker.onTick(
            prev = rideSummaryEdge,
            radarOffSinceMs = off,
            radarUpSinceStart = link.lastRadarUpMs != null,
            radarStreamedMs = link.sessionRadarConnectedMs + (link.radarConnectStartMs?.let { nowMs - it } ?: 0L),
            nowMs = nowMs,
            longOffMs = prefs.radarLongOfflineThresholdMinutes * 60_000L,
            dwellMs = RideSummaryNotificationDecider.POST_DWELL_MS,
            // Snapshot only on the post path, which the tracker reaches only past
            // the dwell. The accumulator is single-context by contract and its
            // Main-thread writer can still be in its cancellation tail right after
            // a disconnect; the dwell dwarfs that window, keeping this IO-side
            // reader out of the race.
            evaluatePost = {
                val snap = rideStats.snapshot()
                if (RideSummaryNotificationDecider.shouldPost(off, nowMs, false, snap)) snap else null
            },
        )
        rideSummaryEdge = outcome.state
        for (action in outcome.actions) {
            when (action) {
                RideSummaryEdgeTracker.Action.ResetRideStats -> {
                    rideStats = RideStatsAccumulator()
                    cueFailedThisRide = 0
                    rideCheckpoint.onNewRide()
                }
                is RideSummaryEdgeTracker.Action.PostSummary -> {
                    // Ride declared over (sustained radar-off): the off-episode
                    // is resolved, so free the ride wakelock.
                    rideWakeLock.release()
                    // End-of-trip needs-attention feed (bucket 3): derive from
                    // the state captured at ride end, persist for the home card,
                    // and lead the (quiet) summary notification with it. The
                    // restart item is the tracker's call: this summary just
                    // told the rider about it, and the tracker settles it, so
                    // no later ride this process serves repeats it.
                    val attention = deriveAttentionItems(action.reportsRestart)
                    attentionStore.save(attention)
                    notifications.postRideSummary(action.snapshot, attention)
                    // After the post, so a death between the two repeats the
                    // restart rather than losing it; no test can end the
                    // process there, so none pins the order.
                    if (action.reportsRestart) prefs.restartReportOwed = null
                    // Ride end = the moment the radar went off, not "now" (the
                    // dwell is detection latency, not riding time). The off-instant
                    // is monotonic (elapsedRealtime); ride history persists a wall
                    // epoch, so convert it back to wall time before storing.
                    val endedAtWallMs = ClockConversion.monotonicToWallMs(
                        action.offInstantMs,
                        SystemClock.elapsedRealtime(),
                        System.currentTimeMillis(),
                    )
                    val posted = RideHistoryRecord.fromSnapshot(action.snapshot, endedAtMs = endedAtWallMs)
                    rideHistory.append(posted.copy(restarted = action.reportsRestart))
                    // Unmarked, as the checkpoint's gate builds its records: a
                    // mark here would have the next tick write the posted ride
                    // to the slot again
                    // (`RestartCauseServiceTest.aPostedRestartedRideLeavesNoCheckpointBehind`).
                    rideCheckpoint.onSummaryPosted(posted)
                    // Returns at once; the send reads the history it just
                    // joined (`RideFinalServiceTest.aPostedSummaryIsSentAsTheRideFinalOfItsRadar`).
                    haPublisher.offerRideFinal()
                }
                RideSummaryEdgeTracker.Action.ReportRestart -> reportRestart()
            }
        }
        rideCheckpoint.tick(
            snapshot = { rideStats.snapshot() },
            radarOffSinceMs = radarOffSinceMs,
            nowMonoMs = nowMs,
            nowWallMs = System.currentTimeMillis(),
        )
    }

    /** The restart line on its own, when the tracker reports it outside a
     *  summary ([RideSummaryEdgeTracker.Action.ReportRestart]); the tracker's
     *  state makes that once per restart
     *  (`aTickLandingAfterTheStopsNoticeDoesNotPostItAgain`). Added to the
     *  stored feed rather than replacing it, so the previous ride's items and
     *  the rider's dismissals stand until the next summary replaces the set. No
     *  ride history, checkpoint or wakelock: nothing about the ride is settled
     *  here (`theNoticeLeavesTheRideWakeLockHeld`). The debt is cleared after
     *  the post, so a death between the two repeats the restart rather than
     *  losing it; no test can end the process there, so none pins the order. */
    private fun reportRestart() {
        val item = AttentionItem(AttentionKind.UNCLEAN_RESTART, restartCause)
        attentionStore.save(AttentionItemsDeriver.withRestart(attentionStore.load(), item))
        notifications.postRestartNotice(item)
        prefs.restartReportOwed = null
    }

    /** Called from the tick and the radar's first frame, both off Main. */
    private fun setReconnectBanner(visual: RadarLinkVisualDecider.LinkVisual) {
        scope.launch(Dispatchers.Main) { reconnectBanner.show(visual) }
    }

    private fun resolveDashcamSlug(): String? {
        val mac = prefs.activeDashcamMac ?: return null
        return macToSlug[mac]
            ?: macToSlug[mac.uppercase(Locale.ROOT)]
            ?: prefs.dashcamDisplayName?.let { slug(it) }
    }

    /** Whether a battery level read at [readMs], on elapsedRealtime, counts for
     *  the latest ride: read since it began, or within [LEVEL_BEFORE_RIDE_MS]
     *  before, since a device switched on ahead of the radar is read first
     *  (`aLevelReadFiveMinutesBeforeTheRideStillRaisesItsReminder`,
     *  `aLevelReadLongerThanFiveMinutesBeforeTheRideRaisesNoReminder`). A stop
     *  inside the new-ride gap is the same ride
     *  (`aLevelFromEarlierInTheRideStillRaisesTheReminderAfterAStop`). */
    private fun readForThisRide(readMs: Long): Boolean {
        val rideBegan = rideBeganAtMs ?: return false
        return readMs >= rideBegan - LEVEL_BEFORE_RIDE_MS
    }

    /** Build the end-of-trip needs-attention feed from the state captured at
     *  ride end: battery levels (radar, dashcam if configured, eBike) that are
     *  [readForThisRide], alert-sound failures this ride, and the restart when
     *  [reportsRestart]. Pure decision in [AttentionItemsDeriver]; this gathers
     *  the inputs. */
    private fun deriveAttentionItems(reportsRestart: Boolean): List<AttentionItem> {
        val batteries = BatteryStateBus.entries.value
        val radarSlug = radarLink.currentRadarMac?.let { mac ->
            macToSlug[mac] ?: macToSlug[mac.uppercase(Locale.ROOT)]
        }
        val dashcamSlug = resolveDashcamSlug()
        fun levelOf(slug: String?): Int? = slug?.let { batteries[it] }?.takeIf { readForThisRide(it.levelReadElapsedMs) }?.pct
        return AttentionItemsDeriver.derive(
            AttentionItemsDeriver.Inputs(
                radarBatteryPct = levelOf(radarSlug),
                dashcamConfigured = prefs.activeDashcamMac != null,
                dashcamBatteryPct = levelOf(dashcamSlug),
                ebikeSeen = readForThisRide(ebikeSnapshotCoordinator.snapshotAtMs()),
                ebikeSoc = ebikeSnapshotCoordinator.lastSnapshotAnyAge()?.batterySoc,
                audioFailureCount = cueFailedThisRide,
                uncleanRestart = reportsRestart,
                restartCause = if (reportsRestart) restartCause else null,
            ),
        )
    }

    /** Asked at the first report, not at the restart: Android may record the
     *  exit after the new process is already running. Asked once, so a notice
     *  and the same ride's later summary journal one line and name the same
     *  cause (`aRestartWithNoCauseIsLookedUpOnceForTheNoticeAndTheSummary`).
     *  Looked up by the id of the latest process to die unclean before
     *  reporting it ([RestartDebt]), so a process that ended any other way
     *  cannot answer for it (`RestartCauseServiceTest`). A pid of 0
     *  would ask for every process's exits (`aStoredPidOfZeroGetsTheGeneralLine`). */
    private val restartCause: Int? by lazy {
        val exit = processExit(diedPid)
        val named = RestartCause.of(exit?.reason, exit?.timestamp, diedRideLastSeenMs)
        val reasonText = exit?.reason?.toString() ?: "none"
        val namedText = named?.toString() ?: "none"
        linkJournal.log("service restart cause: reason=$reasonText named=$namedText")
        named
    }

    /** The exit Android has recorded so far for [pid], if any. */
    private fun processExit(pid: Int?): android.app.ApplicationExitInfo? {
        if (pid == null || pid <= 0) return null
        return try {
            (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager)
                .getHistoricalProcessExitReasons(null, pid, 1)
                .firstOrNull()
        } catch (t: Throwable) {
            Log.w(TAG, "exit reasons unavailable: ${t.javaClass.simpleName}")
            null
        }
    }

    // ── pause end + capture prune ─────────────────────────────────────────────

    private lateinit var pauseEnd: WakeTimer

    /** Sets the end of the pause stored now, or clears it with none on. The
     *  end writes the pref and sets the forgot-to-lock timer the pause held:
     *  the collector in onCreate sees the pref and starts the links, queued
     *  work the alarm does not keep the phone awake for. */
    private fun setPauseEnd() {
        val end = prefs.pausedUntilEpochMs
        if (end <= System.currentTimeMillis()) return pauseEnd.cancel()
        pauseEnd.setAt(end) {
            // Every writer of the pause runs on Main, as this does, so a pause
            // set anew is seen here or comes after the write.
            if (prefs.pausedUntilEpochMs == end) prefs.pausedUntilEpochMs = 0L
            radarLinkCoordinator.onPauseEnded()
        }
    }

    private fun pruneCaptureLogs() = captureLog.prune()

    companion object {
        private const val TAG = "BikeRadar"
        private const val TAG_RADAR = "BikeRadar.Radar"

        const val ACTION_READ_DEVICE = "es.jjrh.bikeradar.READ_DEVICE"
        const val ACTION_UPDATE_NOTIF = "es.jjrh.bikeradar.UPDATE_NOTIF"
        const val ACTION_FORCE_RECONNECT = "es.jjrh.bikeradar.FORCE_RECONNECT"

        // Dev-only cue audition (Debug screen -> warm beeper). Cue-name extras.
        const val ACTION_PREVIEW_CUE = "es.jjrh.bikeradar.PREVIEW_CUE"
        const val EXTRA_CUE = "cue"
        const val CUE_BEEP_1 = "beep1"
        const val CUE_BEEP_2 = "beep2"
        const val CUE_BEEP_3 = "beep3"
        const val CUE_CLEAR = "clear"
        const val CUE_URGENT = "urgent"
        const val CUE_DROPPED = "dropped"
        const val CUE_RECONNECTED = "reconnected"

        /**
         * The rider says this off-episode is the end of a ride.
         *
         * The radar-only equivalent of a Bosch eBike reporting itself locked,
         * and routed to the same state, so it vetoes the dead-radar cue,
         * closes out its latch and retires the banner. Scoped to one
         * off-episode: the radar's next stream spends it, and so does an eBike
         * ride that starts after it.
         */
        const val ACTION_END_RIDE = "es.jjrh.bikeradar.END_RIDE"

        /** The intent the main screen's End ride control sends. Built beside
         *  the action it names so the two cannot drift, and so the wire can be
         *  asserted without standing the service up. */
        fun endRideIntent(ctx: Context): Intent = Intent(ctx, BikeRadarService::class.java).setAction(ACTION_END_RIDE)

        const val ACTION_WALKAWAY_DISMISS = "es.jjrh.bikeradar.WALKAWAY_DISMISS"
        const val ACTION_WALKAWAY_SNOOZE = "es.jjrh.bikeradar.WALKAWAY_SNOOZE"

        /**
         * Starts the reader, for the onboarding eBike step, whose
         * `startService` also brings the service up if it is not running and
         * Nearby devices is granted; without it the service stops at once and
         * the reader could not run anyway. A running service follows
         * `eBikeDataEnabled` and the bike's pairing on its own too; whichever
         * start runs first wins and the others bail.
         */
        const val ACTION_START_EBIKE_READER = "es.jjrh.bikeradar.START_EBIKE_READER"

        /** Debug-only radar light-mode write-probe (see [probeWriteRadarLight]).
         *  Forwarded from the dev-only [RemoteControlReceiver]. */
        const val ACTION_RADAR_LIGHT_PROBE_WRITE = "es.jjrh.bikeradar.RADAR_LIGHT_PROBE_WRITE"
        const val EXTRA_MAC = "mac"
        const val EXTRA_NAME = "name"
        const val EXTRA_RADAR_LIGHT_NN = "nn"
        const val EXTRA_RADAR_LIGHT_HEX = "hex"

        // How long before a ride began a battery level still counts for it: as
        // long as scheduleRead holds off reading a device again.
        private const val LEVEL_BEFORE_RIDE_MS = DeviceStarter.THROTTLE_MS

        // Phone-battery sample written into the capture log at most once per
        // this period. The capture-log line is comment-prefixed so existing
        // decoders skip it cleanly.
        const val PHONE_BATTERY_LOG_PERIOD_MS = 60_000L

        @androidx.annotation.VisibleForTesting
        internal fun formatPhoneBatteryLog(
            unixMs: Long,
            level: Int,
            scale: Int,
            tempDc: Int,
            plugged: Int,
        ): String {
            val pct = if (level < 0 || scale <= 0) -1 else (level * 100) / scale
            return "# phone t=$unixMs level=$pct temp_dc=$tempDc charging=${plugged != 0}"
        }

        const val BATTERY_STALE_MS = 15 * 60 * 1000L

        // Dashcam presence timing. The cold-start grace covers the window
        // between overlay activation and the first reading.
        const val DASHCAM_TICK_MS = 2_000L
        const val DASHCAM_COLD_START_MS = 10_000L

        // The camera advertises 0xfe1f, but the scan reports it once when it
        // appears (FIRST_MATCH, see DeviceStarter.registerEventScan), not per
        // advert, so no sighting keeps its entry fresh. Without a periodic
        // probe the entry ages past DASHCAM_FRESH_MS soon after the read its
        // sighting started, flipping the glyph to Dropped. The dashcam probe
        // fires a real GATT read once the reading is DASHCAM_REFRESH_MS old so
        // the glyph reflects whether the camera is actually responding.
        const val DASHCAM_REFRESH_MS = 20_000L

        // The oldest a camera answering every read gets on that cadence: a
        // read starts at DASHCAM_REFRESH_MS of age on a DASHCAM_TICK_MS tick
        // and gives up after BatteryReader.READ_TIMEOUT_MS. The glyph shows
        // it Dropped past this.
        const val DASHCAM_FRESH_MS = DASHCAM_REFRESH_MS + DASHCAM_TICK_MS + BatteryReader.READ_TIMEOUT_MS

        // Connect-storm guard: while the radar's link is open, a dashcam whose
        // liveness probe keeps failing (powered off) is retried with doubling
        // backoff (base DASHCAM_REFRESH_MS, or DashcamProbe.ARMED_REFRESH_MS
        // while the dashcam alarm can still sound) capped here, so it can't connect-storm
        // the radar link. 60s: a dashcam switched back on mid-ride is re-detected
        // within <=60s (auto-light-off config; the camera-light link detects
        // faster when on). Backoff never applies while no radar link is open.
        const val DASHCAM_PROBE_BACKOFF_CAP_MS = 60_000L

        // Walk-away alarm tick cadence + snooze. Tick interval matches the
        // dashcam status tick so the feature reacts on the same cadence
        // riders already expect for the "dashcam off" indicator.
        const val WALKAWAY_TICK_MS = 2_000L

        // 30 s when no off-episode is in progress: tick still fires often
        // enough to clear post-reconnect cleanup state within a few seconds
        // of action, but doesn't wake the IO dispatcher every 2 s during
        // long parked periods.
        const val WALKAWAY_IDLE_TICK_MS = 30_000L
        const val WALKAWAY_SNOOZE_MS = 2 * 60_000L

        @Volatile var activeCaptureLogName: String? = null
            internal set

        /** Push the open capture log's buffered tail to disk, so the Debug
         *  screen can share a log that is still being written.
         *
         *  The writer is deliberately buffered (no autoFlush - it would cost a
         *  syscall per BLE notify), so without this a shared in-progress log
         *  ends mid-window and the last thing that happened, which is the part
         *  a reporter cares about, is the part missing. Null while the service
         *  is not running: nothing is open then, so nothing needs flushing. */
        @Volatile var flushCaptureLogForUi: (() -> Unit)? = null
            internal set

        /** The radar link state, published for the home screen and the
         *  Settings radar surfaces so they can show a radar as connecting.
         *  Null while the service is not running, when nothing is: the
         *  notification receiver reads it as "a service is running", so it is
         *  non-null exactly from onCreate to onDestroy, in this one process
         *  (`onCreatePublishesTheLinkStateAndDestroyRetractsIt`), and never
         *  set by a service that stops for want of Nearby devices. */
        @Volatile var radarLinkStateForUi: kotlinx.coroutines.flow.StateFlow<RadarLinkState>? = null
            internal set

        /** MAC (identity address) -> slug used in BatteryStateBus entries.
         *  Populated by the one-shot battery reads ([BatteryReader]), the
         *  radar link's battery readings ([RadarLinkController]) and the
         *  camera light link once its handshake completes
         *  ([CameraLightLinkController]); read by the overlay composer to
         *  resolve the user-selected dashcam MAC to the right battery entry. */
        val macToSlug = java.util.concurrent.ConcurrentHashMap<String, String>()

        /**
         * Normalise a device's ADVERTISED name into a slug.
         *
         * The stripped prefix is the vendor word in the hardware's own name
         * ("Varia RearVue8" -> `rearvue8`), not the app's MQTT namespace,
         * which is [HaClient.NS] and is prepended separately. They are
         * unrelated despite once having read the same; do not "finish the
         * rename" here or every existing slug changes.
         */
        fun slug(name: String): String = name.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .removePrefix("varia_")
            .ifEmpty { "device" }
    }
}
