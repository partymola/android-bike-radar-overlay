// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [RadarSelection.shouldLinkRadar] - the hybrid radar-selection fallback
 * matrix. The anti-wrong-radar guard (a chosen+bonded MAC wins, other
 * name-matching radars are ignored) is the safety-relevant case.
 */
class RadarSelectionTest {

    private val macA = "AA:AA:AA:AA:AA:AA"
    private val macB = "BB:BB:BB:BB:BB:BB"

    @Test fun `no choice stored falls back to name-match`() {
        // chosenMac null -> behaviour is exactly the legacy name-match.
        assertTrue(RadarSelection.shouldLinkRadar(macA, nameMatchesRadar = true, chosenMac = null, bondedRadarMacs = setOf(macA)))
        assertFalse(RadarSelection.shouldLinkRadar(macA, nameMatchesRadar = false, chosenMac = null, bondedRadarMacs = setOf(macA)))
        // An empty read with no pin is the name match too.
        assertTrue(RadarSelection.shouldLinkRadar(macA, nameMatchesRadar = true, chosenMac = null, bondedRadarMacs = emptySet()))
    }

    @Test fun `chosen and bonded - only that MAC links`() {
        // The rider pinned A. A links; B (also a radar by name) does NOT -
        // this is the guard against silently streaming the wrong radar.
        val bonded = setOf(macA, macB)
        assertTrue(RadarSelection.shouldLinkRadar(macA, nameMatchesRadar = true, chosenMac = macA, bondedRadarMacs = bonded))
        assertFalse(RadarSelection.shouldLinkRadar(macB, nameMatchesRadar = true, chosenMac = macA, bondedRadarMacs = bonded))
    }

    @Test fun `chosen wins even when the sighting would not name-match`() {
        // An explicit pick overrides the name heuristic entirely.
        assertTrue(RadarSelection.shouldLinkRadar(macA, nameMatchesRadar = false, chosenMac = macA, bondedRadarMacs = setOf(macA)))
    }

    @Test fun `chosen but no longer bonded falls back to name-match`() {
        // A re-pair changed the address: the stored A isn't bonded anymore, so
        // we must not strand the rider - fall back to name-match on whatever
        // radar is actually present (B).
        assertTrue(RadarSelection.shouldLinkRadar(macB, nameMatchesRadar = true, chosenMac = macA, bondedRadarMacs = setOf(macB)))
        assertFalse(RadarSelection.shouldLinkRadar(macB, nameMatchesRadar = false, chosenMac = macA, bondedRadarMacs = setOf(macB)))
    }

    @Test fun `an empty bonded read with a pin links no other radar`() {
        // A failed read or Bluetooth off reads as nothing paired, which says
        // nothing about the pin; another radar in range must not link.
        assertFalse(RadarSelection.shouldLinkRadar(macB, nameMatchesRadar = true, chosenMac = macA, bondedRadarMacs = emptySet()))
    }

    @Test fun `an empty bonded read still links the pin, whatever its name`() {
        // In lower case, as a sighting's address can be.
        assertTrue(RadarSelection.shouldLinkRadar(macA.lowercase(), nameMatchesRadar = false, chosenMac = macA, bondedRadarMacs = emptySet()))
        assertTrue(RadarSelection.shouldLinkRadar(macA, nameMatchesRadar = true, chosenMac = macA, bondedRadarMacs = emptySet()))
    }

    @Test fun `MAC comparison is case-insensitive`() {
        assertTrue(
            RadarSelection.shouldLinkRadar(
                "aa:aa:aa:aa:aa:aa",
                nameMatchesRadar = false,
                chosenMac = macA,
                bondedRadarMacs = setOf("aa:aa:aa:aa:aa:aa"),
            ),
        )
    }

    @Test fun `bonded-membership check is case-insensitive`() {
        // The stored choice and the bonded-set entry can differ in case
        // (Android bond addresses are not casing-stable across re-pairs). The
        // override must still fire - otherwise a case mismatch silently falls
        // back to name-match and re-opens the wrong-radar risk.
        assertTrue(
            RadarSelection.shouldLinkRadar(
                "aa:aa:aa:aa:aa:aa",
                nameMatchesRadar = false,
                chosenMac = "AA:AA:AA:AA:AA:AA",
                bondedRadarMacs = setOf("aa:aa:aa:aa:aa:aa"),
            ),
        )
    }

