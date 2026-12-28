// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins the manual-location persistence contract: exact [Double] round-trip via
 * raw bits, unset reads as null, and [Prefs.setManualLocation] writes or clears
 * BOTH keys in one transaction (never leaving a half-set new-lat + stale-lon
 * pair). The light auto-switch resolves its sunrise/sunset location from these,
 * so a storage regression would silently feed the wrong switch time.
 */
@RunWith(RobolectricTestRunner::class)
class ManualLocationPrefsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPrefs() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    @After
    fun tearDown() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    @Test
    fun defaultIsNull() {
        val prefs = Prefs(app)
        assertNull(prefs.manualLocationLat)
        assertNull(prefs.manualLocationLon)
    }

    @Test
    fun roundTripsBoundaryAndZeroValues() {
        // A fresh instance reads from SharedPreferences, not an in-memory cache;
        // delta 0.0 asserts the exact bits survived toRawBits/fromBits.
        val cases = listOf(90.0 to 180.0, -90.0 to -180.0, 0.0 to 0.0, 0.000123 to -0.000456)
        for ((lat, lon) in cases) {
            Prefs(app).setManualLocation(lat, lon)
            assertEquals(lat, Prefs(app).manualLocationLat!!, 0.0)
            assertEquals(lon, Prefs(app).manualLocationLon!!, 0.0)
        }
    }

    @Test
    fun aNullInEitherArgumentClearsBothKeys() {
        val prefs = Prefs(app)
        for ((lat, lon) in listOf(null to 2.35, 48.85 to null, null to null)) {
            prefs.setManualLocation(48.85, 2.35)
            prefs.setManualLocation(lat, lon)
            assertNull("$lat, $lon", Prefs(app).manualLocationLat)
            assertNull("$lat, $lon", Prefs(app).manualLocationLon)
        }
    }
}
