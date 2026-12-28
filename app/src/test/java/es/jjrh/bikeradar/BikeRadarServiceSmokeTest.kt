// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ConnectionLog
import es.jjrh.bikeradar.testutil.awaitCoroutines
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

/** The service starting and stopping: what onCreate builds, what stops or
 *  survives the stop, and Bluetooth going off and on under it. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceSmokeTest : BikeRadarServiceHarness() {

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
        controller.get().awaitCoroutines()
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
        controller.destroyAndWait()
        val journal = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("the journal must say the grant is missing, got:\n$journal", journal.contains("notifications=off"))

        journalDir.deleteRecursively()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        val granted = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("and when it is there, got:\n$granted", granted.contains("notifications=on"))

        // Granted but blocked in system settings, the only refusal below
        // Android 13: the alarm's buttons are gone just the same.
        journalDir.deleteRecursively()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        val blocked = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("a block must read as off, got:\n$blocked", blocked.contains("notifications=off"))

        // The app's notifications on, the walk-away alarm's alone blocked.
        journalDir.deleteRecursively()
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel("bike_radar_walkaway_v3")
        channel.importance = NotificationManager.IMPORTANCE_NONE
        manager.createNotificationChannel(channel)
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        val alarmBlocked = File(journalDir, LinkEventJournal.FILE_NAME).readText()
        assertTrue("got:\n$alarmBlocked", alarmBlocked.contains("notifications=alarm-off"))
    }

    @Test
    fun aServiceStartedWithoutNearbyDevicesStopsBeforeTouchingTheRadar() {
        // Android restarts a sticky service after the grant is revoked, and that
        // start skips ServiceAutoStart's check. startForeground, and the cached
        // radar's connectGatt after it, throw without the grant.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        val journalDir = File(root, LinkEventJournal.JOURNAL_DIR)
        val journal = ConnectionLog(root)
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(listOf("RearVue8" to RADAR_A))

        // With the grant, the cache does reach the link.
        journalDir.deleteRecursively()
        val granted = Robolectric.buildService(BikeRadarService::class.java).create()
        idleMainUntil { journal.exists() && journal.starts("RearVue8") == 1 }
        assertEquals("got:\n${if (journal.exists()) journal.readText() else ""}", 1, journal.starts("RearVue8"))
        granted.destroyAndWait()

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
        controller.destroyAndWait()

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
            one.destroyAndWait()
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
        service.awaitCoroutines()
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
        controller.destroyAndWait()
    }

    @Test
    fun aRestartWithNoIntentLeavesTheServiceSticky() {
        // How Android brings back a service it killed. Not sticky, it would
        // not come back, and the ride would go on with no alerts.
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        assertEquals(android.app.Service.START_STICKY, controller.get().onStartCommand(null, 0, 1))
        controller.destroyAndWait()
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
        controller.destroyAndWait()
    }

    @Test
    fun onStartCommandHandlesUpdateNotifAction() {
        val intent = Intent().apply { action = BikeRadarService.ACTION_UPDATE_NOTIF }
        val controller = Robolectric.buildService(BikeRadarService::class.java, intent)
        controller.create()
        controller.startCommand(0, 1)
        controller.destroyAndWait()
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
        controller.destroyAndWait()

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
        controller.destroyAndWait()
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

        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()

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
}