    @Test fun `a running link moves only to a pin bonded now and on another device`() {
        assertTrue(RadarSelection.shouldReplaceLink(macA, macB, setOf(macA, macB)))
        assertTrue(RadarSelection.shouldReplaceLink(macA, macB.lowercase(), setOf(macA, macB)))
        // The same radar, in either case, is the link it already has.
        assertFalse(RadarSelection.shouldReplaceLink(macA, macA.lowercase(), setOf(macA, macB)))
        // No pin, or a pin no longer bonded: name-match chose the running one.
        assertFalse(RadarSelection.shouldReplaceLink(macA, null, setOf(macA, macB)))
        assertFalse(RadarSelection.shouldReplaceLink(macA, macB, setOf(macA)))
        // Nothing running, nothing to move.
        assertFalse(RadarSelection.shouldReplaceLink(null, macB, setOf(macA, macB)))
    }

    @Test fun `an empty bonded read never moves a running link`() {
        // A permission hiccup or an adapter mid-toggle reads no bonds at all;
        // the radar streaming now must keep streaming.
        assertFalse(RadarSelection.shouldReplaceLink(macA, macB, emptySet()))
    }

    @Test fun `a radar starts only if a readable paired list holds it`() {
        assertTrue(RadarSelection.mayStartLink(macA, setOf(macA, macB)))
        assertFalse(RadarSelection.mayStartLink(macA, setOf(macB)))
        // An empty list may be Bluetooth off or a refused read.
        assertTrue(RadarSelection.mayStartLink(macA, emptySet()))
        // Either side in lower case.
        assertTrue(RadarSelection.mayStartLink(macA.lowercase(), setOf(macA)))
        assertTrue(RadarSelection.mayStartLink(macA, setOf(macA.lowercase())))
    }

    @Test fun `a link gives way only to a listed radar while it is unlisted`() {
        assertTrue(RadarSelection.shouldReplaceUnpairedLink(macA, macB, setOf(macB)))
        // Case differs on either side and still counts.
        assertTrue(RadarSelection.shouldReplaceUnpairedLink(macA.lowercase(), macB, setOf(macB.lowercase())))
        assertFalse(RadarSelection.shouldReplaceUnpairedLink(macA, macB, setOf(macB, macA.lowercase())))
        // The linked radar still paired keeps its link.
        assertFalse(RadarSelection.shouldReplaceUnpairedLink(macA, macB, setOf(macA, macB)))
        // A target the list lacks, or an empty list, replaces nothing.
        assertFalse(RadarSelection.shouldReplaceUnpairedLink(macA, macB, setOf("CC:CC:CC:CC:CC:CC")))
        assertFalse(RadarSelection.shouldReplaceUnpairedLink(macA, macB, emptySet()))
        // Nothing running, or the same radar in another case.
        assertFalse(RadarSelection.shouldReplaceUnpairedLink(null, macB, setOf(macB)))
        assertFalse(RadarSelection.shouldReplaceUnpairedLink(macB.lowercase(), macB, setOf(macB)))
    }

    @Test fun `a pinned link takes the sighting's name, else the bonded one`() {
        val bonded = listOf(RadarSelection.BondedRadar(macB, "Tail Unit 9"))
        assertEquals("Spare", RadarSelection.pinnedLinkName(macB, macB.lowercase(), "Spare", bonded))
        // A sighting of another device names nothing about the pin.
        assertEquals("Tail Unit 9", RadarSelection.pinnedLinkName(macB, macA, "Tail Unit 8", bonded))
        // The pref path has no sighting at all.
        assertEquals("Tail Unit 9", RadarSelection.pinnedLinkName(macB, null, null, bonded))
    }

