// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.BatteryStateBus
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.MissingPermission
import es.jjrh.bikeradar.Permissions
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.batteryReadIsFresh
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import java.util.Locale

@Composable
fun SettingsDashcam(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsDashcamBody(navController, prefs)
    }
}

@Composable
private fun SettingsDashcamBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    val batteryEntries by BatteryStateBus.entries.collectAsState()

    val dashcamSlug = prefsSnap.activeDashcamMac?.let { mac ->
        BikeRadarService.macToSlug[mac]
            ?: BikeRadarService.macToSlug[mac.uppercase(Locale.ROOT)]
            ?: prefsSnap.dashcamDisplayName?.let { BikeRadarService.slug(it) }
    }
    // Ticked, not sampled once: the entries flow only emits when a device IS
    // seen, so a screen left open would hold its last verdict indefinitely and
    // keep calling a dead dashcam connected.
    val tickNowMs = rememberStatusClock()
    val dashcamBattery = dashcamSlug?.let { batteryEntries[it] }
    val dashcamConnected = dashcamBattery != null &&
        batteryReadIsFresh(dashcamBattery.readAtMs, tickNowMs)

    var walkAwayThreshold by rememberSaveable { mutableIntStateOf(prefs.walkAwayAlarmThresholdSec) }

    val walkAwayNotificationShows = rememberWalkAwayNotificationShows()
    val canBypassDnd = rememberWalkAwayCanBypassDnd()

    SettingsDashcamContent(
        navController = navController,
        ownership = prefsSnap.dashcamOwnership,
        dashcamMac = prefsSnap.dashcamMac,
        dashcamDisplayName = prefsSnap.dashcamDisplayName,
        dashcamWarnWhenOff = prefsSnap.dashcamWarnWhenOff,
        dashcamConnected = dashcamConnected,
        scanning = prefsSnap.serviceEnabled,
        // Re-read on the same tick as the freshness above.
        bluetoothOn = remember(tickNowMs) { bluetoothIsOn(ctx) },
        missing = remember(tickNowMs) { Permissions.missingForService(ctx) },
        onGrantPermissions = { navController.navigate("settings/permissions") },
        onOpenBluetoothSettings = {
            ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        },
        dashcamBatteryPct = if (dashcamConnected) dashcamBattery.pct else null,
        batteryLowThresholdPct = prefsSnap.batteryLowThresholdPct,
        walkAwayAlarmEnabled = prefsSnap.walkAwayAlarmEnabled,
        walkAwayThreshold = walkAwayThreshold,
        walkAwayNotificationShows = walkAwayNotificationShows,
        onTurnOnNotificationsClick = { openWalkAwayNotificationSwitch(ctx) },
        canBypassDnd = canBypassDnd,
        // Deliberately keeps the pick: off then on is an undo, and
        // Prefs.activeDashcamMac is what stops it being used meanwhile.
        // Pinned by SettingsDashcamOwnershipUndoTest.
        onOwnershipChange = { on ->
            prefs.dashcamOwnership = if (on) DashcamOwnership.YES else DashcamOwnership.NO
        },
        onClearSavedClick = {
            prefs.clearDashcamPick()
            // The row removes itself, so the tap otherwise lands with no
            // confirmation. Pinned by clearingSaysSoBecauseTheRowItselfDisappears.
            Toast.makeText(ctx, R.string.settings_dashcam_cleared_toast, Toast.LENGTH_SHORT).show()
        },
        onPickDeviceClick = { navController.navigate("dashcam-picker") },
        onWarnWhenOffChange = { prefs.dashcamWarnWhenOff = it },
        onWalkAwayEnabledChange = { prefs.walkAwayAlarmEnabled = it },
        onWalkAwayThresholdChange = { walkAwayThreshold = it },
        onWalkAwayThresholdFinished = { prefs.walkAwayAlarmThresholdSec = walkAwayThreshold },
        onOverrideDndClick = { ctx.startActivity(walkAwayChannelSettingsIntent(ctx.packageName)) },
    )
}

