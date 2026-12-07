// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.UUID

/** The shadow's busy client, as AOSP's: a connection-state change frees it. */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ThrowingGatt::class])
class ThrowingGattTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val address = "AA:BB:CC:DD:EE:FF"

    private val characteristic = BluetoothGattCharacteristic(
        UUID.fromString("6a4e2811-667b-11e3-949a-0800200c9a66"),
        BluetoothGattCharacteristic.PROPERTY_READ,
        BluetoothGattCharacteristic.PERMISSION_READ,
    )

    @After fun resetThrowingGatt() = ThrowingGatt.reset()

    @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
    private fun gatt(): BluetoothGatt {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        return manager.adapter.getRemoteDevice(address).connectGatt(context, false, object : BluetoothGattCallback() {})
    }

    private fun readThrows(gatt: BluetoothGatt): Boolean = try {
        gatt.readCharacteristic(characteristic)
        false
    } catch (_: SecurityException) {
        true
    }

    @Test
    fun aConnectionStateChangeFreesTheClientAThrowLeftBusy() {
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.READ)
        val gatt = gatt()
        val shadow = Shadow.extract<ThrowingGatt>(gatt)
        assertTrue(readThrows(gatt))
        assertFalse("a busy client answers false", gatt.readCharacteristic(characteristic))
        shadow.notifyConnection(address)
        assertTrue("connected: the read reaches the service again", readThrows(gatt))
        shadow.notifyDisconnection(address)
        assertTrue("disconnected: the read reaches the service again", readThrows(gatt))
    }
}
