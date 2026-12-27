// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.util.Log
import java.io.File

/**
 * Crash-safe checkpoint of the in-flight ride, closing the two windows where
 * a process death silently loses ride data:
 *
 *  - **Mid-ride**: the stats accumulator is memory-only, so an OOM-kill or
 *    crash used to restart the ride from zero with no trace of the first
 *    half. The walk-away tick now checkpoints the latest meaningful snapshot
 *    (marked `partial` - the ride was still running when it was written).
 *  - **Post-ride dwell**: the history append only happens when the summary
 *    posts, minutes after the radar goes silent - and a parked phone
 *    is exactly when Android reclaims memory. The off-episode edge rewrites
 *    the checkpoint as complete (`partial=false`, ended at the off instant),
 *    so a death inside the dwell no longer erases a finished ride.
 *
 * The next service start flushes any leftover checkpoint straight into the
 * ride history ([RideCheckpointStore.take]). A new ride beginning over one
 * never posted writes it to the history, and so does a service stopped with
 * the radar off; the normal summary path clears it instead. Each writes the
 * history before it clears the slot, so a death between the two can append the
 * ride again on restart - the reverse order would lose the ride instead.
 * [RideHistoryStore.readAll] reads such a repeat as one ride, sent to Home
 * Assistant once (`RideFinalServiceTest.aRideAlreadySavedAsTheAppDiedIsReadAndSentOnce`).
 *
 * [RideCheckpointDecider] is the pure write-gate; [RideCheckpointStore] is
 * the single-slot file (temp-write + rename, so a crash mid-write leaves the
 * previous checkpoint intact; a corrupt slot is discarded, never fatal).
 */
internal object RideCheckpointDecider {

    /**
     * Decide whether the current tick needs a checkpoint write, and build
     * the record if so. The change gate compares the RECORD the write would
     * produce (with the end time zeroed) against the last settled one
     * [prevRecord] - never the raw stats snapshot, whose time-derived fields
     * (alerts-per-hour) drift on every call and would turn each tick into a
     * flash write. Zeroing the end time keeps the gate blind to the two
     * legitimate drifts a record carries: the in-flight "current as of now"
     * end time, and wall-clock adjustments re-basing the off-instant
     * conversion. What remains is exactly the persisted ride data plus the
     * partial flag, so the off-episode is write-free and the off-edge flip
     * to complete still fires. Bench blips never checkpoint (the same
     * meaningful-ride gate the summary uses), so a restart cannot resurrect
     * a non-ride into history.
     */
    fun plan(
        prevRecord: RideHistoryRecord?,
        snap: RideStatsSnapshot,
        radarOffSinceMs: Long?,
        nowMonoMs: Long,
        nowWallMs: Long,
    ): RideHistoryRecord? {
        if (!RideSummaryNotificationDecider.isMeaningful(snap)) return null
        // A finished ride ended when the radar went off (the dwell is
        // detection latency, not riding time); an in-flight one is only
        // "current as of now".
        val endedAtMs = if (radarOffSinceMs != null) {
            ClockConversion.monotonicToWallMs(radarOffSinceMs, nowMonoMs, nowWallMs)
        } else {
            nowWallMs
        }
        val candidate = RideHistoryRecord.fromSnapshot(snap, endedAtMs)
            .copy(partial = radarOffSinceMs == null)
        if (prevRecord != null &&
            candidate.copy(endedAtMs = 0L) == prevRecord.copy(endedAtMs = 0L)
        ) {
            return null
        }
        return candidate
    }
}

/**
 * Owns the checkpoint lifecycle so the service keeps only one-line calls:
 * recover-and-flush at start, settle on a posted summary, flush on a new
 * ride and at a stop, and the per-tick write gate. Called only under
 * [RideEndReporter]'s lock, plus the synchronous onCreate recovery, which
 * happens before there is a reporter.
 *
 * [tick] is best-effort by contract: the snapshot read can race the
 * Main-thread stats writer mid-ride (the same accepted class as the HA
 * publish loop), and a throw must not escape into the tick loop that also
 * drives the walk-away alarm, ride summary, and radar-drop cue - the
 * checkpoint is a safety net, never a crash source.
 */
