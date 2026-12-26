// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothDevice

/** A paired list with nothing on it that calls [onRead] each time it is read. */
internal class EmptyPairedList(private val onRead: () -> Unit) : AbstractSet<BluetoothDevice>() {
    override val size = 0

    override fun iterator(): Iterator<BluetoothDevice> {
        onRead()
        return emptySet<BluetoothDevice>().iterator()
    }
}
