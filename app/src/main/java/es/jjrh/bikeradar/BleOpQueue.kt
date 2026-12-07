// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Single-inflight GATT operation queue.
 *
 * All GATT operations (CCCD writes, reads, writes, MTU) must go through this
 * queue because Android's Bluetooth stack processes at most one GATT operation
 * at a time per connection - firing two concurrently results in one silently
 * dropped. The queue serialises callers: each op blocks until its GATT callback
 * fires (or the per-op timeout expires).
 *
 * Usage:
 *   val q = BleOpQueue()
 *   scope.launch { q.run() }             // start the consumer coroutine
 *   val ok = q.writeCccd(gatt, char)
 *   val bytes = q.read(gatt, char)
 *   q.cancel()                           // shut down on disconnect
 *
 * The consumer processes one op at a time. Each op submits its Android call
 * immediately, then suspends on a [CompletableDeferred] that the matching
 * GATT callback completes. On timeout the op returns null/false and the next
 * op is processed.
 *
 * A call that throws does not stop the queue: it fails its op at once with
 * that op's ordinary failure value, the enable inside [writeCccd] included
 * (`everyOpWhoseSubmitThrowsFailsWithItsOrdinaryValueAndTheHookHearsTheFirst`,
 * `aSubscribeWhoseNotificationEnableThrowsFails`). IllegalArgumentException
 * is caught on purpose: AOSP's BluetoothGatt throws it client-side, before it
 * marks the client busy (`aWriteThatThrowsIllegalArgumentLeavesTheClientFree`).
 * A read, write or descriptor write that the Bluetooth service refuses by
 * throwing (a SecurityException, say) leaves the client busy on Android, so
 * later ops on that connection fail until it reconnects; a binder failure
 * frees the client before anything is thrown. Notifications go on
 * (`aReadWhoseSubmitThrowsFailsAtOnceAndTheNextOpFailsOnTheBusyClient`).
 * [onSubmitThrew] hears the first such throw on this queue, with the kind of
 * op, one queue being one connection; [onEachSubmitThrow] hears every one,
 * after it (`CameraLightLinkControllerHarnessTest.aThrowAfterOneTheHandshakeToleratedStillEndsTheLink`);
 * [anySubmitThrew] says whether one did.
 */
