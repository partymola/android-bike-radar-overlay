// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import java.util.UUID

/**
 * A GATT whose [calls] throw [exception], as Android's do once Bluetooth
 * connect is refused; only on the characteristics in [on] when it is not empty.
 *
 * As AOSP's BluetoothGatt (Android 14 and 16): a read, write or descriptor
 * write marks the client busy before its binder call, and a SecurityException
 * from that call leaves it busy, so those calls then answer false or
 * `ERROR_GATT_WRITE_REQUEST_BUSY` for the rest of this client's life. An
 * IllegalArgumentException is thrown before that mark, busy or not. The MTU
 * request and the notification enable never touch it.
 */
@Implements(BluetoothGatt::class)
class ThrowingGatt : ShadowBluetoothGatt() {
    enum class Call { READ, WRITE, DESCRIPTOR, MTU, NOTIFY }

    private var busy = false

    private fun thrown(call: Call, uuid: UUID?): Exception? = if (call in calls && (on.isEmpty() || uuid in on)) exception() else null

    private fun maybeThrow(call: Call, uuid: UUID?) {
        thrown(call, uuid)?.let { throw it }
    }

    private fun <T> busyable(call: Call, uuid: UUID?, whileBusy: T, submit: () -> T): T {
        val e = thrown(call, uuid)
        if (e is IllegalArgumentException) throw e
        if (busy) return whileBusy
        if (e != null) {
            if (e is SecurityException) busy = true
            throw e
        }
        return submit()
    }

    @Implementation
    override fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean = busyable(Call.READ, characteristic.uuid, false) { super.readCharacteristic(characteristic) }

    @Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean = busyable(Call.WRITE, characteristic.uuid, false) { super.writeCharacteristic(characteristic) }

    @Implementation
    override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int = busyable(Call.WRITE, characteristic.uuid, BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY) {
        super.writeCharacteristic(characteristic, value, writeType)
    }

    @Implementation
    override fun writeDescriptor(descriptor: BluetoothGattDescriptor): Boolean = busyable(Call.DESCRIPTOR, descriptor.characteristic?.uuid, false) { super.writeDescriptor(descriptor) }

    @Implementation
    override fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray): Int = busyable(Call.DESCRIPTOR, descriptor.characteristic?.uuid, BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY) {
        super.writeDescriptor(descriptor, value)
    }

    @Implementation
    override fun requestMtu(mtu: Int): Boolean {
        maybeThrow(Call.MTU, null)
        return super.requestMtu(mtu)
    }

    @Implementation
    override fun setCharacteristicNotification(characteristic: BluetoothGattCharacteristic, enable: Boolean): Boolean {
        maybeThrow(Call.NOTIFY, characteristic.uuid)
        return super.setCharacteristicNotification(characteristic, enable)
    }

    companion object {
        @Volatile var calls: Set<Call> = emptySet()

        @Volatile var on: Set<UUID> = emptySet()

        @Volatile var exception: () -> Exception = { SecurityException("needs BLUETOOTH_CONNECT") }

        fun reset() {
            calls = emptySet()
            on = emptySet()
            exception = { SecurityException("needs BLUETOOTH_CONNECT") }
        }
    }
}

