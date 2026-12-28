// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.ActivityManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import es.jjrh.bikeradar.AttentionItem
import es.jjrh.bikeradar.AttentionItemsDeriver
import es.jjrh.bikeradar.AttentionKind
import es.jjrh.bikeradar.AttentionStore
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.BatteryStateBus
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EBikeStateBus
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.HaHealthBus
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.HaStatusDeriver
import es.jjrh.bikeradar.InternalControlReceiver
import es.jjrh.bikeradar.MissingPermission
import es.jjrh.bikeradar.Permissions
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarLinkCoordinator
import es.jjrh.bikeradar.RadarLinkState
import es.jjrh.bikeradar.RadarLinkStatus
import es.jjrh.bikeradar.RadarSelection
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.RideHistoryStore
import es.jjrh.bikeradar.ServiceAutoStart
import es.jjrh.bikeradar.WalkAwayAlarmKind
import es.jjrh.bikeradar.batteryReadIsFresh
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.eBikeDataIsFresh
import es.jjrh.bikeradar.radarStreamIsLive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.provider.Settings as AndroidSettings

/**
 * The home screen.
 *
 * Layout, top to bottom:
 *  1. Top bar: BR mark + "Bike Radar" wordmark only, no overflow menu -
 *     Debug and About live in Settings -> SYSTEM. The wordmark carries
 *     the triple-tap dev-mode unlock, invisible to everyone else. Under it,
 *     only while a walk-away alarm sounds or can repeat, [WalkAwayAlarmCard],
 *     scrolled into sight by [rememberAlarmScrollState].
 *  2. Hero status card: status dot + headline + subtitle + optional
 *     full-width CTA, driven by [MainStatusDeriver]. Below it, while
 *     [showBackgroundRestrictedRow] holds, a row with a button to App info.
 *  3. SYSTEM card: a row per device - rear radar, front dashcam, eBike
 *     (only when the feature is on), Home Assistant - each with an icon,
 *     value text, optional battery chip and a status dot, all fed by the
 *     real state buses. Every row NAVIGATES to the screen that owns that
 *     device; the destinations are [systemRowRoute] and are pinned by
 *     [SystemRowRouteTest] against the graph in `MainActivity`.
 *  4. CLOSE PASSES card: the session count or why there is none, and a
 *     link to ride history that stays inert until there is history to see.
 *     Body polls the history file for that; the leaf below does no IO.
 *  5. Full-width Settings button.
 *
 * Landscape reflows into two columns and renders the same cards. The two
 * orientations are separate Composables taking the same parameters, so a
 * parameter WITHOUT a default is a compile error in both if one forgets it.
 * That guarantee does not extend to parameters that HAVE a default: one
 * forgotten there renders its default with nothing failing, which is why the
 * eBike row's stage is pinned in both orientations by a golden.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MainScreen(navController: NavController, prefs: Prefs) {
    UiTheme {
        MainScreenBody(navController, prefs)
    }
}

@Composable
private fun MainScreenBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    val br = LocalBrColors.current
    val devUnlocked by DevModeState.unlocked.collectAsState()

    val radarState by RadarStateBus.state.collectAsState()
    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    val haHealth by HaHealthBus.state.collectAsState()
    val batteryEntries by BatteryStateBus.entries.collectAsState()
    val ebikeSnap by EBikeStateBus.snapshot.collectAsState()
    val ebikeLastUpdated by EBikeStateBus.lastUpdatedElapsedMs.collectAsState()
    val ebikeStage by EBikeStateBus.stage.collectAsState()

    // Pollers below use repeatOnLifecycle(RESUMED) so they pause when
    // the screen is off / app backgrounded — there's no value in
    // ticking the bond check or wall-clock when the user can't see
    // the result, and it lets Doze idle the device cleanly.
    val lifecycleOwner = LocalLifecycleOwner.current
    // The list and the radio in one read, so a list read with Bluetooth off is
    // never taken for an empty one read with it on.
    val firstRead = remember { RadarSelection.bondedDevicesAndRadio(ctx) }
    val firstBonded = firstRead.first
    var paired by remember { mutableStateOf(firstBonded) }
    var hasBond by remember { mutableStateOf(RadarSelection.hasLinkableRadar(firstBonded, prefs.radarMac)) }
    var radarPickOffered by remember { mutableStateOf(radarHatchDevices(firstBonded, prefs.dashcamMac).isNotEmpty()) }
    var pinnedOffRadarName by remember { mutableStateOf(RadarSelection.pinOffNamedRadars(firstBonded, prefs.radarMac)?.name) }
    var btEnabled by remember { mutableStateOf(firstRead.second) }
    var missingPermission by remember { mutableStateOf(Permissions.missingForService(ctx)) }
    var backgroundRestricted by remember { mutableStateOf(isBackgroundRestricted(ctx)) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Read before the first wait, or a rider back from the Bluetooth
            // screen the banner sent them to still sees it for five seconds.
            while (true) {
                val (bonded, bluetoothOn) = RadarSelection.bondedDevicesAndRadio(ctx)
                paired = bonded
                hasBond = RadarSelection.hasLinkableRadar(bonded, prefs.radarMac)
                radarPickOffered = radarHatchDevices(bonded, prefs.dashcamMac).isNotEmpty()
                pinnedOffRadarName = RadarSelection.pinOffNamedRadars(bonded, prefs.radarMac)?.name
                btEnabled = bluetoothOn
                missingPermission = Permissions.missingForService(ctx)
                backgroundRestricted = isBackgroundRestricted(ctx)
                delay(5_000)
            }
        }
    }
    // Runs on every entry to this screen and every change in what is missing.
    // ON_RESUME starts the service after a grant made in App info, but a grant
    // from the other half of a split screen, or made while the rider was on
    // another of the app's screens, reaches here without a resume. The rule
    // inside decides; this only asks it again.
    LaunchedEffect(missingPermission) { ServiceAutoStart.startIfAllowed(ctx, prefs) }

    // Polled, not read once: a first ride is saved minutes after the radar
    // goes off, often with this screen already open. Stops once a ride
    // exists, since history only grows (`ClosePassHistoryLinkTest`).
    var rideStored by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (!rideStored) {
                rideStored = withContext(Dispatchers.IO) {
                    RideHistoryStore({ ctx.getExternalFilesDir(null) }).readAll().isNotEmpty()
                }
                if (!rideStored) delay(5_000)
            }
        }
    }

    // Freshness boundaries on this screen are 10 s (radar) and 30 s (dashcam);
    // the clock's 5 s tick keeps detection latency well under both.
    val tickNowMs = rememberStatusClock()

    var devTapCount by remember { mutableIntStateOf(0) }
    var lastDevTapMs by remember { mutableLongStateOf(0L) }

    val now = tickNowMs.coerceAtLeast(radarState.timestamp)
    val radarFresh = radarStreamIsLive(radarState, now)
    // A range-only source is delivering, but cannot raise the urgent warning
    // or log a close pass, so the row must not render it as full cover.
    val radarLimited = radarState.source == DataSource.V1
    // For the close-pass card alone, which keeps to what the last radar that
    // streamed could do until another one streams, while that radar is paired
    // and no pick is on another device (`ClosePassCardStoredRadarTest`).
    val closePassRangeOnly = RadarSelection.lastRideDistanceOnly(radarState.source, prefs.rangeOnlyRadarMac, prefsSnap.radarMac, paired, radioUsable(btEnabled, missingPermission))
    // Routed through the SAME deriver the Settings radar card uses, rather
    // than spelling the predicate out again here. Two surfaces answering one
    // question with two copies of the logic is the defect this fixes: the
    // Settings card learned to say "Connecting" and this row kept saying "No
    // signal" about the same radar.
    val noRadarLinkFlow = remember { MutableStateFlow(RadarLinkState()) }
    val radarLinkSnap by (BikeRadarService.radarLinkStateForUi ?: noRadarLinkFlow).collectAsState()
    val radarConnecting = RadarLinkStatus.isConnecting(radarLinkSnap, SystemClock.elapsedRealtime())
    // Counted by the service across failed attempts, so reopening this screen
    // does not restart it (`thePowerCycleWaitIsTheServicesNotTheScreens`).
    // Re-read against the clock on the 5 s tick.
    val connectingFor = radarLinkSnap.connectingSinceMs?.let { SystemClock.elapsedRealtime() - it }
    val connectingAdviceDue = connectingFor != null && connectingFor >= CONNECTING_ADVICE_AFTER_MS
    val alarmToStop = radarLinkSnap.walkAwayAlarmToStop(SystemClock.elapsedRealtime())
    // The receiver, as the notification's Dismiss, never the service: it starts
    // none once the service has stopped (`aButtonLeftOnScreenAfterTheServiceStopsStartsNone`).
    val onStopAlarm = { ctx.sendBroadcast(InternalControlReceiver.walkAwayDismissIntent(ctx)) }
    // Constructed once: HaCredentials' constructor runs the legacy-ciphertext
    // migration (AndroidKeyStore work on installs that still hold undecryptable
    // blobs), so it must not be rebuilt on every tick. Only the READ is keyed to
    // the tick - the getters go to storage each call, so this stays live when
    // credentials are saved while the screen is open.
    val haCreds = remember { HaCredentials(ctx) }
    val haConfigured = remember(tickNowMs) { haCreds.isConfigured() }
    // Gated on configured: HaHealthBus is reset before cleared credentials are
    // removed, so a send still out can record a failure after it, and an ungated
    // check would leave the hero reporting it for five minutes after HA is removed,
    // while the System row correctly reads "Not configured".
    val haErrorRecent = haConfigured &&
        ((haHealth as? HaHealth.Error)?.let { now - it.atMs < 5 * 60_000L } ?: false)
    val dashcamSlug = prefsSnap.dashcamMac?.let { mac ->
        BikeRadarService.macToSlug[mac]
            ?: BikeRadarService.macToSlug[mac.uppercase(Locale.ROOT)]
            ?: prefsSnap.dashcamDisplayName?.let { BikeRadarService.slug(it) }
    }
    val dashcamFresh = dashcamSlug?.let { slug ->
        batteryEntries[slug]?.let { batteryReadIsFresh(it.readAtMs, now) } == true
    } ?: false
    val dashcamPaired = prefsSnap.dashcamMac != null
    val dashcamOwned = prefsSnap.dashcamOwnership == DashcamOwnership.YES

    // Computed before the inputs so the hero copy and the button are decided
    // from the same ones. Split, the card can ask a question no button answers.
    val canEndRide = RadarLinkStatus.canEndRide(
        link = radarLinkSnap,
        nowMs = SystemClock.elapsedRealtime(),
        visualThresholdMs = RadarLinkCoordinator.RADAR_DROP_VISUAL_THRESHOLD_MS,
    )

    val inputs = MainStatusInputs(
        pausedUntilEpochMs = prefsSnap.pausedUntilEpochMs,
        hasBond = hasBond,
        radarFresh = radarFresh,
        radarLimited = radarLimited,
        haErrorRecent = haErrorRecent,
        dashcamOwned = dashcamOwned && dashcamPaired,
        dashcamWarnWhenOff = prefsSnap.dashcamWarnWhenOff,
        dashcamFresh = dashcamFresh,
        dashcamDisplayName = prefsSnap.dashcamDisplayName,
        serviceEnabled = prefsSnap.serviceEnabled,
        bluetoothEnabled = btEnabled,
        rideEndOfferable = canEndRide,
        missingPermission = missingPermission,
        walkAwayAlarmOn = prefsSnap.walkAwayAlarmEnabled,
        radarLeftOnAlarmOn = prefsSnap.radarLeftOnAlarmEnabled,
        radarConnecting = radarConnecting,
        connectingAdviceDue = connectingAdviceDue,
        radarPickOffered = radarPickOffered,
        pinnedOffRadarName = pinnedOffRadarName,
    )
    val statusModel = MainStatusDeriver.derive(
        inputs,
        nowMs = now,
        formatTime = {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it))
        },
    )
    val status = MainStatus(
        icon = statusModel.icon,
        tone = statusModel.tone,
        headline = stringResource(statusModel.headlineRes, *statusModel.headlineArgs.toTypedArray()),
        subtitle = statusModel.subtitleRes?.let {
            stringResource(it, *statusModel.subtitleArgs.toTypedArray())
        },
    )
    val cta = ctaFor(inputs, now, navController, ctx, prefs)

    val heroIsBtOff = status.icon == MainStatusIcon.BluetoothDisabled &&
        status.tone == MainStatusTone.Warn
    val showBtOffBanner = !btEnabled && !heroIsBtOff
    val showDashcamPrompt = prefsSnap.dashcamOwnership == DashcamOwnership.UNANSWERED

    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val devEnabledMsg = stringResource(R.string.main_toast_dev_enabled)
    val onWordmarkLongPress = {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastDevTapMs > 2_000L) devTapCount = 0
        devTapCount++
        lastDevTapMs = nowMs
        if (devTapCount >= 3 && !devUnlocked) {
            DevModeState.unlock(prefs)
            devTapCount = 0
            Toast.makeText(ctx, devEnabledMsg, Toast.LENGTH_SHORT).show()
        }
    }
    val onBtBannerTap = { ctx.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)) }
    val onSettingsClick = { navController.navigate("settings") }
    val onClosePassCardClick = { navController.navigate("ride-history") }
    val onClosePassSettingsClick = { navController.navigate("settings/close-pass") }
    val onSystemRowClick = { target: SystemRowTarget ->
        navController.navigate(systemRowRoute(target))
        Unit
    }
    val onDashcamYes = {
        prefs.dashcamOwnership = DashcamOwnership.YES
        navController.navigate("settings")
    }
    val onDashcamNo = { prefs.dashcamOwnership = DashcamOwnership.NO }
    val showBackgroundRestricted = showBackgroundRestrictedRow(backgroundRestricted, prefsSnap.serviceEnabled, missingPermission)
    val onOpenAppInfo = {
        ctx.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
    }

    val bondedNow = remember(tickNowMs, prefsSnap.radarMac) { RadarSelection.bondedForBattery(ctx, prefsSnap.radarMac) }
    val radarBattery = RadarSelection.radarBattery(batteryEntries, bondedNow, prefsSnap.radarMac)
    val dashcamBattery = dashcamSlug?.let { batteryEntries[it] }
    val haStatus = HaStatusDeriver.derive(haConfigured, haHealth)
    // eBike freshness samples elapsedRealtime() fresh on every recompose;
    // the 5 s tickNowMs above is the recompose driver, so the dot drops to
    // amber a few seconds after Flow stops streaming.
    val ebikeReceiving = eBikeDataIsFresh(ebikeLastUpdated, android.os.SystemClock.elapsedRealtime())
    val ebikeBatterySoc = ebikeSnap.batterySoc

    // Needs-attention card (bucket 3): the persisted end-of-trip feed the
    // service wrote at ride end, re-read on the 5 s tick so a ride that ends
    // while the app is open still surfaces. Live-cleared here so an item drops
    // the moment a FRESH reading shows the rider topped the device up; only a
    // fresh reading clears it (a stale/absent reading leaves it standing).
    // The rider can also dismiss any item by hand - the manual escape hatch
    // for the historical kinds, which have no live signal to clear them.
    val attentionStore = remember { AttentionStore(ctx.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE)) }
    var attentionRev by remember { mutableIntStateOf(0) }
    val persistedAttention = remember(tickNowMs, attentionRev) { attentionStore.load() }
    val attentionItems = AttentionItemsDeriver.filterUnresolved(
        persistedAttention,
        AttentionItemsDeriver.LiveState(
            radarBatteryPct = if (radarFresh) radarBattery?.pct else null,
            dashcamBatteryPct = if (dashcamFresh) dashcamBattery?.pct else null,
            ebikeSoc = if (ebikeReceiving) ebikeBatterySoc else null,
        ),
    )
    val onAttentionDismiss: (AttentionKind) -> Unit = { kind ->
        attentionStore.remove(kind)
        attentionRev++
    }

    // The status card moves up under the finger as the alarm card goes, and its
    // "I've parked" has no undo, so the second tap of a double tap on Stop the
    // alarm is dropped (`theSecondTapOfADoubleTapDoesNotReachIveParked`).
    val arriving = rememberArriving(shown = alarmToStop != null)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .settledTapsOnly(key = Unit) { !arriving.value }
            .background(br.bg)
            .systemBarsPadding(),
    ) {
        MainScreenContent(
            alarmToStop = alarmToStop,
            onStopAlarm = onStopAlarm,
            status = status,
            cta = cta,
            showBackgroundRestricted = showBackgroundRestricted,
            onOpenAppInfo = onOpenAppInfo,
            btEnabled = radioUsable(btEnabled, missingPermission),
            showBtOffBanner = showBtOffBanner,
            showDashcamPrompt = showDashcamPrompt,
            attentionItems = attentionItems,
            onAttentionDismiss = onAttentionDismiss,
            radarFresh = radarFresh,
            ebikeStage = shownEBikeStage(ebikeStage, missingPermission),
            radarLimited = radarLimited,
            radarConnecting = radarConnecting,
            hasBond = hasBond,
            dashcamOwned = dashcamOwned,
            dashcamFresh = dashcamFresh,
            dashcamPaired = dashcamPaired,
            radarBattery = radarBattery,
            dashcamBattery = dashcamBattery,
            haStatus = haStatus,
            scanning = prefsSnap.serviceEnabled,
            closePassLoggingEnabled = prefsSnap.closePassLoggingEnabled,
            closePassRangeOnly = closePassRangeOnly,
            rideStored = rideStored,
            eBikeDataEnabled = prefsSnap.eBikeDataEnabled,
            ebikeReceiving = ebikeReceiving,
            ebikeBatterySoc = ebikeBatterySoc,
            batteryLowThresholdPct = prefsSnap.batteryLowThresholdPct,
            isLandscape = isLandscape,
            onWordmarkLongPress = onWordmarkLongPress,
            onBtBannerTap = onBtBannerTap,
            onSettingsClick = onSettingsClick,
            onSystemRowClick = onSystemRowClick,
            onDashcamYes = onDashcamYes,
            onDashcamNo = onDashcamNo,
            onClosePassCardClick = onClosePassCardClick,
            onClosePassSettingsClick = onClosePassSettingsClick,
        )
    }
}

/**
 * Stateless leaf for the home screen — everything below the systemBars
 * padding box. Body owns the BLE bond / Bluetooth-enabled poller, the
 * close-pass / radar / battery flow collection, the [MainStatusDeriver]
 * call, and the dev-tap counter; this composable just renders the
 * resolved state in either portrait or landscape layout. Snapshot
 * tests render this directly without a [Prefs], a [BluetoothManager],
 * or any state buses.
 */
