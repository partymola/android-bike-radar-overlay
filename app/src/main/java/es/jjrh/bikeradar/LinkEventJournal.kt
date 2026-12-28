// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Always-on, size-capped journal of BLE link events: connect attempts,
 * GATT state changes, handshake outcomes, watchdog teardowns, bond
 * changes, reconnect scheduling. One line per event.
 *
 * Why it exists: the capture log is opt-in and only open while a radar
 * connection is live, so exactly the events that explain a connection
 * FAILURE (the attempts that never reached the decode loop, the
 * disconnect storm at 3 am, the bond loss) used to vanish. The journal
 * is cheap enough to keep on for everyone - a handful of short lines
 * per link transition - and survives across rides, so a "why didn't it
 * reconnect yesterday?" question has an answer on the Debug screen.
 *
 * Not a capture log: no radar packets, no movement data, no location.
 * Link lifecycle with device names, plus the app events that explain a
 * link's behaviour and would otherwise reach logcat alone - a service
 * start, a ride saved, recovered or not saved and why, the dead-radar alert
 * (for a dropped radar or a ride without one) sounding or why it did not,
 * what the radar's tail light was told, and the rider silencing the alert by
 * declaring the ride over or dismissing or snoozing the walk-away alarm. None
 * of a ride's figures. `JournalScopeIsDisclosedTest` holds every writer it can
 * see, which is any file that constructs the journal, names the service's
 * field, or takes a `journal` or `log` lambda, to the Privacy screen's
 * connection-log paragraph in English, Spanish and Polish: a new line is
 * either machinery, which that paragraph covers as a class, or a rider-facing
 * event, which needs its words in every locale. The classification itself is
 * the author's call, which is why the paragraph is written as a class with
 * examples rather than a closed list.
 * Capped at [MAX_BYTES] / trimmed to [KEEP_LINES], so it can't grow
 * unbounded under a flapping link.
 *
 * Every line goes through [LogRedaction.shareable] on the way in, because the
 * file can be copied over USB, and on the way out, because the pass over lines
 * an upgraded install already holds ([maskStoredLines]) can fail. So no writer
 * or reader can skip it.
 *
 * Thread-safety: [log] is called from GATT callback threads, IO
 * coroutines and the main thread; [readTail] from the Debug screen and the
 * problem report. The lock is on the companion (one process-global lock for
 * the one process-global file), matching [RideHistoryStore]. [log] only queues
 * its line, which a thread of the journal's own writes, so a file that hangs
 * holds neither the radar's loop nor the walk-away tick
 * (`RideEndOffTheLinkTest.aHungConnectionLogHoldsNoFrameOfAReconnect`,
 * `aHungConnectionLogHoldsNeitherTheDeadRadarAlertNorItsRepeat`). The cost is
 * that a process killed outright can lose the lines of its last moment; the
 * service's stop and a crash wait for them ([awaitWritten]).
 */
