// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.SensorsOff
import androidx.compose.material.icons.filled.TurnSlightRight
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import es.jjrh.bikeradar.AlertDecider
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarLinkCoordinator
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.EBikeOwnership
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
    // Slider/toggle UI state is saveable so an in-progress drag survives
    // Activity recreate (rotation, system trim). Each onValueChangeFinished
    // commits to Prefs, which is the durable backing store.
    var alertVol by rememberSaveable { mutableIntStateOf(prefs.alertVolume) }
    var alertDist by rememberSaveable { mutableIntStateOf(prefs.alertMaxDistanceM) }
    var urgentMargin by rememberSaveable { mutableFloatStateOf(prefs.urgentPassClearanceM) }
    var closingCeiling by rememberSaveable { mutableStateOf(prefs.closingSpeedCeilingMs) }
    var urgentLowSpeed by rememberSaveable { mutableStateOf(prefs.urgentLowSpeedEnabled) }
    var turnAware by rememberSaveable { mutableStateOf(prefs.turnAwareAlertsEnabled) }
    var noRadarWarning by rememberSaveable { mutableStateOf(prefs.noRadarRideWarningEnabled) }
    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    // The volume step, reached from this screen's Alert sounds row, writes the
    // same pref, and this entry's saved slider value outlives the trip there.
    LaunchedEffect(prefsSnap.alertVolume) { alertVol = prefsSnap.alertVolume }
    val ctx = LocalContext.current
    val radarState by RadarStateBus.state.collectAsState()
    // Read again on the tick, so Bluetooth coming back on counts.
    val tickNowMs = rememberStatusClock()
    val (paired, listReadable) = remember(tickNowMs) { readPairedList(ctx) }

    SettingsRadarContent(
        navController = navController,
        distanceOnly = RadarSelection.reportsDistanceOnly(radarState.source, prefs.rangeOnlyRadarMac, prefs.radarMac, paired, listReadable),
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
        radarLongOfflineCap = prefsSnap.radarLongOfflineCapSec,
        // The warning needs a Bosch eBike, so a rider who said they have none
        // is not offered its switch (SettingsRadarNoRadarWarningTest).
        showNoRadarWarning = prefsSnap.eBikeOwnership != EBikeOwnership.NO,
        noRadarWarning = noRadarWarning,
        onNoRadarWarningChange = {
            noRadarWarning = it
            prefs.noRadarRideWarningEnabled = it
        },
    )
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
 * slider/toggle state.
 */
@Composable
internal fun SettingsRadarContent(
    navController: NavController,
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
    urgentLowSpeed: Boolean,
    onUrgentLowSpeedChange: (Boolean) -> Unit,
    turnAware: Boolean,
    onTurnAwareChange: (Boolean) -> Unit,
    radarLongOfflineCap: Int,
    showNoRadarWarning: Boolean,
    noRadarWarning: Boolean,
    onNoRadarWarningChange: (Boolean) -> Unit,
    /** [RadarSelection.reportsDistanceOnly]: such a radar gives no
     *  closing speed, so the three controls that work on it change no cue and
     *  say so (`RadarV1ReplayTest.theThreeUrgentControlsOnAlertsChangeNoCue`),
     *  and the corner switch names the all-clear alone
     *  (`turningHoldsTheAllClearAndNoBeepForACarFirstSeenClose`). */
    distanceOnly: Boolean = false,
) {
    val br = LocalBrColors.current
    val noEffect = if (distanceOnly) stringResource(R.string.settings_radardev_position_no_effect) else null
    // Read through the configuration, not Locale.getDefault(): the decimal
    // separator differs by locale (1.5 m vs 1,5 m) and a composable that
    // reads the default directly does not recompose when it changes.
    val locale = LocalConfiguration.current.locales.get(0) ?: Locale.ROOT
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        ) {
            SettingsHeader(stringResource(R.string.settings_radar_header), onBack = { navController.popBackStack() })

            // Sliders sit directly on the screen background, matching the JSX
            // which puts them outside any card.
            AlertVolumeSliderRow(volume = alertVol, onChange = onAlertVolChange, onFinished = onAlertVolFinished)
            val distanceRange = Prefs.MIN_ALERT_MAX_DISTANCE_M.toFloat()..Prefs.MAX_ALERT_MAX_DISTANCE_M.toFloat()
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_alert_distance_title),
                valueDisplay = stringResource(R.string.settings_radar_meters_value, alertDist),
                helper = stringResource(R.string.settings_radar_alert_distance_helper),
                value = alertDist.toFloat(),
                valueRange = distanceRange,
                steps = unitSteps(distanceRange),
                onValueChange = { onAlertDistChange(it.roundToInt()) },
                onValueChangeFinished = onAlertDistFinished,
            )
            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_urgent_clearance_title),
                valueDisplay = stringResource(
                    R.string.settings_radar_meters_decimal_value,
                    String.format(locale, "%.1f", urgentMargin),
                ),
                helper = noEffect ?: stringResource(R.string.settings_radar_urgent_clearance_helper),
                withoutEffect = distanceOnly,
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
                helper = noEffect ?: stringResource(R.string.settings_radar_closing_ceiling_helper),
                withoutEffect = distanceOnly,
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
                    subtitle = noEffect ?: stringResource(R.string.settings_radar_urgent_low_speed_subtitle),
                    checked = urgentLowSpeed,
                    onCheckedChange = onUrgentLowSpeedChange,
                    isLast = false,
                )
                SettingsToggleRow(
                    leadingIcon = Icons.Default.TurnSlightRight,
                    leadingTint = br.brand,
                    title = stringResource(R.string.settings_radar_turn_title),
                    subtitle = stringResource(
                        if (distanceOnly) {
                            R.string.settings_radar_turn_subtitle_distance_only
                        } else {
                            R.string.settings_radar_turn_subtitle
                        },
                    ),
                    checked = turnAware,
                    onCheckedChange = onTurnAwareChange,
                    isLast = !showNoRadarWarning,
                )
                if (showNoRadarWarning) {
                    SettingsToggleRow(
                        leadingIcon = Icons.Default.SensorsOff,
                        leadingTint = br.caution,
                        title = stringResource(R.string.settings_radar_no_radar_warning_title),
                        // Follows the interval on Settings → Advanced, which lengthens the grace.
                        subtitle = stringResource(
                            R.string.settings_radar_no_radar_warning_subtitle,
                            RadarLinkCoordinator.noRadarGraceSec(radarLongOfflineCap),
                        ),
                        checked = noRadarWarning,
                        onCheckedChange = onNoRadarWarningChange,
                    )
                }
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

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
