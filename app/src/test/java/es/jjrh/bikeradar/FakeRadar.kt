// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.robolectric.Shadows.shadowOf
import java.util.Collections
import java.util.UUID

/**
 * The radar's side of each connection [RadarLinkController] opens, on
 * Robolectric's `ShadowBluetoothGatt`. Hand [attach] the GATT the controller's
 * `openGatt` seam opened; the radar then plays out on [scope]'s clock.
 *
 * Each connection gets the V2 radar's service table and connects shortly after
 * the open. The shadow answers CCCD writes, the MTU request and reads inside
 * the call that submits them; the table gives every readable characteristic a
 * value so each read is answered. Writes to the setup TX characteristic get the
 * replies the sequence waits for, laid out as PROTOCOL.md's 2811 sample shows
 * them: an `AMV` signature at bytes 7-9, the command's opcode at byte 10 and a
 * session prefix at byte 13, then a device-ID frame led by a byte of 0x80 or
 * more; every other byte of a reply is zero. [v2Frames] stream from the 3204
 * subscribe on, so none lands while the sequence still waits on its replies.
 *
 * The shadow answers `disconnect()` (status 0, while connected) and
 * `discoverServices()` inside the call, on the caller's thread.
 * [disconnectAnswerDelayMs] moves the disconnect's answer later, and
 * [answerHeldDisconnect] delivers a withheld one even after the GATT closed.
 * A closed GATT gets no more frames and no delayed answer, as on Android.
 * Every answer the fake delivers runs whole on the test scheduler's thread,
 * never alongside the loop or the watchdog, so a callback racing the app's
 * teardown on another thread cannot be reached here.
 *
 * The switches below inject faults into the next connection or the current
 * one. A test of them pins how the app answers these stack events; it cannot
 * show that Android or a radar ever produce them.
 */
