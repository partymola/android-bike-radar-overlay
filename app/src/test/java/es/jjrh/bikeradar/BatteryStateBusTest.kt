// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BatteryStateBusTest {

    @Before fun reset() {
        BatteryStateBus.clearForTest()
    }

    @After fun tearDown() {
        // BatteryStateBus is a process-wide singleton; empty it so entries
        // don't leak into the next test.
        BatteryStateBus.clearForTest()
    }

    @Test fun onlyAPercentageIsTakenAndARefusalKeepsTheLastReading() {
        assertTrue(BatteryStateBus.update(BatteryEntry("radar", "R", 0)))
        assertTrue(BatteryStateBus.update(BatteryEntry("radar", "R", 100)))
        assertFalse(BatteryStateBus.update(BatteryEntry("radar", "R", 101)))
        assertFalse(BatteryStateBus.update(BatteryEntry("radar", "R", 255)))
        assertFalse(BatteryStateBus.update(BatteryEntry("radar", "R", -1)))
        assertEquals(100, BatteryStateBus.entries.value["radar"]?.pct)
        assertFalse(BatteryStateBus.update(BatteryEntry("cam", "C", 101)))
        assertNull(BatteryStateBus.entries.value["cam"])
    }

    @Test fun markSeenNoOpOnUnknownSlug() {
        BatteryStateBus.markSeen("nonexistent_slug_xyz", nowMs = 60_000L)
        assertNull(BatteryStateBus.entries.value["nonexistent_slug_xyz"])
    }

    @Test fun markSeenStampsBothClocksAndKeepsTheReading() {
        BatteryStateBus.update(
            BatteryEntry("dashcam3", "Front Cam 2", 70, readAtMs = 1_000L, lastSeenElapsedMs = 2_000L),
        )
        BatteryStateBus.markSeen("dashcam3", nowMs = 60_000L, elapsedMs = 65_000L)
        val e = BatteryStateBus.entries.value["dashcam3"]
        // markSeen must refresh the monotonic freshness clock the walk-away
        // alarm reads, not just the wall readAtMs - else the alarm silently
        // stops firing between full GATT reads.
        assertEquals(65_000L, e?.lastSeenElapsedMs)
        assertEquals(60_000L, e?.readAtMs)
        assertEquals("Front Cam 2", e?.name)
        assertEquals(70, e?.pct)
    }
}
