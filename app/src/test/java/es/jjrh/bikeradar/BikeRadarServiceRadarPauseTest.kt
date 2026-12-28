// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Intent
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ConnectionLog
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** Which radar the service starts around a pause: what is pinned, paired or
 *  sighted while it is on, and what starts as it ends. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceRadarPauseTest : BikeRadarServiceHarness() {

    @Test
    fun aRadarPairedWhilePausedLinksWhenThePauseEnds() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(RADAR_A, "RearVue8")
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(0, journal.starts("RearVue8"))
        assertFalse(journal.exists() && journal.readText().contains("device paired"))

        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarSightedWhilePausedLinksWhenThePauseEnds() {
        // The scan reports a radar already on only once, and no pin names it.
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("a pause holds the start, got:\n${journal.readText()}", 0, journal.radarStarts())

        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedAgainDuringAPauseLinksWithASparePaired() {
        val prefs = Prefs(app)
        val (controller, journal) = onlyTheSpareGuessedAt()
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        assertTrue(rePairNoticeShown())
        pair(RADAR_A, "RearVue8")
        assertFalse("paired again, though paused", rePairNoticeShown())
        assertEquals("got:\n${journal.readText()}", 2, journal.starts("RearVue8"))
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedAgainDuringAPauseTakesTheLinkFromASpareThatStreamed() {
        // A spare that has streamed keeps its link from a sighting, so the
        // pairing is this radar's only way back.
        val prefs = Prefs(app)
        val (controller, journal) = onlyTheSpareGuessedAt()
        val spare = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter.getRemoteDevice(RADAR_B)
        idleMainUntil { shadowOf(spare).bluetoothGatts.isNotEmpty() }
        val radarThread = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val radarScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + radarThread)
        try {
            FakeRadar(radarScope, now = System::currentTimeMillis).attach(shadowOf(spare).bluetoothGatts.single())
            idleMainUntil { journal.readText().contains("radar V2 stream live") }
            assertTrue("the spare must stream, got:\n${journal.readText()}", journal.readText().contains("radar V2 stream live"))

            prefs.pausedUntilEpochMs = Long.MAX_VALUE
            pair(RADAR_A, "RearVue8")
            prefs.pausedUntilEpochMs = 0L
            idleMainUntil { journal.starts("RearVue8") == 2 }
            idleMainUntil(timeoutMs = 500L) { false }
            val text = journal.readText()
            assertEquals("got:\n$text", 2, journal.starts("RearVue8"))
            assertEquals("got:\n$text", 1, journal.starts("RTL515"))
        } finally {
            controller.destroyAndWait()
            radarScope.cancel()
            radarThread.close()
        }
    }

    @Test
    fun aRadarUnpairedAndPairedAgainDuringAPauseLinksWhenItEnds() {
        // Already on, it is never sighted again, and with a spare paired
        // nothing else says which radar to start.
        val prefs = Prefs(app)
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        unpair(RADAR_A)
        pair(RADAR_A, "RearVue8")
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("a pause holds the start, got:\n${journal.readText()}", 1, journal.radarStarts())

        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RearVue8") == 2 }
        assertEquals("got:\n${journal.readText()}", 2, journal.starts("RearVue8"))
        assertEquals("got:\n${journal.readText()}", 0, journal.starts("RTL515"))

        // The rider's own choice, not a guess, so a spare seen nearby does not
        // take the link.
        readDevice(service, "RTL515", RADAR_B, 3)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.starts("RTL515"))

        // The pairing counts for that pause only.
        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_FORCE_RECONNECT }, 0, 2)
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        idleMainUntil(timeoutMs = 300L) { false }
        prefs.pausedUntilEpochMs = 0L
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 2, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun ofTwoRadarsPairedDuringAPauseTheLastLinksWhenItEnds() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(RADAR_A, "RearVue8")
        pair(RADAR_B, "RTL515")
        // Not a radar, so it takes nothing from the last one.
        pair(CAMERA, "Varia Vue 84509")
        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 300L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun aPinGoesBeforeARadarPairedDuringAPause() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        pair(RADAR_A, "RearVue8")
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 300L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedDuringAPauseAndUnpairedAgainIsNotStarted() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        pair(RADAR_A, "RearVue8")
        unpair(RADAR_A)
        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RTL515") == 1 }
        idleMainUntil(timeoutMs = 300L) { false }
        assertEquals("the one still paired, got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedDuringAPauseLeavesALoopStartedSinceAlone() {
        // Bluetooth coming on replays the cache, paused or not.
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        pair(RADAR_A, "RearVue8")
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(listOf("RTL515" to RADAR_B))
        bluetoothComesOn()
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("the replay must start it, got:\n${journal.readText()}", 1, journal.starts("RTL515"))

        prefs.pausedUntilEpochMs = 0L
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    @Test
    fun aRadarPairedDuringAPauseThatEndsWithBluetoothOffLinksWhenItComesOn() {
        // Off, Android lists nothing paired.
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        pair(RADAR_A, "RearVue8")
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val paired = adapter.bondedDevices.toSet()
        shadowOf(adapter).setBondedDevices(emptySet())
        prefs.pausedUntilEpochMs = 0L
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(0, journal.radarStarts())

        shadowOf(adapter).setBondedDevices(paired)
        bluetoothComesOn()
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RearVue8"))
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroyAndWait()
    }

    private fun bluetoothComesOn() {
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        shadowOf(app.mainLooper).idle()
    }

    /** RearVue8 linked and then unpaired, so the paired RTL515 is started with
     *  no sighting. */
    private fun onlyTheSpareGuessedAt(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, ConnectionLog> {
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        reportBonded(RADAR_B)
        unpair(RADAR_A)
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("the spare must have started, got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        return controller to journal
    }

    @Test
    fun aFrontCameraPairedDuringAPauseLeavesTheRePairNoticeAndIsNotRead() {
        val prefs = Prefs(app)
        val (controller, journal) = onlyTheSpareGuessedAt()
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        pair(CAMERA, "Varia Vue 84509")
        assertTrue("the radar is still unpaired", rePairNoticeShown())
        // A radar link running lets a radar's pairing through a pause, not this.
        assertFalse("got:\n${journal.readText()}", journal.readText().contains("device paired"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinPairedAgainDuringAPauseTakesTheLinkAtOnce() {
        // Unpaired, the pin holds nothing, so the spare is sighted and linked.
        val prefs = Prefs(app)
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_A, "RearVue8"))
        val (controller, service, journal) = twoRadarService(listOf(RADAR_B))
        readDevice(service, "RTL515", RADAR_B, 1)
        idleMainUntil { journal.starts("RTL515") == 1 }
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        idleMainUntil(timeoutMs = 300L) { false }

        pair(RADAR_A, "RearVue8")
        idleMainUntil { journal.starts("RearVue8") == 1 }
        val text = journal.readText()
        assertEquals("got:\n$text", 1, journal.starts("RearVue8"))
        assertTrue("got:\n$text", text.contains("radar link moving to the pinned radar"))
        controller.destroyAndWait()
    }

    @Test
    fun aPinSetWhilePausedStartsWhenThePauseEnds() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (controller, _, journal) = twoRadarService(listOf(RADAR_A, RADAR_B))
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("a pause holds the start, got:\n${journal.readText()}", 0, journal.radarStarts())

        // Resume on the home card and in Settings writes only the pref.
        prefs.pausedUntilEpochMs = 0L
        idleMainUntil { journal.starts("RTL515") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        controller.destroyAndWait()
    }

    @Test
    fun aPauseRunningOutStartsThePin() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.radarStarts())

        // Set once the service is up, so a slow start cannot outlast it.
        val end = System.currentTimeMillis() + 1_500L
        prefs.pausedUntilEpochMs = end
        idleMainUntil(timeoutMs = 20_000L) { journal.starts("RTL515") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        assertTrue("the pause must run out first", System.currentTimeMillis() >= end)
        controller.destroyAndWait()
    }
}
