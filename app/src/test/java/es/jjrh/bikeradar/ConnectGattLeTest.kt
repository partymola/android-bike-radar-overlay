// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothDevice

/** A device whose LE connect throws [exception], as Android's does once
 *  Bluetooth connect is refused. */
@Implements(BluetoothDevice::class)
class ConnectRefused : ShadowBluetoothDevice() {
    @Implementation
    override fun connectGatt(context: Context, autoConnect: Boolean, callback: BluetoothGattCallback, transport: Int): BluetoothGatt = throw exception()

    companion object {
        @Volatile var exception: () -> Exception = { SecurityException("needs BLUETOOTH_CONNECT") }

        fun reset() {
            exception = { SecurityException("needs BLUETOOTH_CONNECT") }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ConnectRefused::class])
class ConnectGattLeTest {

    @After fun tearDown() = ConnectRefused.reset()

    private fun connect(): Pair<BluetoothGatt?, List<String>> {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val device = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val heard = mutableListOf<String>()
        return connectGattLe(app, device, true, object : BluetoothGattCallback() {}) { heard += it.className() } to heard
    }

    @Test
    fun aConnectThatThrowsOpensNothingAndSaysWhatThrew() {
        val (gatt, heard) = connect()
        assertNull(gatt)
        assertEquals(listOf("SecurityException"), heard)
    }

    @Test
    fun aConnectThatThrowsAnythingElseOpensNothingToo() {
        ConnectRefused.exception = { IllegalArgumentException("not an LE device") }
        val (gatt, heard) = connect()
        assertNull(gatt)
        assertEquals(listOf("IllegalArgumentException"), heard)
    }
}
