// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The line under each light on Settings → Light auto-mode saying how long a
 * mode set with the light's own button lasts.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsLightsHoldLineTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    private val radarLine = "until the radar has been off for"
    private val dashcamLine = "until the dashcam has been off for"

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            radarLightAutoModeEnabled = true
            autoLightModeEnabled = true
        }
    }

    private fun show() {
        composeRule.setContent { SettingsLights(rememberNavController(), prefs) }
        composeRule.waitForIdle()
    }

    private fun line(part: String) = composeRule.onNodeWithText(part, substring = true)

    @Test
    fun eachLineNamesTheRidersOwnTime() {
        prefs.radarLongOfflineThresholdMinutes = 47
        show()
        composeRule.onNodeWithText(
            "Press this light's own button and auto-switch won't change it again until the radar has been off " +
                "for 47\u00A0min. Change that time in Settings → Advanced, under \"Count as parked after\".",
        ).assertExists()
        composeRule.onNodeWithText(
            "Press this light's own button and auto-switch won't change it again until the dashcam has been off " +
                "for 47\u00A0min. Change that time in Settings → Advanced, under \"Count as parked after\".",
        ).assertExists()
    }

    @Test
    fun aTimeChangedElsewhereShowsAtOnce() {
        show()
        lines("off for 5\u00A0min").assertCountEquals(2)
        composeRule.runOnIdle { prefs.radarLongOfflineThresholdMinutes = 88 }
        composeRule.waitForIdle()
        lines("off for 88\u00A0min").assertCountEquals(2)
    }

    private fun lines(part: String) = composeRule.onAllNodesWithText(part, substring = true)

    @Test
    fun theRadarLineFollowsItsAutoSwitch() {
        prefs.autoLightModeEnabled = false
        prefs.radarLightAutoModeEnabled = false
        show()
        line(radarLine).assertDoesNotExist()
        composeRule.onNodeWithText("Sets the radar tail light on connect, at sunrise and at sunset")
            .performScrollTo().performClick()
        composeRule.waitForIdle()
        line(radarLine).assertExists()
        line(dashcamLine).assertDoesNotExist()
    }

    @Test
    fun theDashcamLineFollowsItsAutoSwitch() {
        prefs.autoLightModeEnabled = false
        prefs.radarLightAutoModeEnabled = false
        show()
        line(dashcamLine).assertDoesNotExist()
        composeRule.onNodeWithText("Sets the dashcam light on connect, at sunrise and at sunset")
            .performScrollTo().performClick()
        composeRule.waitForIdle()
        line(dashcamLine).assertExists()
        line(radarLine).assertDoesNotExist()
    }

    @Test
    fun withoutADashcamThereIsNoDashcamLine() {
        prefs.dashcamOwnership = DashcamOwnership.NO
        show()
        line(radarLine).assertExists()
        line(dashcamLine).assertDoesNotExist()
    }
}
