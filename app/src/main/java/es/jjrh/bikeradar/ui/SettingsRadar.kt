// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.Opacity
import androidx.compose.material.icons.filled.PowerOff
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TurnSlightRight
import androidx.compose.material.icons.filled.WidthNormal
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.NavController
import es.jjrh.bikeradar.AlertDecider
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.Permissions
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarLinkCoordinator
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.ServiceNotifications
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun SettingsRadar(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsRadarBody(navController, prefs)
    }
}

@Composable
internal fun SettingsRadarBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    val br = LocalBrColors.current
    val creds = remember { HaCredentials(ctx) }
    val haConfigured = creds.baseUrl.isNotBlank() && creds.token.isNotBlank()

    // Slider/toggle UI state is saveable so an in-progress drag survives
    // Activity recreate (rotation, system trim). Each onValueChangeFinished
    // commits to Prefs, which is the durable backing store.
    var alertVol by rememberSaveable { mutableIntStateOf(prefs.alertVolume) }
    var alertDist by rememberSaveable { mutableIntStateOf(prefs.alertMaxDistanceM) }
    var urgentMargin by rememberSaveable { mutableFloatStateOf(prefs.urgentPassClearanceM) }
    var closingCeiling by rememberSaveable { mutableStateOf(prefs.closingSpeedCeilingMs) }
    var visualDist by rememberSaveable { mutableIntStateOf(prefs.visualMaxDistanceM) }
    var overlayOpacity by rememberSaveable { mutableFloatStateOf(prefs.overlayOpacity) }
    var overlayHeight by rememberSaveable { mutableIntStateOf(prefs.overlayHeightPercent) }
    var overlayOnLeft by rememberSaveable { mutableStateOf(prefs.overlayOnLeft) }
    var overlayNarrow by rememberSaveable { mutableStateOf(prefs.overlayNarrow) }
    var fadeChoice by rememberSaveable { mutableStateOf(prefs.overlayFadeDistant) }
    // Until the rider chooses, the switch shows what the overlay will do on
    // their radar: the same "distance only" answer the radar screen gives.
    val radarState by RadarStateBus.state.collectAsState()
    val paired = remember { RadarSelection.bondedDevices(ctx) }
    var showSidePicker by rememberSaveable { mutableStateOf(false) }
    var adaptive by rememberSaveable { mutableStateOf(prefs.adaptiveAlertsEnabled) }
    var urgentLowSpeed by rememberSaveable { mutableStateOf(prefs.urgentLowSpeedEnabled) }
    var turnAware by rememberSaveable { mutableStateOf(prefs.turnAwareAlertsEnabled) }
    var batteryThreshold by rememberSaveable { mutableIntStateOf(prefs.batteryLowThresholdPct) }
    var batteryShowLabels by rememberSaveable { mutableStateOf(prefs.batteryShowLabels) }
    var closePassLogging by rememberSaveable { mutableStateOf(prefs.closePassLoggingEnabled) }
    var closePassEmitMinX by rememberSaveable { mutableFloatStateOf(prefs.closePassEmitMinRangeXM) }
    var closePassRiderFloor by rememberSaveable { mutableIntStateOf(prefs.closePassRiderSpeedFloorKmh) }
    var closePassClosingFloor by rememberSaveable { mutableIntStateOf(prefs.closePassClosingSpeedFloorMs) }
    var radarLongOfflineThreshold by rememberSaveable { mutableIntStateOf(prefs.radarLongOfflineThresholdMinutes) }
    var radarLongOfflineCap by rememberSaveable { mutableIntStateOf(prefs.radarLongOfflineCapSec) }
    var bannerPersistent by rememberSaveable { mutableStateOf(prefs.reconnectBannerPersistent) }
    var noRadarWarning by rememberSaveable { mutableStateOf(prefs.noRadarRideWarningEnabled) }
    var radarLeftOnAlarm by rememberSaveable { mutableStateOf(prefs.radarLeftOnAlarmEnabled) }
    val walkAwayNotificationShows = rememberWalkAwayNotificationShows()
    val walkAwayCanBypassDnd = rememberWalkAwayCanBypassDnd()
    // serviceEnabled has no in-progress drag to mirror, so it is read from
    // prefs.flow rather than kept in a local rememberSaveable.
    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    val serviceEnabled = prefsSnap.serviceEnabled
    // The volume step, reached from this screen's Alert sounds row, writes the
    // same pref, and this entry's saved slider value outlives the trip there.
    LaunchedEffect(prefsSnap.alertVolume) { alertVol = prefsSnap.alertVolume }
    var showStopDialog by rememberSaveable { mutableStateOf(false) }

    SettingsRadarContent(
        navController = navController,
        haConfigured = haConfigured,
        serviceEnabled = serviceEnabled,
        alertVol = alertVol,
        onAlertVolChange = { alertVol = it },
        onAlertVolFinished = { prefs.alertVolume = alertVol },
        alertDist = alertDist,
        onAlertDistChange = { alertDist = it },
        onAlertDistFinished = { prefs.alertMaxDistanceM = alertDist },
        urgentMargin = urgentMargin,
        onUrgentMarginChange = { urgentMargin = it },
        onUrgentMarginFinished = { prefs.urgentPassClearanceM = urgentMargin },
        closingCeiling = closingCeiling,
        onClosingCeilingChange = { closingCeiling = it },
        onClosingCeilingFinished = { prefs.closingSpeedCeilingMs = closingCeiling },
        visualDist = visualDist,
        onVisualDistChange = { visualDist = it },
        onVisualDistFinished = { prefs.visualMaxDistanceM = visualDist },
        overlayOpacity = overlayOpacity,
        onOverlayOpacityChange = { overlayOpacity = it },
        onOverlayOpacityFinished = { prefs.overlayOpacity = overlayOpacity },
        overlayHeight = overlayHeight,
        onOverlayHeightChange = { overlayHeight = it },
        onOverlayHeightFinished = { prefs.overlayHeightPercent = overlayHeight },
        fadeDistant = fadeChoice
            ?: !RadarSelection.reportsDistanceOnly(radarState.source, prefs.rangeOnlyRadarMac, prefsSnap.radarMac, paired),
        onFadeDistantChange = {
            fadeChoice = it
            prefs.overlayFadeDistant = it
        },
        overlayOnLeft = overlayOnLeft,
        onOverlaySideClick = { showSidePicker = true },
        overlayNarrow = overlayNarrow,
        onOverlayNarrowChange = {
            overlayNarrow = it
            prefs.overlayNarrow = it
        },
        adaptive = adaptive,
        onAdaptiveChange = {
            adaptive = it
            prefs.adaptiveAlertsEnabled = it
        },
        urgentLowSpeed = urgentLowSpeed,
        onUrgentLowSpeedChange = {
            urgentLowSpeed = it
            prefs.urgentLowSpeedEnabled = it
        },
        turnAware = turnAware,
        onTurnAwareChange = {
            turnAware = it
            prefs.turnAwareAlertsEnabled = it
        },
        batteryThreshold = batteryThreshold,
        onBatteryThresholdChange = { batteryThreshold = it },
        onBatteryThresholdFinished = { prefs.batteryLowThresholdPct = batteryThreshold },
        batteryShowLabels = batteryShowLabels,
        onBatteryShowLabelsChange = {
            batteryShowLabels = it
            prefs.batteryShowLabels = it
        },
        closePassLogging = closePassLogging,
        onClosePassLoggingChange = {
            closePassLogging = it
            prefs.closePassLoggingEnabled = it
        },
        closePassEmitMinX = closePassEmitMinX,
        onClosePassEmitMinXChange = { closePassEmitMinX = it },
        onClosePassEmitMinXFinished = { prefs.closePassEmitMinRangeXM = closePassEmitMinX },
        closePassRiderFloor = closePassRiderFloor,
        onClosePassRiderFloorChange = { closePassRiderFloor = it },
        onClosePassRiderFloorFinished = { prefs.closePassRiderSpeedFloorKmh = closePassRiderFloor },
        closePassClosingFloor = closePassClosingFloor,
        onClosePassClosingFloorChange = { closePassClosingFloor = it },
        onClosePassClosingFloorFinished = { prefs.closePassClosingSpeedFloorMs = closePassClosingFloor },
        radarLongOfflineThreshold = radarLongOfflineThreshold,
        onRadarLongOfflineThresholdChange = { radarLongOfflineThreshold = it },
        onRadarLongOfflineThresholdFinished = { prefs.radarLongOfflineThresholdMinutes = radarLongOfflineThreshold },
        radarLongOfflineCap = radarLongOfflineCap,
        onRadarLongOfflineCapChange = { radarLongOfflineCap = it },
        onRadarLongOfflineCapFinished = { prefs.radarLongOfflineCapSec = radarLongOfflineCap },
        // The warning needs a Bosch eBike, so a rider who said they have none
        // is not offered its switch (SettingsRadarNoRadarWarningTest).
        showNoRadarWarning = prefsSnap.eBikeOwnership != EBikeOwnership.NO,
        noRadarWarning = noRadarWarning,
        onNoRadarWarningChange = {
            noRadarWarning = it
            prefs.noRadarRideWarningEnabled = it
        },
        bannerPersistent = bannerPersistent,
        onBannerPersistentChange = {
            bannerPersistent = it
            prefs.reconnectBannerPersistent = it
        },
        radarLeftOnAlarm = radarLeftOnAlarm,
        onRadarLeftOnAlarmChange = {
            radarLeftOnAlarm = it
            prefs.radarLeftOnAlarmEnabled = it
        },
        walkAwayNotificationShows = walkAwayNotificationShows,
        onTurnOnNotificationsClick = { openWalkAwayNotificationSwitch(ctx) },
        walkAwayCanBypassDnd = walkAwayCanBypassDnd,
        onWalkAwayDndClick = { ctx.startActivity(walkAwayChannelSettingsIntent(ctx.packageName)) },
        onStopScanningClick = { showStopDialog = true },
    )

    if (showSidePicker) {
        OverlaySidePicker(
            onLeft = overlayOnLeft,
            onSelect = {
                overlayOnLeft = it
                prefs.overlayOnLeft = it
                showSidePicker = false
            },
            onDismiss = { showSidePicker = false },
        )
    }

    if (showStopDialog) {
        val cancelFocus = remember { FocusRequester() }
        // M3 AlertDialog doesn't auto-focus the dismiss button; force Cancel as default.
        LaunchedEffect(Unit) { cancelFocus.requestFocus() }
        SettledAlertDialog(
            onDismissRequest = { showStopDialog = false },
            title = { Text(stringResource(R.string.settings_radar_stop_dialog_title)) },
            text = {
                Text(stringResource(R.string.settings_radar_stop_dialog_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        prefs.serviceEnabled = false
                        // Clear any pending pause window so re-arm doesn't
                        // land back in a stale Paused state.
                        prefs.pausedUntilEpochMs = 0L
                        ctx.stopService(Intent(ctx, BikeRadarService::class.java))
                        showStopDialog = false
                    },
                ) { Text(stringResource(R.string.settings_radar_stop_scanning), color = br.danger) }
            },
            dismissButton = {
                TextButton(
                    onClick = { showStopDialog = false },
                    modifier = Modifier
                        .focusRequester(cancelFocus)
                        .focusable(),
                ) { Text(stringResource(R.string.settings_radar_cancel)) }
            },
        )
    }
}

