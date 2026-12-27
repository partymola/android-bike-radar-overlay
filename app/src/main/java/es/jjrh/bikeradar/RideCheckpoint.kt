// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.os.SystemClock
import java.io.File

/**
 * Crash-safe checkpoint of the in-flight ride, closing the two windows where
 * a process death silently loses ride data:
 *
 *  - **Mid-ride**: the stats accumulator is memory-only, so an OOM-kill or
 *    crash restarts the ride from zero. Each pass of [RideEndReporter]
 *    checkpoints the latest meaningful snapshot (marked `partial` - the ride
 *    was still running when it was written).
 *  - **Post-ride dwell**: the history append only happens when the summary
 *    posts, minutes after the radar goes silent - and a parked phone
 *    is exactly when Android reclaims memory. The off-episode edge rewrites
 *    the checkpoint as complete (`partial=false`, ended at the off instant),
 *    so a death inside the dwell no longer erases a finished ride.
 *
 * The next service start flushes any leftover checkpoint straight into the
 * ride history ([RideCheckpointCoordinator.recoverOnStart]). A posted summary,
 * a new ride beginning over one never posted and a service stopped with the
 * radar off write the ride to the history too. A ride leaves the slot only once
 * the history holds it, so a death between the two can append the ride again on
 * restart - the reverse order would lose the ride instead. The exception is a
 * slot that stays unreadable, which the next ride is written over
 * (`RideCheckpointTest.aSlotStillUnreadableGivesWayToTheNextRide`).
 * [RideHistoryStore.readAll] reads such a repeat as one ride, sent to Home
 * Assistant once (`RideFinalServiceTest.aRideAlreadySavedAsTheAppDiedIsReadAndSentOnce`).
 *
 * [RideCheckpointDecider] is the pure write-gate; [RideCheckpointStore] is
 * the slot, one file (temp-write + rename, so a crash mid-write leaves the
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
 * recover-and-flush at start, save a ride that is over, and the per-tick write
 * gate. Called only under [RideEndReporter]'s lock, plus the synchronous
 * onCreate recovery, which happens before there is a reporter.
 *
 * A ride that is over waits in [unsaved], and in the slot, until the history
 * takes it: every pass, the service's stop and the next start try again
 * ([saveWaiting],
 * `RideSaveServiceTest.aRideTheHistoryCannotTakeStaysInTheCheckpointUntilItCan`).
 * Only then does it leave the slot and is it logged as saved. The next ride is
 * checkpointed beside it (`aRideBegunOverAnUnsavedOneIsKeptBesideIt`).
 *
 * [tick] is best-effort by contract: the snapshot read can race the
 * Main-thread stats writer mid-ride (the same accepted class as the HA
 * publish loop), and a throw must not skip the rest of the pass, which sets
 * the save's alarm - the checkpoint is a safety net, never a crash source.
 */
