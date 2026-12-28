// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.Context
import android.content.Intent
import android.hardware.input.InputManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.NavController
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.OverlayGeometry
import es.jjrh.bikeradar.OverlayLook
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.ReconnectBanner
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
    // Until the rider chooses, the pair shows what the overlay will do on their
    // radar: the same "distance only" answer the radar screen gives.
    val radarState by RadarStateBus.state.collectAsState()
    // Read again on the tick, so Bluetooth coming back on counts.
    val tickNowMs = rememberStatusClock()
    val (paired, listReadable) = remember(tickNowMs) { readPairedList(ctx) }
    val rangeOnly = RadarSelection.reportsDistanceOnly(radarState.source, prefs.rangeOnlyRadarMac, prefs.radarMac, paired, listReadable)
    var adaptive by rememberSaveable { mutableStateOf(prefs.adaptiveAlertsEnabled) }
    var bannerPersistent by rememberSaveable { mutableStateOf(prefs.reconnectBannerPersistent) }
    var batteryThreshold by rememberSaveable { mutableIntStateOf(prefs.batteryLowThresholdPct) }
    var batteryShowLabels by rememberSaveable { mutableStateOf(prefs.batteryShowLabels) }
    val fadeDistant = fadeChoice ?: !rangeOnly

    // The demo is never up while a radar streams, and once one has, it stays
    // off for this visit. Collected rather than read off the state above, so a
    // radar that comes and goes while the page is hidden counts too
    // (`aRadarThatCameAndWentWhileThePageWasHiddenStillLeavesItOff`).
    val radarConnected = radarState.source != DataSource.NONE
    var demoChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        RadarStateBus.state.collect { if (it.source != DataSource.NONE) demoChoice = false }
    }
    val bannerUp by ReconnectBanner.up.collectAsState()
    var canDraw by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    LifecycleResumeEffect(Unit) {
        canDraw = Settings.canDrawOverlays(ctx)
        onPauseOrDispose {}
    }
    var markShown by rememberSaveable { mutableStateOf(false) }
    val alertMaxM = remember { prefs.alertMaxDistanceM }
    val predictedPaths = remember { prefs.precogEnabled }
    // Without a dashcam in use the strip never draws its letter.
    val dashcamUsed = remember { prefs.activeDashcamMac != null }
    // The most opaque Android lets the ride's window be.
    val windowOpacity = remember { ctx.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch }

    SettingsOverlayContent(
        onBack = { navController.popBackStack() },
        demoChoice = demoChoice,
        onDemoChange = { demoChoice = it },
        radarConnected = radarConnected,
        // Without the permission Android hides the banner's window, up or not
        // (`aBannerAndroidHidKeepsNeitherItsRoomNorTheExamplesPlace`).
        bannerUp = bannerUp && canDraw,
        canDrawOverlays = canDraw,
        onAllowOverlay = {
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")),
            )
        },
        alertMaxM = alertMaxM,
        predictedPaths = predictedPaths,
        windowOpacity = windowOpacity,
        markShown = markShown,
        dashcamUsed = dashcamUsed,
        visualDist = visualDist,
        onVisualDistChange = { visualDist = it },
        onVisualDistFinished = { prefs.visualMaxDistanceM = visualDist },
        overlayOpacity = overlayOpacity,
        onOverlayOpacityChange = { overlayOpacity = it },
        onOverlayOpacityFinished = { prefs.overlayOpacity = overlayOpacity },
        overlayHeight = overlayHeight,
        onOverlayHeightChange = { overlayHeight = it },
        onOverlayHeightFinished = { prefs.overlayHeightPercent = overlayHeight },
        // Each pair stores only a change, so a setting never touched stays unset
        // (`aTapOnTheCardAlreadyChosenStoresNothing`).
        fadeDistant = fadeDistant,
        onFadeDistantChange = {
            if (it != fadeDistant) {
                fadeChoice = it
                prefs.overlayFadeDistant = it
            }
        },
        overlayOnLeft = overlayOnLeft,
        onOverlayOnLeftChange = {
            if (it != overlayOnLeft) {
                overlayOnLeft = it
                prefs.overlayOnLeft = it
            }
        },
        overlayNarrow = overlayNarrow,
        onOverlayNarrowChange = {
            if (it != overlayNarrow) {
                overlayNarrow = it
                prefs.overlayNarrow = it
            }
        },
        rangeOnly = rangeOnly,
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
            markShown = true
            if (it != batteryShowLabels) {
                batteryShowLabels = it
                prefs.batteryShowLabels = it
            }
        },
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
    onOverlayOnLeftChange: (Boolean) -> Unit,
    overlayNarrow: Boolean,
    onOverlayNarrowChange: (Boolean) -> Unit,
    rangeOnly: Boolean,
    adaptive: Boolean,
    onAdaptiveChange: (Boolean) -> Unit,
    bannerPersistent: Boolean,
    onBannerPersistentChange: (Boolean) -> Unit,
    batteryThreshold: Int,
    onBatteryThresholdChange: (Int) -> Unit,
    onBatteryThresholdFinished: () -> Unit,
    batteryShowLabels: Boolean,
    onBatteryShowLabelsChange: (Boolean) -> Unit,
    /** The rider's tap on the demo's switch, or null while untouched. */
    demoChoice: Boolean?,
    onDemoChange: (Boolean) -> Unit,
    radarConnected: Boolean,
    bannerUp: Boolean,
    canDrawOverlays: Boolean,
    onAllowOverlay: () -> Unit,
    alertMaxM: Int,
    predictedPaths: Boolean,
    windowOpacity: Float,
    markShown: Boolean,
    /** The example's time, so that pictures are steady; null for its clock. */
    demoMs: (() -> Long)? = null,
    /** Whether a dashcam is in use, for the low-battery helpers
     *  (`SettingsMovedControlsTest`). */
    dashcamUsed: Boolean = true,
) {
    val br = LocalBrColors.current
    BoxWithConstraints(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        val density = LocalDensity.current
        val direction = LocalLayoutDirection.current
        val stripWidth = overlayStripWidth(overlayOnLeft, overlayNarrow, rangeOnly)
        // The ride's window keeps off a cutout at its side, which the system
        // bars' padding does not cover.
        val cutout = WindowInsets.displayCutout
        val bars = WindowInsets.systemBars
        val beyondBarsPx = if (overlayOnLeft) {
            cutout.getLeft(density, direction) - bars.getLeft(density, direction)
        } else {
            cutout.getRight(density, direction) - bars.getRight(density, direction)
        }
        val beyondBars = with(density) { beyondBarsPx.coerceAtLeast(0).toDp() }
        // Whether what is left beside the strip is wide enough to read, at the
        // rider's text size.
        val fits = (maxWidth - stripWidth - beyondBars).value / density.fontScale >= MIN_READABLE_WIDTH_DP
        val startsOn = rememberSaveable { fits }
        val demoOn = demoChoice ?: startsOn
        // Never beside a radar's strip or its banner.
        val demoShown = demoOn && !radarConnected && !bannerUp
        // The page keeps clear of the windows a ride draws over it, as of the
        // example (`SettingsOverlayRoomTest`).
        val bannerWidth = with(density) { OverlayGeometry.banner(overlayOnLeft).widthPx(density.density).toDp() }
        val room = when {
            bannerUp -> bannerWidth + beyondBars
            demoShown || (radarConnected && canDrawOverlays && fits) -> stripWidth + beyondBars
            else -> 0.dp
        }

        if (demoShown) {
            OverlayDemoStrip(
                look = OverlayLook(
                    visualMaxM = visualDist,
                    alertMaxM = alertMaxM,
                    heightPercent = overlayHeight,
                    fadeChoice = fadeDistant,
                    adaptiveColours = adaptive,
                    predictedPaths = predictedPaths,
                    opacity = overlayOpacity * windowOpacity,
                ),
                rangeOnly = rangeOnly,
                mark = if (markShown) batteryShowLabels else null,
                demoMs = demoMs,
                width = stripWidth,
                // Absolute: the setting names a physical edge.
                modifier = Modifier
                    .align(if (overlayOnLeft) AbsoluteAlignment.TopLeft else AbsoluteAlignment.TopRight)
                    .absolutePadding(
                        left = if (overlayOnLeft) beyondBars else 0.dp,
                        right = if (overlayOnLeft) 0.dp else beyondBars,
                    ),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .absolutePadding(left = if (overlayOnLeft) room else 0.dp, right = if (overlayOnLeft) 0.dp else room),
        ) {
            // Outside the scrolling part, so the pill naming the example stays
            // in view (`thePillStaysInViewAsThePageScrolls`).
            SettingsHeader(
                stringResource(R.string.settings_home_overlay_title),
                onBack = onBack,
                trailing = { OverlayDemoPill(demoOn, onDemoChange, shown = !radarConnected && !bannerUp) },
            )
            Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (!canDrawOverlays) OverlayPermissionCard(onAllowOverlay)
                SettingsOverlayControls(
                    visualDist = visualDist,
                    onVisualDistChange = onVisualDistChange,
                    onVisualDistFinished = onVisualDistFinished,
                    overlayOpacity = overlayOpacity,
                    onOverlayOpacityChange = onOverlayOpacityChange,
                    onOverlayOpacityFinished = onOverlayOpacityFinished,
                    overlayHeight = overlayHeight,
                    onOverlayHeightChange = onOverlayHeightChange,
                    onOverlayHeightFinished = onOverlayHeightFinished,
                    fadeDistant = fadeDistant,
                    onFadeDistantChange = onFadeDistantChange,
                    overlayOnLeft = overlayOnLeft,
                    onOverlayOnLeftChange = onOverlayOnLeftChange,
                    overlayNarrow = overlayNarrow,
                    onOverlayNarrowChange = onOverlayNarrowChange,
                    rangeOnly = rangeOnly,
                    adaptive = adaptive,
                    onAdaptiveChange = onAdaptiveChange,
                    bannerPersistent = bannerPersistent,
                    onBannerPersistentChange = onBannerPersistentChange,
                    batteryThreshold = batteryThreshold,
                    onBatteryThresholdChange = onBatteryThresholdChange,
                    onBatteryThresholdFinished = onBatteryThresholdFinished,
                    batteryShowLabels = batteryShowLabels,
                    onBatteryShowLabelsChange = onBatteryShowLabelsChange,
                    dashcamUsed = dashcamUsed,
                )
            }
        }
    }
}

