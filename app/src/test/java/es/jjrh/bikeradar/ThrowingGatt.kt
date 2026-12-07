// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import java.util.UUID

/**
 * A GATT whose [calls] throw [exception], as Android's do once Bluetooth
 * connect is refused; only on the characteristics in [on] when it is not empty.
 *
 * As AOSP's BluetoothGatt (Android 14 and 16): a read, write or descriptor
 * write marks the client busy before its binder call, and a SecurityException
 * from that call leaves it busy, so those calls then answer false or
 * `ERROR_GATT_WRITE_REQUEST_BUSY` until its next connection-state change
 * (`ThrowingGattTest`). An IllegalArgumentException is thrown before that
 * mark, busy or not. The MTU request and the notification enable never touch
 * it.
 */
@Implements(BluetoothGatt::class)
class ThrowingGatt : ShadowBluetoothGatt() {
    enum class Call { READ, WRITE, DESCRIPTOR, MTU, NOTIFY }

    private var busy = false

    private fun thrown(call: Call, uuid: UUID?): Exception? = if (call in calls && (on.isEmpty() || uuid in on)) exception() else null

    private fun maybeThrow(call: Call, uuid: UUID?) {
        thrown(call, uuid)?.let { throw it }
    }

    private fun <T> busyable(call: Call, uuid: UUID?, whileBusy: T, submit: () -> T): T {
        val e = thrown(call, uuid)
        if (e is IllegalArgumentException) throw e
        if (busy) return whileBusy
        if (e != null) {
            if (e is SecurityException) busy = true
            throw e
        }
        return submit()
    }

    @Implementation
    override fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean = busyable(Call.READ, characteristic.uuid, false) { super.readCharacteristic(characteristic) }

    @Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean = busyable(Call.WRITE, characteristic.uuid, false) { super.writeCharacteristic(characteristic) }

    @Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int = busyable(Call.WRITE, characteristic.uuid, BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY) {
        super.writeCharacteristic(characteristic, value, writeType)
    }

    @Implementation
    override fun writeDescriptor(descriptor: BluetoothGattDescriptor): Boolean = busyable(Call.DESCRIPTOR, descriptor.characteristic?.uuid, false) { super.writeDescriptor(descriptor) }

    @Implementation
    override fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray): Int = busyable(Call.DESCRIPTOR, descriptor.characteristic?.uuid, BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY) {
        super.writeDescriptor(descriptor, value)
    }

    @Implementation
    override fun requestMtu(mtu: Int): Boolean {
        maybeThrow(Call.MTU, null)
        return super.requestMtu(mtu)
    }

    @Implementation
    override fun setCharacteristicNotification(characteristic: BluetoothGattCharacteristic, enable: Boolean): Boolean {
        maybeThrow(Call.NOTIFY, characteristic.uuid)
        return super.setCharacteristicNotification(characteristic, enable)
    }

    override fun notifyConnection(deviceAddress: String) {
        busy = false
        super.notifyConnection(deviceAddress)
    }

    override fun notifyDisconnection(deviceAddress: String) {
        busy = false
        super.notifyDisconnection(deviceAddress)
    }

    companion object {
        @Volatile var calls: Set<Call> = emptySet()

        @Volatile var on: Set<UUID> = emptySet()

        @Volatile var exception: () -> Exception = { SecurityException("needs BLUETOOTH_CONNECT") }

        fun reset() {
            calls = emptySet()
            on = emptySet()
            exception = { SecurityException("needs BLUETOOTH_CONNECT") }
        }
    }
}
