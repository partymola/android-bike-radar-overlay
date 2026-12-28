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
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowBuild
import java.util.UUID

/**
 * Robolectric harness for [EnablingSequence.runHandshake] - the long AMV write/await
 * orchestration that enables the V2 radar stream and the front-light control.
 *
 * Driving model:
 *  - A forwarding [BluetoothGattCallback] passes the shadow's answers to the
 *    queue: Robolectric's ShadowBluetoothGatt answers characteristic writes,
 *    CCCD writes and the MTU request inside the submit call.
 *  - It does not answer a read of a characteristic holding no value, so a
 *    background driver coroutine answers the reads by hand each virtual tick.
 *    The driver answers every CCCD and the MTU as well; each completer matches
 *    its operation type, and a read or CCCD answer its characteristic too, so
 *    only the pending op resolves.
 *  - Handshake reply frames are pre-loaded into the unlimited `notifies` channel
 *    in await order. Each frame matches only its own `awaitNotify` predicate, so
 *    the sequential awaits each consume their intended frame.
 *
 * The ABORT paths need no notify feed at all (TX missing) or a deliberately
 * starved feed (await times out under virtual time).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class EnablingSequenceHarnessTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun short(c: BluetoothGattCharacteristic) = c.uuid.toString().substring(4, 8)

    /** Records the write type of each characteristic write, which the callback
     *  does not carry. */
    @Implements(BluetoothGatt::class)
    class WriteTypesHeard : ShadowBluetoothGatt() {
        @Implementation
        override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int {
            writeTypes += writeType
            return super.writeCharacteristic(characteristic, value, writeType)
        }

        companion object {
            val writeTypes = mutableListOf<Int>()
        }
    }

    /** Builds a GATT whose callback forwards every completion into [queue],
     *  records each operation it answers into [ops], in order, and then
     *  calls [answered]. */
    @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
    private fun forwardingGatt(
        queue: BleOpQueue,
        ops: MutableList<String> = mutableListOf(),
        answered: () -> Unit = {},
    ): BluetoothGatt {
        fun record(op: String) {
            ops += op
            answered()
        }
        val cb = object : BluetoothGattCallback() {
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, s: Int) {
                record("write ${short(c)} ${shadowOf(g).latestWrittenBytes.toHex()}")
                queue.onCharacteristicWrite(c, s)
            }
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray, s: Int) {
                record("read ${short(c)}")
                queue.onCharacteristicRead(c, v, s)
            }
            override fun onDescriptorWrite(g: BluetoothGatt?, d: BluetoothGattDescriptor, s: Int) {
                // 0100 asks for notifications, 0200 for indications.
                record("subscribe ${short(d.characteristic)} ${d.value.toHex()}")
                queue.onDescriptorWrite(d, s)
            }
            override fun onMtuChanged(g: BluetoothGatt?, m: Int, s: Int) {
                record("mtu $m")
                queue.onMtuChanged(m, s)
            }
        }
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        return manager.adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF").connectGatt(context, false, cb)
    }

    private fun char(uuid: UUID, props: Int, cccd: Boolean = false): BluetoothGattCharacteristic {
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
        return ch
    }

    private fun addService(gatt: BluetoothGatt, svc: UUID, vararg chars: BluetoothGattCharacteristic) {
        val s = BluetoothGattService(svc, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        chars.forEach { s.addCharacteristic(it) }
        shadowOf(gatt).addDiscoverableService(s)
    }

    private val propWrite = BluetoothGattCharacteristic.PROPERTY_WRITE
    private val propWriteNoResp = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
    private val propNotify = BluetoothGattCharacteristic.PROPERTY_NOTIFY
    private val propIndicate = BluetoothGattCharacteristic.PROPERTY_INDICATE
    private val propRead = BluetoothGattCharacteristic.PROPERTY_READ

    /** Installs the full rear-radar service map. */
    private fun setUpRadarServices(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_CONTROL, char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true))
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        addService(
            gatt,
            Uuids.SVC_RADAR,
            char(Uuids.RADAR_V2, propNotify, cccd = true),
        )
        addService(
            gatt,
            Uuids.SVC_DIS,
            char(Uuids.DIS_MODEL_NUMBER, propRead),
            char(Uuids.DIS_FIRMWARE_REV, propRead),
            char(Uuids.DIS_SERIAL_NUMBER, propRead),
        )
        gatt.discoverServices()
    }

    /** Installs the front-camera/light service map (TX=2820, RX=2810). */
    private fun setUpFrontCameraServices(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.CHAR_2820, propWriteNoResp or propWrite),
            char(Uuids.CHAR_2810, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_CONTROL, char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true))
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        gatt.discoverServices()
    }

    /**
     * Background driver: answers the reads the shadow leaves unanswered, and
     * every CCCD and the MTU besides. Loops on virtual time until cancelled.
     * Completers no-op when the pending op's type or characteristic does not
     * match, so calling them all is safe.
     */
    private fun TestScope.startDriver(queue: BleOpQueue, gatt: BluetoothGatt, radar: Boolean) {
        backgroundScope.launch {
            while (isActive) {
                queue.onMtuChanged(247, BluetoothGatt.GATT_SUCCESS)
                gatt.getService(Uuids.SVC_CONFIG)?.getCharacteristic(Uuids.HANDSHAKE_RX)
                    ?.let { queue.onDescriptorWrite(it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS) }
                gatt.getService(Uuids.SVC_CONFIG)?.getCharacteristic(Uuids.CHAR_2810)
                    ?.let { queue.onDescriptorWrite(it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS) }
                gatt.getService(Uuids.SVC_CONTROL)?.getCharacteristic(Uuids.SETTINGS_ACK)
                    ?.let { queue.onDescriptorWrite(it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS) }
                gatt.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY)?.let {
                    queue.onCharacteristicRead(it, byteArrayOf(0x64), BluetoothGatt.GATT_SUCCESS)
                    queue.onDescriptorWrite(it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
                }
                if (radar) {
                    gatt.getService(Uuids.SVC_RADAR)?.getCharacteristic(Uuids.RADAR_V2)
                        ?.let { queue.onDescriptorWrite(it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS) }
                    gatt.getService(Uuids.SVC_DIS)?.let { dis ->
                        listOf(Uuids.DIS_MODEL_NUMBER, Uuids.DIS_FIRMWARE_REV, Uuids.DIS_SERIAL_NUMBER).forEach { u ->
                            dis.getCharacteristic(u)?.let { queue.onCharacteristicRead(it, byteArrayOf(0x00), BluetoothGatt.GATT_SUCCESS) }
                        }
                    }
                }
                delay(10)
            }
        }
    }

    private fun frame(hex: String) = hex.hexToBytes()

    // ── ABORT: TX characteristic missing ───────────────────────────────────────

    @Test fun abortsWhenTxCharMissing() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        // SVC_CONFIG exists but has no HANDSHAKE_TX: immediate abort, no ops.
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.HANDSHAKE_RX, propNotify, cccd = true))
        gatt.discoverServices()
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) { log += it }

        assertEquals("missing TX characteristic must abort", "tx-char-missing", abort)
        assertTrue("abort must be logged", log.any { it.contains("TX characteristic not found") })
        queue.cancel()
    }

    /**
     * The TX characteristic is present but its reply channel cannot be
     * subscribed. Distinct from a missing TX char, and distinct again from the
     * control-service case below: each names a different thing to fix, and the
     * token is all a rider's bug report carries.
     */
    @Test fun abortsAtTheReplyChannelWhenItsCccdIsMissing() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = false),
        )
        gatt.discoverServices()
        // No driver: the CCCD write fails on the absent descriptor without
        // reaching the queue, and the driver would dereference that descriptor.
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        backgroundScope.launch { queue.run() }

        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) {}

        assertEquals("rx-cccd", abort)
        queue.cancel()
    }

    /** Config service complete, no control service at all. */
    @Test fun abortsAtTheControlServiceSubscribeWhenThatServiceIsAbsent() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
        )
        gatt.discoverServices()
        startDriver(queue, gatt, radar = true)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        backgroundScope.launch { queue.run() }

        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) {}

        assertEquals("ack-cccd", abort)
        queue.cancel()
    }

    @Test fun abortsWhenConfigServiceMissing() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        gatt.discoverServices() // no services at all
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        backgroundScope.launch { queue.run() }

        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) {}
        assertEquals("missing config service must abort", "tx-char-missing", abort)
        queue.cancel()
    }

    /**
     * A shape an unknown radar can present: the AMV session runs to completion
     * and only the V2 stream is missing. It must be reported as its own
     * stopping point, because "no config service" and "no V2 characteristic"
     * call for different work and a rider's bundle is all we get to tell them
     * apart.
     */
    @Test fun abortsAtTheV2SubscribeWhenTheRadarServiceHasNoV2Characteristic() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_CONTROL, char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true))
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        // Radar service present, but carrying the legacy stream only.
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V1, propNotify, cccd = true))
        gatt.discoverServices()
        startDriver(queue, gatt, radar = true)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("000600"))
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("0001000000000000000004000040"))
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("0001000000000000000016000000"))
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("80000102030405060708090a0b0c0d0e0f1011121314"))
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = withTimeout(60_000) {
            EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) { log += it }
        }

        assertEquals("v2-cccd", abort)
        assertTrue(
            "the AMV session must have completed before the V2 subscribe; log=$log",
            log.any { it.contains("handshake complete") },
        )
        queue.cancel()
    }

    // ── ABORT: AMV-open reply never arrives ─────────────────────────────────────

    @Test fun abortsWhenAmvOpenReplyTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpRadarServices(gatt)
        startDriver(queue, gatt, radar = true)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        // Feed nothing: the AMV-open await must time out and abort.
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) { log += it }

        assertEquals("amv-open", abort)
        assertTrue("must abort on the AMV open reply", log.any { it.contains("AMV open reply never arrived") })
        queue.cancel()
    }

    // ── ABORT: cmd-04 reply never arrives ───────────────────────────────────────

    @Test fun abortsWhenCmd04ReplyTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpRadarServices(gatt)
        startDriver(queue, gatt, radar = true)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        // Feed only the AMV-open reply; starve cmd-04.
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("000600"))
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) { log += it }

        assertEquals("amv-04", abort)
        assertTrue("must abort on the cmd-04 reply", log.any { it.contains("AMV 04 reply never arrived") })
        queue.cancel()
    }

    // ── ABORT: cmd-16 reply never arrives ───────────────────────────────────────

    @Test fun abortsWhenCmd16ReplyTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpRadarServices(gatt)
        startDriver(queue, gatt, radar = true)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        // Feed open + cmd-04; starve cmd-16.
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("000600"))
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("0001000000000000000004000040"))
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) { log += it }

        assertEquals("amv-16", abort)
        assertTrue("must abort on the cmd-16 reply", log.any { it.contains("AMV 16 reply never arrived") })
        queue.cancel()
    }

    // ── ABORT: later 0x18 toggle frames (FRONT_CAMERA) ──────────────────────────

    @Test fun abortsWhenSecondSubmodeToggleReplyTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpFrontCameraServices(gatt)
        startDriver(queue, gatt, radar = false)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        notifies.trySend(Uuids.CHAR_2810 to frame("000600"))
        notifies.trySend(Uuids.CHAR_2810 to frame("0001000000000000000004000040"))
        // One toggle reply only: frame 1 consumes it, frame 2 starves.
        notifies.trySend(Uuids.CHAR_2810 to frame("0000000000000000414d561800"))
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.FRONT_CAMERA) { log += it }

        assertEquals("submode-2", abort)
        assertTrue("must abort on the second 0x18 toggle frame", log.any { it.contains("0x18 toggle frame 2 reply never arrived") })
        queue.cancel()
    }

    @Test fun abortsWhenThirdSubmodeToggleReplyTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpFrontCameraServices(gatt)
        startDriver(queue, gatt, radar = false)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        notifies.trySend(Uuids.CHAR_2810 to frame("000600"))
        notifies.trySend(Uuids.CHAR_2810 to frame("0001000000000000000004000040"))
        notifies.trySend(Uuids.CHAR_2810 to frame("0000000000000000414d561800"))
        notifies.trySend(Uuids.CHAR_2810 to frame("0000000000000000414d561882"))
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.FRONT_CAMERA) { log += it }

        assertEquals("submode-3", abort)
        assertTrue("must abort on the third 0x18 toggle frame", log.any { it.contains("0x18 toggle frame 3 reply never arrived") })
        queue.cancel()
    }

    // ── ABORT: device-ID frame never arrives (RADAR) ────────────────────────────

    @Test fun abortsWhenDeviceIdFrameTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpRadarServices(gatt)
        startDriver(queue, gatt, radar = true)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("000600"))
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("0001000000000000000004000040"))
        notifies.trySend(Uuids.HANDSHAKE_RX to frame("0001000000000000000016000000"))
        // Starve the device-ID frame.
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.RADAR) { log += it }

        assertEquals("dev-id", abort)
        assertTrue("must abort on the device-ID frame", log.any { it.contains("device-ID frame never arrived") })
        queue.cancel()
    }

    // ── ABORT: 0x18 toggle reply never arrives (FRONT_CAMERA) ────────────────────

    @Test fun abortsWhenSubmodeToggleReplyTimesOut() = runTest {
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue)
        setUpFrontCameraServices(gatt)
        startDriver(queue, gatt, radar = false)
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        // Feed open + cmd-04 on the front-camera RX (2810); starve the 0x18 toggle.
        notifies.trySend(Uuids.CHAR_2810 to frame("000600"))
        notifies.trySend(Uuids.CHAR_2810 to frame("0001000000000000000004000040"))
        backgroundScope.launch { queue.run() }

        val log = mutableListOf<String>()
        val abort = EnablingSequence.runHandshake(gatt, queue, notifies, DeviceVariant.FRONT_CAMERA) { log += it }

        assertEquals("submode-1", abort)
        assertTrue("must abort on the first 0x18 toggle frame", log.any { it.contains("0x18 toggle frame 1 reply never arrived") })
        queue.cancel()
    }

    // ── The whole setup, byte for byte and in order ─────────────────────────────

    /** [ops] in order, and the milliseconds between each and the one before. */
    private data class Setup(val ops: List<String>, val waitsMs: List<Long>)

    /** Every operation of a setup that completes, on a phone made by "Acme",
     *  model "Rocket 7". [replies] are what the device sends, in order. */
    private suspend fun TestScope.setUpOps(variant: DeviceVariant, vararg replies: String): Setup {
        ShadowBuild.setManufacturer("Acme")
        ShadowBuild.setModel("Rocket 7")
        WriteTypesHeard.writeTypes.clear()
        val ops = mutableListOf<String>()
        val atMs = mutableListOf<Long>()
        val queue = BleOpQueue()
        val gatt = forwardingGatt(queue, ops) { atMs += testScheduler.currentTime }
        val radar = variant == DeviceVariant.RADAR
        if (radar) setUpRadarServices(gatt) else setUpFrontCameraServices(gatt)
        // The shadow answers a read of a characteristic that holds a value, so
        // these need no driver.
        @Suppress("DEPRECATION")
        gatt.services.flatMap { it.characteristics }.forEach { it.value = byteArrayOf(0x64) }
        val notifies = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        replies.forEach { notifies.trySend((if (radar) Uuids.HANDSHAKE_RX else Uuids.CHAR_2810) to frame(it)) }
        backgroundScope.launch { queue.run() }
        assertNull(withTimeout(60_000) { EnablingSequence.runHandshake(gatt, queue, notifies, variant) {} })
        queue.cancel()
        return Setup(ops, atMs.zipWithNext { a, b -> b - a })
    }

    @Test
    @Config(shadows = [WriteTypesHeard::class])
    fun theRadarsSetupIsSentInOrderWithThePhonesMakeAndModel() = runTest {
        val setup = setUpOps(
            DeviceVariant.RADAR,
            "000600",
            "0001000000000000000004000040", // 40 leads the five short writes
            "000100000000000000001600002b", // 2b leads the write after the device ID
            "d0000102030405060708090a0b0c0d0e0f1011121314", // d0, then d1, lead the last five
        )
        assertEquals(
            listOf(
                "mtu 247",
                "subscribe 2811 0100",
                "subscribe 2f11 0200",
                "read 2a19",
                "subscribe 2a19 0100",
                "write 2821 00050000000000414d560000",
                "write 2821 00000000000000414d56040000",
                "write 2821 4000",
                "write 2821 4001",
                "write 2821 4002",
                "write 2821 4003",
                "write 2821 4004",
                "write 2821 00000000000000414d56010002",
                "write 2821 00000000000000414d56160000",
                "write 2821 2b0119000000",
                // "bikeradar overlay", "Acme" and "Rocket 7", each behind its length.
                "write 2821 d04000023f058813a013029608ffffffffffff9b2fffff" +
                    "1162696b657261646172206f7665726c6179" + "0441636d65" + "08526f636b65742037" + "01148400",
                "write 2821 d081000209010481ba13039de900",
                "write 2821 d0820002130432800c010101010101010380100404f66a00",
                "write 2821 d0c3000218032b8101010101010204010102040101046a024203d21000",
                "write 2821 d144000211010482b41301010101010101010398dd00",
                "read 2a24",
                "subscribe 3204 0100",
                "read 2a26",
                "read 2a25",
            ),
            setup.ops,
        )
        assertEquals(
            listOf<Long>(
                100, 0, 400, 250, // to the subscribes and the battery
                400, 400, 50, 80, 180, 90, 100, // AMV open, 04, enumerate
                170, 5, 20, 15, 180, 130, 110, 85, // 01, 16, capability exchange
                140, 140, 140, 90, // DIS, 3204, DIS
            ),
            setup.waitsMs,
        )
        // Every command is a write without response.
        assertEquals(List(15) { BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE }, WriteTypesHeard.writeTypes)
    }

    @Test
    @Config(shadows = [WriteTypesHeard::class])
    fun theFrontCamerasSetupIsSentInOrderWithoutThePhonesMakeOrModel() = runTest {
        val setup = setUpOps(
            DeviceVariant.FRONT_CAMERA,
            "000600",
            "0001000000000000000004000040",
            "0000000000000000414d561800",
            "0000000000000000414d561882",
            "0000000000000000414d561800",
        )
        assertEquals(
            listOf(
                "mtu 247",
                "subscribe 2810 0100",
                "subscribe 2f11 0200",
                "read 2a19",
                "subscribe 2a19 0100",
                "write 2820 00050000000000414d560000",
                "write 2820 00000000000000414d56040000",
                "write 2820 4000",
                "write 2820 4001",
                "write 2820 4002",
                "write 2820 4003",
                "write 2820 4004",
                "write 2820 0000000000000000414d561802",
                "write 2820 0002000000000000414d561882",
                "write 2820 0000000000000000414d561802",
            ),
            setup.ops,
        )
        assertEquals(
            listOf<Long>(
                100, 0, 400, 250, // to the subscribes and the battery
                400, 400, 50, 80, 180, 90, 100, // AMV open, 04, enumerate
                170, 0, 0, // the three toggle frames, each sent on the reply
            ),
            setup.waitsMs,
        )
        assertEquals(List(10) { BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE }, WriteTypesHeard.writeTypes)
    }
}
