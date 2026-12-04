// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM coverage of the [RadarOverlayView] render math extracted into
 * [RadarThreatRender]. The Canvas view itself is Roborazzi-only, so these are
 * the line/branch asserts for the safety-adjacent threat-colour, fade and
 * edge-dock decisions.
 */
class RadarThreatRenderTest {

    // --- adaptiveSpeedBands ------------------------------------------------

    @Test
    fun adaptiveSpeedBands_nullSpeed_fallsBackToFixed() {
        assertEquals(FIXED_SPEED_BANDS, adaptiveSpeedBands(null))
        assertEquals(SpeedBands(25, 50), adaptiveSpeedBands(null))
    }

    @Test
    fun adaptiveSpeedBands_stoppedRider_tightestBands() {
        // s=0: amber max(15,10)=15, red max(30,20)=30
        assertEquals(SpeedBands(15, 30), adaptiveSpeedBands(0))
    }

    @Test
    fun adaptiveSpeedBands_cruising_nearLegacyThresholds() {
        // s=30: amber 15+15=30, red 30+30=60
        assertEquals(SpeedBands(30, 60), adaptiveSpeedBands(30))
        // s=20: amber 15+10=25, red 30+20=50
        assertEquals(SpeedBands(25, 50), adaptiveSpeedBands(20))
    }

    @Test
    fun adaptiveSpeedBands_usesIntegerHalving() {
        // s=5: amber 15 + (5/2=2) = 17, red 30+5 = 35
        assertEquals(SpeedBands(17, 35), adaptiveSpeedBands(5))
    }

    @Test
    fun adaptiveSpeedBands_negativeSpeed_hitsBothFloors() {
        // Defensive coerceAtLeast: s=-20 -> amber 15-10=5 -> floored to 10,
        // red 30-20=10 -> floored to 20.
        assertEquals(SpeedBands(10, 20), adaptiveSpeedBands(-20))
    }

    // --- threatLevel -------------------------------------------------------

    @Test
    fun threatLevel_bandBoundaries() {
        val bands = SpeedBands(amberKmh = 25, redKmh = 50)
        assertEquals(ThreatLevel.SAFE, threatLevel(24, bands))
        assertEquals(ThreatLevel.WARNING, threatLevel(25, bands)) // amber inclusive
        assertEquals(ThreatLevel.WARNING, threatLevel(49, bands))
        assertEquals(ThreatLevel.DANGER, threatLevel(50, bands)) // red inclusive
        assertEquals(ThreatLevel.DANGER, threatLevel(80, bands))
    }

    // --- wire sign convention at the render call site ----------------------

    /**
     * The bands above are positive closing speeds; [Vehicle.speedMs] is
     * NEGATIVE for approaching (its own KDoc, and the four consumers that
     * negate it). Every threatLevel test above passes a positive literal, so
     * the seam is correct and nothing asserted what the overlay actually hands
     * it. These build the vehicle the way the decoder builds one off the wire.
     */
    @Test
    fun approachingVehicleIsBandedByClosingSpeedNotWireSign() {
        // -13.9 m/s = 50.0 km/h closing: the red band, inclusive.
        val fastCloser = Vehicle(id = 1, distanceM = 20, speedMs = -13.9f)
        assertEquals(ThreatLevel.DANGER, threatLevel(fastCloser.closingKmh, FIXED_SPEED_BANDS))

        // -7.0 m/s = 25.2 km/h closing: just over the amber line.
        val amberCloser = Vehicle(id = 2, distanceM = 30, speedMs = -7.0f)
        assertEquals(ThreatLevel.WARNING, threatLevel(amberCloser.closingKmh, FIXED_SPEED_BANDS))
    }

    @Test
    fun recedingVehicleIsNeverADanger() {
        // A car pulling away at 50 km/h is the safest thing on the road, and
        // must not inherit the red band by sign alone.
        val receding = Vehicle(id = 3, distanceM = 20, speedMs = 13.9f)
        assertEquals(ThreatLevel.SAFE, threatLevel(receding.closingKmh, FIXED_SPEED_BANDS))
    }

    // --- distToYFraction ---------------------------------------------------

    @Test
    fun distToYFraction_mapsAndClamps() {
        assertEquals(0f, distToYFraction(0f, 50), 1e-4f)
        assertEquals(0.5f, distToYFraction(25f, 50), 1e-4f)
        assertEquals(1f, distToYFraction(50f, 50), 1e-4f)
        assertEquals(1f, distToYFraction(80f, 50), 1e-4f) // clamp far
        assertEquals(0f, distToYFraction(-10f, 50), 1e-4f) // clamp near
    }

