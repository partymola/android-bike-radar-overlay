// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drives the closing-speed ceiling slider on the shipped Alerts screen. The
 * goldens compose `SettingsRadarContent` with literal values and empty
 * lambdas, so an empty release lambda or a wrong stop mapping would leave
 * every golden byte-identical while the rider's choice never persisted.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsRadarClosingCeilingTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", android.content.Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    private fun slider() = composeRule.onNode(
        hasText(app.getString(R.string.settings_radar_closing_ceiling_title)) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress),
    )

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsRadarBody(rememberNavController(), prefs) }
        }
    }

    private fun assertTitle(title: String) {
        showScreen()
        composeRule.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).assertExists()
    }

    @Test
    fun theSliderSaysItIsTheFastestApproachWarnedAbout() = assertTitle("Fastest approach to warn about")

    @Test
    @Config(qualifiers = "es")
    fun inSpanishItIsTheFastestApproachWarnedAbout() = assertTitle("Aproximación más rápida con aviso")

    @Test
    @Config(qualifiers = "pl")
    fun inPolishItIsTheFastestApproachWarnedAbout() = assertTitle("Najszybsze zbliżanie z ostrzeżeniem")

    @Test
    fun theLastStopPersistsNoLimit() {
        prefs.closingSpeedCeilingMs = 40
        showScreen()
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        composeRule.waitForIdle()
        assertNull(Prefs(app).closingSpeedCeilingMs)
    }

    @Test
    fun aMiddleStopPersistsItsSpeed() {
        // Seeded at no limit, away from the target, so an empty release
        // cannot pass.
        prefs.closingSpeedCeilingMs = null
        showScreen()
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(2f) }
        composeRule.waitForIdle()
        assertEquals(45, Prefs(app).closingSpeedCeilingMs)
    }

    @Test
    fun aFreshInstallOpensOnNoLimitAndStoresNothing() {
        // The goldens render the leaf with a literal null, so a fallback to a
        // speed in the screen itself would pass them and show a no-limit rider
        // a ceiling, which one tap would then store.
        showScreen()
        composeRule.waitForIdle()
        val node = slider().fetchSemanticsNode()
        assertEquals("No limit", node.config[SemanticsProperties.StateDescription])
        assertEquals(4f, node.config[SemanticsProperties.ProgressBarRangeInfo].current, 0.001f)
        assertFalse(
            app.getSharedPreferences("bike_radar_prefs", android.content.Context.MODE_PRIVATE)
                .contains(Prefs.KEY_CLOSING_SPEED_CEILING_MS),
        )
    }

    @Test
    fun theSliderOpensOnTheStoredCeiling() {
        prefs.closingSpeedCeilingMs = 50
        showScreen()
        val node = slider().fetchSemanticsNode()
        assertEquals("180\u00A0km/h", node.config[SemanticsProperties.StateDescription])
        assertEquals(3f, node.config[SemanticsProperties.ProgressBarRangeInfo].current, 0.001f)
    }

    @Test
    fun anOffLadderCeilingIsLabelledWithTheStopTheThumbIsOn() {
        // A value between stops is shown as the stop it snaps to (PrefsTest
        // covers a raw stored value). 38 snaps to 40, which is neither the
        // default nor 38's own 137 km/h.
        prefs.closingSpeedCeilingMs = 38
        showScreen()
        assertEquals("144\u00A0km/h", slider().fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }
}
