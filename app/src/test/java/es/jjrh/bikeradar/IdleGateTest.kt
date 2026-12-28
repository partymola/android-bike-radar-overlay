// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleGateTest {

    @Test
    fun radarConnectedIgnoresOffStamp() {
        // radarGattActive should win regardless of a stale off-stamp, or none.
        for (offSince in listOf(null, 0L)) {
            assertTrue(
                "off since $offSince",
                IdleGate.shouldRefreshDashcam(
                    radarGattActive = true,
                    radarOffSinceMs = offSince,
                    nowMs = Long.MAX_VALUE,
                ),
            )
        }
    }

    @Test
    fun neverConnectedReturnsFalse() {
        assertFalse(
            IdleGate.shouldRefreshDashcam(
                radarGattActive = false,
                radarOffSinceMs = null,
                nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun justDisconnectedReturnsTrue() {
        assertTrue(
            IdleGate.shouldRefreshDashcam(
                radarGattActive = false,
                radarOffSinceMs = 1_000L,
                nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun withinWindowReturnsTrue() {
        assertTrue(
            IdleGate.shouldRefreshDashcam(
                radarGattActive = false,
                radarOffSinceMs = 1_000L,
                nowMs = 1_000L + 899_999L,
            ),
        )
    }

    @Test
    fun atBoundaryReturnsFalse() {
        // strict < semantics
        assertFalse(
            IdleGate.shouldRefreshDashcam(
                radarGattActive = false,
                radarOffSinceMs = 1_000L,
                nowMs = 1_000L + 900_000L,
            ),
        )
    }

    @Test
    fun anOffStampAheadOfTheClockReturnsTrue() {
        // The caller's clock never steps back, so this is an invariant of the
        // gate rather than a path a ride takes: when in doubt, keep reading.
        assertTrue(
            IdleGate.shouldRefreshDashcam(
                radarGattActive = false,
                radarOffSinceMs = 2_000L,
                nowMs = 1_000L,
            ),
        )
    }

    @Test
    fun dashcamWindowLetsTheLongestThresholdSoundTwice() {
        // A camera only the probe hears stops being heard soon after the
        // window closes, which ends its walk-away alarm. At the Settings
        // slider's longest threshold (120 s) it still sounds at the threshold
        // and again 5 min later.
        assertTrue(IdleGate.DASHCAM_POST_DISCONNECT_WINDOW_MS >= 120_000L + 300_000L)
        assertEquals(900_000L, IdleGate.DASHCAM_POST_DISCONNECT_WINDOW_MS)
    }
}