    // --- drawnStripHeightPx -----------------------------------------------

    @Test
    fun drawnStripHeight_isThePercentOfTheView() {
        assertEquals(1185f, drawnStripHeightPx(1185f, 100, 480f), 1e-3f)
        assertEquals(850f, drawnStripHeightPx(1000f, 85, 480f), 1e-3f)
        assertEquals(829.5f, drawnStripHeightPx(1185f, 70, 480f), 1e-3f)
    }

    @Test
    fun drawnStripHeight_neverFallsBelowTheFloor() {
        // 70% of 600 px is 420 px, under the 480 px floor.
        assertEquals(480f, drawnStripHeightPx(600f, 70, 480f), 1e-3f)
    }

    @Test
    fun drawnStripHeight_neverExceedsTheView() {
        // A floor taller than the view, and a percent over 100.
        assertEquals(400f, drawnStripHeightPx(400f, 70, 480f), 1e-3f)
        assertEquals(1000f, drawnStripHeightPx(1000f, 120, 480f), 1e-3f)
    }

    // --- alertLabelClearsACentredCar ---------------------------------------
    //
    // In dp: the view's 6 dp inset, an 18 dp "20m" (three 10 dp monospace
    // characters) and a car's 7 dp half-width plus half its 2.5 dp stroke,
    // and with the fade off its 1.5 dp outline too.

    @Test
    fun alertLabel_shownOnTheNarrowStripAndHiddenOnTheNarrowest() {
        assertTrue(alertLabelClearsACentredCar(80f, 18f, 6f, 8.25f))
        assertFalse(alertLabelClearsACentredCar(48f, 18f, 6f, 8.25f))
    }

    @Test
    fun alertLabel_clearsFromSixtyFourAndAHalfDp() {
        assertTrue(alertLabelClearsACentredCar(64.5f, 18f, 6f, 8.25f))
        assertFalse(alertLabelClearsACentredCar(64f, 18f, 6f, 8.25f))
    }

    @Test
    fun alertLabel_aWiderLabelOrInsetOrCarNeedsAWiderStrip() {
        assertFalse(alertLabelClearsACentredCar(64.5f, 18.5f, 6f, 8.25f))
        assertFalse(alertLabelClearsACentredCar(64.5f, 18f, 6.5f, 8.25f))
        assertFalse(alertLabelClearsACentredCar(64.5f, 18f, 6f, 8.75f))
    }

    @Test
    fun anUnfadedCarReachesItsOutlinesOuterEdge() {
        assertEquals(8.25f, drawnBoxHalfExtentPx(7f, 2.5f, 1.5f, fade = true), 1e-4f)
        assertEquals(9.75f, drawnBoxHalfExtentPx(7f, 2.5f, 1.5f, fade = false), 1e-4f)
    }

    @Test
    fun alertLabel_besideAnOutlinedCarClearsFromSixtySevenAndAHalfDp() {
        assertTrue(alertLabelClearsACentredCar(67.5f, 18f, 6f, 9.75f))
        assertFalse(alertLabelClearsACentredCar(67f, 18f, 6f, 9.75f))
        assertTrue("67 dp clears the same car without its outline", alertLabelClearsACentredCar(67f, 18f, 6f, 8.25f))
    }

    // --- radarBatteryMarkCentre --------------------------------------------
    //
    // In dp: the icon centred on the strip, the mark 22 dp off it, the 5 dp dot.

    @Test
    fun batteryMark_besideTheIconOnTheNarrowStrip() {
        assertEquals(18f to 300f, radarBatteryMarkCentre(40f, 300f, 22f, 5f))
    }

    @Test
    fun batteryMark_aboveTheIconOnTheNarrowest() {
        assertEquals(24f to 278f, radarBatteryMarkCentre(24f, 300f, 22f, 5f))
    }

    @Test
    fun batteryMark_besideTheIconFromFiftyFourDp() {
        assertEquals(5f to 300f, radarBatteryMarkCentre(27f, 300f, 22f, 5f))
        assertEquals(26.5f to 278f, radarBatteryMarkCentre(26.5f, 300f, 22f, 5f))
        assertEquals("a bigger mark needs more room", 27f to 278f, radarBatteryMarkCentre(27f, 300f, 22f, 5.5f))
    }

    // --- distanceAlphaFactor -----------------------------------------------

