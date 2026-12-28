// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure, framework-free render math for [RadarOverlayView].
 *
 * The overlay is a Canvas [android.view.View] that JaCoCo cannot line-cover
 * (it is exercised only through Roborazzi golden renders), so the safety-
 * adjacent decisions it makes - which threat colour a target gets, where it
 * sits on the strip, how far it fades, and whether a near-stationary target is
 * demoted to a hollow "noted, not a threat" outline - live here as density-free
 * functions over primitives so each branch is JVM-unit-asserted; the view keeps
 * only the Canvas drawing and the dp/Color packing.
 */

/** Amber / red closing-speed thresholds (km/h) for the threat-colour bands. */
internal data class SpeedBands(val amberKmh: Int, val redKmh: Int)

/** Threat class a vehicle is drawn in, by its closing speed against the bands. */
internal enum class ThreatLevel { SAFE, WARNING, DANGER }

/**
 * Fixed closing-speed bands used when adaptive alerts are off or bikeSpeedKmh
 * is null. Tuned for a typical urban cruising rider (~20-25 km/h).
 */
internal val FIXED_SPEED_BANDS = SpeedBands(amberKmh = 25, redKmh = 50)

/**
 * |lateralPos| > 0.3 ≈ 0.9 m off the rider's own lane (the decoder gate uses
 * 0.5 m). Anything within 0.9 m of centre stays a filled box so a stationary
 * tailgater never gets edge-docked.
 */
internal const val RENDERER_STATIONARY_MIN_LATERAL = 0.3f

/**
 * ≤ 1 m/s lateral drift; the decoder doesn't gate on lateral velocity (it
 * relies on dwell), so this is an extra renderer-only guard against targets
 * weaving toward the rider being suppressed mid-swerve. [Vehicle.speedXMs] is
 * in m/s after the decoder's LSB conversion.
 */
internal const val RENDERER_STATIONARY_MAX_LATERAL_MS = 1

/**
 * Scales the amber / red closing-speed bands by rider speed so that a stopped
 * rider (puncture at roadside, traffic-light stop) sees alarming colours
 * earlier, and a cruising rider doesn't get coloured warnings for every vehicle
 * that happens to be overtaking. At bikeSpeed = 0 the bands collapse toward the
 * classic "anything approaching is worth watching" mode; at 30 km/h they stay
 * near the legacy static thresholds. Slightly superlinear past 30 so fast
 * descenders don't drown in red boxes. Null bike speed (no device-status frame
 * yet) falls back to [FIXED_SPEED_BANDS].
 */
internal fun adaptiveSpeedBands(bikeSpeedKmh: Int?): SpeedBands {
    val s = bikeSpeedKmh ?: return FIXED_SPEED_BANDS
    val amber = (15 + s / 2).coerceAtLeast(10)
    val red = (30 + s).coerceAtLeast(20)
    return SpeedBands(amber, red)
}

/** Threat class for a target closing at [closingKmh] against [bands]. */
internal fun threatLevel(closingKmh: Int, bands: SpeedBands): ThreatLevel = when {
    closingKmh < bands.amberKmh -> ThreatLevel.SAFE
    closingKmh < bands.redKmh -> ThreatLevel.WARNING
    else -> ThreatLevel.DANGER
}

/**
 * Picks the classifier a source is entitled to.
 *
 * A pure function rather than a branch inside the draw call, so a unit test
 * pins the choice and not only a golden. Getting it wrong paints an
 * approaching car calm, which is a lie the rider acts on.
 *
 * A source that reports closing speed is coloured by speed alone, so a fast
 * car far back reads red while the awareness beeps, which follow distance, stay
 * low or silent. The split is deliberate (`aSourceWithoutClosingSpeedIsNotColouredBySpeed`).
 */
internal fun threatLevelFor(
    v: Vehicle,
    source: DataSource,
    bands: SpeedBands,
    visualMaxM: Int,
): ThreatLevel = if (source.hasClosingSpeed) {
    threatLevel(v.closingKmh, bands)
} else {
    threatLevelFromRange(v.distanceM, visualMaxM)
}

/**
 * Threat class from RANGE alone, for a source that reports no closing speed.
 *
 * The speed-banded [threatLevel] cannot be used there: every target arrives
 * with a closing speed of zero, which lands under the amber band, so a car
 * bearing down at speed would render in the calm colour all the way in and the
 * danger border could never fire. Colouring by range is not as good, but it is
 * a quantity the source actually measured, and it matches what the rider is
 * hearing, since the awareness tiers are scored on range too.
 *
 * Thirds of the visible window, so the bands move with the rider's own
 * range setting rather than pinning to absolute distances.
 */
internal fun threatLevelFromRange(distanceM: Int, visualMaxM: Int): ThreatLevel {
    val span = visualMaxM.coerceAtLeast(1)
    return when {
        distanceM * 3 > span * 2 -> ThreatLevel.SAFE
        distanceM * 3 > span -> ThreatLevel.WARNING
        else -> ThreatLevel.DANGER
    }
}

