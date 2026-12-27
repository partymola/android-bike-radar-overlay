// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The "Distant vehicles" cards on the shipped Overlay screen. Until the rider
 * chooses, they show what the overlay does on their radar; choosing the other
 * one stores it. The goldens render the content leaf with a fixed value and
 * empty lambdas, so none of this shows there.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsRadarOverlayFadeTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val adapter = (app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", android.content.Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
    }

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsOverlayBody(rememberNavController(), prefs) }
        }
    }

    private fun card(label: String) = composeRule
        .onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton) and hasText(label))
        .performScrollTo()

    private fun assertFaded() {
        card("Faded").assertIsSelected()
        card("Solid").assertIsNotSelected()
    }

    private fun assertSolid() {
        card("Solid").assertIsSelected()
        card("Faded").assertIsNotSelected()
    }

    private fun storedKey() = app.getSharedPreferences("bike_radar_prefs", android.content.Context.MODE_PRIVATE).contains("overlay_fade_distant")

    @Test
    fun untouchedItShowsFadedForARadarReportingClosingSpeed() {
        // A full stream outranks a remembered range-only radar.
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = 100L))
        showScreen()
        assertFaded()
    }

    @Test
    fun untouchedItShowsSolidWhileARangeOnlyRadarStreams() {
        RadarStateBus.publish(RadarState(source = DataSource.V1, timestamp = 100L))
        showScreen()
        assertSolid()
    }

    @Test
    fun untouchedItShowsSolidForARangeOnlyRadarThatIsOff() {
        // The radar is off, which is when a rider opens Settings, and the
        // paired list reads empty, which may be a failed read, so the radar
        // the app remembers as distance-only still counts as this bike's.
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        showScreen()
        assertSolid()
    }

    /** A readable paired list holding [macs], each named as a radar. */
    private fun paired(vararg macs: String) {
        shadowOf(adapter).setEnabled(true)
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setBondedDevices(macs.mapTo(HashSet()) { mac -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName("RearVue8") } })
    }

    @Test
    fun untouchedItShowsFadedWhenTheRangeOnlyRadarIsUnpairedAndAnotherIsPaired() {
        paired("AA:BB:CC:DD:EE:02")
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        showScreen()
        assertFaded()
    }

    @Test
    fun untouchedItShowsSolidWhenTheRangeOnlyRadarIsStillPaired() {
        paired("AA:BB:CC:DD:EE:01")
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        showScreen()
        assertSolid()
    }

    @Test
    fun untouchedItShowsFadedWhenThePinnedRadarIsNotTheRangeOnlyOne() {
        // The radar is off and the remembered range-only radar is another
        // device than the one this bike is pinned to.
        prefs.setRadarPin("AA:BB:CC:DD:EE:02", "Radar", keepFirmwareRev = false)
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        showScreen()
        assertFaded()
    }

    @Test
    fun untouchedItShowsFadedWithNoRadarKnown() {
        showScreen()
        assertFaded()
    }

    @Test
    fun choosingSolidOnARadarReportingClosingSpeedStoresOff() {
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = 100L))
        showScreen()
        assertFalse(storedKey())
        card("Solid").performClick()
        composeRule.waitForIdle()
        assertEquals(false, Prefs(app).overlayFadeDistant)
        assertSolid()
    }

    @Test
    fun choosingFadedOnARangeOnlyRadarStoresOn() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        showScreen()
        assertFalse(storedKey())
        card("Faded").performClick()
        composeRule.waitForIdle()
        assertEquals(true, Prefs(app).overlayFadeDistant)
        assertFaded()
    }

    @Test
    fun theRidersChoiceShowsWhateverTheRadar() {
        prefs.overlayFadeDistant = true
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        RadarStateBus.publish(RadarState(source = DataSource.V1, timestamp = 100L))
        showScreen()
        assertFaded()
    }
}