private const val MIN_READABLE_WIDTH_DP = 200f

/** The settings themselves, in the order of what changes the strip's look first. */
@Composable
private fun SettingsOverlayControls(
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
    onOverlayOnLeftChange: (Boolean) -> Unit,
    overlayNarrow: Boolean,
    onOverlayNarrowChange: (Boolean) -> Unit,
    rangeOnly: Boolean,
    adaptive: Boolean,
    onAdaptiveChange: (Boolean) -> Unit,
    bannerPersistent: Boolean,
    onBannerPersistentChange: (Boolean) -> Unit,
    batteryThreshold: Int,
    onBatteryThresholdChange: (Int) -> Unit,
    onBatteryThresholdFinished: () -> Unit,
    batteryShowLabels: Boolean,
    onBatteryShowLabelsChange: (Boolean) -> Unit,
    dashcamUsed: Boolean,
) {
    val ctx = LocalContext.current
    SettingsChoicePair(
        title = stringResource(R.string.settings_radar_overlay_side_title),
        first = stringResource(R.string.settings_radar_overlay_side_left),
        second = stringResource(R.string.settings_radar_overlay_side_right),
        firstChosen = overlayOnLeft,
        onChoose = onOverlayOnLeftChange,
    )
    SettingsChoicePair(
        title = stringResource(R.string.settings_radar_overlay_width_title),
        first = stringResource(R.string.settings_radar_overlay_width_wide),
        second = stringResource(R.string.settings_radar_overlay_width_narrow),
        firstChosen = !overlayNarrow,
        onChoose = { wide -> onOverlayNarrowChange(!wide) },
        helper = stringResource(
            if (rangeOnly) {
                R.string.settings_radar_overlay_width_helper_range_only
            } else {
                R.string.settings_radar_overlay_width_helper
            },
        ),
    )
    SettingsChoicePair(
        title = stringResource(R.string.settings_radar_overlay_vehicles_title),
        first = stringResource(R.string.settings_radar_overlay_vehicles_faded),
        second = stringResource(R.string.settings_radar_overlay_vehicles_solid),
        firstChosen = fadeDistant,
        onChoose = onFadeDistantChange,
        helper = stringResource(R.string.settings_radar_overlay_vehicles_helper),
    )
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
    SettingsRowGroup {
        SettingsToggleRow(
            title = stringResource(R.string.settings_radar_adaptive_title),
            // The colours of a distance-only radar follow range, not these bands.
            subtitle = stringResource(
                if (rangeOnly) {
                    R.string.settings_radardev_position_no_effect
                } else {
                    R.string.settings_radar_adaptive_subtitle
                },
            ),
            checked = adaptive,
            onCheckedChange = onAdaptiveChange,
            verticalAlignment = Alignment.Top,
            switchMayWrap = true,
        )
    }
    Spacer(modifier = Modifier.height(8.dp))
    SettingsRowGroup {
        SettingsToggleRow(
            title = stringResource(R.string.settings_radar_banner_persistent_title),
            subtitle = stringResource(R.string.settings_radar_banner_persistent_subtitle),
            checked = bannerPersistent,
            onCheckedChange = onBannerPersistentChange,
            verticalAlignment = Alignment.Top,
            switchMayWrap = true,
        )
    }

    SettingsSectionLabel(stringResource(R.string.settings_radar_section_battery))
    NestedCard {
        SettingsSliderRow(
            title = stringResource(R.string.settings_radar_low_battery_title),
            valueDisplay = stringResource(R.string.settings_radar_percent_value, batteryThreshold),
            helper = stringResource(
                if (dashcamUsed) {
                    R.string.settings_radar_low_battery_helper
                } else {
                    R.string.settings_radar_low_battery_helper_radar_only
                },
            ),
            value = batteryThreshold.toFloat(),
            valueRange = 10f..50f,
            steps = unitSteps(10f..50f),
            onValueChange = { onBatteryThresholdChange(it.roundToInt()) },
            onValueChangeFinished = onBatteryThresholdFinished,
            paddingHorizontal = 0.dp,
            paddingBottom = 0.dp,
        )
    }
    Spacer(modifier = Modifier.height(16.dp))
    SettingsChoicePair(
        title = stringResource(R.string.settings_radar_battery_mark_title),
        first = stringResource(R.string.settings_radar_battery_mark_dot),
        second = stringResource(R.string.settings_radar_battery_mark_letter),
        firstChosen = !batteryShowLabels,
        onChoose = { dot -> onBatteryShowLabelsChange(!dot) },
        helper = if (dashcamUsed) {
            stringResource(
                R.string.settings_radar_battery_mark_helper,
                stringResource(R.string.overlay_battery_letter_radar),
                stringResource(R.string.overlay_battery_letter_dashcam),
            )
        } else {
            stringResource(
                R.string.settings_radar_battery_mark_helper_radar_only,
                stringResource(R.string.overlay_battery_letter_radar),
            )
        },
    )

    Spacer(modifier = Modifier.height(10.dp))
}
