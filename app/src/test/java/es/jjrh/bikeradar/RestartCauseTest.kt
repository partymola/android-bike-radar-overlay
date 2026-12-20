// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RestartCauseTest {

    private val lastSeen = 1_000_000L

    /** The codes are stored in the attention item, so they never change. */
    @Test
    fun theStoredCodesAreFixed() {
        assertEquals(1, RestartCause.LOW_MEMORY)
        assertEquals(2, RestartCause.CRASHED)
        assertEquals(3, RestartCause.NOT_RESPONDING)
    }

    @Test
    fun eachReasonAndroidGivesClearlyIsNamed() {
        assertEquals(1, RestartCause.of(ApplicationExitInfo.REASON_LOW_MEMORY, lastSeen, lastSeen))
        assertEquals(2, RestartCause.of(ApplicationExitInfo.REASON_CRASH, lastSeen + 1, lastSeen))
        assertEquals(2, RestartCause.of(ApplicationExitInfo.REASON_CRASH_NATIVE, lastSeen + 1, lastSeen))
        assertEquals(3, RestartCause.of(ApplicationExitInfo.REASON_ANR, lastSeen + 1, lastSeen))
    }

    /** Force-stop, the app's own memory limit and the rest would be guesses. */
    @Test
    fun anyOtherReasonIsNotNamed() {
        for (reason in listOf(
            ApplicationExitInfo.REASON_UNKNOWN,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_OTHER,
            17,
        )) {
            assertNull("reason $reason", RestartCause.of(reason, lastSeen + 1, lastSeen))
        }
    }

    @Test
    fun noRecordIsNotNamed() {
        assertNull(RestartCause.of(null, null, lastSeen))
    }

    @Test
    fun anExitBeforeTheRideWasLastSeenIsAnotherProcess() {
        assertNull(RestartCause.of(ApplicationExitInfo.REASON_CRASH, lastSeen - 1, lastSeen))
    }

    // ── when the process died, on the monotonic clock ────────────────────────

    private val nowMono = 5_000_000L
    private val nowWall = 1_700_000_000_000L

    @Test
    fun theRecordedExitTimesTheDeath() {
        assertEquals(1_000_120_000L, RestartCause.diedAtWallMs(1_000_120_000L, 1_000_000_000L))
    }

    @Test
    fun anExitBeforeTheRideWasLastSeenLeavesItToTheCheckpoint() {
        assertEquals(1_000_000_000L, RestartCause.diedAtWallMs(999_999_999L, 1_000_000_000L))
    }

    @Test
    fun noExitLeavesItToTheCheckpoint() {
        assertEquals(1_000_000_000L, RestartCause.diedAtWallMs(null, 1_000_000_000L))
    }

    @Test
    fun theDeathIsTheSameDistanceBackOnTheMonotonicClock() {
        assertEquals(4_880_000L, RestartCause.diedAtMonoMs(nowWall - 120_000L, nowMono, nowWall))
    }

    @Test
    fun aDeathBeforeThisBootIsKeptBeforeIt() {
        assertEquals(-1_000_000L, RestartCause.diedAtMonoMs(nowWall - 6_000_000L, nowMono, nowWall))
    }

    @Test
    fun aDeathAfterTheStartIsHeldAtTheStart() {
        assertEquals(nowMono, RestartCause.diedAtMonoMs(nowWall + 60_000L, nowMono, nowWall))
    }
}
