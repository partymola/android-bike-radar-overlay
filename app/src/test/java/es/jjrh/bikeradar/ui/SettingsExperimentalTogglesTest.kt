// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Drives each switch on the shipped Experimental screen. The goldens render
 * the content leaf with empty lambdas, so a switch wired to nothing, or to its
 * neighbour's setting, would leave them byte-identical.
 *
 * Before each tap the other switches are set to the opposite of the value the
 * tap writes, so a tap that also wrote a neighbour would show up.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsExperimentalTogglesTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", android.content.Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsExperimentalBody(rememberNavController(), prefs) }
        }
    }

    private fun row(title: Int) = composeRule.onNodeWithText(app.getString(title)).performScrollTo()

    private fun tap(title: Int) {
        row(title).performClick()
        composeRule.waitForIdle()
    }

    private fun storeAll(on: Boolean) {
        prefs.urgentUnconfidentWaitEnabled = on
        prefs.precogEnabled = on
        prefs.overlayDriftEnabled = on
        prefs.radarDropTrackFallbackEnabled = on
    }

    /** urgent wait, precog, burn-in, drop fallback, as Prefs holds them. */
    private fun stored(): List<Boolean> = Prefs(app).let {
        listOf(it.urgentUnconfidentWaitEnabled, it.precogEnabled, it.overlayDriftEnabled, it.radarDropTrackFallbackEnabled)
    }

    /** The Settings row counts [ExperimentalFeatures], a second list of these
     *  switches: one added here and not there reads "All off" when it is on. */
    @Test
    fun everySwitchOnTheScreenIsCounted() {
        showScreen()
        composeRule.onAllNodes(isToggleable()).assertCountEquals(ExperimentalFeatures.total)
    }

    @Test
    fun theUrgentWaitIsOffForANewRider() {
        showScreen()
        row(R.string.settings_exp_urgent_hold_title).assertIsOff()
    }

    @Test
    fun tappingTheUrgentWaitOnReachesItsOwnSettingOnly() {
        storeAll(false)
        showScreen()
        tap(R.string.settings_exp_urgent_hold_title)
        assertEquals(listOf(true, false, false, false), stored())
    }

    @Test
    fun theUrgentWaitOpensOnTheStoredChoiceAndTurnsOffAlone() {
        storeAll(true)
        showScreen()
        row(R.string.settings_exp_urgent_hold_title).assertIsOn()
        tap(R.string.settings_exp_urgent_hold_title)
        assertEquals(listOf(false, true, true, true), stored())
    }

    @Test
    fun tappingPrecogOnReachesItsOwnSettingOnly() {
        storeAll(false)
        showScreen()
        tap(R.string.settings_exp_precog_title)
        assertEquals(listOf(false, true, false, false), stored())
    }

    @Test
    fun precogOpensOnTheStoredChoiceAndTurnsOffAlone() {
        storeAll(true)
        showScreen()
        row(R.string.settings_exp_precog_title).assertIsOn()
        tap(R.string.settings_exp_precog_title)
        assertEquals(listOf(true, false, true, true), stored())
    }

    @Test
    fun reducingBurnInIsOffForANewRider() {
        showScreen()
        row(R.string.settings_exp_drift_title).assertIsOff()
    }

    @Test
    fun tappingReduceBurnInOnShowsAndReachesItsOwnSettingOnly() {
        storeAll(false)
        showScreen()
        tap(R.string.settings_exp_drift_title)
        row(R.string.settings_exp_drift_title).assertIsOn()
        assertEquals(listOf(false, false, true, false), stored())
    }

    @Test
    fun reducingBurnInOpensOnTheStoredChoiceAndTurnsOffAlone() {
        storeAll(true)
        showScreen()
        row(R.string.settings_exp_drift_title).assertIsOn()
        tap(R.string.settings_exp_drift_title)
        assertEquals(listOf(true, true, false, true), stored())
    }

    @Test
    fun theDropFallbackIsOnForANewRider() {
        showScreen()
        row(R.string.settings_exp_drop_fallback_title).assertIsOn()
    }

    @Test
    fun tappingTheDropFallbackOffReachesItsOwnSettingOnly() {
        storeAll(true)
        showScreen()
        tap(R.string.settings_exp_drop_fallback_title)
        assertEquals(listOf(true, true, true, false), stored())
    }

    @Test
    fun tappingTheDropFallbackOnReachesItsOwnSettingOnly() {
        storeAll(false)
        showScreen()
        row(R.string.settings_exp_drop_fallback_title).assertIsOff()
        tap(R.string.settings_exp_drop_fallback_title)
        assertEquals(listOf(false, false, false, true), stored())
    }
}
