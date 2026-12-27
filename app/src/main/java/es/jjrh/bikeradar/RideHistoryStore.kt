// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local, append-only ride history: a JSON line per ride saved, written
 * when the post-ride summary fires (see
 * [RideEndReporter.maybePostRideSummary]), when a crash checkpoint is
 * recovered on start, when a new ride begins over one never posted, or when
 * the service stops with the radar off, or later when that write failed, and
 * read back by the Ride history screen as one ride per start time ([readAll]).
 *
 * Deliberately minimal - a single JSON-lines file in app-specific
 * external storage, no database. The history is a per-ride log, not a
 * sync target: backups exclude it, it holds no location, and it is capped
 * at [MAX_RIDES] (oldest dropped) so it can't grow unbounded. With Home
 * Assistant set up it is also the queue [HaPublisher] sends each ride from
 * until Home Assistant accepts it, as a `ride_final` event without the
 * urgent warnings, radar drops and restart mark.
 *
 * Thread-safety: [append] runs on whichever of the service's threads ends the
 * ride ([RideEndReporter]) and [readAll] on a UI-launched IO coroutine, on separate
 * instances (service vs screen), and in [HaPublisher]'s ride-final pass on
 * the service's instance. The lock therefore lives on the
 * companion - one process-global monitor for the one process-global
 * file - so a read can never observe the truncate-and-rewrite window
 * of [trimIfNeeded].
 *
 * Corrupt lines (interrupted write, manual edit) are skipped on read
 * rather than failing the whole file.
 */
internal class RideHistoryStore(
    private val externalFilesDir: () -> File?,
) {
    // [append]'s, under the lock.
    private val failures = FailureRun(TAG)

    /** Append one finished ride; trims the file to [MAX_RIDES] entries. Null
     *  when the ride is in the file, else a word on why not, for the caller to
     *  keep the ride and try again ([RideCheckpointCoordinator]). */
    fun append(record: RideHistoryRecord): String? {
        synchronized(lock) {
            try {
                val file = historyFile() ?: return "no-storage"
                file.parentFile?.mkdirs()
                // A write that failed partway leaves a line with no end, which
                // would take this one with it
                // (`aRideWrittenAfterATornLineIsReadBack`).
                val torn = file.exists() && !file.readText().endsWith("\n")
                file.appendText((if (torn) "\n" else "") + record.toJsonLine() + "\n")
                trimIfNeeded(file)
                failures.over()
                return null
            } catch (t: Throwable) {
                failures.failed("ride-history append failed: $t")
                return t.className()
            }
        }
    }

    /** All stored rides, newest first. Empty when no history exists. Rides are
     *  keyed by start time: lines repeating a start ([RideCheckpointCoordinator]
     *  can append a ride again) read as one: the complete copy before a partial
     *  one, then the copy that ends last, then the later line, marked
     *  [RideHistoryRecord.restarted] if any copy is
     *  (`aRideWrittenTwiceIsReadOnce` and its neighbours). */
    fun readAll(): List<RideHistoryRecord> {
        synchronized(lock) {
            val file = historyFile() ?: return emptyList()
            if (!file.exists()) return emptyList()
            return try {
                file.readLines()
                    .mapNotNull { RideHistoryRecord.fromJsonLine(it) }
                    .asReversed()
                    .groupBy { it.startedAtMs }
                    .values
                    // maxWith keeps the first of equals, and the copies run newest first.
                    .map { copies -> copies.maxWith(compareBy({ !it.partial }, { it.endedAtMs })).copy(restarted = copies.any { it.restarted }) }
            } catch (t: Throwable) {
                Log.w(TAG, "ride-history read failed: $t")
                emptyList()
            }
        }
    }

    private fun historyFile(): File? = externalFilesDir()?.let { root ->
        File(File(root, HISTORY_DIR), FILE_NAME)
    }

    /** Through a second file and a rename, so a trim that fails leaves every
     *  ride in place (`aTrimThatFailsKeepsEveryRide`). It throws nothing: the
     *  ride [append] just wrote is in the file whatever happens here
     *  (`aRideWrittenIsInTheFileThoughTheTrimCannotReadIt`). */
    private fun trimIfNeeded(file: File) {
        try {
            val lines = file.readLines()
            if (lines.size <= MAX_RIDES) return
            val trimmed = File(file.parentFile, "$FILE_NAME.tmp")
            trimmed.writeText(lines.takeLast(MAX_RIDES).joinToString("\n", postfix = "\n"))
            if (!trimmed.renameTo(file)) Log.w(TAG, "ride-history trim could not replace the file")
        } catch (t: Throwable) {
            Log.w(TAG, "ride-history trim failed: $t")
        }
    }

    companion object {
        const val HISTORY_DIR = "ride-history"
        const val FILE_NAME = "rides.jsonl"
        const val MAX_RIDES = 200
        private const val TAG = "BikeRadar.RideHistory"

        /** Process-global: the service's writer instance and any screen's
         *  reader instance must contend on the same monitor. */
        private val lock = Any()
    }
}