internal class RideCheckpointCoordinator(
    private val store: RideCheckpointStore,
    /** [RideHistoryStore.append]: why the ride is not in the history, or null
     *  when it is. */
    private val appendToHistory: (RideHistoryRecord) -> String?,
    private val journal: (String) -> Unit,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val skips = FailureRun("BikeRadar")

    /** The ride not yet over, as last checkpointed: what the write gate
     *  compares against. Null when it is not worth saving. */
    private var current: RideHistoryRecord? = null

    /** Whether [current] reached the slot; if not, the next tick writes it
     *  whatever has changed (`aCheckpointThatFailedIsWrittenAgainByTheNextTick`). */
    private var currentWritten = false

    /** A ride that is over. [offSinceMs]: when its radar went off, on
     *  elapsedRealtime, or null for one recovered at a start. */
    private class Over(val record: RideHistoryRecord, val offSinceMs: Long?) {
        /** Why the history first refused it, once it has. */
        var refusal: String? = null
    }

    /** The rides that are over and not in the history, oldest first. */
    private val unsaved = ArrayDeque<Over>()

    /** Whether what an earlier process left in the slot has been read, or
     *  written over. */
    private var slotRead = false

    /** The ride so far is worth saving: only a meaningful one is written. */
    val holdsRide: Boolean get() = current != null

    /** Flush a ride a previous process left in the slot: one it never saved, or
     *  saved and died before clearing. Meaningfulness was gated at write time;
     *  no notification is posted (the ride may be hours old).
     *
     *  Returns the recovered record, the latest of several, or null, also when
     *  the slot cannot be read now: the first pass that can then saves its
     *  rides ([saveWaiting]), with no restart notice for one a crash cut
     *  short. A partial one means the radar was still connected at the last
     *  write, whether the process then died or the service was stopped
     *  (`RideFinalServiceTest.aServiceStoppedWithTheRadarStillOnFilesTheRideAsPartialAtTheNextStart`);
     *  a complete one, that the radar was already off. The service scopes the
     *  "app restarted mid-ride" attention item to a partial one, found at
     *  this start or by an earlier one that left the restart owed
     *  ([RestartDebt]), because the dirty-restart marker alone cannot tell a
     *  mid-ride crash from a between-rides reinstall or force-stop (both skip
     *  onDestroy). */
    fun recoverOnStart(): RideHistoryRecord? = takeSlot().also { saveWaiting() }

    /** The ride is over, with its radar off since [offSinceMs]: it waits for
     *  [saveWaiting] as [record], or as last checkpointed, marked
     *  [RideHistoryRecord.restarted] when [restarted]. Nothing waits when it
     *  was not worth a checkpoint, or is over already
     *  (`BikeRadarServiceRideEndTest.aPostedRideIsNotSavedAgainWhenTheRadarReturns`). */
    fun rideOver(restarted: Boolean, offSinceMs: Long?, record: RideHistoryRecord? = current) {
        if (record == null) return
        current = null
        unsaved += Over(record.copy(restarted = restarted), offSinceMs)
        writeSlot()
    }

    /** The service is stopping: a ride whose radar is off is over. One still
     *  running stays in the slot for the next start
     *  (`RideSaveServiceTest.aServiceStoppedWithTheRadarOnLeavesTheRideToTheNextStart`),
     *  as does one the history does not take. */
    fun onStop(restarted: Boolean, offSinceMs: Long?) {
        if (current?.partial == false) rideOver(restarted, offSinceMs)
        saveWaiting()
    }

    /** Asks the history again to take each ride that is over, one in a slot not
     *  read yet included (`aSlotUnreadAtTheStartIsReadByTheFirstPassThatCan`).
     *  True when it took one, so Home Assistant can be offered it. */
    fun saveWaiting(): Boolean {
        if (!slotRead) takeSlot()
        var saved = false
        while (unsaved.isNotEmpty()) {
            val ride = unsaved.first()
            val why = appendToHistory(ride.record)
            if (why != null) {
                if (ride.refusal == null) {
                    ride.refusal = why
                    journal("ride not saved yet: the history did not take it ($why)")
                }
                break
            }
            // After the write, however long it took.
            val savedAtMs = clock()
            unsaved.removeFirst()
            saved = true
            val cleared = writeSlot()
            val leftover = ride.record
            if (ride.offSinceMs == null) {
                // Not "left unsaved": the earlier run may have saved it and
                // died before it cleared the slot.
                journal("ride found in the checkpoint and added to the history (partial=${leftover.partial})")
            } else {
                val offSec = (savedAtMs - ride.offSinceMs) / 1000
                journal("ride saved $offSec s after the radar went off")
            }
            // Said again, since the log is on the same storage and can have lost
            // the line that said it first
            // (`RideSaveServiceTest.whyARideWaitedReachesTheLogOnceThereIsStorageAgain`).
            if (ride.refusal != null) journal("ride waited to be saved: the history had not taken it (${ride.refusal})")
            if (!cleared) journal("crash checkpoint could not be cleared of a ride that was saved")
        }
        return saved
    }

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
            val planned = RideCheckpointDecider.plan(
                prevRecord = current.takeIf { currentWritten },
                snap = snapshot(),
                radarOffSinceMs = radarOffSinceMs,
                nowMonoMs = nowMonoMs,
                nowWallMs = nowWallMs,
            )
            skips.over()
            current = planned ?: return
            currentWritten = writeSlot()
        } catch (t: Throwable) {
            skips.failed("ride checkpoint skipped: $t")
        }
    }

    /** The slot holds every ride the history does not, [current] last. One not
     *  read yet is read first, for the rides a write would replace
     *  (`aSlotUnreadAtTheStartIsReadBeforeTheNextRideIsWritten`). If it still
     *  cannot be read, the write goes ahead and those rides are lost: kept, a
     *  file that stays unreadable would leave every later ride with no
     *  checkpoint (`aSlotStillUnreadableGivesWayToTheNextRide`). */
    private fun writeSlot(): Boolean {
        if (!slotRead) takeSlot()
        if (!store.write(unsaved.map { it.record } + listOfNotNull(current))) return false
        if (!slotRead) journal("crash checkpoint could not be read and was replaced; any ride in it is lost")
        slotRead = true
        return true
    }

    /** The rides an earlier process left in the slot wait for [saveWaiting],
     *  ahead of this one's. Returns the last, or null with none read. */
    private fun takeSlot(): RideHistoryRecord? {
        val left = store.read(journal) ?: return null
        slotRead = true
        unsaved.addAll(0, left.map { Over(it, offSinceMs = null) })
        return left.lastOrNull()
    }
}

