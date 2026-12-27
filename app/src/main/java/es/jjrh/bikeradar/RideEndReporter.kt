// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.os.SystemClock
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * What the app does as a ride ends: the summary notification, the ride
 * history row, the needs-attention feed, and the report of a mid-ride restart.
 * [onTick] runs on every walk-away tick, [onRadarEdge] as the radar goes off or
 * comes back, [onSaveTimer] when the save's timer runs and [onStop] as the
 * service stops. The decisions are in [RideSummaryEdgeTracker],
 * [RideSummaryNotificationDecider], [AttentionItemsDeriver] and
 * [RestartCause].
 *
 * The first three only launch a pass, on a thread of the reporter's own, so
 * however long a file or a notification of the ride's end takes, the radar's
 * frames reach the alerts
 * (`RideEndOffTheLinkTest.aHungSaveHoldsNoFrameOfAReconnect`) and the tick its
 * alarms (`aHungCheckpointHoldsNeitherTheDeadRadarAlertNorItsRepeat`).
 * A drop also takes a wakelock where it is called, on the link's thread, and
 * [onStop] runs whole on the main one, with any edge still queued. The cost is
 * that a new ride's statistics start when its pass runs: the frames that came
 * between the radar's return and that count for no ride, or for the one before
 * if its drop was still queued as they came.
 *
 * The service keeps the ride's statistics and its failed-cue count, which the
 * overlay and the beeper write.
 */
