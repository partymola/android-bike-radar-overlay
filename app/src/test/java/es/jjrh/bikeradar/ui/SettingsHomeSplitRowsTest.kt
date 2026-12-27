// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.data.PrefsSnapshot
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Settings list's Overlay, Close passes and Advanced rows. */
@RunWith(RobolectricTestRunner::class)
class SettingsHomeSplitRowsTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun showMenu(distanceOnly: Boolean = false, change: PrefsSnapshot.() -> PrefsSnapshot = { this }) {
        composeRule.setContent {
            UiTheme {
                SettingsMenuBody(
                    navController = rememberNavController(),
                    devUnlocked = false,
                    prefsSnap = SnapshotFixtures.defaultPrefsSnapshot().change(),
                    btEnabled = true,
                    missingPermission = null,
                    radarLink = DeviceLinkState.LIVE,
                    dashcamLink = DeviceLinkState.NOT_PAIRED,
                    radarBattery = BatteryEntry("radar", "Tail Unit 8", 78, readAtMs = 1_000L),
                    dashcamBattery = null,
                    ebikeReceiving = false,
                    ebikeStage = EBikeStage.NOT_STARTED,
                    haConfigured = false,
                    haHealth = HaHealth.Unknown,
                    permissionsGrantedCount = 3,
                    permissionsRequiredMissing = 0,
                    permissionsTotal = 3,
                    radarGrants = emptyList(),
                    closePassDistanceOnly = distanceOnly,
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun top(text: String) = composeRule.onNodeWithText(text).fetchSemanticsNode().positionInRoot.y

    @Test
    fun theOverlayRowNamesTheLeftSideAndTheDrawnDistance() {
        showMenu { copy(overlayOnLeft = true, visualMaxDistanceM = 33) }
        composeRule.onNodeWithText("Left side · vehicles up to 33\u00A0m").assertExists()
    }

    @Test
    fun theOverlayRowNamesTheRightSide() {
        showMenu { copy(overlayOnLeft = false, visualMaxDistanceM = 61) }
        composeRule.onNodeWithText("Right side · vehicles up to 61\u00A0m").assertExists()
    }

    @Test
    fun theClosePassRowSaysHowCloseIsCounted() {
        showMenu { copy(closePassLoggingEnabled = true, closePassEmitMinRangeXM = 1f) }
        composeRule.onNodeWithText("Counted when closer than 1.0\u00A0m").assertExists()
    }

    @Test
    @Config(qualifiers = "es")
    fun theClosePassRowWritesTheDistanceAsTheScreensLanguageDoes() {
        showMenu { copy(closePassLoggingEnabled = true, closePassEmitMinRangeXM = 1.3f) }
        composeRule.onNodeWithText("Se cuentan a menos de 1,3\u00A0m").assertExists()
    }

    @Test
    fun theClosePassRowSaysWhenNothingIsCounted() {
        showMenu { copy(closePassLoggingEnabled = false) }
        composeRule.onNodeWithText("Not counted").assertExists()
    }

    @Test
    fun theClosePassRowSaysADistanceOnlyRadarCannotCount() {
        showMenu(distanceOnly = true) { copy(closePassLoggingEnabled = true) }
        composeRule.onNodeWithText("Not on this radar: it reports distance only").assertExists()
    }

    @Test
    fun aDistanceOnlyRadarIsSaidEvenWithCountingOff() {
        showMenu(distanceOnly = true) { copy(closePassLoggingEnabled = false) }
        composeRule.onNodeWithText("Not on this radar: it reports distance only").assertExists()
        composeRule.onNodeWithText("Not counted").assertDoesNotExist()
    }

    @Test
    fun theSettingsScreenTellsTheRowOfADistanceOnlyRadar() {
        val prefs = Prefs(app).apply { rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01" }
        composeRule.setContent { SettingsScreen(rememberNavController(), prefs) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Not on this radar: it reports distance only").assertExists()
    }

    @Test
    fun theRowsSitInTheirSections() {
        showMenu()
        composeRule.onNodeWithText("Ride end, parked bike and reconnecting").assertExists()
        val ride = listOf("Alerts", "Overlay", "Close passes", "Light auto-mode", "CONNECTIONS").map(::top)
        assertEquals(ride.sorted(), ride)
        val system = listOf("SYSTEM", "Apps allowed to use your radar", "Advanced", "Experimental").map(::top)
        assertEquals(system.sorted(), system)
    }
}
