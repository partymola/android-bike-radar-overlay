// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.content.Context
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