internal class RideEndReporter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val attentionStore: AttentionStore,
    private val notifications: ServiceNotifications,
    private val radarLink: RadarLinkController,
    private val ebikeSnapshotCoordinator: EBikeSnapshotCoordinator,
    private val haPublisher: HaPublisher,
    private val rideCheckpoint: RideCheckpointCoordinator,
    private val newSaveWakeLock: () -> RideWakeLock,
    private val macToSlug: Map<String, String>,
    private val resolveDashcamSlug: () -> String?,
    private val rideStats: () -> RideStatsAccumulator,
    private val cueFailedThisRide: () -> Int,
    /** A new ride: fresh statistics and no failed cue. */
    private val resetRideStats: () -> Unit,
    private val journal: (String) -> Unit,
    /** The save's [WakeTimer], for a phone asleep with no tick to save the
     *  ride; it calls [onSaveTimer]. */
    private val setSaveTimer: (delayMs: Long) -> Unit,
    private val cancelSaveTimer: () -> Unit,
    /** The mid-ride restart this service came up owing a report of, if any. */
    restart: RestartDebt?,
    /** Where the ride-summary state starts: after that restart, or clean. */
    initialEdge: RideSummaryEdgeTracker.State,
) {
    // A mid-ride restart still to report; onCreate says when there is one.
    val startedFromDirtyRestart: Boolean get() = rideSummaryEdge.restartSinceMs != null

    // The latest process to die unclean before the restart was reported, and
    // when the ride was last checkpointed, for [restartCause]; from the
    // [RestartDebt] the service passes in.
    private val diedPid: Int? = restart?.pid
    private val diedRideLastSeenMs = restart?.rideLastSeenMs ?: 0L

    // Ride-summary notification state: one post per radar-off episode, and the
    // restart still to report. The transitions live in the pure
    // RideSummaryEdgeTracker; this holds only its rolling state. Advanced by
    // each pass and by onStop, under rideSummaryLock.
    @Volatile private var rideSummaryEdge = initialEdge
    private val rideSummaryLock = Any()

    // When the save's timer is set for, or null; under rideSummaryLock.
    private var saveDueAtMs: Long? = null

    // Set by onStop: the link's end, reported after it, is not the radar going
    // off. Under rideSummaryLock.
    private var stopped = false

    // The radar's edges no pass has taken yet, oldest first. Every pass takes
    // them all before anything else, so none overtakes them.
    private val radarEdges = ConcurrentLinkedQueue<RadarLinkState>()

    // The link as the last edge taken left it, which is what a pass reads: the
    // fields it needs change only at an edge. Under rideSummaryLock.
    private var link = RadarLinkState()

    // Whether the radar had streamed before that edge, so whether this process
    // saw the ride a new one follows. Under rideSummaryLock.
    private var streamedBefore = false

    // One at a time, so a pass that hangs holds one thread, not one per edge.
    private val passes = Dispatchers.IO.limitedParallelism(1)

    // The tick's latest pass, when it was asked for, in the phone's awake time,
    // and whether the log has said it is held up. Only the tick uses them.
    private var tickPass: Job? = null
    private var tickPassAskedMs = 0L
    private var heldUpLogged = false

    // The passes that threw since the radar last went off. Under rideSummaryLock.
    private val throws = FailureRun(TAG)

    // Monotonic instant of the radar's first stream, or of its latest return
    // after the new-ride gap. A return inside that gap does not move it,
    // even after a summary posted; null until it first streams.
    @Volatile var rideBeganAtMs: Long? = null

    /** The radar went off or came back, leaving the link as [edge]; called in
     *  the order the edges happened. Returns at once: the pass runs on a thread
     *  of its own. The phone is kept awake for one that sets the save's alarm
     *  (`RideSaveServiceTest.thePhoneIsKeptAwakeAsTheRadarGoesOffUntilTheAlarmIsSet`);
     *  a radar back needs no hold, since the ride it may end is in the
     *  checkpoint. */
    fun onRadarEdge(edge: RadarLinkState) {
        radarEdges += edge
        if (edge.radarOffSinceMs != null) launchAwake(::passEdges) else launchPass(::passEdges)
    }

    /** The walk-away tick, the only loop that keeps running while the radar is
     *  off. Returns at once, and asks for nothing while the pass it last asked
     *  for has not run, so a save that hangs leaves one waiting, not one a tick
     *  (`RideSaveServiceTest.aHungSaveLeavesOneOfTheTicksPassesWaiting`), which
     *  the log then says (`aRideEndHeldUpIsLoggedOnceWithItsWaitSoFar`). */
    fun onTick() {
        val now = SystemClock.uptimeMillis()
        if (tickPass?.isActive != true) {
            tickPassAskedMs = now
            heldUpLogged = false
            tickPass = launchPass { maybePostRideSummary(SystemClock.elapsedRealtime()) }
            return
        }
        val waitedSec = (now - tickPassAskedMs) / 1_000
        if (heldUpLogged || waitedSec < HELD_UP_SEC) return
        heldUpLogged = true
        journal("ride end held up: a pass asked for $waitedSec s ago has not finished")
    }

    private fun launchPass(pass: () -> Unit) = scope.launch(passes) { pass() }

    /** Until this pass has run, or the cap of a lock of its own. */
    private fun launchAwake(pass: () -> Unit) {
        val lock = newSaveWakeLock().apply { acquire(SAVE_WAKELOCK_CAP_MS) }
        launchPass(pass).invokeOnCompletion { lock.release() }
    }

    /** Runs the pass each edge still waiting asks for. */
    @androidx.annotation.VisibleForTesting
    fun passEdges() = synchronized(rideSummaryLock) {
        while (!stopped) {
            streamedBefore = link.lastRadarUpMs != null
            link = radarEdges.poll() ?: break
            if (link.radarOffSinceMs != null) throws.over()
            // At the edge's own instant, so one passed late does not count as
            // a longer stop (`aRadarEdgePassedLateIsJudgedOnWhenItHappened`).
            pass(link.radarOffSinceMs ?: link.radarConnectStartMs ?: SystemClock.elapsedRealtime())
        }
    }

    /** One pass at [nowMs], after any edge still waiting. */
    @androidx.annotation.VisibleForTesting
    fun maybePostRideSummary(nowMs: Long) = synchronized(rideSummaryLock) {
        passEdges()
        if (!stopped) pass(nowMs)
    }

    /** Nothing a pass throws ends the service
     *  (`RideSaveServiceTest.aRideEndThatThrowsAsTheRadarComesBackLeavesTheLinkUp`).
     *  Logged once a drop, since every tick runs one
     *  (`aRideEndThatKeepsThrowingIsLoggedOncePerDrop`). */
    private fun pass(nowMs: Long) {
        try {
            advance(nowMs)
        } catch (t: Throwable) {
            if (throws.failed("ride end skipped: ${t.className()}")) journal("ride end pass threw ${t.className()}")
        }
    }

    /** For a ride that is over, at the reset of its figures or the service's
     *  stop, and not at a stop it can still go on after
     *  (`RideSaveServiceTest.aRideTooSmallToSaveIsLoggedOnce`,
     *  `noRideAtAllAndARideSavedAreNotLoggedAsTooSmall`). A throw must cost
     *  neither the reset nor the rest of the stop
     *  (`aRideThatCannotBeJudgedAsTheServiceStopsLeavesTheRestOfTheStopToRun`). */
    private fun logIfTooSmall() = telling("log a ride too small to save") {
        if (!RideSummaryNotificationDecider.isMeaningful(rideStats().snapshot())) {
            journal("ride not saved: too little traffic and distance, and no close pass counted")
        }
    }

    /** One pass. Decision logic lives in
     *  [RideSummaryNotificationDecider]; this glue tracks the off-episode
     *  edges: a sustained off-episode posts the summary once, and a reconnect
     *  after that post, after the rider's [Prefs.rideEndAfterMinutes] with a
     *  meaningful ride never posted, which it saves, or after
     *  [RideSummaryNotificationDecider.NEW_RIDE_GAP_MS], starts a new ride
     *  with fresh stats. After a mid-ride restart it also reports the restart,
     *  on the summary or in a notice of its own ([RideSummaryEdgeTracker]).
     *  Under [rideSummaryLock]: two callers must not both advance the
     *  tracker from one state. */
    private fun advance(nowMs: Long) {
        val off = link.radarOffSinceMs
        val dwellMs = prefs.rideEndAfterMinutes * 60_000L
        // The ride that ends here is the one before the new state.
        val prev = rideSummaryEdge
        val outcome = RideSummaryEdgeTracker.onTick(
            prev = prev,
            radarOffSinceMs = off,
            radarOnSinceMs = link.radarConnectStartMs,
            radarUpSinceStart = link.lastRadarUpMs != null,
            nowMs = nowMs,
            longOffMs = RideSummaryNotificationDecider.NEW_RIDE_GAP_MS,
            dwellMs = dwellMs,
            rideWaiting = rideCheckpoint.holdsRide,
            // Snapshot only on the post path, which the tracker reaches only past
            // the dwell. The accumulator is single-context by contract and its
            // Main-thread writer can still be in its cancellation tail right after
            // a disconnect; the dwell dwarfs that window, keeping this IO-side
            // reader out of the race.
            evaluatePost = { rideStats().snapshot().takeIf(RideSummaryNotificationDecider::isMeaningful) },
        )
        rideSummaryEdge = outcome.state
        for (action in outcome.actions) {
            when (action) {
                RideSummaryEdgeTracker.Action.ResetRideStats -> {
                    if (streamedBefore) logIfTooSmall()
                    resetRideStats()
                    // Saved below, with no notification.
                    rideCheckpoint.rideOver(restarted = prev.restartSinceMs != null, offSinceMs = prev.lastRadarOffSinceMs)
                }
                is RideSummaryEdgeTracker.Action.PostSummary -> {
                    telling("post the ride summary") {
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
                    }
                    // Ride end = the moment the radar went off, not "now" (the
                    // dwell is detection latency, not riding time). The off-instant
                    // is monotonic (elapsedRealtime); ride history persists a wall
                    // epoch, so convert it back to wall time before storing.
                    val endedAtWallMs = ClockConversion.monotonicToWallMs(
                        action.offInstantMs,
                        SystemClock.elapsedRealtime(),
                        System.currentTimeMillis(),
                    )
                    rideCheckpoint.rideOver(
                        restarted = action.reportsRestart,
                        offSinceMs = action.offInstantMs,
                        record = RideHistoryRecord.fromSnapshot(action.snapshot, endedAtMs = endedAtWallMs),
                    )
                }
                RideSummaryEdgeTracker.Action.ReportRestart -> telling("report the restart", ::reportRestart)
            }
        }
        // A ride that just ended, or one an earlier pass could not save.
        saveRides()
        // A ride whose summary is posted is over, whatever its figures still do
        // (`RideSaveServiceTest.figuresThatComeAfterTheSummaryDoNotSaveTheRideAgain`).
        if (!rideSummaryEdge.rideSummaryPosted) {
            rideCheckpoint.tick(
                snapshot = { rideStats().snapshot() },
                radarOffSinceMs = off,
                nowMonoMs = SystemClock.elapsedRealtime(),
                nowWallMs = System.currentTimeMillis(),
            )
        }
        syncSaveTimer(off, dwellMs)
    }

    /** The offer returns at once; its send reads the history the ride just
     *  joined (`RideFinalServiceTest.aPostedSummaryIsSentAsTheRideFinalOfItsRadar`). */
    private fun saveRides() {
        if (rideCheckpoint.saveWaiting()) haPublisher.offerRideFinal()
    }

    /** Runs [tell], whose failure costs the rider that notification and nothing
     *  else (`RideSaveServiceTest.aSummaryThatCannotBePostedStillSavesTheRide`,
     *  `aRestartNoticeThatThrowsStillStartsTheNextRideAfresh`). */
    private fun telling(what: String, tell: () -> Unit) {
        try {
            tell()
        } catch (t: Throwable) {
            Log.w(TAG, "could not $what: ${t.javaClass.simpleName}")
        }
    }

    /** Sets the timer for when the ride is due to be saved, moves it when the
     *  rider's time changes, and takes it away with the radar back, the ride
     *  saved or none worth saving, so a phone asleep is not woken for nothing
     *  (`RideSaveServiceTest.theAlarmMovesWithTheRidersTime`,
     *  `theRadarBackOrAStopTakesTheAlarmAway`, `aRideTooSmallToSaveSetsNoAlarm`). */
    private fun syncSaveTimer(offSinceMs: Long?, dwellMs: Long) {
        val dueAtMs = offSinceMs?.takeIf { rideCheckpoint.holdsRide }?.let { it + dwellMs }
        if (dueAtMs == saveDueAtMs) return
        saveDueAtMs = dueAtMs
        if (dueAtMs == null) cancelSaveTimer() else setSaveTimer(dueAtMs - SystemClock.elapsedRealtime())
    }

    /** The save's timer ran, on Main. Its alarm keeps the phone awake only
     *  until this returns, so the pass's own lock is taken before it does
     *  (`RideSaveServiceTest.theAlarmLeavesThePhoneAwakeBeforeTheSaveStarts`,
     *  `anAlarmSavesTheRideAtTheRidersTimeOnAPhoneAsleep`). Early, it is set
     *  again for the time missing (`anAlarmThatComesEarlyIsSetAgain`). */
    fun onSaveTimer() = launchAwake {
        synchronized(rideSummaryLock) {
            saveDueAtMs = null
            maybePostRideSummary(SystemClock.elapsedRealtime())
        }
    }

    /** The restart line on its own, when the tracker reports it outside a
     *  summary ([RideSummaryEdgeTracker.Action.ReportRestart]); the tracker's
     *  state makes that once per restart
     *  (`aTickLandingAfterTheStopsNoticeDoesNotPostItAgain`). Added to the
     *  stored feed rather than replacing it, so the previous ride's items and
     *  the rider's dismissals stand until the next summary replaces the set. No
     *  ride history or checkpoint: nothing about the ride is settled here. The
     *  debt is cleared after the post, so a death between the two repeats the
     *  restart rather than losing it; no test can end the process there, so none
     *  pins the order. */
    private fun reportRestart() {
        val item = AttentionItem(AttentionKind.UNCLEAN_RESTART, restartCause)
        attentionStore.save(AttentionItemsDeriver.withRestart(attentionStore.load(), item))
        notifications.postRestartNotice(item)
        prefs.restartReportOwed = null
    }

    /** Called from the service's onDestroy, before it takes the radar's link
     *  down. A ride whose radar is off, as of its last edge
     *  (`RideSaveServiceTest.aServiceStoppedAsTheRadarGoesOffSavesACompleteRide`),
     *  is saved, with no notification; its Home
     *  Assistant event goes at the next start, since the scope that sends it is
     *  about to end. */
    fun onStop() {
        // A restart this service has not reported yet is reported as it stops,
        // not left for a later ride (`stoppingInsideTheDwellPostsTheNotice`).
        // Under the passes' lock, so one in flight cannot post that ride's
        // summary between this read and the notice; no test can pause a pass
        // there, so none pins it. A report that throws must not skip the rest
        // of the stop (`aRestartReportThatThrowsAsTheServiceStopsLeavesTheRestOfTheStopToRun`).
        synchronized(rideSummaryLock) {
            passEdges()
            stopped = true
            cancelSaveTimer()
            val edge = rideSummaryEdge
            if (link.lastRadarUpMs != null) logIfTooSmall()
            rideCheckpoint.onStop(restarted = edge.restartSinceMs != null, offSinceMs = edge.lastRadarOffSinceMs)
            val outcome = RideSummaryEdgeTracker.onStop(edge)
            rideSummaryEdge = outcome.state
            if (outcome.actions.isNotEmpty()) telling("report the restart as the service stopped", ::reportRestart)
        }
    }

    /** Whether a battery level read at [readMs], on elapsedRealtime, counts for
     *  the latest ride: read since it began, or within [LEVEL_BEFORE_RIDE_MS]
     *  before, since a device switched on ahead of the radar is read first
     *  (`aLevelReadFiveMinutesBeforeTheRideStillRaisesItsReminder`,
     *  `aLevelReadLongerThanFiveMinutesBeforeTheRideRaisesNoReminder`). A stop
     *  inside the new-ride gap does not move that beginning, even one the
     *  summary posted in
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
                audioFailureCount = cueFailedThisRide(),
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
        val exit = processExit(context, diedPid)
        val named = RestartCause.of(exit?.reason, exit?.timestamp, diedRideLastSeenMs)
        val reasonText = exit?.reason?.toString() ?: "none"
        val namedText = named?.toString() ?: "none"
        journal("service restart cause: reason=$reasonText named=$namedText")
        named
    }

    companion object {
        private const val TAG = "BikeRadar"

        /** Far longer than a save, which writes two small files and posts a
         *  notification. */
        private const val SAVE_WAKELOCK_CAP_MS = 10_000L

        /** As long as a save's wakelock holds the phone awake for it. */
        private const val HELD_UP_SEC = 10L

        // How long before a ride began a battery level still counts for it: as
        // long as scheduleRead holds off reading a device again.
        private const val LEVEL_BEFORE_RIDE_MS = DeviceStarter.THROTTLE_MS

        /** The exit Android has recorded so far for [pid], if any. The service
         *  asks it as it starts, before there is a reporter. */
        fun processExit(context: Context, pid: Int?): android.app.ApplicationExitInfo? {
            if (pid == null || pid <= 0) return null
            return try {
                (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
                    .getHistoricalProcessExitReasons(null, pid, 1)
                    .firstOrNull()
            } catch (t: Throwable) {
                Log.w(TAG, "exit reasons unavailable: ${t.javaClass.simpleName}")
                null
            }
        }
    }
}
