// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BuildConfig
import es.jjrh.bikeradar.CrashLogger
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EBikeStateBus
import es.jjrh.bikeradar.HaFailure
import es.jjrh.bikeradar.HaFamily
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.HaHealthBus
import es.jjrh.bikeradar.KnownDevices
import es.jjrh.bikeradar.LinkEventJournal
import es.jjrh.bikeradar.PREFS_THROTTLE
import es.jjrh.bikeradar.PublicReport
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.RideHistoryStore
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowBuild
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The reads behind the report: what is on the phone reaches [PublicReport]
 * as counts, raw lines and flags, and storage that cannot be read is said so
 * rather than read as empty.
 */
@RunWith(RobolectricTestRunner::class)
class ReportGathererTest {

    @get:Rule val tmp = TemporaryFolder()

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val prefs = Prefs(ctx)

    private fun gather(root: File?, ha: Map<HaFamily, HaHealth> = emptyMap(), stage: EBikeStage = EBikeStage.NOT_STARTED) = gatherReportInput(ctx, prefs, root, ha, stage)

    @Test
    fun aPhoneWithFilesIsReadIntoTheReport() {
        val root = tmp.newFolder("files")
        var now = 1_000_000L
        val journal = LinkEventJournal({ root }, { now })
        journal.log("radar link start MyRadar")
        now += 2_000
        journal.log("radar handshake complete")
        val crashes = File(root, CrashLogger.CRASH_DIR).apply { mkdirs() }
        File(crashes, "${CrashLogger.FILE_PREFIX}a.log").apply { writeText("older") }.setLastModified(1_000)
        File(crashes, "${CrashLogger.FILE_PREFIX}b.log").apply { writeText("newer") }.setLastModified(2_000)
        File(crashes, "notes.txt").writeText("not a report")
        val captures = File(root, "captures").apply { mkdirs() }
        for (n in listOf("bike-radar-capture-a.log", "bike-radar-capture-b.log.gz", "bike-radar-capture-c.log", "other.log")) File(captures, n).writeText("x")

        prefs.setRadarPin("AA:BB:CC:00:00:01", "Pinned Radar", keepFirmwareRev = false)
        prefs.radarFirmwareRev = "4.20"
        prefs.radarLinkProbe = "since=5 svc=none out=no-gatt"
        prefs.dashcamMac = "AA:BB:CC:00:00:02"
        prefs.dashcamDisplayName = "Cam 58213"
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.alertVolume = 70
        prefs.alertMaxDistanceM = 30
        prefs.rideEndAfterMinutes = 10
        prefs.dirtyRestartCount = 4
        KnownDevices(ctx.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)).save(listOf("Known One" to "AA:BB:CC:00:00:03"))

        val input = gather(
            root,
            ha = mapOf(
                HaFamily.BATTERY to HaHealth.Ok,
                HaFamily.CLOSE_PASS to HaHealth.Error("http://my-home.example.net", cause = HaFailure.AUTH),
                HaFamily.RIDE_EDGE to HaHealth.Unknown,
            ),
            stage = EBikeStage.WAITING,
        )

        assertTrue(input.storageAvailable)
        assertEquals(3, input.captureLogCount)
        assertEquals(2, input.crashReportCount)
        assertEquals("newer", input.newestCrash)
        assertEquals(listOf("radar link start MyRadar", "radar handshake complete"), input.journalLines.map { it.substringAfter(' ').substringAfter(' ') })
        assertTrue(input.knownDeviceNames.containsAll(listOf("Pinned Radar", "Cam 58213", "Known One")))
        assertEquals(mapOf(HaFamily.BATTERY to null, HaFamily.CLOSE_PASS to HaFailure.AUTH), input.haOutcomes)
        assertEquals(EBikeStage.WAITING, input.eBikeStage)
        assertTrue(input.radarPinned)
        assertTrue(input.cameraSetUp)
        assertEquals("4.20", input.radarFirmware)
        assertEquals("since=5 svc=none out=no-gatt", input.radarProbe)
        assertEquals(70, input.alertVolume)
        assertEquals(30, input.alertDistanceM)
        assertEquals(10, input.rideEndAfterMin)
        assertEquals(4, input.uncleanRestarts)

