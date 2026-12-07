// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RideHistoryRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * The stats segments of a ride row, in each locale: the vehicles detected
 * behind, the approximate count that passed with the close passes nested in it,
 * the tightest clearance. A no-break space, written `_` here, joins each count
 * to the approximation word before it or else to the noun after it, and each
 * figure to its unit. The row lays each segment out whole; how the line breaks is pinned
 * by the `RideHistorySnapshotTest` goldens.
 */
@RunWith(RobolectricTestRunner::class)
class RideHistoryStatsLineTest {

    private val res get() = ApplicationProvider.getApplicationContext<Application>().resources

    private fun record(
        detected: Int = 37,
        passed: Int? = 8,
        close: Int = 1,
        counted: Boolean? = true,
        tightest: Float? = 0.8f,
    ) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 2_000L,
        overtakes = detected,
        closePasses = close,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        minLateralClearanceM = null,
        distanceKm = 5f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = tightest,
        tightestPassClosingKmh = null,
        closePassesCounted = counted,
        vehiclesPassed = passed,
    )

    private val en = Locale.UK
    private val es = Locale.forLanguageTag("es-ES")
    private val pl = Locale.forLanguageTag("pl-PL")

    private fun line(rec: RideHistoryRecord, locale: Locale) = rideHistoryStatsSegments(res, locale, rec)

    private fun nb(s: String) = s.replace('_', Char(0x00A0))

    private fun segments(vararg parts: String) = parts.map(::nb)

    // ── English ──────────────────────────────────────────────────────────────

    @Test
    fun aCountedRideNestsItsClosePassesInThePassedCount() {
        assertEquals(
            segments("37_vehicles detected behind", "about_8 passed you (1_close)", "tightest 0.8_m"),
            line(record(), en),
        )
    }

    @Test
    fun moreClosePassesThanPassedReadsAsAcceptedWithAZeroPassed() {
        assertEquals(
            segments("37_vehicles detected behind", "about_0 passed you (1_close)", "tightest 0.8_m"),
            line(record(passed = 0), en),
        )
    }

    @Test
    fun aRideWithNoPassedFigureShowsItsClosePassesAlone() {
        assertEquals(
            segments("37_vehicles detected behind", "1_close pass", "tightest 0.8_m"),
            line(record(passed = null), en),
        )
        assertEquals(
            segments("37_vehicles detected behind", "3_close passes", "tightest 0.8_m"),
            line(record(passed = null, close = 3), en),
        )
    }

    @Test
    fun anUncountedRideShowsNoClosePassFigureAndKeepsItsPassedCount() {
        assertEquals(
            segments("37_vehicles detected behind", "about_8 passed you", "tightest 0.8_m"),
            line(record(counted = false), en),
        )
        assertEquals(
            segments("37_vehicles detected behind", "tightest 0.8_m"),
            line(record(counted = false, passed = null), en),
        )
        assertEquals(
            segments("37_vehicles detected behind", "about_1 passed you", "tightest 0.8_m"),
            line(record(counted = false, passed = 1), en),
        )
    }

    @Test
    fun aRideOfUnknownCountingNestsItsClosePassesLikeACountedOne() {
        assertEquals(
            segments("37_vehicles detected behind", "about_8 passed you (1_close)", "tightest 0.8_m"),
            line(record(counted = null), en),
        )
    }

    @Test
    fun singularsAndAMissingTightestFigure() {
        assertEquals(
            segments("1_vehicle detected behind", "about_1 passed you (1_close)"),
            line(record(detected = 1, passed = 1, tightest = null), en),
        )
        assertEquals(
            segments("0_vehicles detected behind", "about_0 passed you (0_close)"),
            line(record(detected = 0, passed = 0, close = 0, tightest = null), en),
        )
    }

    // ── Spanish ──────────────────────────────────────────────────────────────

    @Test
    @Config(qualifiers = "+es")
    fun aCountedRideNestsItsClosePassesInThePassedCountInSpanish() {
        assertEquals(
            segments("37_vehículos detectados detrás", "unos_8 adelantamientos (1_ajustado)", "mínimo 0,8_m"),
            line(record(), es),
        )
        assertEquals(
            segments("37_vehículos detectados detrás", "unos_8 adelantamientos (3_ajustados)", "mínimo 0,8_m"),
            line(record(close = 3), es),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun moreClosePassesThanPassedReadsAsAcceptedWithAZeroPassedInSpanish() {
        assertEquals(
            segments("37_vehículos detectados detrás", "unos_0 adelantamientos (1_ajustado)", "mínimo 0,8_m"),
            line(record(passed = 0), es),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun aRideWithNoPassedFigureShowsItsClosePassesAloneInSpanish() {
        assertEquals(
            segments("37_vehículos detectados detrás", "1_adelantamiento ajustado", "mínimo 0,8_m"),
            line(record(passed = null), es),
        )
        assertEquals(
            segments("37_vehículos detectados detrás", "3_adelantamientos ajustados", "mínimo 0,8_m"),
            line(record(passed = null, close = 3), es),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun anUncountedRideShowsNoClosePassFigureInSpanish() {
        assertEquals(
            segments("37_vehículos detectados detrás", "unos_8 adelantamientos", "mínimo 0,8_m"),
            line(record(counted = false), es),
        )
        assertEquals(
            segments("37_vehículos detectados detrás", "mínimo 0,8_m"),
            line(record(counted = false, passed = null), es),
        )
        assertEquals(
            segments("37_vehículos detectados detrás", "aprox._1 adelantamiento", "mínimo 0,8_m"),
            line(record(counted = false, passed = 1), es),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun aSingleVehicleReadsInTheSingularInSpanish() {
        assertEquals(
            segments("1_vehículo detectado detrás", "aprox._1 adelantamiento (1_ajustado)"),
            line(record(detected = 1, passed = 1, tightest = null), es),
        )
    }

    // ── Polish ───────────────────────────────────────────────────────────────

    @Test
    @Config(qualifiers = "+pl")
    fun aCountedRideNestsItsClosePassesInThePassedCountInPolish() {
        assertEquals(
            segments("37_pojazdów wykrytych z tyłu", "około_8 wyprzedzeń (1_bliskie)", "najbliższe: 0,8_m"),
            line(record(), pl),
        )
        assertEquals(
            segments("2_pojazdy wykryte z tyłu", "około_1 wyprzedzenia (3_bliskie)"),
            line(record(detected = 2, passed = 1, close = 3, tightest = null), pl),
        )
        assertEquals(
            segments("1_pojazd wykryty z tyłu", "około_2 wyprzedzeń (5_bliskich)"),
            line(record(detected = 1, passed = 2, close = 5, tightest = null), pl),
        )
    }

    @Test
    @Config(qualifiers = "+pl")
    fun theClosePassesAloneAndAnUncountedRideInPolish() {
        assertEquals(
            segments("37_pojazdów wykrytych z tyłu", "1_bliskie wyprzedzenie"),
            line(record(passed = null, tightest = null), pl),
        )
        assertEquals(
            segments("37_pojazdów wykrytych z tyłu", "3_bliskie wyprzedzenia"),
            line(record(passed = null, close = 3, tightest = null), pl),
        )
        assertEquals(
            segments("37_pojazdów wykrytych z tyłu", "5_bliskich wyprzedzeń"),
            line(record(passed = null, close = 5, tightest = null), pl),
        )
        assertEquals(
            segments("37_pojazdów wykrytych z tyłu", "około_1 wyprzedzenia"),
            line(record(counted = false, passed = 1, tightest = null), pl),
        )
        assertEquals(
            segments("37_pojazdów wykrytych z tyłu", "około_8 wyprzedzeń"),
            line(record(counted = false, tightest = null), pl),
        )
    }

    // ── distance ─────────────────────────────────────────────────────────────

    @Test
    fun theDistanceIsHeldToItsUnit() {
        assertEquals(nb("12.4_km"), res.getString(R.string.ride_history_km_value, "12.4"))
    }

    @Test
    @Config(qualifiers = "+es")
    fun theDistanceIsHeldToItsUnitInSpanish() {
        assertEquals(nb("12,4_km"), res.getString(R.string.ride_history_km_value, "12,4"))
    }

    @Test
    @Config(qualifiers = "+pl")
    fun theDistanceIsHeldToItsUnitInPolish() {
        assertEquals(nb("12,4_km"), res.getString(R.string.ride_history_km_value, "12,4"))
    }

    // ── wrapping ─────────────────────────────────────────────────────────────

    @Test
    fun theRowEndsEverySegmentButTheLastWithABulletHeldToIt() {
        assertEquals(
            segments("37_vehicles detected behind_•", "about_8 passed you (1_close)_•", "tightest 0.8_m"),
            rideHistoryStatsTexts(line(record(), en)),
        )
        assertEquals(
            segments("37_vehicles detected behind"),
            rideHistoryStatsTexts(line(record(counted = false, passed = null, tightest = null), en)),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun theRowEndsEverySegmentButTheLastWithABulletHeldToItInSpanish() {
        assertEquals(
            segments("37_vehículos detectados detrás_•", "unos_8 adelantamientos (1_ajustado)_•", "mínimo 0,8_m"),
            rideHistoryStatsTexts(line(record(), es)),
        )
    }

    // The close passes in brackets may move to the next line on their own.
    private val shapes = listOf(
        record(),
        record(passed = null),
        record(counted = false),
        record(counted = false, passed = 1),
        record(detected = 1, passed = 1),
    )

    private fun heldToItsBracket(rec: RideHistoryRecord, locale: Locale) = line(rec, locale).any { it.contains(nb("_(")) }

    @Test
    fun noBracketIsHeldToTheTextBeforeIt() {
        for (rec in shapes) assertFalse(line(rec, en).toString(), heldToItsBracket(rec, en))
    }

    @Test
    @Config(qualifiers = "+es")
    fun noSpanishBracketIsHeldToTheTextBeforeIt() {
        for (rec in shapes) assertFalse(line(rec, es).toString(), heldToItsBracket(rec, es))
    }

    @Test
    @Config(qualifiers = "+pl")
    fun noPolishBracketIsHeldToTheTextBeforeIt() {
        for (rec in shapes) assertFalse(line(rec, pl).toString(), heldToItsBracket(rec, pl))
    }
}