@Composable
internal fun MainScreenContent(
    alarmToStop: WalkAwayAlarmKind? = null,
    onStopAlarm: () -> Unit = {},
    status: MainStatus,
    cta: StatusCta?,
    showBackgroundRestricted: Boolean,
    onOpenAppInfo: () -> Unit,
    btEnabled: Boolean,
    showBtOffBanner: Boolean,
    showDashcamPrompt: Boolean,
    attentionItems: List<AttentionItem> = emptyList(),
    onAttentionDismiss: (AttentionKind) -> Unit = {},
    radarFresh: Boolean,
    ebikeStage: EBikeStage = EBikeStage.NOT_STARTED,
    radarLimited: Boolean = false,
    radarConnecting: Boolean = false,
    hasBond: Boolean,
    dashcamOwned: Boolean,
    dashcamFresh: Boolean,
    dashcamPaired: Boolean,
    radarBattery: BatteryEntry?,
    dashcamBattery: BatteryEntry?,
    haStatus: HaStatus,
    /** `Prefs.serviceEnabled`, for the System card's rows. */
    scanning: Boolean,
    closePassLoggingEnabled: Boolean,
    /** The close-pass card's distance-only state. The screen also sets it
     *  from a radar remembered while none streams
     *  (`ClosePassCardStoredRadarTest`). */
    closePassRangeOnly: Boolean = radarLimited,
    rideStored: Boolean,
    eBikeDataEnabled: Boolean = false,
    ebikeReceiving: Boolean = false,
    ebikeBatterySoc: Int? = null,
    batteryLowThresholdPct: Int = DEFAULT_BATTERY_LOW_THRESHOLD_PCT,
    isLandscape: Boolean,
    onWordmarkLongPress: () -> Unit,
    onBtBannerTap: () -> Unit,
    onSettingsClick: () -> Unit,
    onSystemRowClick: (SystemRowTarget) -> Unit,
    onDashcamYes: () -> Unit,
    onDashcamNo: () -> Unit,
    onClosePassCardClick: () -> Unit = {},
    onClosePassSettingsClick: () -> Unit = {},
) {
    if (isLandscape) {
        MainScreenLandscape(
            alarmToStop = alarmToStop,
            onStopAlarm = onStopAlarm,
            status = status,
            cta = cta,
            showBackgroundRestricted = showBackgroundRestricted,
            onOpenAppInfo = onOpenAppInfo,
            btEnabled = btEnabled,
            showBtOffBanner = showBtOffBanner,
            showDashcamPrompt = showDashcamPrompt,
            attentionItems = attentionItems,
            onAttentionDismiss = onAttentionDismiss,
            radarFresh = radarFresh,
            ebikeStage = ebikeStage,
            radarLimited = radarLimited,
            radarConnecting = radarConnecting,
            hasBond = hasBond,
            dashcamOwned = dashcamOwned,
            dashcamFresh = dashcamFresh,
            dashcamPaired = dashcamPaired,
            radarBattery = radarBattery,
            dashcamBattery = dashcamBattery,
            haStatus = haStatus,
            scanning = scanning,
            closePassLoggingEnabled = closePassLoggingEnabled,
            closePassRangeOnly = closePassRangeOnly,
            rideStored = rideStored,
            eBikeDataEnabled = eBikeDataEnabled,
            ebikeReceiving = ebikeReceiving,
            ebikeBatterySoc = ebikeBatterySoc,
            batteryLowThresholdPct = batteryLowThresholdPct,
            onWordmarkLongPress = onWordmarkLongPress,
            onBtBannerTap = onBtBannerTap,
            onSettingsClick = onSettingsClick,
            onSystemRowClick = onSystemRowClick,
            onDashcamYes = onDashcamYes,
            onDashcamNo = onDashcamNo,
            onClosePassCardClick = onClosePassCardClick,
            onClosePassSettingsClick = onClosePassSettingsClick,
        )
    } else {
        MainScreenPortrait(
            alarmToStop = alarmToStop,
            onStopAlarm = onStopAlarm,
            status = status,
            cta = cta,
            showBackgroundRestricted = showBackgroundRestricted,
            onOpenAppInfo = onOpenAppInfo,
            btEnabled = btEnabled,
            showBtOffBanner = showBtOffBanner,
            showDashcamPrompt = showDashcamPrompt,
            attentionItems = attentionItems,
            onAttentionDismiss = onAttentionDismiss,
            radarFresh = radarFresh,
            ebikeStage = ebikeStage,
            radarLimited = radarLimited,
            radarConnecting = radarConnecting,
            hasBond = hasBond,
            dashcamOwned = dashcamOwned,
            dashcamFresh = dashcamFresh,
            dashcamPaired = dashcamPaired,
            radarBattery = radarBattery,
            dashcamBattery = dashcamBattery,
            haStatus = haStatus,
            scanning = scanning,
            closePassLoggingEnabled = closePassLoggingEnabled,
            closePassRangeOnly = closePassRangeOnly,
            rideStored = rideStored,
            eBikeDataEnabled = eBikeDataEnabled,
            ebikeReceiving = ebikeReceiving,
            ebikeBatterySoc = ebikeBatterySoc,
            batteryLowThresholdPct = batteryLowThresholdPct,
            onWordmarkLongPress = onWordmarkLongPress,
            onBtBannerTap = onBtBannerTap,
            onSettingsClick = onSettingsClick,
            onSystemRowClick = onSystemRowClick,
            onDashcamYes = onDashcamYes,
            onDashcamNo = onDashcamNo,
            onClosePassCardClick = onClosePassCardClick,
            onClosePassSettingsClick = onClosePassSettingsClick,
        )
    }
}

