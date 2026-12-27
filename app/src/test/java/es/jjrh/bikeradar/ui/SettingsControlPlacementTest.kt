// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Each alert, overlay and timing control is on one settings screen, and only one. */
@RunWith(RobolectricTestRunner::class)
class SettingsControlPlacementTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
        // So the Do Not Disturb row shows.
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        // So the Overlay screen carries no permission card.
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        prefs.closePassLoggingEnabled = true
    }

    private val places = mapOf(
        "Alerts" to listOf(
            "Alert volume",
            "Alert distance",
            "Urgent warning clearance",
            "Fastest approach to warn about",
            "Urgent warning at low speed",
            "Hold the all-clear in corners",
            "Alert sounds",
            "Warn when riding without the radar",
        ),
        "Overlay" to listOf(
            "Visual distance",
            "Overlay dimmer",
            "Overlay height",
            "Distant vehicles",
            "Screen side",
            "Width",
            "Adaptive alert colours",
            "Keep the drop warning on screen",
            "Low-battery threshold",
            "Low-battery mark",
        ),
        "Close passes" to listOf(
            "Count close passes",
            "Lateral clearance threshold",
            "Minimum rider speed",
            "Minimum closing speed",
        ),
        "Radar" to listOf(
            "Alert if the radar is still on",
            "Show during Do Not Disturb",
            "Stop scanning",
        ),
        "Advanced" to listOf(
            "End a ride after the radar has been off for",
            "Count as parked after",
            "Parked reconnect interval",
        ),
    )

    private val screens: List<Pair<String, @Composable () -> Unit>> = listOf(
        "Alerts" to { SettingsRadarBody(rememberNavController(), prefs) },
        "Overlay" to { SettingsOverlayBody(rememberNavController(), prefs) },
        "Close passes" to { SettingsClosePassBody(rememberNavController(), prefs) },
        "Radar" to { SettingsRadarDevice(rememberNavController(), prefs) },
        "Advanced" to { SettingsAdvancedBody(rememberNavController(), prefs) },
    )

    @Test
    fun everyControlIsOnItsOwnScreenAndNoOther() {
        var shown by mutableIntStateOf(0)
        composeRule.setContent { key(shown) { UiTheme { screens[shown].second() } } }
        val found = places.keys.associateWith { mutableListOf<String>() }
        screens.forEachIndexed { i, (screen, _) ->
            composeRule.runOnIdle { shown = i }
            composeRule.waitForIdle()
            places.values.flatten().forEach { title ->
                repeat(composeRule.onAllNodesWithText(title).fetchSemanticsNodes().size) { found.getValue(screen) += title }
            }
        }
        assertEquals(places.mapValues { it.value.sorted() }, found.mapValues { it.value.sorted() })
    }

    @Test
    fun theAlertsVolumeSliderFollowsAVolumeSetElsewhere() {
        composeRule.setContent { UiTheme { SettingsRadarBody(rememberNavController(), prefs) } }
        composeRule.waitForIdle()

        composeRule.runOnIdle { prefs.alertVolume = 37 }
        composeRule.waitForIdle()

        val slider = composeRule.onNodeWithText("Alert volume").fetchSemanticsNode()
        assertEquals("37%", slider.config[SemanticsProperties.StateDescription])
    }
}
