// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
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
import androidx.compose.material.icons.automirrored.filled.DirectionsBike
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EBikeStateBus
import es.jjrh.bikeradar.Permissions
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.ServiceNotifications
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.eBikeDataIsFresh
import kotlinx.coroutines.delay

/**
 * Settings -> eBike screen. Owns the post-onboarding controls for the
 * eBike Live Data feature: the master toggle, a receiving/waiting status,
 * and an "Open Bosch Flow" shortcut.
 *
 * The feature reads the bike's live data (battery, speed, cadence, rider
 * power, odometer) by passively subscribing to the proprietary status stream
 * the Bosch eBike Flow app uses - it works only while Flow is open and
 * connected to the bike. Only battery and a live/waiting status are surfaced
 * in the UI. Speed, the wheel-at-rest flag and the lock state feed alert
 * tuning (stop detection, walk-away gating) and date the ride the no-radar
 * warning is timed from; cadence, rider power and odometer reach only the
 * capture log.
 * There is nothing to pair in this app, so this screen has no pairing
 * walkthrough or unpair action; status is just "are frames arriving right
 * now", derived from [EBikeStateBus] snapshot freshness.
 *
 * Flow's Android package name (public, on Google Play).
 */
private const val FLOW_PACKAGE = "com.bosch.ebike.onebikeapp"

@Composable
fun SettingsEBike(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsEBikeBody(navController, prefs)
    }
}

@Composable
private fun SettingsEBikeBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    val lastUpdated by EBikeStateBus.lastUpdatedElapsedMs.collectAsState()
    // Re-evaluate freshness on a 5s tick (like MainScreen) so the status flips
    // to "Waiting" when Flow stops streaming - otherwise it would stay on the
    // last frame's verdict until an unrelated recompose.
    var tickNowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            tickNowMs = SystemClock.elapsedRealtime()
        }
    }
    val receiving = eBikeDataIsFresh(lastUpdated, tickNowMs)
    val busStage by EBikeStateBus.stage.collectAsState()
    val missingPermission = remember(tickNowMs) { Permissions.missingForService(ctx) }
    val stage = shownEBikeStage(busStage, missingPermission)
    val dataOnMsg = stringResource(R.string.settings_ebike_data_on_toast)
    val dataOffMsg = stringResource(R.string.settings_ebike_data_off_toast)
    var forgotToLock by rememberSaveable { mutableStateOf(prefs.forgotToLockAlertEnabled) }
    // Whether the rider has allowed the reminder's channel to override DND, so
    // the mirrored watch buzz pierces the watch's own Do Not Disturb. Read on
    // (re)composition - it refreshes when the screen is re-entered after the
    // system channel-settings round-trip. Mirrors SettingsDashcam's walk-away row.
    val canBypassDnd = (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        .getNotificationChannel(ServiceNotifications.FORGOT_LOCK_CHANNEL_ID)
        ?.canBypassDnd() == true

    SettingsEBikeContent(
        navController = navController,
        ownership = prefsSnap.eBikeOwnership,
        eBikeDataEnabled = prefsSnap.eBikeDataEnabled,
        receiving = receiving,
        stage = stage,
        forgotToLockEnabled = forgotToLock,
        canBypassDnd = canBypassDnd,
        onOwnershipYes = {
            prefs.eBikeOwnership = EBikeOwnership.YES
            prefs.eBikeDataEnabled = true
        },
        onToggleEBikeData = { enabled ->
            prefs.eBikeDataEnabled = enabled
            Toast.makeText(ctx, if (enabled) dataOnMsg else dataOffMsg, Toast.LENGTH_LONG).show()
        },
        onToggleForgotToLock = {
            forgotToLock = it
            prefs.forgotToLockAlertEnabled = it
        },
        onOverrideDndClick = {
            // Deep-link to the reminder channel's system settings, where the
            // "Override Do Not Disturb" toggle lives. App-side bypass would need
            // notification-policy access; the user toggle needs no extra grant.
            ctx.startActivity(
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, ServiceNotifications.FORGOT_LOCK_CHANNEL_ID)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        },
        onOpenFlow = { openFlow(ctx) },
        onOpenBluetoothSettings = {
            ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        },
        scanning = prefsSnap.serviceEnabled,
    )
}

