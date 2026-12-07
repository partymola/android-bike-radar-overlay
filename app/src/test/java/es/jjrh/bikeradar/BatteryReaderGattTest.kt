// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothGatt
import kotlin.coroutines.EmptyCoroutineContext

/**
 * [BatteryReader]'s GATT read itself, with the client from Robolectric and its
 * callbacks driven here: however the read ends, the client is closed, including
 * when it ends before `connectGatt` has returned it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BatteryReaderGattTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var gatt: BluetoothGatt
    private lateinit var callback: BluetoothGattCallback

    @Before
    fun setUp() {
        BatteryStateBus.clearForTest()
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app.getSystemService(BluetoothManager::class.java).adapter).setEnabled(true)
    }

    @After
    fun tearDown() = BatteryStateBus.clearForTest()

    /** Starts a read of the radar; [beforeReturn] runs inside `connectGatt`,
     *  which returns no client unless [opens]. */
    private fun TestScope.startRead(beforeReturn: () -> Unit = {}, opens: Boolean = true): Job {
        val reader = BatteryReader(
            context = app,
            scope = CoroutineScope(EmptyCoroutineContext),
            prefs = Prefs(app),
            knownDevices = KnownDevices(app.getSharedPreferences("gatt_kd", Context.MODE_PRIVATE)),
            publishBattery = { _, _ -> true },
            macToSlug = mutableMapOf(),
            slug = { it.lowercase() },
            dashcamProbeFailures = mutableMapOf(),
            dashcamAnsweredAtMs = mutableMapOf(),
            onDashcamAnswered = {},
            connectGatt = { device, cb ->
                gatt = ShadowBluetoothGatt.newInstance(device)
                callback = cb
                beforeReturn()
                gatt.takeIf { opens }
            },
        )
        val job = backgroundScope.launch { reader.doReadBattery("RearVue8", RADAR) }
        runCurrent()
        return job
    }

    private fun disconnected() = callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)

    private fun shown() = BatteryStateBus.entries.value["rearvue8"]?.pct

    private fun battery(properties: Int = BluetoothGattCharacteristic.PROPERTY_READ) = BluetoothGattCharacteristic(Uuids.CHAR_BATTERY, properties, BluetoothGattCharacteristic.PERMISSION_READ)

    /** The client answers discovery and the read itself from a battery
     *  service holding [level]. Without PROPERTY_READ in [properties] the
     *  client refuses to send the read, as the stack does. */
    @Suppress("DEPRECATION")
    private fun deviceAnswers(level: Int, properties: Int = BluetoothGattCharacteristic.PROPERTY_READ) {
        val service = BluetoothGattService(Uuids.SVC_BATTERY, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(battery(properties).apply { setValue(byteArrayOf(level.toByte())) })
        shadowOf(gatt).addDiscoverableService(service)
        shadowOf(gatt).setGattCallback(callback)
    }

    @Test
    fun aDeviceThatConnectsAndAnswersIsShownAndClosed() = runTest {
        startRead()
        deviceAnswers(64)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertEquals(64, shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Config(sdk = [Build.VERSION_CODES.S])
    @Test
    fun onAndroid12TheReadingArrivesThroughTheOlderCallback() = runTest {
        startRead()
        deviceAnswers(64)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertEquals(64, shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aClientThatDoesNotOpenEndsTheReadAtOnce() = runTest {
        val read = startRead(opens = false)
        assertTrue(read.isCompleted)
        assertEquals(0L, currentTime)
        assertNull(shown())
    }

    @Test
    fun aReadThatAnswersClosesTheClient() = runTest {
        startRead()
        callback.onCharacteristicRead(gatt, battery(), byteArrayOf(77), BluetoothGatt.GATT_SUCCESS)
        disconnected()
        runCurrent()
        assertEquals(77, shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    // The test's client has no callback registered, so its disconnect is never
    // answered, as with a stack that drops it.
    @Test
    fun aReadThatAnswersClosesTheClientThoughTheDisconnectIsNeverAnswered() = runTest {
        val read = startRead()
        callback.onCharacteristicRead(gatt, battery(), byteArrayOf(77), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertTrue(read.isCompleted)
        assertEquals(77, shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aDeviceWithNoBatteryCharacteristicEndsTheReadAtOnceAndClosesTheClient() = runTest {
        val read = startRead()
        callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertTrue(read.isCompleted)
        assertEquals(0L, currentTime)
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aReadAnsweredWithAnErrorEndsAtOnceAndClosesTheClient() = runTest {
        val read = startRead()
        callback.onCharacteristicRead(gatt, battery(), byteArrayOf(77), BluetoothGatt.GATT_FAILURE)
        runCurrent()
        assertTrue(read.isCompleted)
        assertEquals(0L, currentTime)
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    // The test's client accepts a read of a characteristic holding no value
    // without answering it, so the answer comes here, after both requests were
    // accepted.
    @Test
    fun aReadAnsweredAfterTheClientAcceptedItIsShown() = runTest {
        startRead()
        val service = BluetoothGattService(Uuids.SVC_BATTERY, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(battery())
        shadowOf(gatt).addDiscoverableService(service)
        shadowOf(gatt).setGattCallback(callback)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        callback.onCharacteristicRead(gatt, battery(), byteArrayOf(77), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertEquals(77, shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aReadTheClientRefusesToSendEndsAtOnceAndClosesTheClient() = runTest {
        val read = startRead()
        deviceAnswers(64, properties = BluetoothGattCharacteristic.PROPERTY_NOTIFY)
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertTrue(read.isCompleted)
        assertEquals(0L, currentTime)
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    // Nothing is discoverable on the test's client, so it refuses to start
    // discovery and no callback follows.
    @Test
    fun aDiscoveryTheClientRefusesToStartEndsAtOnceAndClosesTheClient() = runTest {
        val read = startRead()
        callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
        runCurrent()
        assertTrue(read.isCompleted)
        assertEquals(0L, currentTime)
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aLinkThatDropsClosesTheClient() = runTest {
        startRead()
        disconnected()
        runCurrent()
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aReadThatTimesOutClosesTheClient() = runTest {
        startRead()
        advanceTimeBy(BatteryReader.READ_TIMEOUT_MS + 1L)
        runCurrent()
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aReadCancelledFromOutsideClosesTheClient() = runTest {
        val read = startRead()
        read.cancel()
        runCurrent()
        assertTrue(read.isCancelled)
        assertTrue(shadowOf(gatt).isClosed)
    }

    @Test
    fun aLinkThatDropsBeforeConnectGattReturnsStillClosesTheClient() = runTest {
        startRead(beforeReturn = { disconnected() })
        runCurrent()
        assertNull(shown())
        assertTrue(shadowOf(gatt).isClosed)
    }

    private companion object {
        const val RADAR = "AA:BB:CC:DD:EE:01"
    }
}
