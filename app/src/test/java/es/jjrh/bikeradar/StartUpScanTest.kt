// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothLeScanner
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The service's active scan when Bluetooth goes off under it. Android's
 * scanner then throws IllegalStateException from both calls (AOSP
 * `BluetoothLeUtils.checkAdapterStateOn`), and the service's scope has no
 * handler, so one let through ends the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [StartUpScanTest.ScriptedScanner::class])
class StartUpScanTest {

    @Implements(BluetoothLeScanner::class)
    class ScriptedScanner : ShadowBluetoothLeScanner() {
        @Implementation
        override fun startScan(filters: List<ScanFilter>?, settings: ScanSettings, callback: ScanCallback) = onStart(callback)

        @Implementation
        override fun stopScan(callback: ScanCallback) = onStop()

        companion object {
            @Volatile var onStart: (ScanCallback) -> Unit = {}

            @Volatile var onStop: () -> Unit = {}
        }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val service = Robolectric.buildService(BikeRadarService::class.java)
    private val off = IllegalStateException("BT Adapter is not turned ON")

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        // Off as the service starts, and on once none of its own jobs runs, so
        // the only scan is the test's.
        shadowOf(adapter).setEnabled(false)
        service.create()
        val jobs = service.get().scope.coroutineContext.job.children.toList()
        jobs.forEach { it.cancel() }
        val deadline = System.currentTimeMillis() + 5_000L
        while (jobs.any { !it.isCompleted }) {
            check(System.currentTimeMillis() < deadline) { "a job of the service still runs" }
            shadowOf(app.mainLooper).idle()
            Thread.sleep(1)
        }
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
    }

    @After
    fun tearDown() {
        ScriptedScanner.onStart = {}
        ScriptedScanner.onStop = {}
        service.destroyAndWait()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun scan() = runBlocking { service.get().scanForDevices(timeoutMs = 10) }

    private fun scanLines() = ShadowLog.getLogsForTag("BikeRadar").map { it.msg }.filter { it.startsWith("start-up scan") }

    /** Delivers one paired radar as the scan starts. */
    private fun findsARadar(callback: ScanCallback) {
        val radar = adapter.getRemoteDevice(RADAR)
        shadowOf(radar).setName(NAME)
        shadowOf(radar).setBondState(BluetoothDevice.BOND_BONDED)
        @Suppress("DEPRECATION")
        callback.onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, ScanResult(radar, null, -50, 0L))
    }

    @Test
    fun bluetoothOffAsTheScanStartsFindsNothing() {
        ScriptedScanner.onStart = { throw off }
        assertEquals(emptyList<Pair<String, String>>(), scan())
        assertEquals(listOf("start-up scan not started: Bluetooth went off"), scanLines())
    }

    @Test
    fun bluetoothOffDuringTheScanKeepsWhatItFound() {
        ScriptedScanner.onStart = ::findsARadar
        ScriptedScanner.onStop = { throw off }
        assertEquals(listOf(NAME to RADAR), scan())
        assertEquals(listOf("start-up scan already ended: Bluetooth went off"), scanLines())
    }

    @Test
    fun anyOtherFailureOfTheScanStillPropagates() {
        ScriptedScanner.onStart = { throw IllegalArgumentException("settings is null") }
        assertThrows(IllegalArgumentException::class.java) { scan() }
        ScriptedScanner.onStart = {}
        ScriptedScanner.onStop = { throw IllegalArgumentException("callback is null") }
        assertThrows(IllegalArgumentException::class.java) { scan() }
        assertEquals(emptyList<String>(), scanLines())
    }

    @Test
    fun aCancelledScanIsStoppedAndDoesNotCarryOn() {
        // A cancellation is an IllegalStateException too.
        val started = CompletableDeferred<Unit>()
        val stops = AtomicInteger()
        ScriptedScanner.onStart = { started.complete(Unit) }
        ScriptedScanner.onStop = { stops.incrementAndGet() }
        val carriedOn = AtomicBoolean()
        runBlocking {
            val scan = launch(Dispatchers.Default) {
                service.get().scanForDevices(timeoutMs = 60_000)
                carriedOn.set(true)
            }
            withTimeout(5_000) {
                started.await()
                scan.cancelAndJoin()
            }
        }
        assertFalse("the scan returned as if it had finished", carriedOn.get())
        assertEquals(1, stops.get())
    }

    private companion object {
        const val RADAR = "AA:BB:CC:DD:EE:11"

        /** A name the scan must take for a radar's. */
        const val NAME = "RearVue8"
    }
}
