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
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    private lateinit var nav: NavHostController

    private fun show() {
        composeRule.setContent {
            nav = rememberNavController()
            NavHost(navController = nav, startDestination = "radar") {
                composable("radar") { SettingsRadarDevice(nav, prefs) }
                composable("settings/permissions") {}
            }
        }
        composeRule.waitForIdle()
    }

    private val stateMark = mapOf(
        "permission missing" to "Permissions needed",
        "bluetooth off" to "Bluetooth is off",
        "no radar paired" to "Pair your radar",
        "paired" to "Pair a different radar",
    )

    private val stopButton = hasText("Stop scanning") and hasClickAction()
    private val startButton = hasText("Start scanning") and hasClickAction()

    private fun tapStart() {
        composeRule.onNode(startButton).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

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
        // The row in Danger zone, and a paired radar's card above it, which
        // says why there is no signal.
        composeRule.onAllNodesWithText("Scanning stopped").assertCountEquals(if (state == "paired") 2 else 1)
        composeRule.onNodeWithText("No signal").assertDoesNotExist()
        composeRule.onNode(stopButton).assertDoesNotExist()
        composeRule.onNode(startButton).assertExists()
        composeRule.onNodeWithText("home screen", substring = true).assertDoesNotExist()
    }

    /** As the home screen's button: scanning is chosen again, and the service
     *  starts, or Permissions opens where it cannot. */
    @Test
    fun startScanningStartsAgainOrOpensPermissions() {
        prefs.serviceEnabled = false
        prefs.firstRunComplete = true
        show()

        tapStart()

        assertTrue(Prefs(app).serviceEnabled)
        val started = shadowOf(app).peekNextStartedService()?.component?.className
        if (state == "permission missing") {
            assertNull(started)
            assertEquals("settings/permissions", nav.currentDestination?.route)
        } else {
            assertEquals(BikeRadarService::class.java.name, started)
            assertEquals("radar", nav.currentDestination?.route)
            composeRule.onNode(stopButton).assertExists()
            composeRule.onAllNodesWithText("Scanning stopped").assertCountEquals(0)
        }
    }

    @Test
    fun theStoppedRowIsAnnouncedWhenStoppingAfterStartingAgain() {
        assumeTrue(state != "permission missing")
        prefs.serviceEnabled = false
        prefs.firstRunComplete = true
        show()
        tapStart()
        composeRule.mainClock.advanceTimeBy(1_000)
        openStopDialog()

        answer("Stop scanning")

        assertTrue(stoppedRowIsAnnounced())
    }

    /** Start's place is taken by the stopped row's end, so a double tap's
     *  second tap can land on Stop. */
    @Test
    fun theSecondTapOfADoubleTapOnStartDoesNotAskToStop() {
        assumeTrue(state != "permission missing")
        prefs.serviceEnabled = false
        prefs.firstRunComplete = true
        show()
        tapStart()

        composeRule.onNode(stopButton).performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).assertDoesNotExist()

        // Past the double-tap timeout, 300 ms, Stop asks as ever.
        composeRule.mainClock.advanceTimeBy(300)
        openStopDialog()
        composeRule.onNode(isDialog()).assertExists()
    }

    @Test
    fun theHelperAndDialogNameNoScreenToStartFrom() {
        show()
        composeRule.onNodeWithText("until you start scanning again, even after a reboot.", substring = true).assertExists()
        openStopDialog()
        val inDialog = "The app stays stopped until you start scanning again, even after a reboot."
        composeRule.onNode(hasText(inDialog, substring = true) and hasAnyAncestor(isDialog())).assertExists()
    }

    /** The question lists what stops, after what a rider needs before
     *  choosing, which large text would otherwise leave below the screen. An
     *  app allowed to use the radar can still read the last battery level
     *  (`RadarIpcService`), so only the radar's live data is named. */
    @Test
    fun theQuestionListsWhatStops() {
        show()
        openStopDialog()
        val list = "after a reboot. This doesn't switch the radar off. For a quiet hour, " +
            "use \"Pause\u00A01h\" on the app's notification.\n\n" +
            "Everything the app does in the background stops:\n" +
            "• alerts\n" +
            "• the overlay\n" +
            "• the walk-away alarms\n" +
            "• the forgot-to-lock reminder\n" +
            "• the lights' auto-switch\n" +
            "• ride history\n" +
            "• Home Assistant updates\n" +
            "• the radar's live data to other apps"
        composeRule.onNode(hasText(list, substring = true) and hasAnyAncestor(isDialog())).assertExists()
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
        composeRule.onAllNodesWithText("Scanning stopped").onLast().assertExists()
    }

    private fun stoppedRowIsAnnounced() = composeRule.onAllNodesWithText("Scanning stopped").fetchSemanticsNodes()
        .any { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }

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