internal class LinkEventJournal(
    private val externalFilesDir: () -> File?,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    /** Queue one event line, stamped with local wall-clock time. */
    fun log(event: String) {
        val stamp = SimpleDateFormat(STAMP_FORMAT, Locale.ROOT).format(Date(nowMs()))
        val line = this to "$stamp ${LogRedaction.shareable(sanitizeEvent(event))}\n"
        while (!pending.offer(line)) if (pending.poll() != null) lostLines.incrementAndGet()
        writer.execute { lock.withLock(::writePending) }
    }

    /** False when the file did not take [line]. */
    private fun append(line: String): Boolean {
        var taken = false
        try {
            val file = journalFile() ?: return false
            file.parentFile?.mkdirs()
            file.appendText(line)
            taken = true
            if (file.length() > MAX_BYTES) {
                val kept = file.readLines().takeLast(KEEP_LINES)
                file.writeText(kept.joinToString("\n", postfix = "\n"))
            }
        } catch (t: Throwable) {
            Log.w(TAG, "journal append failed: $t")
        }
        return taken
    }

    /** The newest [maxLines] events, newest first. */
    fun readTail(maxLines: Int = TAIL_LINES): List<String> = holdingTheFile {
        try {
            val file = journalFile()?.takeIf { it.exists() } ?: return@holdingTheFile emptyList()
            file.readLines().filter { it.isNotBlank() }.takeLast(maxLines).asReversed().map(LogRedaction::shareable)
        } catch (t: Throwable) {
            Log.w(TAG, "journal read failed: $t")
            emptyList()
        }
    }

    private fun journalFile(): File? = externalFilesDir()?.let { root ->
        File(File(root, JOURNAL_DIR), FILE_NAME)
    }

    companion object {
        const val JOURNAL_DIR = "link-journal"
        const val FILE_NAME = "link-events.log"

        /** Trim trigger; ~128 KB is months of normal link churn. */
        const val MAX_BYTES = 128 * 1024L
        const val KEEP_LINES = 600
        const val TAIL_LINES = 100
        private const val STAMP_FORMAT = "yyyy-MM-dd HH:mm:ss"
        private const val TAG = "BikeRadar.LinkJournal"

        /** Process-global: the service's writer and the Debug screen's
         *  reader are separate instances contending on one file. */
        private val lock = ReentrantLock()

        /** The lines not written yet, oldest first. A file that hangs leaves the
         *  newest of them, as many as a trim keeps, and a line in place of the
         *  rest (`aFileThatHangsLeavesTheNewestSixHundredLinesWaiting`). */
        private val pending = LinkedBlockingQueue<Pair<LinkEventJournal, String>>(KEEP_LINES)

        /** How many lines were lost: dropped from [pending] while the file hung,
         *  or refused by a write that failed
         *  (`linesTheFileDoesNotTakeAreCountedOnceItTakesThem`). */
        private val lostLines = AtomicInteger()

        /** Drops a task while another waits to start, since that one will write
         *  every line queued so far. */
        private val writer = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(1),
            { Thread(it, "link-journal").apply { isDaemon = true } },
            ThreadPoolExecutor.DiscardPolicy(),
        )

        /** Under [lock]. */
        private fun writePending() {
            while (true) {
                val (journal, line) = pending.poll() ?: return
                val lost = lostLines.getAndSet(0)
                // With the stamp of the line it goes ahead of.
                val note = { event: String -> journal.append("${line.take(STAMP_FORMAT.length)} $event\n") }
                if (lost > 0 && !note("log lines lost while the file could not be written (lost=$lost)")) lostLines.addAndGet(lost)
                if (!journal.append(line)) lostLines.incrementAndGet()
            }
        }

        private fun <T> holdingTheFile(use: () -> T): T = lock.withLock {
            writePending()
            use()
        }

        /** Waits until every line logged so far is in the file, for a process
         *  that may be about to end; about a second at most, for a file that
         *  hangs (`aFileThatHangsDoesNotHoldAThreadThatWaitsForIt`), by the
         *  clock, since a background thread oversleeps
         *  (`longSleepsDoNotStretchTheWaitForAFileThatHangs`). */
        fun awaitWritten(pause: () -> Unit = { Thread.sleep(1) }) {
            val startNs = System.nanoTime()
            while (System.nanoTime() - startNs < 1_000_000_000L) {
                // The queue first: its last line leaves it under the lock.
                if (pending.isEmpty() && !lock.isLocked) return
                pause()
            }
        }

        /** For [LogRedaction.maskStoredFilesOnce]; [root] is the external files root. */
        internal fun maskStoredLines(root: File): Boolean = holdingTheFile {
            LogRedaction.maskFilesIn(File(root, JOURNAL_DIR), { it.name == FILE_NAME }, LogRedaction::shareable)
        }

        /**
         * Neutralise control characters before an event is written. Event
         * strings interpolate untrusted BLE device names
         * (`journal("radar link start $name")`), and a name containing a
         * newline would otherwise forge or split lines in the one-line-per-event
         * journal the Debug screen renders as an audit trail. Each ISO control
         * char (CR, LF, tab, NUL, C0/C1, DEL) becomes a single space, keeping
         * every event on exactly one line. Applied here at the boundary so every
         * current and future caller is covered, not just the name sites.
         */
        internal fun sanitizeEvent(event: String): String = buildString(event.length) {
            for (c in event) append(if (c.isISOControl()) ' ' else c)
        }
    }
}
