// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Does this bike have a radar" must agree with what the app actually does.
 *
 * [RadarSelection.shouldLinkRadar] decides whether to stream; the status
 * surfaces ask [RadarSelection.hasLinkableRadar]. When the two disagree the
 * app reports "Not paired" about a radar delivering targets, drops the home
 * card to an error tone and offers a "Pair" button, all while beeping at
 * traffic. Each case below is a way a narrower test gets that wrong; the
 * pinned device and the front camera are in [RadarSelectionTest].
 *
 * [RadarSelection.activeRadarName] answers a different question - WHICH unit -
 * and is allowed to be null where `hasLinkableRadar` is true. That gap is the
 * ambiguous case, and it is asserted rather than assumed.
 */
class RadarSelectionHasRadarTest {

    private val radarA = RadarSelection.BondedRadar("AA:AA:AA:AA:AA:AA", "RearVue8")
    private val radarB = RadarSelection.BondedRadar("BB:BB:BB:BB:BB:BB", "RearVue8 spare")

    @Test
    fun `two bonded and none pinned is still a radar`() {
        // The regression this file exists for. shouldLinkRadar falls back to
        // name-match with no pin, so one of them links and streams; a surface
        // requiring a single RESOLVED radar called that rider unpaired.
        val bonded = listOf(radarA, radarB)
        assertTrue(
            RadarSelection.shouldLinkRadar(
                mac = radarA.mac,
                nameMatchesRadar = true,
                chosenMac = null,
                bondedRadarMacs = setOf(radarA.mac, radarB.mac),
            ),
        )
        assertTrue(RadarSelection.hasLinkableRadar(bonded, null))
        // ...and the two questions genuinely differ here, which is why they
        // are two functions: we cannot say WHICH unit is streaming.
        assertEquals(null, RadarSelection.activeRadarName(bonded, null))
    }

    @Test
    fun `a stale pin falls back rather than stranding the rider`() {
        // The pinned MAC is gone (a re-pair changed the address). Selection
        // falls back to name-match, so the rider still has a radar.
        val bonded = listOf(radarA)
        assertTrue(RadarSelection.hasLinkableRadar(bonded, "99:99:99:99:99:99"))
        assertEquals("RearVue8", RadarSelection.activeRadarName(bonded, "99:99:99:99:99:99"))
    }
}
