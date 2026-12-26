// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The real [BikeRadarService]'s half of what [RadarLinkAwakeTest] pins: the
 *  connect wakelock, and what it passes on as a sighting. */
@RunWith(RobolectricTestRunner::class)
class RadarConnectServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val radar: BluetoothDevice = adapter.getRemoteDevice(RADAR)
    private val service = Robolectric.buildService(BikeRadarService::class.java)

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        shadowOf(radar).setName(NAME)
        shadowOf(adapter).setBondedDevices(setOf(radar))
        // Starts the only radar paired.
        service.create()
        waitFor(1)
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun sight() {
        service.get().onStartCommand(
            Intent().apply {
                action = BikeRadarService.ACTION_READ_DEVICE
                putExtra(BikeRadarService.EXTRA_NAME, NAME)
                putExtra(BikeRadarService.EXTRA_MAC, RADAR)
            },
            0,
            1,
        )
    }

    private fun until(timeoutMs: Long, done: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(5)
        }
    }

    private fun gatts(): List<BluetoothGatt> = shadowOf(radar).bluetoothGatts.toList()

    private fun waitFor(connection: Int, timeoutMs: Long = 5_000L) {
        until(timeoutMs) { gatts().size >= connection }
        assertEquals("connections opened within $timeoutMs ms", connection, gatts().size)
    }

    private fun failTheConnection() {
        val gatt = gatts().last()
        until(5_000L) { shadowOf(gatt).gattCallback != null }
        shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
    }

    @Test
    fun aRadarConnectingHoldsItsOwnWakeLockUntilTheServiceStops() {
        val radarScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            FakeRadar(radarScope, now = System::currentTimeMillis).apply { answersDiscovery = false }.attach(gatts().single())
            val lock = service.get().radarConnectWakeLock
            until(5_000L) { lock.isHeld() }
            assertTrue(lock.isHeld())
            assertEquals(240_000L, lock.lastCapMs)
            assertFalse("not the ride's", service.get().rideWakeLock.isHeld())
            service.destroyAndWait()
            assertFalse("the service stopping must release it", lock.isHeld())
        } finally {
            radarScope.cancel()
        }
    }

    @Test
    fun aConnectionThatFailsReleasesTheWakeLockWithTheServiceRunning() {
        val radarScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        try {
            FakeRadar(radarScope, now = System::currentTimeMillis).apply { answersDiscovery = false }.attach(gatts().single())
            val lock = service.get().radarConnectWakeLock
            until(5_000L) { lock.isHeld() }
            assertTrue(lock.isHeld())
            failTheConnection()
            until(5_000L) { !lock.isHeld() }
            assertFalse("the failed connection must release it", lock.isHeld())
            assertTrue(service.get().radarLink.isActive())
            service.destroyAndWait()
        } finally {
            radarScope.cancel()
        }
    }

    @Test
    fun aRadarConnectingAfterTheServiceStopsTakesNoWakeLock() {
        val gatt = gatts().single()
        until(5_000L) { shadowOf(gatt).gattCallback != null }
        // Every IO thread busy, so the cancelled link loop cannot tear down
        // before the late callback, and refuse the lock itself.
        val threads = maxOf(64, Runtime.getRuntime().availableProcessors())
        val busy = CountDownLatch(threads)
        val release = CountDownLatch(1)
        val holders = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            repeat(threads) {
                holders.launch {
                    busy.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }
            until(5_000L) { busy.count == 0L }
            assertEquals("IO threads not taken", 0L, busy.count)
            service.destroy()
            shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            assertFalse(service.get().radarConnectWakeLock.isHeld())
        } finally {
            release.countDown()
            holders.cancel()
        }
        val job = service.get().scope.coroutineContext.job
        until(5_000L) { job.isCompleted }
        assertTrue("the service's coroutines outlived it", job.isCompleted)
    }

    @Test
    fun aSightingAndAPairingEachEndTheWaitForTheRadar() {
        // The waits left to run would be 1.6 s and then 3.2 s at the least.
        failTheConnection()
        waitFor(2)
        failTheConnection()
        until(200L) { false }
        sight()
        waitFor(3, timeoutMs = 1_000L)

        ShadowSystemClock.advanceBy(Duration.ofSeconds(9))
        failTheConnection()
        until(200L) { false }
        shadowOf(radar).setBondState(BluetoothDevice.BOND_BONDED)
        app.sendBroadcast(
            Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(BluetoothDevice.EXTRA_DEVICE, radar)
                .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED),
        )
        waitFor(4, timeoutMs = 2_000L)
        service.destroyAndWait()
    }

    @Test
    fun aSightingDuringAPauseEndsTheWaitToo() {
        // A pause stops no running loop, and the scan reports the radar once.
        failTheConnection()
        waitFor(2)
        Prefs(app).pausedUntilEpochMs = Long.MAX_VALUE
        failTheConnection()
        until(200L) { false }
        sight()
        waitFor(3, timeoutMs = 1_000L)

        // With no loop running it starts nothing.
        service.get().radarLink.forceReconnect()
        until(5_000L) { !service.get().radarLink.isActive() }
        sight()
        until(500L) { false }
        assertEquals(3, gatts().size)
        assertFalse(service.get().radarLink.isActive())
        service.destroyAndWait()
    }

    private fun pressForceReconnect() {
        service.get().onStartCommand(Intent().apply { action = BikeRadarService.ACTION_FORCE_RECONNECT }, 0, 1)
    }

    @Test
    fun aForcedReconnectStartsTheRadarAgainInOneLoop() {
        // The scan has already reported the radar, so nothing else starts it.
        pressForceReconnect()
        waitFor(2)
        until(500L) { false }
        assertEquals("one new connection", 2, gatts().size)
        assertEquals("and only it is open", listOf(gatts().last()), gatts().filterNot { shadowOf(it).isClosed })
        service.destroyAndWait()
    }

    @Test
    fun aForcedReconnectDuringAPauseStartsNothingUntilItEnds() {
        val prefs = Prefs(app).apply { pausedUntilEpochMs = Long.MAX_VALUE }
        pressForceReconnect()
        until(5_000L) { shadowOf(gatts().single()).isClosed }
        until(500L) { false }
        assertEquals(1, gatts().size)
        assertFalse(service.get().radarLink.isActive())
        prefs.pausedUntilEpochMs = 0L
        waitFor(2)
        service.destroyAndWait()
    }

    private companion object {
        const val RADAR = "AA:BB:CC:DD:EE:11"

        /** A name the service must take for a radar's to start its link. */
        const val NAME = "RearVue8"
    }
}