    @Test
    fun distanceAlphaFactor_fadesLinearlyToThirty() {
        assertEquals(1f, distanceAlphaFactor(0f, 50), 1e-4f)
        assertEquals(0.65f, distanceAlphaFactor(25f, 50), 1e-4f)
        assertEquals(0.3f, distanceAlphaFactor(50f, 50), 1e-4f)
        assertEquals(0.3f, distanceAlphaFactor(99f, 50), 1e-4f) // clamped
    }

    // --- shouldEdgeDockStationary ------------------------------------------

    /** A target that passes the renderer-side parked-car fallback. */
    private fun edgeDock(
        isAlongsideStationary: Boolean = false,
        isBehind: Boolean = false,
        lateralUnknown: Boolean = false,
        speedMs: Float = 0.5f,
        distanceM: Int = 5,
        lateralPos: Float = 0.5f,
        bikeSpeedMs: Float? = 1.0f,
        speedXMs: Int? = 0,
    ) = shouldEdgeDockStationary(
        isAlongsideStationary = isAlongsideStationary,
        isBehind = isBehind,
        lateralUnknown = lateralUnknown,
        speedMs = speedMs,
        distanceM = distanceM,
        lateralPos = lateralPos,
        bikeSpeedMs = bikeSpeedMs,
        speedXMs = speedXMs,
    )

    @Test
    fun edgeDock_decoderFlag_shortCircuitsTrue() {
        // The decoder flag wins even when every renderer-fallback gate fails.
        assertTrue(
            edgeDock(
                isAlongsideStationary = true,
                isBehind = true,
                lateralUnknown = true,
                speedMs = 9f,
                distanceM = 99,
                lateralPos = 0f,
                bikeSpeedMs = null,
                speedXMs = null,
            ),
        )
    }

    @Test
    fun edgeDock_rendererFallback_allGatesPass() {
        assertTrue(edgeDock())
    }

    @Test
    fun edgeDock_failsWhenBehind() {
        assertFalse(edgeDock(isBehind = true))
    }

    @Test
    fun edgeDock_failsWhenLateralUnknown() {
        assertFalse(edgeDock(lateralUnknown = true))
    }

    @Test
    fun edgeDock_failsWhenMovingLongitudinally() {
        // abs(speedMs) > STATIONARY_SPEED_MS (1f)
        assertFalse(edgeDock(speedMs = 1.5f))
    }

    @Test
    fun edgeDock_failsWhenOutOfRange() {
        assertFalse(edgeDock(distanceM = 9)) // > ALONGSIDE_RANGE_Y_M (8)
        assertFalse(edgeDock(distanceM = -1)) // below the 0 floor
    }

    @Test
    fun edgeDock_failsWhenTooNearCentre() {
        // abs(lateralPos) must exceed RENDERER_STATIONARY_MIN_LATERAL (0.3)
        assertFalse(edgeDock(lateralPos = 0.2f))
    }

    @Test
    fun edgeDock_failsWhenBikeSpeedUnknownOrTooFast() {
        assertFalse(edgeDock(bikeSpeedMs = null))
        assertFalse(edgeDock(bikeSpeedMs = 3.0f)) // > ALONGSIDE_RIDER_SLOW_MS (2.75)
    }

    @Test
    fun edgeDock_failsWhenLateralVelocityUnknownOrDrifting() {
        assertFalse(edgeDock(speedXMs = null))
        assertFalse(edgeDock(speedXMs = 2)) // > RENDERER_STATIONARY_MAX_LATERAL_MS (1)
        // Inward drift: the gate compares abs(speedXMs), so a target weaving
        // toward the rider at -2 m/s must NOT be demoted (pins the abs()).
        assertFalse(edgeDock(speedXMs = -2))
    }

    @Test
    fun edgeDock_inclusiveGateBoundariesStillDock() {
        // Each <=/range gate is inclusive: a value sitting exactly on the
        // threshold still edge-docks.
        assertTrue(edgeDock(speedMs = 1.0f)) // == STATIONARY_SPEED_MS
        assertTrue(edgeDock(speedMs = -1.0f)) // abs == STATIONARY_SPEED_MS
        assertTrue(edgeDock(distanceM = 0)) // range low edge
        assertTrue(edgeDock(distanceM = 8)) // == ALONGSIDE_RANGE_Y_M, range high edge
        assertTrue(edgeDock(bikeSpeedMs = 2.75f)) // == ALONGSIDE_RIDER_SLOW_MS
        assertTrue(edgeDock(speedXMs = 1)) // abs == RENDERER_STATIONARY_MAX_LATERAL_MS
        assertTrue(edgeDock(speedXMs = -1)) // abs == MAX, negative side
    }

