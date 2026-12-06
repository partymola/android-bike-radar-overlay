// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import es.jjrh.bikeradar.MissingPermission
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When home shows the row saying Android will stop the app: each condition
 *  flipped alone from a state that shows it. */
class BackgroundRestrictedGateTest {

    @Test
    fun restrictedWhileScanningShowsTheRow() {
        assertTrue(showBackgroundRestrictedRow(restricted = true, scanning = true, missing = null))
    }

    @Test
    fun notRestrictedShowsNoRow() {
        assertFalse(showBackgroundRestrictedRow(restricted = false, scanning = true, missing = null))
    }

    @Test
    fun scanningStoppedByTheRiderShowsNoRow() {
        assertFalse(showBackgroundRestrictedRow(restricted = true, scanning = false, missing = null))
    }

    @Test
    fun nearbyDevicesMissingShowsNoRow() {
        assertFalse(showBackgroundRestrictedRow(restricted = true, scanning = true, missing = MissingPermission.NEARBY_DEVICES))
    }

    @Test
    fun notificationsMissingStillShowsTheRow() {
        assertTrue(showBackgroundRestrictedRow(restricted = true, scanning = true, missing = MissingPermission.NOTIFICATIONS))
    }
}
