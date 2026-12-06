// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import es.jjrh.bikeradar.BatteryStateBus
import es.jjrh.bikeradar.DeviceNameMatcher
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.delay
import android.provider.Settings as AndroidSettings

/**
 * Mockup-fidelity dashcam picker.
 *
 * Layout per `dashcam-picker.jsx`:
 *  - Top bar: chevron-back + "Select dashcam"
 *  - Brand-tinted explainer banner with `i` badge
 *  - Scrollable list:
 *      - "None" radio row always first
 *      - "LIKELY MATCHES" section + rows (with `VUE` tag)
 *      - "OTHER PAIRED DEVICES" section + rows
 *      - Refresh-every-2s indicator with pulsing dot
 *      - Optional "Pair a new device" CTA
 *      - With Nearby devices denied, a route to Permissions after "None"
 *        replaces everything below it, and the banner goes; with Bluetooth
 *        off, a route to Bluetooth settings does the same
 *  - Sticky footer: Cancel (ghost) + Save (brand)
 *
 * What Save writes is pinned by `DashcamPickerSaveTest`.
 */
@Composable
fun DashcamPickerSheet(
    navController: NavController,
    prefs: Prefs,
    fromOnboarding: Boolean,
) {
    UiTheme {
        DashcamPickerSheetBody(navController, prefs, fromOnboarding)
    }
}

@Composable
private fun DashcamPickerSheetBody(
    navController: NavController,
    prefs: Prefs,
    fromOnboarding: Boolean,
) {
    val ctx = LocalContext.current
    val br = LocalBrColors.current
    val batteryEntries by BatteryStateBus.entries.collectAsState()

    val lifecycleOwner = LocalLifecycleOwner.current
    var devices by remember { mutableStateOf(listBonded(ctx, batteryEntries.keys)) }
    var askForNearby by remember { mutableStateOf(RadarSelection.nearbyDeniedHidesPairedList(ctx, devices)) }
    var bluetoothOff by remember { mutableStateOf(!bluetoothIsOn(ctx)) }
    // Bonded-device list refreshes only while the picker is on
    // screen: no point hitting BluetoothAdapter while paused. Read before the
    // first wait, so a rider back from another app sees a fresh list at once.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                devices = listBonded(ctx, batteryEntries.keys)
                askForNearby = RadarSelection.nearbyDeniedHidesPairedList(ctx, devices)
                bluetoothOff = !bluetoothIsOn(ctx)
                delay(2_000L)
            }
        }
    }

    // initialMac snapshots the at-open value so Save stays disabled
    // until the user actually changes the selection. selectedMac is
    // saveable so a rotation mid-pick doesn't reset the choice;
    // initialMac stays in plain remember because rememberSaveable's
    // T : Any rules out a top-level String? slot, and the value is
    // only used as a comparison anchor.
    val initialMac = remember { prefs.dashcamMac }
    var selectedMac by rememberSaveable { mutableStateOf(initialMac) }
    val saveEnabled = selectedMac != initialMac

    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        DashcamPickerContent(
            devices = devices,
            selectedMac = selectedMac,
            saveEnabled = saveEnabled,
            onSelect = { selectedMac = it },
            // Only while resumed: a second guard behind the graph's
            // settledTapsOnly, which drops a tap while a screen fades. This one
            // checks as the tap completes, so it also stops a second pop and a
            // tap landing after Bluetooth settings has come up, and it is the
            // guard `DashcamPickerDoubleTapTest` drives, in a NavHost with no
            // settledTapsOnly. So these controls do nothing until the picker
            // has faded in (SCREEN_FADE_MS, scaled by the system's animation
            // setting), deliberately; system Back works throughout.
            onOpenBluetoothSettings = dropUnlessResumed {
                ctx.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS))
            },
            askForNearby = askForNearby,
            bluetoothOff = bluetoothOff,
            onGrantPermissions = dropUnlessResumed { navController.navigate("settings/permissions") },
            onCancel = dropUnlessResumed { navController.popBackStack() },
            onSave = dropUnlessResumed {
                if (selectedMac == null) {
                    prefs.clearDashcamPick()
                } else {
                    val name = devices.firstOrNull { it.mac.equals(selectedMac, ignoreCase = true) }?.name
                    prefs.dashcamMac = selectedMac
                    prefs.dashcamDisplayName = name
                    // Picking a real device implies ownership; this lets
                    // onboarding flip from the UNANSWERED card to the
                    // picked DeviceRow without a flicker on entry.
                    prefs.dashcamOwnership = DashcamOwnership.YES
                    // Onboarding and a first pick turn the camera-off warning
                    // on; a swap in Settings keeps the rider's setting
                    // (`aFirstPickFromSettingsTurnsTheWarningOn`,
                    // `swappingCamerasKeepsTheWarningAsTheRiderSetIt`).
                    if (fromOnboarding || initialMac == null) prefs.dashcamWarnWhenOff = true
                }
                navController.popBackStack()
            },
            onBack = dropUnlessResumed { navController.popBackStack() },
        )
    }
}

