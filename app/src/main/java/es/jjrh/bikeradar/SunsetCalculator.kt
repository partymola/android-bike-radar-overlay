// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Computes sunrise and sunset times for arbitrary lat/lon.
 *
 * Algorithm: NOAA Solar Calculator, https://www.esrl.noaa.gov/gmd/grad/solcalc/
 * (public domain). The formula series used here matches the NOAA spreadsheet
 * computations for solar zenith = 90.833° (geometric centre on the horizon
 * with standard atmospheric refraction).
 *
 * Defaults to London (51.5074°N, 0.1278°W - Trafalgar Square reference)
 * when callers do not supply a location. Accuracy: within 1-2 minutes of
 * tabulated NOAA values across the cited test cases.
 *
 * A 10 km position error shifts computed sunrise by approximately 1 minute,
 * so callers supplying COARSE-grade locations get the same accuracy as
 * callers supplying FINE-grade ones.
 */
object SunsetCalculator {

    const val LONDON_LAT_DEG = 51.5074
    const val LONDON_LON_DEG = -0.1278
    private const val ZENITH_DEG = 90.833

    /** The sunrise and sunset around the moment asked about, each null on a day
     *  without one, and whether it is [night] then. After sunset [sunriseMs] is
     *  the next morning's (`afterSunsetTheSunriseIsTheNextMornings`). */
    data class Day(val sunriseMs: Long?, val sunsetMs: Long?, val night: Boolean)

    /**
     * The day at ([latDeg], [lonDeg]) that [nowMs] falls in, midnight to
     * midnight by the sun there. Never by the phone's date, which can be
     * another one: a day ahead in Samoa, or tomorrow's already before a late
     * sunset in the far north (`theDayIsTheSunsAndNotTheCalendars`).
     */
    fun dayAt(nowMs: Long, latDeg: Double, lonDeg: Double): Day {
        val date = Instant.ofEpochMilli(nowMs).plusSeconds((lonDeg * 240).toLong()).atOffset(ZoneOffset.UTC).toLocalDate()
        val sunsetMs = sunsetEpochMs(date, latDeg, lonDeg)
        val sunHasSet = sunsetMs != null && nowMs >= sunsetMs
        val sunriseMs = sunriseEpochMs(if (sunHasSet) date.plusDays(1) else date, latDeg, lonDeg)
        return Day(sunriseMs, sunsetMs, isNight(nowMs, sunriseMs, sunsetMs))
    }

    /**
     * Returns the sunset instant for [date] at ([latDeg], [lonDeg]) as an
     * epoch millisecond timestamp.
     *
     * Returns null if the sun does not set on that date (polar night /
     * midnight sun at high latitudes).
     */
    fun sunsetEpochMs(
        date: LocalDate,
        latDeg: Double = LONDON_LAT_DEG,
        lonDeg: Double = LONDON_LON_DEG,
    ): Long? = eventEpochMs(date, latDeg, lonDeg, sunset = true)

    /** Sunrise on [date] at ([latDeg], [lonDeg]) as epoch milliseconds. */
    fun sunriseEpochMs(
        date: LocalDate,
        latDeg: Double = LONDON_LAT_DEG,
        lonDeg: Double = LONDON_LON_DEG,
    ): Long? = eventEpochMs(date, latDeg, lonDeg, sunset = false)

    /**
     * Whether [nowMs] is night: before [sunriseMs], or at/after [sunsetMs]. A
     * null bound contributes no night signal from that side, so with both null
     * it returns false (treat as day). Boundary semantics: exactly sunrise is
     * day, exactly sunset is night.
     */
    fun isNight(nowMs: Long, sunriseMs: Long?, sunsetMs: Long?): Boolean = (sunriseMs != null && nowMs < sunriseMs) ||
        (sunsetMs != null && nowMs >= sunsetMs)

    private fun eventEpochMs(date: LocalDate, latDeg: Double, lonDeg: Double, sunset: Boolean): Long? {
        val utcMinutes =
            (
                if (sunset) {
                    sunsetUtcMinutes(date.year, date.monthValue, date.dayOfMonth, latDeg, lonDeg)
                } else {
                    sunriseUtcMinutes(date.year, date.monthValue, date.dayOfMonth, latDeg, lonDeg)
                }
                )
                ?: return null
        // The event can fall on the UTC day before or after [date], so the
        // minutes can be negative or pass 1440.
        return date.atStartOfDay(ZoneOffset.UTC).toInstant().plusSeconds((utcMinutes * 60).toLong()).toEpochMilli()
    }

