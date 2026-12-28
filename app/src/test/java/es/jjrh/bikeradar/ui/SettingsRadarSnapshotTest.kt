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
            UiTheme { RadarContent() }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun defaultsEs() {
        // Spanish runs 15-30% longer than English and the tightest surfaces
        // here are the slider titles, which share their row with a value.
        captureRoboImage {
            UiTheme { RadarContent() }
        }
    }

    // Tall enough to reach the Alert sounds row at the end.
    @Test
    @Config(qualifiers = "w448dp-h1300dp-xxhdpi")
    fun wholeScreen() {
        captureRoboImage {
            UiTheme { RadarContent() }
        }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h1300dp-xxhdpi")
    fun wholeScreenEs() {
        captureRoboImage {
            UiTheme { RadarContent() }
        }
    }

    @Test
    fun closingCeilingSet() {
        // The defaults render the last stop, a label; a set ceiling reads as a
        // speed.
        captureRoboImage {
            UiTheme { RadarContent(closingCeiling = 35) }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun closingCeilingSetEs() {
        captureRoboImage {
            UiTheme { RadarContent(closingCeiling = 35) }
        }
    }

    // With no eBike the turn switch ends its card, with no divider under it.
    @Test
    @Config(qualifiers = "w448dp-h1300dp-xxhdpi")
    fun noEBike() {
        captureRoboImage {
            UiTheme { RadarContent(showNoRadarWarning = false) }
        }
    }

    @Test
    fun distanceOnlyRadar() {
        captureRoboImage {
            UiTheme { RadarContent(distanceOnly = true) }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun distanceOnlyRadarEs() {
        captureRoboImage {
            UiTheme { RadarContent(distanceOnly = true) }
        }
    }

    @Test
    @Config(qualifiers = "+pl")
    fun distanceOnlyRadarPl() {
        captureRoboImage {
            UiTheme { RadarContent(distanceOnly = true) }
        }
    }

    @Composable
    private fun RadarContent(closingCeiling: Int? = null, showNoRadarWarning: Boolean = true, distanceOnly: Boolean = false) {
        SettingsRadarContent(
            navController = rememberNavController(),
            distanceOnly = distanceOnly,
            alertVol = 50,
            onAlertVolChange = {},
            onAlertVolFinished = {},
            alertDist = 20,
            onAlertDistChange = {},
            onAlertDistFinished = {},
            urgentLowSpeed = true,
            onUrgentLowSpeedChange = {},
            turnAware = true,
            onTurnAwareChange = {},
            radarLongOfflineCap = 30,
            showNoRadarWarning = showNoRadarWarning,
            noRadarWarning = true,
            onNoRadarWarningChange = {},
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
