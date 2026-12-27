// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.FIXED_SPEED_BANDS
import es.jjrh.bikeradar.ThreatLevel
import es.jjrh.bikeradar.adaptiveSpeedBands
import es.jjrh.bikeradar.threatLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** The Overlay page's example traffic. */
class OverlayDemoTrafficTest {

    // Two loops and a bit, a tenth of a second apart.
    private val moments = (0L..34_000L step 100L).toList()

    @Test
    fun theSameMomentIsTheSameTraffic() {
        assertEquals(overlayDemoState(3_000L, false), overlayDemoState(3_000L, false))
        assertEquals(overlayDemoState(3_000L, false), overlayDemoState(19_000L, false))
    }

    @Test
    fun aCarIsAlwaysWithinTheShortestDistanceTheStripCanShow() {
        listOf(false, true).forEach { rangeOnly ->
            moments.forEach { t ->
                assertTrue("at $t ms", overlayDemoState(t, rangeOnly).vehicles.any { it.distanceM in 1..10 })
            }
        }
    }

    @Test
    fun theCarsCloseAtTheSpeedsThatShowEveryColour() {
        val speeds = moments.flatMap { t -> overlayDemoState(t, false).vehicles.map { it.closingKmh } }.toSet()
        assertEquals(setOf(0, 21, 32, 57), speeds)
    }

    @Test
    fun adaptiveColoursPaintSomeCarUnlikeFixedOnes() {
        val differ = moments.any { t ->
            val state = overlayDemoState(t, false)
            val adaptive = adaptiveSpeedBands((state.bikeSpeedMs!! * 3.6f).roundToInt())
            state.vehicles.any { threatLevel(it.closingKmh, adaptive) != threatLevel(it.closingKmh, FIXED_SPEED_BANDS) }
        }
        assertTrue(differ)
    }

    @Test
    fun theBorderTurnsRedOnlyBrieflyAndOnceInEachLoop() {
        // One 16 s loop, a tenth of a second apart, with every car in view.
        val loop = (0L until 16_000L step 100L).map { overlayDemoState(it, false) }
        listOf(adaptiveSpeedBands(8), FIXED_SPEED_BANDS).forEach { bands ->
            val red = loop.map { state -> state.vehicles.any { threatLevel(it.closingKmh, bands) == ThreatLevel.DANGER } }
            val spells = red.indices.count { red[it] && !red[(it + red.size - 1) % red.size] }
            assertEquals(1, spells)
            // At most 5 s of it.
            assertTrue("red for ${red.count { it }} tenths", red.count { it } <= 50)
        }
    }

    @Test
    fun theRiderIsSlowEnoughForAdaptiveColoursToShow() {
        val state = overlayDemoState(0L, false)
        assertEquals(DataSource.V2, state.source)
        assertEquals(8f, state.bikeSpeedMs!! * 3.6f, 0.01f)
    }

    @Test
    fun aDistanceOnlyRadarsTrafficHasNoSideNoSpeedAndNoRiderSpeed() {
        moments.forEach { t ->
            val state = overlayDemoState(t, true)
            assertEquals(DataSource.V1, state.source)
            assertNull(state.bikeSpeedMs)
            state.vehicles.forEach {
                assertEquals(0f, it.lateralPos, 0f)
                assertEquals(0f, it.speedMs, 0f)
                assertTrue(it.lateralUnknown)
            }
        }
    }

    @Test
    fun itIsNeverMarkedAsAScriptedScenario() {
        // A scenario frame draws a clock on the strip.
        assertNull(overlayDemoState(5_000L, false).scenarioTimeMs)
    }
}