    /**
     * Convenience: [ZonedDateTime] in [zone] for the sunset on [date].
     * Caller supplies the desired display zone (typically
     * `ZoneId.systemDefault()`); the lat/lon defaults to London.
     */
    fun sunsetZdt(
        date: LocalDate,
        zone: ZoneId = ZoneId.of("Europe/London"),
        latDeg: Double = LONDON_LAT_DEG,
        lonDeg: Double = LONDON_LON_DEG,
    ): ZonedDateTime? {
        val ms = sunsetEpochMs(date, latDeg, lonDeg) ?: return null
        return ZonedDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
    }

    // ── NOAA formula chain ───────────────────────────────────────────────────

    private fun sunsetUtcMinutes(year: Int, month: Int, day: Int, latDeg: Double, lonDeg: Double): Double? = sunEventUtcMinutes(year, month, day, latDeg, lonDeg, sign = +1.0)

    private fun sunriseUtcMinutes(year: Int, month: Int, day: Int, latDeg: Double, lonDeg: Double): Double? = sunEventUtcMinutes(year, month, day, latDeg, lonDeg, sign = -1.0)

    private fun sunEventUtcMinutes(
        year: Int,
        month: Int,
        day: Int,
        latDeg: Double,
        lonDeg: Double,
        sign: Double,
    ): Double? {
        val t = julianCentury(julianDay(year, month, day))
        val sunDecRad = Math.toRadians(sunDeclination(t))
        val latRad = Math.toRadians(latDeg)
        val zenRad = Math.toRadians(ZENITH_DEG)
        val cosHa = (Math.cos(zenRad) - Math.sin(latRad) * Math.sin(sunDecRad)) /
            (Math.cos(latRad) * Math.cos(sunDecRad))
        if (cosHa > 1.0 || cosHa < -1.0) return null
        val hourAngleDeg = Math.toDegrees(Math.acos(cosHa))
        val noonUtc = solarNoonUtcMinutes(t, lonDeg)
        return noonUtc + sign * hourAngleDeg * 4.0
    }

    private fun solarNoonUtcMinutes(t: Double, lonDeg: Double): Double = 720.0 - 4.0 * lonDeg - equationOfTime(t)

    private fun julianDay(year: Int, month: Int, day: Int): Double {
        var y = year
        var m = month
        if (m <= 2) {
            y--
            m += 12
        }
        val a = y / 100
        val b = 2 - a + a / 4
        return (365.25 * (y + 4716)).toLong() + (30.6001 * (m + 1)).toLong() + day + b - 1524.5
    }

    private fun julianCentury(jd: Double): Double = (jd - 2451545.0) / 36525.0

    private fun sunMeanLongitude(t: Double): Double = (280.46646 + t * (36000.76983 + t * 0.0003032)) % 360.0

    private fun sunMeanAnomaly(t: Double): Double = 357.52911 + t * (35999.05029 - 0.0001537 * t)

    private fun equationOfCenter(t: Double): Double {
        val mRad = Math.toRadians(sunMeanAnomaly(t))
        return Math.sin(mRad) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            Math.sin(2.0 * mRad) * (0.019993 - 0.000101 * t) +
            Math.sin(3.0 * mRad) * 0.000289
    }

    private fun sunApparentLongitude(t: Double): Double {
        val omega = 125.04 - 1934.136 * t
        return sunMeanLongitude(t) + equationOfCenter(t) - 0.00569 -
            0.00478 * Math.sin(Math.toRadians(omega))
    }

    private fun obliquityCorrection(t: Double): Double {
        val e0 = 23.0 + (26.0 + (21.448 - t * (46.8150 + t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
        return e0 + 0.00256 * Math.cos(Math.toRadians(125.04 - 1934.136 * t))
    }

    private fun sunDeclination(t: Double): Double = Math.toDegrees(
        Math.asin(
            Math.sin(Math.toRadians(obliquityCorrection(t))) *
                Math.sin(Math.toRadians(sunApparentLongitude(t))),
        ),
    )

    private fun equationOfTime(t: Double): Double {
        val eps = Math.toRadians(obliquityCorrection(t))
        val l0r = Math.toRadians(sunMeanLongitude(t))
        val ecc = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)
        val mr = Math.toRadians(sunMeanAnomaly(t))
        val y = Math.tan(eps / 2.0).let { it * it }
        return 4.0 * Math.toDegrees(
            y * Math.sin(2.0 * l0r) -
                2.0 * ecc * Math.sin(mr) +
                4.0 * ecc * y * Math.sin(mr) * Math.cos(2.0 * l0r) -
                0.5 * y * y * Math.sin(4.0 * l0r) -
                1.25 * ecc * ecc * Math.sin(2.0 * mr),
        )
    }
}
