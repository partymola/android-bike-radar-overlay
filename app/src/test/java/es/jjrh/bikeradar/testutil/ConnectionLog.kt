// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import es.jjrh.bikeradar.LinkEventJournal
import java.io.File

/** The connection log's file under [root], as written: each look first puts
 *  every line logged so far in it, since [LinkEventJournal.log] only queues
 *  one. */
internal class ConnectionLog(root: File) {
    private val file = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME)

    fun exists(): Boolean = written().exists()

    fun readText(): String = written().readText()

    fun readLines(): List<String> = written().readLines()

    private fun written() = file.also { writeQueued() }

    companion object {
        /** Reading a tail writes what is queued first. */
        fun writeQueued() {
            LinkEventJournal({ null }).readTail()
        }
    }
}