    @Test fun `a pinned link is never named after its address`() {
        // A device with no readable name is listed under its address.
        val nameless = listOf(RadarSelection.BondedRadar(macB, macB))
        assertEquals("radar", RadarSelection.pinnedLinkName(macB, null, null, nameless))
        assertEquals("radar", RadarSelection.pinnedLinkName(macB, macB, macB.lowercase(), nameless))
        assertEquals("radar", RadarSelection.pinnedLinkName(macB, macB, " ", listOf(RadarSelection.BondedRadar(macB, ""))))
        // Not bonded in this read either.
        assertEquals("radar", RadarSelection.pinnedLinkName(macB, null, null, emptyList()))
    }

    @Test fun `ambiguous only when more than one radar bonded`() {
        assertFalse(RadarSelection.isAmbiguous(emptySet()))
        assertFalse(RadarSelection.isAmbiguous(setOf(macA)))
        assertTrue(RadarSelection.isAmbiguous(setOf(macA, macB)))
    }

    private val radarA = RadarSelection.BondedRadar(macA, "RearVue8")
    private val radarB = RadarSelection.BondedRadar(macB, "RTL515")
    private val watch = RadarSelection.BondedRadar("CC:CC:CC:CC:CC:CC", "Watch")

    private val frontCamera = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:0E", "Varia Vue 10101")
    private val unknownRadar = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:0F", "BackLight 9")
    private val eBike = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:09", "smart system eBike")

    @Test fun `the chooser is offered for two named radars, not for one`() {
        assertTrue(RadarSelection.shouldOfferChooser(listOf(radarA, radarB, watch), chosenMac = null))
        assertFalse(RadarSelection.shouldOfferChooser(listOf(radarA, watch), chosenMac = null))
        assertFalse(RadarSelection.shouldOfferChooser(listOf(radarA, watch), chosenMac = macA))
    }

    @Test fun `a pin on the one named radar in another case offers nothing`() {
        // Bond addresses are not casing-stable across re-pairs.
        assertFalse(RadarSelection.shouldOfferChooser(listOf(radarA, watch), chosenMac = macA.lowercase()))
    }

    @Test fun `a pin on another bonded device offers the one named radar back`() {
        // A wrong pin through "my radar isn't listed" streams from the watch
        // only; the chooser is the way back to the real radar.
        assertTrue(RadarSelection.shouldOfferChooser(listOf(radarA, watch), chosenMac = watch.mac.lowercase()))
    }

    @Test fun `a pin no longer bonded offers nothing, since name-match already links`() {
        assertFalse(RadarSelection.shouldOfferChooser(listOf(radarA), chosenMac = "DD:DD:DD:DD:DD:DD"))
    }

    @Test fun `a pin with no named radar bonded offers nothing to choose`() {
        assertFalse(RadarSelection.shouldOfferChooser(listOf(watch), chosenMac = watch.mac))
    }

    @Test fun `a front camera is never offered as the radar`() {
        // A correct pin on a radar the name-match misses must not put the
        // camera up as the alternative, and the camera alone is nothing to
        // choose.
        assertEquals(listOf(radarA), RadarSelection.choosableRadars(listOf(radarA, frontCamera, watch)))
        assertFalse(RadarSelection.shouldOfferChooser(listOf(unknownRadar, frontCamera), chosenMac = unknownRadar.mac))
        assertFalse(RadarSelection.shouldOfferChooser(listOf(radarA, frontCamera), chosenMac = null))
    }

    private val rearLight = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:07", "Rear light 3")
    private val rearUnit = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:08", "Rear unit 5")

    private val rearVue = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:0B", "Rear Vue 2")

    @Test fun `a device named only by rear is not a radar, and can be picked`() {
        // No unpinned route links such a name, so it must not read as paired.
        assertFalse(RadarSelection.shouldOfferChooser(listOf(rearLight, rearUnit), chosenMac = null))
        assertFalse(RadarSelection.hasLinkableRadar(listOf(rearLight, rearUnit), chosenMac = null))
        assertEquals(listOf(rearLight, rearUnit), RadarSelection.unlistedDevices(listOf(rearLight, rearUnit), emptyList()))
        // Beside a real radar it changes nothing about which one is the radar.
        assertFalse(RadarSelection.shouldOfferChooser(listOf(radarA, rearLight), chosenMac = null))
        assertEquals(listOf(radarA), RadarSelection.choosableRadars(listOf(radarA, rearLight, watch)))
        assertEquals(radarA, RadarSelection.activeRadar(listOf(radarA, rearLight), null))
        // The pick is what makes it the radar.
        assertTrue(RadarSelection.hasLinkableRadar(listOf(rearLight), rearLight.mac))
        assertEquals(rearLight, RadarSelection.activeRadar(listOf(rearLight, watch), rearLight.mac))
    }