/** Warns of the first failure of a run, for work asked for again every 2 s
 *  (`aRunOfFailuresIsWarnedOfOnce`). */
internal class FailureRun(private val tag: String) {
    private var failing = false

    /** True for the run's first. */
    fun failed(what: String): Boolean {
        val first = !failing
        failing = true
        if (first) Log.w(tag, what)
        return first
    }

    fun over() {
        failing = false
    }
}

/**
 * One finished ride: the post-ride summary notification's figures, the
 * measurement extrema the HA ride-summary sensor publishes, and the urgent
 * warnings and radar drops only this screen shows, so the local history is
 * useful standalone (no HA).
 * Nullable fields follow [RideStatsSnapshot]: null = "no data", never a
 * misleading zero.
 */
internal data class RideHistoryRecord(
    val startedAtMs: Long,
    val endedAtMs: Long,
    /** Vehicles detected behind, stored under the key `overtakes` that every
     *  ride already on disk holds. */
    val overtakes: Int,
    val closePasses: Int,
    val grazingPasses: Int,
    val hgvClosePasses: Int,
    val peakClosingKmh: Int?,
    val closingSpeedP90Kmh: Int?,
    val distanceKm: Float,
    val exposureSeconds: Long,
    val alertsPerKm: Float?,
    val tightestPassClearanceM: Float?,
    val tightestPassClosingKmh: Int?,
    /** True when this record was recovered from a checkpoint last written
     *  with the radar still connected, after a death or a stop of the service
     *  (`RideFinalServiceTest.aServiceStoppedWithTheRadarStillOnFilesTheRideAsPartialAtTheNextStart`):
     *  the numbers end at that write. Absent (false) on every record written
     *  by the normal post-ride path. */
    val partial: Boolean = false,
    /** Whether close-pass counting ran in this ride; null on records stored
     *  before the app kept it. */
    val closePassesCounted: Boolean? = null,
    /** The approximate count of vehicles that passed the rider; null on a
     *  radar with no lateral channel and on records stored before the app
     *  kept it, which show no passed figure. */
    val vehiclesPassed: Int? = null,
    val urgentWarnings: List<UrgentWarningEntry> = emptyList(),
    val urgentWarningRuns: Int = 0,
    val radarDrops: Int = 0,
    val longestRadarDropMs: Long = 0L,
    /** The radar's slug, naming the Home Assistant device the ride's
     *  `ride_final` event goes to; null on records stored before the app kept
     *  it, which are never sent
     *  (`HaPublisherRideFinalTest.aRideStoredWithNoRadarIsNeverSent`). */
    val radarSlug: String? = null,
    /** True on the row of a ride the app judged to have gone on after a
     *  mid-ride restart, so its figures leave out the part before
     *  (`RestartCauseServiceTest.theSummarysRowSaysTheAppRestartedDuringTheRide`,
     *  `aRestartedRideSavedAsTheRadarComesBackSaysSo`).
     *  A row recovered at a start has it only when that ride was over before
     *  the app stopped or died. Only the history screen reads it. */
    val restarted: Boolean = false,
) {
    /** A figure that is not finite is written as [fromJsonLine] reads one,
     *  since JSON has none and a ride with no line is never saved
     *  (`aFigureThatIsNotFiniteDoesNotKeepTheRideOut`). */
    fun toJsonLine(): String = JSONObject()
        .put("v", SCHEMA_VERSION)
        .put("start_ms", startedAtMs)
        .put("end_ms", endedAtMs)
        .put("overtakes", overtakes)
        .put("close_passes", closePasses)
        .put("grazing", grazingPasses)
        .put("hgv_close_passes", hgvClosePasses)
        .putOpt("peak_closing_kmh", peakClosingKmh)
        .putOpt("closing_p90_kmh", closingSpeedP90Kmh)
        .put("distance_km", (distanceKm.takeIf { it.isFinite() } ?: 0f).toDouble())
        .put("exposure_s", exposureSeconds)
        .putOpt("alerts_per_km", alertsPerKm?.takeIf { it.isFinite() })
        .putOpt("tightest_m", tightestPassClearanceM?.takeIf { it.isFinite() })
        .putOpt("tightest_kmh", tightestPassClosingKmh)
        .apply { if (partial) put("partial", true) }
        .apply { if (restarted) put("restarted", true) }
        .putOpt(COUNTED_KEY, closePassesCounted)
        .putOpt(PASSED_KEY, vehiclesPassed)
        .apply {
            if (urgentWarnings.isNotEmpty()) put(URGENTS_KEY, JSONArray(urgentWarnings.map { it.toJson() }))
            if (urgentWarningRuns > 0) put(URGENT_RUNS_KEY, urgentWarningRuns)
            if (radarDrops > 0) put(DROPS_KEY, radarDrops)
            if (longestRadarDropMs > 0L) put(LONGEST_DROP_KEY, longestRadarDropMs)
        }
        .putOpt(RADAR_KEY, radarSlug)
        .toString()

    companion object {
        /** Bump when a field changes meaning; readers tolerate unknown
         *  keys, so additions don't need a bump. 2: `tightest_m` is taken
         *  where the vehicle drew level; `closing_p90_kmh` and `tightest_kmh`
         *  come from each pass's approach peak; all three closing fields leave
         *  out readings over [ClosePassDetector.PEAK_CLOSING_MAX_MS];
         *  `close_passes`, `grazing` and `hgv_close_passes` count passes armed
         *  on closing speed alone and judged where the vehicle drew level.
         *  Version 1 records hold earlier meanings of those fields
         *  (`v2RecordsSayVersionTwo`). */
        const val SCHEMA_VERSION = 2

        private const val COUNTED_KEY = "close_passes_counted"
        private const val PASSED_KEY = "vehicles_passed"
        private const val URGENTS_KEY = "urgents"
        private const val URGENT_RUNS_KEY = "urgent_runs"
        private const val DROPS_KEY = "radar_drops"
        private const val LONGEST_DROP_KEY = "longest_drop_ms"
        private const val RADAR_KEY = "radar"

        /** What [BikeRadarService.slug] can produce. The slug names an MQTT
         *  topic, so a stored value outside it reads as none
         *  (`RideRadarSlugTest.aStoredRadarThatCouldNotBeASlugReadsAsNoneAndKeepsTheRide`). */
        private val SLUG = Regex("[a-z0-9_]+")

        /** The path is stored as a word, not an enum name, so no R8 keep rule
         *  is needed for it. */
        private const val PATH_SLOW = "slow"
        private const val PATH_STOPPED = "stopped"

        private fun UrgentWarningEntry.toJson(): JSONObject = JSONObject()
            .put("at_ms", atMs)
            .put("path", if (slowPath) PATH_SLOW else PATH_STOPPED)
            .put("behind_m", distanceBehindM)
            .put("closing_kmh", closingKmh)
            .putOpt("rider_kmh", riderKmh)
            .apply {
                if (onCall) put("call", true)
                if (times > 1) put("times", times)
            }

        /** Null for an entry that cannot be read, a negative distance or speed
         *  included, which is then left out; a count below one reads as one
         *  (`aWarningEntryWithANegativeFigureIsLeftOutAndACountBelowOneReadsAsOne`). */
        private fun urgentFromJson(o: JSONObject): UrgentWarningEntry? = try {
            val slow = when (o.getString("path")) {
                PATH_SLOW -> true
                PATH_STOPPED -> false
                else -> null
            }
            val behind = o.getInt("behind_m")
            val closing = o.getInt("closing_kmh")
            val rider = o.optIntOrNull("rider_kmh")
            if (slow == null || behind < 0 || closing < 0 || (rider ?: 0) < 0) {
                null
            } else {
                UrgentWarningEntry(
                    atMs = o.getLong("at_ms"),
                    slowPath = slow,
                    distanceBehindM = behind,
                    closingKmh = closing,
                    riderKmh = rider,
                    onCall = o.optBoolean("call", false),
                    times = o.optInt("times", 1).coerceAtLeast(1),
                )
            }
        } catch (_: Throwable) {
            null
        }

        /** Entry by entry, so a bad entry costs only itself, never the ride. */
        private fun JSONObject.urgents(): List<UrgentWarningEntry> = optJSONArray(URGENTS_KEY)?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::urgentFromJson) }
        }.orEmpty()

        fun fromSnapshot(snap: RideStatsSnapshot, endedAtMs: Long): RideHistoryRecord = RideHistoryRecord(
            startedAtMs = snap.rideStartedAtMs,
            endedAtMs = endedAtMs,
            overtakes = snap.overtakesTotal,
            closePasses = snap.closePassCount,
            grazingPasses = snap.grazingCount,
            hgvClosePasses = snap.hgvClosePassCount,
            peakClosingKmh = snap.peakClosingKmh,
            closingSpeedP90Kmh = snap.closingSpeedP90Kmh,
            distanceKm = snap.distanceRiddenKm,
            exposureSeconds = snap.exposureSeconds,
            alertsPerKm = snap.alertsPerKm,
            tightestPassClearanceM = snap.tightestPass?.clearanceM,
            tightestPassClosingKmh = snap.tightestPass?.closingKmh,
            closePassesCounted = snap.closePassesCounted,
            vehiclesPassed = snap.vehiclesPassed,
            urgentWarnings = snap.urgentWarnings,
            urgentWarningRuns = snap.urgentWarningRuns,
            radarDrops = snap.radarDrops,
            longestRadarDropMs = snap.longestRadarDropMs,
            radarSlug = snap.radarSlug,
        )

        /** Parse one stored line; null for blank or corrupt lines. A negative
         *  or non-finite count, distance or exposure time reads as zero, and a
         *  negative or non-finite figure a ride may lack reads as no data
         *  (`aNegativeFigureAlwaysStoredReadsAsZero`,
         *  `aNonFiniteOrNegativeFigureAlwaysStoredReadsAsZero`,
         *  `aNonFiniteCountReadsAsZero`,
         *  `aNegativeFigureThatMayBeMissingReadsAsNoData`,
         *  `aNonFiniteFigureThatMayBeMissingReadsAsNoData`). */
        fun fromJsonLine(line: String): RideHistoryRecord? {
            if (line.isBlank()) return null
            return try {
                val o = JSONObject(line)
                val urgents = o.urgents()
                RideHistoryRecord(
                    startedAtMs = o.getLong("start_ms"),
                    endedAtMs = o.getLong("end_ms"),
                    overtakes = o.count("overtakes", required = true),
                    closePasses = o.count("close_passes", required = true),
                    grazingPasses = o.count("grazing"),
                    hgvClosePasses = o.count("hgv_close_passes"),
                    peakClosingKmh = o.optIntOrNull("peak_closing_kmh")?.takeIf { it >= 0 },
                    closingSpeedP90Kmh = o.optIntOrNull("closing_p90_kmh")?.takeIf { it >= 0 },
                    distanceKm = o.getDouble("distance_km").toFloat().takeIf { it.isFinite() && it >= 0f } ?: 0f,
                    exposureSeconds = o.getDouble("exposure_s").takeIf { it.isFinite() && it >= 0 }?.toLong() ?: 0L,
                    alertsPerKm = o.optFloatOrNull("alerts_per_km")?.takeIf { it >= 0f },
                    tightestPassClearanceM = o.optFloatOrNull("tightest_m")?.takeIf { it >= 0f },
                    tightestPassClosingKmh = o.optIntOrNull("tightest_kmh")?.takeIf { it >= 0 },
                    partial = o.optBoolean("partial", false),
                    restarted = o.optBoolean("restarted", false),
                    closePassesCounted = if (o.has(COUNTED_KEY) && !o.isNull(COUNTED_KEY)) o.getBoolean(COUNTED_KEY) else null,
                    vehiclesPassed = o.optIntOrNull(PASSED_KEY)?.takeIf { it >= 0 },
                    urgentWarnings = urgents,
                    urgentWarningRuns = o.count(URGENT_RUNS_KEY).coerceAtLeast(urgents.size),
                    radarDrops = o.count(DROPS_KEY),
                    longestRadarDropMs = o.optDouble(LONGEST_DROP_KEY, 0.0).takeIf { it.isFinite() && it >= 0 }?.toLong() ?: 0L,
                    radarSlug = o.optString(RADAR_KEY).takeIf { SLUG.matches(it) },
                )
            } catch (_: Throwable) {
                null
            }
        }

        /** Zero when negative, not finite or, unless [required], absent; a
         *  [required] count that is absent loses the line
         *  (`aLineMissingACountEveryRideHoldsIsSkipped`). */
        private fun JSONObject.count(key: String, required: Boolean = false): Int = (if (required) getDouble(key) else optDouble(key, 0.0))
            .takeIf { it.isFinite() && it >= 0 }?.toInt() ?: 0

        private fun JSONObject.optIntOrNull(key: String): Int? = if (has(key) && !isNull(key)) {
            getDouble(key).takeIf { it.isFinite() }?.toInt()
        } else {
            null
        }

        private fun JSONObject.optFloatOrNull(key: String): Float? = if (has(key) && !isNull(key)) {
            getDouble(key).toFloat().takeIf { it.isFinite() }
        } else {
            null
        }
    }
}
