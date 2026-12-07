// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.UrgentWarningEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The urgent-warning line and each warning's text, in English, Spanish and
 *  Polish. `_` stands for the no-break space that holds a number to its unit
 *  or its noun. */
@RunWith(RobolectricTestRunner::class)
class RideHistoryRareCueLineTest {

    private val res get() = ApplicationProvider.getApplicationContext<Application>().resources

    private fun nb(s: String) = s.replace('_', Char(0x00A0))

    /** The line's texts joined by the space between them, or null for a row that shows none. */
    private fun rideHistoryRareSummary(res: Resources, rec: RideHistoryRecord): String? = rideHistoryRareParts(res, rec).takeIf { it.isNotEmpty() }?.let { rideHistoryRareTexts(it, res.configuration.locales[0]).joinToString(" ") }

    private fun record(runs: Int = 0, drops: Int = 0, longestMs: Long = 0L, rideMs: Long = 3_600_000L) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 1_000L + rideMs,
        overtakes = 3,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        minLateralClearanceM = null,
        distanceKm = 5f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
        urgentWarningRuns = runs,
        radarDrops = drops,
        longestRadarDropMs = longestMs,
    )

    private fun entry(slowPath: Boolean, riderKmh: Int?) = UrgentWarningEntry(
        atMs = 1_000L,
        slowPath = slowPath,
        distanceBehindM = 9,
        closingKmh = 43,
        riderKmh = riderKmh,
        onCall = false,
    )

    @Test
    fun aRideWithNeitherShowsNoLine() {
        assertNull(rideHistoryRareSummary(res, record()))
    }

    @Test
    fun theWarningsAndDropsShareOneLine() {
        assertEquals(nb("1_urgent warning"), rideHistoryRareSummary(res, record(runs = 1)))
        assertEquals(nb("3_urgent warnings"), rideHistoryRareSummary(res, record(runs = 3)))
        assertEquals(nb("Radar disconnected once, for 16_s"), rideHistoryRareSummary(res, record(drops = 1, longestMs = 16_000L)))
        assertEquals(nb("Radar disconnected 2_times, longest 16_s"), rideHistoryRareSummary(res, record(drops = 2, longestMs = 16_000L)))
        assertEquals(
            nb("1_urgent warning_• radar disconnected 2_times, longest 2_min 5_s"),
            rideHistoryRareSummary(res, record(runs = 1, drops = 2, longestMs = 125_000L)),
        )
    }

    @Test
    fun durationsAreWholeSecondsThenMinutes() {
        assertEquals(nb("16_s"), rideHistoryDuration(res, 15_500L))
        assertEquals(nb("59_s"), rideHistoryDuration(res, 59_499L))
        assertEquals(nb("1_min"), rideHistoryDuration(res, 59_500L))
        assertEquals(nb("2_min 59_s"), rideHistoryDuration(res, 179_000L))
        assertEquals(nb("0_s"), rideHistoryDuration(res, -16_000L))
    }

    @Test
    fun aDropLongerThanTheRideReadsAsTheRidesLength() {
        for (ms in listOf(Long.MAX_VALUE, 3_000_000_000_000L, 2_520_001L)) {
            val stored = record(rideMs = 2_520_000L).toJsonLine().removeSuffix("}") + ""","radar_drops":2,"longest_drop_ms":$ms}"""
            assertEquals(
                nb("Radar disconnected 2_times, longest 42_min"),
                rideHistoryRareSummary(res, RideHistoryRecord.fromJsonLine(stored)!!),
            )
        }
        assertEquals(
            nb("Radar disconnected 2_times, longest 41_min 59_s"),
            rideHistoryRareSummary(res, record(drops = 2, longestMs = 2_519_000L, rideMs = 2_520_000L)),
        )
    }

    @Test
    fun aRideThatEndsBeforeItStartsShowsAZeroDropLength() {
        assertEquals(
            nb("Radar disconnected 2_times, longest 0_s"),
            rideHistoryRareSummary(res, record(drops = 2, longestMs = 16_000L, rideMs = -60_000L)),
        )
    }

    // A length past what the row can count reads as the most it can, never as a
    // negative time.
    @Test
    fun aLengthTooLongToCountReadsAsTheLongestTheRowCanShow() {
        for (ms in listOf(Long.MAX_VALUE, 3_000_000_000_000L)) {
            assertEquals(nb("35791394_min 7_s"), rideHistoryDuration(res, ms))
        }
    }

    @Test
    fun eachWarningSaysWhereTheRiderWasThenWhatTheRadarReported() {
        assertEquals(
            nb("You were stopped. The radar showed something 9_m behind, closing at 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = false, riderKmh = 0)),
        )
        assertEquals(
            nb("You were riding at about 12_km/h. The radar showed something 9_m behind, closing at 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = true, riderKmh = 12)),
        )
        assertEquals(
            nb("The radar showed something 9_m behind, closing at 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = true, riderKmh = null)),
        )
    }

    @Test
    fun theStoppedPathReadsAsStoppedWhateverTheSpeed() {
        val stopped = nb("You were stopped. The radar showed something 9_m behind, closing at 43_km/h.")
        assertEquals(stopped, rideHistoryUrgentBody(res, entry(slowPath = false, riderKmh = 2)))
        assertEquals(stopped, rideHistoryUrgentBody(res, entry(slowPath = false, riderKmh = null)))
    }

    @Test
    fun aSlowPathSpeedThatRoundsToZeroReadsAsStopped() {
        assertEquals(
            nb("You were stopped. The radar showed something 9_m behind, closing at 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = true, riderKmh = 0)),
        )
        assertEquals(
            nb("You were riding at about 1_km/h. The radar showed something 9_m behind, closing at 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = true, riderKmh = 1)),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun theSameInSpanish() {
        assertEquals(
            nb("2_avisos urgentes_• 1_desconexión del radar, de 16_s"),
            rideHistoryRareSummary(res, record(runs = 2, drops = 1, longestMs = 16_000L)),
        )
        assertEquals(
            nb("2_desconexiones del radar, la más larga de 16_s"),
            rideHistoryRareSummary(res, record(drops = 2, longestMs = 16_000L)),
        )
        assertEquals(
            nb("Con la bici parada. El radar mostró algo a 9_m por detrás, acercándose a 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = false, riderKmh = 0)),
        )
        assertEquals(
            nb("Ibas a unos 12_km/h. El radar mostró algo a 9_m por detrás, acercándose a 43_km/h."),
            rideHistoryUrgentBody(res, entry(slowPath = true, riderKmh = 12)),
        )
    }

    @Test
    @Config(qualifiers = "+pl")
    fun oneDropInPolish() {
        assertEquals(nb("1_rozłączenie radaru, trwające 16_s"), rideHistoryRareSummary(res, record(drops = 1, longestMs = 16_000L)))
    }
}
