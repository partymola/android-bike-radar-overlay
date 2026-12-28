// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import es.jjrh.bikeradar.BuildConfigStamp
import es.jjrh.bikeradar.CaptureLogFiles
import es.jjrh.bikeradar.CaptureLogManager
import es.jjrh.bikeradar.CrashLogger
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EBikeStateBus
import es.jjrh.bikeradar.HaFamily
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.HaHealthBus
import es.jjrh.bikeradar.KnownDevices
import es.jjrh.bikeradar.LinkEventJournal
import es.jjrh.bikeradar.PREFS_THROTTLE
import es.jjrh.bikeradar.Permissions
import es.jjrh.bikeradar.PublicReport
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import java.io.File
import java.util.TimeZone

/** The report from what the phone holds now. Reads files, so call it off the
 *  main thread. */
internal fun readPublicReport(ctx: Context, prefs: Prefs, nowMs: Long, zone: TimeZone): String = PublicReport.build(
    gatherReportInput(ctx, prefs, ctx.getExternalFilesDir(null), HaHealthBus.families.value, EBikeStateBus.stage.value),
    nowMs,
    zone,
)

/**
 * Reads what the report is built from. Counts, flags and raw lines only: the
 * shaping lives in [PublicReport], where a test can reach it. [root] is the
 * external files directory, null when shared storage is unavailable, which
 * the report says rather than reading as empty.
 */
internal fun gatherReportInput(
    ctx: Context,
    prefs: Prefs,
    root: File?,
    haFamilies: Map<HaFamily, HaHealth>,
    eBikeStage: EBikeStage,
): PublicReport.Input {
    fun granted(permission: String) = ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED
    val crashes = root?.let { File(it, CrashLogger.CRASH_DIR) }
        ?.listFiles { f -> f.isFile && f.name.startsWith(CrashLogger.FILE_PREFIX) }
        ?.sortedByDescending { it.lastModified() }
        .orEmpty()
    val captures = root?.let { File(it, CaptureLogManager.CAPTURE_DIR) }?.listFiles { f -> CaptureLogFiles.isCaptureLog(f) }.orEmpty()
    val known = KnownDevices(ctx.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)).load().map { it.first }
    val nearbyDevices = Permissions.hasRequiredForService(ctx)
    // The list reads empty with either missing.
    val (bonded, bluetoothOn) = RadarSelection.bondedDevicesAndRadio(ctx)
    val listReadable = nearbyDevices && bluetoothOn
    return PublicReport.Input(
        buildStamp = BuildConfigStamp.line(),
        androidRelease = Build.VERSION.RELEASE.orEmpty(),
        sdkInt = Build.VERSION.SDK_INT,
        phoneMaker = Build.MANUFACTURER.orEmpty(),
        phoneModel = Build.MODEL.orEmpty(),
        setupComplete = prefs.firstRunComplete,
        alertsOn = prefs.serviceEnabled,
        paused = prefs.isPaused,
        nearbyDevicesGranted = nearbyDevices,
        notificationsShown = Permissions.notificationsShown(ctx),
        walkAwayNotificationShown = Permissions.walkAwayNotificationShows(ctx),
        overlayGranted = Settings.canDrawOverlays(ctx),
        locationGranted = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        exactAlarmsAllowed = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.TIRAMISU) {
            ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        } else {
            null
        },
        radarPinned = prefs.radarMac != null,
        rangeOnlyStream = prefs.rangeOnlyRadarMac != null,
        radarFirmware = prefs.radarFirmwareRev,
        radarProbe = prefs.radarLinkProbe,
        cameraProbe = prefs.cameraLinkProbe,
        legacyTally = prefs.radarLegacyTally,
        cameraSetUp = prefs.activeDashcamMac != null,
        cameraPaired = if (bonded.isEmpty() && !listReadable) null else bonded.any { it.mac.equals(prefs.activeDashcamMac, ignoreCase = true) },
        lightAutoSwitch = prefs.autoLightModeEnabled,
        eBikeDataOn = prefs.eBikeDataEnabled,
        eBikeStage = eBikeStage,
        alertVolume = prefs.alertVolume,
        alertDistanceM = prefs.alertMaxDistanceM,
        rideEndAfterMin = prefs.rideEndAfterMinutes,
        urgentHold = prefs.urgentUnconfidentWaitEnabled,
        lookahead = prefs.precogEnabled,
        reduceBurnIn = prefs.overlayDriftEnabled,
        dropAlertWithoutSpeed = prefs.radarDropTrackFallbackEnabled,
        haSetUp = HaCredentials(ctx).isConfigured(),
        haOutcomes = haFamilies.mapNotNull { (family, health) ->
            when (health) {
                is HaHealth.Ok -> family to null
                is HaHealth.Error -> family to health.cause
                else -> null
            }
        }.toMap(),
        storageAvailable = root != null,
        captureLogCount = captures.size,
        crashReportCount = crashes.size,
        uncleanRestarts = prefs.dirtyRestartCount,
        journalLines = root?.let { r -> LinkEventJournal({ r }).readTail(PublicReport.MAX_JOURNAL_LINES).asReversed() }.orEmpty(),
        newestCrash = crashes.firstOrNull()?.let { runCatching { it.readText() }.getOrDefault("") },
        knownDeviceNames = listOfNotNull(prefs.radarDisplayName, prefs.dashcamDisplayName) + known +
            bonded.map { it.name },
    )
}
