// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Alerts row on Settings home says when the alerts are silent. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsHomeSilentAlertsTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val caution = Color(0xFFF5B53C)

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun show(volume: Int) {
        val prefs = Prefs(app).apply {
            alertVolume = volume
            alertMaxDistanceM = 20
        }
        composeRule.setContent { SettingsScreen(navController = rememberNavController(), prefs = prefs) }
        composeRule.waitForIdle()
    }

    private fun cautionPixelsInTheRow(title: String): Int {
        val pixels = composeRule.onNode(hasText(title) and hasClickAction()).captureToImage().toPixelMap()
        var found = 0
        for (x in 0 until pixels.width) {
            for (y in 0 until pixels.height) {
                if (pixels[x, y] == caution) found++
            }
        }
        return found
    }

    @Test
    fun atVolumeZeroTheRowSaysSilent() {
        show(volume = 0)
        composeRule.onNodeWithText("Silent").assertExists()
        composeRule.onNodeWithText("Volume", substring = true).assertDoesNotExist()
    }

    @Test
    fun atVolumeZeroTheIconIsInTheCautionColour() {
        show(volume = 0)
        assertTrue(cautionPixelsInTheRow("Alerts") > 0)
    }

    @Test
    fun atVolumeOneTheRowGivesTheVolume() {
        show(volume = 1)
        composeRule.onNodeWithText("Volume 1% · alert at 20\u00A0m").assertExists()
        composeRule.onNodeWithText("Silent").assertDoesNotExist()
        assertEquals(0, cautionPixelsInTheRow("Alerts"))
    }

    @Test
    @Config(qualifiers = "+es")
    fun spanishSaysSinSonido() {
        show(volume = 0)
        composeRule.onNodeWithText("Sin sonido").assertExists()
    }

    @Test
    @Config(qualifiers = "+pl")
    fun polishSaysBezDzwieku() {
        show(volume = 0)
        composeRule.onNodeWithText("Bez dźwięku").assertExists()
    }
}
