// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlinx.coroutines.delay

/**
 * Three jittered attempts at a light-mode GATT write, shared by the camera and
 * radar light paths. [write] returns true once the device ACKs the write; note
 * for the radar that confirms receipt, not that the light element actually
 * changed (the radar can't be read back). [stop] is asked before each try,
 * and true gives up with false.
 */
internal suspend fun applyWithRetry(stop: () -> Boolean = { false }, write: suspend () -> Boolean): Boolean {
    if (stop()) return false
    if (write()) return true
    delay(500 + (100 * (Math.random() * 2 - 1)).toLong())
    if (stop()) return false
    if (write()) return true
    delay(1500 + (300 * (Math.random() * 2 - 1)).toLong())
    if (stop()) return false
    return write()
}
