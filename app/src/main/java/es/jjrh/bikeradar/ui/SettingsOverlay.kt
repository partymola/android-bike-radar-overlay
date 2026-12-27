// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.Context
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
import androidx.compose.material.icons.filled.Opacity
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.WidthNormal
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.Prefs
import kotlin.math.roundToInt

@Composable
fun SettingsOverlay(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsOverlayBody(navController, prefs)
    }
}

@Composable
internal fun SettingsOverlayBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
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
    var bannerPersistent by rememberSaveable { mutableStateOf(prefs.reconnectBannerPersistent) }
    var batteryThreshold by rememberSaveable { mutableIntStateOf(prefs.batteryLowThresholdPct) }
    var batteryShowLabels by rememberSaveable { mutableStateOf(prefs.batteryShowLabels) }

    SettingsOverlayContent(
        onBack = { navController.popBackStack() },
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
            ?: !RadarSelection.reportsDistanceOnly(radarState.source, prefs.rangeOnlyRadarMac, prefs.radarMac, paired),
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
        bannerPersistent = bannerPersistent,
        onBannerPersistentChange = {
            bannerPersistent = it
            prefs.reconnectBannerPersistent = it
        },
        batteryThreshold = batteryThreshold,
        onBatteryThresholdChange = { batteryThreshold = it },
        onBatteryThresholdFinished = { prefs.batteryLowThresholdPct = batteryThreshold },
        batteryShowLabels = batteryShowLabels,
        onBatteryShowLabelsChange = {
            batteryShowLabels = it
            prefs.batteryShowLabels = it
        },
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

/** Stateless leaf of Settings → Overlay, so snapshot tests can render it without `Prefs`. */
@Composable
internal fun SettingsOverlayContent(
    onBack: () -> Unit,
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
    bannerPersistent: Boolean,
    onBannerPersistentChange: (Boolean) -> Unit,
    batteryThreshold: Int,
    onBatteryThresholdChange: (Int) -> Unit,
    onBatteryThresholdFinished: () -> Unit,
    batteryShowLabels: Boolean,
    onBatteryShowLabelsChange: (Boolean) -> Unit,
) {
    val br = LocalBrColors.current
    val ctx = LocalContext.current
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsHeader(stringResource(R.string.settings_home_overlay_title), onBack = onBack)

            SettingsSliderRow(
                title = stringResource(R.string.settings_radar_visual_distance_title),
                valueDisplay = stringResource(R.string.settings_radar_meters_value, visualDist),
                helper = stringResource(R.string.settings_radar_visual_distance_helper),
                value = visualDist.toFloat(),
                valueRange = 10f..80f,
                steps = unitSteps(10f..80f),
                onValueChange = { onVisualDistChange(it.roundToInt()) },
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
                    isLast = false,
                )
                SettingsToggleRow(
                    leadingIcon = Icons.Default.Speed,
                    leadingTint = br.brand,
                    title = stringResource(R.string.settings_radar_adaptive_title),
                    subtitle = stringResource(R.string.settings_radar_adaptive_subtitle),
                    checked = adaptive,
                    onCheckedChange = onAdaptiveChange,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            SettingsRowGroup {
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
                    steps = unitSteps(10f..50f),
                    onValueChange = { onBatteryThresholdChange(it.roundToInt()) },
                    onValueChangeFinished = onBatteryThresholdFinished,
                    paddingHorizontal = 0.dp,
                    paddingBottom = 0.dp,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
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

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