@Composable
private fun TopBar(onWordmarkLongPress: () -> Unit) {
    val br = LocalBrColors.current
    val wordmark = stringResource(R.string.app_name)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 18.dp, start = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        BrMark(size = 26.dp)
        Text(
            text = wordmark,
            color = br.fg,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.2).sp,
            modifier = Modifier
                .combinedClickable(
                    onClick = {},
                    onLongClick = onWordmarkLongPress,
                )
                // The tap does nothing (long-press is the hidden dev-unlock
                // gesture), so clear the inherited "double-tap to activate"
                // semantics and expose just the label. Touch handling for the
                // long-press is unaffected.
                .clearAndSetSemantics { contentDescription = wordmark },
        )
    }
}

/**
 * The scroll of the column the walk-away alarm's card tops. It goes to the top
 * when there comes to be an alarm to stop, and each time the screen is come back
 * to with one, so the button is not left out of sight; between those it stays
 * where the rider scrolls it (`MainScreenStopAlarmTest`). The priority is above
 * a drag's, which would otherwise cancel the scroll for good.
 */
@Composable
private fun rememberAlarmScrollState(alarmShown: Boolean): ScrollState {
    val scroll = rememberScrollState()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner, alarmShown) {
        if (alarmShown) {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                scroll.scroll(MutatePriority.PreventUserInput) { scrollBy(-scroll.value.toFloat()) }
            }
        }
    }
    return scroll
}