    @Test fun `two radars with rear in a name the link accepts are offered the chooser`() {
        // Pinned, either can be the one streaming.
        assertTrue(RadarSelection.shouldOfferChooser(listOf(radarA, rearVue), chosenMac = null))
        assertEquals(listOf(radarA, rearVue), RadarSelection.choosableRadars(listOf(radarA, rearVue, watch)))
        assertNull(RadarSelection.activeRadar(listOf(radarA, rearVue), null))
    }

    @Test fun `a front camera alone is not named as the radar`() {
        assertNull(RadarSelection.activeRadar(listOf(frontCamera, watch), null))
        assertTrue(RadarSelection.setupOffersPick(listOf(frontCamera, watch), chosenMac = null))
    }

    @Test fun `a pin or a radar name counts as paired, never a front camera`() {
        assertFalse(RadarSelection.hasLinkableRadar(listOf(frontCamera, watch), chosenMac = null))
        assertFalse(RadarSelection.hasLinkableRadar(listOf(watch), chosenMac = "DD:DD:DD:DD:DD:DD"))
        assertFalse(RadarSelection.hasLinkableRadar(listOf(frontCamera, rearLight), chosenMac = null))
        assertTrue(RadarSelection.hasLinkableRadar(listOf(frontCamera, rearVue), chosenMac = null))
        assertTrue(RadarSelection.hasLinkableRadar(listOf(watch), chosenMac = watch.mac.lowercase()))
    }

    private val vendorNamed = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:0A", "Varia RVR315")

    @Test fun `a lone radar named only by the vendor word reads unpaired and can be picked`() {
        val lone = listOf(vendorNamed)
        assertFalse(RadarSelection.hasLinkableRadar(lone, chosenMac = null))
        assertEquals(lone, RadarSelection.unlistedDevices(lone, emptyList()))
        assertTrue(RadarSelection.setupOffersPick(lone, chosenMac = null))
        assertNull(RadarSelection.activeRadar(lone, chosenMac = null))

        // The pick is what makes it the radar, and what lets it link.
        assertTrue(RadarSelection.hasLinkableRadar(lone, vendorNamed.mac))
        assertEquals(vendorNamed, RadarSelection.activeRadar(lone, vendorNamed.mac))
        assertTrue(
            RadarSelection.shouldLinkRadar(vendorNamed.mac, nameMatchesRadar = false, chosenMac = vendorNamed.mac, bondedRadarMacs = setOf(vendorNamed.mac)),
        )
    }

    @Test fun `setup keeps the pick for a radar whose name could be something else`() {
        // "Rear Vue 2" links by name, but only "rearvue" unspaced can be
        // nothing but a rear unit.
        assertEquals(rearVue, RadarSelection.activeRadar(listOf(rearVue, watch), null))
        assertTrue(RadarSelection.setupOffersPick(listOf(rearVue, watch), chosenMac = null))
        assertTrue(RadarSelection.setupOffersPick(listOf(rearVue, watch), chosenMac = rearVue.mac))
    }

    @Test fun `the dashcam, the eBike and front cameras are never offered as the radar`() {
        // The camera goes by its name, not yet saved as the dashcam; another
        // device saved as the dashcam goes by its address.
        val savedCam = RadarSelection.BondedRadar("AA:BB:CC:DD:EE:0C", "Front cam")
        val bonded = listOf(radarA, frontCamera, savedCam, eBike, watch)
        val known = listOf(savedCam.mac.lowercase(), eBike.mac, null)
        assertEquals(listOf(radarA, watch), RadarSelection.pickableDevices(bonded, known))
        assertEquals(listOf(watch), RadarSelection.unlistedDevices(bonded, known))
    }

    @Test fun `a front camera beside the radar does not unsettle it`() {
        assertEquals(radarA, RadarSelection.activeRadar(listOf(radarA, frontCamera), null))
        assertFalse(RadarSelection.setupOffersPick(listOf(radarA, frontCamera, watch), chosenMac = null))
    }