/**
 * Stateless leaf rendering the picker chrome (header, banner, list,
 * footer) for a pre-resolved device list. The body owns the
 * BluetoothAdapter poll and the [rememberSaveable] selection slot;
 * this composable just paints. Snapshot tests can render it without
 * a [BluetoothManager] or a [NavController].
 *
 * Note: the modal Dialog/scrim chrome stays in the body — only the
 * list-and-buttons surface is golden-tested.
 */
@Composable
internal fun DashcamPickerContent(
    devices: List<DashcamCandidate>,
    selectedMac: String?,
    saveEnabled: Boolean,
    onSelect: (String?) -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    /** [RadarSelection.nearbyDeniedHidesPairedList]: the card asks for the
     *  permission instead of offering pairing, which would send the rider to a
     *  list the camera may already be in. */
    askForNearby: Boolean = false,
    /** The list reads empty with Bluetooth off, so a saved camera would look
     *  gone; the card says Bluetooth is off and opens its settings
     *  (`thePickerSaysBluetoothIsOffRatherThanOfferingPairing`). Ranked after
     *  [askForNearby], as on the home card
     *  (`thePickerAsksWhenTheReadIsEmptyWithBluetoothOff`). */
    bluetoothOff: Boolean = false,
    onGrantPermissions: () -> Unit = {},
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onBack: () -> Unit,
) {
    val br = LocalBrColors.current
    Column(modifier = Modifier.fillMaxSize()) {
        // Top bar (matches SettingsHeader)
        SettingsHeader(stringResource(R.string.dashcam_picker_title), onBack = onBack)

        // Explainer banner
        if (!askForNearby && !bluetoothOff) ExplainerBanner()

        Spacer(modifier = Modifier.height(8.dp))

        val (likely, other) = devices.partition { it.likely }
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        ) {
            item("none") {
                PickerRow(
                    title = stringResource(R.string.dashcam_picker_none),
                    subtitle = null,
                    tag = null,
                    selected = selectedMac == null,
                    onSelect = { onSelect(null) },
                )
            }

            if (likely.isNotEmpty()) {
                item("likely-header") {
                    PickerSectionLabel(stringResource(R.string.dashcam_picker_likely_matches))
                }
                items(likely, key = { "l-" + it.mac }) { d ->
                    PickerRow(
                        title = d.name,
                        subtitle = d.mac,
                        tag = null,
                        selected = selectedMac.equals(d.mac, ignoreCase = true),
                        onSelect = { onSelect(d.mac) },
                    )
                }
            }

            if (other.isNotEmpty()) {
                item("other-header") {
                    PickerSectionLabel(stringResource(R.string.dashcam_picker_other_paired_devices))
                }
                items(other, key = { "o-" + it.mac }) { d ->
                    PickerRow(
                        title = d.name,
                        subtitle = d.mac,
                        tag = null,
                        selected = selectedMac.equals(d.mac, ignoreCase = true),
                        onSelect = { onSelect(d.mac) },
                    )
                }
            }

            if (askForNearby) {
                item("permissions") {
                    Spacer(modifier = Modifier.height(14.dp))
                    IntentCard(
                        title = stringResource(R.string.main_status_permissions_title),
                        subtitle = stringResource(R.string.dashcam_picker_no_permission_sub),
                        filled = true,
                        onClick = onGrantPermissions,
                    )
                }
                return@LazyColumn
            }

            if (bluetoothOff) {
                item("bluetooth-off") {
                    Spacer(modifier = Modifier.height(14.dp))
                    IntentCard(
                        title = stringResource(R.string.main_status_bt_off_title),
                        subtitle = stringResource(R.string.main_bt_banner_action),
                        filled = true,
                        onClick = onOpenBluetoothSettings,
                    )
                }
                return@LazyColumn
            }

            item("refresh") {
                Spacer(modifier = Modifier.height(16.dp))
                RefreshIndicator()
            }

            item("pair-cta") {
                Spacer(modifier = Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .border(1.dp, br.hairline2, RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, onClick = onOpenBluetoothSettings),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Bluetooth,
                            contentDescription = null,
                            tint = br.fgMuted,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.dashcam_picker_pair_new_device),
                            color = br.fgMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(20.dp))
            }
        }

        // Sticky footer
        FooterButtons(
            saveEnabled = saveEnabled,
            onCancel = onCancel,
            onSave = onSave,
        )
    }
}

