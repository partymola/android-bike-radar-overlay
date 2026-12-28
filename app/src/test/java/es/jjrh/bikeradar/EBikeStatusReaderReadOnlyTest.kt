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
 * reader's source and lists its write calls.
 */
class EBikeStatusReaderReadOnlyTest {

    @Test
    fun readerDoesNotWriteTheBikesCommandChannel() {
        // Comments may name the calls while explaining what is allowed.
        val code = RepoFiles.mainSource("EBikeStatusReader.kt").readLines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")

        // Every call that writes, on the GATT or on the shared queue. The one
        // allowed is the standard subscribe, once.
        val writes = Regex("""[\w.?]*\bwrite\w*\s*\(""").findAll(code).map { it.value }.toList()

        assertEquals(listOf("queue.writeCccd("), writes)
    }
}
