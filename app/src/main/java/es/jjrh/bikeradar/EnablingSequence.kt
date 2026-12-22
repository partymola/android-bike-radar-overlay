// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.util.Log
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * Two BLE device classes share this handshake: the rear radar (TX=2821/RX=2811)
 * and the front camera/light (TX=2820/RX=2810). [DeviceVariant] selects the pair.
 * Mixing the UUID pairs causes silent handshake failure.
 */
enum class DeviceVariant { RADAR, FRONT_CAMERA }

/**
 * The AMV 04 enabling sequence.
 *
 * Rear radar (RADAR variant): drives 6a4e2800 (TX=2821, RX=2811) and ends with
 * DIS-CCCD-DIS to enable the 3204 V2 stream.
 *
 * Front camera/light (FRONT_CAMERA variant): drives 6a4e2800 (TX=2820, RX=2810), inserts
 * the 0x18 sub-mode toggle after enum 00..04, and skips the DIS-CCCD-DIS tail
 * (not needed for light control).
 *
 * Session-dynamic values:
 *   pfxEnum — byte 13 of AMV cmd-04 reply → prefix for enumerate commands 00..04
 *   pfxCmd  — byte 13 of AMV cmd-16 reply → prefix for capability exchange
 *   base    — byte 0 of device-pushed device-ID frame → substituted as e0/e1 in
 *             capability frames (seen as 0xe0 or 0xd0 across sessions)
 *
 * Returns null on success.
 * Returns a short stable token naming the step it stopped at on any ABORT. The
 * caller must close + reopen GATT (APK-reinstall self-heal: Bluedroid keeps a
 * half-open GATT reference on SIGKILL; reopening clears it).
 *
 * The tokens are what a rider's bug report carries (see [LinkProbe]) and are the
 * only way to tell an unsupported radar model from a flaky link, so treat them
 * as an external contract: add one for a new abort, never reword an existing
 * one. They are deliberately terse and separate from the human-readable ABORT
 * lines, which stay as they are because captures and the protocol notes quote
 * them.
 */
object EnablingSequence {

    // Abort tokens. Stable identifiers, not prose: they reach a public issue
    // tracker through the diagnostic bundle, and telling "this model has no
    // config service" apart from "this link is flaky" is the whole point of
    // recording them.
    internal const val ABORT_TX_CHAR_MISSING = "tx-char-missing"
    internal const val ABORT_RX_CCCD = "rx-cccd"
    internal const val ABORT_ACK_CCCD = "ack-cccd"
    internal const val ABORT_AMV_OPEN = "amv-open"
    internal const val ABORT_AMV_04 = "amv-04"
    internal const val ABORT_AMV_16 = "amv-16"
    internal const val ABORT_DEV_ID = "dev-id"
    internal const val ABORT_V2_CCCD = "v2-cccd"
    internal const val ABORT_SUBMODE_1 = "submode-1"
    internal const val ABORT_SUBMODE_2 = "submode-2"
    internal const val ABORT_SUBMODE_3 = "submode-3"

    // 0x18 sub-mode toggle frame payloads (FRONT_CAMERA handshake path).
    // Format: 00 SS 00 00 00 00 00 00 41 4d 56 18 PP (13 bytes).
    // Named so tests can pin the exact bytes without accessing the private send path.
    internal const val SUBMODE_FRAME_1 = "0000000000000000414d561802" // SS=00, PP=02
    internal const val SUBMODE_FRAME_2 = "0002000000000000414d561882" // SS=02, PP=82
    internal const val SUBMODE_FRAME_3 = "0000000000000000414d561802" // SS=00, PP=02 (state advanced)

    // Phone-side device-ID payload. Three length-prefixed strings:
    // client-name, vendor, model. Length and structure must match what
    // the head unit expects; the client-name itself is not validated by
    // the device, so we send the project's own name. Vendor and model are
    // read from android.os.Build at runtime (see buildDeviceIdSuffix).
    private const val DEVICE_ID_CLIENT_NAME = "bikeradar overlay"
    private const val DEVICE_ID_TRAILER = "01148400"

    // Single-byte length prefix per field; keep each field short so the
    // capability frame stays well under the negotiated MTU. The device does
    // not validate field contents.
    private const val DEVICE_ID_FIELD_CAP = 32