@Composable
private fun MainScreenPortrait(
    alarmToStop: WalkAwayAlarmKind?,
    onStopAlarm: () -> Unit,
    status: MainStatus,
    cta: StatusCta?,
    showBackgroundRestricted: Boolean,
    onOpenAppInfo: () -> Unit,
    btEnabled: Boolean,
    showBtOffBanner: Boolean,
    showDashcamPrompt: Boolean,
    attentionItems: List<AttentionItem>,
    onAttentionDismiss: (AttentionKind) -> Unit,
    radarFresh: Boolean,
    ebikeStage: EBikeStage = EBikeStage.NOT_STARTED,
    radarLimited: Boolean = false,
    radarConnecting: Boolean = false,
    hasBond: Boolean,
    dashcamOwned: Boolean,
    dashcamFresh: Boolean,
    dashcamPaired: Boolean,
    radarBattery: BatteryEntry?,
    dashcamBattery: BatteryEntry?,
    haStatus: HaStatus,
    scanning: Boolean,
    closePassLoggingEnabled: Boolean,
    closePassRangeOnly: Boolean,
    rideStored: Boolean,
    eBikeDataEnabled: Boolean,
    ebikeReceiving: Boolean,
    ebikeBatterySoc: Int?,
    batteryLowThresholdPct: Int,
    onWordmarkLongPress: () -> Unit,
    onBtBannerTap: () -> Unit,
    onSettingsClick: () -> Unit,
    onSystemRowClick: (SystemRowTarget) -> Unit,
    onDashcamYes: () -> Unit,
    onDashcamNo: () -> Unit,
    onClosePassCardClick: () -> Unit,
    onClosePassSettingsClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberAlarmScrollState(alarmShown = alarmToStop != null)),
        ) {
            TopBar(onWordmarkLongPress = onWordmarkLongPress)
            if (alarmToStop != null) {
                WalkAwayAlarmCard(alarm = alarmToStop, onStop = onStopAlarm)
                Spacer(modifier = Modifier.height(12.dp))
            }
            if (attentionItems.isNotEmpty()) {
                AttentionCard(items = attentionItems, onDismiss = onAttentionDismiss)
                Spacer(modifier = Modifier.height(12.dp))
            }
            HeroStatusCard(status = status, cta = cta)
            Spacer(modifier = Modifier.height(12.dp))
            if (showBackgroundRestricted) {
                BackgroundRestrictedRow(onOpenAppInfo = onOpenAppInfo)
                Spacer(modifier = Modifier.height(12.dp))
            }
            if (showBtOffBanner) {
                BluetoothOffBanner(onTap = onBtBannerTap)
                Spacer(modifier = Modifier.height(12.dp))
            }
            SystemCard(
                radarFresh = radarFresh,
                ebikeStage = ebikeStage,
                radarLimited = radarLimited,
                radarConnecting = radarConnecting,
                hasBond = hasBond,
                btEnabled = btEnabled,
                dashcamOwned = dashcamOwned,
                dashcamFresh = dashcamFresh,
                dashcamPaired = dashcamPaired,
                radarBattery = radarBattery,
                dashcamBattery = dashcamBattery,
                haStatus = haStatus,
                scanning = scanning,
                ebikeEnabled = eBikeDataEnabled,
                ebikeReceiving = ebikeReceiving,
                ebikeBatterySoc = ebikeBatterySoc,
                batteryLowThresholdPct = batteryLowThresholdPct,
                onRowClick = onSystemRowClick,
            )
            Spacer(modifier = Modifier.height(12.dp))
            ClosePassStatsCard(
                loggingEnabled = closePassLoggingEnabled,
                rideStored = rideStored,
                rangeOnly = closePassRangeOnly,
                onClick = onClosePassCardClick,
                onOpenSettings = onClosePassSettingsClick,
            )
            if (showDashcamPrompt) {
                Spacer(modifier = Modifier.height(14.dp))
                DashcamPromptCard(onYes = onDashcamYes, onNo = onDashcamNo)
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
        SettingsButton(onClick = onSettingsClick)
        Spacer(modifier = Modifier.height(8.dp))
    }
}

