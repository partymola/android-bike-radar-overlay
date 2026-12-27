// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.ConnectionLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Robolectric (for android.util.Log). Pins the journal contract the
 * Debug screen and diagnostic bundle read against: stamped append,
 * newest-first tail, cross-instance visibility (service writes, screen
 * reads), the size-cap trim, and the no-storage no-op.
 */
@RunWith(RobolectricTestRunner::class)
class LinkEventJournalTest {

    @Test fun appendThenTailReturnsNewestFirstWithStamp() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        var t = 1_000_000_000_000L
        val j = LinkEventJournal({ root }, nowMs = { t })
        j.log("radar link start TestRadar")
        t += 1_000
        j.log("radar handshake complete")
        val tail = j.readTail()
        assertEquals(2, tail.size)
        assertTrue("newest first", tail[0].endsWith("radar handshake complete"))
        assertTrue("oldest last", tail[1].endsWith("radar link start TestRadar"))
        // Stamp prefix: "yyyy-MM-dd HH:mm:ss " before the event text.
        assertTrue(Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} radar link start TestRadar$""").matches(tail[1]))
    }

    @Test fun tailIsVisibleAcrossInstances() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        LinkEventJournal({ root }).log("service started")
        val reader = LinkEventJournal({ root })
        assertEquals(1, reader.readTail().size)
    }

    @Test fun tailHonoursMaxLines() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        repeat(10) { j.log("event $it") }
        val tail = j.readTail(maxLines = 3)
        assertEquals(3, tail.size)
        assertTrue(tail[0].endsWith("event 9"))
        assertTrue(tail[2].endsWith("event 7"))
    }

    @Test fun oversizedFileIsTrimmedToKeepLines() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        val file = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME)
        file.parentFile?.mkdirs()
        // Pre-fill past the byte cap, then one append triggers the trim.
        val filler = "x".repeat(200)
        val lines = (LinkEventJournal.MAX_BYTES / filler.length + 10).toInt()
        file.writeText(buildString { repeat(lines) { appendLine("old $it $filler") } })
        j.log("fresh event")
        val kept = ConnectionLog(root).readLines().filter { it.isNotBlank() }
        assertEquals(LinkEventJournal.KEEP_LINES, kept.size)
        assertTrue("newest line survives the trim", kept.last().endsWith("fresh event"))
    }

    @Test fun noStorageIsANoOp() {
        val j = LinkEventJournal({ null })
        j.log("must not throw")
        assertTrue(j.readTail().isEmpty())
    }

    /** The count of lost lines is the process's, so one left here would show
     *  up in the next test's file. */
    @After fun leaveNoLossBehind() {
        LinkEventJournal({ Files.createTempDirectory("linkjournal").toFile() }).log("last")
        ConnectionLog.writeQueued()
    }

    /** The write that throws and the folder that is not there, then neither.
     *  The count's own line is refused too, each time but the last. */
    @Test fun linesTheFileDoesNotTakeAreCountedOnceItTakesThem() {
        val noFile = listOf<() -> File?>({ throw IllegalStateException("no storage") }, { null })
        for ((i, refuse) in noFile.withIndex()) {
            val root = Files.createTempDirectory("linkjournal").toFile()
            val refused = AtomicBoolean(true)
            val j = LinkEventJournal({ if (refused.get()) refuse() else root })
            for (event in listOf("one", "two", "three")) {
                j.log(event)
                ConnectionLog.writeQueued()
            }
            refused.set(false)
            j.log("four")
            j.log("five")
            ConnectionLog.writeQueued()
            assertEquals("case $i", listOf("log lines lost while the file could not be written (lost=3)", "four", "five"), events(root))
        }
    }

    /** The line itself is in the file, though the trim after it fails. */
    @Test fun aLineWrittenIsNotCountedLostWhenTheTrimFails() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val file = journalFile(root).apply { parentFile?.mkdirs() }
        file.writeText("old line\n".repeat(20_000))
        assertTrue("written to but not read", file.setReadable(false))
        val j = LinkEventJournal({ root })
        j.log("one")
        j.log("two")
        ConnectionLog.writeQueued()
        assertTrue(file.setReadable(true))
        assertEquals(listOf("one", "two"), events(root).takeLast(2))
    }

    /** A journal whose file hangs, once [hung] says so, until [release]. */
    private class HungFile(root: File, nowMs: () -> Long = { System.currentTimeMillis() }) {
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        val journal = LinkEventJournal({
            hung.countDown()
            release.await(60, TimeUnit.SECONDS)
            root
        }, nowMs)
    }

    private fun events(root: File) = journalFile(root).let { if (it.exists()) it.readLines() else emptyList() }.map { it.substringAfter(' ').substringAfter(' ') }

    private fun until(done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) Thread.sleep(1)
    }

    @Test fun aFileThatHangsHoldsNoThreadThatLogs() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val file = HungFile(root)
        val caller = thread {
            file.journal.log("walk-away tick line")
            file.hung.await()
            LinkEventJournal({ root }).log("radar V2 stream live")
        }
        try {
            caller.join(5_000L)
            assertFalse("a thread that logs waits for the file", caller.isAlive)
            assertEquals(emptyList<String>(), events(root))
        } finally {
            file.release.countDown()
        }
        // With no reader to ask for them.
        until { events(root).size == 2 }
        assertEquals(listOf("walk-away tick line", "radar V2 stream live"), events(root))
    }

    /** As many as a trim of the file keeps, with a line where the rest were. */
    @Test fun aFileThatHangsLeavesTheNewestSixHundredLinesWaiting() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        // Each line is a second later than the one before.
        val clock = AtomicLong(1_000_000_000_000L)
        val file = HungFile(root, nowMs = { clock.getAndAdd(1_000L) })
        thread { file.journal.log("being written") }
        try {
            assertTrue(file.hung.await(10, TimeUnit.SECONDS))
            thread { repeat(700) { file.journal.log("event $it") } }.join(5_000L)
        } finally {
            file.release.countDown()
        }
        until { "event 699" in events(root) }
        val mark = "log lines lost while the file could not be written (lost=100)"
        assertEquals(listOf("being written", mark) + (100..699).map { "event $it" }, events(root))
        val stamps = journalFile(root).readLines().map { it.take(19) }
        assertEquals("stamped as the line after it", stamps[2], stamps[1])
        assertEquals("and no other line has that stamp", 601, stamps.toSet().size)
        file.journal.log("later")
        until { "later" in events(root) }
        assertEquals("marked once", 1, events(root).count { it == mark })
    }

    /** As the service's stop does, on the main thread. */
    @Test fun aFileThatHangsDoesNotHoldAThreadThatWaitsForIt() {
        val file = HungFile(Files.createTempDirectory("linkjournal").toFile())
        file.journal.log("being written")
        try {
            assertTrue(file.hung.await(10, TimeUnit.SECONDS))
            val waiting = thread { LinkEventJournal.awaitWritten() }
            waiting.join(10_000L)
            assertFalse(waiting.isAlive)
        } finally {
            file.release.countDown()
        }
    }

    /** A background thread can sleep far longer than it asks for. */
    @Test fun longSleepsDoNotStretchTheWaitForAFileThatHangs() {
        val file = HungFile(Files.createTempDirectory("linkjournal").toFile())
        file.journal.log("being written")
        try {
            assertTrue(file.hung.await(10, TimeUnit.SECONDS))
            val waiting = thread { LinkEventJournal.awaitWritten(pause = { Thread.sleep(50) }) }
            waiting.join(10_000L)
            assertFalse("the wait goes by the number of sleeps", waiting.isAlive)
        } finally {
            file.release.countDown()
        }
    }

    @Test fun aLineLoggedWhileTheFileIsReadIsWrittenOnceItIsLetGo() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        var reads = 0
        val reader = LinkEventJournal({
            if (reads++ == 0) thread { j.log("radar V2 stream live") }.join()
            root
        })
        assertEquals(emptyList<String>(), reader.readTail())
        until { events(root).isNotEmpty() }
        assertEquals(listOf("radar V2 stream live"), events(root))
    }

    @Test fun emptyDirReadsEmpty() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        assertTrue(LinkEventJournal({ root }).readTail().isEmpty())
    }

    // -- device identifiers -----------------------------------------------------
    // The tail is what the Debug screen shows and the bundle copies, and the file
    // can be copied off the phone over USB.

    private fun journalFile(root: File) = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME)

    @Test fun aSerialAndAnAddressNeverReachTheFile() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        j.log("radar link start Cam 58213")
        j.log("radar link start AA:BB:CC:DD:EE:FF")
        val text = ConnectionLog(root).readText()
        assertTrue(text, text.contains("radar link start Cam #####"))
        assertTrue(text, text.contains("radar link start <redacted>"))
        assertFalse(text, text.contains("58213"))
        assertFalse(text, text.contains("AA:BB"))
    }

    @Test fun whatIsAlreadyOnDiskIsMaskedWhenRead() {
        // The file keeps months of lines, and the pass over it can fail.
        val root = Files.createTempDirectory("linkjournal").toFile()
        val file = journalFile(root).apply {
            parentFile?.mkdirs()
            writeText("1999-01-01 12:34:56 radar link start XYZ73521\n1999-01-01 12:34:57 radar link start AA:BB:CC:DD:EE:FF\n")
        }
        assertEquals(
            listOf("1999-01-01 12:34:57 radar link start <redacted>", "1999-01-01 12:34:56 radar link start XYZ#####"),
            LinkEventJournal({ root }).readTail(),
        )
        assertTrue("reading leaves the file alone", file.readText().contains("XYZ73521"))
    }

    // -- log-injection defence -------------------------------------------------
    // A device name is untrusted BLE input and is interpolated into event lines
    // (`journal("radar link start $name")`). A name with an embedded newline
    // must not be able to forge or split a line in the journal the Debug screen
    // renders as an audit trail.

    @Test fun newlineInEventCannotForgeAnExtraLine() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        j.log("radar link start rear\nFORGED radar bond removed; reconnect stopped")
        val tail = j.readTail()
        assertEquals("one event must stay one line", 1, tail.size)
        assertTrue(tail[0].contains("radar link start rear"))
        assertTrue("forged text folds into the same line", tail[0].contains("radar bond removed"))
    }

    @Test fun controlCharsInEventAreNeutralised() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        j.log("camera link start rear\r\n\t\u0000\u001Bevil")
        val tail = j.readTail()
        assertEquals(1, tail.size)
        assertTrue("no control char survives", tail[0].none { it.isISOControl() })
    }

    @Test fun multipleForgedNewlinesDoNotInflateLineCount() {
        val root = Files.createTempDirectory("linkjournal").toFile()
        val j = LinkEventJournal({ root })
        j.log("a")
        j.log("b\nforged1\nforged2")
        j.log("c")
        assertEquals(3, LinkEventJournal({ root }).readTail().size)
    }
}
