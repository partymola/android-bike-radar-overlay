// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.os.SystemClock
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import java.util.Locale

/**
 * What the app does as a ride ends: the summary notification, the ride
 * history row, the needs-attention feed, and the report of a mid-ride restart.
 * [maybePostRideSummary] runs on every walk-away tick and
 * [reportRestartAtStop] as the service stops. The decisions are in
 * [RideSummaryEdgeTracker], [RideSummaryNotificationDecider],
 * [AttentionItemsDeriver] and [RestartCause].
 *
 * The service keeps the ride's statistics and its failed-cue count, which the
 * overlay and the beeper write.
 */
internal class RideEndReporter(
    private val context: Context,
    private val prefs: Prefs,
    private val attentionStore: AttentionStore,
    private val notifications: ServiceNotifications,
    private val radarLinkCoordinator: RadarLinkCoordinator,
    private val radarLink: RadarLinkController,
    private val ebikeSnapshotCoordinator: EBikeSnapshotCoordinator,
    private val haPublisher: HaPublisher,
    private val rideHistory: RideHistoryStore,
    private val rideCheckpoint: RideCheckpointCoordinator,
    private val rideWakeLock: RideWakeLock,
    private val macToSlug: Map<String, String>,
    private val resolveDashcamSlug: () -> String?,
    private val rideStats: () -> RideStatsAccumulator,
    private val cueFailedThisRide: () -> Int,
    /** A new ride: fresh statistics and no failed cue. */
    private val resetRideStats: () -> Unit,
    private val journal: (String) -> Unit,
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
    // the tick and by onDestroy, each under rideSummaryLock.
    @Volatile private var rideSummaryEdge = initialEdge
    private val rideSummaryLock = Any()

    // Monotonic instant of the radar's first stream, or of its latest return
    // after the long-offline gap. A return inside that gap does not move it,
    // even after a summary posted; null until it first streams.
    @Volatile var rideBeganAtMs: Long? = null

    // Read afresh for the ride checkpoint; [maybePostRideSummary] decides the
    // summary from one snapshot it takes first.
    private val radarOffSinceMs get() = radarLinkCoordinator.snapshot().radarOffSinceMs

    /** Ride-summary notification + new-ride stats reset, evaluated from the
     *  walk-away tick (the only loop that keeps running while the radar is
     *  off). Decision logic lives in [RideSummaryNotificationDecider]; this
     *  glue tracks the off-episode edges: a sustained off-episode posts the
     *  summary once, and a reconnect after that post, or after the
     *  long-offline gap (the same Settings boundary the reconnect loop treats
     *  as "parked"), starts a new ride with fresh stats. After a mid-ride
     *  restart it also reports the restart, on the summary or in a notice of
     *  its own ([RideSummaryEdgeTracker]). Serialised on [rideSummaryLock]:
     *  the tick and a direct caller must not both advance the tracker from
     *  one state. */
    fun maybePostRideSummary(nowMs: Long) = synchronized(rideSummaryLock) {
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
                val snap = rideStats().snapshot()
                if (RideSummaryNotificationDecider.shouldPost(off, nowMs, false, snap)) snap else null
            },
        )
        rideSummaryEdge = outcome.state
        for (action in outcome.actions) {
            when (action) {
                RideSummaryEdgeTracker.Action.ResetRideStats -> {
                    resetRideStats()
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
            snapshot = { rideStats().snapshot() },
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

    /** Called from the service's onDestroy, before its scope is cancelled. */
    fun reportRestartAtStop() {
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
    }

    /** Whether a battery level read at [readMs], on elapsedRealtime, counts for
     *  the latest ride: read since it began, or within [LEVEL_BEFORE_RIDE_MS]
     *  before, since a device switched on ahead of the radar is read first
     *  (`aLevelReadFiveMinutesBeforeTheRideStillRaisesItsReminder`,
     *  `aLevelReadLongerThanFiveMinutesBeforeTheRideRaisesNoReminder`). A stop
     *  inside the long-offline gap does not move that beginning, even one the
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
