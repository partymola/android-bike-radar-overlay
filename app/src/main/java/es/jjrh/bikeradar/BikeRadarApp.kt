// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import java.io.File

/**
 * Application entry point. It installs [CrashLogger] as early as possible, so
 * an uncaught exception on ANY thread - including one during MainActivity /
 * Compose startup, before the foreground service ever runs - is recorded to
 * app storage for later diagnosis. At each start until every file has passed,
 * it also goes over the files an upgraded install already holds and masks device
 * identifiers in those it can rewrite ([LogRedaction.maskStoredFilesOnce]). It
 * deletes the whole-screen pictures an older build could save, runs the
 * one-time settings migrations the service relies on, and keeps the saved
 * approximate area in step with the settings: read when one starts needing it,
 * deleted when none does ([LocationCache]). It also clears a Debug scenario's
 * demo camera that an older build left stored ([Prefs.clearOldDemoDashcam]).
 */
class BikeRadarApp : Application() {

    private var locationSettingsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        // Before any screen can share a file.
        runCatching { LogRedaction.maskStoredFilesOnce(Prefs(this), getExternalFilesDir(null)) }
            .onFailure { Log.w("BikeRadar.App", "masking stored files failed: $it") }
        // Whole-screen pictures an older build saved, which the Privacy screen
        // does not cover. Deletion: `OldScreenshotsTest`.
        runCatching { getExternalFilesDir(null)?.let { check(File(it, "screenshots").deleteRecursively()) } }
            .onFailure { Log.w("BikeRadar.App", "old screenshot delete failed: $it") }
        // Before the walk-away migration and the location sync, which read the
        // dashcam settings (`DemoDashcamLendTest`).
        runCatching { Prefs(this).clearOldDemoDashcam() }
            .onFailure { Log.w("BikeRadar.App", "old demo dashcam clear failed: $it") }
        // Before the service can start, so its first tick reads the result.
        runCatching { Prefs(this).migrateWalkAwayAlarms() }
            .onFailure { Log.w("BikeRadar.App", "walk-away alarm migration failed: $it") }
        // Revoking location kills the process, so a start is where that is seen.
        runCatching { LocationCache.syncWithSettings(this) }
            .onFailure { Log.w("BikeRadar.App", "location sync failed: $it") }
        // A refresh both deletes an area no longer used and reads one just
        // switched on, which the rider may never resume a screen to trigger.
        locationSettingsListener = Prefs(this).onLocationSettingsChange { LocationCache.refreshIfStale(this) }
    }
}
