// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.BatteryStateBus
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EBikeStateBus
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * After Stop scanning, every line that describes a paired radar or dashcam, or
 * the eBike, says so, not "No signal" or "Waiting for Flow". The Radar page's
 * own is pinned by [SettingsRadarDeviceStopScanningTest].
 */
@RunWith(RobolectricTestRunner::class)
class ScanningStoppedWordTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @After
    fun tearDown() {
        BatteryStateBus.clearForTest()
        RadarStateBus.clear()
    }

    @Before
    fun setUp() {
        BatteryStateBus.clearForTest()
        RadarStateBus.clear()
        EBikeStateBus.reset()
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val radar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(radar).setName("RearVue8")
        shadowOf(adapter).setBondedDevices(setOf(radar))
        prefs = Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            dashcamMac = "AA:BB:CC:DD:EE:02"
            serviceEnabled = false
        }
    }

    private fun show(screen: @Composable () -> Unit) {
        composeRule.setContent { screen() }
        composeRule.waitForIdle()
    }

    private fun count(text: String, n: Int) = composeRule.onAllNodesWithText(text).assertCountEquals(n)

    private fun assertHomeSaysStopped() {
        show { MainScreen(rememberNavController(), prefs) }
        // The status card's headline, the radar row and the dashcam row.
        count("Scanning stopped", 3)
        count("No signal", 0)
    }

    @Test
    fun theHomeRowsSayScanningStopped() = assertHomeSaysStopped()

    @Test
    @Config(qualifiers = "w800dp-h400dp-land")
    fun theHomeRowsSayScanningStoppedInLandscape() = assertHomeSaysStopped()

    @Test
    fun theSettingsListAndItsChipsSayScanningStopped() {
        show { SettingsScreen(rememberNavController(), prefs) }
        // The radar's and the dashcam's chip, then their two rows.
        count("Scanning stopped", 2)
        count("Paired · Scanning stopped", 2)
        composeRule.onAllNodesWithText("No signal", substring = true).assertCountEquals(0)
    }

    @Test
    fun theDashcamPageSaysScanningStopped() {
        show { SettingsDashcam(rememberNavController(), prefs) }
        count("Scanning stopped", 1)
        count("No signal", 0)
    }

    private fun useEBike() {
        prefs.eBikeOwnership = EBikeOwnership.YES
        prefs.eBikeDataEnabled = true
    }

    private fun assertHomeSaysStoppedForTheEBike() {
        useEBike()
        show { MainScreen(rememberNavController(), prefs) }
        // The status card's headline, then the radar, dashcam and eBike rows.
        count("Scanning stopped", 4)
        count("Waiting for Flow", 0)
    }

    @Test
    fun theHomeEBikeRowSaysScanningStopped() = assertHomeSaysStoppedForTheEBike()

    @Test
    @Config(qualifiers = "w800dp-h400dp-land")
    fun theHomeEBikeRowSaysScanningStoppedInLandscape() = assertHomeSaysStoppedForTheEBike()

    @Test
    fun theSettingsListSaysScanningStoppedForTheEBike() {
        useEBike()
        show { SettingsScreen(rememberNavController(), prefs) }
        count("Data on · Scanning stopped", 1)
        composeRule.onAllNodesWithText("Waiting for Flow", substring = true).assertCountEquals(0)
    }

    @Test
    fun theEBikePageSaysScanningStoppedAndDoesNotSendTheRiderToFlow() {
        useEBike()
        show { SettingsEBike(rememberNavController(), prefs) }
        count("Scanning stopped", 1)
        count("No alerts until you start scanning", 1)
        count("Waiting for Flow", 0)
        count("Open Flow and ride - data appears here automatically.", 0)
    }

    /** A frame the reader was handling can land after the service has gone. */
    @Test
    fun aLateFrameDoesNotMakeTheEBikePageReadLive() {
        show {
            UiTheme {
                SettingsEBikeContent(
                    navController = rememberNavController(),
                    ownership = EBikeOwnership.YES,
                    eBikeDataEnabled = true,
                    receiving = true,
                    stage = EBikeStage.RECEIVING,
                    forgotToLockEnabled = false,
                    canBypassDnd = false,
                    onOwnershipYes = {},
                    onToggleEBikeData = {},
                    onToggleForgotToLock = {},
                    onOverrideDndClick = {},
                    onOpenFlow = {},
                    onOpenBluetoothSettings = {},
                    scanning = false,
                )
            }
        }
        count("Scanning stopped", 1)
        count("No alerts until you start scanning", 1)
        count("Live", 0)
        count("Battery and ride status from your bike.", 0)
    }

    private fun stoppedEBike(receiving: Boolean, stage: EBikeStage) = app.getString(ebikeStatusLabel(receiving, stage, scanning = false))

    @Test
    fun theEBikeWordIsScanningStoppedUnlessAPreconditionFails() {
        assertEquals("Scanning stopped", stoppedEBike(receiving = false, stage = EBikeStage.NOT_STARTED))
        assertEquals("Scanning stopped", stoppedEBike(receiving = false, stage = EBikeStage.WAITING))
        assertEquals("Scanning stopped", stoppedEBike(receiving = false, stage = EBikeStage.RECEIVING))
        assertEquals("Scanning stopped", stoppedEBike(receiving = true, stage = EBikeStage.RECEIVING))
    }

    @Test
    fun anEBikeWithoutItsPreconditionsStillSaysWhich() {
        assertEquals("Needs Nearby devices", stoppedEBike(receiving = false, stage = EBikeStage.NOT_PERMITTED))
        assertEquals("Not paired", stoppedEBike(receiving = false, stage = EBikeStage.NO_BONDED_BIKE))
    }

    /** A radar frame and a dashcam reading still inside their windows, as
     *  just after Stop. */
    private fun freshReadings() {
        prefs.dashcamDisplayName = "Front Cam 2"
        BatteryStateBus.update(BatteryEntry(BikeRadarService.slug("Front Cam 2"), "Front Cam 2", 78, System.currentTimeMillis()))
        BatteryStateBus.update(BatteryEntry(BikeRadarService.slug("RearVue8"), "RearVue8", 64, System.currentTimeMillis()))
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = System.currentTimeMillis()))
    }

    private fun assertNoFigure() {
        count("78%", 0)
        count("64%", 0)
        count("Live", 0)
        count("Active", 0)
    }

    @Test
    fun theHomeRowsShowNoBatteryFigureOnceStopped() {
        freshReadings()
        show { MainScreen(rememberNavController(), prefs) }
        count("Scanning stopped", 3)
        assertNoFigure()
    }

    @Test
    fun theSettingsChipsAndRowsShowNoBatteryFigureOnceStopped() {
        freshReadings()
        show { SettingsScreen(rememberNavController(), prefs) }
        count("Paired · Scanning stopped", 2)
        assertNoFigure()
    }

    @Test
    fun theDashcamPageShowsNoBatteryFigureOnceStopped() {
        freshReadings()
        show { SettingsDashcam(rememberNavController(), prefs) }
        count("Scanning stopped", 1)
        assertNoFigure()
    }

    @Test
    fun aLateFrameShowsNoEBikeBatteryFigureOnTheHomeRow() {
        show {
            UiTheme {
                SystemCard(
                    radarFresh = false,
                    ebikeStage = EBikeStage.RECEIVING,
                    hasBond = true,
                    btEnabled = true,
                    dashcamOwned = false,
                    dashcamFresh = false,
                    dashcamPaired = false,
                    radarBattery = null,
                    dashcamBattery = null,
                    haStatus = HaStatus.NOT_CONFIGURED,
                    ebikeEnabled = true,
                    ebikeReceiving = true,
                    ebikeBatterySoc = 55,
                    scanning = false,
                    onRowClick = {},
                )
            }
        }
        count("55%", 0)
    }

    @Test
    fun aDashcamNotPairedStillSaysSo() {
        prefs.dashcamMac = null
        show { SettingsDashcam(rememberNavController(), prefs) }
        count("Not paired", 1)
        count("Scanning stopped", 0)
    }

    @Test
    fun aRadarNotPairedStillSaysSo() {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        prefs.dashcamOwnership = DashcamOwnership.NO
        show { SettingsScreen(rememberNavController(), prefs) }
        // The radar's chip and its row.
        count("Not paired", 2)
        count("Scanning stopped", 0)
    }
}
