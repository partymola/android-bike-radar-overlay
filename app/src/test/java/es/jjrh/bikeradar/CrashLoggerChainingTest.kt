// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * Locks the safety-critical wiring contract of [CrashLogger.install]: the
 * installed handler must ALWAYS delegate to the previous default handler so the
 * platform still terminates the process - crash logging must never mask or
 * swallow the original crash - and it must write a report en route. The pure
 * formatting/prune logic is covered by [CrashLoggerTest]; this covers the
 * handler wiring, which is the part that actually keeps the process behaving on
 * a real crash.
 */
@RunWith(RobolectricTestRunner::class)
class CrashLoggerChainingTest {

    @Test fun installedHandlerChainsToPreviousAndWritesReport() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var chained: Throwable? = null
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, t -> chained = t }
            CrashLogger.resetForTest()
            CrashLogger.install(ctx) { 123_000L }

            val handler = Thread.getDefaultUncaughtExceptionHandler()!!
            val boom = RuntimeException("kaboom")
            handler.uncaughtException(Thread.currentThread(), boom)

            assertSame("previous handler must always be invoked", boom, chained)

            val dir = File(ctx.getExternalFilesDir(null), CrashLogger.CRASH_DIR)
            val reports = dir.listFiles { f -> f.name.startsWith(CrashLogger.FILE_PREFIX) }
            assertTrue("a crash report was written", (reports?.size ?: 0) >= 1)
            // The suite runs the debug variant, whose stamp names a commit, or
            // `unknown` in a checkout with no git history.
            val stamp = Regex("\nbuild: app version=\\S+ code=[0-9]+ build=debug commit=([0-9a-f]{7,}(-dirty)?|unknown)\n")
            val texts = reports!!.map { it.readText() }
            assertTrue(texts.joinToString(), texts.any { stamp.containsMatchIn(it) })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test fun installedHandlerChainsEvenWhenTheWriteFails() {
        // The safety contract: even if writing the report throws (storage gone),
        // the previous handler must still be invoked so the process dies normally.
        // A regression that moved the chaining call inside the try would fail here.
        val real = ApplicationProvider.getApplicationContext<Context>()
        val failing = object : ContextWrapper(real) {
            override fun getApplicationContext(): Context = this
            override fun getExternalFilesDir(type: String?): File? = throw java.io.IOException("storage unavailable")
        }
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var chained: Throwable? = null
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, t -> chained = t }
            CrashLogger.resetForTest()
            CrashLogger.install(failing) { 1L }
            val boom = RuntimeException("kaboom")
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), boom)
            assertSame("previous handler must run even when the write fails", boom, chained)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test fun handlerInvokesEmergencyFlushBeforeTheReport() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        fun reports() = File(ctx.getExternalFilesDir(null), CrashLogger.CRASH_DIR).list().orEmpty().size
        var reportsAtFlush: Int? = null
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
            CrashLogger.resetForTest()
            CrashLogger.install(ctx) { 1L }
            CrashLogger.emergencyFlush = { reportsAtFlush = reports() }
            Thread.getDefaultUncaughtExceptionHandler()!!
                .uncaughtException(Thread.currentThread(), RuntimeException("kaboom"))
            assertEquals("the flush runs, with no report written yet", 0, reportsAtFlush)
            assertEquals(1, reports())
        } finally {
            CrashLogger.emergencyFlush = null
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test fun flushFailureMasksNeitherTheReportNorTheChain() {
        // The flush is best-effort: a throwing flush hook must not stop the
        // crash report from being written nor the previous handler from running.
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var chained: Throwable? = null
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, t -> chained = t }
            CrashLogger.resetForTest()
            CrashLogger.install(ctx) { 456_000L }
            CrashLogger.emergencyFlush = { throw IllegalStateException("flush boom") }
            val boom = RuntimeException("kaboom")
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), boom)
            assertSame("previous handler must run despite the flush failure", boom, chained)
            val dir = File(ctx.getExternalFilesDir(null), CrashLogger.CRASH_DIR)
            val reports = dir.listFiles { f -> f.name.startsWith(CrashLogger.FILE_PREFIX) }
            assertTrue("report still written despite the flush failure", (reports?.size ?: 0) >= 1)
        } finally {
            CrashLogger.emergencyFlush = null
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    /** The log's own thread is held until the handler waits for it. */
    @Test fun theLinesLoggedJustBeforeACrashAreWritten() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory("linkjournal").toFile()
        val crashing = Thread.currentThread()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        var atDeath = ""
        try {
            Thread.setDefaultUncaughtExceptionHandler { _, _ ->
                atDeath = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).let { if (it.exists()) it.readText() else "" }
            }
            CrashLogger.resetForTest()
            CrashLogger.install(ctx) { 1L }
            LinkEventJournal({
                val end = System.nanoTime() + 5_000_000_000L
                while (crashing.stackTrace.none { it.methodName == "awaitWritten" } && System.nanoTime() < end) Thread.sleep(1)
                root
            }).log("radar V2 stream live")
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(crashing, RuntimeException("kaboom"))
            assertTrue("got: $atDeath", atDeath.endsWith(" radar V2 stream live\n"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test fun secondInstallIsANoOp() {
        // The install-once guard (the CI-OOM fix): once installed, a second
        // install must NOT chain another handler. A regression that dropped the
        // guard would replace the handler reference and reintroduce the per-test
        // handler-chain leak.
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val original = Thread.getDefaultUncaughtExceptionHandler()
        try {
            CrashLogger.resetForTest()
            CrashLogger.install(ctx) { 1L }
            val afterFirst = Thread.getDefaultUncaughtExceptionHandler()
            CrashLogger.install(ctx) { 1L }
            assertSame(
                "second install must be a no-op (handler reference unchanged)",
                afterFirst,
                Thread.getDefaultUncaughtExceptionHandler(),
            )
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }
}
