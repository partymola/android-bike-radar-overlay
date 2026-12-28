// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The settings a distance-only radar gives nothing to, on the screens that hold
 * them, mostly with the radar off and remembered.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsDistanceOnlyNoEffectTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    private val noEffect = "No effect on this radar: it reports distance only."
    private val autoSub = "Sets the radar tail light on connect, at sunrise and at sunset"
    private val holdPart = "until the radar has been off for"
    private val caveatPart = "The radar can't confirm the switch"
    private val locationHeader = "LOCATION FOR SUNRISE/SUNSET"
    private val adaptiveSub = "Scale amber / red thresholds by your bike speed: more sensitive when stopped, less when cruising."

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app).apply {
            radarLightAutoModeEnabled = true
            autoLightModeEnabled = false
            dashcamOwnership = DashcamOwnership.NO
        }
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
    }

    private fun distanceOnly() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
    }

    private fun showLights() {
        composeRule.setContent { SettingsLights(rememberNavController(), prefs) }
        composeRule.waitForIdle()
    }

    private fun showOverlay() {
        composeRule.setContent { UiTheme { SettingsOverlayBody(rememberNavController(), prefs) } }
        composeRule.waitForIdle()
    }

    private fun count(text: String, n: Int) = composeRule.onAllNodesWithText(text, substring = true).assertCountEquals(n)

    @Test
    fun theTailLightSectionSaysItHasNoEffect() {
        distanceOnly()
        showLights()
        composeRule.onNodeWithText(noEffect).assertExists()
        count(autoSub, 0)
        count(holdPart, 0)
        count(caveatPart, 0)
        count(locationHeader, 0)
    }

    @Test
    fun aFullRadarsTailLightSectionSaysWhatTheSwitchDoes() {
        showLights()
        count(noEffect, 0)
        count(autoSub, 1)
        count(holdPart, 1)
        count(caveatPart, 1)
        count(locationHeader, 1)
    }

    @Test
    fun theDashcamLightStillAsksForTheLocation() {
        distanceOnly()
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.autoLightModeEnabled = true
        showLights()
        count(noEffect, 1)
        count(locationHeader, 1)
    }

    @Test
    fun adaptiveColoursSayTheyHaveNoEffect() {
        distanceOnly()
        showOverlay()
        composeRule.onNodeWithText(noEffect).assertExists()
        count(adaptiveSub, 0)
    }

    @Test
    fun aFullRadarsAdaptiveColoursSayWhatTheyDo() {
        showOverlay()
        count(noEffect, 0)
        count(adaptiveSub, 1)
    }

    private fun showAlerts() {
        composeRule.setContent { UiTheme { SettingsRadarBody(rememberNavController(), prefs) } }
        composeRule.waitForIdle()
    }

    private val urgentControlTexts = listOf(
        "The urgent warning stays quiet when a vehicle looks set to clear",
        "No beeps or urgent warning for anything approaching faster than",
        "Sound the urgent warning when a vehicle bears down",
    )

    /** `RadarV1ReplayTest.theThreeUrgentControlsOnAlertsChangeNoCue` shows that
     *  the text is true. */
    @Test
    fun theThreeUrgentControlsOnAlertsSayTheyHaveNoEffect() {
        distanceOnly()
        showAlerts()
        count(noEffect, 3)
        urgentControlTexts.forEach { count(it, 0) }
    }

    /** A screen reader meets a slider's text before the slider's name, so the
     *  text alone would sound like the slider above it. */
    @Test
    fun aSliderWithoutEffectSpeaksItsTitleBeforeSayingSo() {
        distanceOnly()
        showAlerts()
        listOf("Urgent warning clearance", "Fastest approach to warn about").forEach {
            composeRule.onNode(hasContentDescription("$it\n$noEffect")).assertExists()
        }
    }

    @Test
    fun aFullRadarsUrgentControlsSayWhatTheyDo() {
        showAlerts()
        count(noEffect, 0)
        urgentControlTexts.forEach { count(it, 1) }
    }

    /** The other radar may be the one that links, and it may give closing
     *  speed. */
    @Test
    fun twoRadarsAndNoPickKeepTheUrgentControls() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:02" to "RTL515")
        distanceOnly()
        showAlerts()
        count(noEffect, 0)
        urgentControlTexts.forEach { count(it, 1) }
    }

    private val bothHalves = "Also hold back beeps mid-turn"
    private val allClearHalf = "Hold back the all-clear while you turn, in case a car is still behind you."

    /** `RadarV1ReplayTest.turningHoldsTheAllClearAndNoBeepForACarFirstSeenClose`
     *  shows that the text is true. */
    @Test
    fun theCornerSwitchNamesTheAllClearAlone() {
        distanceOnly()
        showAlerts()
        composeRule.onNodeWithText(allClearHalf).assertExists()
        count(bothHalves, 0)
    }

    @Test
    fun aFullRadarsCornerSwitchNamesTheBeepsToo() {
        showAlerts()
        composeRule.onNodeWithText(allClearHalf).assertDoesNotExist()
        count(bothHalves, 1)
    }

    private val urgentWaitSub = "When a vehicle closing fast is already off to one side"
    private val precogSub = "Render each vehicle"

    private fun showExperimental() {
        composeRule.setContent { UiTheme { SettingsExperimentalBody(rememberNavController(), prefs) } }
        composeRule.waitForIdle()
    }

    /** `RadarV1ReplayTest.theUnconfidentWaitChangesNoCue` and
     *  `RadarV1PrecogStripTest` show that the text is true. */
    @Test
    fun theTwoExperimentsThatNeedClosingSpeedSayTheyHaveNoEffect() {
        distanceOnly()
        showExperimental()
        count(noEffect, 2)
        count(urgentWaitSub, 0)
        count(precogSub, 0)
    }

    @Test
    fun aFullRadarsExperimentsSayWhatTheyDo() {
        showExperimental()
        count(noEffect, 0)
        count(urgentWaitSub, 1)
        count(precogSub, 1)
    }

    @Test
    fun experimentalReadsThePairedListAgain() = assertReadAgain(::showExperimental, noEffect)

    /** Close passes and Light auto-mode give the same reason. */
    @Test
    fun theSettingsListSaysWhyTheTailLightIsNotSwitched() {
        distanceOnly()
        showSettings()
        composeRule.onAllNodesWithText("Not on this radar: it reports distance only").assertCountEquals(2)
        composeRule.onNodeWithText("On").assertDoesNotExist()
    }

    private fun showSettings() {
        composeRule.setContent { SettingsScreen(rememberNavController(), prefs) }
        composeRule.waitForIdle()
    }

    private fun pair(vararg radars: Pair<String, String>) {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val devices = radars.map { (mac, name) -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) } }
        shadowOf(adapter).setBondedDevices(devices.toSet())
    }

    /** Bluetooth off lists nothing paired, which keeps the remembered radar.
     *  Back on, it lists two radars and no pick. */
    private fun assertReadAgain(screen: () -> Unit, gone: String) {
        pair()
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        distanceOnly()
        screen()
        composeRule.onAllNodesWithText(gone, substring = true).onFirst().assertExists()

        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:02" to "RTL515")
        composeRule.mainClock.advanceTimeBy(6_000)
        composeRule.waitForIdle()

        count(gone, 0)
    }

    @Test
    fun alertsReadThePairedListAgain() = assertReadAgain(::showAlerts, noEffect)

    @Test
    fun lightsReadThePairedListAgain() = assertReadAgain(::showLights, noEffect)

    @Test
    fun overlayReadsThePairedListAgain() = assertReadAgain(::showOverlay, noEffect)

    @Test
    fun closePassesReadThePairedListAgain() = assertReadAgain(
        {
            composeRule.setContent { UiTheme { SettingsClosePassBody(rememberNavController(), prefs) } }
            composeRule.waitForIdle()
        },
        "This radar reports distance only",
    )

    private fun modeRowsThatTakeATap(n: Int) {
        composeRule.onAllNodes(hasText("Daytime mode") and hasClickAction()).assertCountEquals(n)
        composeRule.onAllNodes(hasText("Night mode") and hasClickAction()).assertCountEquals(n)
    }

    @Test
    fun theTailLightsModeRowsTakeNoTap() {
        distanceOnly()
        showLights()
        modeRowsThatTakeATap(0)
    }

    @Test
    fun theTailLightsModeRowsAreOneStopEachMarkedDisabled() {
        distanceOnly()
        showLights()
        listOf("Daytime mode", "Night mode").forEach { title ->
            val row = composeRule.onNodeWithText(title)
            row.assertIsNotEnabled()
            val texts = row.fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text }
            assertEquals("$texts", 2, texts.size)
        }
    }

    @Test
    fun aFullRadarsModeRowsTakeATap() {
        showLights()
        modeRowsThatTakeATap(1)
    }

    /** With two to choose from and no pick, the tail light set may be the
     *  other radar's. */
    @Test
    fun twoRadarsAndNoPickKeepTheTailLightsSettings() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:02" to "RTL515")
        distanceOnly()
        showLights()
        count(noEffect, 0)
        count(autoSub, 1)
        count(holdPart, 1)
        count(locationHeader, 1)
        modeRowsThatTakeATap(1)
    }

    @Test
    fun twoRadarsAndNoPickLeaveTheTailLightInTheSettingsList() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:02" to "RTL515")
        distanceOnly()
        showSettings()
        composeRule.onNodeWithText("On").assertExists()
    }

    @Test
    fun twoRadarsWithTheDistanceOnlyOnePickedHaveNoTailLight() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:02" to "RTL515")
        prefs.radarMac = "AA:BB:CC:DD:EE:01"
        distanceOnly()
        showLights()
        count(noEffect, 1)
    }

    @Test
    fun theOnlyNamedRadarPairedHasNoTailLight() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:03" to "Pixel Watch")
        distanceOnly()
        showLights()
        count(noEffect, 1)
    }

    @Test
    fun aStreamingDistanceOnlyRadarHasNoTailLightAmongTwo() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:02" to "RTL515")
        RadarStateBus.publish(RadarState(source = DataSource.V1, timestamp = System.currentTimeMillis()))
        showLights()
        count(noEffect, 1)
    }

    @Test
    fun aFullStreamOutranksTheRememberedRadar() {
        distanceOnly()
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = System.currentTimeMillis()))
        showLights()
        count(noEffect, 0)
        count(autoSub, 1)
    }

    /** The pick is a device the app does not know by name, so the remembered
     *  radar is the only named one and still not this bike's. */
    @Test
    fun anotherDevicePickedOutranksTheRememberedRadar() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:03" to "Other Box")
        prefs.radarMac = "AA:BB:CC:DD:EE:03"
        distanceOnly()
        showLights()
        count(noEffect, 0)
        count(autoSub, 1)
    }

    @Test
    fun aFullStreamOutranksTheRememberedRadarOnAlerts() {
        distanceOnly()
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = System.currentTimeMillis()))
        showAlerts()
        count(noEffect, 0)
        urgentControlTexts.forEach { count(it, 1) }
    }

    @Test
    fun anotherDevicePickedOutranksTheRememberedRadarOnAlerts() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:03" to "Other Box")
        prefs.radarMac = "AA:BB:CC:DD:EE:03"
        distanceOnly()
        showAlerts()
        count(noEffect, 0)
        urgentControlTexts.forEach { count(it, 1) }
    }

    @Test
    fun aFullStreamOutranksTheRememberedRadarInTheSettingsList() {
        distanceOnly()
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = System.currentTimeMillis()))
        showSettings()
        composeRule.onNodeWithText("On").assertExists()
    }

    @Test
    fun anotherDevicePickedOutranksTheRememberedRadarInTheSettingsList() {
        pair("AA:BB:CC:DD:EE:01" to "RearVue8", "AA:BB:CC:DD:EE:03" to "Other Box")
        prefs.radarMac = "AA:BB:CC:DD:EE:03"
        distanceOnly()
        showSettings()
        composeRule.onNodeWithText("On").assertExists()
    }

    /** The settings screens read the list through [readPairedList], so Alerts
     *  stands for them; the home card and the Radar page have their own cases
     *  (`ClosePassCardStoredRadarTest`, `SettingsRadarDeviceStatusTest`). */
    @Test
    fun bluetoothOnAndNothingPairedIsNotDistanceOnly() {
        pair()
        distanceOnly()
        showAlerts()
        count(noEffect, 0)
        urgentControlTexts.forEach { count(it, 1) }
    }

    /** Without Nearby devices the list reads empty, which says nothing about
     *  pairing. */
    @Test
    fun nearbyDevicesDeniedKeepsTheRememberedRadar() {
        pair()
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        distanceOnly()
        showAlerts()
        count(noEffect, 3)
    }

    @Test
    fun aDashcamSwitchLeftOnWithNoDashcamAsksForNoLocation() {
        prefs.radarLightAutoModeEnabled = false
        prefs.autoLightModeEnabled = true
        showLights()
        count(locationHeader, 0)
    }
}
