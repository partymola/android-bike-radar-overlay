// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt

/** A GATT whose `discoverServices()` does what [mode] says, throwing
 *  [exception] in [Mode.THROWS]. */
@Implements(BluetoothGatt::class)
class ScriptedDiscovery : ShadowBluetoothGatt() {
    enum class Mode { ANSWERED, UNANSWERED, REFUSED, THROWS }

    @Implementation
    override fun discoverServices(): Boolean = when (mode) {
        Mode.ANSWERED -> super.discoverServices()
        Mode.UNANSWERED -> true
        Mode.REFUSED -> false
        Mode.THROWS -> throw exception()
    }

    companion object {
        @Volatile var mode = Mode.ANSWERED

        @Volatile var exception: () -> Exception = { SecurityException("needs BLUETOOTH_CONNECT") }

        fun reset() {
            mode = Mode.ANSWERED
            exception = { SecurityException("needs BLUETOOTH_CONNECT") }
        }
    }
}