/**
 * Robolectric harness for the live [BleOpQueue] consumer.
 *
 * These tests decide when each answer arrives, so they drive the queue
 * explicitly: the consumer runs in a background coroutine under [runTest]
 * virtual time, [runCurrent] lets the enqueued op reach its pending state
 * (without advancing past the op timeout), and the matching completer is
 * called by hand.
 *
 * The test registers a no-op [BluetoothGattCallback] so the shadow's
 * non-null-callback guards pass; the shadow's own synchronous auto-fired
 * callbacks land on that no-op and are discarded - the queue only advances
 * when a test calls a completer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BleOpQueueHarnessTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private val noopCallback = object : BluetoothGattCallback() {}

    /** A connected real GATT with a registered no-op callback. */
    @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
    private fun connectedGatt(): BluetoothGatt {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val device = manager.adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val gatt = device.connectGatt(context, false, noopCallback)
        return gatt
    }

    private fun charWith(uuid: UUID, properties: Int, withCccd: Boolean = false): BluetoothGattCharacteristic {
        val ch = BluetoothGattCharacteristic(
            uuid,
            properties,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        if (withCccd) {
            ch.addDescriptor(
                BluetoothGattDescriptor(
                    Uuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
        }
        return ch
    }

    /** Registers a single-characteristic service on the gatt and returns the char. */
    private fun serviceWithChar(
        gatt: BluetoothGatt,
        svcUuid: UUID,
        char: BluetoothGattCharacteristic,
    ): BluetoothGattCharacteristic {
        val svc = BluetoothGattService(svcUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(char)
        shadowOf(gatt).addDiscoverableService(svc)
        gatt.discoverServices()
        return gatt.getService(svcUuid).getCharacteristic(char.uuid)
    }

    // ── write ────────────────────────────────────────────────────────────────

    @Test fun writeCompletesTrueOnSuccess() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.write(gatt, char, byteArrayOf(0x01, 0x02), noResponse = true) }
        runCurrent()
        queue.onCharacteristicWrite(char, BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertTrue("write must report success when callback returns GATT_SUCCESS", deferred.await())
        queue.cancel()
    }

    @Test fun writeCompletesFalseOnGattError() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.write(gatt, char, byteArrayOf(0x01), noResponse = false) }
        runCurrent()
        queue.onCharacteristicWrite(char, BluetoothGatt.GATT_FAILURE)
        runCurrent()

        assertFalse("non-SUCCESS status must complete the write as false", deferred.await())
        queue.cancel()
    }

    @Test fun writeCallbackForWrongCharIsIgnored() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.write(gatt, char, byteArrayOf(0x01), noResponse = true) }
        runCurrent()

        // A callback for a different characteristic UUID must not complete the op.
        val otherChar = charWith(UUID.fromString("6a4e9999-667b-11e3-949a-0800200c9a66"), BluetoothGattCharacteristic.PROPERTY_WRITE)
        queue.onCharacteristicWrite(otherChar, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse("op must still be pending after a mismatched callback", deferred.isCompleted)

        // The correct callback then completes it.
        queue.onCharacteristicWrite(char, BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertTrue(deferred.await())
        queue.cancel()
    }

    // ── read ─────────────────────────────────────────────────────────────────

    @Test fun readCompletesWithValueOnSuccess() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_BATTERY,
            charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.read(gatt, char) }
        runCurrent()
        queue.onCharacteristicRead(char, byteArrayOf(0x55), BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertArrayEqualsByteArray(byteArrayOf(0x55), deferred.await())
        queue.cancel()
    }

    @Test fun readCompletesNullOnGattError() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_BATTERY,
            charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.read(gatt, char) }
        runCurrent()
        queue.onCharacteristicRead(char, byteArrayOf(0x55), BluetoothGatt.GATT_FAILURE)
        runCurrent()

        assertNull("read must complete null on a non-SUCCESS status", deferred.await())
        queue.cancel()
    }

    @Test fun readCallbackForWrongCharIsIgnored() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_BATTERY,
            charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.read(gatt, char) }
        runCurrent()
        val otherChar = charWith(Uuids.DIS_MODEL_NUMBER, BluetoothGattCharacteristic.PROPERTY_READ)
        queue.onCharacteristicRead(otherChar, byteArrayOf(0x11), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse(deferred.isCompleted)

        queue.onCharacteristicRead(char, byteArrayOf(0x22), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertArrayEqualsByteArray(byteArrayOf(0x22), deferred.await())
        queue.cancel()
    }

    // ── CCCD write ─────────────────────────────────────────────────────────────

    @Test fun writeCccdCompletesTrueOnSuccess() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.writeCccd(gatt, char) }
        runCurrent()
        val cccd = char.getDescriptor(Uuids.CCCD)
        queue.onDescriptorWrite(cccd, BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertTrue(deferred.await())
        queue.cancel()
    }

    @Test fun writeCccdReturnsFalseWhenNoCccdDescriptor() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        // Characteristic without a CCCD descriptor: writeCccd short-circuits false
        // before ever enqueuing an op.
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = false),
        )
        backgroundScope.launch { queue.run() }

        val result = queue.writeCccd(gatt, char)
        assertFalse("a missing CCCD descriptor must short-circuit to false", result)
        queue.cancel()
    }

    @Test fun descriptorCallbackForWrongUuidIsIgnored() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        // Another descriptor on the SAME characteristic, so only the
        // descriptor's own UUID can reject its answer.
        val otherUuid = UUID.fromString("00002903-0000-1000-8000-00805f9b34fb")
        val withOther = charWith(Uuids.HANDSHAKE_RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true)
        withOther.addDescriptor(BluetoothGattDescriptor(otherUuid, BluetoothGattDescriptor.PERMISSION_WRITE))
        val char = serviceWithChar(gatt, Uuids.SVC_CONFIG, withOther)
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.writeCccd(gatt, char) }
        runCurrent()
        queue.onDescriptorWrite(char.getDescriptor(otherUuid), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse(deferred.isCompleted)

        queue.onDescriptorWrite(char.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertTrue(deferred.await())
        queue.cancel()
    }

    @Test fun anotherCharacteristicsSubscribeAnswerDoesNotCompleteThisOne() = runTest {
        // Every CCCD has the same UUID, so the answer has to be told apart by
        // the characteristic it belongs to.
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val svc = BluetoothGattService(Uuids.SVC_CONTROL, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(charWith(Uuids.SETTINGS_12, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true))
        svc.addCharacteristic(charWith(Uuids.SETTINGS_14, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true))
        shadowOf(gatt).addDiscoverableService(svc)
        gatt.discoverServices()
        val settings = gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_12)
        val lightState = gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_14)
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.writeCccd(gatt, settings) }
        runCurrent()
        queue.onDescriptorWrite(lightState.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertFalse("the light-state subscribe's answer must not complete the settings one", deferred.isCompleted)

        queue.onDescriptorWrite(settings.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertTrue("its own answer completes it", deferred.isCompleted && deferred.await())
        queue.cancel()
    }

    // ── MTU ──────────────────────────────────────────────────────────────────

    @Test fun requestMtuCompletesWithMtuOnSuccess() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.requestMtu(gatt, 247) }
        runCurrent()
        queue.onMtuChanged(247, BluetoothGatt.GATT_SUCCESS)
        runCurrent()

        assertEquals(247, deferred.await())
        queue.cancel()
    }

    @Test fun requestMtuCompletesMinusOneOnError() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.requestMtu(gatt, 247) }
        runCurrent()
        queue.onMtuChanged(247, BluetoothGatt.GATT_FAILURE)
        runCurrent()

        assertEquals("a non-SUCCESS MTU status must complete as -1", -1, deferred.await())
        queue.cancel()
    }

    // ── timeout ────────────────────────────────────────────────────────────────

    @Test fun writeTimesOutToFalseWhenCallbackNeverArrives() = runTest {
        val queue = BleOpQueue(timeoutMs = 1_000)
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE),
        )
        backgroundScope.launch { queue.run() }

        // Never call the completer: withTimeoutOrNull must fire and complete false.
        val result = queue.write(gatt, char, byteArrayOf(0x01), noResponse = false)
        assertFalse("an unanswered write must time out to false", result)
        queue.cancel()
    }

    @Test fun readTimesOutToNullWhenCallbackNeverArrives() = runTest {
        val queue = BleOpQueue(timeoutMs = 1_000)
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_BATTERY,
            charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        backgroundScope.launch { queue.run() }

        val result = queue.read(gatt, char)
        assertNull("an unanswered read must time out to null", result)
        queue.cancel()
    }

    @Test fun mtuTimesOutToMinusOneWhenCallbackNeverArrives() = runTest {
        val queue = BleOpQueue(timeoutMs = 1_000)
        val gatt = connectedGatt()
        backgroundScope.launch { queue.run() }

        val result = queue.requestMtu(gatt, 247)
        assertEquals("an unanswered MTU request must time out to -1", -1, result)
        queue.cancel()
    }

    // ── cancel ───────────────────────────────────────────────────────────────

    @Test fun cancelCompletesPendingWriteAsFalse() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.write(gatt, char, byteArrayOf(0x01), noResponse = false) }
        runCurrent()
        assertFalse("op must be in flight before cancel", deferred.isCompleted)

        queue.cancel()
        runCurrent()
        assertFalse("cancel must complete the pending write as false", deferred.await())
    }

    @Test fun cancelCompletesPendingReadAsNull() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_BATTERY,
            charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.read(gatt, char) }
        runCurrent()
        queue.cancel()
        runCurrent()
        assertNull("cancel must complete the pending read as null", deferred.await())
    }

    @Test fun cancelCompletesPendingMtuAsMinusOne() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.requestMtu(gatt, 247) }
        runCurrent()
        queue.cancel()
        runCurrent()
        assertEquals("cancel must complete the pending MTU as -1", -1, deferred.await())
    }

    @Test fun cancelCompletesPendingCccdAsFalse() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
        )
        backgroundScope.launch { queue.run() }

        val deferred = async { queue.writeCccd(gatt, char) }
        runCurrent()
        queue.cancel()
        runCurrent()
        assertFalse("cancel must complete the pending CCCD write as false", deferred.await())
    }

    // ── enqueue after cancel ──────────────────────────────────────────────────
    // The field crash this pins: the disconnect callback cancels the queue
    // while a handshake coroutine is still between ops; its next enqueue used
    // to hit Channel.send on a closed channel, whose
    // ClosedSendChannelException killed the process. Every enqueuer must
    // instead report its ordinary failure value.

    @Test fun writeAfterCancelFailsSoftInsteadOfThrowing() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE),
        )
        backgroundScope.launch { queue.run() }
        queue.cancel()

        val result = queue.write(gatt, char, byteArrayOf(0x01), noResponse = true)
        assertFalse("a write enqueued after cancel must return false, not throw", result)
    }

    @Test fun readAfterCancelFailsSoftInsteadOfThrowing() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_BATTERY,
            charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        backgroundScope.launch { queue.run() }
        queue.cancel()

        assertNull("a read enqueued after cancel must return null, not throw", queue.read(gatt, char))
    }

    @Test fun writeCccdAfterCancelFailsSoftInsteadOfThrowing() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        val char = serviceWithChar(
            gatt,
            Uuids.SVC_CONFIG,
            charWith(Uuids.HANDSHAKE_RX, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
        )
        backgroundScope.launch { queue.run() }
        queue.cancel()

        assertFalse("a CCCD write enqueued after cancel must return false, not throw", queue.writeCccd(gatt, char))
    }

    @Test fun requestMtuAfterCancelFailsSoftInsteadOfThrowing() = runTest {
        val queue = BleOpQueue()
        val gatt = connectedGatt()
        backgroundScope.launch { queue.run() }
        queue.cancel()

        assertEquals("an MTU request enqueued after cancel must return -1, not throw", -1, queue.requestMtu(gatt, 247))
    }

    // ── a submit that throws ──────────────────────────────────────────────────

    @After fun resetThrowingGatt() = ThrowingGatt.reset()

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aReadWhoseSubmitThrowsFailsAtOnceAndTheNextOpFailsOnTheBusyClient() = runTest {
        // As on Android: the throw leaves the client busy, so the next op is
        // refused at submit and fails with its ordinary value once its
        // retries run out, 4 gaps of 50 ms, with the queue going on.
        val heard = mutableListOf<String>()
        val queue = BleOpQueue(onSubmitThrew = { kind, e -> heard += "$kind ${e.javaClass.simpleName}" })
        val gatt = connectedGatt()
        val battery = serviceWithChar(gatt, Uuids.SVC_BATTERY, charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ))
        val tx = serviceWithChar(gatt, Uuids.SVC_CONFIG, charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE))
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.READ)
        backgroundScope.launch { queue.run() }

        val read = async { queue.read(gatt, battery) }
        val write = async { queue.write(gatt, tx, byteArrayOf(0x01)) }
        runCurrent()
        assertTrue("the read must fail at once, not be retried", read.isCompleted)
        assertNull(read.await())
        assertEquals(0L, testScheduler.currentTime)
        assertFalse("the busy client refuses the write", write.await())
        assertEquals(200L, testScheduler.currentTime)
        assertEquals(listOf("read SecurityException"), heard)
        assertTrue(queue.anySubmitThrew)
        queue.cancel()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun everyOpWhoseSubmitThrowsFailsWithItsOrdinaryValueAndTheHookHearsTheFirst() = runTest {
        // A client each, so no op meets one an earlier throw left busy.
        val heard = mutableListOf<String>()
        val queue = BleOpQueue(onSubmitThrew = { kind, e -> heard += "$kind ${e.javaClass.simpleName}" })
        val writeGatt = connectedGatt()
        val tx = serviceWithChar(writeGatt, Uuids.SVC_CONFIG, charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE))
        val cccdGatt = connectedGatt()
        val rx = serviceWithChar(cccdGatt, Uuids.SVC_CONTROL, charWith(Uuids.SETTINGS_14, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true))
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE, ThrowingGatt.Call.DESCRIPTOR, ThrowingGatt.Call.MTU)
        backgroundScope.launch { queue.run() }

        assertFalse(queue.write(writeGatt, tx, byteArrayOf(0x01)))
        assertFalse(queue.writeCccd(cccdGatt, rx))
        assertEquals(-1, queue.requestMtu(connectedGatt(), 247))
        assertEquals(0L, testScheduler.currentTime)
        assertEquals("once per queue", listOf("write SecurityException"), heard)
        queue.cancel()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun eachKindOfOpIsNamedWhenItThrowsFirst() = runTest {
        for ((call, kind) in listOf(ThrowingGatt.Call.READ to "read", ThrowingGatt.Call.DESCRIPTOR to "descriptor write", ThrowingGatt.Call.MTU to "MTU")) {
            val heard = mutableListOf<String>()
            val queue = BleOpQueue(onSubmitThrew = { k, _ -> heard += k })
            val gatt = connectedGatt()
            val battery = serviceWithChar(gatt, Uuids.SVC_BATTERY, charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ))
            val rx = serviceWithChar(gatt, Uuids.SVC_CONTROL, charWith(Uuids.SETTINGS_14, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true))
            ThrowingGatt.calls = setOf(call)
            val consumer = backgroundScope.launch { queue.run() }
            when (call) {
                ThrowingGatt.Call.READ -> queue.read(gatt, battery)
                ThrowingGatt.Call.DESCRIPTOR -> queue.writeCccd(gatt, rx)
                else -> queue.requestMtu(gatt, 247)
            }
            assertEquals(listOf(kind), heard)
            queue.cancel()
            consumer.cancel()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aWriteThatThrowsIllegalArgumentLeavesTheClientFree() = runTest {
        // AOSP throws it before marking the client busy, so the next op goes out.
        val heard = mutableListOf<String>()
        val queue = BleOpQueue(onSubmitThrew = { kind, e -> heard += "$kind ${e.javaClass.simpleName}" })
        val gatt = connectedGatt()
        val battery = serviceWithChar(gatt, Uuids.SVC_BATTERY, charWith(Uuids.CHAR_BATTERY, BluetoothGattCharacteristic.PROPERTY_READ))
        val tx = serviceWithChar(gatt, Uuids.SVC_CONFIG, charWith(Uuids.HANDSHAKE_TX, BluetoothGattCharacteristic.PROPERTY_WRITE))
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
        ThrowingGatt.exception = { IllegalArgumentException("Service must have a non-null device") }
        backgroundScope.launch { queue.run() }

        val write = async { queue.write(gatt, tx, byteArrayOf(0x01)) }
        val read = async { queue.read(gatt, battery) }
        runCurrent()
        assertFalse(write.await())
        assertEquals(0L, testScheduler.currentTime)
        queue.onCharacteristicRead(battery, byteArrayOf(0x55), BluetoothGatt.GATT_SUCCESS)
        runCurrent()
        assertArrayEqualsByteArray(byteArrayOf(0x55), read.await())
        assertEquals(listOf("write IllegalArgumentException"), heard)
        queue.cancel()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aSubscribeWhoseNotificationEnableThrowsFails() = runTest {
        val heard = mutableListOf<String>()
        val queue = BleOpQueue(onSubmitThrew = { kind, e -> heard += "$kind ${e.javaClass.simpleName}" })
        val gatt = connectedGatt()
        val rx = serviceWithChar(gatt, Uuids.SVC_CONTROL, charWith(Uuids.SETTINGS_14, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true))
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.NOTIFY)
        backgroundScope.launch { queue.run() }

        assertFalse(queue.writeCccd(gatt, rx))
        assertEquals(listOf("notify enable SecurityException"), heard)
        queue.cancel()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aNotificationEnableThatThrowsAnyExceptionFailsTheSubscribe() = runTest {
        val heard = mutableListOf<String>()
        val queue = BleOpQueue(onSubmitThrew = { kind, e -> heard += "$kind ${e.javaClass.simpleName}" })
        val gatt = connectedGatt()
        val rx = serviceWithChar(gatt, Uuids.SVC_CONTROL, charWith(Uuids.SETTINGS_14, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true))
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.NOTIFY)
        ThrowingGatt.exception = { IllegalStateException("binder gone") }
        backgroundScope.launch { queue.run() }

        assertFalse(queue.writeCccd(gatt, rx))
        assertEquals(listOf("notify enable IllegalStateException"), heard)
        queue.cancel()
    }

    private fun assertArrayEqualsByteArray(expected: ByteArray, actual: ByteArray?) {
        assertTrue(
            "expected ${expected.toHex()} got ${actual?.toHex()}",
            actual != null && actual.contentEquals(expected),
        )
    }
}
