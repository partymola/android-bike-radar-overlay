// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt

/** A GATT whose `close()` first runs [onClose], which a test sets to throw. */
@Implements(BluetoothGatt::class)
class ScriptedClose : ShadowBluetoothGatt() {
    @Implementation
    override fun close() {
        onClose()
        super.close()
    }

    companion object {
        @Volatile var onClose: () -> Unit = {}
    }
}