/**
 * Maps a distance to its position fraction down the strip: 0 m -> 0f (at the
 * rider), [visualMaxM] -> 1f (farthest). Clamped so out-of-window targets pin
 * to the ends. The view lerps this between its top and bottom Y.
 */
internal fun distToYFraction(dist: Float, visualMaxM: Int): Float = dist.coerceIn(0f, visualMaxM.toFloat()) / visualMaxM

/**
 * How far down its own view the strip is drawn: [percent] of the view's
 * height, never shorter than [floorPx] and never taller than the view. The
 * window stays full height; the view leaves the rest clear.
 */
internal fun drawnStripHeightPx(viewHeightPx: Float, percent: Int, floorPx: Float): Float = (viewHeightPx * percent / 100f)
    .coerceAtLeast(floorPx)
    .coerceAtMost(viewHeightPx)

/**
 * The lowest row the screen's rounded bottom corner still shows, [outPx]
 * further out than the centre of its arc, a circle of [radiusPx] around
 * [centreY].
 */
internal fun lowestRowInCorner(centreY: Float, radiusPx: Float, outPx: Float): Float {
    val out = outPx.coerceIn(0f, radiusPx)
    return centreY + sqrt(radiusPx * radiusPx - out * out)
}

/**
 * How far along their drift the overlay's fixed marks are: [side] and [down]
 * run from -1 to 1 and the view gives each mark its own reach, and the rider
 * marker is drawn at [markerScale]. The same pixels lit for hours can leave a
 * lasting mark on an OLED screen.
 */
internal data class StripDrift(val side: Float, val down: Float, val markerScale: Float) {
    companion object {
        val NONE = StripDrift(0f, 0f, 1f)

        /** The drift at [nowMs] on the monotonic clock, a step every 5 minutes,
         *  or [NONE] with the rider's setting off ([enabled]). The periods differ
         *  so that the movements combine: 2 hours sideways, 2 h 20 min up and
         *  down, 50 minutes from full size to full size. */
        fun at(nowMs: Long, enabled: Boolean): StripDrift {
            if (!enabled) return NONE
            val step = nowMs / 300_000L
            return StripDrift(
                side = outAndBack(step, 6),
                down = outAndBack(step, 7),
                markerScale = 1f - 0.2f * abs(outAndBack(step, 5)),
            )
        }

        /** From 0 to 1 in [quarter] steps, back through 0 to -1 in twice that,
         *  and to 0 again. */
        private fun outAndBack(step: Long, quarter: Int): Float {
            val left = quarter - abs(2 * quarter - (step + quarter) % (4 * quarter))
            return left.toFloat() / quarter
        }
    }
}

/**
 * Whether the alert line's distance label, right-aligned [insetPx] in from the
 * strip's edge, clears a car drawn on the centreline, [carHalfExtentPx] either
 * side of it, the outline included when the fade is off
 * ([drawnBoxHalfExtentPx]). On a strip too narrow for that the label is left
 * off and the dashed line alone marks the distance.
 */
internal fun alertLabelClearsACentredCar(
    stripWidthPx: Float,
    labelWidthPx: Float,
    insetPx: Float,
    carHalfExtentPx: Float,
): Boolean = stripWidthPx - insetPx - labelWidthPx >= stripWidthPx / 2f + carHalfExtentPx

/**
 * How far either side of its centre a box of half-width [halfWidthPx] reaches:
 * that, plus half its coloured [strokePx], plus, when the fade is off, the dark
 * [outlinePx] line drawn just outside that stroke.
 */
internal fun drawnBoxHalfExtentPx(halfWidthPx: Float, strokePx: Float, outlinePx: Float, fade: Boolean): Float = halfWidthPx + strokePx / 2f + if (fade) 0f else outlinePx

/**
 * Near and far edges, in metres behind the rider, of the box the strip draws
 * for a target at [rangeM] carrying [templateLengthM].
 *
 * Before the size lock (length 0) the range is taken as the near edge and the
 * box runs back one car template. Once locked, the box spans the template
 * centred on the range. That is meant to leave the near edge in place when
 * the size locks: bike-radar-docs PROTOCOL.md measures the lock-frame step at
 * about half the template (median 1.9 m for the 4 m car template), so the near
 * edge moves only by the gap between that step and half the template. The
 * view enforces a minimum box size in dp on top of this.
 */
internal fun boxSpanM(rangeM: Float, templateLengthM: Float): Pair<Float, Float> {
    if (templateLengthM <= 0f) return rangeM to rangeM + PRE_LOCK_TEMPLATE_LENGTH_M
    val half = templateLengthM / 2f
    return (rangeM - half).coerceAtLeast(0f) to rangeM + half
}

/** Width in metres of the box drawn for a target: its template width, or the
 *  car template's until the size fields lock. Capped at the strip's full
 *  lateral span. */
