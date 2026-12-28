// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.AttentionItem
import es.jjrh.bikeradar.AttentionKind
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.ClosePassStateBus
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.WalkAwayAlarmKind
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the full home-screen chrome - [MainScreenContent].
 * Complements [MainScreenSnapshotTest] (which covers individual cards
 * - HeroStatusCard, SystemCard) by exercising the surrounding layout
 * (ClosePassStatsCard among it) at full portrait resolution.
 *
 * Variants picked from the user-visible state space:
 *  - idle: radar live, dashcam paired, HA healthy
 *  - paused: pausedUntilEpochMs > now -> Paused status + Resume CTA
 *  - dashcamWarning: dashcam off with its overlay warning on
 *  - bluetoothOff: Bluetooth off: the card says so, with no strip under it
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class MainScreenContentSnapshotTest {

    private val radarBattery = BatteryEntry(
        slug = "tail_unit_8",
        name = "Tail Unit 8",
        pct = 78,
        readAtMs = 0L,
    )

    private val dashcamBattery = BatteryEntry(
        slug = "front_cam",
        name = "Front cam",
        pct = 64,
        readAtMs = 0L,
    )

    private val radarLive = MainStatus(
        icon = MainStatusIcon.CheckCircle,
        tone = MainStatusTone.Good,
        headline = "Radar live",
        subtitle = "Dashcam on",
    )

    /** [ClosePassStateBus] is a process-wide singleton; reset it before every
     *  test so a variant that seeds a session count (fullShowcase) can't bleed
     *  into another variant's golden. */
    @Before
    fun resetClosePassBus() {
        ClosePassStateBus.reset()
    }

    /** Mirrors the production body's outer Box so the systemBars-padded
     *  background fills the whole snapshot, matching what the user sees. */
    @Composable
    private fun MainShell(content: @Composable () -> Unit) {
        val br = LocalBrColors.current
        Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
            content()
        }
    }

    /** The home screen with a live radar, a dashcam and Home Assistant; each
     *  picture names only what differs. */
    @Composable
    private fun Home(
        status: MainStatus = radarLive,
        cta: StatusCta? = null,
        showBackgroundRestricted: Boolean = false,
        btEnabled: Boolean = true,
        radarFresh: Boolean = true,
        radarLimited: Boolean = false,
        hasBond: Boolean = true,
        dashcamFresh: Boolean = true,
        radarBattery: BatteryEntry? = this.radarBattery,
        dashcamBattery: BatteryEntry? = this.dashcamBattery,
        haStatus: HaStatus = HaStatus.READY,
        eBikeDataEnabled: Boolean = false,
        ebikeStage: EBikeStage = EBikeStage.NOT_STARTED,
        ebikeReceiving: Boolean = false,
        ebikeBatterySoc: Int? = null,
        closePassLoggingEnabled: Boolean = false,
        rideStored: Boolean = false,
        isLandscape: Boolean = false,
        alarmToStop: WalkAwayAlarmKind? = null,
        attentionItems: List<AttentionItem> = emptyList(),
    ) {
        MainShell {
            MainScreenContent(
                scanning = true,
                alarmToStop = alarmToStop,
                status = status,
                cta = cta,
                showBackgroundRestricted = showBackgroundRestricted,
                onOpenAppInfo = {},
                btEnabled = btEnabled,
                showBtOffBanner = false,
                showDashcamPrompt = false,
                attentionItems = attentionItems,
                radarFresh = radarFresh,
                radarLimited = radarLimited,
                ebikeStage = ebikeStage,
                hasBond = hasBond,
                dashcamOwned = true,
                dashcamFresh = dashcamFresh,
                dashcamPaired = true,
                radarBattery = radarBattery,
                dashcamBattery = dashcamBattery,
                haStatus = haStatus,
                eBikeDataEnabled = eBikeDataEnabled,
                ebikeReceiving = ebikeReceiving,
                ebikeBatterySoc = ebikeBatterySoc,
                closePassLoggingEnabled = closePassLoggingEnabled,
                rideStored = rideStored,
                isLandscape = isLandscape,
                onWordmarkLongPress = {},
                onBtBannerTap = {},
                onSettingsClick = {},
                onSystemRowClick = {},
                onDashcamYes = {},
                onDashcamNo = {},
            )
        }
    }

    private fun capture(content: @Composable () -> Unit) = captureRoboImage { SnapshotTheme { content() } }

    @Test
    fun idle() = capture { Home() }

    // A range-only radar must not show the green "Live" of a healthy one,
    // since it gives no urgent warning.
    @Test
    fun radarLimitedSource() = capture {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.Warning,
                tone = MainStatusTone.Warn,
                headline = "Radar live, distance only",
                subtitle = "No urgent warning from this radar",
            ),
            radarLimited = true,
        )
    }

    // The eBike row must name the app's OWN precondition - no bike paired -
    // rather than blaming a third-party app for it. Portrait; the landscape
    // variant below is a separate call site and needs its own golden.
    @Test
    fun ebikeNotPaired() = capture {
        Home(eBikeDataEnabled = true, ebikeStage = EBikeStage.NO_BONDED_BIKE)
    }

    // The same state in LANDSCAPE, which is a separate SystemCard call site.
    // Without this golden the stage can be dropped from that call and nothing
    // fails: the row falls back to the parameter's default and every other
    // test renders the default anyway. That is how it came to say "Waiting for
    // Flow" in one orientation and the truth in the other.
    @Test
    @Config(qualifiers = "w915dp-h369dp-land-xxhdpi")
    fun ebikeNotPairedLandscape() = capture {
        Home(eBikeDataEnabled = true, ebikeStage = EBikeStage.NO_BONDED_BIKE, isLandscape = true)
    }

    // Landscape has its own SystemCard call site. The Spanish distance-only
    // hint, with no figure, in the narrow landscape column.
    @Test
    @Config(qualifiers = "es-w915dp-h369dp-land-xxhdpi")
    fun radarLimitedSourceLandscapeEs() = capture {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.Warning,
                tone = MainStatusTone.Warn,
                headline = stringResource(R.string.main_status_limited_title),
                subtitle = stringResource(R.string.main_status_limited_sub),
            ),
            radarLimited = true,
            closePassLoggingEnabled = true,
            isLandscape = true,
        )
    }

    @Test
    fun fullShowcase() {
        // The README main-screen shot: every accessory connected (radar,
        // dashcam, eBike, Home Assistant) with battery levels, AND close-pass
        // counting live with a few passes logged this ride - the full feature
        // set in one frame.
        ClosePassStateBus.increment(3)
        capture {
            Home(eBikeDataEnabled = true, ebikeReceiving = true, ebikeBatterySoc = 80, closePassLoggingEnabled = true)
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun fullShowcaseEs() {
        // Spanish twin of fullShowcase - the "En español" README shot.
        ClosePassStateBus.increment(3)
        capture {
            Home(
                status = MainStatus(
                    icon = MainStatusIcon.CheckCircle,
                    tone = MainStatusTone.Good,
                    headline = stringResource(R.string.main_status_live_title),
                    subtitle = stringResource(R.string.main_status_live_dashcam_on_sub),
                ),
                eBikeDataEnabled = true,
                ebikeReceiving = true,
                ebikeBatterySoc = 80,
                closePassLoggingEnabled = true,
            )
        }
    }

    // Counting off with a ride on file: the whole card leads to history, and
    // the line about counting is plain text in it.
    @Test
    fun rideStoredCountingOff() = capture { Home(rideStored = true) }

    @Test
    fun paused() = capture {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.PauseCircle,
                tone = MainStatusTone.Neutral,
                headline = stringResource(R.string.main_status_paused_title, "18:30"),
                subtitle = stringResource(R.string.main_status_paused_sub),
            ),
            cta = StatusCta(label = stringResource(R.string.main_cta_resume), onClick = {}),
            radarFresh = false,
            dashcamFresh = false,
            radarBattery = null,
            dashcamBattery = null,
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun radarDownWithParkedOfferedEs() {
        // The only state the parked declaration is offered in: the radar has
        // been down past the banner threshold in a session that had one.
        // Rendered because the control suppresses a safety cue, in Spanish,
        // whose title runs longer than the English.
        //
        // The deriver never returns Warning/Warn here, so a fixture that builds
        // one is a picture of a screen the app cannot render. What pins the
        // icon and tone is `offeringParkedDoesNotRepaintTheCard`, not this
        // golden, which only shows what the chosen values look like.
        capture {
            Home(
                status = MainStatus(
                    icon = MainStatusIcon.Sensors,
                    tone = MainStatusTone.Neutral,
                    headline = stringResource(R.string.main_status_ride_over_title),
                    subtitle = stringResource(R.string.main_status_ride_over_sub),
                ),
                cta = StatusCta(label = stringResource(R.string.main_cta_parked), onClick = {}),
                radarFresh = false,
                dashcamFresh = false,
                closePassLoggingEnabled = true,
            )
        }
    }

    @Test
    fun dashcamWarning() = capture {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.Warning,
                tone = MainStatusTone.Warn,
                headline = stringResource(R.string.main_status_dashcam_off_title),
                subtitle = stringResource(R.string.main_status_dashcam_off_sub, "Front cam"),
            ),
            dashcamFresh = false,
            dashcamBattery = null,
        )
    }

    @Test
    fun bluetoothOff() = capture {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.BluetoothDisabled,
                tone = MainStatusTone.Warn,
                headline = stringResource(R.string.main_status_bt_off_title),
                subtitle = stringResource(R.string.main_status_bt_off_sub),
            ),
            cta = StatusCta(label = stringResource(R.string.main_cta_turn_on_bluetooth), onClick = {}),
            // No Bluetooth-off strip: the hero IS the Bluetooth-off card here,
            // and production never shows both.
            btEnabled = false,
            radarFresh = false,
            // hasBond FALSE with the radio off, because that is the only pair
            // hardware produces: getBondedDevices returns an empty set while
            // the adapter is down, so the app cannot know a radar is bonded.
            // Robolectric's shadow ignores adapter state, so nothing else here
            // would have caught the impossible combination.
            hasBond = false,
            dashcamFresh = false,
            radarBattery = null,
            dashcamBattery = null,
            haStatus = HaStatus.UNREACHABLE,
        )
    }

    // The background-restricted row under a live hero: it shows while the
    // radar streams, since Android stops the service once the rider leaves
    // the app. Each orientation is its own call site.
    @Composable
    private fun BackgroundRestrictedShowcase(isLandscape: Boolean) {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.CheckCircle,
                tone = MainStatusTone.Good,
                headline = stringResource(R.string.main_status_live_title),
                subtitle = stringResource(R.string.main_status_live_dashcam_on_sub),
            ),
            showBackgroundRestricted = true,
            closePassLoggingEnabled = true,
            isLandscape = isLandscape,
        )
    }

    @Test
    fun backgroundRestricted() = capture { BackgroundRestrictedShowcase(isLandscape = false) }

    // In a landscape window, as a mounted phone shows the home screen.
    @Test
    @Config(qualifiers = "es-w915dp-h369dp-land-xxhdpi")
    fun backgroundRestrictedLandscapeEs() = capture { BackgroundRestrictedShowcase(isLandscape = true) }

    // The longest Spanish notifications warning, in the narrow landscape
    // column.
    @Test
    @Config(qualifiers = "es-w915dp-h369dp-land-xxhdpi")
    fun notificationsMissingWithAlarmLandscapeEs() = capture {
        Home(
            status = MainStatus(
                icon = MainStatusIcon.Warning,
                tone = MainStatusTone.Warn,
                headline = stringResource(R.string.main_status_permissions_title),
                subtitle = stringResource(R.string.main_status_permissions_notifications_alarm_sub),
            ),
            cta = StatusCta(label = stringResource(R.string.main_cta_grant_permissions), onClick = {}),
            isLandscape = true,
        )
    }

    // The walk-away alarm's card, above the attention items a finished ride
    // leaves and the parked question. Each orientation is its own call site.
    @Composable
    private fun StopAlarmShowcase(alarm: WalkAwayAlarmKind, isLandscape: Boolean) {
        Home(
            alarmToStop = alarm,
            status = MainStatus(
                icon = MainStatusIcon.Sensors,
                tone = MainStatusTone.Neutral,
                headline = stringResource(R.string.main_status_ride_over_title),
                subtitle = stringResource(R.string.main_status_ride_over_sub),
            ),
            cta = StatusCta(label = stringResource(R.string.main_cta_parked), onClick = {}),
            attentionItems = listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 12)),
            radarFresh = false,
            radarBattery = null,
            closePassLoggingEnabled = true,
            rideStored = true,
            isLandscape = isLandscape,
        )
    }

    @Test
    fun stopAlarm() = capture { StopAlarmShowcase(WalkAwayAlarmKind.DASHCAM, isLandscape = false) }

    // The longest Spanish title, in the narrow landscape column.
    @Test
    @Config(qualifiers = "es-w915dp-h369dp-land-xxhdpi")
    fun stopAlarmLandscapeEs() = capture { StopAlarmShowcase(WalkAwayAlarmKind.RADAR_AND_DASHCAM, isLandscape = true) }

    /** The home rows after Stop scanning, in Polish at twice the text size,
     *  with an eBike frame that landed late: its row is dimmed, with an amber
     *  dot and no figure. */
    @Test
    @Config(qualifiers = "pl-w411dp-h891dp-xxhdpi")
    fun stoppedRowsAfterALateFrameLargeTextPl() {
        RuntimeEnvironment.setFontScale(2f)
        capture {
            SystemCard(
                radarFresh = false,
                ebikeStage = EBikeStage.RECEIVING,
                hasBond = true,
                btEnabled = true,
                dashcamOwned = true,
                dashcamFresh = false,
                dashcamPaired = true,
                radarBattery = radarBattery,
                dashcamBattery = dashcamBattery,
                haStatus = HaStatus.READY,
                ebikeEnabled = true,
                ebikeReceiving = true,
                ebikeBatterySoc = 55,
                scanning = false,
                onRowClick = {},
            )
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun stopAlarmEs() = capture { StopAlarmShowcase(WalkAwayAlarmKind.RADAR_AND_DASHCAM, isLandscape = false) }
}