    @Test
    fun edgeDock_lateralGateIsStrict() {
        // The off-centre gate is a strict >, so a target exactly on the
        // threshold is NOT demoted (stays a filled box).
        assertFalse(edgeDock(lateralPos = RENDERER_STATIONARY_MIN_LATERAL))
    }

    // ── range-based colouring, for a source with no closing speed ──────────

    @Test
    fun rangeColouringEscalatesAsATargetClosesIn() {
        // The legacy stream reports no closing speed, so every target arrives
        // at zero, which sits under the amber band: colouring by speed would
        // paint a car bearing down at 60 km/h calm all the way in and the
        // danger border could never fire. Range is the quantity that source
        // actually measures. Literal boundaries against a 60 m window.
        assertEquals(ThreatLevel.SAFE, threatLevelFromRange(60, 60))
        assertEquals(ThreatLevel.SAFE, threatLevelFromRange(41, 60))
        assertEquals(ThreatLevel.WARNING, threatLevelFromRange(40, 60))
        assertEquals(ThreatLevel.WARNING, threatLevelFromRange(21, 60))
        assertEquals(ThreatLevel.DANGER, threatLevelFromRange(20, 60))
        assertEquals(ThreatLevel.DANGER, threatLevelFromRange(0, 60))
    }

    @Test
    fun rangeColouringTracksTheRidersOwnWindow() {
        // Thirds of the visible window rather than absolute distances, so a
        // rider who shortens their range does not get everything painted red.
        assertEquals(ThreatLevel.SAFE, threatLevelFromRange(21, 30))
        assertEquals(ThreatLevel.DANGER, threatLevelFromRange(9, 30))
        // Degenerate window must not divide by zero.
        assertEquals(ThreatLevel.DANGER, threatLevelFromRange(0, 0))
    }

    @Test
    fun aSourceWithoutClosingSpeedIsNotColouredBySpeed() {
        // Pins the branch, not just the helper: the overlay picks its
        // classifier off the SOURCE's capability. Were it to colour a
        // range-only source by speed, every target would read SAFE.
        assertFalse(DataSource.V1.hasClosingSpeed)
        assertTrue(DataSource.V2.hasClosingSpeed)
        // Through the selector the view actually uses, so the CHOICE is pinned
        // and not merely the two classifiers it chooses between.
        val closeIn = Vehicle(id = 1, distanceM = 5, speedMs = 0f, lateralUnknown = true)
        assertEquals(
            "a close legacy target must not read SAFE",
            ThreatLevel.DANGER,
            threatLevelFor(closeIn, DataSource.V1, FIXED_SPEED_BANDS, 60),
        )
        // The same target on a source that DOES report speed keeps the
        // speed-banded answer, so this cannot be read as "range always wins".
        assertEquals(
            ThreatLevel.SAFE,
            threatLevelFor(closeIn, DataSource.V2, FIXED_SPEED_BANDS, 60),
        )
    }

    // ── fade with distance ─────────────────────────────────────────────────

    @Test
    fun untouchedTheFadeFollowsTheRadar() {
        assertTrue("a radar reporting closing speed fades", fadesWithDistance(null, DataSource.V2))
        assertFalse("a range-only radar does not", fadesWithDistance(null, DataSource.V1))
    }

    @Test
    fun theRidersChoiceAppliesToEveryRadar() {
        assertTrue(fadesWithDistance(true, DataSource.V2))
        assertTrue(fadesWithDistance(true, DataSource.V1))
        assertFalse(fadesWithDistance(false, DataSource.V2))
        assertFalse(fadesWithDistance(false, DataSource.V1))
    }

    @Test
    fun fadedBoxesDimToThirtyPercentAtTheFarEdge() {
        assertEquals(BoxAlphas(fill = 220, stroke = 255, tail = 210), boxAlphas(0f, 50, fade = true))
        assertEquals(BoxAlphas(fill = 143, stroke = 165, tail = 136), boxAlphas(25f, 50, fade = true))
        assertEquals(BoxAlphas(fill = 66, stroke = 76, tail = 63), boxAlphas(50f, 50, fade = true))
    }

    @Test
    fun unfadedBoxesKeepTheNearestBoxsAlphasAtEveryDistance() {
        for (dist in listOf(0f, 25f, 50f)) {
            assertEquals("at $dist m", BoxAlphas(fill = 220, stroke = 255, tail = 210), boxAlphas(dist, 50, fade = false))
        }
    }
}