/** The persisted checkpoint: one file, a JSON line per ride the history does
 *  not hold. All methods are best-effort and corruption-tolerant; the
 *  checkpoint is a safety net, never a crash source. */
internal class RideCheckpointStore(
    private val externalFilesDir: () -> File?,
) {
    private val writeFailures = FailureRun(TAG)
    private val readFailures = FailureRun(TAG)

    /** Replace the slot atomically: write a temp file, then rename over the
     *  slot, so a crash mid-write leaves the previous checkpoint readable. No
     *  rides leave no file. False when the slot does not hold [records]. */
    fun write(records: List<RideHistoryRecord>): Boolean {
        if (records.isEmpty()) return clear()
        return try {
            val text = records.joinToString("\n") { it.toJsonLine() }
            val file = checkpointFile() ?: return false
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                // Rename across a broken FS state: fall back to a direct
                // write rather than silently keeping a stale checkpoint.
                file.writeText(text)
                tmp.delete()
            }
            writeFailures.over()
            true
        } catch (t: Throwable) {
            writeFailures.failed("checkpoint write failed: $t")
            false
        }
    }

    /** The rides in the slot, oldest first, none when it is absent, null when
     *  it cannot be read. A slot with no readable ride is deleted so it cannot
     *  wedge every future start. [journal] is told of a slot that held a ride
     *  it could not read. */
    fun read(journal: (String) -> Unit = {}): List<RideHistoryRecord>? = try {
        checkpointFile()?.let { file ->
            val there = file.exists()
            val lines = if (there) file.readLines() else emptyList()
            val records = lines.mapNotNull(RideHistoryRecord::fromJsonLine)
            if (there && records.isEmpty()) {
                if (clear()) {
                    journal("crash checkpoint held no readable ride and was deleted")
                } else {
                    journal("crash checkpoint held no readable ride and could not be deleted")
                }
            } else if (records.size < lines.size) {
                journal("crash checkpoint held an unreadable ride beside a readable one")
            }
            readFailures.over()
            records
        }
    } catch (t: Throwable) {
        readFailures.failed("checkpoint read failed: $t")
        null
    }

    /** False when the slot may still be there. */
    private fun clear(): Boolean = try {
        checkpointFile()?.let { it.delete() || !it.exists() } ?: false
    } catch (_: Throwable) {
        false
    }

    private fun checkpointFile(): File? = externalFilesDir()?.let { root ->
        File(File(root, RideHistoryStore.HISTORY_DIR), FILE_NAME)
    }

    companion object {
        const val FILE_NAME = "checkpoint.json"
        private const val TAG = "BikeRadar.RideHistory"
    }
}