internal class RideCheckpointCoordinator(
    private val store: RideCheckpointStore,
    private val appendToHistory: (RideHistoryRecord) -> Unit,
    private val journal: (String) -> Unit,
    private val logWarn: (String) -> Unit,
) {
    /** The settled state the write gate compares against: the last record
     *  written to the slot, or - after a normal post - the record history
     *  already holds, so the following ticks cannot re-create a checkpoint
     *  for a ride already persisted. */
    private var lastRecord: RideHistoryRecord? = null

    /** The ride so far is worth saving: only a meaningful one is written. */
    val holdsRide: Boolean get() = lastRecord != null

    /** Flush a ride a previous process death left behind: the normal
     *  summary path clears the slot, so finding one here means the ride
     *  never made it into history. Meaningfulness was gated at write time;
     *  no notification is posted (the ride may be hours old).
     *
     *  Returns the recovered record, or null. A partial one means the radar
     *  was still connected at the last write, whether the process then died
     *  or the service was stopped
     *  (`RideFinalServiceTest.aServiceStoppedWithTheRadarStillOnFilesTheRideAsPartialAtTheNextStart`);
     *  a complete one, that the radar was already off. The service scopes the
     *  "app restarted mid-ride" attention item to a partial one, found at
     *  this start or by an earlier one that left the restart owed
     *  ([RestartDebt]), because the dirty-restart marker alone cannot tell a
     *  mid-ride crash from a between-rides reinstall or force-stop (both skip
     *  onDestroy). */
    fun recoverOnStart(): RideHistoryRecord? {
        val leftover = store.take(appendToHistory) ?: return null
        journal("recovered a ride from the crash checkpoint (partial=${leftover.partial})")
        return leftover
    }

    /** The ride is safely in history; a leftover checkpoint would duplicate
     *  it on the next start. Marking the posted record as the settled state
     *  (rather than nulling) keeps the very next ticks - same stats, radar
     *  still off - from re-creating the checkpoint just cleared. */
    fun onSummaryPosted(posted: RideHistoryRecord) {
        store.clear()
        lastRecord = posted
    }

    /** New ride: the ride before goes into history as last checkpointed,
     *  marked [RideHistoryRecord.restarted] when [restarted], unless its
     *  summary was [posted], which wrote it there
     *  (`BikeRadarServiceRideEndTest.aPostedRideIsNotSavedAgainWhenTheRadarReturns`).
     *  Returns the record saved, or null. The null marker is safe - fresh
     *  stats fail the meaningful gate, so nothing rewrites until real
     *  riding. */
    fun onNewRide(posted: Boolean, restarted: Boolean): RideHistoryRecord? {
        val unposted = lastRecord?.takeIf { !posted }?.copy(restarted = restarted)
        if (unposted != null) appendToHistory(unposted)
        store.clear()
        lastRecord = null
        return unposted
    }

    /** The service is stopping: a ride whose radar is off is over, and goes
     *  into history as on a new ride. One still running stays in the slot for
     *  the next start (`RideSaveServiceTest.aServiceStoppedWithTheRadarOnLeavesTheRideToTheNextStart`). */
    fun onStop(posted: Boolean, restarted: Boolean): RideHistoryRecord? = if (lastRecord?.partial == false) onNewRide(posted, restarted) else null

    /** Checkpoint the in-flight ride when its record-relevant state changed
     *  (see [RideCheckpointDecider.plan]). [snapshot] is invoked inside the
     *  guard - it is the racy read. */
    fun tick(
        snapshot: () -> RideStatsSnapshot,
        radarOffSinceMs: Long?,
        nowMonoMs: Long,
        nowWallMs: Long,
    ) {
        try {
            val record = RideCheckpointDecider.plan(
                prevRecord = lastRecord,
                snap = snapshot(),
                radarOffSinceMs = radarOffSinceMs,
                nowMonoMs = nowMonoMs,
                nowWallMs = nowWallMs,
            ) ?: return
            store.write(record)
            lastRecord = record
        } catch (t: Throwable) {
            logWarn("ride checkpoint skipped: $t")
        }
    }
}

/** Single-slot persisted checkpoint. All methods are best-effort and
 *  corruption-tolerant; the checkpoint is a safety net, never a crash source. */
internal class RideCheckpointStore(
    private val externalFilesDir: () -> File?,
) {

    /** Replace the slot atomically: write a temp file, then rename over the
     *  slot, so a crash mid-write leaves the previous checkpoint readable. */
    fun write(record: RideHistoryRecord) {
        val file = checkpointFile() ?: return
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(record.toJsonLine())
            if (!tmp.renameTo(file)) {
                // Rename across a broken FS state: fall back to a direct
                // write rather than silently keeping a stale checkpoint.
                file.writeText(record.toJsonLine())
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "checkpoint write failed: $t")
        }
    }

    /** Read the slot, hand its record to [keep], THEN clear it. Null when
     *  absent or corrupt (a corrupt slot is deleted so it cannot wedge every
     *  future start). */
    fun take(keep: (RideHistoryRecord) -> Unit = {}): RideHistoryRecord? {
        val file = checkpointFile() ?: return null
        if (!file.exists()) return null
        val record = try {
            RideHistoryRecord.fromJsonLine(file.readText())
        } catch (t: Throwable) {
            Log.w(TAG, "checkpoint read failed: $t")
            null
        }
        record?.let(keep)
        clear()
        return record
    }

    fun clear() {
        try {
            checkpointFile()?.delete()
        } catch (_: Throwable) {}
    }

    private fun checkpointFile(): File? = externalFilesDir()?.let { root ->
        File(File(root, RideHistoryStore.HISTORY_DIR), FILE_NAME)
    }

    companion object {
        const val FILE_NAME = "checkpoint.json"
        private const val TAG = "BikeRadar.RideHistory"
    }
}
