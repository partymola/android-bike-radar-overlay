// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog

/**
 * The camera switch-off's wiring in the real [BikeRadarService]: the camera
 * link reports to the service's own coordinator, the service's tick acts on
 * it, and a camera link that is only reconnecting does not stamp the camera
 * seen. A Settings change also reaches a link still waiting for its camera.
 * The behaviour itself is [DashcamSwitchOffTest]'s and
 * [CameraLightLinkControllerHarnessTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
class DashcamSwitchOffServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        BatteryStateBus.clearForTest()
        Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            dashcamMac = CAM
            dashcamDisplayName = "Cam"
            autoLightModeEnabled = true
        }
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
        BatteryStateBus.clearForTest()
    }

    @Test
    fun theCameraLinkReportsToTheServicesCoordinator() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        // A gateway that is not the coordinator would compile and report into
        // nothing.
        assertSame(service.radarLinkCoordinator, service.cameraLink.dashcamLink)

        // A ride ends with the radar dropping; the switch-off then reaches the
        // service's own tick, which goes BLANK and frees the ride wakelock.
        val coordinator = service.radarLinkCoordinator
        // Moving 60 s before the drop: the ride wakelock is held and the
        // alarm, outside the 30 s riding gate, arms.
        service.lastRidingActivityMs = android.os.SystemClock.elapsedRealtime() - 60_000L
        coordinator.markConnected()
        coordinator.markDisconnected()
        assertTrue(service.rideWakeLock.isHeld())
        coordinator.markDashcamSwitchedOff(CAM)
        // The loop's sleep is in real time; the stale window it would
        // otherwise wait for is 20 s.
        val deadline = System.currentTimeMillis() + 5_000L
        while (service.rideWakeLock.isHeld() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertFalse("the tick never acted on the switch-off", service.rideWakeLock.isHeld())
        assertFalse(coordinator.snapshot().walkAwayArmed)
        controller.destroyAndWait()
    }

    @Test
    fun aCameraLinkThatIsOnlyReconnectingDoesNotStampTheCameraSeen() {
        // Bluetooth coming back on replays the cached camera into a link loop
        // that has not reached it: a camera switched off must stay unheard.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val heardAt = android.os.SystemClock.elapsedRealtime() - 60_000L
        BatteryStateBus.update(BatteryEntry("cam", "Cam", 80, readAtMs = 0L, lastSeenElapsedMs = heardAt))
        // Read just now, so a sighting that fell through to the throttle
        // would stamp the camera there instead.
        app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE).edit()
            .putLong("${KEY_LAST_TS}_cam", System.currentTimeMillis()).commit()
        fun sighting(id: Int) = service.onStartCommand(
            Intent(app, BikeRadarService::class.java)
                .setAction(BikeRadarService.ACTION_READ_DEVICE)
                .putExtra(BikeRadarService.EXTRA_NAME, "Cam")
                .putExtra(BikeRadarService.EXTRA_MAC, CAM),
            0,
            id,
        )
        sighting(1)
        assertTrue("the first sighting starts the link loop", service.cameraLink.isActive())
        assertFalse(service.cameraLink.isGattActive())
        sighting(2)
        assertEquals(heardAt, BatteryStateBus.entries.value["cam"]?.lastSeenElapsedMs)
        controller.destroyAndWait()
    }

    private fun idleUntil(cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!cond() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(20)
        }
        return cond()
    }

    /** The service drops a link still waiting for its camera on [change]. */
    private fun assertDroppedOn(change: Prefs.() -> Unit) {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        service.onStartCommand(
            Intent(app, BikeRadarService::class.java)
                .setAction(BikeRadarService.ACTION_READ_DEVICE)
                .putExtra(BikeRadarService.EXTRA_NAME, "Cam")
                .putExtra(BikeRadarService.EXTRA_MAC, CAM),
            0,
            1,
        )
        // Past the loop's own check of the settings, which comes before this line.
        assertTrue(idleUntil { ShadowLog.getLogsForTag("BikeRadar.Light").any { it.msg.startsWith("connect attempt to Cam") } })
        assertTrue(service.cameraLink.isActive())
        Prefs(app).change()
        assertTrue("the service must drop the waiting link", idleUntil { !service.cameraLink.isActive() })
        controller.destroyAndWait()
    }

    @Test
    fun switchingTheAutoSwitchOffDropsAWaitingCameraLink() = assertDroppedOn { autoLightModeEnabled = false }

    @Test
    fun switchingTheCameraOffDropsItsWaitingLink() = assertDroppedOn { dashcamOwnership = DashcamOwnership.NO }

    @Test
    fun pickingAnotherCameraDropsTheOldOnesWaitingLink() = assertDroppedOn { dashcamMac = OTHER }

    private fun pair(vararg cameras: Pair<String, String>) {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        shadowOf(adapter).setBondedDevices(
            cameras.map { (mac, name) -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) } }.toSet(),
        )
    }

    private fun waitingFor(name: String) = ShadowLog.getLogsForTag("BikeRadar.Light").any { it.msg.startsWith("connect attempt to $name ") }

    /** With no sighting: the scan reports a camera already on only once. */
    private fun assertWaitsAgain(off: Prefs.() -> Unit, on: Prefs.() -> Unit) {
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(idleUntil { waitingFor("Cam") })
        Prefs(app).off()
        assertTrue(idleUntil { !service.cameraLink.isActive() })
        ShadowLog.clear()
        Prefs(app).on()
        assertTrue("the service must wait for the camera again", idleUntil { waitingFor("Cam") })
        assertTrue(service.cameraLink.isActive())
        controller.destroyAndWait()
    }

    @Test
    fun switchingTheCameraBackOnWaitsForItAgain() = assertWaitsAgain({ dashcamOwnership = DashcamOwnership.NO }, { dashcamOwnership = DashcamOwnership.YES })

    @Test
    fun switchingTheAutoSwitchBackOnWaitsForTheCameraAgain() = assertWaitsAgain({ autoLightModeEnabled = false }, { autoLightModeEnabled = true })

    @Test
    fun aCameraSwitchedBackOnDuringAPauseIsWaitedForWhenThePauseEnds() {
        pair(CAM to "Cam")
        Prefs(app).autoLightModeEnabled = false
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        Prefs(app).autoLightModeEnabled = true
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse("a pause holds the start", controller.get().cameraLink.isActive())
        Prefs(app).pausedUntilEpochMs = 0L
        assertTrue(idleUntil { waitingFor("Cam") })
        controller.destroyAndWait()
    }

    @Test
    fun pickingAnotherPairedCameraWaitsForThatOne() {
        pair(CAM to "Cam", OTHER to "Other")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { waitingFor("Cam") })
        Prefs(app).dashcamMac = OTHER
        assertTrue(idleUntil { waitingFor("Other") })
        assertTrue(controller.get().cameraLink.isActive())
        controller.destroyAndWait()
    }

    @Test
    fun aLoopEndingForACameraNoLongerInUseIsFollowedByTheOneThatIs() {
        // Unpaired as the service starts, so only the loop's end can start it.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())
        pair(CAM to "Cam")
        controller.get().cameraLink.start("Other", OTHER)
        assertTrue(idleUntil { waitingFor("Cam") })
        controller.destroyAndWait()
    }

    @Test
    fun bluetoothComingOnWaitsForAnUncachedCamera() {
        // Off, Android lists nothing paired.
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())
        pair(CAM to "Cam")
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        assertTrue(idleUntil { waitingFor("Cam") })
        controller.destroyAndWait()
    }

    @Test
    fun aCameraLoopStartedWithBluetoothOffStartsAfreshWhenItComesOn() {
        // On a phone it can be asleep in its backoff by now; here it waits on
        // its first connection, and the restart is the same.
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        shadowOf(adapter).setEnabled(false)
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(listOf("Cam" to CAM))
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { waitingFor("Cam") })
        ShadowLog.clear()

        pair(CAM to "Cam")
        shadowOf(adapter).setEnabled(true)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        fun starts() = ShadowLog.getLogsForTag("BikeRadar.Light").count { it.msg.startsWith("starting camera light link to Cam ") }
        assertTrue(idleUntil { starts() == 1 && waitingFor("Cam") })
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertEquals("the cache replay must not start a second", 1, starts())
        controller.destroyAndWait()
    }

    @Test
    fun theRadarPickedAsTheCameraTooGetsNoCameraLink() {
        pair(CAM to "Cam")
        Prefs(app).radarMac = CAM.lowercase()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        // The radar's link is started from the same settings.
        assertTrue(idleUntil { radarLinkStarted() })
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())

        // The rider corrects the radar pick, and the camera is a camera again.
        Prefs(app).radarMac = null
        assertTrue(idleUntil { waitingFor("Cam") })
        controller.destroyAndWait()
    }

    private fun radarLinkStarted() = ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg.startsWith("starting radar link") }

    @Test
    fun pinningTheCameraAsTheRadarDropsItsWaitingCameraLink() = assertDroppedOn { radarMac = CAM.lowercase() }

    @Test
    fun aSightingOfTheRadarPickedAsTheCameraStartsNoCameraLink() {
        // The readable paired list lacks it, so no radar link runs either.
        pair(OTHER to "Tail Unit 8")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        fun sighting(name: String, id: Int) = service.onStartCommand(
            Intent(app, BikeRadarService::class.java)
                .setAction(BikeRadarService.ACTION_READ_DEVICE)
                .putExtra(BikeRadarService.EXTRA_NAME, name)
                .putExtra(BikeRadarService.EXTRA_MAC, CAM),
            0,
            id,
        )
        sighting("Rear Vue 2", 1)
        assertFalse(service.cameraLink.isActive())
        sighting("Cam", 2)
        assertTrue("under a camera's name it starts", service.cameraLink.isActive())
        controller.destroyAndWait()
    }

    private fun cameraPaired() {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(CAM))
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        shadowOf(app.mainLooper).idle()
    }

    private fun connectAttempts() = ShadowLog.getLogsForTag("BikeRadar.Light").count { it.msg.startsWith("connect attempt to Cam ") }

    /** Unpaired and paired again while its link waits, after [between]. "Cam"
     *  is not a name the scan would know. */
    private fun assertConnectedAfreshWhenPairedAgain(between: Prefs.() -> Unit = {}) {
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { connectAttempts() == 1 })
        Prefs(app).between()
        cameraPaired()
        assertTrue("the service must connect to it afresh", idleUntil { connectAttempts() == 2 })
        assertTrue(controller.get().cameraLink.isActive())
        controller.destroyAndWait()
    }

    @Test
    fun aCameraPairedAgainWhileItsLinkWaitsIsConnectedAfresh() = assertConnectedAfreshWhenPairedAgain()

    @Test
    fun aCameraPairedAgainDuringAPauseIsConnectedAfreshToo() = assertConnectedAfreshWhenPairedAgain { pausedUntilEpochMs = Long.MAX_VALUE }

    /** The service started with the picked camera not paired, then paired under
     *  [name]. */
    private fun pairedWithNoLinkRunning(name: String): org.robolectric.android.controller.ServiceController<BikeRadarService> {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())
        pair(CAM to name)
        cameraPaired()
        return controller
    }

    @Test
    fun aCameraWhoseNameTheScanDoesNotKnowIsWaitedForAsItIsPaired() {
        val controller = pairedWithNoLinkRunning("Cam")
        assertTrue(idleUntil { waitingFor("Cam") })
        controller.destroyAndWait()
    }

    @Test
    fun aCameraPairedDuringAPauseWithNoLinkRunningWaitsForItsEnd() {
        // A name the scan knows, which a sighting outside a pause would start.
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        val controller = pairedWithNoLinkRunning("Front Vue 2")
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())
        Prefs(app).pausedUntilEpochMs = 0L
        assertTrue(idleUntil { waitingFor("Front Vue 2") })
        controller.destroyAndWait()
    }

    @Test
    fun theRadarPickedAsTheCameraGetsNoCameraLinkAsItIsPaired() {
        pair(CAM to "Cam")
        Prefs(app).radarMac = CAM.lowercase()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { radarLinkStarted() })
        cameraPaired()
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())
        assertEquals(0, connectAttempts())
        controller.destroyAndWait()
    }

    @Test
    fun aRadarNoPinNamesPickedAsTheCameraGetsNoCameraLink() {
        // The radar link would take it by its name; the camera picker offers it
        // too.
        pair(CAM to "Rear Vue 2", OTHER to "Tail Unit 8")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        fun settle() {
            Thread.sleep(300)
            shadowOf(app.mainLooper).idle()
        }
        settle()
        assertFalse("with no pin", controller.get().cameraLink.isActive())
        Prefs(app).radarMac = "CC:CC:CC:CC:CC:03"
        settle()
        assertFalse("with a pin no longer paired", controller.get().cameraLink.isActive())
        // With another radar pinned the name says nothing: it is the camera.
        Prefs(app).radarMac = OTHER
        assertTrue(idleUntil { waitingFor("Rear Vue 2") })
        controller.destroyAndWait()
    }

    @Test
    fun aPairedCameraWithNoReadableNameIsWaitedForUnderItsSavedOne() {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(CAM)))
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { waitingFor("Cam") })
        controller.destroyAndWait()
    }

    @Test
    fun aPickedCameraThatIsNotPairedIsNotStarted() {
        pair(OTHER to "Other")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertFalse(controller.get().cameraLink.isActive())
        controller.destroyAndWait()
    }

    @Test
    fun withTheAutoSwitchOffASightingStillStampsTheCameraSeen() {
        // No camera light link runs, so the sighting goes to the throttle,
        // which stamps the camera seen.
        Prefs(app).autoLightModeEnabled = false
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        val heardAt = android.os.SystemClock.elapsedRealtime() - 60_000L
        BatteryStateBus.update(BatteryEntry("cam", "Cam", 80, readAtMs = 0L, lastSeenElapsedMs = heardAt))
        app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE).edit()
            .putLong("${KEY_LAST_TS}_cam", System.currentTimeMillis()).commit()
        service.onStartCommand(
            Intent(app, BikeRadarService::class.java)
                .setAction(BikeRadarService.ACTION_READ_DEVICE)
                .putExtra(BikeRadarService.EXTRA_NAME, "Cam")
                .putExtra(BikeRadarService.EXTRA_MAC, CAM),
            0,
            1,
        )
        assertFalse(service.cameraLink.isActive())
        assertTrue(BatteryStateBus.entries.value["cam"]!!.lastSeenElapsedMs > heardAt)
        controller.destroyAndWait()
    }

    private companion object {
        const val CAM = "CC:CC:CC:CC:CC:01"
        const val OTHER = "CC:CC:CC:CC:CC:02"
    }
}