internal fun boxWidthM(templateWidthM: Float): Float = (if (templateWidthM > 0f) templateWidthM else PRE_LOCK_TEMPLATE_WIDTH_M)
    .coerceAtMost(2f * RadarV2Decoder.LATERAL_FULL_M)

/**
 * Half-width in px of a target's box, given the length the strip actually
 * drew it ([drawnLengthPx]). Width uses the smaller of the two axes'
 * px-per-metre scales, and a box lengthened to [minLengthPx] widens with it,
 * up to the lateral scale.
 * The result never exceeds half the drawn length, so no box is wider than it
 * is long (`RadarOverlayDrawnBoxesTest`).
 */
internal fun boxHalfWidthPx(
    drawnLengthPx: Float,
    rangePxPerM: Float,
    lateralPxPerM: Float,
    templateLengthM: Float,
    templateWidthM: Float,
    minLengthPx: Float,
    minHalfWidthPx: Float,
): Float {
    val lengthM = if (templateLengthM > 0f) templateLengthM else PRE_LOCK_TEMPLATE_LENGTH_M
    val pxPerM = maxOf(rangePxPerM, minLengthPx / lengthM).coerceAtMost(lateralPxPerM)
    return maxOf(minHalfWidthPx, boxWidthM(templateWidthM) / 2f * pxPerM).coerceAtMost(drawnLengthPx / 2f)
}

/** Size drawn for a track whose size fields have not locked yet: the car
 *  template, which most tracks lock to (bike-radar-docs PROTOCOL.md). */
internal const val PRE_LOCK_TEMPLATE_LENGTH_M = 4f
internal const val PRE_LOCK_TEMPLATE_WIDTH_M = 1.75f

/**
 * Close targets render near-solid; far targets fade to ~30% so the rider's eye
 * lands on immediate threats first. Linear in distance - cheap, predictable,
 * easy to re-tune after a ride.
 */
internal fun distanceAlphaFactor(dist: Float, visualMaxM: Int): Float = 1f - 0.7f * distToYFraction(dist, visualMaxM)

/**
 * Whether the strip fades vehicles with distance: the rider's choice, or until
 * they make one, whether [source] reports closing speed. A range-only source
 * already colours each box by distance ([threatLevelFor]), so the fade would
 * repeat it.
 */
internal fun fadesWithDistance(riderChoice: Boolean?, source: DataSource): Boolean = riderChoice ?: source.hasClosingSpeed

/** Alphas for a box's fill, coloured stroke and closing-speed tail. */
internal data class BoxAlphas(val fill: Int, val stroke: Int, val tail: Int)

/** A box's alphas at [dist]: faded by [distanceAlphaFactor] when [fade], else
 *  the nearest box's at every distance. */
internal fun boxAlphas(dist: Float, visualMaxM: Int, fade: Boolean): BoxAlphas {
    val f = if (fade) distanceAlphaFactor(dist, visualMaxM) else 1f
    return BoxAlphas(fill = (220 * f).toInt(), stroke = (255 * f).toInt(), tail = (210 * f).toInt())
}

/**
 * Whether a target should be drawn as the hollow edge-docked "noted, not a
 * threat" outline rather than a filled coloured box.
 *
 * True for any decoder-flagged [isAlongsideStationary] target, plus a strict
 * renderer-side fallback for the parked-car-in-the-next-lane case the decoder
 * dwell gate can miss (e.g. a vehicle that sat on the chevron for 68 s before
 * the dwell window tripped). The fallback is a strict subset of the decoder
 * gate plus extra guards so a tailgater is never edge-docked: a clearly
 * off-centre target ([RENDERER_STATIONARY_MIN_LATERAL]), known longitudinal AND
 * lateral velocity at rest, close range, a confirmed-slow rider, an in-front
 * frame, and non-stale lateral data. Any missing datum (null bike speed or
 * lateral velocity) falls back to the normal filled box.
 */
internal fun shouldEdgeDockStationary(
    isAlongsideStationary: Boolean,
    isBehind: Boolean,
    lateralUnknown: Boolean,
    speedMs: Float,
    distanceM: Int,
    lateralPos: Float,
    bikeSpeedMs: Float?,
    speedXMs: Int?,
): Boolean {
    if (isAlongsideStationary) return true
    return !isBehind &&
        !lateralUnknown &&
        abs(speedMs) <= RadarV2Decoder.STATIONARY_SPEED_MS &&
        distanceM in 0..RadarV2Decoder.ALONGSIDE_RANGE_Y_M &&
        abs(lateralPos) > RENDERER_STATIONARY_MIN_LATERAL &&
        bikeSpeedMs != null &&
        bikeSpeedMs <= RadarV2Decoder.ALONGSIDE_RIDER_SLOW_MS &&
        speedXMs != null &&
        abs(speedXMs) <= RENDERER_STATIONARY_MAX_LATERAL_MS
}
