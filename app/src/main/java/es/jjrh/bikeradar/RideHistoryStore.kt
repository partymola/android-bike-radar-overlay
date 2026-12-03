// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * Local, append-only ride history: a JSON line per ride saved, written
 * when the post-ride summary fires (see
 * [BikeRadarService.maybePostRideSummary]) or when a crash checkpoint is
 * recovered on start, and read back by the Ride history screen as one ride
 * per start time ([readAll]).
 *
 * Deliberately minimal - a single JSON-lines file in app-specific
 * external storage, no database. The history is a per-ride log, not a
 * sync target: the app never sends it anywhere, backups exclude it, it
 * holds no location, and it is capped at [MAX_RIDES] (oldest dropped)
 * so it can't grow unbounded.
 *
 * Thread-safety: [append] runs on the service's walk-away tick (IO
 * dispatcher) and [readAll] on a UI-launched IO coroutine, on separate
 * instances (service vs screen). The lock therefore lives on the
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

    /** Append one finished ride; trims the file to [MAX_RIDES] entries. */
    fun append(record: RideHistoryRecord) {
        synchronized(lock) {
            val file = historyFile() ?: return
            try {
                file.parentFile?.mkdirs()
                file.appendText(record.toJsonLine() + "\n")
                trimIfNeeded(file)
            } catch (t: Throwable) {
                Log.w(TAG, "ride-history append failed: $t")
            }
        }
    }

    /** All stored rides, newest first. Empty when no history exists. Rides are
     *  keyed by start time: lines repeating a start ([RideCheckpointCoordinator]
     *  can append a ride again) read as one: the complete copy before a partial
     *  one, then the copy that ends last, then the later line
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
                    .map { copies -> copies.maxWith(compareBy({ !it.partial }, { it.endedAtMs })) }
            } catch (t: Throwable) {
                Log.w(TAG, "ride-history read failed: $t")
                emptyList()
            }
        }
    }

    private fun historyFile(): File? = externalFilesDir()?.let { root ->
        File(File(root, HISTORY_DIR), FILE_NAME)
    }

    private fun trimIfNeeded(file: File) {
        val lines = file.readLines()
        if (lines.size <= MAX_RIDES) return
        val kept = lines.takeLast(MAX_RIDES)
        file.writeText(kept.joinToString("\n", postfix = "\n"))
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

/**
 * One finished ride. Field set mirrors the post-ride summary
 * notification plus the measurement extrema the HA ride-summary sensor
 * publishes, so the local history is useful standalone (no HA).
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
    val minLateralClearanceM: Float?,
    val distanceKm: Float,
    val exposureSeconds: Long,
    val alertsPerKm: Float?,
    val tightestPassClearanceM: Float?,
    val tightestPassClosingKmh: Int?,
    /** True when the app died mid-ride and this record was recovered from
     *  the crash checkpoint: the numbers cover only the ride up to the last
     *  checkpoint write, not the whole ride. Absent (false) on every record
     *  written by the normal post-ride path. */
    val partial: Boolean = false,
    /** Whether close-pass counting ran in this ride; null on records stored
     *  before the app kept it. */
    val closePassesCounted: Boolean? = null,
    /** The approximate count of vehicles that passed the rider; null on a
     *  radar with no lateral channel and on records stored before the app
     *  kept it, which show no passed figure. */
    val vehiclesPassed: Int? = null,
) {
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
        .putOpt("min_lateral_m", minLateralClearanceM)
        .put("distance_km", distanceKm.toDouble())
        .put("exposure_s", exposureSeconds)
        .putOpt("alerts_per_km", alertsPerKm)
        .putOpt("tightest_m", tightestPassClearanceM)
        .putOpt("tightest_kmh", tightestPassClosingKmh)
        .apply { if (partial) put("partial", true) }
        .putOpt(COUNTED_KEY, closePassesCounted)
        .putOpt(PASSED_KEY, vehiclesPassed)
        .toString()

    companion object {
        /** Bump when a field changes meaning; readers tolerate unknown
         *  keys, so additions don't need a bump. 2: `min_lateral_m` and
         *  `tightest_m` are taken where each vehicle drew level;
         *  `closing_p90_kmh` and `tightest_kmh` come from each pass's
         *  approach peak; all three closing fields leave out readings over
         *  [ClosePassDetector.PEAK_CLOSING_MAX_MS]; `close_passes`, `grazing`
         *  and `hgv_close_passes` count passes armed on closing speed alone
         *  and judged where the vehicle drew level. Version 1 records hold
         *  earlier meanings of those fields (`v2RecordsSayVersionTwo`). */
        const val SCHEMA_VERSION = 2

        private const val COUNTED_KEY = "close_passes_counted"
        private const val PASSED_KEY = "vehicles_passed"

        fun fromSnapshot(snap: RideStatsSnapshot, endedAtMs: Long): RideHistoryRecord = RideHistoryRecord(
            startedAtMs = snap.rideStartedAtMs,
            endedAtMs = endedAtMs,
            overtakes = snap.overtakesTotal,
            closePasses = snap.closePassCount,
            grazingPasses = snap.grazingCount,
            hgvClosePasses = snap.hgvClosePassCount,
            peakClosingKmh = snap.peakClosingKmh,
            closingSpeedP90Kmh = snap.closingSpeedP90Kmh,
            minLateralClearanceM = snap.minLateralClearanceM,
            distanceKm = snap.distanceRiddenKm,
            exposureSeconds = snap.exposureSeconds,
            alertsPerKm = snap.alertsPerKm,
            tightestPassClearanceM = snap.tightestPass?.clearanceM,
            tightestPassClosingKmh = snap.tightestPass?.closingKmh,
            closePassesCounted = snap.closePassesCounted,
            vehiclesPassed = snap.vehiclesPassed,
        )

        /** Parse one stored line; null for blank or corrupt lines. */
        fun fromJsonLine(line: String): RideHistoryRecord? {
            if (line.isBlank()) return null
            return try {
                val o = JSONObject(line)
                RideHistoryRecord(
                    startedAtMs = o.getLong("start_ms"),
                    endedAtMs = o.getLong("end_ms"),
                    overtakes = o.getInt("overtakes"),
                    closePasses = o.getInt("close_passes"),
                    grazingPasses = o.optInt("grazing", 0),
                    hgvClosePasses = o.optInt("hgv_close_passes", 0),
                    peakClosingKmh = o.optIntOrNull("peak_closing_kmh"),
                    closingSpeedP90Kmh = o.optIntOrNull("closing_p90_kmh"),
                    minLateralClearanceM = o.optFloatOrNull("min_lateral_m"),
                    distanceKm = o.getDouble("distance_km").toFloat(),
                    exposureSeconds = o.getLong("exposure_s"),
                    alertsPerKm = o.optFloatOrNull("alerts_per_km"),
                    tightestPassClearanceM = o.optFloatOrNull("tightest_m"),
                    tightestPassClosingKmh = o.optIntOrNull("tightest_kmh"),
                    partial = o.optBoolean("partial", false),
                    closePassesCounted = if (o.has(COUNTED_KEY) && !o.isNull(COUNTED_KEY)) o.getBoolean(COUNTED_KEY) else null,
                    vehiclesPassed = o.optIntOrNull(PASSED_KEY),
                )
            } catch (_: Throwable) {
                null
            }
        }

        private fun JSONObject.optIntOrNull(key: String): Int? = if (has(key) && !isNull(key)) getInt(key) else null

        private fun JSONObject.optFloatOrNull(key: String): Float? = if (has(key) && !isNull(key)) {
            getDouble(key).toFloat()
        } else {
            null
        }
    }
}