    @Test fun `setup offers the pick until a named radar is the active one`() {
        // Nothing settled: offer.
        assertTrue(RadarSelection.setupOffersPick(listOf(watch), chosenMac = null))
        // A radar the app knows by name: never meet the list of watches.
        assertFalse(RadarSelection.setupOffersPick(listOf(radarA, watch), chosenMac = null))
        assertFalse(RadarSelection.setupOffersPick(listOf(radarA, watch), chosenMac = macA.lowercase()))
        // A pick from the list stays changeable where it was made.
        assertTrue(RadarSelection.setupOffersPick(listOf(radarA, watch), chosenMac = watch.mac))
        assertTrue(RadarSelection.setupOffersPick(listOf(unknownRadar), chosenMac = unknownRadar.mac))
        // A front camera is not a settled radar, whatever its name says.
        assertTrue(RadarSelection.setupOffersPick(listOf(frontCamera, unknownRadar), chosenMac = null))
    }

    @Test fun `the active radar is the pin, else the one named radar`() {
        assertEquals(watch, RadarSelection.activeRadar(listOf(radarA, watch), watch.mac))
        assertEquals(watch, RadarSelection.activeRadar(listOf(radarA, watch), watch.mac.lowercase()))
        assertEquals(radarA, RadarSelection.activeRadar(listOf(radarA, watch), null))
        assertEquals(radarA, RadarSelection.activeRadar(listOf(radarA, watch), "DD:DD:DD:DD:DD:DD"))
        assertNull(RadarSelection.activeRadar(listOf(radarA, radarB), null))
        assertNull(RadarSelection.activeRadar(listOf(watch), null))
    }

    @Test fun `a pin off the named radars is the pinned device, while one is paired`() {
        assertEquals(watch, RadarSelection.pinOffNamedRadars(listOf(radarA, watch), watch.mac.lowercase()))
        // Two named radars and a third device pinned.
        assertEquals(watch, RadarSelection.pinOffNamedRadars(listOf(radarA, radarB, watch), watch.mac))
        // A stored pin on a front camera, which the hatch no longer offers.
        assertEquals(frontCamera, RadarSelection.pinOffNamedRadars(listOf(radarA, frontCamera), frontCamera.mac))
        // Name-match links the named radar, so this pin is the one exception.
        assertEquals(vendorNamed, RadarSelection.pinOffNamedRadars(listOf(radarA, vendorNamed), vendorNamed.mac))
    }

    @Test fun `a pin on a named radar, a pin gone, or no named radar is not off them`() {
        assertNull(RadarSelection.pinOffNamedRadars(listOf(radarA, watch), macA.lowercase()))
        assertNull(RadarSelection.pinOffNamedRadars(listOf(radarA, radarB, watch), macB))
        assertNull(RadarSelection.pinOffNamedRadars(listOf(radarA, watch), "DD:DD:DD:DD:DD:DD"))
        assertNull(RadarSelection.pinOffNamedRadars(listOf(radarA, watch), null))
        // An unlisted radar pinned with nothing named beside it.
        assertNull(RadarSelection.pinOffNamedRadars(listOf(unknownRadar, frontCamera), unknownRadar.mac))
        assertNull(RadarSelection.pinOffNamedRadars(emptyList(), watch.mac))
    }

    @Test fun `a pin off the named radars is always offered the chooser`() {
        // Home sends the rider to the radar screen for it, so that screen must
        // have a radar to offer back.
        val devices = listOf(radarA, radarB, watch, frontCamera, unknownRadar, eBike, vendorNamed)
        val pins = devices.map { it.mac } + listOf(null, "DD:DD:DD:DD:DD:DD")
        var cases = 0
        for (mask in 0 until (1 shl devices.size)) {
            val bonded = devices.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            for (pin in pins) {
                if (RadarSelection.pinOffNamedRadars(bonded, pin) != null) {
                    cases++
                    assertTrue("$bonded pin=$pin", RadarSelection.shouldOfferChooser(bonded, pin))
                }
            }
        }
        assertTrue("the matrix must reach the state", cases > 0)
    }

