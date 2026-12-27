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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.Prefs
import kotlin.math.roundToInt

@Composable
fun SettingsAdvanced(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsAdvancedBody(navController, prefs)
    }
}

@Composable
internal fun SettingsAdvancedBody(navController: NavController, prefs: Prefs) {
    var rideEndAfter by rememberSaveable { mutableIntStateOf(prefs.rideEndAfterMinutes) }
    var radarLongOfflineThreshold by rememberSaveable { mutableIntStateOf(prefs.radarLongOfflineThresholdMinutes) }
    var radarLongOfflineCap by rememberSaveable { mutableIntStateOf(prefs.radarLongOfflineCapSec) }

    SettingsAdvancedContent(
        onBack = { navController.popBackStack() },
        rideEndAfter = rideEndAfter,
        onRideEndAfterChange = { rideEndAfter = it },
        onRideEndAfterFinished = { prefs.rideEndAfterMinutes = rideEndAfter },
        radarLongOfflineThreshold = radarLongOfflineThreshold,
        onRadarLongOfflineThresholdChange = { radarLongOfflineThreshold = it },
        onRadarLongOfflineThresholdFinished = { prefs.radarLongOfflineThresholdMinutes = radarLongOfflineThreshold },
        radarLongOfflineCap = radarLongOfflineCap,
        onRadarLongOfflineCapChange = { radarLongOfflineCap = it },
        onRadarLongOfflineCapFinished = { prefs.radarLongOfflineCapSec = radarLongOfflineCap },
    )
}

/** Stateless leaf of Settings → Advanced, so snapshot tests can render it without `Prefs`. */
@Composable
internal fun SettingsAdvancedContent(
    onBack: () -> Unit,
    rideEndAfter: Int,
    onRideEndAfterChange: (Int) -> Unit,
    onRideEndAfterFinished: () -> Unit,
    radarLongOfflineThreshold: Int,
    onRadarLongOfflineThresholdChange: (Int) -> Unit,
    onRadarLongOfflineThresholdFinished: () -> Unit,
    radarLongOfflineCap: Int,
    onRadarLongOfflineCapChange: (Int) -> Unit,
    onRadarLongOfflineCapFinished: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsHeader(stringResource(R.string.settings_home_advanced_title), onBack = onBack)

            // The track holds the index, so the uneven minutes sit evenly.
            val stops = Prefs.RIDE_END_AFTER_CHOICES_MIN
            SettingsSliderRow(
                title = stringResource(R.string.settings_advanced_ride_end_title),
                valueDisplay = stringResource(R.string.settings_radar_minutes_value, rideEndAfter),
                helper = stringResource(R.string.settings_advanced_ride_end_helper),
                value = stops.indexOf(rideEndAfter).toFloat(),
                valueRange = 0f..stops.lastIndex.toFloat(),
                steps = stops.size - 2,
                onValueChange = { onRideEndAfterChange(stops[it.roundToInt()]) },
                onValueChangeFinished = onRideEndAfterFinished,
            )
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

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
