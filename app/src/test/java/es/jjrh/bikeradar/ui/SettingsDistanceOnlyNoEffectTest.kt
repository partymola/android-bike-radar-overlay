// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The settings a distance-only radar gives nothing to, on the screens that hold
 * them, with the radar off and remembered.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsDistanceOnlyNoEffectTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
    }

    private fun distanceOnly() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
    }

    private fun count(text: String, n: Int) = composeRule.onAllNodesWithText(text, substring = true).assertCountEquals(n)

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
    fun closePassesReadThePairedListAgain() = assertReadAgain(
        {
            composeRule.setContent { UiTheme { SettingsClosePassBody(rememberNavController(), prefs) } }
            composeRule.waitForIdle()
        },
        "This radar reports distance only",
    )
}
