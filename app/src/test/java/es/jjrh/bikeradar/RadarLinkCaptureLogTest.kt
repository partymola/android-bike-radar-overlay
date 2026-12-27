// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.os.SystemClock
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.FileWriter
import java.nio.file.Files
import java.time.Duration

/** What the link writes to the capture log, and when the file opens and
 *  closes, the setup transcript included. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkCaptureLogTest : RadarLinkHarness() {

    // ── setup transcript: the capture log's reach ───────────────────────────────

    /** With the transcript off, a handshake-failing radar produces no capture
     *  file at all - the file opens only after a successful handshake. Pinned
     *  so the transcript path cannot quietly become the default. */
    @Test fun transcriptOffKeepsCaptureClosedThroughAnAbort() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-off").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar handshake aborted at tx-char-missing (quick reconnect)") })

        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        assertTrue(
            "no capture file for an aborting radar with the transcript off",
            !dir.exists() || dir.listFiles().isNullOrEmpty(),
        )
        controller.forceReconnect()
    }

    /** With the transcript on, the file opens before the connect and one file
     *  accumulates the retries: the abort reason and the discovered-service
     *  line - both dropped on the null writer otherwise - are in it. */
    @Test fun transcriptOnCapturesTheAbortingHandshakeAcrossRetries() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-on").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = capture,
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar handshake aborted at tx-char-missing (quick reconnect)") })
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        capture.flushNow()
        val files = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!
        assertEquals("retries accumulate into one file, not one per attempt", 1, files.size)
        val lines = files.single().readLines()
        assertTrue(
            "the abort reason must be in the transcript: $lines",
            lines.any { it.contains("# script: ABORT: handshake TX characteristic not found") },
        )
        assertTrue(
            "the discovered-service line must be in the transcript",
            lines.any { it.startsWith("# services discovered status=") },
        )

        // The file the retries accumulated into still closes when the loop
        // exits, or the transcript never gzips and never appears in the Debug
        // screen's shareable list.
        controller.forceReconnect()
        assertTrue(
            "the transcript must close and gzip when the reconnect loop exits",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
    }

    /**
     * Turning the transcript toggle off closes the accumulated file, WITHOUT
     * the loop being cancelled. This is the route the app itself tells riders
     * to use ("turn it off when you're done: the log appears in the list once
     * it closes"), and it works only because the pref is read per attempt: a
     * tidy-up hoisting that read out of the attempt would leave every rider
     * who follows the on-screen instruction with a file that never appears.
     */
    @Test fun turningTheTranscriptOffClosesTheAccumulatedFile() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-toggled-off").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        p.setupTranscriptEnabled = false

        assertTrue(
            "the transcript must close and gzip once the toggle goes off, with the loop still running",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
        controller.forceReconnect()
    }

    /**
     * Turning the capture-log MASTER switch off closes an open transcript at
     * the next attempt. The transcript spans the reconnect loop, so without
     * this the switch stops governing the file it opened, while its own
     * subtitle promises it takes effect on the next radar connection.
     */
    @Test fun turningCaptureLoggingOffClosesAnOpenTranscript() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-master-off").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        // Reads the live pref rather than a constant, which is what makes the
        // switch reachable from inside the manager at all.
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = CaptureLogManager(
                externalFilesDir = { root },
                captureLoggingEnabled = { p.captureLoggingEnabled },
            ),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        p.captureLoggingEnabled = false

        assertTrue(
            "the master switch must close the open transcript at the next attempt",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
        // And nothing reopens behind it while the loop keeps retrying.
        val before = link.openCount
        assertTrue(pumpUntil { link.openCount >= before + 2 })
        assertTrue(
            "no new plain log may be opened once logging is off",
            File(root, CaptureLogManager.CAPTURE_DIR)
                .listFiles()?.none { it.name.endsWith(".log") } ?: true,
        )
        controller.forceReconnect()
    }

    /** Transcript off, working radar: the per-attempt lifecycle is untouched -
     *  the file opens after the handshake and closes (gzipped) on teardown. */
    @Test fun captureClosesPerAttemptWithTranscriptOff() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-off-ok").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        val controller = controller(
            link,
            prefs = p,
            captureLog = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })

        // Radar drops; the reconnect loop stays alive. The attempt's file must
        // gzip NOW, not when the loop eventually exits.
        requireNotNull(link.cb).onConnectionStateChange(
            requireNotNull(link.gatt),
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_DISCONNECTED,
        )
        assertTrue(
            "the attempt's file must gzip on teardown while the loop is still running",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
        controller.forceReconnect()
    }

    /** What the journal says of the capture log when it takes [closeMs] to
     *  close as the link ends, or with [byTheLoop] as the reconnect loop does,
     *  the phone having slept for [asleepMs] of it. */
    private suspend fun TestScope.journalledAfterAClose(closeMs: Long, asleepMs: Long = 0L, byTheLoop: Boolean = false): List<String> {
        val link = Link()
        val root = Files.createTempDirectory("radar-slow-close").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = byTheLoop
        val capture = CaptureLogManager(
            externalFilesDir = { root },
            captureLoggingEnabled = { true },
            openFile = {
                object : FileWriter(it) {
                    override fun close() {
                        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(asleepMs))
                        ShadowSystemClock.advanceBy(Duration.ofMillis(closeMs - asleepMs))
                        super.close()
                    }
                }
            },
        )
        val controller = controller(link, prefs = p, captureLog = capture, clock = SystemClock::elapsedRealtime)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        requireNotNull(link.cb).onConnectionStateChange(
            requireNotNull(link.gatt),
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_DISCONNECTED,
        )
        assertTrue("journal=$journal", pumpUntil { journalHas("radar reconnect in ") })
        fun lines() = journal.filter { "capture log" in it }
        assertTrue("the transcript stays open for the next attempt", !byTheLoop || lines().isEmpty())
        controller.forceReconnect()
        if (byTheLoop) pumpUntil { lines().isNotEmpty() }
        return lines()
    }

    /** The reconnect waits for the file to close, and nothing else says why it
     *  is late. */
    @Test fun aSlowCaptureLogCloseIsJournalledWithItsLength() = runTest {
        assertEquals(listOf("radar capture log took 5 s to close"), journalledAfterAClose(5_900L))
    }

    /** The setup transcript, which stays open until the loop ends. */
    @Test fun theLoopsOwnSlowCaptureLogCloseIsJournalledToo() = runTest {
        assertEquals(listOf("radar capture log took 5 s to close"), journalledAfterAClose(5_900L, byTheLoop = true))
    }

    @Test fun anOrdinaryCaptureLogCloseIsNotJournalled() = runTest {
        assertEquals(emptyList<String>(), journalledAfterAClose(4_999L))
    }

    /** A phone that slept through a close had no slow storage. */
    @Test fun aCaptureLogCloseThePhoneSleptThroughIsNotJournalled() = runTest {
        assertEquals(emptyList<String>(), journalledAfterAClose(1_804_999L, asleepMs = 1_800_000L))
    }

    /** A capture log is shared as a file nothing masks, so it holds no device
     *  name, even with the transcript on. */
    @Test fun aCaptureLogNeverCarriesTheRadarsName() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-capture-name").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)

        // A serial longer than a millisecond stamp, so no stamp can hold it.
        controller.start("XYZ73521948260573", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })

        capture.flushNow()
        val text = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readText()
        assertTrue("the transcript must have reached the handshake: $text", text.contains("# script: handshake complete"))
        assertFalse(text, text.contains("XYZ"))
        assertFalse(text, text.contains("73521948260573"))
        controller.forceReconnect()
    }

    /** The radar sends a status frame, with the rider's speed, as its stream
     *  starts: after the stream's subscribe and before the file opens. The
     *  decoder reads it, so a replay needs it too, after the whole header,
     *  since a replay tool may stop reading the header at the first frame. */
    @Test fun aFrameSentWhileTheConnectionIsSetUpIsCapturedAfterTheHeader() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-capture-early").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        val v2Cccd = requireNotNull(link.gatt).getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2).getDescriptor(Uuids.CCCD)

        @Suppress("DEPRECATION")
        fun v2Subscribed() = v2Cccd.value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
        assertTrue(pumpUntil { v2Subscribed() })
        assertFalse("still inside the handshake; journal=$journal", journalHas("radar handshake complete"))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, fullStatusFrame)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
        assertEquals("the status frame's speed", 5f, RadarStateBus.state.value.bikeSpeedMs)

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        assertTrue(lines.first(), lines.first().startsWith("# bike-radar capture started"))
        val packets = lines.map { it.split(" ") }.filter { it.size == 3 && it[1] == "3204" }
        assertEquals("lines=$lines", listOf(fullStatusFrame, v2TargetFrame), packets.map { it[2] })
        assertTrue("stamps in file order: $packets", packets[0][0].toLong() <= packets[1][0].toLong())
        val firstFrame = lines.indexOfFirst { it.split(" ").let { p -> p.size == 3 && p[1] == "3204" } }
        listOf("# bike-radar capture started", "# format: ", "# app ", "# clock ", "# radar_fw ", "# settings ").forEach { header ->
            assertTrue("$header before the first frame; lines=$lines", lines.take(firstFrame).any { it.startsWith(header) })
        }
        // The handshake's replies, the device-ID frame among them, stay out,
        // and so does the serial read.
        assertFalse("lines=$lines", lines.any { " 2811 " in it })
        assertFalse("lines=$lines", lines.any { "2a25" in it })
        controller.forceReconnect()
    }

    /** With the setup transcript the file is already open when the stream
     *  starts, so the status frame goes in as it arrives, inside the
     *  transcript and ahead of the firmware line. */
    @Test fun aFrameSentWhileTheConnectionIsSetUpGoesInAsItArrivesWithTheTranscript() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-capture-transcript").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        val v2Cccd = requireNotNull(link.gatt).getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2).getDescriptor(Uuids.CCCD)

        @Suppress("DEPRECATION")
        fun v2Subscribed() = v2Cccd.value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
        assertTrue(pumpUntil { v2Subscribed() })
        assertFalse("still inside the handshake; journal=$journal", journalHas("radar handshake complete"))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, fullStatusFrame)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        val status = lines.indexOfFirst { it.endsWith(" 3204 $fullStatusFrame") }
        val firmware = lines.indexOfFirst { it.startsWith("# radar_fw ") }
        val sequenceDone = lines.indexOfFirst { it.startsWith("# script: DIS-CCCD-DIS sequence complete") }
        assertTrue("lines=$lines", status in 0 until firmware)
        assertTrue("lines=$lines", status in 0 until sequenceDone)
        controller.forceReconnect()
    }

    /** Settings away from every default, so a header written from defaults,
     *  or from a different snapshot, cannot match. */
    private fun riderSettings(p: Prefs) {
        p.alertMaxDistanceM = 33
        p.closingSpeedCeilingMs = 40
    }

    /** The capture header carries the alert settings beside the firmware line,
     *  so a replay knows which settings the ride was decided with. */
    @Test fun theCaptureHeaderRecordsTheAlertSettings() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-alert-settings").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        riderSettings(p)
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        val fw = lines.indexOfFirst { it.startsWith("# radar_fw ") }
        assertTrue("no firmware line: $lines", fw >= 0)
        val settings = lines[fw + 1]
        assertTrue(settings, settings.startsWith("# settings alert_max_m=33 "))
        assertTrue(settings, settings.endsWith(" ceiling_mps=40"))
        controller.forceReconnect()
    }

    /** The legacy stream's capture carries the same header: a range-only
     *  radar's ride is replayed too, and its reports come from hardware
     *  nobody here owns. */
    @Test fun theLegacyCaptureHeaderRecordsTheAlertSettings() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-legacy-settings").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        riderSettings(p)
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        assertTrue("no firmware line: $lines", lines.any { it.startsWith("# radar_fw rev=") })
        val settings = lines.single { it.startsWith("# settings ") }
        assertTrue(settings, settings.startsWith("# settings alert_max_m=33 "))
        assertTrue(settings, settings.endsWith(" ceiling_mps=40"))
        controller.forceReconnect()
    }
}