/**
 * Stateless leaf — renders the Dashcam settings screen from
 * already-derived state. No `LocalContext`, no `Prefs`, no
 * `NotificationManager`. Visible to snapshot tests so the visual
 * contract can be locked across the ownership states.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsDashcamContent(
    navController: NavController,
    ownership: DashcamOwnership,
    dashcamMac: String?,
    dashcamDisplayName: String?,
    dashcamWarnWhenOff: Boolean,
    dashcamConnected: Boolean,
    /** `Prefs.serviceEnabled`, for the dashcam's state. */
    scanning: Boolean,
    /** The adapter and the missing permission, classified here by
     *  [radioUsable], the helper the home row that opens this screen uses.
     *  Deliberately no defaults: a caller that forgets them would render a
     *  camera as paired while the radio is off, which is the exact
     *  disagreement with that row they exist to prevent. */
    bluetoothOn: Boolean,
    missing: MissingPermission?,
    onGrantPermissions: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    dashcamBatteryPct: Int?,
    batteryLowThresholdPct: Int = DEFAULT_BATTERY_LOW_THRESHOLD_PCT,
    walkAwayAlarmEnabled: Boolean,
    walkAwayThreshold: Int,
    walkAwayNotificationShows: Boolean = true,
    onTurnOnNotificationsClick: () -> Unit = {},
    canBypassDnd: Boolean,
    onOwnershipChange: (Boolean) -> Unit,
    onClearSavedClick: () -> Unit,
    onPickDeviceClick: () -> Unit,
    onWarnWhenOffChange: (Boolean) -> Unit,
    onWalkAwayEnabledChange: (Boolean) -> Unit,
    onWalkAwayThresholdChange: (Int) -> Unit,
    onWalkAwayThresholdFinished: () -> Unit,
    onOverrideDndClick: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        ) {
            SettingsHeader(stringResource(R.string.settings_dashcam_title), onBack = { navController.popBackStack() })

            // Not `== NO`: a rider who took back an onboarding decline is
            // UNANSWERED with a pick.
            // Pinned by aRiderWhoNeverAnsweredCanStillClearTheirPick.
            val rememberedButUnused = ownership != DashcamOwnership.YES && dashcamMac != null

            // Ownership toggle (top section before any device card)
            SettingsRowGroup {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_dashcam_have_dashcam),
                    subtitle = if (ownership == DashcamOwnership.YES) {
                        stringResource(R.string.settings_dashcam_have_dashcam_subtitle_on)
                    } else {
                        stringResource(R.string.settings_dashcam_have_dashcam_subtitle_off)
                    },
                    checked = ownership == DashcamOwnership.YES,
                    onCheckedChange = onOwnershipChange,
                    isLast = !rememberedButUnused,
                )
                if (rememberedButUnused) {
                    SettingsActionRow(
                        leadingIcon = Icons.Default.Videocam,
                        leadingTint = br.dashcam,
                        title = stringResource(R.string.settings_dashcam_saved_label),
                        // A pick saved while Android had no name for the
                        // device: the address is all there is to tell it by.
                        subtitle = dashcamDisplayName ?: dashcamMac,
                        actionLabel = stringResource(R.string.settings_dashcam_clear),
                        onAction = onClearSavedClick,
                        clickLabel = stringResource(R.string.a11y_action_clear_saved_dashcam),
                    )
                }
            }

            if (ownership == DashcamOwnership.YES) {
                Spacer(modifier = Modifier.height(14.dp))
                val radioUp = radioUsable(bluetoothOn, missing)
                if (!radioUp) {
                    // The card below says "Not paired", as the home row does;
                    // this names why, ranked as on the home card, with the
                    // settings below left in place (`SettingsDashcamRadioTest`).
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        if (missing == MissingPermission.NEARBY_DEVICES) {
                            IntentCard(
                                title = stringResource(R.string.main_status_permissions_title),
                                subtitle = stringResource(R.string.main_status_permissions_nearby_sub),
                                filled = true,
                                onClick = onGrantPermissions,
                            )
                        } else {
                            IntentCard(
                                title = stringResource(R.string.main_status_bt_off_title),
                                subtitle = stringResource(R.string.main_bt_banner_action),
                                filled = true,
                                onClick = onOpenBluetoothSettings,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
                // Device pairing card matching the JSX 'rich device summary'.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(br.bgElev1)
                        .border(1.dp, br.hairline, RoundedCornerShape(14.dp))
                        .padding(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(br.dashcam.copy(alpha = 0.10f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Videocam,
                                contentDescription = null,
                                tint = br.dashcam,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = dashcamDisplayName ?: stringResource(R.string.settings_dashcam_not_selected),
                                color = br.fg,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            // Same vocabulary as the home System row, from the
                            // same mapping: a rider arrives here by tapping
                            // that row, so the state must survive the journey
                            // and must not be carried by colour alone.
                            val link = deviceLinkState(
                                linked = radioUp && dashcamMac != null,
                                fresh = dashcamConnected,
                                scanning = scanning,
                            )
                            // FlowRow, so that the state and the percentage
                            // move down whole (`TextBesideTextLargeTextTest`).
                            FlowRow(
                                itemVerticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                StatusDot(
                                    color = when (link) {
                                        DeviceLinkState.NOT_PAIRED -> br.fgDim
                                        DeviceLinkState.LIVE -> br.safe
                                        else -> br.caution
                                    },
                                    hollow = link.hollow,
                                    size = 6.dp,
                                )
                                Text(
                                    text = stringResource(dashcamLinkLabel(link)),
                                    color = br.fgMuted,
                                    fontSize = 12.sp,
                                )
                                if (link.isDelivering && dashcamBatteryPct != null) {
                                    BatteryChip(pct = dashcamBatteryPct, lowThresholdPct = batteryLowThresholdPct)
                                }
                            }
                        }
                        // Drawn under 48 dp; Compose extends its touch target to
                        // 48 dp each way while nothing beside it takes touches
                        // (`SettingsDashcamChipTest`).
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, br.hairline2, RoundedCornerShape(8.dp))
                                .clickable(
                                    onClickLabel = stringResource(R.string.a11y_action_choose_dashcam),
                                    role = Role.Button,
                                    onClick = onPickDeviceClick,
                                )
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                        ) {
                            Text(
                                text = if (dashcamMac == null) {
                                    stringResource(R.string.settings_dashcam_pick)
                                } else {
                                    stringResource(R.string.settings_dashcam_change)
                                },
                                color = br.fg,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                SettingsSectionLabel(stringResource(R.string.settings_dashcam_behaviour_label))
                SettingsRowGroup {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_dashcam_warn_off),
                        subtitle = stringResource(R.string.settings_dashcam_warn_off_subtitle),
                        checked = dashcamWarnWhenOff,
                        enabled = dashcamMac != null,
                        onCheckedChange = onWarnWhenOffChange,
                    )
                }

                // Shown whatever the overlay warning says: the alarm does not
                // depend on it (`theWalkAwaySectionShowsWithTheOverlayWarningOff`).
                if (dashcamMac != null) {
                    SettingsSectionLabel(stringResource(R.string.settings_dashcam_walkaway_label))
                    SettingsRowGroup {
                        SettingsToggleRow(
                            title = stringResource(R.string.settings_dashcam_walkaway_alert),
                            subtitle = stringResource(R.string.settings_dashcam_walkaway_alert_subtitle),
                            checked = walkAwayAlarmEnabled,
                            onCheckedChange = onWalkAwayEnabledChange,
                            verticalAlignment = Alignment.Top,
                        )
                        if (walkAwayAlarmEnabled) {
                            SettingsSliderRow(
                                title = stringResource(R.string.settings_dashcam_threshold_title),
                                valueDisplay = stringResource(R.string.settings_dashcam_threshold_value, walkAwayThreshold),
                                helper = stringResource(R.string.settings_dashcam_threshold_helper),
                                value = walkAwayThreshold.toFloat(),
                                valueRange = 15f..120f,
                                steps = 6,
                                onValueChange = { onWalkAwayThresholdChange(it.toInt()) },
                                onValueChangeFinished = onWalkAwayThresholdFinished,
                                paddingBottom = 12.dp,
                            )
                        }
                        val lights = settingsPath(R.string.settings_lights_title) { navController.navigate("settings/lights") }
                        val radar = settingsPath(R.string.settings_radardev_header) { navController.navigate("settings/radar-device") }
                        SettingsBullets(
                            text = stringResource(R.string.settings_dashcam_walkaway_alert_details, lights.path, radar.path),
                            paths = listOf(lights, radar),
                        )
                        if (walkAwayAlarmEnabled) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp), color = br.hairline)
                            WalkAwayNotificationRow(
                                shows = walkAwayNotificationShows,
                                canBypassDnd = canBypassDnd,
                                dndTint = br.dashcam,
                                onTurnOnClick = onTurnOnNotificationsClick,
                                onDndClick = onOverrideDndClick,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}