@Composable
private fun ExplainerBanner() {
    val br = LocalBrColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(br.brand.copy(alpha = 0.08f))
            .border(1.dp, br.brandGlow, RoundedCornerShape(10.dp))
            .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        // `i` info badge
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(br.brand),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.dashcam_picker_info_badge),
                color = br.bg,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(
            text = stringResource(R.string.dashcam_picker_explainer),
            color = br.fgMuted,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
    }
}

@Composable
private fun PickerSectionLabel(text: String) {
    val br = LocalBrColors.current
    Text(
        text = text.uppercase(),
        color = br.fgDim,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        letterSpacing = 1.2.sp,
        modifier = Modifier.padding(top = 18.dp, bottom = 6.dp, start = 4.dp),
    )
}

@Composable
private fun PickerRow(
    title: String,
    subtitle: String?,
    tag: String?,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val br = LocalBrColors.current
    val bg = if (selected) br.brand.copy(alpha = 0.10f) else Color.Transparent
    val borderColor = if (selected) br.brand else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Custom radio: 18dp circle with 2dp border, brand if selected
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .border(2.dp, if (selected) br.brand else br.fgDim, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(br.brand),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    color = br.fg,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (tag != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(br.dashcam.copy(alpha = 0.15f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = tag.uppercase(),
                            color = br.dashcam,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 9.sp,
                            letterSpacing = 0.6.sp,
                        )
                    }
                }
            }
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = subtitle,
                    color = br.fgDim,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    letterSpacing = 0.3.sp,
                )
            }
        }
    }
}

@Composable
private fun RefreshIndicator() {
    val br = LocalBrColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusDot(color = br.fgDim, size = 6.dp)
        Text(
            text = stringResource(R.string.dashcam_picker_refreshing),
            color = br.fgDim,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            fontSize = 11.sp,
            letterSpacing = 0.4.sp,
        )
    }
}

@Composable
private fun FooterButtons(
    saveEnabled: Boolean,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    val br = LocalBrColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(br.bg)
            .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, br.hairline2, RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = onCancel),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = stringResource(R.string.dashcam_picker_cancel), color = br.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
        Box(
            modifier = Modifier
                .weight(1.4f)
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (saveEnabled) br.brand else br.bgElev2)
                .clickable(enabled = saveEnabled, role = Role.Button, onClick = onSave),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.dashcam_picker_save),
                color = if (saveEnabled) br.bg else br.fgDim,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** Represents a paired BLE device shown in the picker. */
data class DashcamCandidate(
    val mac: String,
    val name: String,
    /** True if the app has seen battery adverts from this device this session,
     *  or if its name matches the existing Varia/Vue heuristic. Used for sort
     *  order so the likely dashcam floats to the top without being the only
     *  thing shown. */
    val likely: Boolean,
)

@SuppressLint("MissingPermission")
private fun listBonded(ctx: Context, seenSlugs: Set<String>): List<DashcamCandidate> {
    val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val bonded: Set<BluetoothDevice> = try {
        mgr?.adapter?.bondedDevices ?: emptySet()
    } catch (_: SecurityException) {
        emptySet()
    }

    val slugOf = { name: String -> name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_') }

    return bonded.mapNotNull { d ->
        val name = try {
            d.name
        } catch (_: SecurityException) {
            null
        } ?: return@mapNotNull null
        // The dashcam picker should never offer the rear radar as a
        // candidate. The radar-matching heuristic catches RTL- /
        // RearVue-named devices (radar-only) and "varia" devices that
        // are NOT also dashcam-named. Garmin's Varia line includes
        // both radar (RTL...) and dashcam (Vue / VUE...) so we only
        // exclude when the name is unambiguously radar.
        if (DeviceNameMatcher.isUnambiguousRadar(name)) return@mapNotNull null
        val likely = seenSlugs.contains(slugOf(name).removePrefix("varia_")) ||
            DeviceNameMatcher.isKnownAccessory(name)
        DashcamCandidate(mac = d.address, name = name, likely = likely)
    }.sortedWith(
        compareByDescending<DashcamCandidate> { it.likely }.thenBy { it.name.lowercase() },
    )
}
