// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The rides Home Assistant got, and the start before which none is sent, kept
 *  in the file left out of backups, so a restore does not send old rides. */
@RunWith(RobolectricTestRunner::class)
class StoredRideFinalMemoryTest {

    private val learned = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(Prefs.LEARNED_FILE, Context.MODE_PRIVATE)

    @After fun tearDown() {
        learned.edit().clear().commit()
    }

    @Test fun aFreshInstallHasNoBaselineAndNothingDelivered() {
        val memory = StoredRideFinalMemory(learned)
        assertNull(memory.baseline)
        assertEquals(emptySet<Long>(), memory.delivered)
    }

    @Test fun whatIsStoredOutlivesTheInstanceInTheLearnedFile() {
        StoredRideFinalMemory(learned).apply {
            delivered = setOf(700_000_000_000L, 700_003_600_000L)
            baseline = 699_999_999_999L
        }
        val again = StoredRideFinalMemory(learned)
        assertEquals(setOf(700_000_000_000L, 700_003_600_000L), again.delivered)
        assertEquals(699_999_999_999L, again.baseline)
        assertEquals(setOf("ride_final_delivered", "ride_final_baseline"), learned.all.keys.filterTo(HashSet()) { it.startsWith("ride_final") })
    }

    @Test fun aBaselineBeforeAnyRideIsStoredToo() {
        StoredRideFinalMemory(learned).baseline = Long.MIN_VALUE
        assertEquals(Long.MIN_VALUE, StoredRideFinalMemory(learned).baseline)
    }
}