/**
 * Two-column landscape layout balanced 48 / 52: the walk-away alarm's card when
 * shown, Hero, the background-restricted row when shown, and Close-passes stack
 * on the left; System card on the right
 * with Settings pinned under it. TopBar sits full-width above
 * both columns so card tops align. Each column scrolls on its own
 * when its cards pass the viewport.
 */
@Composable
private fun MainScreenLandscape(
    alarmToStop: WalkAwayAlarmKind?,
    onStopAlarm: () -> Unit,
    status: MainStatus,
    cta: StatusCta?,
    showBackgroundRestricted: Boolean,
    onOpenAppInfo: () -> Unit,
    btEnabled: Boolean,
    showBtOffBanner: Boolean,
    showDashcamPrompt: Boolean,
    attentionItems: List<AttentionItem>,
    onAttentionDismiss: (AttentionKind) -> Unit,
    radarFresh: Boolean,
    ebikeStage: EBikeStage = EBikeStage.NOT_STARTED,
    radarLimited: Boolean = false,
    radarConnecting: Boolean = false,
    hasBond: Boolean,
    dashcamOwned: Boolean,
    dashcamFresh: Boolean,
    dashcamPaired: Boolean,
    radarBattery: BatteryEntry?,
    dashcamBattery: BatteryEntry?,
    haStatus: HaStatus,
    scanning: Boolean,
    closePassLoggingEnabled: Boolean,
    closePassRangeOnly: Boolean,
    rideStored: Boolean,
    eBikeDataEnabled: Boolean,
    ebikeReceiving: Boolean,
    ebikeBatterySoc: Int?,
    batteryLowThresholdPct: Int,
    onWordmarkLongPress: () -> Unit,
    onBtBannerTap: () -> Unit,
    onSettingsClick: () -> Unit,
    onSystemRowClick: (SystemRowTarget) -> Unit,
    onDashcamYes: () -> Unit,
    onDashcamNo: () -> Unit,
    onClosePassCardClick: () -> Unit,
    onClosePassSettingsClick: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
    ) {
        // Full-width top bar so the wordmark sits at the head of the
        // app screen, and so the Hero + System card tops align in a
        // single horizontal line below it.
        TopBar(onWordmarkLongPress = onWordmarkLongPress)
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(0.48f)
                    .fillMaxHeight()
                    .verticalScroll(rememberAlarmScrollState(alarmShown = alarmToStop != null)),
            ) {
                if (alarmToStop != null) {
                    WalkAwayAlarmCard(alarm = alarmToStop, onStop = onStopAlarm)
                    Spacer(modifier = Modifier.height(12.dp))
                }
                if (attentionItems.isNotEmpty()) {
                    AttentionCard(items = attentionItems, onDismiss = onAttentionDismiss)
                    Spacer(modifier = Modifier.height(12.dp))
                }
                HeroStatusCard(status = status, cta = cta)
                Spacer(modifier = Modifier.height(12.dp))
                if (showBackgroundRestricted) {
                    BackgroundRestrictedRow(onOpenAppInfo = onOpenAppInfo)
                    Spacer(modifier = Modifier.height(12.dp))
                }
                ClosePassStatsCard(
                    loggingEnabled = closePassLoggingEnabled,
                    rideStored = rideStored,
                    rangeOnly = closePassRangeOnly,
                    onClick = onClosePassCardClick,
                    onOpenSettings = onClosePassSettingsClick,
                )
                if (showBtOffBanner) {
                    Spacer(modifier = Modifier.height(12.dp))
                    BluetoothOffBanner(onTap = onBtBannerTap)
                }
                if (showDashcamPrompt) {
                    Spacer(modifier = Modifier.height(12.dp))
                    DashcamPromptCard(onYes = onDashcamYes, onNo = onDashcamNo)
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
            Column(
                modifier = Modifier
                    .weight(0.52f)
                    .fillMaxHeight(),
            ) {
                // The card scrolls above Settings, which so keeps its full
                // height (`MainScreenLandscapeSettingsTest`).
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                ) {
                    SystemCard(
                        radarFresh = radarFresh,
                        radarLimited = radarLimited,
                        radarConnecting = radarConnecting,
                        hasBond = hasBond,
                        btEnabled = btEnabled,
                        dashcamOwned = dashcamOwned,
                        dashcamFresh = dashcamFresh,
                        dashcamPaired = dashcamPaired,
                        radarBattery = radarBattery,
                        dashcamBattery = dashcamBattery,
                        haStatus = haStatus,
                        scanning = scanning,
                        ebikeStage = ebikeStage,
                        ebikeEnabled = eBikeDataEnabled,
                        ebikeReceiving = ebikeReceiving,
                        ebikeBatterySoc = ebikeBatterySoc,
                        batteryLowThresholdPct = batteryLowThresholdPct,
                        onRowClick = onSystemRowClick,
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                SettingsButton(onClick = onSettingsClick)
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

// ── Hero status card ─────────────────────────────────────────────────

internal data class StatusCta(val label: String, val onClick: () -> Unit)

/** Internal rather than private so the branch that offers End ride can be
 *  driven directly: it is a wiring decision, and the only alternative is
 *  standing up the whole screen with its buses and lifecycle pollers. */
@Composable
internal fun ctaFor(
    inputs: MainStatusInputs,
    nowMs: Long,
    navController: NavController,
    ctx: Context,
    prefs: Prefs,
): StatusCta? = when {
    // Pinned with the Grant route below by MainScreenStartCtaTest.
    !inputs.serviceEnabled -> StatusCta(stringResource(R.string.main_cta_start_scanning)) {
        startScanning(ctx, prefs, navController)
    }

    // Asked of the card itself, which places Notifications low in its order:
    // a second copy of that ranking here could put the button on a card that
    // does not mention the permission, or hide "I've parked" behind it.
    MainStatusDeriver.derive(inputs, nowMs) { "" }.headlineRes == R.string.main_status_permissions_title ->
        StatusCta(stringResource(R.string.main_cta_grant_permissions)) { navController.navigate("settings/permissions") }

    nowMs < inputs.pausedUntilEpochMs ->
        StatusCta(stringResource(R.string.main_cta_resume)) { prefs.pausedUntilEpochMs = 0L }

    !inputs.bluetoothEnabled -> StatusCta(
        label = stringResource(R.string.main_cta_turn_on_bluetooth),
        onClick = { ctx.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)) },
    )

    !inputs.hasBond -> StatusCta(
        label = stringResource(R.string.main_cta_pair),
        onClick = {
            if (inputs.radarPickOffered) {
                navController.navigate(systemRowRoute(SystemRowTarget.RADAR))
            } else {
                ctx.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS))
            }
        },
    )

    // The radar is down in a session that had one, so the app cannot tell
    // "off because I finished" from "off because it broke". This is the
    // rider saying which, and it is the same declaration a Bosch lock
    // makes for an eBike rider.
    //
    // A mis-tap is cheap ONLY where the radar comes back, because that is
    // what spends the declaration. On a flat radar battery no reconnect
    // comes, the control withholds itself once used, and there is no undo,
    // so for a rider with no eBike the drop alert stays off for the rest of
    // the session; an eBike riding run that begins after the tap spends it.
    // Do not widen the gate on the strength of the cheap case.
    //
    // The freshness term is what makes this branch agree with the hero,
    // which offers the parked question only from its stale-radar block.
    // Stated here so neither surface depends on the link controller's
    // connect and teardown ordering, nor on two unrelated constants in
    // separate files agreeing. Pinned by
    // MainScreenEndRideCtaTest.aRadarStillReadingLiveIsNeverOfferedTheControl.
    inputs.rideEndOfferable && !inputs.radarFresh -> StatusCta(
        label = stringResource(R.string.main_cta_parked),
        onClick = {
            ContextCompat.startForegroundService(ctx, BikeRadarService.endRideIntent(ctx))
        },
    )

    // Asked of the card, like Grant above, so it sits wherever the card ranks
    // it. Opens the radar screen, whose chooser offers the named radar back;
    // never a one-tap pin, since the named radar may be a spare.
    MainStatusDeriver.derive(inputs, nowMs) { "" }.headlineRes == R.string.main_status_wrong_pin_title ->
        StatusCta(stringResource(R.string.main_cta_choose_radar)) { navController.navigate(systemRowRoute(SystemRowTarget.RADAR)) }

    // Dashcam-off Warn: no CTA per DEC-002.
    // Live + good / Live + HA down / Waiting: no CTA.
    else -> null
}