        // What the journal's own writer wrote, through to the printed report.
        val report = PublicReport.build(input, now, TimeZone.getDefault())
        assertTrue(report, report.contains("\n-2s radar link start [radar]\n0s radar handshake complete\n"))
        assertFalse(report, report.contains("MyRadar"))
    }

    @Test
    fun theScreensReadIsTheReportOfWhatThePhoneHoldsNow() {
        val root = checkNotNull(ctx.getExternalFilesDir(null))
        LinkEventJournal({ root }, { 1_000_000L }).log("radar handshake complete")
        HaCredentials(ctx).save("https://ha.example.net", "abc")
        prefs.eBikeDataEnabled = true
        HaHealthBus.reportError(HaFamily.CLOSE_PASS, "http://ha.example.net", cause = HaFailure.AUTH)
        EBikeStateBus.setStage(EBikeStage.WAITING)
        try {
            val utc = TimeZone.getTimeZone("UTC")
            val report = readPublicReport(ctx, prefs, 5_000_000L, utc)
            assertEquals(
                PublicReport.build(gatherReportInput(ctx, prefs, root, HaHealthBus.families.value, EBikeStateBus.stage.value), 5_000_000L, utc),
                report,
            )
            for (line in listOf("  close_pass: FAILED (AUTH)", "Front camera: not set up. eBike data: on, waiting", "0s radar handshake complete")) {
                assertTrue("no \"$line\" in:\n$report", report.lines().contains(line))
            }
            assertFalse(report, report.contains("ha.example.net"))
        } finally {
            HaHealthBus.reset()
            EBikeStateBus.setStage(EBikeStage.NOT_STARTED)
        }
    }

    @Test
    fun thePhonesMakerAndModelReachTheReportAndItsOwnNameDoesNot() {
        ShadowBuild.setManufacturer("Google")
        ShadowBuild.setModel("Pixel 9")
        Settings.Global.putString(ctx.contentResolver, Settings.Global.DEVICE_NAME, "Pixel de Prueba")
        val report = readPublicReport(ctx, prefs, 0L, TimeZone.getTimeZone("UTC"))
        assertTrue(report, report.lines()[2].endsWith("), Google Pixel 9"))
        assertFalse(report, report.contains("Prueba"))
    }

    @Test
    fun noRideHistoryOrHomeAssistantCredentialReachesTheReport() {
        val root = checkNotNull(ctx.getExternalFilesDir(null))
        val startedAtMs = 1_797_000_000_000L
        val endedAtMs = 1_797_000_900_000L
        RideHistoryStore({ root }).append(
            RideHistoryRecord(
                startedAtMs = startedAtMs,
                endedAtMs = endedAtMs,
                overtakes = 417,
                closePasses = 23,
                grazingPasses = 2,
                hgvClosePasses = 1,
                peakClosingKmh = 77,
                closingSpeedP90Kmh = 61,
                distanceKm = 98.7f,
                exposureSeconds = 951L,
                alertsPerKm = 3.3f,
                tightestPassClearanceM = 0.37f,
                tightestPassClosingKmh = 59,
            ),
        )
        HaCredentials(ctx).save("https://ha.example.net", "token-58213")
        val report = readPublicReport(ctx, prefs, 1_797_001_000_000L, TimeZone.getTimeZone("UTC"))
        assertTrue(report, report.contains("Home Assistant: set up"))
        // Past the title and the build stamp, whose commit can hold any digits.
        val rest = report.lines().drop(2).joinToString("\n")
        fun utc(pattern: String, ms: Long) = SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
        val rideTimes = listOf(utc("yyyy-MM-dd", startedAtMs), utc("HH:mm", startedAtMs), utc("HH:mm", endedAtMs))
        for (leak in listOf("ha.example.net", "token", "58213", "417", "98.7", "0.37", "951", "1797") + rideTimes) {
            assertFalse("$leak reached the report:\n$report", rest.contains(leak))
        }
    }

    @Test
    fun noStorageIsSaidRatherThanReadAsEmpty() {
        val input = gather(null)
        assertFalse(input.storageAvailable)
        assertEquals(0, input.captureLogCount)
        assertEquals(0, input.crashReportCount)
        assertEquals(emptyList<String>(), input.journalLines)
        assertNull(input.newestCrash)
    }

    @Test
    fun aRiderWhoRefusedNearbyDevicesStillGetsAReport() {
        // Robolectric grants nothing unless told to, so the bonded list cannot
        // be read here, as on a phone where it was refused.
        val input = gather(tmp.newFolder("files"))
        assertFalse(input.nearbyDevicesGranted)
        assertTrue(input.storageAvailable)
    }

    @Test
    fun eachSwitchReachesItsOwnLine() {
        // One switch on at a time, so two settings swapped in the gatherer fail.
        val switches: List<Pair<(Boolean) -> Unit, (PublicReport.Input) -> Boolean>> = listOf(
            { on: Boolean -> prefs.firstRunComplete = on } to { i -> i.setupComplete },
            { on: Boolean -> prefs.serviceEnabled = on } to { i -> i.alertsOn },
            { on: Boolean -> prefs.autoLightModeEnabled = on } to { i -> i.lightAutoSwitch },
            { on: Boolean -> prefs.eBikeDataEnabled = on } to { i -> i.eBikeDataOn },
            { on: Boolean -> prefs.urgentUnconfidentWaitEnabled = on } to { i -> i.urgentHold },
            { on: Boolean -> prefs.precogEnabled = on } to { i -> i.lookahead },
            { on: Boolean -> prefs.overlayDriftEnabled = on } to { i -> i.reduceBurnIn },
            { on: Boolean -> prefs.radarDropTrackFallbackEnabled = on } to { i -> i.dropAlertWithoutSpeed },
        )
        for (index in switches.indices) {
            switches.forEachIndexed { j, (set, _) -> set(j == index) }
            val input = gather(null)
            assertEquals("switch $index", List(switches.size) { it == index }, switches.map { (_, read) -> read(input) })
        }
        prefs.rangeOnlyRadarMac = "AA:BB:CC:00:00:09"
        prefs.cameraLinkProbe = "camera probe"
        prefs.radarLegacyTally = "frames=3 targets=1"
        val input = gather(null)
        assertTrue(input.rangeOnlyStream)
        assertEquals("camera probe", input.cameraProbe)
        assertEquals("frames=3 targets=1", input.legacyTally)
    }

    @Test
    fun theBuildStampReachesTheReportInItsUsualShape() {
        val report = PublicReport.build(gather(null), 0L, TimeZone.getTimeZone("UTC"))
        assertTrue(report, report.lines()[1].startsWith("app version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE} build=debug"))
    }

    @Test
    fun theGathererNeverReadsRideHistory() {
        // What keeps them out is the input type, which has no field for either
        // (`PublicReportInputTest`), and the report's shape filters; this only
        // catches the gatherer starting to read them.
        val source = RepoFiles.mainSource("ui/ReportGatherer.kt").readText()
        assertFalse(source.contains("RideHistory"))
        assertFalse(source.contains("HaCredentials(ctx).baseUrl") || source.contains(".token"))
    }
}