internal class FakeRadar(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val v2Frames: List<ByteArray> = listOf(target(id = 1, behindM = 5.0, closingMs = 8.0)),
    private val framePeriodMs: Long = 100L,
) {
    init {
        require(v2Frames.isNotEmpty()) { "a V2 stream needs at least one frame" }
    }

    /** How many of the next connections end with status 133 before discovery. */
    @Volatile var connectFailures = 0

    /** False: the service discovery of the connections that follow is never answered. */
    @Volatile var answersDiscovery = true

    /** How long each discovery and each write, subscribe, read and MTU request
     *  takes to be answered; at 0 the shadow answers in the call. */
    @Volatile var discoveryAnswerDelayMs = 0L

    @Volatile var opAnswerDelayMs = 0L

    /** How long after its write a setup reply comes. */
    @Volatile var replyDelayMs = REPLY_DELAY_MS

    /** False: a disconnect the app asks for is not called back; the
     *  connection keeps the answer for [answerHeldDisconnect]. */
    @Volatile var answersDisconnect = true

    /** How long after the app's disconnect its answer comes. An answer still
     *  due when the GATT closes is dropped, as Android drops it. */
    @Volatile var disconnectAnswerDelayMs = 0L

    /** Once set, the next connection to reach this many setup replies drops the
     *  link with [dropStatus] where the next reply would have gone. */
    @Volatile var dropAfterReplies: Int? = null

    @Volatile var dropStatus = 19

    /** True: the radar stops sending V2 frames and the link stays up. */
    @Volatile var silent = false

    /** Every connection opened, in order. */
    val connections: MutableList<Connection> = Collections.synchronizedList(mutableListOf())

    /** When each status-133 disconnect was sent. */
    val failedAt: MutableList<Long> = Collections.synchronizedList(mutableListOf())

    fun attach(gatt: BluetoothGatt) {
        val shadow = shadowOf(gatt)
        val conn = Connection(gatt, shadow.gattCallback, now())
        connections += conn
        shadow.setGattCallback(conn)
        installTable(gatt)
        val fail = connectFailures > 0
        if (fail) connectFailures--
        // After the opener returns: a disconnect delivered inside it reaches the
        // controller before it holds the GATT, so nothing would close it.
        scope.launch {
            delay(CONNECT_DELAY_MS)
            if (fail) {
                failedAt += now()
                conn.app.onConnectionStateChange(gatt, 133, BluetoothProfile.STATE_DISCONNECTED)
            } else {
                shadow.notifyConnection(gatt.device.address)
            }
        }
    }

    /** The radar ends the current link with [status]. */
    fun drop(status: Int) = connections.last().drop(status)

    /** Delivers [conn]'s withheld disconnect answer, even after its GATT
     *  closed: a callback already running on a binder thread as the app
     *  closes can still finish. */
    fun answerHeldDisconnect(conn: Connection) = conn.answerHeld()

    /** One connection: the callback the shadow calls, standing between it and
     *  the controller's own [app] callback. */
    inner class Connection(
        val gatt: BluetoothGatt,
        val app: BluetoothGattCallback,
        val openedAt: Long,
    ) : BluetoothGattCallback() {
        @Volatile var up = false
            private set

        @Volatile var droppedAt: Long? = null
            private set

        /** Every write the app made, as the characteristic's 4-digit tail and the
         *  bytes, and every subscribe as `cccd` and the tail. */
        val writes: MutableList<String> = Collections.synchronizedList(mutableListOf())

        private var replies = 0

        @Volatile private var heldStatus: Int? = null

        private val closed get() = shadowOf(gatt).isClosed

        fun lightWrites() = writes.toList().filter { it.startsWith("2f11 ") }

        /** Only one disconnect per connection reaches the app, as from Android:
         *  the app's teardown calls `disconnect()` again from inside its own
         *  disconnect callback, and the shadow, still connected, answers it too. */
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    up = true
                    app.onConnectionStateChange(g, status, newState)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val delayMs = disconnectAnswerDelayMs
                    when {
                        !up -> {}
                        !answersDisconnect -> if (heldStatus == null) heldStatus = status
                        delayMs > 0 -> scope.launch {
                            delay(delayMs)
                            if (!closed) disconnected(status)
                        }
                        else -> disconnected(status)
                    }
                }
            }
        }

        private fun disconnected(status: Int) {
            if (!up) return
            up = false
            app.onConnectionStateChange(gatt, status, BluetoothProfile.STATE_DISCONNECTED)
        }

        fun answerHeld() {
            val status = heldStatus ?: return
            heldStatus = null
            disconnected(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (answersDiscovery) after(discoveryAnswerDelayMs) { app.onServicesDiscovered(g, status) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            writes += "cccd " + tail(d.characteristic.uuid)
            after(opAnswerDelayMs) {
                app.onDescriptorWrite(g, d, status)
                if (d.characteristic.uuid == Uuids.RADAR_V2) stream()
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = after(opAnswerDelayMs) { app.onCharacteristicRead(g, ch, value, status) }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            val bytes = ch.value ?: ByteArray(0)
            writes += tail(ch.uuid) + " " + bytes.toHex()
            after(opAnswerDelayMs) {
                app.onCharacteristicWrite(g, ch, status)
                if (ch.uuid == Uuids.HANDSHAKE_TX) answerSetup(bytes)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = after(opAnswerDelayMs) { app.onMtuChanged(g, mtu, status) }

        fun drop(status: Int) {
            if (!up) return
            up = false
            droppedAt = now()
            app.onConnectionStateChange(gatt, status, BluetoothProfile.STATE_DISCONNECTED)
        }

        private fun answerSetup(written: ByteArray) {
            val answer = setupReplies(written) ?: return
            val dropAt = dropAfterReplies
            if (dropAt != null && replies >= dropAt) {
                dropAfterReplies = null
                later { drop(dropStatus) }
                return
            }
            replies++
            later { answer.forEach { notify(Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, it) } }
        }

        private fun stream() = scope.launch {
            var i = 0
            while (up && !closed) {
                if (!silent) notify(Uuids.SVC_RADAR, Uuids.RADAR_V2, v2Frames[i++ % v2Frames.size])
                delay(framePeriodMs)
            }
        }

        private fun notify(svc: UUID, ch: UUID, bytes: ByteArray) {
            if (!up || closed) return
            app.onCharacteristicChanged(gatt, gatt.getService(svc).getCharacteristic(ch), bytes)
        }

        private fun later(block: () -> Unit) = after(replyDelayMs, block)

        private fun after(ms: Long, block: () -> Unit) {
            if (ms == 0L) return block()
            scope.launch {
                delay(ms)
                block()
            }
        }
    }

    companion object {
        const val CONNECT_DELAY_MS = 50L
        const val REPLY_DELAY_MS = 20L

        private val AMV = byteArrayOf(0x41, 0x4d, 0x56)
        private const val ENUM_PREFIX = 0x5a
        private const val CMD_PREFIX = 0x3c
        private const val DEVICE_ID_LEAD = 0xc0

        private fun tail(uuid: UUID) = uuid.toString().substring(4, 8)

        /** The frames a setup write is answered with, or null for one the radar
         *  does not answer. The open carries 0x05 at byte 1 and is answered with
         *  0x06 there; a command is answered with 0x01 there and its opcode at
         *  byte 10, and command 0x16 is followed by the device-ID frame. */
        private fun setupReplies(w: ByteArray): List<ByteArray>? {
            if (w.size < 11 || !w.copyOfRange(7, 10).contentEquals(AMV)) return null
            if (w[1].toInt() == 0x05) return listOf(amvReply(kind = 0x06, opcode = 0x00, prefix = 0x00))
            return when (w[10].toInt()) {
                0x04 -> listOf(amvReply(kind = 0x01, opcode = 0x04, prefix = ENUM_PREFIX))
                0x01 -> listOf(amvReply(kind = 0x01, opcode = 0x01, prefix = 0x00))
                0x16 -> listOf(amvReply(kind = 0x01, opcode = 0x16, prefix = CMD_PREFIX), deviceIdFrame())
                else -> null
            }
        }

        private fun amvReply(kind: Int, opcode: Int, prefix: Int) = ByteArray(16).also {
            it[1] = kind.toByte()
            AMV.copyInto(it, 7)
            it[10] = opcode.toByte()
            it[13] = prefix.toByte()
        }

        private fun deviceIdFrame() = ByteArray(24).also { it[0] = DEVICE_ID_LEAD.toByte() }

        /**
         * One V2 target frame as PROTOCOL.md lays it out: a zero header, then
         * the 9-byte struct with [behindM] packed into the 13-bit range field
         * at 0.1 m, the 4.00 m by 1.75 m template size, the closing speed at
         * 0.5 m/s per step and the no-lateral-speed sentinel.
         */
        fun target(id: Int, behindM: Double, closingMs: Double): ByteArray {
            val packed = ((Math.round(behindM * 10).toInt() and 0x1FFF) shl 11)
            return byteArrayOf(
                0x00,
                0x00,
                id.toByte(),
                23,
                packed.toByte(),
                (packed shr 8).toByte(),
                (packed shr 16).toByte(),
                16,
                7,
                Math.round(-closingMs * 2).toInt().toByte(),
                0x80.toByte(),
            )
        }

        private val propWrite = BluetoothGattCharacteristic.PROPERTY_WRITE
        private val propWriteNoResp = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        private val propNotify = BluetoothGattCharacteristic.PROPERTY_NOTIFY
        private val propIndicate = BluetoothGattCharacteristic.PROPERTY_INDICATE
        private val propRead = BluetoothGattCharacteristic.PROPERTY_READ

        private fun char(uuid: UUID, props: Int, cccd: Boolean = false, value: ByteArray? = null): BluetoothGattCharacteristic {
            val ch = BluetoothGattCharacteristic(
                uuid,
                props,
                BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            if (cccd) {
                ch.addDescriptor(
                    BluetoothGattDescriptor(
                        Uuids.CCCD,
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                    ),
                )
            }
            @Suppress("DEPRECATION")
            if (value != null) ch.setValue(value)
            return ch
        }

        private fun installTable(gatt: BluetoothGatt) {
            fun add(svc: UUID, vararg chars: BluetoothGattCharacteristic) {
                val s = BluetoothGattService(svc, BluetoothGattService.SERVICE_TYPE_PRIMARY)
                chars.forEach { s.addCharacteristic(it) }
                shadowOf(gatt).addDiscoverableService(s)
            }
            add(
                Uuids.SVC_CONFIG,
                char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
                char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
            )
            add(
                Uuids.SVC_CONTROL,
                char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true),
                char(Uuids.SETTINGS_14, propNotify, cccd = true),
            )
            add(Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true, value = byteArrayOf(0x64)))
            add(Uuids.SVC_RADAR, char(Uuids.RADAR_V2, propNotify, cccd = true))
            add(
                Uuids.SVC_DIS,
                char(Uuids.DIS_MODEL_NUMBER, propRead, value = "TEST-1".toByteArray()),
                char(Uuids.DIS_FIRMWARE_REV, propRead, value = "1.00".toByteArray()),
                char(Uuids.DIS_SERIAL_NUMBER, propRead, value = "0".toByteArray()),
            )
        }
    }
}