    private fun distanceOnly(remembered: String?, pin: String?, paired: List<RadarSelection.BondedRadar>, source: DataSource = DataSource.NONE, readable: Boolean = true) = RadarSelection.reportsDistanceOnly(source, remembered, pin, paired, readable)

    private fun lastRide(remembered: String?, pin: String?, paired: List<RadarSelection.BondedRadar>, source: DataSource = DataSource.NONE, readable: Boolean = true) = RadarSelection.lastRideDistanceOnly(source, remembered, pin, paired, readable)

    @Test fun `with two radars and no pick neither is distance only`() {
        assertFalse(distanceOnly(macA, null, listOf(radarA, radarB)))
        assertFalse(distanceOnly(macB, null, listOf(radarA, radarB)))
    }

    @Test fun `the remembered radar is distance only where it is the one that would link`() {
        assertTrue(distanceOnly(macA, null, listOf(radarA, watch)))
        assertTrue(distanceOnly(macA.lowercase(), null, listOf(radarA)))
        assertTrue(distanceOnly(macB, macB, listOf(radarA, radarB)))
        assertFalse(distanceOnly(macA, macB, listOf(radarA, radarB)))
        // An unlisted name, pinned.
        assertTrue(distanceOnly(unknownRadar.mac, unknownRadar.mac, listOf(radarA, unknownRadar)))
        // Unpinned, the app already calls such a device not paired.
        assertFalse(distanceOnly(unknownRadar.mac, null, listOf(unknownRadar)))
        assertFalse(distanceOnly(macB, null, listOf(radarA, watch)))
        assertFalse(distanceOnly(null, null, listOf(radarA)))
    }

    @Test fun `with a pick gone the only named radar is the one that would link`() {
        assertTrue(distanceOnly(macA, watch.mac, listOf(radarA)))
        assertFalse(distanceOnly(macA, watch.mac, listOf(radarA, radarB)))
        assertFalse(distanceOnly(watch.mac, watch.mac, listOf(radarA)))
    }

    @Test fun `an unread paired list keeps the remembered radar, or the pin's`() {
        assertTrue(distanceOnly(macA, null, emptyList(), readable = false))
        assertTrue(distanceOnly(macA, macA, emptyList(), readable = false))
        assertFalse(distanceOnly(macA, macB, emptyList(), readable = false))
    }

    @Test fun `a read paired list with nothing on it is no radar at all`() {
        assertFalse(distanceOnly(macA, null, emptyList()))
        assertFalse(distanceOnly(macA, macA, emptyList()))
        assertFalse(lastRide(macA, null, emptyList()))
        assertFalse(lastRide(macA, macA, emptyList()))
    }

    @Test fun `the last ride's radar counts among two while no pick is on the other`() {
        assertTrue(lastRide(macA, null, listOf(radarA, radarB)))
        assertTrue(lastRide(macB, macB, listOf(radarA, radarB)))
        assertFalse(lastRide(macA, macB, listOf(radarA, radarB)))
        assertTrue(lastRide(macA, watch.mac, listOf(radarA, radarB)))
        assertFalse(lastRide(macB, null, listOf(radarA)))
        assertTrue(lastRide(macA, null, emptyList(), readable = false))
        assertFalse(lastRide(macA, null, listOf(radarA), DataSource.V2))
        assertTrue(lastRide(null, null, listOf(radarA), DataSource.V1))
    }

    @Test fun `a stream outranks the remembered radar`() {
        assertTrue(distanceOnly(null, macB, listOf(radarA, radarB), DataSource.V1))
        assertFalse(distanceOnly(macA, macA, listOf(radarA), DataSource.V2))
        assertFalse(distanceOnly(macA, null, emptyList(), DataSource.V2))
    }

    @Test fun `isRadarName matches a rear advert, rejects others`() {
        assertTrue(RadarSelection.isRadarName("RearVue8"))
        assertTrue(RadarSelection.isRadarName("RTL515"))
        assertFalse(RadarSelection.isRadarName("Varia RTL"))
        assertFalse(RadarSelection.isRadarName("Vue"))
        assertFalse(RadarSelection.isRadarName("Bosch eBike"))
        assertFalse(RadarSelection.isRadarName(null))
    }
}
