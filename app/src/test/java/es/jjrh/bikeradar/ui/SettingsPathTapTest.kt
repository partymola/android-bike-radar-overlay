// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EBikeStateBus
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.RideHistoryStore
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.EBikeOwnership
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A settings path written in a sentence is a tap to that screen: the path in
 * the brand colour, the whole line a button at least 48 dp tall.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsPathTapTest {

    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val adapter by lazy { (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter }
    private val brand = Color(0xFF1FA6FF)
    private lateinit var prefs: Prefs
    private lateinit var nav: NavHostController

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        EBikeStateBus.reset()
    }

    private val targets = listOf(
        "settings/advanced",
        "settings/permissions",
        "settings/privacy",
        "settings/lights",
        "settings/radar-device",
        "settings/close-pass",
        "ride-history",
    )

    private fun show(screen: @Composable (NavHostController) -> Unit) {
        compose.setContent {
            nav = rememberNavController()
            NavHost(navController = nav, startDestination = "start") {
                composable("start") { screen(nav) }
                targets.forEach { route -> composable(route) {} }
            }
        }
        compose.waitForIdle()
    }

    private fun tapsAs(label: String) = SemanticsMatcher("click label '$label'") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == label
    }

    private fun line(label: String, sentencePart: String) = compose.onNode(tapsAs(label) and hasText(sentencePart, substring = true))

    private fun SemanticsNodeInteraction.assertIsPathLine(path: String): SemanticsNodeInteraction {
        val config = fetchSemanticsNode().config
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role))
        val sentence = config[SemanticsProperties.Text].single { path in it.text }
        val start = sentence.text.indexOf(path)
        assertTrue(
            "$path is not in the brand colour",
            sentence.spanStyles.any { it.item.color == brand && it.start == start && it.end == start + path.length },
        )
        assertHeightIsAtLeast(48.dp)
        return this
    }

    private fun SemanticsNodeInteraction.tap(scroll: Boolean = true) {
        if (scroll) performScrollTo()
        performClick()
        compose.waitForIdle()
    }

    private fun assertLanded(route: String) = assertEquals(route, nav.currentDestination?.route)

    private fun showRideHistory() {
        RideHistoryStore({ app.getExternalFilesDir(null) }).append(ride)
        show { RideHistoryScreen(it) }
        compose.waitUntilExactlyOneExists(tapsAs("open Advanced"), timeoutMillis = 5_000L)
    }

    @Test
    fun rideHistorysLineOpensAdvanced() {
        showRideHistory()
        line("open Advanced", "A ride ends once").assertIsPathLine("Settings → Advanced").tap(scroll = false)
        assertLanded("settings/advanced")
    }

    @Test
    @Config(qualifiers = "+es")
    fun inSpanishItOpensAvanzado() {
        RideHistoryStore({ app.getExternalFilesDir(null) }).append(ride)
        show { RideHistoryScreen(it) }
        compose.waitUntilExactlyOneExists(tapsAs("abrir Avanzado"), timeoutMillis = 5_000L)
        line("abrir Avanzado", "Una ruta termina").assertIsPathLine("Ajustes → Avanzado")
    }

    private fun showLights() {
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.radarLightAutoModeEnabled = true
        prefs.autoLightModeEnabled = true
        show { SettingsLights(it, prefs) }
    }

    @Test
    fun theTailLightsButtonLineOpensAdvanced() {
        showLights()
        line("open Advanced", "until the radar has been off").assertIsPathLine("Settings → Advanced").tap()
        assertLanded("settings/advanced")
    }

    @Test
    fun theDashcamLightsButtonLineOpensAdvanced() {
        showLights()
        line("open Advanced", "until the dashcam has been off").assertIsPathLine("Settings → Advanced").tap()
        assertLanded("settings/advanced")
    }

    private fun showEBike() {
        prefs.eBikeOwnership = EBikeOwnership.YES
        prefs.eBikeDataEnabled = true
        show { SettingsEBike(it, prefs) }
    }

    @Test
    fun eBikeWithoutThePermissionOpensPermissions() {
        showEBike()
        line("open Permissions", "Grant Nearby devices").assertIsPathLine("Settings → Permissions").tap()
        assertLanded("settings/permissions")
    }

    @Test
    fun eBikeNotPairedOpensBluetoothSettings() {
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )
        shadowOf(adapter).setEnabled(true)
        EBikeStateBus.setStage(EBikeStage.NO_BONDED_BIKE)
        showEBike()
        line("open Bluetooth settings", "Pair your eBike")
            .assertIsPathLine("Android's Bluetooth settings")
            .tap()
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(app).nextStartedActivity?.action)
    }

    @Test
    fun theEBikeFootersLineOpensPrivacy() {
        showEBike()
        line("open Privacy", "Full detail in the").assertIsPathLine("Privacy").tap()
        assertLanded("settings/privacy")
    }

    private fun showDashcam() {
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.dashcamMac = "AA:BB:CC:DD:EE:22"
        show { SettingsDashcam(it, prefs) }
    }

    @Test
    fun theDashcamDetailNamingLightAutoModeOpensIt() {
        showDashcam()
        line("open Light auto-mode", "auto-switch").assertIsPathLine("Settings → Light auto-mode").tap()
        assertLanded("settings/lights")
    }

    @Test
    fun theDashcamDetailNamingRadarOpensIt() {
        showDashcam()
        line("open Radar", "own walk-away alarm").assertIsPathLine("Settings → Radar").tap()
        assertLanded("settings/radar-device")
    }

    private fun showHomeNotCounting() {
        prefs.firstRunComplete = true
        prefs.closePassLoggingEnabled = false
        show { MainScreen(it, prefs) }
    }

    @Test
    fun homesClosePassLineOpensClosePassesWithNoRideStored() {
        showHomeNotCounting()
        line("open Close passes", "Turn on counting").assertIsPathLine("Settings → Close passes").tap()
        assertLanded("settings/close-pass")
    }

    @Test
    fun withARideStoredHomesClosePassLineIsNoTapOfItsOwn() {
        RideHistoryStore({ app.getExternalFilesDir(null) }).append(ride)
        showHomeNotCounting()
        compose.waitUntilExactlyOneExists(hasText("History ›"), timeoutMillis = 5_000L)

        compose.onNode(tapsAs("open Close passes")).assertDoesNotExist()
        compose.onNodeWithText("Turn on counting", substring = true, useUnmergedTree = true).tap()
        assertLanded("ride-history")
    }

    private val ride = RideHistoryRecord(
        startedAtMs = 1_780_733_520_000L,
        endedAtMs = 1_780_733_520_000L + 35 * 60_000L,
        overtakes = 4,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        distanceKm = 10.8f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
    )
}