    @SuppressLint("MissingPermission")
    suspend fun runHandshake(
        gatt: BluetoothGatt,
        queue: BleOpQueue,
        notifies: Channel<Pair<UUID, ByteArray>>,
        deviceVariant: DeviceVariant = DeviceVariant.RADAR,
        /** Invoked with the device's firmware revision string when the
         *  RADAR-path DIS read (already part of the enabling sequence)
         *  returns a parseable value. Fires before the handshake returns,
         *  so the caller can persist and log the revision without a
         *  second GATT round trip. */
        onFirmwareRevision: (String) -> Unit = {},
        /** Invoked with the battery byte from the battery step, which runs
         *  for its side effect on the radar's stream selection. Fires before
         *  the handshake returns, so a radar that aborts after this step
         *  (`amv-open` through `v2-cccd`) still gets a reading while the
         *  one-shot reader stands down for the live link. One that aborts
         *  before it (`tx-char-missing`, `rx-cccd`, `ack-cccd`) gets none
         *  here. A radar with no 3204 that answers the AMV exchange aborts at
         *  `v2-cccd`, and its legacy fallback reads the battery again. The
         *  front camera's fires too, and it can abort after it at `amv-open`,
         *  `amv-04` or a `submode-` step. Unchecked: the caller hands it to
         *  [BatteryStateBus.update], which refuses one that is not a
         *  percentage. */
        onBatteryPct: (Int) -> Unit = {},
        clog: (String) -> Unit,
    ): String? {
        val txUuid = if (deviceVariant == DeviceVariant.FRONT_CAMERA) Uuids.CHAR_2820 else Uuids.HANDSHAKE_TX
        val rxUuid = if (deviceVariant == DeviceVariant.FRONT_CAMERA) Uuids.CHAR_2810 else Uuids.HANDSHAKE_RX

        // Abort early if the TX write characteristic is absent. Without this check,
        // writeNoResp calls silently drop when GATT returns a successful but incomplete
        // service list, causing the handshake to report success while the device
        // never enables the stream.
        if (gatt.getService(Uuids.SVC_CONFIG)?.getCharacteristic(txUuid) == null) {
            clog("ABORT: handshake TX characteristic not found — GATT service list incomplete")
            return ABORT_TX_CHAR_MISSING
        }

        queue.requestMtu(gatt, 247)
        delay(100)

        // Pre-handshake subscriptions.
        // RX NOTIFY — handshake reply channel, must come first.
        // 2f11 (SETTINGS_ACK) INDICATE — WRITE_REQ to 2f11 returns 0xFD without it.
        if (!subscribeCccd(gatt, queue, Uuids.SVC_CONFIG, rxUuid, clog)) return ABORT_RX_CCCD
        if (!subscribeCccd(gatt, queue, Uuids.SVC_CONTROL, Uuids.SETTINGS_ACK, clog)) return ABORT_ACK_CCCD
        delay(400) // pacing for Android 16 + current firmware; under 200 ms intermittently fails

        // Battery read + CCCD subscribe. Without this the radar stays in
        // legacy V1 mode after a successful AMV handshake.
        readChar(gatt, queue, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, clog)
            ?.firstOrNull()
            ?.toInt()
            ?.and(0xFF)
            ?.let(onBatteryPct)
        delay(250)
        subscribeCccd(gatt, queue, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, clog)
        delay(400)

        // Open AMV session. Reply opcode = 0x06.
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "00050000000000414d560000")
        val rOpen = awaitNotify(notifies, rxUuid, 800) {
            it.size >= 2 && it[1].toInt() == 0x06
        }
        if (rOpen == null) {
            clog("ABORT: AMV open reply never arrived")
            return ABORT_AMV_OPEN
        }
        delay(400) // pacing for Android 16 + current firmware; under 200 ms intermittently fails

