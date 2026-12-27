// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.FileWriter
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * Robolectric (for android.util.Log used by the manager + CaptureLogFiles).
 * Covers the open/close/gzip lifecycle and the opt-in guard - the part that was
 * untested before the extraction (prune + file-shape are covered by
 * CaptureLogFilesTest and BikeRadarServiceSmokeTest).
 */
@RunWith(RobolectricTestRunner::class)
class CaptureLogManagerTest {

    /** Lines `open()` writes before any traffic: started, format, build
     *  stamp, clock anchor. Asserting "in the header" rather than "somewhere
     *  in the file" is what stops a write drifting to close(), where a
     *  crash-truncated log would carry neither. */
    private val headerLines = 4

    @Test fun openIsANoOpWhenLoggingDisabled() {
        val root = Files.createTempDirectory("caplog").toFile()
        var name: String? = "sentinel"
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { false },
            onActiveName = { name = it },
        )
        m.open()
        m.clog("must-not-be-written")
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        assertFalse("no log file created when disabled", dir.exists() && (dir.listFiles()?.isNotEmpty() ?: false))
        assertEquals("active name untouched when disabled", "sentinel", name)
    }

    @Test fun openWithAFileAlreadyOpenKeepsWritingToIt() {
        // Setup-transcript mode opens at connection start and the existing
        // post-handshake open() then fires on the same connection; rotating
        // would orphan the transcript half. One file, one header, all lines.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
        )
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)

        m.open()
        m.clog("# script: before")
        m.open()
        m.clog("# script: after")
        m.close()

        val gz = dir.listFiles()!!.single()
        val lines = readLines(gz)
        assertEquals("one header only", 1, lines.count { it.startsWith("# bike-radar capture started") })
        assertTrue("pre-second-open line kept", lines.contains("# script: before"))
        assertTrue("post-second-open line kept", lines.contains("# script: after"))
    }

    @Test fun openClosesAnOpenFileWhenLoggingHasBeenSwitchedOff() {
        // A setup transcript spans the reconnect loop, so it is open across a
        // rider switching the master toggle off mid-loop. open() runs at the
        // top of every attempt, so it is the call that has to honour the
        // switch: returning early would leave the file it opened recording a
        // ride the toggle now forbids.
        val root = Files.createTempDirectory("caplog").toFile()
        var enabled = true
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { enabled },
        )
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)

        m.open()
        m.clog("# script: while the toggle was on")
        assertTrue("a plain log is open", dir.listFiles()!!.any { it.name.endsWith(".log") })

        enabled = false
        m.open()

        assertTrue(
            "the open file must be closed and gzipped, not left recording",
            dir.listFiles()!!.any { it.name.endsWith(".log.gz") },
        )
        assertFalse(
            "no plain log may be left open",
            dir.listFiles()!!.any { it.name.endsWith(".log") },
        )

        // And nothing reopens while it stays off.
        m.open()
        m.clog("must-not-be-written")
        assertEquals(
            "no second file while logging is off",
            1,
            dir.listFiles()!!.size,
        )
    }

    @Test fun aSecondOpenDuringTheFirstDoesNotOrphanTheInstalledWriter() {
        // The recheck inside open()'s install guards a concurrent open(), not a
        // close, and it needs no threads to drive: buildStamp() is invoked
        // before the writer is constructed, so a re-entrant stamp lambda makes
        // the inner call install first and the outer take the loser path.
        // Asserting on the onActiveName count rather than on file contents
        // keeps this independent of the same-second filename collision.
        val root = Files.createTempDirectory("caplog").toFile()
        val names = mutableListOf<String?>()
        var reentered = false
        lateinit var m: CaptureLogManager
        m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            onActiveName = { names += it },
            buildStamp = {
                if (!reentered) {
                    reentered = true
                    m.open()
                }
                "# app version=9.9.9 code=99 build=debug commit=deadbee"
            },
        )

        m.open()

        assertTrue("the re-entrant open must actually have run", reentered)
        assertEquals(
            "exactly one writer may be installed; the loser must not overwrite it. Saw: $names",
            1,
            names.count { it != null },
        )
    }

    @Test fun everyFileHeaderCarriesTheBuildStamp() {
        // Per-file, not per-process: a mid-ride radar drop opens a second file
        // and it must be attributable to the same build as the first.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            buildStamp = { "# app version=9.9.9 code=99 build=debug commit=deadbee" },
        )
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)

        m.open()
        m.clog("first-ride-line")
        m.close()
        // Names carry second resolution, so a same-second reopen would reuse
        // the filename and overwrite the first archive. Move it aside so this
        // asserts the per-file invariant rather than the wall clock.
        val kept = File(root, "kept-first.log.gz")
        assertTrue("first archive moved aside", dir.listFiles()!!.single().renameTo(kept))
        m.open()
        m.clog("after-the-drop")
        m.close()

        val second = dir.listFiles { f -> f.name.endsWith(".log.gz") }!!.single()
        val expected = "# app version=9.9.9 code=99 build=debug commit=deadbee"
        val counts = listOf(kept, second).map { gz -> readLines(gz).count { it == expected } }
        assertEquals("both sides of the drop stamped exactly once", listOf(1, 1), counts)
        // In the HEADER, not merely somewhere in the file: moving the write to
        // close() would keep the counts above at 1 while a crash-truncated log
        // - the case this feature exists to diagnose - carried no stamp.
        val inHeader = listOf(kept, second).map { gz -> readLines(gz).take(headerLines).count { it == expected } }
        assertEquals("stamped within the header of both files", listOf(1, 1), inHeader)
    }

    @Test fun theClockAnchorFormatNamesBothBases() {
        // Pure formatter. Both keys are load-bearing for a reader: without
        // the names, two bare numbers on a line cannot say which base is
        // which, and subtracting them the wrong way round is silent.
        assertEquals(
            "# clock unix_ms=1787739158644 mono_ms=636270669",
            CaptureLogManager.anchorLine(1787739158644L, 636270669L),
        )
    }

    @Test fun theDefaultClockWiringWritesBothBasesTheRightWayRound() {
        // Constructs without clockAnchor, so this exercises the production
        // default. The two readings are of different bases, and which is
        // which is the whole point: a wall clock is epoch-scale, a
        // monotonic one counts from boot. Swapping them, or sampling one
        // clock twice, produces a line that still parses.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.open()
        m.clog("a-line")
        m.close()

        val gz = File(root, CaptureLogManager.CAPTURE_DIR)
            .listFiles { f -> f.name.endsWith(".log.gz") }!!.single()
        val line = readLines(gz).take(headerLines).single { it.startsWith("# clock ") }
        val unixMs = line.substringAfter("unix_ms=").substringBefore(' ').toLong()
        val monoMs = line.substringAfter("mono_ms=").toLong()
        // Epoch millis at the start of 2026. Any wall clock this app runs
        // under is past it; reaching it as an uptime would take 56,000
        // years. The two bands cannot both be satisfied by one clock, which
        // is what makes this catch a swap or a doubled sample rather than
        // just a well-formed line.
        val epochFloorMs = 1_767_225_600_000L
        assertTrue("unix_ms must be epoch-scale, got $unixMs", unixMs > epochFloorMs)
        assertTrue("mono_ms must be an uptime, not an epoch, got $monoMs", monoMs in 0 until epochFloorMs)
    }

    @Test fun theDefaultStampWiringWritesARealBuildLine() {
        // This constructs CaptureLogManager WITHOUT buildStamp, so it exercises
        // the production default that BikeRadarService actually ships with.
        // Executing that line is not the same as pinning it: mutating the
        // default to { "" } leaves every other test green.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.open()
        m.clog("a-line")
        m.close()

        val gz = File(root, CaptureLogManager.CAPTURE_DIR)
            .listFiles { f -> f.name.endsWith(".log.gz") }!!.single()
        val stamp = readLines(gz).take(headerLines).single { it.startsWith("# app version=") }
        assertTrue("default wiring must name the build type: $stamp", stamp.contains(" build=debug"))
        assertTrue(
            "default wiring must carry a resolved commit, not a shaped placeholder: $stamp",
            Regex(" commit=[0-9a-f]{7,}(-dirty)?$").containsMatchIn(stamp),
        )
    }

    private fun readLines(gz: File): List<String> = GZIPInputStream(gz.inputStream())
        .bufferedReader().use { it.readLines() }

    @Test fun openWritesAFileAndCloseGzipsIt() {
        val root = Files.createTempDirectory("caplog").toFile()
        var name: String? = null
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            onActiveName = { name = it },
        )
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)

        m.open()
        assertNotNull("active name set on open", name)
        assertEquals("one active .log while open", 1, dir.listFiles { f -> f.name.endsWith(".log") }!!.size)

        m.clog("a-line")
        m.close()

        assertNull("active name cleared on close", name)
        assertEquals("plain .log gzipped away on close", 0, dir.listFiles { f -> f.name.endsWith(".log") }!!.size)
        assertEquals("one gzipped archive after close", 1, dir.listFiles { f -> f.name.endsWith(".log.gz") }!!.size)
    }

    @Test fun flushNowMakesBufferedLinesVisibleWithoutClosing() {
        // The crash path: writeLine buffers up to a flush window, so a line
        // logged just before a crash is only on disk if flushNow pushes it.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
        )
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        m.open()
        m.clog("buffered-tail-line")
        m.flushNow()
        val active = dir.listFiles { f -> f.name.endsWith(".log") }!!.single()
        assertTrue(
            "flushed line on disk while the file is still open",
            active.readText().contains("buffered-tail-line"),
        )
        m.close()
    }

    @Test fun flushNowIsANoOpWithNoOpenFile() {
        // Crash before open / after close: the hook must be safe to call.
        CaptureLogManager(externalFilesDir = { null }, captureLoggingEnabled = { true }).flushNow()
    }

    @Test fun openIsANoOpWhenExternalDirIsNull() {
        // No external storage (e.g. ejected/unavailable): open must bail before
        // touching the filesystem, leaving no active file.
        var name: String? = "sentinel"
        val m = CaptureLogManager(
            externalFilesDir = { null },
            captureLoggingEnabled = { true },
            onActiveName = { name = it },
        )
        m.open()
        m.clog("must-not-write")
        assertEquals("no active name when external dir is null", "sentinel", name)
    }

    @Test fun closeWithoutAnOpenFileIsClean() {
        // close() before any open(): closedName is null, so the gzip step is
        // skipped and nothing is created or thrown.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.close()
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        assertFalse("no file created by a bare close", dir.exists() && (dir.listFiles()?.isNotEmpty() ?: false))
    }

    @Test fun pruneGzipsAPlainStragglerLeftByAPriorSession() {
        // A crash before close (or a pre-gzip install) leaves a plain .log above
        // the useful-size threshold. prune must backfill-gzip it, not drop it.
        val root = Files.createTempDirectory("caplog").toFile()
        val dir = File(root, CaptureLogManager.CAPTURE_DIR).apply { mkdirs() }
        val body = "x".repeat(CaptureLogManager.MIN_USEFUL_LOG_BYTES.toInt() + 100)
        File(dir, "bike-radar-capture-20260101-000000.log").writeText(body)

        CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }).prune()

        assertEquals("plain log gzipped by backfill", 0, dir.listFiles { f -> f.name.endsWith(".log") }!!.size)
        assertEquals("one archive remains", 1, dir.listFiles { f -> f.name.endsWith(".log.gz") }!!.size)
    }

    @Test fun pruneDropsAHeaderOnlyLogButKeepsARealOne() {
        // The size gate: a header-only stub (under MIN_USEFUL_LOG_BYTES) is a
        // session where the radar never connected - dropped; a real session is
        // kept (and backfill-gzipped).
        val root = Files.createTempDirectory("caplog").toFile()
        val dir = File(root, CaptureLogManager.CAPTURE_DIR).apply { mkdirs() }
        File(dir, "bike-radar-capture-20260101-000001.log").writeText("# header only")
        val real = "x".repeat(CaptureLogManager.MIN_USEFUL_LOG_BYTES.toInt() + 100)
        File(dir, "bike-radar-capture-20260101-000002.log").writeText(real)

        CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }).prune()

        assertEquals(
            "header-only dropped, the real session kept",
            1,
            dir.listFiles { f -> CaptureLogFiles.isCaptureLog(f) }!!.size,
        )
    }

    @Test fun clogPacketWritesATaggedHexLine() {
        val root = Files.createTempDirectory("caplog").toFile()
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.open()
        // UUID segment chars 4..7 are the tag; bytes render as lowercase hex.
        m.clogPacket(UUID.fromString("6a4e3204-0000-1000-8000-00805f9b34fb"), byteArrayOf(0x01, 0xAB.toByte()))
        m.close()
        val gz = dir.listFiles { f -> f.name.endsWith(".log.gz") }!!.single()
        val text = GZIPInputStream(gz.inputStream()).bufferedReader().use { it.readText() }
        assertTrue("packet line carries the char tag", text.contains(" 3204 "))
        assertTrue("packet line carries the lowercase hex payload", text.contains(" 3204 01ab"))
    }

    @Test fun openSurvivesAFileWriterFailure() {
        // externalFilesDir points at a regular FILE, so the captures subdir can't
        // be created and FileWriter throws - open must swallow it and stay inert.
        val notADir = Files.createTempFile("caplog", ".tmp").toFile()
        var name: String? = "sentinel"
        val m = CaptureLogManager(
            externalFilesDir = { notADir },
            captureLoggingEnabled = { true },
            onActiveName = { name = it },
        )
        m.open()
        m.clog("must-not-throw")
        assertEquals("no active file when open failed", "sentinel", name)
    }

    @Test fun pruneIsANoOpWhenExternalDirIsNull() {
        // No external storage at prune time: bail before listing.
        CaptureLogManager(externalFilesDir = { null }, captureLoggingEnabled = { true }).prune()
    }

    @Test fun closeToleratesAMissingActiveFile() {
        // The active .log vanished before close ran (manual delete / external
        // cleanup): close must skip the gzip and not throw.
        val root = Files.createTempDirectory("caplog").toFile()
        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.open()
        dir.listFiles { f -> f.name.endsWith(".log") }!!.forEach { it.delete() }
        m.close()
        assertEquals("no archive produced from a vanished file", 0, dir.listFiles { f -> f.name.endsWith(".log.gz") }!!.size)
    }

    @Test fun pruneCapsTheCountKeepingTheNewestArchives() {
        // Already-gzipped archives over the cap: prune keeps the newest
        // MAX_CAPTURE_LOGS and drops the oldest, without re-gzipping.
        val root = Files.createTempDirectory("caplog").toFile()
        val dir = File(root, CaptureLogManager.CAPTURE_DIR).apply { mkdirs() }
        val over = CaptureLogManager.MAX_CAPTURE_LOGS + 5
        repeat(over) { i ->
            File(dir, "bike-radar-capture-2026010%02d.log.gz".format(i)).apply {
                writeText("gz")
                setLastModified(1_000_000L + i * 1000L) // deterministic age order
            }
        }
        CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }).prune()
        assertEquals(
            "count capped at MAX_CAPTURE_LOGS",
            CaptureLogManager.MAX_CAPTURE_LOGS,
            dir.listFiles { f -> CaptureLogFiles.isCaptureLog(f) }!!.size,
        )
    }

    // ── the radar's frames before the file opens ─────────────────────────────

    private fun archive(root: File) = File(root, CaptureLogManager.CAPTURE_DIR).listFiles { f -> f.name.endsWith(".log.gz") }!!.single()

    /** The 3204 payloads in the closed capture under [root], in file order. */
    private fun frames(root: File) = readLines(archive(root)).map { it.split(" ") }.filter { it.size == 3 && it[1] == "3204" }.map { it[2] }

    @Test fun heldFramesAreWrittenAfterTheWholeHeader() {
        // The link writes its firmware and settings lines after the open; a
        // frame arriving among them is still held, in arrival order.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x00, 0x14))
        m.open()
        m.clog("# radar_fw rev=1.0")
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01))
        m.clog("# settings alert_max_m=20")
        m.releaseHeldFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.close()
        assertEquals(listOf("040005000014", "0201", "0200"), frames(root))
        val lines = readLines(archive(root))
        assertEquals("lines=$lines", "# settings alert_max_m=20", lines[headerLines + 1])
        assertTrue("lines=$lines", lines[headerLines + 2].endsWith(" 3204 040005000014"))
    }

    @Test fun onlyTheRadarStreamIsHeld() {
        // The handshake's replies carry the device-ID frame, which an ordinary
        // capture leaves out. The range-only stream is written as it arrives.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.HANDSHAKE_RX, byteArrayOf(0x80.toByte(), 0x00, 0x01))
        m.clogPacket(Uuids.CHAR_BATTERY, byteArrayOf(0x3c))
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.clogPacket(Uuids.RADAR_V1, byteArrayOf(0x02))
        m.releaseHeldFrames()
        m.close()
        val lines = readLines(archive(root))
        assertFalse(lines.toString(), lines.any { " 2811 " in it })
        assertFalse(lines.toString(), lines.any { " 2a19 " in it })
        assertEquals(listOf("0200"), frames(root))
        assertTrue(lines.toString(), lines.indexOfFirst { it.endsWith(" 3203 02") } in 0 until lines.indexOfFirst { it.endsWith(" 3204 0200") })
    }

    @Test fun aHeldFrameKeepsTheStampItArrivedWith() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        Thread.sleep(20)
        m.open()
        m.releaseHeldFrames()
        m.close()
        val lines = readLines(archive(root))
        val openedAt = lines.single { it.startsWith("# clock ") }.substringAfter("unix_ms=").substringBefore(' ').toLong()
        val frameAt = lines[headerLines].substringBefore(' ').toLong()
        assertTrue("frame $frameAt, file opened $openedAt", frameAt < openedAt)
    }

    @Test fun aFrameLoggedWhileTheFileOpensIsHeldBehindTheEarlierOnes() {
        // The writer is in place before the header is written, and the radar's
        // callback thread can log a frame in between.
        val root = Files.createTempDirectory("caplog").toFile()
        lateinit var m: CaptureLogManager
        m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            onActiveName = { if (it != null) m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01)) },
        )
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertEquals(listOf("0200", "0201"), frames(root))
        assertTrue(readLines(archive(root))[headerLines].endsWith(" 3204 0200"))
    }

    @Test fun anOpenThatLosesToAConcurrentOneKeepsTheHold() {
        // Re-entrant through the stamp, as in
        // aSecondOpenDuringTheFirstDoesNotOrphanTheInstalledWriter: the inner
        // open installs first and the outer one loses.
        val root = Files.createTempDirectory("caplog").toFile()
        var reentered = false
        lateinit var m: CaptureLogManager
        m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            buildStamp = {
                if (!reentered) {
                    reentered = true
                    m.open()
                }
                "# app version=9.9.9 code=99 build=debug commit=deadbee"
            },
        )
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertTrue(reentered)
        assertEquals(listOf("0200"), frames(root))
    }

    @Test fun anOpenThatThrowsAfterItsFileOpenedKeepsTheHold() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            onActiveName = { if (it != null) throw IllegalStateException("x") },
        )
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertEquals(listOf("0200"), frames(root))
    }

    @Test fun releasedFramesReachTheDiskAtOnce() {
        // A hard kill early in a ride would otherwise lose them with the buffer.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x00, 0x14))
        m.open()
        m.releaseHeldFrames()
        val plain = File(root, CaptureLogManager.CAPTURE_DIR).listFiles { f -> f.name.endsWith(".log") }!!.single()
        assertTrue(plain.readText(), plain.readText().contains(" 3204 040005000014"))
        m.close()
    }

    @Test fun aReleaseWithNoFileOpenEndsTheHold() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.releaseHeldFrames()
        m.open()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01))
        m.close()
        assertEquals(listOf("0201"), frames(root))
    }

    // An open that opens no file drops what is held and ends the hold, so
    // neither those frames nor later ones reach a later file on the same
    // connection.

    @Test fun anOpenWithLoggingSwitchedOffDropsWhatIsHeld() {
        val root = Files.createTempDirectory("caplog").toFile()
        var enabled = true
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { enabled })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        enabled = false
        m.open()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x02))
        enabled = true
        m.open()
        m.releaseHeldFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01))
        m.close()
        assertEquals(listOf("0201"), frames(root))
    }

    @Test fun anOpenWithNoStorageDropsWhatIsHeld() {
        val root = Files.createTempDirectory("caplog").toFile()
        var storage: File? = null
        val m = CaptureLogManager(externalFilesDir = { storage }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x02))
        storage = root
        m.open()
        m.releaseHeldFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01))
        m.close()
        assertEquals(listOf("0201"), frames(root))
    }

    @Test fun anOpenThatFailsDropsWhatIsHeld() {
        // A plain file where the captures folder goes, so the file cannot be created.
        val root = Files.createTempDirectory("caplog").toFile()
        val blocker = File(root, CaptureLogManager.CAPTURE_DIR).apply { writeText("") }
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x02))
        assertTrue(blocker.delete())
        m.open()
        m.releaseHeldFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01))
        m.close()
        assertEquals(listOf("0201"), frames(root))
    }

    @Test fun nothingIsHeldWithLoggingOff() {
        val root = Files.createTempDirectory("caplog").toFile()
        var enabled = false
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { enabled })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        enabled = true
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertEquals(emptyList<String>(), frames(root))
    }

    @Test fun aHoldWithAFileOpenWritesFramesAtOnce() {
        // The setup transcript opens the file before the connect, so a frame
        // goes in where it arrives, ahead of the lines written after it.
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.open()
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.open()
        m.clog("# radar_fw rev=1.0")
        m.releaseHeldFrames()
        m.close()
        assertEquals(listOf("0200"), frames(root))
        val lines = readLines(archive(root))
        assertTrue(lines.toString(), lines.indexOfFirst { it.endsWith(" 3204 0200") } in 0 until lines.indexOf("# radar_fw rev=1.0"))
    }

    @Test fun closeDropsWhatIsHeld() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00))
        m.close()
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertEquals(emptyList<String>(), frames(root))
    }

    @Test fun aNewHoldStartsEmpty() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        repeat(257) { m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x00)) }
        m.holdRadarFrames()
        m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, 0x01))
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertEquals(listOf("0201"), frames(root))
        assertFalse(readLines(archive(root)).any { it.endsWith(" not kept") })
    }

    @Test fun pastTheCapTheEarliestFramesAreKeptAndTheRestCounted() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        repeat(259) { i -> m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, i.toByte())) }
        m.open()
        m.releaseHeldFrames()
        m.close()
        val kept = frames(root)
        assertEquals(256, kept.size)
        assertEquals("0200", kept.first())
        assertEquals("02ff", kept.last())
        val lines = readLines(archive(root))
        val note = lines.indexOf("# 3 radar frames before the file opened were not kept")
        assertEquals("lines=$lines", lines.indexOfLast { it.endsWith(" 3204 02ff") } + 1, note)
    }

    @Test fun oneFramePastTheCapIsCountedInTheSingular() {
        val root = Files.createTempDirectory("caplog").toFile()
        val m = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        m.holdRadarFrames()
        repeat(257) { i -> m.clogPacket(Uuids.RADAR_V2, byteArrayOf(0x02, i.toByte())) }
        m.open()
        m.releaseHeldFrames()
        m.close()
        assertTrue(readLines(archive(root)).contains("# 1 radar frame before the file opened was not kept"))
    }

    // ── a close that hangs ───────────────────────────────────────────────────

    /** A log with one line in it, being closed by a thread of its own that
     *  hangs until [release]. */
    private class HungClose {
        val root: File = Files.createTempDirectory("caplog").toFile()
        private val hung = CountDownLatch(1)
        val release = CountDownLatch(1)

        @Volatile var name: String? = null

        @Volatile var closed = false
        var opened = 0
        val log = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            onActiveName = { name = it },
            openFile = {
                opened++
                object : FileWriter(it) {
                    override fun close() {
                        hung.countDown()
                        release.await(60, TimeUnit.SECONDS)
                        super.close()
                        closed = true
                    }
                }
            },
        )
        private val closer: Thread

        init {
            log.open()
            log.clog("the ride's last line")
            closer = thread { log.close() }
            assertTrue(hung.await(10, TimeUnit.SECONDS))
        }

        fun finish() {
            release.countDown()
            closer.join(10_000L)
            assertFalse(closer.isAlive)
        }
    }

    @Test fun aCloseThatHangsHoldsNoThreadThatLogs() {
        val file = HungClose()
        val caller = thread {
            file.log.clog("walk-away tick line")
            file.log.clogPacket(Uuids.CHAR_BATTERY, byteArrayOf(0x3c))
        }
        caller.join(5_000L)
        val held = caller.isAlive
        file.finish()
        assertFalse("a thread that logs waits for the close", held)
        assertEquals("the ride's last line", readLines(archive(file.root)).last())
    }

    /** Whether [call], made while the close hangs, returned with the file complete. */
    private fun completeAfter(call: (CaptureLogManager) -> Unit): Boolean {
        val file = HungClose()
        var complete = false
        val caller = thread {
            call(file.log)
            complete = file.closed
        }
        // Until it waits, or is back already.
        val deadline = System.nanoTime() + 10_000_000_000L
        while (caller.state in setOf(Thread.State.NEW, Thread.State.RUNNABLE) && System.nanoTime() < deadline) Thread.sleep(1)
        file.finish()
        caller.join(10_000L)
        assertEquals("the ride's last line", readLines(archive(file.root)).last())
        return complete
    }

    /** The process ends once the crash handler is through. */
    @Test fun aCrashDuringACloseWaitsForTheFile() = assertTrue(completeAfter { it.flushNow() })

    /** As the service's stop makes, while the link closes its log. */
    @Test fun aSecondCloseReturnsOnceTheFileIsComplete() = assertTrue(completeAfter { it.close() })

    @Test fun aFileBeingClosedIsNeitherPrunedNorOpenedOver() {
        val file = HungClose()
        val dir = File(file.root, CaptureLogManager.CAPTURE_DIR)
        val log = dir.listFiles()!!.single()
        assertEquals("not for Delete all to remove", log.name, file.name)
        file.log.prune()
        file.log.open()
        assertEquals(listOf(log), dir.listFiles()!!.toList())
        // One opened within the same second would have the same name.
        assertEquals(1, file.opened)
        file.finish()
        assertNull(file.name)
        assertEquals("the ride's last line", readLines(archive(file.root)).last())
    }

    @Test fun anOpenThatLosesToAFileAlreadyBeingClosedInstallsNothing() {
        // Re-entrant through the stamp: the inner open's file is being closed,
        // and hangs, by the time the outer one installs.
        val root = Files.createTempDirectory("caplog").toFile()
        val names = mutableListOf<String?>()
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        var reentered = false
        var closer: Thread? = null
        lateinit var m: CaptureLogManager
        m = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            onActiveName = { names += it },
            buildStamp = {
                if (!reentered) {
                    reentered = true
                    m.open()
                    closer = thread(name = "closer") { m.close() }
                    assertTrue(hung.await(10, TimeUnit.SECONDS))
                }
                "# app version=9.9.9 code=99 build=debug commit=deadbee"
            },
            openFile = {
                object : FileWriter(it) {
                    override fun close() {
                        if (Thread.currentThread().name == "closer") {
                            hung.countDown()
                            release.await(60, TimeUnit.SECONDS)
                        }
                        super.close()
                    }
                }
            },
        )
        m.open()
        val installed = names.count { it != null }
        release.countDown()
        closer!!.join(10_000L)
        assertEquals("only the inner open's file: $names", 1, installed)
        assertNull(names.last())
    }
}
