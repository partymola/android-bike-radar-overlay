// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarOverlayGate
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/**
 * Smoke tests for [BikeRadarService] lifecycle entrypoints under
 * Robolectric. Exercises the synchronous portion of onCreate
 * (notification channel, startForeground, Prefs / HaCredentials init,
 * capture-log prune, BroadcastReceiver registration, coroutine launches)
 * and the action dispatch in onStartCommand.
 *
 * What this does NOT cover: registerEventScan bails out early in Robolectric
 * because the shadow BluetoothLeScanner is null, and a radar link the pin
 * tests start is real but no device answers it, so they see links start and
 * stop, never a handshake; one test attaches a [FakeRadar] to get a stream.
 * Live boot is the only place those paths run further.
 */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceSmokeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    @After
    fun restoreCryptorFactory() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        // A test that fails before destroy() would otherwise leave the static
        // pointing at a dead coordinator for later classes.
        BikeRadarService.radarLinkStateForUi = null
    }

    @Test
    fun onCreatePublishesTheLinkStateAndDestroyRetractsIt() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        // The Settings radar screen derives "Connecting" vs "Not in range"
        // from this static; unset, every not-yet-streaming radar reads as
        // out of range, which is the lie this exists to remove.
        val flow = BikeRadarService.radarLinkStateForUi
        assertTrue("service must publish its link state for the UI", flow != null)
        assertTrue("initial state is disconnected", flow!!.value.radarGattActive.not())
        // Identity, not shape: a detached flow would satisfy both checks above
        // while the card never leaves "Not in range" on a real ride.
        assertTrue(
            "the published flow must be the coordinator's own",
            flow === controller.get().radarLinkCoordinator.radarLinkState,
        )
        controller.destroy()
        assertTrue(
            "a stopped service must retract the flow, or the screen reads a dead one",
            BikeRadarService.radarLinkStateForUi == null,
        )
    }

    @Test
    fun withoutNotificationsTheServiceStillRunsAndSaysSoInTheJournal() {
        // The service runs with Nearby devices alone, so everything onCreate
        // builds must come up without the grant. Not reachable here: Android
        // itself allowing startForeground without it on API 33+, and
        // Robolectric posting notifications regardless.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        val journalDir = File(root, LinkEventJournal.JOURNAL_DIR)
        journalDir.deleteRecursively()
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue("the alert sounds must be built", service.alertBeeper != null)
        assertTrue("the radar link must be up for the UI", BikeRadarService.radarLinkStateForUi != null)
        controller.destroy()
        val journal = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("the journal must say the grant is missing, got:\n$journal", journal.contains("notifications=off"))

        journalDir.deleteRecursively()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        Robolectric.buildService(BikeRadarService::class.java).create().destroy()
        val granted = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("and when it is there, got:\n$granted", granted.contains("notifications=on"))

        // Granted but blocked in system settings, the only refusal below
        // Android 13: the alarm's buttons are gone just the same.
        journalDir.deleteRecursively()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        Robolectric.buildService(BikeRadarService::class.java).create().destroy()
        val blocked = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("a block must read as off, got:\n$blocked", blocked.contains("notifications=off"))
    }

    @Test
    fun aServiceStartedWithoutNearbyDevicesStopsBeforeTouchingTheRadar() {
        // Android restarts a sticky service after the grant is revoked, and that
        // start skips ServiceAutoStart's check. startForeground, and the cached
        // radar's connectGatt after it, throw without the grant.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        val journalDir = File(root, LinkEventJournal.JOURNAL_DIR)
        val journal = File(journalDir, LinkEventJournal.FILE_NAME)
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(listOf("RearVue8" to RADAR_A))

        // With the grant, the cache does reach the link.
        journalDir.deleteRecursively()
        val granted = Robolectric.buildService(BikeRadarService::class.java).create()
        idleMainUntil { journal.exists() && journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))
        granted.destroy()

        journalDir.deleteRecursively()
        // The Settings switch takes both, and startForeground throws then; a
        // process killed mid-alarm leaves the alarm volume to repair.
        shadowOf(app).denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        Prefs(app).walkAwaySavedAlarmVolume = 2
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertNull("startForeground ran", shadowOf(service).lastForegroundNotification)
        assertNull("a stopped service must not read as running", BikeRadarService.radarLinkStateForUi)
        assertEquals(2, audio.getStreamVolume(AudioManager.STREAM_ALARM))
        assertNull(Prefs(app).walkAwaySavedAlarmVolume)
        // The sticky restart's null-intent start, then a sighting, reach what
        // onCreate skipped.
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        readDevice(service, "RearVue8", RADAR_A, 2)
        idleMainUntil(timeoutMs = 500L) { false }
        assertTrue("the service must stop itself", shadowOf(service).isStoppedBySelf)
        val text = journal.readText()
        assertEquals("got:\n$text", 0, journal.starts("RearVue8"))
        assertTrue("got:\n$text", text.contains("service start abandoned: Nearby devices not granted"))
        controller.destroy()

        // One permission left is not enough either: with only Connect gone,
        // startForeground passes and the radar connection throws.
        for (left in listOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)) {
            shadowOf(app).grantPermissions(left)
            journalDir.deleteRecursively()
            val one = Robolectric.buildService(BikeRadarService::class.java).create()
            idleMainUntil(timeoutMs = 500L) { false }
            assertNull("started with only $left granted", shadowOf(one.get()).lastForegroundNotification)
            assertTrue("with only $left granted", shadowOf(one.get()).isStoppedBySelf)
            assertEquals("with only $left granted", 0, journal.starts("RearVue8"))
            one.destroy()
            shadowOf(app).denyPermissions(left)
        }
    }

    @Test
    fun aWalkAwayAlarmStartedAfterTheServiceStopsDoesNothing() {
        // The tick that fires the alarm runs off the main thread and can reach
        // start() after onDestroy. Audio focus is requested before the tone is
        // built, so a start that ran would leave a request here.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val audio = shadowOf(service.getSystemService(AudioManager::class.java))
        controller.destroy()
        service.walkAwayAlarm.start()
        assertNull("the alarm started after the service stopped", audio.lastAudioFocusRequest)
    }

    @Test
    fun onCreateRegistersNotificationChannel() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        // The FGS notification needs a channel on Android 8+ or it is
        // silently dropped. A regression that breaks channel creation
        // ships as "service runs but invisible".
        val nm = app.getSystemService(Application.NOTIFICATION_SERVICE) as NotificationManager
        assertTrue(
            "expected at least one notification channel registered, got ${nm.notificationChannels}",
            nm.notificationChannels.isNotEmpty(),
        )
        controller.destroy()
    }

    @Test
    fun onStartCommandHandlesNullIntent() {
        // After process restart with START_STICKY the framework redelivers
        // a null intent. The service must tolerate that path without
        // throwing.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        controller.startCommand(0, 1)
        controller.destroy()
    }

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
        controller.destroy()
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
        controller.destroy()
    }

    private fun idleMainUntil(timeoutMs: Long = 5_000L, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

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
        controller.destroy()
        return delay
    }

    /** Two radars bonded, or only [bonded] of them; returns the service and
     *  the journal file, cleared. [NAMELESS] is a device with no readable
     *  name. */
    private fun twoRadarService(bonded: List<String>): Triple<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService, File> {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val devices = mapOf(RADAR_A to "RearVue8", RADAR_B to "RTL515").mapValues { (mac, name) ->
            adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) }
        } + (NAMELESS to adapter.getRemoteDevice(NAMELESS))
        shadowOf(adapter).setBondedDevices(bonded.map { devices.getValue(it) }.toSet())
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        return Triple(controller, controller.get(), File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME))
    }

    private fun readDevice(service: BikeRadarService, name: String, mac: String, id: Int) = service.onStartCommand(
        Intent().apply {
            action = BikeRadarService.ACTION_READ_DEVICE
            putExtra(BikeRadarService.EXTRA_NAME, name)
            putExtra(BikeRadarService.EXTRA_MAC, mac)
        },
        0,
        id,
    )

    private fun File.starts(name: String) = if (exists()) readLines().count { it.endsWith("radar link start $name") } else 0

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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    /** [mac] newly paired under [name], or with no readable name, as Android's
     *  Bluetooth app announces it. */
    private fun pair(mac: String, name: String?) {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val device = adapter.getRemoteDevice(mac).also { if (name != null) shadowOf(it).setName(name) }
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(adapter.bondedDevices + device)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        shadowOf(app.mainLooper).idle()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    @Test
    fun aRadarPairedWhileNoLinkRunsStartsOnItsPairing() {
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(RADAR_A, "RearVue8")
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))
        // A scan sighting writes the same start line, so the pairing says so.
        assertTrue(journal.readText().contains("device paired; treated as a sighting RearVue8"))
        controller.destroy()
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
        controller.destroy()
    }

    @Test
    fun aPinnedRadarTheNameMatchDoesNotKnowStartsWhenItIsPaired() {
        // The "my radar isn't listed" pin: only the pin lets it through.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = twoRadarService(emptyList())
        pair(UNLISTED, "Tail unit")
        idleMainUntil { journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("Tail unit"))
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    private fun rePairNoticeShown(): Boolean {
        val nm = app.getSystemService(NotificationManager::class.java)
        return shadowOf(nm).allNotifications.any {
            it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == "Radar pairing was removed. Re-pair in Bluetooth settings to resume."
        }
    }

    /** [mac]'s pairing removed, as Android's Bluetooth app announces it. */
    private fun unpair(mac: String) {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val device = adapter.getRemoteDevice(mac)
        shadowOf(adapter).setBondedDevices(adapter.bondedDevices.filter { it.address != mac }.toSet())
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        shadowOf(app.mainLooper).idle()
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
        controller.destroy()
    }

    /** The adapter's own answer for [mac], which lifts the bond-lost gate; the
     *  shadow keeps it apart from the paired list. */
    private fun reportBonded(mac: String) {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter.getRemoteDevice(mac)).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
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
        controller.destroy()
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
            controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
    private fun onlyTheSpareGuessedAt(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, File> {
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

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
        controller.destroy()
    }

    @Test
    fun aServiceStartedWithAPairedRadarTheCacheLacksStartsIt() = oneStartBesideACachedCamera(emptyList())

    @Test
    fun aServiceStartedWithAnUnpinnedRadarPairedAndCachedStartsOneLink() = oneStartBesideACachedCamera(listOf("RTL515" to RADAR_B))

    @Test
    fun aLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn() {
        // On a phone its attempts fail against the dead radio and it can be
        // asleep in its backoff by now; here it waits on its first connection,
        // and the restart is the same.
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        val (controller, _, journal) = serviceWithPairedAndCached(emptyMap(), listOf("RearVue8" to RADAR_A))
        idleMainUntil { journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RearVue8"))
        idleMainUntil(timeoutMs = 300L) { false }
        val radar = adapter.getRemoteDevice(RADAR_A).also { shadowOf(it).setName("RearVue8") }
        val opened = shadowOf(radar).bluetoothGatts.size

        shadowOf(adapter).setBondedDevices(setOf(radar))
        shadowOf(adapter).setEnabled(true)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        idleMainUntil { shadowOf(radar).bluetoothGatts.size > opened }
        idleMainUntil(timeoutMs = 300L) { false }
        assertEquals("got:\n${journal.readText()}", 2, journal.starts("RearVue8"))
        val gatts = shadowOf(radar).bluetoothGatts
        assertEquals("one new connection", opened + 1, gatts.size)
        assertEquals("and only it is open", listOf(gatts.last()), gatts.filterNot { shadowOf(it).isClosed })
        controller.destroy()
    }

    @Test
    fun aFrontCameraPairedIsNotTakenForTheRadar() {
        // Its name passes the gate a scan wake applies, so only the sighting's
        // own radar match keeps it off the radar link.
        val (controller, _, journal) = twoRadarService(emptyList())
        pair("AA:BB:CC:DD:EE:44", "Varia Vue 84509")
        assertTrue(journal.readText().contains("device paired; treated as a sighting Varia Vue #####"))
        assertEquals(0, journal.starts("Varia Vue #####"))
        controller.destroy()
    }

    @Test
    fun aDevicePairedThatIsNotARadarIsLeftAlone() {
        // "Rear" alone is neither a radar name nor a name a scan wake accepts.
        val (controller, service, journal) = twoRadarService(emptyList())
        pair("AA:BB:CC:DD:EE:44", "Rear light")
        readDevice(service, "Rear light", "AA:BB:CC:DD:EE:44", 1)
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals(0, journal.starts("Rear light"))
        controller.destroy()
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
        controller.destroy()
    }

    private fun File.radarStarts() = if (exists()) readLines().count { it.contains("radar link start ") } else 0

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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    @Test
    fun aPauseRunningOutStartsThePin() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = System.currentTimeMillis() + 3_000L }
        RadarSelection.pin(prefs, RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        val (controller, _, journal) = twoRadarService(listOf(RADAR_B))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.radarStarts())

        idleMainUntil(timeoutMs = 8_000L) { journal.starts("RTL515") == 1 }
        assertEquals("got:\n${journal.readText()}", 1, journal.starts("RTL515"))
        controller.destroy()
    }

    @Test
    fun aPinSetWithNothingReadablyPairedStartsNothing() {
        // Bluetooth off and a refused read both list nothing.
        val (controller, _, journal) = twoRadarService(emptyList())
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "RTL515"))
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 0, journal.radarStarts())
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    @Test
    fun aServiceStartedWithAPairedPinTheCacheNeverHeldStartsIt() {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, "Tail unit"))
        val (controller, _, journal) = serviceWithPairedAndCached(mapOf(UNLISTED to "Tail unit"), emptyList())
        idleMainUntil { journal.exists() && journal.starts("Tail unit") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("Tail unit"))
        controller.destroy()
    }

    @Test
    fun aServiceStartedWithThePinPairedAndCachedStartsOneLink() {
        // The cache replay and the pin both ask for it.
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(RADAR_B, "Tail Unit 9"))
        val (controller, _, journal) = serviceWithPairedAndCached(mapOf(RADAR_B to "Tail Unit 9"), listOf("Tail Unit 9" to RADAR_B))
        idleMainUntil { journal.starts("Tail Unit 9") == 1 }
        idleMainUntil(timeoutMs = 500L) { false }
        assertEquals("got:\n${journal.readText()}", 1, journal.radarStarts())
        controller.destroy()
    }

    /** [bonded] paired, by address and name, and the service started with the
     *  known-device cache holding [cached]; returns it and its journal, cleared. */
    private fun serviceWithPairedAndCached(bonded: Map<String, String>, cached: List<Pair<String, String>>): Triple<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService, File> {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(bonded.map { (mac, name) -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) } }.toSet())
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(cached)
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        return Triple(controller, controller.get(), File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME))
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    // ── no one-shot battery read beside the radar link ──────────────────────

    /** [name] pinned and paired at [UNLISTED], with its link started. */
    private fun pinnedAndLinked(name: String): Triple<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService, File> {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(UNLISTED, name))
        val started = serviceWithPairedAndCached(mapOf(UNLISTED to name), emptyList())
        idleMainUntil { started.third.starts(name) == 1 }
        assertEquals(1, started.third.starts(name))
        return started
    }

    /** A one-shot read caches the device before it connects, so an entry
     *  means a second GATT client was opened on it. */
    private fun assertNoReadOf(mac: String, journal: File) {
        idleMainUntil(timeoutMs = 500L) { knownDevices().any { it.second == mac } }
        assertEquals("got:\n${journal.readText()}", emptyList<Pair<String, String>>(), knownDevices())
    }

    private fun noReadBesideThePinnedLink(name: String) {
        val (controller, service, journal) = pinnedAndLinked(name)
        readDevice(service, name, UNLISTED, 1)
        assertNoReadOf(UNLISTED, journal)
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    /** The readable list lacks [pin], so name-match links the paired radar. */
    private fun noReadOfAPinTheLinkDoesNotHold(pin: String) {
        RadarSelection.pin(Prefs(app), RadarSelection.BondedRadar(pin, "Tail unit"))
        val (controller, service, journal) = serviceWithPairedAndCached(mapOf(RADAR_B to "RTL515"), emptyList())
        readDevice(service, "RTL515", RADAR_B, 1)
        idleMainUntil { journal.starts("RTL515") == 1 }
        readDevice(service, "Tail unit", UNLISTED, 2)
        assertNoReadOf(UNLISTED, journal)
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    @Test
    fun aVolumeChangeMidRideReachesTheLiveBeeper() {
        // No radar here, so this is the disconnected case the drop cue plays
        // in. The collector runs on the service's IO scope, so poll with a
        // deadline.
        val prefs = Prefs(app).apply { alertVolume = 40 }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val beeper = requireNotNull(controller.get().alertBeeper)
        assertEquals(40, beeper.currentVolumePct)

        prefs.alertVolume = 85
        val deadline = System.currentTimeMillis() + 5_000L
        while (beeper.currentVolumePct != 85 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals("the running beeper must take the new volume", 85, beeper.currentVolumePct)
        controller.destroy()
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
            controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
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
        controller.destroy()
    }

    @Test
    fun theRideNotificationFollowsAHoldAndACallUntilTheServiceStops() {
        // The service half of the notification's reposts: that onCreate starts
        // them and onDestroy ends them. What they post is pinned in
        // OverlayHoldIsExplainedInTheNotificationTest.
        RadarOverlayGate.reset()
        val nm = app.getSystemService(NotificationManager::class.java)
        fun posted() = shadowOf(nm).getNotification(ServiceNotifications.NOTIF_ID)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        // The service's own instance, which is the one its listener sits on.
        val audio = controller.get().getSystemService(AudioManager::class.java)
        var destroyed = false
        try {
            RadarOverlayGate.hide("com.example.trailbuddy")
            shadowOf(app.mainLooper).idle()
            assertEquals(
                "a hold must reach the ride notification",
                "Overlay hidden: com.example.trailbuddy",
                posted()?.extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            )

            audio.mode = AudioManager.MODE_IN_CALL
            shadowOf(app.mainLooper).idle()
            assertTrue("the ride notification must still be up", posted() != null)
            assertEquals("a call must take the line off", null, posted()!!.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))

            controller.destroy()
            destroyed = true
            nm.cancel(ServiceNotifications.NOTIF_ID)
            audio.mode = AudioManager.MODE_NORMAL
            shadowOf(app.mainLooper).idle()
            assertTrue("a stopped service must post nothing", posted() == null)
        } finally {
            if (!destroyed) controller.destroy()
            RadarOverlayGate.reset()
        }
    }

    @Test
    fun theTailLightFailureDoesNotOutliveTheService() {
        // Left in the shade after a stop, it would speak for a light nothing
        // watches any more.
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        fun lightFailurePosted() = shadowOf(nm).allNotifications.any { it.channelId == "bike_radar_light_fail" }
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        ServiceNotifications(app) { Prefs(app) }.postRadarLightFail("Solid", silent = true)
        assertTrue(lightFailurePosted())
        controller.destroy()
        assertFalse("a stopped service must take the entry out of the shade", lightFailurePosted())
    }

    @Test
    fun onStartCommandHandlesUpdateNotifAction() {
        val intent = Intent().apply { action = BikeRadarService.ACTION_UPDATE_NOTIF }
        val controller = Robolectric.buildService(BikeRadarService::class.java, intent)
        controller.create()
        controller.startCommand(0, 1)
        controller.destroy()
    }

    @Test
    fun theEndRideActionReachesTheCoordinator() {
        // The service half of the End ride chain: the main screen's control
        // starts the service with exactly this intent (pinned on the other side
        // by MainScreenEndRideCtaTest.tappingTheControlAsksTheServiceToEndTheRide),
        // and this is what the dispatch arm does with it. Deleting the handler
        // body leaves a control that looks live and silences nothing.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(
            "a fresh service carries no rider declaration",
            !service.radarLinkCoordinator.radarLinkState.value.rideEndedByRider,
        )

        // Another action first. Without this the call could be hoisted out of
        // the when arm, and every start - the notification refresh included -
        // would silence the dead-radar cue with nothing here going red.
        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_UPDATE_NOTIF }, 0, 1)
        assertTrue(
            "only the END_RIDE action may end the ride",
            !service.radarLinkCoordinator.radarLinkState.value.rideEndedByRider,
        )

        service.onStartCommand(BikeRadarService.endRideIntent(app), 0, 2)
        assertTrue(
            "the END_RIDE action must mark the ride ended on the coordinator",
            service.radarLinkCoordinator.radarLinkState.value.rideEndedByRider,
        )
        // The declaration silences a safety cue, so it has to leave a trace a
        // report can read. The coordinator-side test asserts a test double, so
        // without this the production journal lambda could be empty and the
        // default install would be back to recording nothing.
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue(
            "the rider's declaration must reach the always-on journal, got:\n$journal",
            journal.contains("ride ended by rider"),
        )
        controller.destroy()
    }

    @Test
    fun theSnoozeActionSaysItWasASnoozeAndTheDismissActionDoesNot() {
        // The coordinator tests call both branches directly, so they cannot see
        // which one each service action picks. Drop the argument at the snooze
        // dispatch and the default would apply, journalling a plain dismissal
        // for a rider who only asked for two minutes of quiet - the confusion
        // the two lines exist to remove, reinstated with every test green.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()

        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_WALKAWAY_SNOOZE }, 0, 1)
        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_WALKAWAY_DISMISS }, 0, 2)

        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue("the snooze must record itself as one, got:\n$journal", journal.contains("snoozed by rider"))
        assertTrue("the dismissal must record itself as one, got:\n$journal", journal.contains("dismissed by rider"))
        controller.destroy()
    }

    @Test
    fun onCreateFlushesALeftoverRideCheckpointIntoHistory() {
        // A checkpoint slot found at service start means the previous process
        // died before the post-ride summary could append the ride - onCreate
        // must flush it into history and clear the slot. Deleting the
        // recovery block ships as "every crash-recovered ride silently lost";
        // this is the wiring pin for that block.
        val root = app.getExternalFilesDir(null)!!
        File(root, RideHistoryStore.HISTORY_DIR).deleteRecursively()
        val leftover = RideHistoryRecord(
            startedAtMs = 1_000L,
            endedAtMs = 2_000L,
            overtakes = 4,
            closePasses = 1,
            grazingPasses = 0,
            hgvClosePasses = 0,
            peakClosingKmh = 38,
            closingSpeedP90Kmh = null,
            minLateralClearanceM = 0.9f,
            distanceKm = 5.5f,
            exposureSeconds = 900L,
            alertsPerKm = 0.4f,
            tightestPassClearanceM = 0.9f,
            tightestPassClosingKmh = 38,
            partial = true,
        )
        RideCheckpointStore({ root }).write(leftover)

        Robolectric.buildService(BikeRadarService::class.java).create().destroy()

        assertEquals(
            "the leftover checkpoint must land in ride history on start",
            listOf(leftover),
            RideHistoryStore({ root }).readAll(),
        )
        assertEquals(
            "the flushed slot must be cleared so it cannot double-append",
            null,
            RideCheckpointStore({ root }).take(),
        )
    }

    @Test
    fun bluetoothAdapterOffAndOn_runsBothRecoveryPaths_andJournalsThem() {
        // A mid-ride Bluetooth stack restart must tear the links down (OFF)
        // and re-arm discovery (ON) - the wiring lives in service lambdas,
        // so this drives it end-to-end through the real broadcast. The
        // always-on link journal is the observable: both edges must leave a
        // line, and the service must survive the full cycle (the BLE-touching
        // re-registration paths bail gracefully under Robolectric's null
        // scanner, which is exactly the no-crash contract for a dead adapter).
        val root = app.getExternalFilesDir(null)!!
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()

        fun broadcast(state: Int) {
            app.sendBroadcast(
                Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                    .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, state),
            )
            shadowOf(app.mainLooper).idle()
        }
        broadcast(android.bluetooth.BluetoothAdapter.STATE_OFF)
        broadcast(android.bluetooth.BluetoothAdapter.STATE_ON)
        controller.destroy()

        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue(
            "the adapter-off teardown must be journaled",
            journal.contains("bluetooth adapter off"),
        )
        assertTrue(
            "the adapter-on recovery must be journaled",
            journal.contains("bluetooth adapter on"),
        )
    }

    @Test
    fun bluetoothGoingOffClosesTheRadarLinksGatt() {
        // Nothing answers the link's connection here, so it waits for it with
        // no end of its own, as a link parked on a dead stack does. Only the
        // adapter-off path ends it.
        val (controller, service, journal) = twoRadarService(listOf(RADAR_A))
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { journal.starts("RearVue8") == 1 }
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val gatts = shadowOf(adapter.getRemoteDevice(RADAR_A)).bluetoothGatts
        idleMainUntil { gatts.isNotEmpty() }
        val gatt = gatts.single()
        idleMainUntil(timeoutMs = 500L) { false }
        assertFalse("the link must still be waiting", shadowOf(gatt).isClosed)

        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_OFF),
        )
        idleMainUntil { shadowOf(gatt).isClosed }
        assertTrue("Bluetooth going off must close the radar link's GATT", shadowOf(gatt).isClosed)
        controller.destroy()
    }

    @Test
    fun radarStateWithRidingSpeedStampsTheActivityInstant() {
        // Wiring pin for the RadarStateBus collector: a decoded frame with the
        // rider above walking pace must stamp lastRidingActivityMs, the signal
        // the coordinator samples at a disconnect to confirm a radar-only rider
        // was mid-ride (drop cue) and to hold the ride wakelock. Dropping the
        // stamp ships as "radar-only riders never get the dead-radar cue".
        // The collector runs on the service's IO scope, so poll with a deadline.
        RadarStateBus.clear()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertEquals(null, service.lastRidingActivityMs)

        RadarStateBus.publish(RadarState(bikeSpeedMs = 5f))
        val deadline = System.currentTimeMillis() + 5_000L
        while (service.lastRidingActivityMs == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(
            "a frame above walking pace must stamp the riding-activity instant",
            service.lastRidingActivityMs != null,
        )
        controller.destroy()
    }

    @Test
    fun onlyASpeedlessRadarsTracksStampTheFallbackInstant() {
        // Wiring pin for the second half of that collector. A range-only frame
        // showing traffic must stamp lastTrackActivityMs - it is the only riding
        // signal that cohort has - and a V2 frame must NOT, or the fallback
        // leaks into the cohort whose speed gate was actually measured.
        RadarStateBus.clear()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertEquals(null, service.lastTrackActivityMs)

        val traffic = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f))

        RadarStateBus.publish(RadarState(vehicles = traffic, source = DataSource.V1))
        val deadline = System.currentTimeMillis() + 5_000L
        while (service.lastTrackActivityMs == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(
            "a range-only frame showing traffic must stamp the fallback instant",
            service.lastTrackActivityMs != null,
        )

        // Both negatives are proved against a SENTINEL rather than by watching
        // the stamp fail to advance: the monotonic clock does not necessarily
        // move under Robolectric, so a re-stamp could write back the same value
        // and read as untouched. A stamp writes elapsedRealtime, which is not
        // going to be this number.
        val sentinel = 424_242L

        // A clear road is not riding activity. This is the case the whole
        // window measurement rests on: stamping on every V1 frame instead would
        // leave the latch fresh at every ride end.
        service.lastTrackActivityMs = sentinel
        RadarStateBus.publish(RadarState(vehicles = emptyList(), source = DataSource.V1))
        Thread.sleep(300)
        assertEquals(
            "an empty road must not stamp the fallback instant",
            sentinel,
            service.lastTrackActivityMs,
        )

        // A radar that reports rider speed keeps the measured speed gate.
        service.lastTrackActivityMs = sentinel
        RadarStateBus.publish(RadarState(vehicles = traffic, source = DataSource.V2))
        Thread.sleep(300)
        assertEquals(
            "a radar that reports rider speed must not stamp the fallback instant",
            sentinel,
            service.lastTrackActivityMs,
        )

        // The service's OWN clearTrackActivity lambda, driven through the real
        // coordinator across a new-ride gap. The coordinator-side test asserts
        // a test double, so without this the production wiring could be an
        // empty lambda and one ride's traffic would survive into the next with
        // nothing red.
        service.lastTrackActivityMs = sentinel
        Prefs(ApplicationProvider.getApplicationContext<Application>())
            .radarLongOfflineThresholdMinutes = 5
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
        service.radarLinkCoordinator.markConnected()
        assertEquals(
            "a reconnect that starts a new ride must clear the sighting",
            null,
            service.lastTrackActivityMs,
        )

        controller.destroy()
    }

    @Test
    fun postSummaryPathReleasesTheRideWakeLock() {
        // Wiring pin for the live-ride off-episode wakelock: a disconnect with
        // fresh riding activity acquires it (through the coordinator lambda),
        // and the PostSummary branch of maybePostRideSummary - ride declared
        // over - releases it. A dropped release ships as "the CPU is held for
        // the full timeout cap after every ride".
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()

        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(
            "a drop with fresh riding activity must hold the ride wakelock",
            service.rideWakeLock.isHeld(),
        )

        // Reconnect resolves the episode through the coordinator's release
        // lambda; a fresh drop then re-acquires for the summary round below.
        service.radarLinkCoordinator.markConnected()
        assertTrue(
            "a reconnect must release the ride wakelock",
            !service.rideWakeLock.isHeld(),
        )
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(service.rideWakeLock.isHeld())

        // A close pass makes the ride "meaningful", so the summary decider posts
        // once the dwell has elapsed past the radar-off instant.
        service.rideStats.observeClosePass(
            ClosePassDetector.Event(
                timestampMs = 1_000L,
                clearanceM = 0.8f,
                side = ClosePassDetector.Side.RIGHT,
                rangeYM = 2f,
                closingSpeedKmh = 30,
                riderSpeedKmh = 20,
                vehicleSize = VehicleSize.CAR,
                emitThresholdM = 1.0f,
                severity = ClosePassDetector.Severity.VERY_CLOSE,
            ),
        )
        service.maybePostRideSummary(
            android.os.SystemClock.elapsedRealtime() + RideSummaryNotificationDecider.POST_DWELL_MS + 1_000L,
        )
        assertTrue(
            "the PostSummary branch must release the ride wakelock",
            !service.rideWakeLock.isHeld(),
        )
        controller.destroy()
    }

    // ── the end-of-ride charge reminders ────────────────────────────────────

    private fun service(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService> {
        Prefs(app).radarLongOfflineThresholdMinutes = 5
        app.getSharedPreferences(AttentionStore.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        return controller to controller.get()
    }

    /** The radar back after [off], with the tick that starts the next segment. */
    private fun radarConnects(service: BikeRadarService, off: Duration = Duration.ZERO) {
        ShadowSystemClock.advanceBy(off)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(android.os.SystemClock.elapsedRealtime())
    }

    /** The eBike charge level [rideEnds] asks the rider to act on, or null for
     *  no such item. */
    private fun rideEndsAskingToCharge(service: BikeRadarService): Int? = rideEnds(service)[AttentionKind.EBIKE_BATTERY]

    /** An hour on the road, the radar off, and the summary; returns what it
     *  asks the rider to act on. */
    private fun rideEnds(service: BikeRadarService): Map<AttentionKind, Int?> {
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        service.radarLinkCoordinator.markDisconnected()
        service.rideStats.observeClosePass(
            ClosePassDetector.Event(
                timestampMs = 1_000L,
                clearanceM = 0.8f,
                side = ClosePassDetector.Side.RIGHT,
                rangeYM = 2f,
                closingSpeedKmh = 30,
                riderSpeedKmh = 20,
                vehicleSize = VehicleSize.CAR,
                emitThresholdM = 1.0f,
                severity = ClosePassDetector.Severity.VERY_CLOSE,
            ),
        )
        val store = AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, android.content.Context.MODE_PRIVATE))
        store.save(emptyList())
        val history = RideHistoryStore({ app.getExternalFilesDir(null) })
        val ridesBefore = history.readAll().size
        service.maybePostRideSummary(android.os.SystemClock.elapsedRealtime() + RideSummaryNotificationDecider.POST_DWELL_MS + 1_000L)
        // Without one, "no reminder" would say nothing.
        assertEquals("no summary was posted", ridesBefore + 1, history.readAll().size)
        return store.load().associate { it.kind to it.value }
    }

    /** [service] with a front camera picked and the radar link started on a
     *  radar that never answers. */
    private fun serviceWithRadar(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService> {
        BatteryStateBus.clearForTest()
        Prefs(app).apply {
            dashcamMac = CAMERA
            dashcamOwnership = DashcamOwnership.YES
            dashcamDisplayName = "Front Cam"
        }
        val (controller, service) = service()
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { service.radarLink.currentRadarMac == RADAR_A }
        assertEquals(RADAR_A, service.radarLink.currentRadarMac)
        BikeRadarService.macToSlug[RADAR_A] = "rearvue8"
        return controller to service
    }

    private fun readRadar(pct: Int) = BatteryStateBus.update(BatteryEntry("rearvue8", "RearVue8", pct))

    private fun readCamera(pct: Int) = BatteryStateBus.update(BatteryEntry("front_cam", "Front Cam", pct))

    private fun stop(controller: org.robolectric.android.controller.ServiceController<BikeRadarService>) {
        controller.destroy()
        BatteryStateBus.clearForTest()
    }

    @Test
    fun theDashcamChargeReminderIsNotRaisedFromAnEarlierRidesLevel() {
        val (controller, service) = serviceWithRadar()
        radarConnects(service)
        readCamera(15)
        assertEquals(15, rideEnds(service)[AttentionKind.DASHCAM_BATTERY])

        // Charged overnight. The camera is heard on the next ride and not read.
        radarConnects(service, off = Duration.ofHours(8))
        BatteryStateBus.markSeen("front_cam")
        assertFalse(AttentionKind.DASHCAM_BATTERY in rideEnds(service))
        stop(controller)
    }

    @Test
    fun theRadarChargeReminderIsNotRaisedFromAnEarlierRidesLevel() {
        val (controller, service) = serviceWithRadar()
        radarConnects(service)
        readRadar(20)
        assertEquals(20, rideEnds(service)[AttentionKind.RADAR_BATTERY])

        radarConnects(service, off = Duration.ofHours(8))
        BatteryStateBus.markSeen("rearvue8")
        assertFalse(AttentionKind.RADAR_BATTERY in rideEnds(service))
        stop(controller)
    }

    @Test
    fun aLevelReadFiveMinutesBeforeTheRideStillRaisesItsReminder() {
        // Everything switched on, then a wait at the door for the radar.
        val (controller, service) = serviceWithRadar()
        readRadar(20)
        readCamera(15)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 10))
        radarConnects(service, off = Duration.ofSeconds(300))
        val asked = rideEnds(service)
        assertEquals(20, asked[AttentionKind.RADAR_BATTERY])
        assertEquals(15, asked[AttentionKind.DASHCAM_BATTERY])
        assertEquals(10, asked[AttentionKind.EBIKE_BATTERY])
        stop(controller)
    }

    @Test
    fun aLevelReadLongerThanFiveMinutesBeforeTheRideRaisesNoReminder() {
        val (controller, service) = serviceWithRadar()
        readRadar(20)
        readCamera(15)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 10))
        radarConnects(service, off = Duration.ofSeconds(301))
        assertEquals(emptyMap<AttentionKind, Int?>(), rideEnds(service))
        stop(controller)
    }

    @Test
    fun theEBikeChargeReminderIsNotRaisedFromAnEarlierRidesLevel() {
        val (controller, service) = service()
        radarConnects(service)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 15))
        assertEquals(15, rideEndsAskingToCharge(service))

        // Charged overnight, and the bike not heard on the next ride.
        radarConnects(service, off = Duration.ofHours(8))
        assertNull(rideEndsAskingToCharge(service))
        controller.destroy()
    }

    @Test
    fun aLevelReadBeforeTheRideAndNotDuringItRaisesNoReminder() {
        val (controller, service) = service()
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 15))
        radarConnects(service, off = Duration.ofHours(1))
        assertNull(rideEndsAskingToCharge(service))
        controller.destroy()
    }

    @Test
    fun aLevelFromEarlierInTheRideStillRaisesTheReminderAfterAStop() {
        // The second segment's summary replaces the first's items, and the ride
        // is the same one: the radar was back inside the new-ride gap.
        val (controller, service) = service()
        radarConnects(service)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 15))
        assertEquals(15, rideEndsAskingToCharge(service))

        radarConnects(service, off = Duration.ofMinutes(4))
        assertEquals(15, rideEndsAskingToCharge(service))
        controller.destroy()
    }

    @Test
    fun aRideWithNoEBikeRaisesNoEBikeReminder() {
        val (controller, service) = service()
        radarConnects(service)
        assertNull(rideEndsAskingToCharge(service))
        controller.destroy()
    }

    @Test
    fun aRadarLeftOnDropHoldsItsOwnWakeLock() {
        // Wiring pin for the four radar-left-on collaborators the coordinator
        // tests replace with doubles: the wakelock, the battery lookup, the
        // notification, and Bluetooth going off.
        BatteryStateBus.clearForTest()
        BikeRadarService.macToSlug.clear()
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        fun walkAway() {
            coordinator.markLinkOpen(RADAR_A)
            coordinator.markConnected()
            ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
            coordinator.markDisconnected(LinkLoss(3_500L, 147))
        }

        walkAway()
        assertTrue("a qualifying drop must hold its wakelock", service.radarLeftOnWakeLock.isHeld())
        assertFalse("not the ride's, which BLANK releases at 20 s", service.rideWakeLock.isHeld())

        // Bluetooth going off ends the check.
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_OFF),
        )
        shadowOf(app.mainLooper).idle()
        assertFalse(service.radarLeftOnWakeLock.isHeld())
        assertTrue(coordinator.radarLinkState.value.adapterOffInEpisode)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        shadowOf(app.mainLooper).idle()

        // A nearly flat radar, found through the service's own lookup, starts none.
        BikeRadarService.macToSlug[RADAR_A] = "tail_unit_8"
        BatteryStateBus.update(BatteryEntry("tail_unit_8", "Tail Unit 8", 5))
        walkAway()
        assertFalse("a radar at 5% must not qualify", service.radarLeftOnWakeLock.isHeld())

        // With the battery fine it sounds, through the service's notification.
        BatteryStateBus.update(BatteryEntry("tail_unit_8", "Tail Unit 8", 60))
        walkAway()
        assertTrue(service.radarLeftOnWakeLock.isHeld())
        coordinator.evaluateRadarLeftOn(android.os.SystemClock.elapsedRealtime() + 20_000L)
        val nm = app.getSystemService(NotificationManager::class.java)
        val titles = shadowOf(nm).allNotifications.map { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() }
        assertTrue("got $titles", "Radar still on?" in titles)
        assertFalse(service.radarLeftOnWakeLock.isHeld())

        // A check still running when the service stops ends with it.
        coordinator.markWalkAwayDismissed(snoozed = true)
        walkAway()
        assertTrue(service.radarLeftOnWakeLock.isHeld())
        controller.destroy()
        assertFalse("the service stopping must release it", service.radarLeftOnWakeLock.isHeld())
        BatteryStateBus.clearForTest()
        BikeRadarService.macToSlug.clear()
    }

    @Test
    fun aRadarLeftOnDropAfterTheServiceStopsTakesNoWakeLock() {
        // The cancelled link loop's teardown can still deliver a drop after
        // onDestroy's release.
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        coordinator.markLinkOpen(RADAR_A)
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        controller.destroy()
        coordinator.markDisconnected(LinkLoss(3_500L, 147))
        assertTrue("the drop must still qualify", coordinator.radarLinkState.value.radarLeftOnQualified)
        assertFalse(service.radarLeftOnWakeLock.isHeld())
    }

    @Test
    fun aRideDropAfterTheServiceStopsTakesNoWakeLock() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(service.rideWakeLock.isHeld())
        controller.destroy()
        assertFalse("the service stopping must release it", service.rideWakeLock.isHeld())
        service.radarLinkCoordinator.markConnected()
        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime()
        service.radarLinkCoordinator.markDisconnected()
        assertFalse("nor take it again after", service.rideWakeLock.isHeld())
    }

    @Test
    fun theRadarLeftOnWakeLockLapsesAtItsCap() {
        // A dismissed episode never sounds, so only the cap ends the hold.
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        coordinator.markLinkOpen(RADAR_A)
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        coordinator.markDisconnected(LinkLoss(3_500L, 147))
        coordinator.markWalkAwayDismissed(snoozed = true)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(34))
        assertTrue(service.radarLeftOnWakeLock.isHeld())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        assertFalse("held past 35 s", service.radarLeftOnWakeLock.isHeld())
        controller.destroy()
    }

    @Test
    fun theServicesOwnTickSoundsTheRadarLeftOnAlarm() {
        // Nothing else calls evaluateRadarLeftOn: dropped from the tick, the
        // alarm would be wired and never sound.
        Prefs(app).setRadarLeftOnSwitchOffs(RADAR_A, 3)
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val coordinator = controller.get().radarLinkCoordinator
        coordinator.markLinkOpen(RADAR_A)
        coordinator.markConnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        coordinator.markDisconnected(LinkLoss(3_500L, 147))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(21))
        fun sounded() = shadowOf(nm).allNotifications.any { it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Radar still on?" }
        // The loop's 2 s sleep is in real time.
        val deadline = System.currentTimeMillis() + 8_000L
        while (!sounded() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertTrue("the tick never sounded it", sounded())
        controller.destroy()
    }

    // ── "restarted mid-ride" attention flag ──────────────────────────────────

    // Ended ahead of the real wall clock, so the restart is timed from the
    // service's start and its first ride is the one the checkpoint ended.
    private fun midRideCheckpoint(): RideHistoryRecord = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 4_000_000_000_000L,
        overtakes = 5,
        closePasses = 1,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = 30,
        closingSpeedP90Kmh = 25,
        minLateralClearanceM = 1.2f,
        distanceKm = 3f,
        exposureSeconds = 600L,
        alertsPerKm = 0.5f,
        tightestPassClearanceM = 1.2f,
        tightestPassClosingKmh = 30,
        partial = true,
    )

    @Test
    fun dirtyMarkerAloneDoesNotRaiseTheRestartFlag() {
        // A reinstall / force-stop between rides skips onDestroy (marker still
        // set) but leaves no ride checkpoint. Flagging that as "restarted
        // mid-ride" was a false alarm: the rider got the attention item on
        // the first ride after every reinstall.
        Prefs(app).serviceRunningMarker = true
        File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR).deleteRecursively()

        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(
            "an unclean death with no ride in flight must not raise the restart flag",
            !controller.get().startedFromDirtyRestart,
        )
        controller.destroy()
    }

    @Test
    fun dirtyMarkerPlusCheckpointRaisesTheFlag_thenFirstSummaryClearsIt() {
        Prefs(app).serviceRunningMarker = true
        File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR).deleteRecursively()
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(midRideCheckpoint())

        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(
            "unclean death + recovered checkpoint = restarted mid-ride",
            service.startedFromDirtyRestart,
        )

        // Drive one ride to its posted summary (same recipe as the wakelock
        // test): a close pass makes it meaningful, the dwell declares it over.
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        service.rideStats.observeClosePass(
            ClosePassDetector.Event(
                timestampMs = 1_000L,
                clearanceM = 0.8f,
                side = ClosePassDetector.Side.RIGHT,
                rangeYM = 2f,
                closingSpeedKmh = 30,
                riderSpeedKmh = 20,
                vehicleSize = VehicleSize.CAR,
                emitThresholdM = 1.0f,
                severity = ClosePassDetector.Severity.VERY_CLOSE,
            ),
        )
        service.maybePostRideSummary(
            android.os.SystemClock.elapsedRealtime() + RideSummaryNotificationDecider.POST_DWELL_MS + 1_000L,
        )
        assertEquals(
            "a summary was posted",
            1,
            RideHistoryStore({ app.getExternalFilesDir(null) }).readAll().count { !it.partial },
        )
        assertTrue(
            "the first posted summary must clear the flag (report once)",
            !service.startedFromDirtyRestart,
        )
        controller.destroy()
    }

    @Test
    fun cleanShutdownWithLeftoverCheckpointDoesNotRaiseTheFlag() {
        // A clean stop mid-dwell can leave a checkpoint behind with the
        // marker properly cleared: the ride is recovered into history, but
        // nothing "restarted" - no attention item.
        Prefs(app).serviceRunningMarker = false
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(midRideCheckpoint())

        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(
            "a clean shutdown must not raise the restart flag even with a checkpoint",
            !controller.get().startedFromDirtyRestart,
        )
        controller.destroy()
    }

    @Test
    fun retentionCapConstantIsFifty() {
        // Pins the M9 retention reduction (was 500). A revert trips this.
        assertEquals(50, CaptureLogManager.MAX_CAPTURE_LOGS)
    }

    @Test
    fun onCreatePrunesCaptureLogsToTheCapInTheCapturesSubdir() {
        // M9: capture logs live under files/<CAPTURE_DIR>/ and onCreate prunes
        // them to MAX_CAPTURE_LOGS. Seed more than the cap (each above
        // MIN_USEFUL_LOG_BYTES so none is dropped as header-only), plus a
        // sentinel in the external-files ROOT that prune must NOT touch -
        // proving the prune is scoped to the subdir, not the whole files dir.
        // Assert survivor COUNT only: prune gzips the seeds (resetting mtime),
        // so which files get dropped is not deterministic.
        val root = app.getExternalFilesDir(null)!!
        val captures = File(root, CaptureLogManager.CAPTURE_DIR).apply {
            deleteRecursively()
            mkdirs()
        }
        val body = "x".repeat(CaptureLogManager.MIN_USEFUL_LOG_BYTES.toInt() + 100)
        repeat(CaptureLogManager.MAX_CAPTURE_LOGS + 10) { i ->
            File(captures, "bike-radar-capture-20260101-0000%02d.log".format(i)).writeText(body)
        }
        val rootSentinel = File(root, "bike-radar-capture-19990101-000000.log").apply {
            writeText(body)
        }

        Robolectric.buildService(BikeRadarService::class.java).create().destroy()

        val kept = captures.listFiles { f -> CaptureLogFiles.isCaptureLog(f) }.orEmpty()
        assertEquals(
            "capture logs should be pruned to the cap",
            CaptureLogManager.MAX_CAPTURE_LOGS,
            kept.size,
        )
        assertTrue(
            "a capture-log file in the external-files root must be left untouched",
            rootSentinel.exists(),
        )
    }

    private companion object {
        const val RADAR_A = "AA:BB:CC:DD:EE:11"
        const val RADAR_B = "AA:BB:CC:DD:EE:22"
        const val NAMELESS = "AA:BB:CC:DD:EE:33"
        const val UNLISTED = "AA:BB:CC:DD:EE:55"
        const val CAMERA = "AA:BB:CC:DD:EE:66"
        const val BIKE_A = "11:22:33:44:55:66"
        const val BIKE_B = "11:22:33:44:55:77"

        /** An eBike status frame carrying "locked" and nothing else. */
        const val LOCKED_FRAME = "3004808e0802"
    }
}
