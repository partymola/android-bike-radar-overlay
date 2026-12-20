// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which mid-ride restart a start reports. */
class RestartDebtTest {

    private fun checkpoint(partial: Boolean) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 9_000L,
        overtakes = 5,
        closePasses = 1,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = 30,
        closingSpeedP90Kmh = 25,
        minLateralClearanceM = 1.2f,
        distanceKm = 3f,
        exposureSeconds = 600L,
        alertsPerKm = 0.5f,
        tightestPassClearanceM = 1.2f,
        tightestPassClosingKmh = 30,
        partial = partial,
    )

    private val owed = RestartDebt(pid = 4242, rideLastSeenMs = 2_000L, diedAtWallMs = 2_500L)

    /** The exit the new death's process recorded; only a new death asks. */
    private fun exitAt(ms: Long?): () -> Long? = { ms }

    private val noLookup: () -> Long? = { throw AssertionError("only a new death looks its exit up") }

    @Test
    fun aMidRideDeathIsReportedWithItsOwnProcessCheckpointAndExit() {
        assertEquals(RestartDebt(5151, 9_000L, 9_500L), RestartDebt.atStart(true, checkpoint(partial = true), 5151, null, exitAt(9_500L)))
    }

    @Test
    fun aMidRideDeathWithNoExitIsTimedFromItsCheckpoint() {
        assertEquals(RestartDebt(5151, 9_000L, 9_000L), RestartDebt.atStart(true, checkpoint(partial = true), 5151, null, exitAt(null)))
    }

    @Test
    fun aNewMidRideDeathTakesThePlaceOfOneStillOwed() {
        assertEquals(RestartDebt(5151, 9_000L, 9_500L), RestartDebt.atStart(true, checkpoint(partial = true), 5151, owed, exitAt(9_500L)))
    }

    /** The process in between died too, before its leftover was worth a
     *  checkpoint: the latest death is named, and the ride's last checkpoint
     *  and its death kept. */
    @Test
    fun anUncleanDeathWithNoCheckpointNamesTheLatestProcess() {
        assertEquals(RestartDebt(5151, 2_000L, 2_500L), RestartDebt.atStart(true, null, 5151, owed, noLookup))
    }

    @Test
    fun anUncleanDeathAfterItsRadarWentOffNamesTheLatestProcessToo() {
        assertEquals(RestartDebt(5151, 2_000L, 2_500L), RestartDebt.atStart(true, checkpoint(partial = false), 5151, owed, noLookup))
    }

    @Test
    fun anUncleanDeathWithNoRecordedProcessKeepsTheOneOwed() {
        assertEquals(owed, RestartDebt.atStart(true, null, null, owed, noLookup))
    }

    /** The start before stopped for want of Nearby devices, cleanly. */
    @Test
    fun aCleanStartReportsTheOneOwed() {
        assertEquals(owed, RestartDebt.atStart(false, null, 5151, owed, noLookup))
    }

    @Test
    fun aCleanStartWithNothingOwedReportsNothing() {
        assertNull(RestartDebt.atStart(false, null, 5151, null, noLookup))
    }

    @Test
    fun aDeathAfterTheRadarWentOffReportsNothing() {
        assertNull(RestartDebt.atStart(true, checkpoint(partial = false), 5151, null, noLookup))
    }

    @Test
    fun aPartialCheckpointLeftByACleanStopReportsNothing() {
        assertNull(RestartDebt.atStart(false, checkpoint(partial = true), 5151, null, noLookup))
    }
}
