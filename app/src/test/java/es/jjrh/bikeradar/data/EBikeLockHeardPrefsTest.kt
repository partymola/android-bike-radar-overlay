// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.EBikeLockReport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where the eBike lock state the phone last heard is kept, and whether the
 *  drive battery was sent. */
@RunWith(RobolectricTestRunner::class)
class EBikeLockHeardPrefsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    @After
    fun clear() {
        for (file in listOf("bike_radar_prefs", "bike_radar_learned")) {
            app.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun itIsKeptOutsideTheSettingsFileTheBackupCarries() {
        Prefs(app).apply {
            ebikeLockHeard = EBikeLockReport(true, "1970-01-01T10:00:00Z")
            ebikeLockDelivered = true
            ebikeLockRetirePending = true
            ebikeBatterySent = true
        }
        assertEquals(
            setOf("ebike_lock_heard_locked", "ebike_lock_heard_since", "ebike_lock_delivered", "ebike_lock_retire_pending", "ebike_battery_sent"),
            app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all.keys,
        )
        assertTrue("nothing of it in the backed-up settings", app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun aNewStateStoredIsNotDelivered() {
        val prefs = Prefs(app)
        prefs.ebikeLockHeard = EBikeLockReport(true, "1970-01-01T10:00:00Z")
        prefs.ebikeLockDelivered = true
        prefs.ebikeLockHeard = EBikeLockReport(false, "1970-01-01T10:00:01Z")
        assertFalse(prefs.ebikeLockDelivered)
    }

    @Test
    fun switchingEBikeDataOffDeletesItAndLeavesOnlyTheRetirementMarker() {
        val prefs = Prefs(app)
        prefs.eBikeDataEnabled = true
        prefs.ebikeLockHeard = EBikeLockReport(true, "1970-01-01T10:00:00Z")
        prefs.ebikeLockDelivered = true
        prefs.eBikeDataEnabled = false
        assertNull(prefs.ebikeLockHeard)
        assertEquals(
            mapOf("ebike_lock_retire_pending" to true),
            app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all,
        )
    }

    @Test
    fun switchingEBikeDataOffAfterADriveBatteryWasSentWithNoLockLeavesOnlyTheRetirementMarker() {
        val prefs = Prefs(app)
        prefs.eBikeDataEnabled = true
        prefs.ebikeBatterySent = true
        prefs.eBikeDataEnabled = false
        assertFalse(prefs.ebikeBatterySent)
        assertEquals(
            mapOf("ebike_lock_retire_pending" to true),
            app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all,
        )
    }

    @Test
    fun switchingEBikeDataOffWithNothingStoredLeavesNoMarker() {
        Prefs(app).eBikeDataEnabled = false
        assertTrue(app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun switchingEBikeDataOnKeepsIt() {
        val prefs = Prefs(app)
        prefs.ebikeLockHeard = EBikeLockReport(true, "1970-01-01T10:00:00Z")
        prefs.eBikeDataEnabled = true
        assertEquals(EBikeLockReport(true, "1970-01-01T10:00:00Z"), prefs.ebikeLockHeard)
    }

    @Test
    fun itReadsBackAsWrittenAndClearsWhole() {
        Prefs(app).ebikeLockHeard = EBikeLockReport(false, "1970-01-01T10:00:00Z")
        assertEquals(EBikeLockReport(false, "1970-01-01T10:00:00Z"), Prefs(app).ebikeLockHeard)
        Prefs(app).ebikeLockHeard = null
        assertNull(Prefs(app).ebikeLockHeard)
        assertTrue(app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test
    fun theBundleDoesNotCarryIt() {
        Prefs(app).ebikeLockHeard = EBikeLockReport(true, "1970-01-01T10:00:00Z")
        val dump = Prefs(app).dumpAll()
        assertFalse(dump, dump.contains("1970-01-01T10:00:00Z"))
        assertFalse(dump, dump.contains("ebike_lock"))
    }
}
