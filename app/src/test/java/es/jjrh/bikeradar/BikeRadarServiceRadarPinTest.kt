// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Intent
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Which radar the service starts when the rider has pinned one. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceRadarPinTest : BikeRadarServiceHarness() {

    @Test
    fun aPinChangedWhileLinkedMovesTheLink() {
        // Settings, setup and the home card write only the pref. The link to
        // the old radar holds its loop for as long as it runs, so without the
        // service following the pin it streams from the wrong rear unit.
        val prefs = Prefs(app)
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_A, "RearVue8"))
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals(1, journal.starts("RearVue8"))

        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("the pinned radar must be linked, got:\n${journal.readText()}", 1, journal.starts("RTL515"))

        // The same radar in another case is the link it already has.
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B.lowercase(), "RTL515"))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("re-pinning the linked radar must not relink", 1, journal.starts("RTL515"))
        controller.destroyAndWait()
    }

    /** A paired list that calls [onRead] each time it is read. */
    private class WatchedPairedList(
        private val devices: Set<android.bluetooth.BluetoothDevice>,
        private val onRead: () -> Unit,
    ) : AbstractSet<android.bluetooth.BluetoothDevice>() {
        override val size get() = devices.size
        override fun iterator(): Iterator<android.bluetooth.BluetoothDevice> {
            onRead()
            return devices.iterator()
        }
    }

    @Test
    fun aSightingsFollowHeldWhileThePinChangesLeavesTheLinkOnTheNewPin() {
        // The follow a sighting launches reads the pin, then the paired list,
        // where it is held while the rider picks the other radar.
        val prefs = Prefs(app)
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_A, "RearVue8"))
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val holds = java.util.concurrent.atomic.AtomicBoolean(true)
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val paired = WatchedPairedList(adapter.bondedDevices.toSet()) {
            // Only the sighting's follow: the pin collector's reads the list too.
            val stack = Thread.currentThread().stackTrace
            val sightingsFollow = stack.any { it.methodName == "followRadarPin" } && stack.any { "\$scheduleRead\$" in it.className }
            if (sightingsFollow && holds.compareAndSet(true, false)) {
                held.countDown()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        shadowOf(adapter).setBondedDevices(paired)
        try {
            readDevice(service, "RearVue8", RADAR_A, 1)
            assertTrue("the sighting's follow must reach the paired list", held.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, journal.starts("RearVue8"))

            RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
            idleMainUntil { journal.starts("RTL515") == 1 }
            assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        } finally {
            release.countDown()
        }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("the link went back to the old pin, got:\n$text", 1, journal.starts("RearVue8"))
        assertEquals("got:\n$text", 1, journal.starts("RTL515"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinPairedWhileAnotherRadarIsLinkedMovesTheLinkOnItsSighting() {
        // The pin was set before its radar was paired, so name-match linked the
        // other one. The bonded list changes here with no broadcast, so only
        // the pinned radar's sighting can move the link.
        val prefs = Prefs(app)
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals(1, journal.starts("RearVue8"))
        // Neither the service start, before any link, nor a sighting is the
        // pin changing, so neither says the pin is unpaired. The sighting's
        // follow runs off the main thread, so wait it out first.
        idleMainUntil(timeoutMs = 500L) { false }
        assertFalse(journal.readText().contains("pin not bonded"))

        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(RADAR_A), adapter.getRemoteDevice(RADAR_B)))
        // A sighting of the radar the pin does not name moves nothing.
        readDevice(service, "RearVue8", RADAR_A, 2)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(1, journal.starts("RearVue8"))
        assertEquals("only the pinned radar's own sighting may move the link", 0, journal.starts("RTL515"))

        readDevice(service, "RTL515", RADAR_B, 3)
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("the pinned radar must be linked, got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinPairedWhileAnotherRadarIsLinkedMovesTheLinkWhenItBonds() {
        // The scan reports a device on its first match only, until it is lost,
        // so a radar that was advertising before it was paired sends no new
        // sighting.
        val prefs = Prefs(app)
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        pair(RADAR_B, "RTL515")
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("the pinned radar must be linked, got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertTrue(journal.readText().contains("radar link moving to the pinned radar"))
        controller.destroyAndWait()
    }

    @Test
    fun theLinkedRadarBondedAgainKeepsItsLink() {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_A, "RearVue8"))
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        pair(RADAR_A, "RearVue8")
        // The follow it may ask for runs off the main thread.
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RearVue8"))
        assertFalse(journal.readText().contains("moving to the pinned radar"))
        controller.destroyAndWait()
    }

    @Test
    fun aNamelessPinnedRadarPairedIsNotNamedAfterItsAddress() {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(NAMELESS, NAMELESS))
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(NAMELESS, null)
        idleMainUntil { journal.starts("radar") == 1 }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("radar"))
        assertFalse("an address reached the journal:\n$text", Regex("""(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}""").containsMatchIn(text))
        controller.destroyAndWait()
    }

    @Test
    fun aPinnedRadarTheNameMatchDoesNotKnowStartsWhenItIsPaired() {
        // The "my radar isn't listed" pin: only the pin lets it through.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(UNLISTED, "Tail unit")
        idleMainUntil { journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinNotYetPairedKeepsTheLinkAndSaysWhy() {
        val prefs = Prefs(app)
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        // A failed bonded read is empty: it says nothing about the pin.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        idleMainUntil(timeoutMs = 500L) { false }
        assertFalse(journal.readText().contains("pin not bonded"))
        // B is unpaired, so a wrong move would start it as "radar", not "RTL515".
        assertFalse(journal.readText().contains("moving to the pinned radar"))

        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(RADAR_A)))
        // Another case, so the pin is a new value and the collector runs again.
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B.lowercase(), "RTL515"))
        idleMainUntil { journal.readText().contains("radar pin not bonded; link kept") }
        assertTrue("got:\n${journal.readText()}", journal.readText().contains("radar pin not bonded; link kept"))
        // The line is written before the link is asked to move, so wait out
        // a move before saying none came.
        idleMainUntil(timeoutMs = 500L) { false }
        assertFalse(journal.readText().contains("moving to the pinned radar"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinSetWhileNoLinkRunsStartsALinkToIt() {
        // The scan reports a radar already on once, so a pin written after
        // that sighting gets no second one.
        val (controller, _, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(0, journal.radarStarts())

        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("RTL515"))
        assertEquals("got:\n$text", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun anUnlistedPinPairedEarlierStartsWhenItIsPinned() {
        // Its pairing is dropped for its name, so nothing cached it. The pin is
        // in another case than the paired list's address.
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(UNLISTED, "Tail unit")
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(0, journal.radarStarts())

        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED.lowercase(), "Tail unit"))
        idleMainUntil { journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("Tail unit"))

        // Opened under the paired address, the link is still running when a
        // pause ends; under the pin's own case it could not open at all.
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        idleMainUntil(timeoutMs = 300L) { false }
        Prefs(app).pausedUntilEpochMs = 0L
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinSetWithNothingReadablyPairedStartsNothing() {
        // Bluetooth off and a refused read both list nothing.
        val (controller, _, journal) = twoRadarService(emptyList())
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun aPinTheReadablePairedListLacksLeavesTheOnlyPairedRadarToStart() {
        // As that radar's sighting does.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        val (controller, _, journal) = twoRadarService(listOf(RADAR_A))
        idleMainUntil { journal.starts("RearVue8") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("RearVue8"))
        assertEquals("the unpaired pin was linked, got:\n$text", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun bluetoothComingOnStartsAnUncachedPin() {
        // Off, Android lists nothing paired; on, the cache has nothing to replay.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = serviceWithPairedAndCached(emptyMap(), emptyList())
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.radarStarts())

        val pinned = adapter.getRemoteDevice(UNLISTED).also { shadowOf(it).setName("Tail unit") }
        shadowOf(adapter).setBondedDevices(setOf(pinned))
        shadowOf(adapter).setEnabled(true)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        shadowOf(app.mainLooper).idle()
        idleMainUntil { journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun aServiceStartedWithAPairedPinTheCacheNeverHeldStartsIt() {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = serviceWithPairedAndCached(mapOf(UNLISTED to "Tail unit"), emptyList())
        idleMainUntil { journal.exists() && journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun aServiceStartedWithThePinPairedAndCachedStartsOneLink() {
        // The cache replay and the pin both ask for it.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "Tail Unit 9"))
        val (controller, _, journal) = serviceWithPairedAndCached(mapOf(RADAR_B to "Tail Unit 9"), listOf("Tail Unit 9" to RADAR_B))
        idleMainUntil { journal.starts("Tail Unit 9") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun startingWithBluetoothOffAPinnedRiderLinksOnlyThePin() {
        // Bluetooth off, and an empty paired list, as Android's is with the
        // adapter off. The cache replays both at the start. The pin's name is
        // one the match does not know.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = serviceWithPairedAndCached(
            emptyMap(),
            listOf("RearVue8" to RADAR_A, "Tail unit" to UNLISTED),
        )
        idleMainUntil { journal.exists() && journal.starts("Tail unit") == 1 }
        val text = if (journal.exists()) journal.readText() else ""
        assertEquals("another radar was linked, got:\n$text", 0, journal.starts("RearVue8"))
        assertEquals("the pinned radar must link, got:\n$text", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun anUnlistedPinPairedBesideANamedRadarLinksOnlyThePin() {
        // Every paired address counts towards "the pin is still paired", not
        // only those with a radar name.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, service, journal) = serviceWithPairedAndCached(mapOf(RADAR_A to "RearVue8", UNLISTED to "Tail unit"), emptyList())
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("the named radar was linked, got:\n${if (journal.exists()) journal.readText() else ""}", 0, journal.starts("RearVue8"))

        readDevice(service, "Tail unit", UNLISTED, 2)
        idleMainUntil { journal.starts("Tail unit") == 1 }
        assertEquals("the pinned radar must link, got:\n${journal.readText()}", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinnedRiderStartsNoAddressTheReadablePairedListLacks() {
        // The pin is not in the readable list, so name-match picks, and the
        // list still gates the start.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        // Two radars paired, so that nothing but a sighting starts one.
        val (controller, service, journal) = serviceWithPairedAndCached(mapOf(RADAR_B to "RTL515", CAMERA to "RTL516"), emptyList())
        // Both before the paired radar's, so no running loop refuses them.
        readDevice(service, "RearVue8", RADAR_A, 1)
        // The pin's own sighting starts nothing either.
        readDevice(service, "Tail unit", UNLISTED, 2)
        idleMainUntil(timeoutMs = 500L) { false }
        val text = if (journal.exists()) journal.readText() else ""
        assertEquals("an unpaired radar was linked, got:\n$text", 0, journal.starts("RearVue8"))
        assertEquals("the unpaired pin was linked, got:\n$text", 0, journal.starts("Tail unit"))

        readDevice(service, "RTL515", RADAR_B, 3)
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("the paired radar must link, got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedBesideAnUnpairedPinsLoopTakesTheSlot() {
        // With nothing paired the pin links through the empty read. Once a
        // radar is paired the list is readable, and it lacks the pin.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = serviceWithPairedAndCached(emptyMap(), listOf("Tail unit" to UNLISTED))
        idleMainUntil { journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("Tail unit"))

        pair(RADAR_B, "RTL515")
        idleMainUntil { journal.starts("RTL515") == 1 }
        // The pin follow the sighting asks for runs off the main thread.
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("the paired radar must link, got:\n$text", 1, journal.starts("RTL515"))
        assertTrue("got:\n$text", text.contains("radar link moving: the linked radar is not paired"))
        assertEquals("the unpaired pin must not take the link back, got:\n$text", 1, journal.starts("Tail unit"))
        controller.destroyAndWait()
    }

    @Test
    fun aLinkMovedToANamelessPinIsNotNamedAfterItsAddress() {
        // The journal and logs carry the link's name; a device with no
        // readable name is listed under its address.
        val prefs = Prefs(app)
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, NAMELESS))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        RadarSelection.pin(prefs, RadarSelection.BondedRadar(NAMELESS, NAMELESS))
        idleMainUntil { journal.starts("radar") == 1 }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("radar"))
        assertFalse("an address reached the journal:\n$text", Regex("""(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}""").containsMatchIn(text))
        controller.destroyAndWait()
    }
}
