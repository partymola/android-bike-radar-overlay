// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives the overlay height slider on the shipped Alerts screen. The goldens
 * compose the content leaf with empty lambdas, so a release that never
 * stored the rider's choice would leave them byte-identical.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsRadarOverlayHeightTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", android.content.Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    private fun slider() = composeRule.onNode(
        hasContentDescription("Overlay height") and SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress),
    ).performScrollTo()

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsRadarBody(rememberNavController(), prefs) }
        }
    }

    @Test
    fun movingTheSliderStoresTheHeight() {
        // From the default and off both ends of the range, so neither an empty
        // release nor one storing an end of the range can pass.
        showScreen()
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(83f) }
        composeRule.waitForIdle()
        assertEquals(83, Prefs(app).overlayHeightPercent)
    }

    @Test
    fun theSliderOpensOnTheStoredHeight() {
        prefs.overlayHeightPercent = 85
        showScreen()
        val node = slider().fetchSemanticsNode()
        assertEquals("85%", node.config[SemanticsProperties.StateDescription])
        assertEquals(85f, node.config[SemanticsProperties.ProgressBarRangeInfo].current, 0.001f)
    }
}