class BleOpQueue(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val onSubmitThrew: (kind: String, Throwable) -> Unit = { _, _ -> },
    private val onEachSubmitThrow: () -> Unit = {},
) {

    private sealed class Op {
        abstract val result: CompletableDeferred<*>

        data class CccdWrite(
            val gatt: BluetoothGatt,
            val descriptor: BluetoothGattDescriptor,
            val value: ByteArray,
            override val result: CompletableDeferred<Boolean> = CompletableDeferred(),
        ) : Op()

        data class Read(
            val gatt: BluetoothGatt,
            val char: BluetoothGattCharacteristic,
            override val result: CompletableDeferred<ByteArray?> = CompletableDeferred(),
        ) : Op()

        data class Write(
            val gatt: BluetoothGatt,
            val char: BluetoothGattCharacteristic,
            val bytes: ByteArray,
            val noResponse: Boolean,
            override val result: CompletableDeferred<Boolean> = CompletableDeferred(),
        ) : Op()

        data class Mtu(
            val gatt: BluetoothGatt,
            val mtu: Int,
            override val result: CompletableDeferred<Int> = CompletableDeferred(),
        ) : Op()
    }

    private val channel = Channel<Op>(Channel.UNLIMITED)

    // Pending op currently in flight — completed by GATT callbacks.
    @Volatile private var pending: Op? = null

    private val threw = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Whether any call on this queue's connection has thrown. */
    val anySubmitThrew: Boolean get() = threw.get()

    private fun submitThrew(kind: String, e: Exception) {
        Log.w(TAG, "GATT $kind threw ${e.className()}")
        if (threw.compareAndSet(false, true)) onSubmitThrew(kind, e)
        onEachSubmitThrow()
    }

    // ── consumer ──────────────────────────────────────────────────────────────

    suspend fun run() {
        for (op in channel) {
            pending = op
            @Suppress("UNCHECKED_CAST")
            val noResult = withTimeoutOrNull(timeoutMs) {
                dispatch(op)
                (op.result as CompletableDeferred<Any?>).await()
            } == null
            if (noResult) {
                Log.w(TAG, "BleOpQueue op failed or timed out: $op")
                completeAny(op, timedOut = true)
            }
            pending = null
        }
    }

    /**
     * Tear the queue down on disconnect.
     *
     * Only the IN-FLIGHT op is completed. Ops still buffered stay in the
     * closed channel: [run] goes on taking them, against the dead GATT, until
     * none is left or its own job is cancelled, and one it never reaches is
     * never completed, so a caller awaiting it waits until something else
     * cancels it. A caller in the link's own jobs is cancelled by the same
     * teardown; one outside them needs its own timeout, as a granted app's
     * light write has (`RadarLinkController.writeLightForGrantedApp`). The
     * debug probe runs on the service's scope with none, so a probe op left
     * buffered waits until the service stops.
     */
    fun cancel() {
        channel.close()
        pending?.let { completeAny(it, timedOut = true) }
        pending = null
    }

    // ── enqueuers (called from coroutines that need the result) ───────────────

    /**
     * Enqueue fail-soft. [cancel] (the disconnect callback) races the
     * enqueuers: a handshake coroutine can reach its next op after the
     * channel is already closed, and `Channel.send` on a closed channel
     * THROWS [kotlinx.coroutines.channels.ClosedSendChannelException] -
     * uncaught, that kills the process (seen in the field: a camera link
     * that disconnected two seconds after connecting, mid-handshake). The
     * channel is UNLIMITED, so `trySend` only ever fails when closed;
     * failure here means "link torn down", and the op reports its ordinary
     * failure value so the caller aborts the same way it would on any
     * failed GATT op.
     */
    private fun enqueue(op: Op): Boolean = channel.trySend(op).isSuccess

    // GATT ops require BLUETOOTH_CONNECT; the queue only runs against a live
    // connection the service opened after the permission was granted.
    @SuppressLint("MissingPermission")
    suspend fun writeCccd(gatt: BluetoothGatt, char: BluetoothGattCharacteristic): Boolean {
        try {
            gatt.setCharacteristicNotification(char, true)
        } catch (e: Exception) {
            submitThrew("notify enable", e)
            return false
        }
        val desc = char.getDescriptor(Uuids.CCCD) ?: return false
        val value = if (char.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        val op = Op.CccdWrite(gatt, desc, value)
        if (!enqueue(op)) return false
        return op.result.await()
    }

    @SuppressLint("MissingPermission")
    suspend fun read(gatt: BluetoothGatt, char: BluetoothGattCharacteristic): ByteArray? {
        val op = Op.Read(gatt, char)
        if (!enqueue(op)) return null
        return op.result.await()
    }

    @SuppressLint("MissingPermission")
    suspend fun write(
        gatt: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        bytes: ByteArray,
        noResponse: Boolean = false,
    ): Boolean {
        val op = Op.Write(gatt, char, bytes, noResponse)
        if (!enqueue(op)) return false
        return op.result.await()
    }

    @SuppressLint("MissingPermission")
    suspend fun requestMtu(gatt: BluetoothGatt, mtu: Int): Int {
        val op = Op.Mtu(gatt, mtu)
        if (!enqueue(op)) return -1
        return op.result.await()
    }

    // ── GATT callback completers (call from BluetoothGattCallback) ────────────

    fun onDescriptorWrite(descriptor: BluetoothGattDescriptor, status: Int) {
        val op = pending as? Op.CccdWrite ?: return
        // Every CCCD has the same UUID, so the UUID of the characteristic it
        // belongs to is what tells one subscribe's answer from another's
        // (`anotherCharacteristicsSubscribeAnswerDoesNotCompleteThisOne`).
        // Android passes the descriptor from the discovered table, whose
        // parent is always set (AOSP `BluetoothGatt.getDescriptorById`,
        // Android 12-16); no test here can show that.
        if (op.descriptor.uuid == descriptor.uuid &&
            op.descriptor.characteristic?.uuid == descriptor.characteristic?.uuid
        ) {
            op.result.complete(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    fun onCharacteristicRead(char: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        val op = pending as? Op.Read ?: return
        if (op.char.uuid == char.uuid) {
            op.result.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }
    }

    fun onCharacteristicWrite(char: BluetoothGattCharacteristic, status: Int) {
        val op = pending as? Op.Write ?: return
        if (op.char.uuid == char.uuid) {
            op.result.complete(status == BluetoothGatt.GATT_SUCCESS)
        }
    }

    fun onMtuChanged(mtu: Int, status: Int) {
        val op = pending as? Op.Mtu ?: return
        op.result.complete(if (status == BluetoothGatt.GATT_SUCCESS) mtu else -1)
    }

    // ── private ───────────────────────────────────────────────────────────────

    /**
     * The synchronous Android GATT-submit calls (writeDescriptor,
     * readCharacteristic, writeCharacteristic, requestMtu) sometimes fail
     * transiently when the stack is briefly busy with internal housekeeping
     * - the legacy calls return false, and the API 33+ write overloads
     * return a non-SUCCESS status. [retrySubmit] normalises both to a
     * Boolean and retries a few times with a small gap, recovering the op
     * without bubbling a spurious failure to the caller. Only after
     * [SUBMIT_RETRY_ATTEMPTS] consecutive failures do we complete the op as
     * failed; a call that throws fails it at once.
     */
    @SuppressLint("MissingPermission")
    private suspend fun dispatch(op: Op) {
        when (op) {
            is Op.CccdWrite -> {
                val ok = retrySubmit("descriptor write") {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        op.gatt.writeDescriptor(op.descriptor, op.value) ==
                            BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        op.descriptor.value = op.value
                        @Suppress("DEPRECATION")
                        op.gatt.writeDescriptor(op.descriptor)
                    }
                }
                if (!ok) {
                    // Distinguishes a rejected/non-SUCCESS submit from a
                    // GATT-callback timeout (handled in completeAny) when
                    // reading the capture log after a handshake abort.
                    Log.w(TAG, "CCCD descriptor write not submitted")
                    op.result.complete(false)
                }
            }
            is Op.Read -> {
                val ok = retrySubmit("read") { op.gatt.readCharacteristic(op.char) }
                if (!ok) op.result.complete(null)
            }
            is Op.Write -> {
                val ok = retrySubmit("write") {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val type = if (op.noResponse) {
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        } else {
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        }
                        op.gatt.writeCharacteristic(op.char, op.bytes, type) ==
                            BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        op.char.writeType = if (op.noResponse) {
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        } else {
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        }
                        @Suppress("DEPRECATION")
                        op.char.value = op.bytes
                        @Suppress("DEPRECATION")
                        op.gatt.writeCharacteristic(op.char)
                    }
                }
                if (!ok) op.result.complete(false)
            }
            is Op.Mtu -> {
                val ok = retrySubmit("MTU") { op.gatt.requestMtu(op.mtu) }
                if (!ok) op.result.complete(-1)
            }
        }
    }

    internal suspend fun retrySubmit(kind: String, submit: () -> Boolean): Boolean {
        repeat(SUBMIT_RETRY_ATTEMPTS) { attempt ->
            // Nothing suspends inside the try, so no cancellation passes
            // through it. A throw is not retried: unlike a busy stack's
            // false, it repeats.
            val ok = try {
                submit()
            } catch (e: Exception) {
                submitThrew(kind, e)
                return false
            }
            if (ok) return true
            if (attempt < SUBMIT_RETRY_ATTEMPTS - 1) delay(SUBMIT_RETRY_GAP_MS)
        }
        return false
    }

    private fun completeAny(op: Op, timedOut: Boolean) {
        when (op) {
            is Op.CccdWrite -> if (!op.result.isCompleted) op.result.complete(!timedOut)
            is Op.Read -> if (!op.result.isCompleted) op.result.complete(null)
            is Op.Write -> if (!op.result.isCompleted) op.result.complete(!timedOut)
            is Op.Mtu -> if (!op.result.isCompleted) op.result.complete(-1)
        }
    }

    companion object {
        private const val TAG = "BleOpQueue"
        const val DEFAULT_TIMEOUT_MS = 5000L

        // Per-op submit retry: tolerates transient false returns from the
        // Android stack while it is briefly busy. 5 attempts at 50 ms
        // covers the typical 100-200 ms recovery window without unduly
        // blocking the queue.
        private const val SUBMIT_RETRY_ATTEMPTS = 5
        private const val SUBMIT_RETRY_GAP_MS = 50L
    }
}
