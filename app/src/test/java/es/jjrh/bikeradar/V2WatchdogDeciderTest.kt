// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the rear-radar V2 data-flow watchdog staleness decision: the
 * strictly-greater teardown boundary and the zero-stamp guard. Plain JVM:
 * the decider takes nowMs as an argument, so there is no clock to mock (the
 * production caller supplies SystemClock.elapsedRealtime()).
 */
class V2WatchdogDeciderTest {

    private val stall = 5_000L

    @Test fun aZeroStampIsNeverStale() {
        assertFalse(V2WatchdogDecider.isStale(nowMs = 1_000_000L, lastFrameMs = 0L, stallMs = stall))
    }

    @Test fun underThresholdIsFresh() {
        assertFalse(V2WatchdogDecider.isStale(nowMs = 104_999L, lastFrameMs = 100_000L, stallMs = stall))
    }

    @Test fun exactlyAtThresholdIsStillFresh() {
        // age == stall is NOT stale (strictly-greater), matching the prior inline `ageMs > STALL`.
        assertFalse(V2WatchdogDecider.isStale(nowMs = 105_000L, lastFrameMs = 100_000L, stallMs = stall))
    }

    @Test fun pastThresholdIsStale() {
        assertTrue(V2WatchdogDecider.isStale(nowMs = 105_001L, lastFrameMs = 100_000L, stallMs = stall))
    }
}
