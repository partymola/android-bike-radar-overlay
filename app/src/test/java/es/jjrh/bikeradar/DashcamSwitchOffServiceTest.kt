// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ConnectionLog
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.util.UUID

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
        settle()
        pair(CAM to "Cam")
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
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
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
        // Only a start already past its check of the paired list as Bluetooth
        // goes off makes one. On a phone it can be asleep in its backoff by now;
        // here it waits on its first connection, and the restart is the same.
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        shadowOf(adapter).setEnabled(false)
        knownDevices().save(listOf("Cam" to CAM))
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        settle()
        assertFalse("the cache replay starts none", waitingFor("Cam"))
        controller.get().cameraLink.start("Cam", CAM)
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
        // Its radar link is refused after a lost pairing, so no radar link holds
        // the sighting back from the camera's start.
        pair(CAM to "Rear Vue 2")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(idleUntil { radarLinkStarted() })
        cameraUnpaired(CAM)
        assertFalse(service.radarLink.isActive())
        service.sight("Rear Vue 2")
        assertFalse("the radar's start is refused", service.radarLink.isActive())
        assertFalse(service.cameraLink.isActive())
        service.sight("Front Vue 2")
        assertTrue("under a camera's name it starts one", service.cameraLink.isActive())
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

    private fun settle() {
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
    }

    // ── a sighting during the reconnect wait ────────────────────────────────────

    /** The camera [name] with its second connection open and awaited. The wait
     *  after that one fails is 1.6 s at the least. */
    private fun onItsSecondConnection(name: String): BikeRadarService {
        pair(CAM to name)
        val service = Robolectric.buildService(BikeRadarService::class.java).create().get()
        assertTrue(idleUntil { connections().size == 1 })
        cameraConnection(133, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(idleUntil { connections().size == 2 })
        return service
    }

    private fun connections() = shadowOf(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter.getRemoteDevice(CAM)).bluetoothGatts.toList()

    /** Android's report on the newest connection. */
    private fun cameraConnection(status: Int, state: Int) {
        val gatt = connections().last()
        assertTrue(idleUntil { shadowOf(gatt).gattCallback != null })
        shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, status, state)
    }

    private fun BikeRadarService.sight(name: String) = onStartCommand(
        Intent(app, BikeRadarService::class.java)
            .setAction(BikeRadarService.ACTION_READ_DEVICE)
            .putExtra(BikeRadarService.EXTRA_NAME, name)
            .putExtra(BikeRadarService.EXTRA_MAC, CAM),
        0,
        1,
    )

    private fun assertConnections(expected: Int, withinMs: Long) {
        val deadline = System.nanoTime() + withinMs * 1_000_000
        while (connections().size < expected && System.nanoTime() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(5)
        }
        assertEquals("connections within $withinMs ms", expected, connections().size)
    }

    @Test
    fun aSightingEndsTheWaitForTheCamera() {
        val service = onItsSecondConnection("Cam")
        cameraConnection(133, BluetoothProfile.STATE_DISCONNECTED)
        settle()
        service.sight("Cam")
        assertConnections(3, withinMs = 1_000L)
        service.destroyAndWait()
    }

    @Test
    fun aSightingDuringAPauseLeavesTheWaitForTheCameraAlone() {
        val service = onItsSecondConnection("Cam")
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        cameraConnection(133, BluetoothProfile.STATE_DISCONNECTED)
        settle()
        service.sight("Cam")
        Thread.sleep(700)
        assertConnections(2, withinMs = 0L)
        service.destroyAndWait()
    }

    @Test
    fun theCacheReplayLeavesTheWaitForTheCameraAlone() {
        // Bluetooth coming on starts the loop from the paired list and then
        // replays the cache, which has heard nothing.
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        shadowOf(adapter).setEnabled(true)
        knownDevices().save(listOf("Cam" to CAM))
        pair(CAM to "Cam")
        val service = Robolectric.buildService(BikeRadarService::class.java).create().get()
        assertTrue(idleUntil { connections().size == 1 })
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        assertTrue(idleUntil { connections().size == 2 })
        settle()
        val endedAt = System.nanoTime()
        cameraConnection(133, BluetoothProfile.STATE_DISCONNECTED)
        assertConnections(3, withinMs = 5_000L)
        // The wait is 0.8 s at the least.
        val waitedMs = (System.nanoTime() - endedAt) / 1_000_000
        assertTrue("waited $waitedMs ms", waitedMs >= 700L)
        service.destroyAndWait()
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aPairingWhileTheCameraConnectsEndsTheWaitAfterItFails() {
        // The pairing restarts only a loop with no connection.
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val service = onItsSecondConnection("Front Vue 2")
            cameraConnection(0, BluetoothProfile.STATE_CONNECTED)
            cameraPaired()
            cameraConnection(133, BluetoothProfile.STATE_DISCONNECTED)
            assertConnections(3, withinMs = 1_000L)
            service.destroyAndWait()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    /** The service with its link waiting for the camera, which is then unpaired
     *  and paired again, after [between]. "Cam" is not a name the scan would
     *  know. */
    private fun unpairedAndPairedAgain(between: Prefs.() -> Unit = {}): org.robolectric.android.controller.ServiceController<BikeRadarService> {
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { connectAttempts() == 1 })
        Prefs(app).between()
        pair()
        cameraUnpaired(CAM)
        pair(CAM to "Cam")
        cameraPaired()
        return controller
    }

    private fun cameraUnpaired(mac: String) {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, adapter.getRemoteDevice(mac))
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        shadowOf(app.mainLooper).idle()
    }

    @Test
    fun aCameraUnpairedWhileItsLinkWaitsIsLetGo() {
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(idleUntil { connectAttempts() == 1 })
        // The only paired device, so the list is left empty.
        pair()
        cameraUnpaired(CAM)
        assertTrue("the service must let it go", idleUntil { !service.cameraLink.isActive() })
        settle()
        assertFalse("and not start it again", service.cameraLink.isActive())
        assertEquals(1, connectAttempts())
        controller.destroyAndWait()
    }

    private fun knownDevices() = KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE))

    @Test
    fun aCameraUnpairedIsNotTakenBackAtTheNextStart() {
        // The only paired device, so the cache replay finds an empty list.
        knownDevices().save(listOf("Cam" to CAM))
        pair()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        settle()
        assertFalse(controller.get().cameraLink.isActive())
        assertEquals(0, connectAttempts())
        controller.destroyAndWait()
    }

    private fun lightLog(prefix: String) = ShadowLog.getLogsForTag("BikeRadar.Light").map { it.msg }.filter { it.startsWith(prefix) }

    /** The camera's light button pressed on its first connection, the camera
     *  then paired again after [unpaired], and its second connection made well
     *  within the rider's parked time: the light must be set again. */
    private fun assertPressForgotten(unpaired: () -> Unit) {
        Prefs(app).apply {
            cameraLightDayMode = CameraLightMode.LOW
            cameraLightNightMode = CameraLightMode.LOW
        }
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { cameraGatts().size == 1 })
        cameraConnects()
        assertTrue(idleUntil { lightLog("initial mode=LOW applied=true").size == 1 })
        lightReport("010200")
        lightReport("010500")
        assertTrue(idleUntil { lightLog("override detected").size == 1 })

        unpaired()
        pair(CAM to "Cam")
        cameraPaired()
        assertTrue(idleUntil { cameraGatts().size == 2 })
        cameraConnects()
        assertTrue(idleUntil { lightLog("auto-mode: ").size == 2 })
        assertTrue("the light must be set again; log=${lightLog("")}", idleUntil { lightLog("initial mode=LOW applied=true").size == 2 })
        controller.destroyAndWait()
    }

    @Test
    fun aPressDoesNotOutliveTheCamerasPairing() = assertPressForgotten {
        pair()
        cameraUnpaired(CAM)
    }

    @Test
    fun aPressDoesNotOutliveAnUnpairingHeardLate() = assertPressForgotten {
        // Paired again by the time it is heard, with the link it ended down.
        val gatt = cameraGatts().last()
        shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, 147, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        cameraUnpaired(CAM)
    }

    private fun cameraGatts(): List<android.bluetooth.BluetoothGatt> {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        return shadowOf(adapter.getRemoteDevice(CAM)).bluetoothGatts
    }

    private fun lightReport(hex: String) {
        val gatt = cameraGatts().last()
        shadowOf(gatt).gattCallback.onCharacteristicChanged(gatt, gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_14), hex.hexToBytes())
    }

    /** The camera's side of the link the service has open: its services, and
     *  the handshake's replies in the order they are awaited. The link opens a
     *  moment after its attempt is logged. */
    private fun cameraConnects() {
        assertTrue(idleUntil { cameraGatts().lastOrNull()?.let { shadowOf(it).gattCallback } != null })
        val gatt = cameraGatts().last()
        val shadow = shadowOf(gatt)
        fun characteristic(uuid: UUID, vararg value: Byte) = BluetoothGattCharacteristic(
            uuid,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        ).also {
            it.addDescriptor(BluetoothGattDescriptor(Uuids.CCCD, BluetoothGattDescriptor.PERMISSION_WRITE))
            @Suppress("DEPRECATION")
            it.setValue(value)
        }
        fun service(uuid: UUID, vararg characteristics: BluetoothGattCharacteristic) = shadow.addDiscoverableService(
            BluetoothGattService(uuid, BluetoothGattService.SERVICE_TYPE_PRIMARY).also { characteristics.forEach(it::addCharacteristic) },
        )
        val replies = characteristic(Uuids.CHAR_2810)
        service(Uuids.SVC_CONFIG, characteristic(Uuids.CHAR_2820), replies)
        service(Uuids.SVC_CONTROL, characteristic(Uuids.SETTINGS_ACK), characteristic(Uuids.SETTINGS_14))
        service(Uuids.SVC_BATTERY, characteristic(Uuids.CHAR_BATTERY, 0x64))
        val callback = shadow.gattCallback
        listOf("000600", "0001000000000000000004000040", "0000000000000000414d561800", "0000000000000000414d561882", "0000000000000000414d561800")
            .forEach { callback.onCharacteristicChanged(gatt, replies, it.hexToBytes()) }
        shadow.notifyConnection(CAM)
    }

    @Test
    fun theCameraPickedDuringASessionStartsAsTheOldOneIsUnpaired() {
        pair(CAM to "Cam", OTHER to "Other")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(idleUntil { connectAttempts() == 1 })
        cameraConnects()
        // Written once the session is past its handshake.
        assertTrue(idleUntil { ShadowLog.getLogsForTag("BikeRadar.Light").any { it.msg.startsWith("auto-mode: ") } })
        Prefs(app).dashcamMac = OTHER
        settle()
        assertTrue("the old camera keeps its session", service.cameraLink.isGattActive())
        assertFalse(waitingFor("Other"))

        pair(OTHER to "Other")
        cameraUnpaired(CAM)
        assertTrue("the picked camera must be waited for", idleUntil { waitingFor("Other") })
        assertTrue(service.cameraLink.isActive())
        controller.destroyAndWait()
    }

    /** The camera waited for, then an unpairing broadcast for [mac] with the
     *  camera still in the paired list. */
    private fun assertStillWaitingAfterUnpairing(mac: String) {
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { connectAttempts() == 1 })
        cameraUnpaired(mac)
        Thread.sleep(300)
        shadowOf(app.mainLooper).idle()
        assertTrue(controller.get().cameraLink.isActive())
        assertEquals(1, connectAttempts())
        controller.destroyAndWait()
    }

    @Test
    fun unpairingAnotherDeviceLeavesTheCameraLinkAlone() = assertStillWaitingAfterUnpairing(OTHER)

    @Test
    fun aLateUnpairingOfACameraStillPairedLeavesItsLinkAlone() = assertStillWaitingAfterUnpairing(CAM)

    @Test
    fun anUnpairingWithTheAutoSwitchOffStartsNoCameraLink() {
        Prefs(app).autoLightModeEnabled = false
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        settle()
        cameraUnpaired(OTHER)
        settle()
        assertEquals(emptyList<String>(), lightLog("starting camera light link"))
        controller.destroyAndWait()
    }

    @Test
    fun aCameraPairedAgainWhileItsLinkWaitsIsConnectedAfresh() {
        val controller = unpairedAndPairedAgain()
        assertTrue("the service must connect to it afresh", idleUntil { connectAttempts() == 2 })
        assertTrue(controller.get().cameraLink.isActive())
        controller.destroyAndWait()
    }

    @Test
    fun aCameraPairedAgainDuringAPauseIsConnectedAfreshWhenItEnds() {
        val controller = unpairedAndPairedAgain { pausedUntilEpochMs = Long.MAX_VALUE }
        settle()
        assertFalse("a pause holds the start", controller.get().cameraLink.isActive())
        assertEquals(1, connectAttempts())
        Prefs(app).pausedUntilEpochMs = 0L
        assertTrue(idleUntil { connectAttempts() == 2 })
        controller.destroyAndWait()
    }

    @Test
    fun aCameraPairedAgainBeforeItsUnpairingIsHeardIsConnectedAfresh() {
        // The late unpairing leaves the loop running, so the pairing restarts
        // it, which a pause does not hold.
        pair(CAM to "Cam")
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(idleUntil { connectAttempts() == 1 })
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        cameraUnpaired(CAM)
        cameraPaired()
        assertTrue("the service must connect to it afresh", idleUntil { connectAttempts() == 2 })
        assertTrue(controller.get().cameraLink.isActive())
        controller.destroyAndWait()
    }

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

    private val root = requireNotNull(app.getExternalFilesDir(null)).also { File(it, LinkEventJournal.JOURNAL_DIR).deleteRecursively() }

    private fun notStartedLines(): Int {
        val log = ConnectionLog(root)
        return if (log.exists()) log.readLines().count { it.endsWith(" camera link not started: not paired") } else 0
    }

    /** The service started with nothing in the paired list. */
    private fun startedWithNothingPaired(bluetoothOn: Boolean = true): BikeRadarService {
        shadowOf(requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)).setEnabled(bluetoothOn)
        pair()
        return Robolectric.buildService(BikeRadarService::class.java).create().get()
    }

    @Test
    fun aPickedCameraThatIsNotPairedIsJournalledOnceUntilItIsPaired() {
        val service = startedWithNothingPaired()
        assertTrue("nothing at all is paired", idleUntil { notStartedLines() == 1 })
        pair(OTHER to "Other")
        cameraUnpaired(OTHER)
        service.sight("Cam")
        cameraUnpaired(OTHER)
        settle()
        assertEquals("the same camera, still not paired", 1, notStartedLines())

        pair(CAM to "Cam")
        cameraPaired()
        assertTrue(idleUntil { service.cameraLink.isActive() })
        pair(OTHER to "Other")
        cameraUnpaired(CAM)
        assertTrue("unpaired again", idleUntil { notStartedLines() == 2 })
        settle()
        assertEquals(2, notStartedLines())
        service.destroyAndWait()
    }

    @Test
    fun aCameraPairedAndUnpairedDuringAPauseIsJournalledAgainWhenItEnds() {
        val service = startedWithNothingPaired()
        assertTrue(idleUntil { notStartedLines() == 1 })
        settle()
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        pair(CAM to "Cam")
        cameraPaired()
        pair()
        cameraUnpaired(CAM)
        settle()
        assertEquals("nothing to say while paused", 1, notStartedLines())
        Prefs(app).pausedUntilEpochMs = 0L
        assertTrue(idleUntil { notStartedLines() == 2 })
        service.destroyAndWait()
    }

    @Test
    fun anotherPickedCameraThatIsNotPairedIsJournalledToo() {
        val service = startedWithNothingPaired()
        assertTrue(idleUntil { notStartedLines() == 1 })
        Prefs(app).dashcamMac = OTHER
        assertTrue(idleUntil { notStartedLines() == 2 })
        service.destroyAndWait()
    }

    @Test
    fun withBluetoothOffACameraIsNotJournalledAsNotPaired() {
        // Off, Android lists nothing paired, whatever is.
        val service = startedWithNothingPaired(bluetoothOn = false)
        settle()
        assertEquals(0, notStartedLines())

        shadowOf(requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)).setEnabled(true)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_ON),
        )
        assertTrue("on, the list says so", idleUntil { notStartedLines() == 1 })
        service.destroyAndWait()
    }

    @Test
    fun bluetoothGoingOffAsThePairedListIsReadIsNotJournalledAsNotPaired() {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        shadowOf(adapter).setEnabled(true)
        // Only for the camera's own start: the others read the list too.
        shadowOf(adapter).setBondedDevices(
            EmptyPairedList {
                if (Thread.currentThread().stackTrace.any { it.methodName == "startCameraIfIdle" }) shadowOf(adapter).setEnabled(false)
            },
        )
        val service = Robolectric.buildService(BikeRadarService::class.java).create().get()
        assertTrue("the list must be read", idleUntil { !adapter.isEnabled })
        settle()
        assertEquals(0, notStartedLines())
        service.destroyAndWait()
    }

    @Test
    fun withTheAutoSwitchOffACameraThatIsNotPairedIsNotJournalled() {
        Prefs(app).autoLightModeEnabled = false
        val service = startedWithNothingPaired()
        settle()
        assertEquals(0, notStartedLines())
        service.destroyAndWait()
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
