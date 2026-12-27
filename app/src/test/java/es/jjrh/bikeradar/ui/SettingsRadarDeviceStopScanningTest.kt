// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The walk-away alarm and Stop scanning on Settings → Radar, in every state
 * the screen has.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsRadarDeviceStopScanningTest(private val state: String) {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (state != "permission missing") {
            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        }
        shadowOf(adapter).setEnabled(state != "bluetooth off")
        if (state == "paired") {
            val radar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
            shadowOf(radar).setName("RearVue8")
            shadowOf(adapter).setBondedDevices(setOf(radar))
        }
    }

    private fun show() {
        composeRule.setContent { SettingsRadarDevice(rememberNavController(), prefs) }
        composeRule.waitForIdle()
    }

    private val stateMark = mapOf(
        "permission missing" to "Permissions needed",
        "bluetooth off" to "Bluetooth is off",
        "no radar paired" to "Pair your radar",
        "paired" to "Pair a different radar",
    )

    private val stopButton = hasText("Stop scanning") and hasClickAction()

    private fun openStopDialog() {
        composeRule.onNode(stopButton).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(1_000)
    }

    private fun answer(text: String) {
        composeRule.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun theWalkAwayAlarmAndStopScanningShow() {
        show()
        composeRule.onNodeWithText(stateMark.getValue(state)).assertExists()
        composeRule.onNodeWithText("WALK-AWAY ALARM").assertExists()
        composeRule.onNodeWithText("Alert if the radar is still on").assertExists()
        composeRule.onNodeWithText("DANGER ZONE").assertExists()
        composeRule.onNode(stopButton).assertExists()
    }

    @Test
    fun aStoppedScanShowsItsRowInstead() {
        prefs.serviceEnabled = false
        show()
        composeRule.onNodeWithText(stateMark.getValue(state)).assertExists()
        composeRule.onNodeWithText("Scanning stopped").assertExists()
        composeRule.onNode(stopButton).assertDoesNotExist()
    }

    @Test
    fun confirmingStopsTheServiceAndClearsThePause() {
        prefs.pausedUntilEpochMs = 123_456L
        show()
        openStopDialog()

        answer("Stop scanning")

        composeRule.onNode(isDialog()).assertDoesNotExist()
        assertFalse(Prefs(app).serviceEnabled)
        assertEquals(0L, Prefs(app).pausedUntilEpochMs)
        assertEquals(BikeRadarService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
        composeRule.onNodeWithText("Scanning stopped").assertExists()
    }

    private fun stoppedRowIsAnnounced() = composeRule.onNodeWithText("Scanning stopped").fetchSemanticsNode()
        .config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite

    @Test
    fun theStoppedRowIsAnnouncedWhenItReplacesTheButton() {
        show()
        openStopDialog()

        answer("Stop scanning")

        assertTrue(stoppedRowIsAnnounced())
    }

    @Test
    fun theStoppedRowIsNotAnnouncedOnOpeningTheScreen() {
        prefs.serviceEnabled = false
        show()
        assertFalse(stoppedRowIsAnnounced())
    }

    @Test
    fun cancellingLeavesTheScanRunning() {
        show()
        openStopDialog()

        answer("Cancel")

        assertTrue(Prefs(app).serviceEnabled)
        composeRule.onNode(stopButton).assertExists()
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun states() = listOf("permission missing", "bluetooth off", "no radar paired", "paired").map { arrayOf<Any>(it) }
    }
}