/**
 * Stateless leaf. Snapshot tests render this without Prefs scaffolding
 * or the [EBikeStateBus] singleton.
 */
@Composable
internal fun SettingsEBikeContent(
    navController: NavController,
    ownership: EBikeOwnership,
    eBikeDataEnabled: Boolean,
    receiving: Boolean,
    /** Why nothing is arriving, when nothing is. Deliberately not defaulted:
     *  a caller that forgets it renders NOT_STARTED, which reads as "Waiting
     *  for Flow" and sends a rider missing a Bluetooth grant to open an app
     *  that cannot help them. */
    stage: EBikeStage,
    forgotToLockEnabled: Boolean,
    canBypassDnd: Boolean,
    onOwnershipYes: () -> Unit,
    onToggleEBikeData: (Boolean) -> Unit,
    onToggleForgotToLock: (Boolean) -> Unit,
    onOverrideDndClick: () -> Unit,
    onOpenFlow: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    /** `Prefs.serviceEnabled`, for the eBike's state. */
    scanning: Boolean,
) {
    val br = LocalBrColors.current
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        ) {
            SettingsHeader(title = stringResource(R.string.settings_ebike_title), onBack = { navController.popBackStack() })

            // Introductory line - lead with the payoff, state the dependency.
            Text(
                text = stringResource(R.string.settings_ebike_intro),
                color = br.fgDim,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            Text(
                text = stringResource(R.string.settings_ebike_requirements),
                color = br.fgMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
            )

            Spacer(modifier = Modifier.height(8.dp))

            if (ownership != EBikeOwnership.YES) {
                // Promotion path. NO / UNANSWERED riders see the chooser
                // card instead of a toggle they can't usefully flip.
                Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                    IntentCard(
                        title = stringResource(R.string.settings_ebike_intent_title),
                        subtitle = stringResource(R.string.settings_ebike_intent_subtitle),
                        filled = true,
                        onClick = onOwnershipYes,
                    )
                }
            } else {
                SettingsRowGroup {
                    SettingsToggleRow(
                        leadingIcon = Icons.AutoMirrored.Filled.DirectionsBike,
                        leadingTint = br.brand,
                        title = stringResource(R.string.settings_ebike_use_data),
                        subtitle = if (!eBikeDataEnabled) {
                            stringResource(R.string.settings_ebike_use_data_subtitle_off)
                        } else {
                            stringResource(R.string.settings_ebike_use_data_subtitle_on)
                        },
                        checked = eBikeDataEnabled,
                        onCheckedChange = onToggleEBikeData,
                    )
                }
            }

            if (ownership == EBikeOwnership.YES && eBikeDataEnabled) {
                Spacer(modifier = Modifier.height(16.dp))
                SettingsSectionLabel(stringResource(R.string.settings_ebike_status_label))
                SettingsRowGroup {
                    // The two states the rider fixes elsewhere name where, and
                    // the row opens it (`SettingsPathTapTest`).
                    val (subtitle, fixAt) = when {
                        receiving && scanning -> stringResource(R.string.settings_ebike_receiving_subtitle) to null
                        stage == EBikeStage.NOT_PERMITTED -> {
                            val permissions = settingsPath(R.string.settings_perm_title) {
                                navController.navigate("settings/permissions")
                            }
                            stringResource(R.string.settings_ebike_no_permission_subtitle, permissions.path) to permissions
                        }
                        stage == EBikeStage.NO_BONDED_BIKE -> {
                            val bluetooth = SettingsPath(
                                path = stringResource(R.string.settings_ebike_android_bluetooth),
                                actionLabel = stringResource(R.string.a11y_action_open_bluetooth_settings),
                                onOpen = onOpenBluetoothSettings,
                            )
                            stringResource(R.string.settings_ebike_not_bonded_subtitle, bluetooth.path) to bluetooth
                        }
                        !scanning -> stringResource(R.string.main_status_service_off_sub) to null
                        else -> stringResource(R.string.settings_ebike_waiting_subtitle) to null
                    }
                    SettingsRow(
                        icon = Icons.AutoMirrored.Filled.DirectionsBike,
                        // A late frame after Stop scanning is not live
                        // (`SettingsEBikeSnapshotTest.lateFrameAfterStop`).
                        iconTint = if (receiving && scanning) br.safe else br.fgMuted,
                        // The same word the home System row uses, so a rider
                        // who taps that row is not met with a synonym. The
                        // subtitle carries what to do about it, which is why
                        // the two precondition failures need their own: the
                        // "open Flow and ride" line is wrong advice for a
                        // missing permission or an unpaired bike.
                        title = stringResource(ebikeStatusLabel(receiving, stage, scanning)),
                        subtitle = subtitle,
                        subtitlePath = fixAt?.path,
                        onClick = fixAt?.onOpen ?: {},
                        onClickLabel = fixAt?.actionLabel,
                        clickable = fixAt != null,
                        isLast = true,
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                SettingsSectionLabel(stringResource(R.string.settings_ebike_actions_label))
                SettingsRowGroup {
                    SettingsActionRow(
                        leadingIcon = Icons.AutoMirrored.Filled.OpenInNew,
                        leadingTint = br.brand,
                        title = stringResource(R.string.settings_ebike_open_flow),
                        subtitle = stringResource(R.string.settings_ebike_open_flow_subtitle),
                        actionLabel = stringResource(R.string.settings_ebike_open),
                        onAction = onOpenFlow,
                        clickLabel = stringResource(R.string.a11y_action_open_flow),
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                SettingsSectionLabel(stringResource(R.string.settings_ebike_alerts_label))
                SettingsRowGroup {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_ebike_forgot_lock_title),
                        subtitle = stringResource(R.string.settings_ebike_forgot_lock_subtitle),
                        checked = forgotToLockEnabled,
                        onCheckedChange = onToggleForgotToLock,
                        isLast = !forgotToLockEnabled,
                    )
                    if (forgotToLockEnabled) {
                        // The phone already buzzes through DND; this lets the
                        // mirrored watch notification pierce the watch's DND too.
                        SettingsRow(
                            icon = Icons.Default.NotificationsActive,
                            iconTint = br.brand,
                            title = stringResource(R.string.settings_ebike_override_dnd),
                            subtitle = if (canBypassDnd) {
                                stringResource(R.string.settings_ebike_override_dnd_subtitle_allowed)
                            } else {
                                stringResource(R.string.settings_ebike_override_dnd_subtitle_tap)
                            },
                            onClick = onOverrideDndClick,
                            isLast = true,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            SettingsSectionLabel(stringResource(R.string.settings_ebike_what_it_does_label))
            Text(
                text = listOf(
                    stringResource(R.string.settings_ebike_does_item_battery),
                    stringResource(R.string.settings_ebike_does_item_timing),
                    stringResource(R.string.settings_ebike_does_item_no_radar),
                ).joinToString("\n") { "•  $it" },
                color = br.fgMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )

            Spacer(modifier = Modifier.height(20.dp))
            SettingsSectionLabel(stringResource(R.string.settings_ebike_whats_collected_label))
            Text(
                text = listOf(
                    stringResource(R.string.settings_ebike_collected_item_reads),
                    stringResource(R.string.settings_ebike_collected_item_phone),
                    stringResource(R.string.settings_ebike_collected_item_ha),
                ).joinToString("\n") { "•  $it" },
                color = br.fgMuted,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            val privacyTitle = stringResource(R.string.settings_about_privacy_title)
            val privacy = SettingsPath(
                path = privacyTitle,
                actionLabel = stringResource(R.string.a11y_action_open_screen, privacyTitle),
                onOpen = { navController.navigate("settings/privacy") },
            )
            SettingsPathText(
                sentence = stringResource(R.string.settings_ebike_privacy_detail, privacy.path),
                path = privacy,
                color = br.fgDim,
                fontSize = 11.sp,
                horizontalPadding = 20.dp,
            )

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}

private fun openFlow(ctx: Context) {
    val pm = ctx.packageManager
    val launch = pm.getLaunchIntentForPackage(FLOW_PACKAGE)
    val intent = launch?.apply {
        // From a non-Activity context (Settings reached from the nav
        // backstack) Android requires NEW_TASK to launch another app.
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    } ?: Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$FLOW_PACKAGE"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        ctx.startActivity(intent)
    } catch (_: Exception) {
        Toast.makeText(
            ctx,
            ctx.getString(R.string.settings_ebike_open_flow_failed_toast),
            Toast.LENGTH_LONG,
        ).show()
    }
}