        // AMV cmd 04 — reply carries enumerate prefix at byte 13.
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "00000000000000414d56040000")
        val r04 = awaitNotify(notifies, rxUuid, 1000) {
            it.size >= 14 && it[1].toInt() == 0x01 && it[10].toInt() == 0x04
        }
        if (r04 == null) {
            clog("ABORT: AMV 04 reply never arrived")
            return ABORT_AMV_04
        }
        val pfxEnum = "%02x".format(r04[13].toInt() and 0xff)
        clog("pfxEnum=$pfxEnum reply=${r04.toHex()}")
        delay(50)

        // Enumerate commands 00..04.
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "${pfxEnum}00")
        delay(80)
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "${pfxEnum}01")
        delay(180)
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "${pfxEnum}02")
        delay(90)
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "${pfxEnum}03")
        delay(100)
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "${pfxEnum}04")
        delay(170)

        // Front camera path ends here: the 0x18 sub-mode toggle is the last handshake
        // step, and mode-set writes can proceed directly on SETTINGS_ACK. The AMV
        // cmd 01+16, device-ID push, and capability exchange below are rear-radar
        // specific (needed to enable the V2 measurement stream).
        if (deviceVariant == DeviceVariant.FRONT_CAMERA) {
            runSubmodeToggle(gatt, queue, notifies, txUuid, rxUuid, clog)?.let { return it }
            clog("front camera handshake complete")
            return null
        }

        // AMV cmd 01 + 16 back-to-back. Await both replies then the device-ID push.
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "00000000000000414d56010002")
        delay(5)
        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "00000000000000414d56160000")

        val r16 = awaitNotify(notifies, rxUuid, 1200) {
            it.size >= 11 && it[1].toInt() == 0x01 && it[10].toInt() == 0x16
        }
        if (r16 == null) {
            clog("ABORT: AMV 16 reply never arrived")
            return ABORT_AMV_16
        }
        // Front camera firmware 5.80 returns a 13-byte cmd-16 reply with no pfxCmd byte.
        // Fall back to a safe default (00) when the reply is too short to carry one.
        val pfxCmd = if (r16.size >= 14) "%02x".format(r16[13].toInt() and 0xff) else "00"
        clog("pfxCmd=$pfxCmd reply=${r16.toHex()}")

        // Device-ID push frame: byte 0 >= 0x80, size > 20.
        val devId = awaitNotify(notifies, rxUuid, 1500) {
            it.size > 20 && (it[0].toInt() and 0xff) >= 0x80
        }
        if (devId == null) {
            clog("ABORT: device-ID frame never arrived")
            return ABORT_DEV_ID
        }
        val base = devId[0].toInt() and 0xff
        val e0 = "%02x".format(base)
        val e1 = "%02x".format((base + 1) and 0xff)
        clog("base=$e0 baseE1=$e1 devId=${devId.toHex()}")
        delay(20)

        writeNoResp(gatt, queue, Uuids.SVC_CONFIG, txUuid, "${pfxCmd}0119000000")
        delay(15)

        // Capability exchange: five frames, fixed apart from a lead byte
        // taken from the device-ID frame; the first carries the phone's
        // device-ID fields.
        writeNoResp(
            gatt,
            queue,
            Uuids.SVC_CONFIG,
            txUuid,
            "${e0}4000023f058813a013029608ffffffffffff9b2fffff${buildDeviceIdSuffix()}",
        )
        delay(180)
        writeNoResp(
            gatt,
            queue,
            Uuids.SVC_CONFIG,
            txUuid,
            "${e0}81000209010481ba13039de900",
        )
        delay(130)
        writeNoResp(
            gatt,
            queue,
            Uuids.SVC_CONFIG,
            txUuid,
            "${e0}820002130432800c010101010101010380100404f66a00",
        )
        delay(110)
        writeNoResp(
            gatt,
            queue,
            Uuids.SVC_CONFIG,
            txUuid,
            "${e0}c3000218032b8101010101010204010102040101046a024203d21000",
        )
        delay(85)
        writeNoResp(
            gatt,
            queue,
            Uuids.SVC_CONFIG,
            txUuid,
            "${e1}44000211010482b41301010101010101010398dd00",
        )
        delay(60)

        clog("handshake complete")

        if (deviceVariant == DeviceVariant.RADAR) {
            // Post-handshake: DIS reads flanking the 3204 CCCD subscribe.
            // DIS-CCCD-DIS ordering is what the radar expects to enable V2
            // reliably.
            clog("handshake complete — observing for 3204")
            delay(80)
            readChar(gatt, queue, Uuids.SVC_DIS, Uuids.DIS_MODEL_NUMBER, clog)
            delay(140)
            if (!subscribeCccd(gatt, queue, Uuids.SVC_RADAR, Uuids.RADAR_V2, clog)) return ABORT_V2_CCCD
            delay(140)
            readChar(gatt, queue, Uuids.SVC_DIS, Uuids.DIS_FIRMWARE_REV, clog)
                ?.let { parseDisUtf8(it) }
                ?.let(onFirmwareRevision)
            delay(90)
            readChar(gatt, queue, Uuids.SVC_DIS, Uuids.DIS_SERIAL_NUMBER, clog)
            clog("DIS-CCCD-DIS sequence complete — observing 3204")
        }

        return null
    }

    /**
     * Three-frame 0x18 sub-mode toggle required after enum 00..04 during the
     * front-camera/light handshake. Awaits a reply after each frame and aborts
     * on timeout or unexpected trailer.
     *
     * Frame format: 00 SS 00 00 00 00 00 00 41 4d 56 18 PP
     *
     * Null on success, else the abort token for the frame that got no reply.
     */
    private suspend fun runSubmodeToggle(
        gatt: BluetoothGatt,
        queue: BleOpQueue,
        notifies: Channel<Pair<UUID, ByteArray>>,
        txUuid: UUID,
        rxUuid: UUID,
        clog: (String) -> Unit,
    ): String? {
        val svc = Uuids.SVC_CONFIG

        // Each frame gets its own await; [matchSubmodeReply] keeps the
        // wire invariant (full AMV signature at bytes 8-10 + 0x18 opcode
        // at byte 11) testable without driving a fake notify channel.
        val matcher: (ByteArray) -> Boolean = ::matchSubmodeReply

        writeNoResp(gatt, queue, svc, txUuid, SUBMODE_FRAME_1)
        val r1 = awaitNotify(notifies, rxUuid, 1000, matcher)
        if (r1 == null) {
            clog("ABORT: 0x18 toggle frame 1 reply never arrived")
            return ABORT_SUBMODE_1
        }
        clog("0x18 toggle frame 1 ok: ${r1.toHex()}")

        writeNoResp(gatt, queue, svc, txUuid, SUBMODE_FRAME_2)
        val r2 = awaitNotify(notifies, rxUuid, 1000, matcher)
        if (r2 == null) {
            clog("ABORT: 0x18 toggle frame 2 reply never arrived")
            return ABORT_SUBMODE_2
        }
        clog("0x18 toggle frame 2 ok: ${r2.toHex()}")

        writeNoResp(gatt, queue, svc, txUuid, SUBMODE_FRAME_3)
        val r3 = awaitNotify(notifies, rxUuid, 1000, matcher)
        if (r3 == null) {
            clog("ABORT: 0x18 toggle frame 3 reply never arrived")
            return ABORT_SUBMODE_3
        }
        clog("0x18 toggle frame 3 ok: ${r3.toHex()}")

        return null
    }

    // ── private helpers ───────────────────────────────────────────────────────

    /**
     * Builds the phone-side device-ID payload sent during the capability
     * exchange: three length-prefixed ASCII fields (client-name, vendor,
     * model) followed by a fixed trailer. Vendor and model default to the
     * running device's `android.os.Build` values. Internal + pure so tests
     * can pin the exact bytes without a `Build` shadow.
     */
    @androidx.annotation.VisibleForTesting
    internal fun buildDeviceIdSuffix(
        clientName: String = DEVICE_ID_CLIENT_NAME,
        vendor: String = android.os.Build.MANUFACTURER.orEmpty(),
        model: String = android.os.Build.MODEL.orEmpty(),
    ): String = lenPrefixedAscii(clientName) +
        lenPrefixedAscii(vendor) +
        lenPrefixedAscii(model) +
        DEVICE_ID_TRAILER

    // Strip to printable ASCII (0x20..0x7E), cap length, then emit a
    // one-byte length prefix followed by the field's hex bytes.
    private fun lenPrefixedAscii(s: String): String {
        val bytes = s.filter { it.code in 0x20..0x7E }
            .take(DEVICE_ID_FIELD_CAP)
            .toByteArray(Charsets.US_ASCII)
        return "%02x".format(bytes.size) + bytes.toHex()
    }

    /**
     * Pin for AMV `0x18` reply frames observed on firmware 5.80:
     * `00 01 [6 zero pad] 41 4d 56 18 [status]`. Match on the full
     * `AMV` signature at bytes 8-10 plus the `0x18` opcode at byte 11.
     * Trailing status bytes vary across frames and across sessions and
     * must NOT be checked. Internal so [BleHandshakeReplyMatchTest]
     * can pin the byte positions without driving a fake notify channel.
     */
    @androidx.annotation.VisibleForTesting
    internal fun matchSubmodeReply(bytes: ByteArray): Boolean = bytes.size >= 12 &&
        bytes[8].toInt() == 0x41 &&
        bytes[9].toInt() == 0x4d &&
        bytes[10].toInt() == 0x56 &&
        bytes[11].toInt() == 0x18

    private suspend fun subscribeCccd(
        gatt: BluetoothGatt,
        queue: BleOpQueue,
        svcUuid: UUID,
        charUuid: UUID,
        clog: (String) -> Unit,
    ): Boolean {
        val ch = gatt.getService(svcUuid)?.getCharacteristic(charUuid) ?: run {
            clog("subscribeCccd: char not found ${charUuid.toString().substring(4, 8)}")
            return false
        }
        val ok = queue.writeCccd(gatt, ch)
        clog("# subscribed ${charUuid.toString().substring(4, 8)} ok=$ok")
        return ok
    }

    @SuppressLint("MissingPermission")
    private suspend fun readChar(
        gatt: BluetoothGatt,
        queue: BleOpQueue,
        svcUuid: UUID,
        charUuid: UUID,
        clog: (String) -> Unit,
    ): ByteArray? {
        val ch = gatt.getService(svcUuid)?.getCharacteristic(charUuid) ?: run {
            clog("readChar: char not found ${charUuid.toString().substring(4, 8)}")
            return null
        }
        val result = queue.read(gatt, ch)
        clog("# read ${charUuid.toString().substring(4, 8)} -> ${result?.toHex() ?: "null"}")
        return result
    }

    /**
     * Decode a Device Information Service string characteristic (UTF-8 per
     * the Bluetooth spec, in practice ASCII like "6.70"): strip NUL padding
     * and whitespace, reject empty or non-printable results. Null means
     * "unusable read" - callers must treat it as firmware-unknown, never
     * as a version. Internal so the byte-level edge cases are pinned by
     * unit tests without a GATT stack.
     */
    internal fun parseDisUtf8(bytes: ByteArray): String? {
        val s = bytes.toString(Charsets.UTF_8).trim { it <= ' ' }
        if (s.isEmpty() || s.length > 32) return null
        if (s.any { it.code < 0x20 || it.code == 0x7F }) return null
        return s
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeNoResp(
        gatt: BluetoothGatt,
        queue: BleOpQueue,
        svcUuid: UUID,
        charUuid: UUID,
        hex: String,
    ) {
        val ch = gatt.getService(svcUuid)?.getCharacteristic(charUuid) ?: run {
            Log.w("BikeRadar", "writeNoResp: char not found ${charUuid.toString().substring(4, 8)}")
            return
        }
        queue.write(gatt, ch, hex.hexToBytes(), noResponse = true)
    }

    private suspend fun awaitNotify(
        notifies: Channel<Pair<UUID, ByteArray>>,
        charUuid: UUID,
        timeoutMs: Long,
        matches: (ByteArray) -> Boolean = { true },
    ): ByteArray? = withTimeoutOrNull(timeoutMs) {
        for ((uuid, bytes) in notifies) {
            if (uuid == charUuid) {
                // Debug builds only. These are raw handshake replies, and the
                // device-ID frame is among them - the same data the setup
                // transcript treats as opt-in and discloses before recording.
                // Two policies for one payload is the part that is wrong, not
                // which one; the capture log is the sink that has consent.
                if (BuildConfig.DEBUG) {
                    Log.d("BikeRadar.EnablingSequence", "rx ${charUuid.toString().substring(4, 8)}: ${bytes.toHex()}")
                }
                if (matches(bytes)) return@withTimeoutOrNull bytes
            }
        }
        null
    }
}

internal fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "hex string must have even length: $this" }
    return ByteArray(length / 2) {
        (
            (Character.digit(this[it * 2], 16) shl 4) or
                Character.digit(this[it * 2 + 1], 16)
            ).toByte()
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
