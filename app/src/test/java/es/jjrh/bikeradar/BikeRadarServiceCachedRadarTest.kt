// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Intent
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ConnectionLog
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

/** What the known-device cache and the one-shot battery read do beside the
 *  radar link. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceCachedRadarTest : BikeRadarServiceHarness() {

    /** The front camera picked, paired and cached, so the service's start runs
     *  no active scan, and RTL515 paired with [cached] for the rest. */
    private fun oneStartBesideACachedCamera(cached: List<Pair<String, String>>) {
        Prefs(app).apply {
            dashcamMac = CAMERA
            dashcamOwnership = DashcamOwnership.YES
        }
        val (controller, _, journal) = serviceWithPairedAndCached(
            mapOf(RADAR_B to "RTL515", CAMERA to "Varia Vue 84509"),
            cached + ("Varia Vue 84509" to CAMERA),
        )
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("RTL515"))
        assertEquals("got:\n$text", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun aServiceStartedWithAPairedRadarTheCacheLacksStartsIt() = oneStartBesideACachedCamera(emptyList())

    @Test
    fun aServiceStartedWithAnUnpinnedRadarPairedAndCachedStartsOneLink() = oneStartBesideACachedCamera(listOf("RTL515" to RADAR_B))

    @Test
    fun aLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn() = aCachedRadarAsBluetoothComesOn(pairedAs = "RearVue8", before = listOf("RearVue8"), after = listOf("RearVue8", "RearVue8"))

    // The name decides the radar's Home Assistant entities, and the paired
    // list can hold another than the radar advertises.
    @Test
    fun aRadarPairedUnderAnotherNameKeepsTheCachedOne() = aCachedRadarAsBluetoothComesOn(pairedAs = "RTL516", before = listOf("RearVue8"), after = listOf("RearVue8", "RearVue8"))

    @Test
    fun aPickedRadarStartsUnderItsPairedNameAsBluetoothComesOn() {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_A, "Tail Unit 8"))
        aCachedRadarAsBluetoothComesOn(pairedAs = "Tail Unit 8", before = listOf("RearVue8"), after = listOf("RearVue8", "Tail Unit 8"))
    }

    // The battery rows with no radar picked show only a radar's name.
    @Test
    fun aCachedNameThatIsNotARadarsDoesNotNameTheLink() = aCachedRadarAsBluetoothComesOn(pairedAs = "RTL515", before = emptyList(), after = listOf("RTL515"), cachedAs = "Tail unit")

    /** The name each radar link started under, in order. */
    private fun ConnectionLog.radarNames() = if (exists()) readLines().filter { "radar link start " in it }.map { it.substringAfter("radar link start ") } else emptyList()

    /** The service starts with Bluetooth off, which then comes on. [before] and
     *  [after] name every radar link started so far at each point. */
    private fun aCachedRadarAsBluetoothComesOn(pairedAs: String, before: List<String>, after: List<String>, cachedAs: String = "RearVue8") {
        // On a phone the first link's attempts fail against the dead radio and
        // it can be asleep in its backoff by now; here it waits on its first
        // connection, and the restart is the same.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        val (controller, _, journal) = serviceWithPairedAndCached(emptyMap(), listOf(cachedAs to RADAR_A))
        idleMainUntil { journal.radarNames() == before }
        idleMainUntil(timeoutMs = 300L) { false }
        assertEquals(before, journal.radarNames())
        val radar = adapter.getRemoteDevice(RADAR_A).also { shadowOf(it).setName(pairedAs) }
        val opened = shadowOf(radar).bluetoothGatts.size

        shadowOf(adapter).setBondedDevices(setOf(radar))
        shadowOf(adapter).setEnabled(true)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        idleMainUntil { shadowOf(radar).bluetoothGatts.size > opened }
        idleMainUntil(timeoutMs = 300L) { false }
        assertEquals("got:\n${journal.readText()}", after, journal.radarNames())
        val gatts = shadowOf(radar).bluetoothGatts
        assertEquals("one new connection", opened + 1, gatts.size)
        assertEquals("and only it is open", listOf(gatts.last()), gatts.filterNot { shadowOf(it).isClosed })
        controller.destroyAndWait()
    }

    private fun knownDevices() = KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).load()

    @Test
    fun aStaleCachedAddressDoesNotHoldTheLinkSlot() {
        // The cache can name a radar since unpaired. Linked, its loop never
        // ends: no bond-removed broadcast comes for an address already gone.
        // The paired front camera cached beside it must stay and be replayed.
        // A pause holds the start its settings ask for, not the replay's.
        val prefs = Prefs(app).apply {
            dashcamMac = CAMERA
            dashcamOwnership = DashcamOwnership.YES
            autoLightModeEnabled = true
            pausedUntilEpochMs = Long.MAX_VALUE
        }
        val (controller, service, journal) = serviceWithPairedAndCached(
            // A second paired radar, so that nothing but a sighting starts one.
            mapOf(RADAR_B to "RTL515", UNLISTED to "RTL516", CAMERA to "Varia Vue 84509"),
            listOf("RearVue8" to RADAR_A, "Varia Vue 84509" to CAMERA),
        )
        // Before the sighting below, whose battery read caches what it sees.
        idleMainUntil { knownDevices().none { it.second == RADAR_A } }
        assertEquals("only the stale entry may leave the cache", listOf("Varia Vue 84509" to CAMERA), knownDevices())
        idleMainUntil { journal.exists() && journal.readText().contains("camera link start Varia Vue #####") }
        val replayed = if (journal.exists()) journal.readText() else ""
        assertTrue("the kept camera must be replayed, got:\n$replayed", replayed.contains("camera link start Varia Vue #####"))
        assertTrue("got:\n$replayed", replayed.contains("known devices dropped: not paired (dropped=1)"))
        // A sighting of the stale address first, so the start gate is tested
        // apart from the replay.
        prefs.pausedUntilEpochMs = 0L
        readDevice(service, "RearVue8", RADAR_A, 1)
        readDevice(service, "RTL515", RADAR_B, 2)
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = if (journal.exists()) journal.readText() else ""
        assertEquals("the paired radar must link, got:\n$text", 1, journal.starts("RTL515"))
        assertEquals("an unpaired address was linked, got:\n$text", 0, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aLoopStartedWithBluetoothOffEndsAndThePairedRadarStartsWhenItComesOn() {
        // Bluetooth off lists nothing paired, so the cached radar starts, and
        // it is one since unpaired.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        val (controller, _, journal) = serviceWithPairedAndCached(emptyMap(), listOf("RearVue8" to RADAR_A))
        idleMainUntil { journal.exists() && journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))

        // On, the adapter lists the radar that was paired all along.
        val paired = adapter.getRemoteDevice(RADAR_B).also { shadowOf(it).setName("RTL515") }
        shadowOf(adapter).setBondedDevices(setOf(paired))
        shadowOf(adapter).setEnabled(true)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        val text = journal.readText()
        assertEquals("the paired radar must link, got:\n$text", 1, journal.starts("RTL515"))
        assertEquals("the unpaired one must not start again, got:\n$text", 1, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    // ── no one-shot battery read beside the radar link ──────────────────────

    /** [name] pinned and paired at [UNLISTED], with its link started. */
    private fun pinnedAndLinked(name: String): Triple<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService, ConnectionLog> {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, name))
        val started = serviceWithPairedAndCached(mapOf(UNLISTED to name), emptyList())
        idleMainUntil { started.third.starts(name) == 1 }
        assertEquals(1, started.third.starts(name))
        return started
    }

    /** A one-shot read caches the device before it connects, so an entry
     *  means a second GATT client was opened on it. */
    private fun assertNoReadOf(mac: String, journal: ConnectionLog) {
        idleMainUntil(timeoutMs = 500L) { knownDevices().any { it.second == mac } }
        assertEquals("got:\n${journal.readText()}", emptyList<Pair<String, String>>(), knownDevices())
    }

    private fun noReadBesideThePinnedLink(name: String) {
        val (controller, service, journal) = pinnedAndLinked(name)
        readDevice(service, name, UNLISTED, 1)
        assertNoReadOf(UNLISTED, journal)
        controller.destroyAndWait()
    }

    @Test
    fun aPinnedRadarNamedOnlyByRearIsNotReadBesideItsLink() = noReadBesideThePinnedLink("Rear light")

    @Test
    fun aPinnedRadarWithANameNoMatchKnowsIsNotReadBesideItsLink() = noReadBesideThePinnedLink("Tail unit")

    @Test
    fun aLinkKeptWhenThePickMovesToAnUnpairedRadarIsNotReadBesideIt() {
        val name = "Varia RVR315"
        val (controller, service, journal) = pinnedAndLinked(name)
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "Tail Unit 9"))
        idleMainUntil { journal.readText().contains("radar pin not bonded; link kept") }
        assertTrue("got:\n${journal.readText()}", journal.readText().contains("radar pin not bonded; link kept"))
        readDevice(service, name, UNLISTED, 1)
        assertNoReadOf(UNLISTED, journal)
        controller.destroyAndWait()
    }

    /** The control for [assertNoReadOf]: with no link, a sighting is read, and
     *  the cache shows it within the same wait. */
    @Test
    fun aSightingWithNoLinkRunningIsReadAndTheCacheShowsIt() {
        Prefs(app).apply {
            dashcamMac = CAMERA
            dashcamOwnership = DashcamOwnership.YES
        }
        val (controller, service, _) = serviceWithPairedAndCached(mapOf(CAMERA to "Varia Vue 84509"), emptyList())
        readDevice(service, "Varia Vue 84509", CAMERA, 1)
        idleMainUntil(timeoutMs = 500L) { knownDevices().any { it.second == CAMERA } }
        assertEquals(listOf("Varia Vue 84509" to CAMERA), knownDevices())
        controller.destroyAndWait()
    }

    /** The readable list lacks [pin], so name-match links the paired radar. */
    private fun noReadOfAPinTheLinkDoesNotHold(pin: String) {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(pin, "Tail unit"))
        val (controller, service, journal) = serviceWithPairedAndCached(mapOf(RADAR_B to "RTL515"), emptyList())
        readDevice(service, "RTL515", RADAR_B, 1)
        idleMainUntil { journal.starts("RTL515") == 1 }
        readDevice(service, "Tail unit", UNLISTED, 2)
        assertNoReadOf(UNLISTED, journal)
        // For the link, not for want of pairing, which the reader refuses too.
        assertTrue(ShadowLog.getLogsForTag("BikeRadar").any { it.msg.startsWith("skip Tail unit (radar link loop running") })
        controller.destroyAndWait()
    }

    @Test
    fun aPinTheLinkDoesNotHoldIsNotReadBesideIt() = noReadOfAPinTheLinkDoesNotHold(UNLISTED)

    @Test
    fun aPinStoredInAnotherCaseIsNotReadBesideTheLinkEither() = noReadOfAPinTheLinkDoesNotHold(UNLISTED.lowercase())

    @Test
    fun aSecondRadarIsNotReadWhileTheFirstStreams() {
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        readDevice(service, "RTL515", RADAR_B, 2)
        assertNoReadOf(RADAR_B, journal)
        controller.destroyAndWait()
    }
}
