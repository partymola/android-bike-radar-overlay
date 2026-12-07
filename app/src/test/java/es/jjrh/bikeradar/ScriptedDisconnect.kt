// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt

/** A GATT whose `disconnect()` first runs [onDisconnect], which a test
 *  sets to throw or to run what is waiting. */
@Implements(BluetoothGatt::class)
class ScriptedDisconnect : ShadowBluetoothGatt() {
    @Implementation
    override fun disconnect() {
        onDisconnect()
        super.disconnect()
    }

    companion object {
        @Volatile var onDisconnect: () -> Unit = {}
    }
}
