// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Intent
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/** The eBike reader in the service, and what the service does with its data. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceEBikeTest : BikeRadarServiceHarness() {

    @Test
    fun eBikeDataOffNeverStartsTheReaderEvenWithABondedEBike() {
        // Graceful degradation: a rider who owns a Bosch eBike but switched its
        // data off must not be read from, whichever path asks for a start.
        // Without a bonded eBike in the fixture no reader could start anyway.
        EBikeStateBus.reset()
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val bike = adapter.getRemoteDevice("11:22:33:44:55:66")
        shadowOf(bike).setName("smart system eBike")
        shadowOf(adapter).setBondedDevices(setOf(bike))
        val prefs = Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = false
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        shadowOf(app.mainLooper).idle()
        // Bluetooth coming back, onboarding's action and the bike's pairing all
        // ask for a start.
        for (state in listOf(android.bluetooth.BluetoothAdapter.STATE_OFF, android.bluetooth.BluetoothAdapter.STATE_ON)) {
            app.sendBroadcast(
                Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, state),
            )
            shadowOf(app.mainLooper).idle()
        }
        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_START_EBIKE_READER }, 0, 1)
        pair(bike.address, "smart system eBike")
        assertNull("eBike data is off", service.ebikeStatusReader)
        assertEquals(EBikeStage.NOT_STARTED, EBikeStateBus.stage.value)
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertFalse("nothing was switched off, so nothing to log", journal.contains("ebike data switched off"))

        // The same fixture with the data on does start one.
        prefs.eBikeDataEnabled = true
        idleMainUntil { service.ebikeStatusReader != null }
        assertTrue("the bonded eBike must be found", service.ebikeStatusReader != null)
        controller.destroyAndWait()
    }

    @Test
    fun eBikeDataEnabledIsCleanWithoutABondedEBike() {
        // Flag-on companion. No Bosch eBike is bonded in Robolectric's shadow
        // adapter, so the start attempt must record why it did not start, and
        // no frame arrives - a regression ships as a crash on radar-only riders
        // who toggle the feature on without an eBike. The stage also shows a
        // service started with the data on attempts the start at all.
        EBikeStateBus.reset()
        Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        idleMainUntil { EBikeStateBus.stage.value != EBikeStage.NOT_STARTED }
        assertEquals(EBikeStage.NO_BONDED_BIKE, EBikeStateBus.stage.value)
        assertEquals(0L, EBikeStateBus.lastUpdatedElapsedMs.value)
        controller.destroyAndWait()
    }

    @Test
    fun switchingEBikeDataOffStopsARunningReader() {
        // Settings and onboarding's "back" and "I don't have one" write only the
        // pref. A reader left running keeps feeding the no-radar warning for a
        // rider whose switch for it is hidden.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val prefs = Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        shadowOf(app.mainLooper).idle()
        // Robolectric has no bonded eBike, so stand in for one that started.
        val readerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        service.ebikeStatusReader = EBikeStatusReader(app, readerScope, "AA:BB:CC:DD:EE:FF", onSnapshot = {})
        EBikeStateBus.setStage(EBikeStage.WAITING)

        // A reading from before: Bluetooth going off keeps it, the switch does
        // not. Left behind, the forgot-to-lock reminder and the unlocked
        // banner would keep acting on it with no age limit.
        service.ebikeSnapshotCoordinator.onSnapshot(LiveDataSnapshot(systemLocked = false))
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_OFF),
        )
        shadowOf(app.mainLooper).idle()
        assertNull("the broadcast must have reached the adapter-off path", service.ebikeStatusReader)
        assertEquals(false, service.ebikeSnapshotCoordinator.lastSnapshotAnyAge()?.systemLocked)
        service.ebikeStatusReader = EBikeStatusReader(app, readerScope, "AA:BB:CC:DD:EE:FF", onSnapshot = {})

        prefs.eBikeDataEnabled = false
        idleMainUntil { service.ebikeStatusReader == null }
        assertNull("switching eBike data off must stop the reader", service.ebikeStatusReader)
        assertEquals(EBikeStage.NOT_STARTED, EBikeStateBus.stage.value)
        idleMainUntil { service.ebikeSnapshotCoordinator.lastSnapshotAnyAge() == null }
        assertNull("and drop the last reading", service.ebikeSnapshotCoordinator.lastSnapshotAnyAge())
        assertFalse(service.ebikeSnapshotCoordinator.hasEverSeenSnapshot())
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue("the switch-off must reach the journal, got:\n$journal", journal.contains("ebike data switched off"))
        readerScope.cancel()
        controller.destroyAndWait()
    }

    @Test
    fun switchingOffAReaderThatNeverSentAFrameIsJournalledToo() {
        // The other half of the journal line's condition: a running reader is
        // worth a line even with no reading to forget.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val prefs = Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        shadowOf(app.mainLooper).idle()
        val readerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        // No GATT, so the loop only backs off: running, and nothing to send.
        val reader = EBikeStatusReader(app, readerScope, "AA:BB:CC:DD:EE:FF", onSnapshot = {}, openGatt = { _, _, _, _, _ -> null })
        service.ebikeStatusReader = reader
        reader.start()

        prefs.eBikeDataEnabled = false
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME)
        idleMainUntil { journal.readText().contains("ebike data switched off") }
        assertFalse(service.ebikeSnapshotCoordinator.hasEverSeenSnapshot())
        assertTrue("the switch-off must reach the journal, got:\n${journal.readText()}", journal.readText().contains("ebike data switched off"))
        readerScope.cancel()
        controller.destroyAndWait()
    }

    @Test
    fun aFrameStillBeingHandledWhenTheSwitchGoesOffIsForgottenToo() {
        // The reader hands over frames it had received before its cancel. One
        // that finishes after the switch-off would put the reading back.
        lateFrameAcrossAStop(duringTheWait = { _, _ -> }) { service ->
            idleMainUntil { service.ebikeSnapshotCoordinator.lastSnapshotAnyAge() == null }
            assertNull("the late frame must not survive the switch", service.ebikeSnapshotCoordinator.lastSnapshotAnyAge())
            assertFalse(service.ebikeSnapshotCoordinator.hasEverSeenSnapshot())
            assertEquals("nor on the status bus", EBikeStage.NOT_STARTED, EBikeStateBus.stage.value)
            assertEquals(0L, EBikeStateBus.lastUpdatedElapsedMs.value)
        }
    }

    @Test
    fun aReaderStartedWhileTheSwitchOffWaitsKeepsItsStatus() {
        // Onboarding's back then "I have one" can start a reader while the
        // switch-off is still waiting for the old one: clearing then would
        // wipe the new reader's status.
        var started: EBikeStatusReader? = null
        lateFrameAcrossAStop(duringTheWait = { service, scope ->
            started = EBikeStatusReader(app, scope, "AA:BB:CC:DD:EE:FF", onSnapshot = {})
            service.ebikeStatusReader = started
            EBikeStateBus.setStage(EBikeStage.WAITING)
        }) { service ->
            // Long enough for the switch-off to finish its wait.
            idleMainUntil(timeoutMs = 1_000L) { false }
            assertTrue("the new reader was dropped", service.ebikeStatusReader === started)
            // The old reader's late frame is the last thing on the bus, and the
            // coordinator keeps it; neither is cleared under the new reader.
            assertEquals(EBikeStage.RECEIVING, EBikeStateBus.stage.value)
            assertTrue("the reading was forgotten", service.ebikeSnapshotCoordinator.lastSnapshotAnyAge() != null)
        }
    }

    /** The service started with eBike data on and [bikes] paired as eBikes,
     *  with a frame from the first one's reader already taken. */
    private fun serviceReadingAnEBike(vararg bikes: String): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService> {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(bikes.map { mac -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName("smart system eBike") } }.toSet())
        EBikeStateBus.reset()
        Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        idleMainUntil { service.ebikeStatusReader != null }
        assertEquals(bikes.first(), service.ebikeStatusReader?.mac)
        service.onEBikeFrame(LiveDataSnapshot(systemLocked = true, batterySoc = 64, odometerM = 1_000L))
        return controller to service
    }

    private fun assertTheOldBikeIsForgotten(service: BikeRadarService) {
        assertNull("the old bike's reading", service.ebikeSnapshotCoordinator.lastSnapshotAnyAge())
        assertFalse(service.ebikeSnapshotCoordinator.hasEverSeenSnapshot())
        assertEquals("nor on the status bus", 0L, EBikeStateBus.lastUpdatedElapsedMs.value)
    }

    @Test
    fun unpairingTheEBikeBeingReadStopsItsReaderAndTheReplacementIsRead() {
        val (controller, service) = serviceReadingAnEBike(BIKE_A)

        unpair(BIKE_A)
        idleMainUntil { EBikeStateBus.stage.value == EBikeStage.NO_BONDED_BIKE }
        assertNull("still reading an unpaired bike", service.ebikeStatusReader)
        assertEquals(EBikeStage.NO_BONDED_BIKE, EBikeStateBus.stage.value)
        assertTheOldBikeIsForgotten(service)
        // The Home Assistant entities are the rider's eBike, not this one.
        assertFalse("the lock entity was retired", Prefs(app).ebikeLockRetirePending)
        assertEquals(true, Prefs(app).ebikeLockHeard?.locked)

        pair(BIKE_B, "smart system eBike")
        idleMainUntil { service.ebikeStatusReader != null }
        assertEquals(BIKE_B, service.ebikeStatusReader?.mac)
        controller.destroyAndWait()
    }

    @Test
    fun aSecondEBikeIsReadOnlyOnceTheFirstIsUnpaired() {
        val (controller, service) = serviceReadingAnEBike(BIKE_A)
        val first = service.ebikeStatusReader

        pair(BIKE_B, "smart system eBike")
        idleMainUntil(timeoutMs = 500L) { false }
        assertTrue("the first bike is still paired", service.ebikeStatusReader === first)
        assertEquals(64, service.ebikeSnapshotCoordinator.lastSnapshotAnyAge()?.batterySoc)

        unpair(BIKE_A)
        idleMainUntil { service.ebikeStatusReader?.mac == BIKE_B }
        assertEquals(BIKE_B, service.ebikeStatusReader?.mac)
        assertEquals(EBikeStage.WAITING, EBikeStateBus.stage.value)
        assertTheOldBikeIsForgotten(service)
        controller.destroyAndWait()
    }

    @Test
    fun anEBikePairedAfterTheReadOneLeftThePairedListReplacesIt() {
        // The list changes here with no broadcast for the old bike.
        val (controller, service) = serviceReadingAnEBike(BIKE_A)
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())

        pair(BIKE_B, "smart system eBike")
        idleMainUntil { service.ebikeStatusReader?.mac == BIKE_B }
        assertEquals(BIKE_B, service.ebikeStatusReader?.mac)
        assertTheOldBikeIsForgotten(service)
        controller.destroyAndWait()
    }

    @Test
    fun theEBikeReaderStaysThroughPairingEventsThatLeaveItsBikeThere() {
        val (controller, service) = serviceReadingAnEBike(BIKE_A)
        val first = service.ebikeStatusReader
        fun assertUnchanged(after: String) {
            idleMainUntil(timeoutMs = 300L) { false }
            assertTrue("the reader changed after $after", service.ebikeStatusReader === first)
            assertEquals("after $after", 64, service.ebikeSnapshotCoordinator.lastSnapshotAnyAge()?.batterySoc)
        }

        pair(BIKE_A, "smart system eBike")
        assertUnchanged("the same bike paired again")
        unpair("AA:BB:CC:DD:EE:44")
        assertUnchanged("another device unpaired")
        // Announced late, when the bike is paired again already.
        val paired = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter.getRemoteDevice(BIKE_A)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, paired)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        shadowOf(app.mainLooper).idle()
        assertUnchanged("an unpairing of a bike still listed")
        // Bluetooth off and a refused read both list nothing.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(BIKE_B).also { shadowOf(it).setName("smart system eBike") })
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        shadowOf(app.mainLooper).idle()
        assertUnchanged("a pairing with nothing readably paired")
        controller.destroyAndWait()
    }

    @Test
    fun aReplacementPairedWhileTheOldReaderStopsIsReadAfterItsLastFrame() {
        // Started at once, it would take the old bike's last frame and the
        // forget would be skipped.
        lateFrameAcrossAStop(
            stop = { unpair("AA:BB:CC:DD:EE:FF") },
            duringTheWait = { service, _ ->
                pair(BIKE_B, "smart system eBike")
                idleMainUntil(timeoutMs = 300L) { false }
                assertNull("started before the old reader finished", service.ebikeStatusReader)
            },
        ) { service ->
            idleMainUntil { service.ebikeStatusReader != null }
            assertEquals(BIKE_B, service.ebikeStatusReader?.mac)
            assertTheOldBikeIsForgotten(service)
        }
    }

    @Test
    fun aSwitchOffWhileAnUnpairedBikesReaderStopsStillDropsItsLock() {
        // Retired at once, the old reader's last frame would store the lock
        // again.
        lateFrameAcrossAStop(
            stop = { unpair("AA:BB:CC:DD:EE:FF") },
            frame = LOCKED_FRAME,
            duringTheWait = { _, _ ->
                Prefs(app).eBikeDataEnabled = false
                idleMainUntil(timeoutMs = 300L) { false }
            },
        ) {
            idleMainUntil(timeoutMs = 1_000L) { Prefs(app).ebikeLockHeard == null }
            assertNull("the old bike's lock outlived the switch-off", Prefs(app).ebikeLockHeard)
        }
    }

    /** A real reader holding one [frame] inside its handler while [stop] stops
     *  it; [duringTheWait] runs before the frame is let go. */
    private fun lateFrameAcrossAStop(
        stop: () -> Unit = { Prefs(app).eBikeDataEnabled = false },
        frame: String = "300480880848",
        duringTheWait: (BikeRadarService, kotlinx.coroutines.CoroutineScope) -> Unit,
        afterRelease: (BikeRadarService) -> Unit,
    ) {
        Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        shadowOf(app.mainLooper).idle()

        val inHandler = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val handled = java.util.concurrent.CountDownLatch(1)
        val releasedInTime = java.util.concurrent.atomic.AtomicBoolean(false)
        val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
        // Set on the reader's thread, read on this one.
        val cbRef = java.util.concurrent.atomic.AtomicReference<android.bluetooth.BluetoothGattCallback?>()
        val gattRef = java.util.concurrent.atomic.AtomicReference<android.bluetooth.BluetoothGatt?>()
        val status = android.bluetooth.BluetoothGattCharacteristic(
            Uuids.CHAR_EBIKE_STATUS,
            android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            android.bluetooth.BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply { addDescriptor(android.bluetooth.BluetoothGattDescriptor(Uuids.CCCD, android.bluetooth.BluetoothGattDescriptor.PERMISSION_WRITE)) }
        val readerScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
        val reader = EBikeStatusReader(
            context = app,
            scope = readerScope,
            mac = "AA:BB:CC:DD:EE:FF",
            // The service's own handler, held until the switch-off is waiting.
            onSnapshot = { snap ->
                inHandler.countDown()
                releasedInTime.set(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                service.onEBikeFrame(snap)
                handled.countDown()
            },
            log = { logs += it },
            openGatt = { ctx, dev, _, c, _ ->
                @Suppress("DEPRECATION")
                dev.connectGatt(ctx, false, c).also { g ->
                    val svc = android.bluetooth.BluetoothGattService(Uuids.SVC_EBIKE_STATUS, android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY)
                    svc.addCharacteristic(status)
                    shadowOf(g).addDiscoverableService(svc)
                    gattRef.set(g)
                    cbRef.set(c)
                }
            },
        )
        service.ebikeStatusReader = reader
        reader.start()
        idleMainUntil { cbRef.get() != null }
        val cb = requireNotNull(cbRef.get())
        val gatt = requireNotNull(gattRef.get())
        cb.onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        // The reader appends on its own thread, and iterating a synchronized
        // list needs its lock or the iteration throws.
        fun subscribed() = synchronized(logs) { logs.any { "subscribed" in it } }
        idleMainUntil {
            cb.onDescriptorWrite(gatt, status.getDescriptor(Uuids.CCCD), 0)
            subscribed()
        }
        assertTrue("the reader must reach streaming; log=$logs", subscribed())

        // Battery 72 % by default: the reader is now inside its handler with
        // this frame.
        cb.onCharacteristicChanged(gatt, status, frame.hexToBytes())
        assertTrue(inHandler.await(5, java.util.concurrent.TimeUnit.SECONDS))
        stop()
        idleMainUntil { service.ebikeStatusReader == null }
        // Otherwise a stop that never arrived fails below as a late frame.
        assertNull("the stop never reached the service", service.ebikeStatusReader)
        duringTheWait(service, readerScope)
        release.countDown()
        // Until the frame has landed, "no reading" proves nothing.
        assertTrue("the late frame was never handled", handled.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("the frame went through before the stop", releasedInTime.get())

        afterRelease(service)
        readerScope.cancel()
        controller.destroyAndWait()
    }

    @Test
    fun switchingEBikeDataOnStartsTheReaderWithoutARestart() {
        // The Settings switch writes only the pref, and its toast says the data
        // is on. Without a bonded eBike the start attempt can only record why it
        // did not start, which is what shows it ran.
        EBikeStateBus.reset()
        val prefs = Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = false
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        shadowOf(app.mainLooper).idle()
        assertEquals(EBikeStage.NOT_STARTED, EBikeStateBus.stage.value)

        prefs.eBikeDataEnabled = true
        idleMainUntil { EBikeStateBus.stage.value != EBikeStage.NOT_STARTED }
        assertEquals(EBikeStage.NO_BONDED_BIKE, EBikeStateBus.stage.value)
        controller.destroyAndWait()
    }

    @Test
    fun anEBikePairedWhileTheServiceRunsStartsItsReader() {
        // The reader looks for the eBike in the paired list only when it
        // starts, so pairing the bike has to start it.
        EBikeStateBus.reset()
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
        }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        idleMainUntil { EBikeStateBus.stage.value != EBikeStage.NOT_STARTED }
        assertEquals(EBikeStage.NO_BONDED_BIKE, EBikeStateBus.stage.value)

        // Any other device paired asks nothing of the reader.
        pair("AA:BB:CC:DD:EE:44", "Pixel Buds")
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME)
        assertEquals("got:\n${journal.readText()}", 1, journal.readLines().count { it.endsWith("ebike reader not started: NO_BONDED_BIKE") })

        // A pause holds the alerts, not the eBike data.
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        pair("11:22:33:44:55:66", "smart system eBike")
        assertTrue("the paired eBike must be read", service.ebikeStatusReader != null)
        assertEquals(EBikeStage.WAITING, EBikeStateBus.stage.value)
        controller.destroyAndWait()
    }

    @Test
    fun theEBikeSnapshotIsStampedOnTheClockTheRadarLinkReadsItBy() {
        // The alert path ages the snapshot on the coordinator's own clock, but
        // RadarLinkCoordinator compares snapshotAtMs() against its own
        // elapsedRealtime for walk-away arming and the drop cue. Stamped on any
        // other clock, an unlocked reading would have its age misread there.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val coord = controller.get().ebikeSnapshotCoordinator
        // Deep sleep moves elapsedRealtime and not uptimeMillis, which is what
        // tells the two apart; a plain advance moves both.
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(10))
        val at = android.os.SystemClock.elapsedRealtime()
        coord.onSnapshot(LiveDataSnapshot(bikeNotDriving = true))
        assertEquals(at, coord.snapshotAtMs())
        controller.destroyAndWait()
    }

    @Test
    fun walkAwayArmingStillSeesAnEBikeSnapshotTooOldForTheAlertPath() {
        // The radar-link coordinator applies its own 30 s window, so it must
        // get the snapshot however old. Handed the alert path's 3 s one
        // instead, a bike unlocked 10 s ago would read as absent and the
        // walk-away alarm would arm on a rider still at the bike.
        fun armedAfter(ageSec: Long): Boolean {
            val controller = Robolectric.buildService(BikeRadarService::class.java)
            controller.create()
            val service = controller.get()
            service.ebikeSnapshotCoordinator.onSnapshot(LiveDataSnapshot(systemLocked = false))
            ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(ageSec))
            service.radarLinkCoordinator.markDisconnected()
            val armed = service.radarLinkCoordinator.radarLinkState.value.walkAwayArmed
            controller.destroyAndWait()
            return armed
        }
        assertFalse("a 10 s old unlocked reading must still hold arming off", armedAfter(10))
        assertTrue("a 40 s old one is past the arming window, so it arms", armedAfter(40))
    }

    @Test
    fun anOvernightBikeLockStillReachesTheStateTheHomeScreenReads() {
        // The home screen's parked question rests on the coordinator getting
        // the snapshot however old: the bike drops its link as it sleeps, so a
        // lock reading is hours old by the time it matters. A supplier capped
        // at any window brings the question back after every ride.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        service.ebikeSnapshotCoordinator.onSnapshot(LiveDataSnapshot(systemLocked = true))
        ShadowSystemClock.simulateDeepSleep(Duration.ofHours(8))
        service.radarLinkCoordinator.evaluateRadarDrop(android.os.SystemClock.elapsedRealtime())
        assertTrue(service.radarLinkCoordinator.radarLinkState.value.bikeLocked)
        controller.destroyAndWait()
    }

    @Test
    fun aNewRideForgetsTheLockInTheServicesOwnSnapshot() {
        // The coordinator-side test asserts a test double, so without this the
        // production lambda could be empty and the last ride's lock would
        // still veto this ride's drop cue.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        Prefs(app).radarLongOfflineThresholdMinutes = 5
        service.ebikeSnapshotCoordinator.onSnapshot(LiveDataSnapshot(systemLocked = true, batterySoc = 64))
        // Still being sent as the first radar comes up: live, so kept.
        service.radarLinkCoordinator.markConnected()
        assertEquals(true, service.ebikeSnapshotCoordinator.lastSnapshotAnyAge()?.systemLocked)
        // A ride long enough to count, so the reconnect below is a new ride
        // rather than the session's first connect.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        service.radarLinkCoordinator.markDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
        service.radarLinkCoordinator.markConnected()
        val kept = service.ebikeSnapshotCoordinator.lastSnapshotAnyAge()
        assertNull(kept?.systemLocked)
        assertEquals(64, kept?.batterySoc)
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue("the dropped lock must reach the always-on journal, got:\n$journal", journal.contains("ebike lock reading dropped"))
        controller.destroyAndWait()
    }

    @Test
    fun aNewRideKeepsAStaleUnlockedReading() {
        // Only a lock is forgotten: the forgot-to-lock reminder needs the last
        // unlocked reading, however old.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        Prefs(app).radarLongOfflineThresholdMinutes = 5
        service.ebikeSnapshotCoordinator.onSnapshot(LiveDataSnapshot(systemLocked = false))
        service.radarLinkCoordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
        service.radarLinkCoordinator.markDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
        service.radarLinkCoordinator.markConnected()
        assertEquals(false, service.ebikeSnapshotCoordinator.lastSnapshotAnyAge()?.systemLocked)
        controller.destroyAndWait()
    }

    private companion object {
        const val BIKE_A = "11:22:33:44:55:66"
        const val BIKE_B = "11:22:33:44:55:77"

        /** An eBike status frame carrying "locked" and nothing else. */
        const val LOCKED_FRAME = "3004808e0802"
    }
}
