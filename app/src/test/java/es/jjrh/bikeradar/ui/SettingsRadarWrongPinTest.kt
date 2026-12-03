// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Settings → Radar with a pin made through "My radar isn't listed": a wrong
 *  one can be undone, and a right one is shown as the radar it is. */
@RunWith(RobolectricTestRunner::class)
class SettingsRadarWrongPinTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    /** Section labels render in capitals. */
    private val chooserLabel = "CHOOSE THIS BIKE'S RADAR"

    private fun bond(vararg devices: Pair<String, String>) {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        // A readable paired list means Bluetooth on and Nearby devices granted,
        // as on Android.
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(
            devices.map { (mac, name) -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) } }.toSet(),
        )
    }

    private fun show(prefs: Prefs) {
        composeRule.setContent { SettingsRadarDevice(navController = rememberNavController(), prefs = prefs) }
        composeRule.waitForIdle()
    }

    @Test
    fun `the one real radar is offered back over a wrong pin`() {
        bond("AA:BB:CC:DD:EE:11" to "RearVue8", "AA:BB:CC:DD:EE:22" to "Watch 7")
        val prefs = Prefs(app).apply { radarMac = "AA:BB:CC:DD:EE:22" }
        show(prefs)
        // Present first, so the absence checks below cannot pass on a label
        // that never matched.
        composeRule.onAllNodesWithText(chooserLabel).assertCountEquals(1)

        composeRule.onNodeWithText("RearVue8").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertEquals("AA:BB:CC:DD:EE:11", prefs.radarMac)
        composeRule.onAllNodesWithText(chooserLabel).assertCountEquals(0)
    }

    @Test
    fun `a pinned radar with an unknown name gets its device card`() {
        bond("AA:BB:CC:DD:EE:33" to "BackLight 9")
        show(Prefs(app).apply { radarMac = "AA:BB:CC:DD:EE:33" })

        composeRule.onAllNodesWithText("Pair your radar").assertCountEquals(0)
        composeRule.onAllNodesWithText("BackLight 9").assertCountEquals(1)
    }

    @Test
    fun `the dashcam and the eBike are not offered as the radar`() {
        bond(
            "AA:BB:CC:DD:EE:11" to "RearVue8",
            "AA:BB:CC:DD:EE:22" to "Watch 7",
            "AA:BB:CC:DD:EE:04" to "Front cam",
            "AA:BB:CC:DD:EE:05" to "smart system eBike",
        )
        show(Prefs(app).apply { dashcamMac = "AA:BB:CC:DD:EE:04" })
        composeRule.onNodeWithText("My radar isn't listed").performScrollTo().performClick()

        composeRule.onAllNodesWithText("Watch 7").assertCountEquals(1)
        composeRule.onAllNodesWithText("Front cam").assertCountEquals(0)
        composeRule.onAllNodesWithText("smart system eBike").assertCountEquals(0)
    }

    @Test
    fun `a front camera is not offered over a right pin`() {
        bond("AA:BB:CC:DD:EE:33" to "BackLight 9", "AA:BB:CC:DD:EE:44" to "Varia Vue 10101")
        show(Prefs(app).apply { radarMac = "AA:BB:CC:DD:EE:33" })
        composeRule.onNodeWithText("My radar isn't listed").performScrollTo().performClick()

        composeRule.onAllNodesWithText(chooserLabel).assertCountEquals(0)
        composeRule.onAllNodesWithText("Varia Vue 10101").assertCountEquals(0)
    }

    @Test
    fun `a front camera alone is asked to pair, with nothing to pick`() {
        // Without Nearby devices the card asks for that instead.
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        bond("AA:BB:CC:DD:EE:44" to "Varia Vue 10101")
        show(Prefs(app))

        composeRule.onAllNodesWithText("Pair your radar").assertCountEquals(1)
        composeRule.onAllNodesWithText("Not selected").assertCountEquals(0)
        composeRule.onAllNodesWithText("Already paired your radar?").assertCountEquals(0)
    }

    @Test
    fun `a radar named only by the vendor word and pinned stays marked in the list`() {
        bond("AA:BB:CC:DD:EE:33" to "Varia RVR315")
        show(Prefs(app).apply { radarMac = "AA:BB:CC:DD:EE:33" })

        composeRule.onAllNodesWithText("Pair your radar").assertCountEquals(0)
        composeRule.onAllNodesWithText("Varia RVR315").assertCountEquals(1)
        composeRule.onNodeWithText("My radar isn't listed").performScrollTo().performClick()
        composeRule.onAllNodesWithText("Selected").assertCountEquals(1)
    }

    @Test
    fun `two radars whose names the link accepts can be chosen between`() {
        bond("AA:BB:CC:DD:EE:55" to "Varia Rear Vue", "AA:BB:CC:DD:EE:66" to "Rear Vue 2")
        val prefs = Prefs(app)
        show(prefs)
        composeRule.onAllNodesWithText(chooserLabel).assertCountEquals(1)

        composeRule.onNodeWithText("Rear Vue 2").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertEquals("AA:BB:CC:DD:EE:66", prefs.radarMac)
    }

    @Test
    fun `a device named only by rear reads not paired and can be picked`() {
        bond("AA:BB:CC:DD:EE:55" to "Rear light 3")
        val prefs = Prefs(app)
        show(prefs)
        composeRule.onAllNodesWithText("Pair your radar").assertCountEquals(1)
        composeRule.onAllNodesWithText(chooserLabel).assertCountEquals(0)

        composeRule.onNodeWithText("Already paired your radar?").performScrollTo().performClick()
        composeRule.onNodeWithText("Rear light 3").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertEquals("AA:BB:CC:DD:EE:55", prefs.radarMac)
        composeRule.onAllNodesWithText("Pair your radar").assertCountEquals(0)
    }

    @Test
    fun `a front camera beside the radar leaves it named`() {
        bond("AA:BB:CC:DD:EE:11" to "RearVue8", "AA:BB:CC:DD:EE:44" to "Varia Vue 10101")
        show(Prefs(app))

        composeRule.onAllNodesWithText("Not selected").assertCountEquals(0)
        composeRule.onAllNodesWithText("RearVue8").assertCountEquals(1)
    }
}