private fun walkAwayChannel(ctx: Context): NotificationChannel? = ctx.getSystemService(NotificationManager::class.java)
    ?.getNotificationChannel(ServiceNotifications.WALKAWAY_CHANNEL_ID)

/** Android's page for the walk-away channel. */
internal fun walkAwayChannelSettingsIntent(packageName: String): Intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
    putExtra(Settings.EXTRA_CHANNEL_ID, ServiceNotifications.WALKAWAY_CHANNEL_ID)
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** Opens the page that can turn the alarm's notification back on: the app's
 *  while all its notifications are off, else the walk-away channel's
 *  (`SettingsWalkAwayNotificationsOffTest`). */
internal fun openWalkAwayNotificationSwitch(ctx: Context) = ctx.startActivity(
    if (Permissions.notificationsShown(ctx)) {
        walkAwayChannelSettingsIntent(ctx.packageName)
    } else {
        appNotificationSettingsIntent(ctx.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    },
)

/** Whether the walk-away channel, which both alarms post on, may show during
 *  Do Not Disturb. */
@Composable
internal fun rememberWalkAwayCanBypassDnd(): Boolean = rememberReadOnResume { walkAwayChannel(it)?.canBypassDnd() == true }

/** [Permissions.walkAwayNotificationShows], read again on every resume. */
@Composable
internal fun rememberWalkAwayNotificationShows(): Boolean = rememberReadOnResume { Permissions.walkAwayNotificationShows(it) }

/** [read] again on every resume, since the rider changes what it reads in
 *  system settings and comes back to the screen that sent them there. */
@Composable
private fun rememberReadOnResume(read: (Context) -> Boolean): Boolean {
    val ctx = LocalContext.current
    var value by remember { mutableStateOf(read(ctx)) }
    LifecycleResumeEffect(Unit) {
        value = read(ctx)
        onPauseOrDispose { }
    }
    return value
}

/** Under a walk-away alarm's switch while it is on, on this screen and on
 *  Settings → Dashcam: what its notification does during Do Not Disturb, or,
 *  while it cannot show, that the alarm is harder to stop
 *  (`SettingsWalkAwayNotificationsOffTest`). */
@Composable
internal fun WalkAwayNotificationRow(
    shows: Boolean,
    canBypassDnd: Boolean,
    dndTint: Color,
    onTurnOnClick: () -> Unit,
    onDndClick: () -> Unit,
) {
    if (shows) {
        SettingsRow(
            icon = Icons.Default.DoNotDisturbOn,
            iconTint = dndTint,
            title = stringResource(R.string.settings_walkaway_dnd_title),
            subtitle = if (canBypassDnd) {
                stringResource(R.string.settings_walkaway_dnd_allowed)
            } else {
                stringResource(R.string.settings_walkaway_dnd_tap)
            },
            onClick = onDndClick,
            isLast = true,
        )
    } else {
        SettingsRow(
            icon = Icons.Default.NotificationsOff,
            iconTint = LocalBrColors.current.caution,
            title = stringResource(R.string.settings_walkaway_notif_off_title),
            subtitle = stringResource(R.string.settings_walkaway_notif_off_sub),
            onClick = onTurnOnClick,
            isLast = true,
        )
    }
}

@Composable
private fun overlaySideLabel(onLeft: Boolean): String = stringResource(
    if (onLeft) R.string.settings_radar_overlay_side_left else R.string.settings_radar_overlay_side_right,
)

/** The screen-side picker, Left then Right; [onSelect] gets whether Left was chosen. */
@Composable
internal fun OverlaySidePicker(onLeft: Boolean, onSelect: (Boolean) -> Unit, onDismiss: () -> Unit) {
    RadioPickerDialog(
        title = stringResource(R.string.settings_radar_overlay_side_title),
        options = listOf(true, false),
        label = { overlaySideLabel(it) },
        current = onLeft,
        onSelect = onSelect,
        onDismiss = onDismiss,
    )
}

/**
 * Map the slider value (0.5..1.0 multiplier) to the 4-step user-facing
 * label. The slider is stepped at 4 stops so the float lands close to
 * one of these regardless of jitter.
 */
internal fun overlayDimLabel(context: Context, opacity: Float): String = when {
    opacity >= 0.95f -> context.getString(R.string.settings_radar_overlay_dim_off)
    opacity >= 0.78f -> context.getString(R.string.settings_radar_overlay_dim_light)
    opacity >= 0.6f -> context.getString(R.string.settings_radar_overlay_dim_medium)
    else -> context.getString(R.string.settings_radar_overlay_dim_strong)
}

/** The closing-speed ceiling's slider stops in m/s, slowest first, with no
 *  limit (null) as the last stop so further right always means more permissive. */
internal val closingCeilingStops: List<Int?> =
    (Prefs.CLOSING_CEILING_MIN..Prefs.CLOSING_CEILING_MAX step Prefs.CLOSING_CEILING_STEP).toList() + null

/** The stop nearest [ms], for a stored value that is not on the ladder. */
internal fun closingCeilingStopIndex(ms: Int?): Int = if (ms == null) {
    closingCeilingStops.lastIndex
} else {
    closingCeilingStops.indices.minBy { i -> closingCeilingStops[i]?.let { abs(it - ms) } ?: Int.MAX_VALUE }
}

/**
 * Stateless leaf - renders the scrolling Settings → Alerts
 * content from already-derived UI state. No `rememberSaveable`, no
 * `Prefs`. Visible to snapshot tests so the visual contract can be
 * locked without Prefs scaffolding. The body wires the saveable
 * slider/toggle state and the stop-scanning dialog.
 */
@Composable
internal fun SettingsRadarContent(
    navController: NavController,
    haConfigured: Boolean,
    serviceEnabled: Boolean,
    alertVol: Int,
    onAlertVolChange: (Int) -> Unit,
    onAlertVolFinished: () -> Unit,
    alertDist: Int,
    onAlertDistChange: (Int) -> Unit,
    onAlertDistFinished: () -> Unit,
    urgentMargin: Float,
    onUrgentMarginChange: (Float) -> Unit,
    onUrgentMarginFinished: () -> Unit,
    closingCeiling: Int?,
    onClosingCeilingChange: (Int?) -> Unit,
    onClosingCeilingFinished: () -> Unit,
    visualDist: Int,
    onVisualDistChange: (Int) -> Unit,
    onVisualDistFinished: () -> Unit,
    overlayOpacity: Float,
    onOverlayOpacityChange: (Float) -> Unit,
    onOverlayOpacityFinished: () -> Unit,
    overlayHeight: Int,
    onOverlayHeightChange: (Int) -> Unit,
    onOverlayHeightFinished: () -> Unit,
    fadeDistant: Boolean,
    onFadeDistantChange: (Boolean) -> Unit,
    overlayOnLeft: Boolean,
    onOverlaySideClick: () -> Unit,
    overlayNarrow: Boolean,
    onOverlayNarrowChange: (Boolean) -> Unit,
    adaptive: Boolean,
    onAdaptiveChange: (Boolean) -> Unit,
    urgentLowSpeed: Boolean,
    onUrgentLowSpeedChange: (Boolean) -> Unit,
    turnAware: Boolean,
    onTurnAwareChange: (Boolean) -> Unit,
    batteryThreshold: Int,
    onBatteryThresholdChange: (Int) -> Unit,
    onBatteryThresholdFinished: () -> Unit,
    batteryShowLabels: Boolean,
    onBatteryShowLabelsChange: (Boolean) -> Unit,
    closePassLogging: Boolean,
    onClosePassLoggingChange: (Boolean) -> Unit,
    closePassEmitMinX: Float,
    onClosePassEmitMinXChange: (Float) -> Unit,
    onClosePassEmitMinXFinished: () -> Unit,
    closePassRiderFloor: Int,
    onClosePassRiderFloorChange: (Int) -> Unit,
    onClosePassRiderFloorFinished: () -> Unit,
    closePassClosingFloor: Int,
    onClosePassClosingFloorChange: (Int) -> Unit,
    onClosePassClosingFloorFinished: () -> Unit,
    radarLongOfflineThreshold: Int,
    onRadarLongOfflineThresholdChange: (Int) -> Unit,
    onRadarLongOfflineThresholdFinished: () -> Unit,
    radarLongOfflineCap: Int,
    onRadarLongOfflineCapChange: (Int) -> Unit,
    onRadarLongOfflineCapFinished: () -> Unit,
    showNoRadarWarning: Boolean,
    noRadarWarning: Boolean,
    onNoRadarWarningChange: (Boolean) -> Unit,
    bannerPersistent: Boolean,
    onBannerPersistentChange: (Boolean) -> Unit,
    radarLeftOnAlarm: Boolean,
    onRadarLeftOnAlarmChange: (Boolean) -> Unit,
    walkAwayNotificationShows: Boolean = true,
    onTurnOnNotificationsClick: () -> Unit = {},
    walkAwayCanBypassDnd: Boolean,
    onWalkAwayDndClick: () -> Unit,
    onStopScanningClick: () -> Unit,
) {
    val br = LocalBrColors.current
    val ctx = LocalContext.current
    // Read through the configuration, not Locale.getDefault(): the decimal
    // separator differs by locale (1.5 m vs 1,5 m) and a composable that
    // reads the default directly does not recompose when it changes.
    val locale = LocalConfiguration.current.locales.get(0) ?: Locale.ROOT
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        ) {
            SettingsHeader(stringResource(R.string.settings_radar_header), onBack = { navController.popBackStack() })

            // Alerts group — sliders sit directly on the screen background
            // matching the JSX which puts them outside any card.
            SettingsSectionLabel(stringResource(R.string.settings_radar_section_alerts))
            AlertVolumeSliderRow(volume = alertVol, onChange = onAlertVolChange, onFinished = onAlertVolFinished)
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_alert_distance_title),
                valueDisplay = stringResource(R.string.settings_radar_meters_value, alertDist),
                helper = stringResource(R.string.settings_radar_alert_distance_helper),
                value = alertDist.toFloat(),
                valueRange = Prefs.MIN_ALERT_MAX_DISTANCE_M.toFloat()..Prefs.MAX_ALERT_MAX_DISTANCE_M.toFloat(),
                onValueChange = { onAlertDistChange(it.toInt()) },
                onValueChangeFinished = onAlertDistFinished,
            )
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_urgent_clearance_title),
                valueDisplay = stringResource(
                    R.string.settings_radar_meters_decimal_value,
                    String.format(locale, "%.1f", urgentMargin),
                ),
                helper = stringResource(R.string.settings_radar_urgent_clearance_helper),
                value = urgentMargin,
                valueRange = AlertDecider.MIN_PASS_CLEARANCE_M..AlertDecider.MAX_PASS_CLEARANCE_M,
                // Six stops at half-metre intervals; `steps` counts the
                // intermediate ones. Finer would imply a precision the pass
                // fit does not have.
                steps = 4,
                onValueChange = onUrgentMarginChange,
                onValueChangeFinished = onUrgentMarginFinished,
            )
            // Label and thumb both show the stop, so a stored value off the
            // ladder never reads as a speed the thumb is not on.
            val ceilingStop = closingCeilingStopIndex(closingCeiling)
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_closing_ceiling_title),
                valueDisplay = closingCeilingStops[ceilingStop]?.let {
                    stringResource(R.string.settings_radar_kmh_value, (it * 3.6).roundToInt())
                } ?: stringResource(R.string.settings_radar_closing_ceiling_none),
                helper = stringResource(R.string.settings_radar_closing_ceiling_helper),
                value = ceilingStop.toFloat(),
                valueRange = 0f..closingCeilingStops.lastIndex.toFloat(),
                steps = closingCeilingStops.size - 2,
                onValueChange = { onClosingCeilingChange(closingCeilingStops[it.roundToInt()]) },
                onValueChangeFinished = onClosingCeilingFinished,
            )
            SettingsRowGroup {
                SettingsToggleRow(
                    leadingIcon = Icons.Default.NotificationsActive,
                    leadingTint = br.danger,
                    title = stringResource(R.string.settings_radar_urgent_low_speed_title),
                    subtitle = stringResource(R.string.settings_radar_urgent_low_speed_subtitle),
                    checked = urgentLowSpeed,
                    onCheckedChange = onUrgentLowSpeedChange,
                )
                SettingsToggleRow(
                    leadingIcon = Icons.Default.TurnSlightRight,
                    leadingTint = br.brand,
                    title = stringResource(R.string.settings_radar_turn_title),
                    subtitle = stringResource(R.string.settings_radar_turn_subtitle),
                    checked = turnAware,
                    onCheckedChange = onTurnAwareChange,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            SettingsRowGroup {
                SettingsRow(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    iconTint = br.brand,
                    title = stringResource(R.string.alert_sounds_title),
                    subtitle = stringResource(R.string.alert_sounds_row_subtitle),
                    onClick = { navController.navigate("settings/alert-sounds") },
                    isLast = true,
                )
            }
            SettingsSectionLabel(stringResource(R.string.settings_radar_section_overlay))
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_visual_distance_title),
                valueDisplay = stringResource(R.string.settings_radar_meters_value, visualDist),
                helper = stringResource(R.string.settings_radar_visual_distance_helper),
                value = visualDist.toFloat(),
                valueRange = 10f..80f,
                onValueChange = { onVisualDistChange(it.toInt()) },
                onValueChangeFinished = onVisualDistFinished,
            )
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_overlay_dimmer_title),
                valueDisplay = overlayDimLabel(ctx, overlayOpacity),
                helper = stringResource(R.string.settings_radar_overlay_dimmer_helper),
                value = overlayOpacity,
                valueRange = 0.5f..1.0f,
                steps = 2,
                onValueChange = onOverlayOpacityChange,
                onValueChangeFinished = onOverlayOpacityFinished,
            )
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_overlay_height_title),
                valueDisplay = stringResource(R.string.settings_radar_percent_value, overlayHeight),
                helper = stringResource(R.string.settings_radar_overlay_height_helper),
                value = overlayHeight.toFloat(),
                valueRange = Prefs.MIN_OVERLAY_HEIGHT_PERCENT.toFloat()..Prefs.MAX_OVERLAY_HEIGHT_PERCENT.toFloat(),
                // 1% stops; `steps` counts the intermediate ones.
                steps = Prefs.MAX_OVERLAY_HEIGHT_PERCENT - Prefs.MIN_OVERLAY_HEIGHT_PERCENT - 1,
                onValueChange = { onOverlayHeightChange(it.roundToInt()) },
                onValueChangeFinished = onOverlayHeightFinished,
            )
            SettingsRowGroup {
                SettingsToggleRow(
                    leadingIcon = Icons.Default.Opacity,
                    leadingTint = br.brand,
                    title = stringResource(R.string.settings_radar_overlay_fade_title),
                    subtitle = stringResource(R.string.settings_radar_overlay_fade_subtitle),
                    checked = fadeDistant,
                    onCheckedChange = onFadeDistantChange,
                    isLast = false,
                )
                SettingsRow(
                    icon = Icons.Default.SwapHoriz,
                    iconTint = br.brand,
                    title = stringResource(R.string.settings_radar_overlay_side_title),
                    subtitle = overlaySideLabel(overlayOnLeft),
                    onClick = onOverlaySideClick,
                    chevron = false,
                    onClickLabel = stringResource(R.string.a11y_action_change),
                )
                SettingsToggleRow(
                    leadingIcon = Icons.Default.WidthNormal,
                    leadingTint = br.brand,
                    title = stringResource(R.string.settings_radar_overlay_narrow_title),
                    subtitle = stringResource(R.string.settings_radar_overlay_narrow_subtitle),
                    checked = overlayNarrow,
                    onCheckedChange = onOverlayNarrowChange,
                )
            }

            SettingsSectionLabel(stringResource(R.string.settings_radar_section_adaptive))
            SettingsRowGroup {
                SettingsToggleRow(
                    leadingIcon = Icons.Default.Speed,
                    leadingTint = br.brand,
                    title = stringResource(R.string.settings_radar_adaptive_title),
                    subtitle = stringResource(R.string.settings_radar_adaptive_subtitle),
                    checked = adaptive,
                    onCheckedChange = onAdaptiveChange,
                )
            }

            SettingsSectionLabel(stringResource(R.string.settings_radar_section_walkaway))
            SettingsRowGroup {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_radar_left_on_title),
                    subtitle = stringResource(R.string.settings_radar_left_on_subtitle),
                    checked = radarLeftOnAlarm,
                    onCheckedChange = onRadarLeftOnAlarmChange,
                    isLast = !radarLeftOnAlarm,
                )
                if (radarLeftOnAlarm) {
                    WalkAwayNotificationRow(
                        shows = walkAwayNotificationShows,
                        canBypassDnd = walkAwayCanBypassDnd,
                        dndTint = br.brand,
                        onTurnOnClick = onTurnOnNotificationsClick,
                        onDndClick = onWalkAwayDndClick,
                    )
                }
            }

            SettingsSectionLabel(stringResource(R.string.settings_radar_section_connection))
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_idle_after_title),
                valueDisplay = stringResource(R.string.settings_radar_minutes_value, radarLongOfflineThreshold),
                helper = stringResource(R.string.settings_radar_idle_after_helper),
                value = radarLongOfflineThreshold.toFloat(),
                valueRange = 5f..120f,
                onValueChange = { onRadarLongOfflineThresholdChange(it.toInt()) },
                onValueChangeFinished = onRadarLongOfflineThresholdFinished,
            )
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_idle_interval_title),
                valueDisplay = stringResource(R.string.settings_radar_seconds_value, radarLongOfflineCap),
                helper = stringResource(R.string.settings_radar_idle_interval_helper),
                value = radarLongOfflineCap.toFloat(),
                valueRange = 5f..120f,
                onValueChange = { onRadarLongOfflineCapChange(it.toInt()) },
                onValueChangeFinished = onRadarLongOfflineCapFinished,
            )
            SettingsRowGroup {
                if (showNoRadarWarning) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_radar_no_radar_warning_title),
                        // Follows the interval slider above, which lengthens the grace.
                        subtitle = stringResource(
                            R.string.settings_radar_no_radar_warning_subtitle,
                            RadarLinkCoordinator.noRadarGraceSec(radarLongOfflineCap),
                        ),
                        checked = noRadarWarning,
                        onCheckedChange = onNoRadarWarningChange,
                    )
                }
                SettingsToggleRow(
                    title = stringResource(R.string.settings_radar_banner_persistent_title),
                    subtitle = stringResource(R.string.settings_radar_banner_persistent_subtitle),
                    checked = bannerPersistent,
                    onCheckedChange = onBannerPersistentChange,
                )
            }

            SettingsSectionLabel(stringResource(R.string.settings_radar_section_battery))
            NestedCard {
                SettingsSliderRow(
                    title = stringResource(R.string.settings_radar_low_battery_title),
                    valueDisplay = stringResource(R.string.settings_radar_percent_value, batteryThreshold),
                    helper = stringResource(R.string.settings_radar_low_battery_helper),
                    value = batteryThreshold.toFloat(),
                    valueRange = 10f..50f,
                    onValueChange = { onBatteryThresholdChange(it.toInt()) },
                    onValueChangeFinished = onBatteryThresholdFinished,
                    paddingHorizontal = 0.dp,
                    paddingBottom = 0.dp,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            SettingsRowGroup {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_radar_show_labels_title),
                    subtitle = stringResource(
                        R.string.settings_radar_show_labels_subtitle,
                        stringResource(R.string.overlay_battery_letter_radar),
                        stringResource(R.string.overlay_battery_letter_dashcam),
                    ),
                    checked = batteryShowLabels,
                    onCheckedChange = onBatteryShowLabelsChange,
                )
            }

            SettingsSectionLabel(stringResource(R.string.settings_radar_section_close_pass))
            SettingsRowGroup {
                SettingsToggleRow(
                    leadingIcon = Icons.Default.Sensors,
                    leadingTint = br.safe,
                    title = stringResource(R.string.settings_radar_close_pass_title),
                    subtitle = if (haConfigured) {
                        stringResource(R.string.settings_radar_close_pass_subtitle_ha)
                    } else {
                        stringResource(R.string.settings_radar_close_pass_subtitle)
                    },
                    checked = closePassLogging,
                    onCheckedChange = onClosePassLoggingChange,
                )
            }

            if (closePassLogging) {
                Spacer(modifier = Modifier.height(8.dp))
                NestedCard {
                    Column {
                        SettingsSliderRow(
                            title = stringResource(R.string.settings_radar_lateral_clearance_title),
                            valueDisplay = stringResource(
                                R.string.settings_radar_meters_decimal_value,
                                String.format(locale, "%.1f", closePassEmitMinX),
                            ),
                            helper = stringResource(R.string.settings_radar_lateral_clearance_helper),
                            value = closePassEmitMinX,
                            valueRange = 0.5f..2.0f,
                            steps = 14,
                            onValueChange = onClosePassEmitMinXChange,
                            onValueChangeFinished = onClosePassEmitMinXFinished,
                            paddingHorizontal = 0.dp,
                            paddingBottom = 14.dp,
                        )
                        SettingsSliderRow(
                            title = stringResource(R.string.settings_radar_min_rider_speed_title),
                            valueDisplay = stringResource(R.string.settings_radar_kmh_value, closePassRiderFloor),
                            helper = stringResource(R.string.settings_radar_min_rider_speed_helper),
                            value = closePassRiderFloor.toFloat(),
                            valueRange = 5f..30f,
                            steps = 4,
                            onValueChange = { onClosePassRiderFloorChange(it.toInt()) },
                            onValueChangeFinished = onClosePassRiderFloorFinished,
                            paddingHorizontal = 0.dp,
                            paddingBottom = 14.dp,
                        )
                        SettingsSliderRow(
                            title = stringResource(R.string.settings_radar_min_closing_speed_title),
                            valueDisplay = stringResource(R.string.settings_radar_ms_value, closePassClosingFloor),
                            helper = stringResource(
                                R.string.settings_radar_min_closing_speed_helper,
                                (closePassClosingFloor * 3.6).roundToInt(),
                            ),
                            value = closePassClosingFloor.toFloat(),
                            valueRange = 3f..15f,
                            steps = 11,
                            onValueChange = { onClosePassClosingFloorChange(it.toInt()) },
                            onValueChangeFinished = onClosePassClosingFloorFinished,
                            paddingHorizontal = 0.dp,
                            paddingBottom = 0.dp,
                        )
                    }
                }
            }

            // Indefinite kill-switch (survives reboot). Pause is the time-bounded variant.
            SettingsSectionLabel(stringResource(R.string.settings_radar_section_danger))
            SettingsRowGroup {
                if (serviceEnabled) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        BrOutlinedButton(
                            label = stringResource(R.string.settings_radar_stop_scanning),
                            tone = br.danger,
                            leadingIcon = Icons.Default.PowerSettingsNew,
                            onClick = onStopScanningClick,
                        )
                        Text(
                            text = stringResource(R.string.settings_radar_stop_scanning_helper),
                            color = br.fgDim,
                            fontSize = 12.sp,
                        )
                    }
                } else {
                    Box(modifier = Modifier.semantics(mergeDescendants = true) { }) {
                        SettingsRow(
                            icon = Icons.Default.PowerOff,
                            iconTint = br.fgMuted,
                            title = stringResource(R.string.settings_radar_scanning_stopped_title),
                            subtitle = stringResource(R.string.settings_radar_scanning_stopped_subtitle),
                            onClick = {},
                            clickable = false,
                            chevron = false,
                            isLast = true,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
