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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** Which radar the service starts as devices are paired and unpaired, which
 *  one it only guesses at, and which paired names count as a radar. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceRadarPairingTest : BikeRadarServiceHarness() {

    /** A ride confirmed by the service's own eBike path with the radar never
     *  up and only [bondedName] paired, picked as the radar or not, then the
     *  tick cadence the loop would sleep for. */
    private fun tickDelayOnARideWithNoRadar(bondedName: String?, picked: Boolean = false): Long {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val bonded = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        if (bondedName != null) shadowOf(bonded).setName(bondedName)
        shadowOf(adapter).setBondedDevices(if (bondedName != null) setOf(bonded) else emptySet())
        if (picked) Prefs(app).radarMac = bonded.address
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertEquals("idle before any ride", 30_000L, service.walkAwayTickDelayMs())
        repeat(13) {
            service.ebikeSnapshotCoordinator.onSnapshot(LiveDataSnapshot(systemLocked = false, speedRaw = 2_000))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        }
        service.radarLinkCoordinator.evaluateRadarDrop(android.os.SystemClock.elapsedRealtime())
        val delay = service.walkAwayTickDelayMs()
        controller.destroyAndWait()
        return delay
    }

    @Test
    fun aRadarPairedWhileNoLinkRunsStartsOnItsPairing() {
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(RADAR_A, "RearVue8")
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))
        // A scan sighting writes the same start line, so the pairing says so.
        assertTrue(journal.readText().contains("device paired; treated as a sighting RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aDifferentRadarPairedAfterTheOldOneWasForgottenLinks() {
        // What the radar screen tells a rider replacing their radar to do.
        // The new radar is not the watched one, so start()'s adapter query
        // is what lifts the gate.
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        shadowOf(adapter.getRemoteDevice(RADAR_A)).setBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(RADAR_A))
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        idleMainUntil { journal.readText().contains("radar bond removed") }

        pair(RADAR_B, "RTL515")
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertTrue(journal.readText().contains("radar re-paired (adapter) RTL515"))
        controller.destroyAndWait()
    }

    @Test
    fun theLinkedRadarRePairedAfterItsPairingWasRemovedLinksAgain() {
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        shadowOf(adapter.getRemoteDevice(RADAR_A)).setBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(RADAR_A))
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        idleMainUntil { journal.readText().contains("radar bond removed") }

        pair(RADAR_A, "RearVue8")
        idleMainUntil { journal.starts("RearVue8") == 2 }
        assertEquals("got:\n${journal.readText()}", 2, journal.starts("RearVue8"))
        assertTrue(journal.readText().contains("radar re-paired (broadcast) RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun unpairingAnotherDeviceLeavesTheRadarLinkAlone() {
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }

        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice("AA:BB:CC:DD:EE:44"))
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        shadowOf(app.mainLooper).idle()
        assertFalse("got:\n${journal.readText()}", journal.readText().contains("radar bond removed"))
        controller.destroyAndWait()
    }

    @Test
    fun aReplacementPairedBesideTheOldRadarLinksWhenTheOldOneIsUnpaired() {
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        pair(RADAR_B, "RTL515")
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("a paired link gives way to none, got:\n${journal.readText()}", 0, journal.starts("RTL515"))

        unpair(RADAR_A)
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertTrue("got:\n$text", text.contains("radar bond removed"))
        assertEquals("got:\n$text", 1, journal.starts("RTL515"))
        assertEquals("got:\n$text", 1, journal.starts("RearVue8"))
        // Only awaited, so nothing covers the rider yet. The handshake that
        // clears it: `RadarLinkChoosingRadarTest.theRePairNoticeOutlivesAGuess`.
        assertTrue("the re-pair notice must stay", rePairNoticeShown())
        controller.destroyAndWait()
    }

    @Test
    fun aRadarUnpairedAndPairedAgainLinksWithASparePaired() {
        // Unpairing it starts the spare, which waits without limit in a drawer.
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        reportBonded(RADAR_B)
        unpair(RADAR_A)
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertTrue(rePairNoticeShown())

        pair(RADAR_A, "RearVue8")
        idleMainUntil { journal.starts("RearVue8") == 2 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("the radar paired again must link, got:\n$text", 2, journal.starts("RearVue8"))
        assertEquals("got:\n$text", 1, journal.starts("RTL515"))
        assertFalse("paired again, so the notice must go", rePairNoticeShown())
        controller.destroyAndWait()
    }

    @Test
    fun aCachedRadarStillWaitedForKeepsItsLinkWhenASpareIsPaired() {
        // Switched off at home while the rider pairs the spare. Its next
        // sighting is the only one it gets, so the link must still be its own.
        val (controller, service, journal) = serviceWithPairedAndCached(mapOf(RADAR_A to "RearVue8"), listOf("RearVue8" to RADAR_A))
        idleMainUntil { journal.starts("RearVue8") == 1 }
        // The replay can come after the start with no sighting.
        idleMainUntil(timeoutMs = 500L) { false }
        pair(RADAR_B, "RTL515")
        idleMainUntil(timeoutMs = 500L) { false }
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("the spare took the link, got:\n$text", 0, journal.starts("RTL515"))
        assertEquals("got:\n$text", 1, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedWhileAnotherIsOnlyGuessedAtLinks() {
        // The one paired radar was never seen: nothing says it is on the bike.
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        idleMainUntil { journal.starts("RTL515") == 1 }
        pair(RADAR_A, "RearVue8")
        idleMainUntil { journal.starts("RearVue8") == 1 }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("RearVue8"))
        assertTrue("got:\n$text", text.contains("radar link moving: the linked radar was started with no sighting"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarStartedWithNoSightingAndThenSightedKeepsItsLink() {
        val (controller, service, journal) = twoRadarService(listOf(RADAR_B))
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("it must have started, got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        readDevice(service, "RTL515", RADAR_B, 1)
        pair(RADAR_A, "RearVue8")
        readDevice(service, "RearVue8", RADAR_A, 2)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarStartedWithNoSightingAndUnpairedLinksWhenPairedAgain() {
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        idleMainUntil { journal.starts("RTL515") == 1 }
        unpair(RADAR_B)
        idleMainUntil(timeoutMs = 500L) { false }
        assertTrue("got:\n${journal.readText()}", journal.readText().contains("radar bond removed"))
        assertTrue(rePairNoticeShown())
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())

        pair(RADAR_B, "RTL515")
        idleMainUntil { journal.starts("RTL515") == 2 }
        assertEquals("got:\n${journal.readText()}", 2, journal.starts("RTL515"))
        assertFalse(rePairNoticeShown())
        controller.destroyAndWait()
    }

    @Test
    fun theRePairNoticeOutlivesTheCacheReplaysStart() {
        // Two spares paired, so only the replay of the cached one starts it.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val (controller, service, journal) = serviceWithPairedAndCached(mapOf(RADAR_A to "RearVue8", RADAR_B to "RTL515", UNLISTED to "RTL516"), emptyList())
        readDevice(service, "RearVue8", RADAR_A, 1)
        assertEquals(1, journal.starts("RearVue8"))
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(listOf("RTL515" to RADAR_B))
        reportBonded(RADAR_B)
        unpair(RADAR_A)
        assertTrue(rePairNoticeShown())

        for (on in listOf(false, true)) {
            shadowOf(adapter).setEnabled(on)
            val state = if (on) android.bluetooth.BluetoothAdapter.STATE_ON else android.bluetooth.BluetoothAdapter.STATE_OFF
            app.sendBroadcast(
                Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, state),
            )
            shadowOf(app.mainLooper).idle()
        }
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertTrue("only awaited, so the notice must stay", rePairNoticeShown())
        controller.destroyAndWait()
    }

    @Test
    fun aFrontCameraPairedIsNotTakenForTheRadar() {
        // Its name passes the gate a scan wake applies, so only the sighting's
        // own radar match keeps it off the radar link.
        val (controller, _, journal) = twoRadarService(emptyList())
        pair("AA:BB:CC:DD:EE:44", "Varia Vue 84509")
        assertTrue(journal.readText().contains("device paired; treated as a sighting Varia Vue #####"))
        assertEquals(0, journal.starts("Varia Vue #####"))
        controller.destroyAndWait()
    }

    @Test
    fun aDevicePairedThatIsNotARadarIsLeftAlone() {
        // "Rear" alone is neither a radar name nor a name a scan wake accepts.
        val (controller, service, journal) = twoRadarService(emptyList())
        pair("AA:BB:CC:DD:EE:44", "Rear light")
        readDevice(service, "Rear light", "AA:BB:CC:DD:EE:44", 1)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(0, journal.starts("Rear light"))
        controller.destroyAndWait()
    }

    @Test
    fun aPairedLinkNeverGivesWayToAnotherPairedRadar() {
        // Two radars paired and none pinned: name-match linked one, and the
        // other's sighting must not cut a radar that is still paired.
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))

        readDevice(service, "RTL515", RADAR_B, 2)
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("got:\n$text", 0, journal.starts("RTL515"))
        assertFalse("got:\n$text", text.contains("is not paired"))
        controller.destroyAndWait()
    }

    @Test
    fun anEmptyReadNeverReplacesARunningLink() {
        // Bluetooth off and a refused read both list nothing, which says
        // nothing about the radar streaming now.
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))

        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        readDevice(service, "RTL515", RADAR_B, 2)
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("got:\n$text", 0, journal.starts("RTL515"))
        assertFalse("got:\n$text", text.contains("is not paired"))
        controller.destroyAndWait()
    }

    @Test
    fun aRideWithNoRadarTicksFastOnlyWhenARadarIsPaired() {
        // The service half of the no-radar warning: the loop's cadence comes
        // from the coordinator, and "a radar is paired" from the bonded list.
        // Either wired to a constant leaves the coordinator tests green.
        assertEquals(2_000L, tickDelayOnARideWithNoRadar("RearVue8"))
        assertEquals(30_000L, tickDelayOnARideWithNoRadar(null))
    }

    @Test
    fun aRideWithOnlyAFrontCameraPairedStaysOnTheIdleTick() {
        // Paired under a name that also carries the vendor word. The live link
        // never streams from it, so there is no radar to warn about.
        assertEquals(30_000L, tickDelayOnARideWithNoRadar("Varia Vue 84509"))
    }

    @Test
    fun aRideWithAnUnpickedRadarNamedOnlyByTheVendorWordStaysOnTheIdleTick() {
        // Reads "Radar not paired" at home, and carries no no-radar warning
        // until it is picked; do not re-arm the warning on this name without
        // also linking it.
        assertEquals(30_000L, tickDelayOnARideWithNoRadar("Varia RVR315"))
    }

    @Test
    fun aRideWithAnUnpickedDeviceNamedOnlyByRearStaysOnTheIdleTick() {
        // No unpinned route links it, so there is no radar to warn about.
        assertEquals(30_000L, tickDelayOnARideWithNoRadar("Rear light"))
    }

    @Test
    fun aRideWithAPickedDeviceNamedOnlyByRearTicksFast() {
        assertEquals(2_000L, tickDelayOnARideWithNoRadar("Rear light", picked = true))
    }

    @Test
    fun aRideWithAPickedRadarNamedOnlyByTheVendorWordTicksFast() {
        // The pin is what links it, so the warning has a radar to ask about.
        assertEquals(2_000L, tickDelayOnARideWithNoRadar("Varia RVR315", picked = true))
    }

    @Test
    fun aRadarNamedOnlyByTheVendorWordLinksOnlyOncePinned() {
        val mac = UNLISTED
        val name = "Varia RVR315"
        val (controller, service, journal) = twoRadarService(emptyList())
        pair(mac, name)
        assertTrue(journal.readText().contains("device paired; treated as a sighting $name"))
        readDevice(service, name, mac, 1)
        assertEquals("got:\n${journal.readText()}", 0, journal.starts(name))

        // The scan has reported it once already, so no sighting follows.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(mac, name))
        idleMainUntil { journal.starts(name) == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts(name))
        controller.destroyAndWait()
    }
}
