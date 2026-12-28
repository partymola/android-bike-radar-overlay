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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Straighten
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun SettingsClosePass(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsClosePassBody(navController, prefs)
    }
}

@Composable
internal fun SettingsClosePassBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    val creds = remember { HaCredentials(ctx) }
    val haConfigured = creds.baseUrl.isNotBlank() && creds.token.isNotBlank()
    var closePassLogging by rememberSaveable { mutableStateOf(prefs.closePassLoggingEnabled) }
    var closePassEmitMinX by rememberSaveable { mutableFloatStateOf(prefs.closePassEmitMinRangeXM) }
    var closePassRiderFloor by rememberSaveable { mutableIntStateOf(prefs.closePassRiderSpeedFloorKmh) }
    var closePassClosingFloor by rememberSaveable { mutableIntStateOf(prefs.closePassClosingSpeedFloorMs) }
    val radarState by RadarStateBus.state.collectAsState()
    // Read again on the tick, so Bluetooth coming back on counts.
    val tickNowMs = rememberStatusClock()
    val (paired, listReadable) = remember(tickNowMs) { readPairedList(ctx) }

    SettingsClosePassContent(
        onBack = { navController.popBackStack() },
        haConfigured = haConfigured,
        distanceOnly = RadarSelection.reportsDistanceOnly(radarState.source, prefs.rangeOnlyRadarMac, prefs.radarMac, paired, listReadable),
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
    )
}

/** Stateless leaf of Settings → Close passes, so snapshot tests can render it without `Prefs`. */
@Composable
internal fun SettingsClosePassContent(
    onBack: () -> Unit,
    haConfigured: Boolean,
    distanceOnly: Boolean,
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
) {
    val br = LocalBrColors.current
    // Through the configuration, so the decimal separator follows the
    // screen's language.
    val locale = LocalConfiguration.current.locales.get(0) ?: Locale.ROOT
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsHeader(stringResource(R.string.settings_home_close_pass_title), onBack = onBack)

            if (distanceOnly) {
                Text(
                    text = stringResource(R.string.main_close_passes_range_only_hint),
                    color = br.caution,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
                )
            }

            SettingsRowGroup {
                SettingsToggleRow(
                    leadingIcon = Icons.Default.Straighten,
                    leadingTint = br.brand,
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

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
