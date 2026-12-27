// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * The distance-only line, on the Settings list's Close passes row and on the
 * Close passes screen, each reading the stream, the pin and the paired list.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsDistanceOnlyLineTest(private val screen: String, private val line: String) {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        prefs = Prefs(app)
        RadarStateBus.clear()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val radars = listOf("AA:BB:CC:DD:EE:11" to "RearVue8", "AA:BB:CC:DD:EE:22" to "RearVue8 spare").map { (mac, name) ->
            adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) }
        }
        shadowOf(adapter).setBondedDevices(radars.toSet())
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun stream(source: DataSource) = RadarStateBus.publish(
        RadarState(vehicles = emptyList(), timestamp = System.currentTimeMillis(), source = source),
    )

    private fun show() {
        composeRule.setContent {
            if (screen == "Settings list") {
                SettingsScreen(rememberNavController(), prefs)
            } else {
                UiTheme { SettingsClosePassBody(rememberNavController(), prefs) }
            }
        }
        composeRule.waitForIdle()
    }

    private fun assertLine() = composeRule.onNodeWithText(line).assertExists()

    private fun assertNoLine() = composeRule.onNodeWithText(line).assertDoesNotExist()

    @Test
    fun aFullStreamOutranksARememberedDistanceOnlyRadar() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"
        stream(DataSource.V2)
        show()
        assertNoLine()
    }

    @Test
    fun aDistanceOnlyStreamShowsItWithNothingRemembered() {
        stream(DataSource.V1)
        show()
        assertLine()
    }

    @Test
    fun aRememberedRadarThatIsThePinnedOneShowsIt() {
        prefs.radarMac = "AA:BB:CC:DD:EE:22"
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:22"
        show()
        assertLine()
    }

    @Test
    fun aRememberedRadarOtherThanThePinnedOneDoesNot() {
        prefs.radarMac = "AA:BB:CC:DD:EE:11"
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:22"
        show()
        assertNoLine()
    }

    @Test
    fun aRememberedRadarNoLongerPairedDoesNot() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:33"
        show()
        assertNoLine()
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun screens() = listOf(
            arrayOf<Any>("Settings list", "Not on this radar: it reports distance only"),
            arrayOf<Any>("Close passes", "This radar reports distance only, so it can't count close passes."),
        )
    }
}
