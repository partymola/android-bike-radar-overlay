// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the Alerts screen, rendering the stateless
 * [SettingsRadarContent] leaf with production default values.
 *
 * [defaults] locks the top of the screen, the Alerts section down to the
 * Overlay heading, at the standard viewport; the Overlay section's controls
 * show in the taller goldens below. The side picker's dialog is
 * [SettingsRadarSidePickerSnapshotTest]'s. The close-pass section sits below
 * that fold, so [closePassSectionNoHa] / [closePassSectionWithHa] render at
 * a taller viewport to pin the "Count close passes" toggle - its title, both
 * subtitle branches (standalone vs the "...and sent to Home Assistant"
 * variant), and that it is enabled regardless of HA. Logging stays off there so
 * the nested slider stack stays collapsed; [closePassSectionLoggingOn] and
 * [closePassSectionLoggingOnEs] render it open.
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsRadarSnapshotTest {

    @Test
    fun defaults() {
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false) }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun defaultsEs() {
        // Spanish runs 15-30% longer than English and the tightest surfaces
        // here are the slider titles, which share their row with a value.
        // Nothing else rendered this screen in es, so the copy rules' "check
        // the es golden for clipping" had no golden to check.
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false) }
        }
    }

    @Test
    @Config(qualifiers = "w448dp-h3500dp-xxhdpi")
    fun closePassSectionNoHa() {
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false) }
        }
    }

    @Test
    @Config(qualifiers = "w448dp-h3500dp-xxhdpi")
    fun closePassSectionWithHa() {
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = true) }
        }
    }

    @Test
    // Taller than the en siblings on purpose: Spanish runs long enough that
    // their h3500dp cuts the danger zone off, so a golden added to catch es
    // overflow would stop covering the last section on the screen.
    @Config(qualifiers = "es-w448dp-h3700dp-xxhdpi")
    fun closePassSectionEs() {
        // The es toggle title is the longest string on this screen, and the
        // section header roughly doubled when the concept was renamed. The
        // other two close-pass goldens are en only, so nothing rendered
        // either one in Spanish.
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false) }
        }
    }

    @Test
    @Config(qualifiers = "w448dp-h4000dp-xxhdpi")
    fun closePassSectionLoggingOn() {
        // Logging on opens the nested sliders, whose helpers state the
        // close-pass gates.
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false, closePassLogging = true) }
        }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h4200dp-xxhdpi")
    fun closePassSectionLoggingOnEs() {
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false, closePassLogging = true) }
        }
    }

    // The row that takes the Do Not Disturb row's place under the walk-away
    // alarm's switch, below the fold of [defaults].
    @Test
    @Config(qualifiers = "w448dp-h2400dp-xxhdpi")
    fun walkAwayNotificationsOff() {
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false, walkAwayNotificationShows = false) }
        }
    }

    @Test
    fun closingCeilingSet() {
        // The defaults render the last stop, a label; a set ceiling reads as a
        // speed.
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false, closingCeiling = 35) }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun closingCeilingSetEs() {
        captureRoboImage {
            UiTheme { RadarContent(haConfigured = false, closingCeiling = 35) }
        }
    }

    @Composable
    private fun RadarContent(
        haConfigured: Boolean,
        closingCeiling: Int? = null,
        closePassLogging: Boolean = false,
        walkAwayNotificationShows: Boolean = true,
    ) {
        SettingsRadarContent(
            walkAwayNotificationShows = walkAwayNotificationShows,
            navController = rememberNavController(),
            haConfigured = haConfigured,
            serviceEnabled = true,
            alertVol = 50,
            onAlertVolChange = {},
            onAlertVolFinished = {},
            alertDist = 20,
            onAlertDistChange = {},
            onAlertDistFinished = {},
            visualDist = 50,
            onVisualDistChange = {},
            onVisualDistFinished = {},
            overlayOpacity = 1.0f,
            onOverlayOpacityChange = {},
            onOverlayOpacityFinished = {},
            overlayHeight = 100,
            onOverlayHeightChange = {},
            onOverlayHeightFinished = {},
            fadeDistant = true,
            onFadeDistantChange = {},
            overlayOnLeft = false,
            onOverlaySideClick = {},
            overlayNarrow = false,
            onOverlayNarrowChange = {},
            adaptive = true,
            onAdaptiveChange = {},
            urgentLowSpeed = true,
            onUrgentLowSpeedChange = {},
            turnAware = true,
            onTurnAwareChange = {},
            batteryThreshold = 20,
            onBatteryThresholdChange = {},
            onBatteryThresholdFinished = {},
            batteryShowLabels = false,
            onBatteryShowLabelsChange = {},
            closePassLogging = closePassLogging,
            onClosePassLoggingChange = {},
            closePassEmitMinX = 1.0f,
            onClosePassEmitMinXChange = {},
            onClosePassEmitMinXFinished = {},
            closePassRiderFloor = 15,
            onClosePassRiderFloorChange = {},
            onClosePassRiderFloorFinished = {},
            closePassClosingFloor = 6,
            onClosePassClosingFloorChange = {},
            onClosePassClosingFloorFinished = {},
            radarLongOfflineThreshold = 30,
            onRadarLongOfflineThresholdChange = {},
            onRadarLongOfflineThresholdFinished = {},
            radarLongOfflineCap = 30,
            onRadarLongOfflineCapChange = {},
            onRadarLongOfflineCapFinished = {},
            showNoRadarWarning = true,
            noRadarWarning = true,
            onNoRadarWarningChange = {},
            bannerPersistent = false,
            onBannerPersistentChange = {},
            radarLeftOnAlarm = true,
            onRadarLeftOnAlarmChange = {},
            walkAwayCanBypassDnd = false,
            onWalkAwayDndClick = {},
            onStopScanningClick = {},
            // Literal, not the production constant: a fixture reading the
            // constant would render whatever it becomes, so the golden could
            // not catch the shipped default changing.
            urgentMargin = 1.5f,
            onUrgentMarginChange = {},
            onUrgentMarginFinished = {},
            closingCeiling = closingCeiling,
            onClosingCeilingChange = {},
            onClosingCeilingFinished = {},
        )
    }
}
