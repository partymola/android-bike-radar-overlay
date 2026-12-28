// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Guards the "read-only GATT client" safety contract for [EBikeStatusReader].
 *
 * The CHANGELOG, README, in-app Privacy screen, and Settings → eBike copy all
 * promise the eBike's command channel is never written. The only allowed GATT
 * write is the standard CCCD subscribe (`queue.writeCccd`), which enables the
 * status-notify stream and never touches the bike's command surface. A future
 * refactor that adds `gatt.writeCharacteristic(...)` or `queue.write(...)`
 * to this file would silently break that promise, so this test reads the
 * reader's source without its comments and lists its write calls and every
 * line that uses `gatt`, `queue` or `g`.
 */
class EBikeStatusReaderReadOnlyTest {

    @Test
    fun readerDoesNotWriteTheBikesCommandChannel() {
        // Comments may name the calls while explaining what is allowed.
        val code = RepoFiles.mainSource("EBikeStatusReader.kt").readLines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .filterNot { it.trim().startsWith("/**") && it.trim().endsWith("*/") }
            .joinToString("\n")

        // Every call that writes, on the GATT or on the shared queue. The one
        // allowed is the standard subscribe, once.
        val writes = Regex("""[\w.?]*\bwrite\w*\s*\(""").findAll(code).map { it.value }.toList()

        assertEquals(listOf("queue.writeCccd("), writes)

        val gattNames = Regex("""(\w+)\s*:\s*BluetoothGatt\b""").findAll(code).map { it.groupValues[1] }.toSet()

        assertEquals("another BluetoothGatt name would not be searched for", setOf("g"), gattNames)

        // `g: BluetoothGatt` only declares the name.
        val link = Regex("""\b(gatt|queue|g)\b(?!\s*:(?!:))""")
        val naming = code.lines().filter { link.containsMatchIn(it) }.map { it.trim() }

        assertEquals(
            listOf(
                "val queue = BleOpQueue(onSubmitThrew = { kind, e -> log(\"eBike status: GATT \$kind threw \${e.className()}; op failed\") })",
                "BluetoothProfile.STATE_CONNECTED -> discovery.request(g)",
                "queue.cancel()",
                "queue.onDescriptorWrite(d, status)",
                "queue.onCharacteristicRead(ch, ch.value ?: ByteArray(0), status)",
                "queue.onCharacteristicRead(ch, value, status)",
                "val gatt = openGatt(context, device, true, cb) {",
                "gattClose.attach(gatt)",
                "val queueJob = scope.launch { queue.run() }",
                "val ch = gatt.getService(Uuids.SVC_EBIKE_STATUS)?.getCharacteristic(Uuids.CHAR_EBIKE_STATUS)",
                "if (!queue.writeCccd(gatt, ch)) {",
                "queue.cancel()",
            ),
            naming,
        )
    }
}