/** Start scanning, on the home screen and on the Radar page: chooses
 *  scanning again, and opens Permissions where the service cannot start. */
internal fun startScanning(ctx: Context, prefs: Prefs, navController: NavController) {
    prefs.serviceEnabled = true
    if (!ServiceAutoStart.startIfAllowed(ctx, prefs)) navController.navigate("settings/permissions")
}

// ── Settings button ──────────────────────────────────────────────────

@Composable
private fun SettingsButton(onClick: () -> Unit) {
    val br = LocalBrColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(br.bgElev1)
            .border(1.dp, br.hairline, RoundedCornerShape(10.dp))
            .combinedClickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = null,
                tint = br.fg,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(R.string.common_settings),
                color = br.fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

// ── BLE helpers, shared by the home and Settings screens ─────────────

/**
 * Does this bike have a radar to talk to? The same question
 * [RadarSelection.shouldLinkRadar] answers when it decides whether to stream,
 * so no surface can report "Not paired" about a radar that is delivering,
 * apart from an empty paired-list read ([RadarSelection.hasLinkableRadar]).
 */
internal fun radarIsSelected(ctx: Context, chosenMac: String?): Boolean = RadarSelection.hasLinkableRadar(RadarSelection.bondedDevices(ctx), chosenMac)

/** The paired devices the radar screen offers to pick as the radar. Home's
 *  Pair opens that screen only when this is not empty, so it never sends the
 *  rider to a screen with nothing to pick (`MainScreenPairCtaTest`). */
internal fun radarHatchDevices(
    allBonded: List<RadarSelection.BondedRadar>,
    dashcamMac: String?,
): List<RadarSelection.BondedRadar> = RadarSelection.unlistedDevices(
    allBonded,
    listOf(dashcamMac, RadarSelection.eBikeMac(allBonded)),
)

/**
 * Whether the device rows may treat the radio as usable: Bluetooth on and
 * Nearby devices granted. Without Bluetooth connect the bonded list reads
 * empty, so the radar and dashcam rows read it as they read Bluetooth off
 * ("Not paired"), the eBike row names the permission ([shownEBikeStage]), and
 * the home card names the cause. Every screen that classifies a device link asks
 * this, so a row and the screen it opens cannot disagree
 * (`NearbyDeniedScreensAgreeTest`). Bluetooth-off banners read the adapter
 * alone, except on Settings home, where the Nearby devices card takes the
 * banner's place (`SettingsHomeRadioTest`).
 */
internal fun radioUsable(bluetoothOn: Boolean, missing: MissingPermission?): Boolean = bluetoothOn && missing != MissingPermission.NEARBY_DEVICES

/** The paired list, and whether it could be read: an empty one that was not
 *  says nothing about pairing ([radioUsable]). */
internal fun readPairedList(ctx: Context): Pair<List<RadarSelection.BondedRadar>, Boolean> {
    val (listed, bluetoothOn) = RadarSelection.bondedDevicesAndRadio(ctx)
    return listed to radioUsable(bluetoothOn, Permissions.missingForService(ctx))
}

/**
 * Whether home shows the row saying Android's battery setting can stop the
 * alerts mid-ride. [restricted] is [ActivityManager.isBackgroundRestricted],
 * which reads the app-op the battery setting writes, so it does not read false
 * just because the app is in front. Hidden after Stop scanning, with nothing to stop, and
 * without Nearby devices, whose own card comes first
 * (`BackgroundRestrictedGateTest`).
 */
internal fun showBackgroundRestrictedRow(restricted: Boolean, scanning: Boolean, missing: MissingPermission?): Boolean = restricted && scanning && missing != MissingPermission.NEARBY_DEVICES

internal fun isBackgroundRestricted(ctx: Context): Boolean = ctx.applicationContext.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true

/** The eBike stage to show. The service publishes NOT_PERMITTED only once it
 *  runs, and the app does not start it without Nearby devices, so the bus
 *  alone would say "Waiting for Flow" and send the rider to Flow. */
internal fun shownEBikeStage(busStage: EBikeStage, missing: MissingPermission?): EBikeStage = if (missing == MissingPermission.NEARBY_DEVICES) EBikeStage.NOT_PERMITTED else busStage

internal fun bluetoothIsOn(ctx: Context): Boolean = try {
    val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    mgr?.adapter?.isEnabled == true
} catch (_: Throwable) {
    false
}
