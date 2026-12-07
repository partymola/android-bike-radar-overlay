// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.io.path.createTempDirectory

/** How a ride's urgent warnings and radar reconnects are stored, and where
 *  they must not go. Robolectric for org.json. */
@RunWith(RobolectricTestRunner::class)
class RideHistoryRareCueStoreTest {

    private val stopped = UrgentWarningEntry(
        atMs = 1_700_000_100_000L,
        slowPath = false,
        distanceBehindM = 9,
        closingKmh = 43,
        riderKmh = 0,
        onCall = false,
        times = 3,
    )
    private val slowOnACall = UrgentWarningEntry(
        atMs = 1_700_000_900_000L,
        slowPath = true,
        distanceBehindM = 14,
        closingKmh = 47,
        riderKmh = 12,
        onCall = true,
    )
    private val noSpeed = stopped.copy(atMs = 1_700_001_000_000L, riderKmh = null, times = 1)

    private fun record() = RideHistoryRecord(
        startedAtMs = 1_700_000_000_000L,
        endedAtMs = 1_700_002_000_000L,
        overtakes = 12,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = 50,
        closingSpeedP90Kmh = null,
        minLateralClearanceM = null,
        distanceKm = 6.2f,
        exposureSeconds = 400L,
        alertsPerKm = 1.1f,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
    )

    private fun withEverything() = record().copy(
        urgentWarnings = listOf(stopped, slowOnACall, noSpeed),
        urgentWarningRuns = 5,
        radarDrops = 2,
        longestRadarDropMs = 16_000L,
    )

    @Test
    fun aRideWithWarningsAndDropsRoundTrips() {
        val rec = withEverything()
        assertEquals(rec, RideHistoryRecord.fromJsonLine(rec.toJsonLine()))
    }

    @Test
    fun theStoredLineNamesThePathAsAWord() {
        val line = withEverything().toJsonLine()
        assertTrue(line, line.contains("\"path\":\"stopped\""))
        assertTrue(line, line.contains("\"path\":\"slow\""))
    }

    @Test
    fun aRunOfTwoKeepsItsCountAndASingleFireWritesNone() {
        val rec = record().copy(urgentWarnings = listOf(stopped.copy(times = 2), noSpeed), urgentWarningRuns = 2)
        val line = rec.toJsonLine()
        assertEquals(line, 1, Regex("\"times\":").findAll(line).count())
        assertEquals(rec, RideHistoryRecord.fromJsonLine(line))
    }

    @Test
    fun anEntrysKeysSayWhatTheyHold() {
        val line = withEverything().toJsonLine()
        assertTrue(line, line.contains("\"at_ms\":1700000100000"))
        assertTrue(line, line.contains("\"times\":3"))
        assertTrue(line, line.contains("\"call\":true"))
        assertTrue(line, line.contains("\"rider_kmh\":12"))
        assertTrue(line, line.contains("\"radar_drops\":2"))
        assertTrue(line, line.contains("\"longest_drop_ms\":16000"))
    }

    @Test
    fun aRideWithNeitherWritesNoNewKeys() {
        val line = record().toJsonLine()
        for (key in listOf("urgent", "radar_drops", "longest_drop")) {
            assertFalse(line, line.contains(key))
        }
    }

    @Test
    fun aRideStoredBeforeTheFeatureReadsAsHavingNone() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"distance_km":1.0,"exposure_s":0}"""
        val rec = RideHistoryRecord.fromJsonLine(stored)!!
        assertEquals(emptyList<UrgentWarningEntry>(), rec.urgentWarnings)
        assertEquals(0, rec.urgentWarningRuns)
        assertEquals(0, rec.radarDrops)
        assertEquals(0L, rec.longestRadarDropMs)
    }

    @Test
    fun aBadWarningEntryKeepsTheRideAndTheOtherEntries() {
        val good = record().copy(urgentWarnings = listOf(stopped), urgentWarningRuns = 2).toJsonLine()
        // The second entry is complete but for a path this app never writes.
        val line = good.replace(
            "\"urgents\":[",
            "\"urgents\":[{\"at_ms\":\"soon\"},{\"path\":\"sideways\",\"at_ms\":5,\"behind_m\":9,\"closing_kmh\":43},",
        )
        assertTrue("the fixture must have been spliced: $line", line != good)
        val rec = RideHistoryRecord.fromJsonLine(line)
        assertNotNull("the ride row must survive a bad entry", rec)
        assertEquals(listOf(stopped), rec!!.urgentWarnings)
        assertEquals(2, rec.urgentWarningRuns)
        assertEquals(12, rec.overtakes)
    }

    @Test
    fun aWarningListThatIsNotAListKeepsTheRide() {
        val line = record().toJsonLine().removeSuffix("}") + ""","urgents":"oops","urgent_runs":1}"""
        val rec = RideHistoryRecord.fromJsonLine(line)
        assertNotNull(rec)
        assertEquals(emptyList<UrgentWarningEntry>(), rec!!.urgentWarnings)
        assertEquals(1, rec.urgentWarningRuns)
    }

    @Test
    fun aNegativeDropCountOrLengthReadsAsNone() {
        val line = record().toJsonLine().removeSuffix("}") + ""","radar_drops":-2,"longest_drop_ms":-16000}"""
        val rec = RideHistoryRecord.fromJsonLine(line)!!
        assertEquals(0, rec.radarDrops)
        assertEquals(0L, rec.longestRadarDropMs)
    }

    @Test
    fun aWarningEntryWithANegativeFigureIsLeftOutAndACountBelowOneReadsAsOne() {
        val dir = createTempDirectory("ride-history").toFile()
        try {
            val file = File(File(dir, RideHistoryStore.HISTORY_DIR), RideHistoryStore.FILE_NAME)
            file.parentFile!!.mkdirs()
            file.writeText(
                record().toJsonLine().removeSuffix("}") +
                    ""","urgent_runs":6,"urgents":[""" +
                    """{"at_ms":1,"path":"slow","behind_m":-9,"closing_kmh":43,"rider_kmh":12},""" +
                    """{"at_ms":2,"path":"slow","behind_m":9,"closing_kmh":-43,"rider_kmh":12},""" +
                    """{"at_ms":3,"path":"slow","behind_m":9,"closing_kmh":43,"rider_kmh":-12},""" +
                    """{"at_ms":4,"path":"slow","behind_m":0,"closing_kmh":0,"rider_kmh":0,"times":-3},""" +
                    """{"at_ms":5,"path":"stopped","behind_m":9,"closing_kmh":43,"times":0}]}""" + "\n",
            )
            val read = RideHistoryStore { dir }.readAll().single()
            assertEquals(
                listOf(
                    UrgentWarningEntry(atMs = 4L, slowPath = true, distanceBehindM = 0, closingKmh = 0, riderKmh = 0, onCall = false, times = 1),
                    UrgentWarningEntry(atMs = 5L, slowPath = false, distanceBehindM = 9, closingKmh = 43, riderKmh = null, onCall = false, times = 1),
                ),
                read.urgentWarnings,
            )
            assertEquals("the stored run count still counts the entries left out", 6, read.urgentWarningRuns)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aLineWithWarningsAndNoRunCountCountsTheWarnings() {
        val line = record().toJsonLine().removeSuffix("}") +
            ""","urgents":[{"at_ms":5,"path":"stopped","behind_m":9,"closing_kmh":43}]}"""
        assertEquals(1, RideHistoryRecord.fromJsonLine(line)!!.urgentWarningRuns)
    }

    @Test
    fun aSnapshotsWarningsAndDropsReachTheRecord() {
        val snap = RideStatsSnapshot(
            overtakesTotal = 1,
            closePassCount = 0,
            grazingCount = 0,
            hgvClosePassCount = 0,
            peakClosingKmh = null,
            closingSpeedP90Kmh = null,
            minLateralClearanceM = null,
            distanceRiddenKm = 2f,
            exposureSeconds = 0L,
            closePassConversionRatePct = 0f,
            tightestPass = null,
            rideStartedAtMs = 1_000L,
            alertsPerKm = null,
            alertsPerHourOfRide = null,
            urgentWarnings = listOf(stopped),
            urgentWarningRuns = 4,
            radarDrops = 3,
            longestRadarDropMs = 9_000L,
        )
        val rec = RideHistoryRecord.fromSnapshot(snap, endedAtMs = 2_000L)
        assertEquals(listOf(stopped), rec.urgentWarnings)
        assertEquals(4, rec.urgentWarningRuns)
        assertEquals(3, rec.radarDrops)
        assertEquals(9_000L, rec.longestRadarDropMs)
    }

    @Test
    fun aNewWarningAloneIsWorthACheckpointAndAnUnchangedOneIsNot() {
        fun snap(urgents: List<UrgentWarningEntry>) = RideStatsSnapshot(
            overtakesTotal = 1,
            closePassCount = 0,
            grazingCount = 0,
            hgvClosePassCount = 0,
            peakClosingKmh = null,
            closingSpeedP90Kmh = null,
            minLateralClearanceM = null,
            distanceRiddenKm = 2f,
            exposureSeconds = 600L,
            closePassConversionRatePct = 0f,
            tightestPass = null,
            rideStartedAtMs = 1_000L,
            alertsPerKm = null,
            alertsPerHourOfRide = null,
            urgentWarnings = urgents,
            urgentWarningRuns = urgents.size,
        )
        val first = RideCheckpointDecider.plan(null, snap(emptyList()), null, 5_000L, 9_000L)!!
        val second = RideCheckpointDecider.plan(first, snap(listOf(stopped)), null, 6_000L, 10_000L)
        assertNotNull("a new warning must be checkpointed", second)
        assertNull(
            "the same warning again must not",
            RideCheckpointDecider.plan(second, snap(listOf(stopped.copy())), null, 7_000L, 11_000L),
        )
    }

    @Test
    fun theHomeAssistantSummaryCarriesNoneOfIt() {
        val snap = RideStatsSnapshot(
            overtakesTotal = 4,
            closePassCount = 1,
            grazingCount = 0,
            hgvClosePassCount = 0,
            peakClosingKmh = 50,
            closingSpeedP90Kmh = 40,
            minLateralClearanceM = 0.9f,
            distanceRiddenKm = 2f,
            exposureSeconds = 60L,
            closePassConversionRatePct = 25f,
            tightestPass = TightestPass(5_000L, ClosePassDetector.Side.LEFT, VehicleSize.CAR, 0.9f, 30, 1.5f),
            rideStartedAtMs = 1_000L,
            alertsPerKm = 1f,
            alertsPerHourOfRide = 2f,
            closePassesCounted = true,
            vehiclesPassed = 3,
            urgentWarnings = listOf(stopped),
            urgentWarningRuns = 1,
            radarDrops = 1,
            longestRadarDropMs = 9_000L,
        )
        val payload = HaClient("", "").buildRideSummaryState(snap)
        assertEquals(
            setOf(
                "overtakes_total", "distance_ridden_km", "exposure_seconds", "ride_started_at",
                "close_pass_count", "grazing_count", "hgv_close_pass_count", "close_pass_conversion_rate",
                "vehicles_passed", "peak_closing_kmh", "closing_speed_p90_kmh", "min_lateral_clearance_m",
                "alerts_per_km", "alerts_per_hour_of_ride", "tightest_pass",
            ),
            payload.keys().asSequence().toSet(),
        )
    }

    @Test
    fun theDiagnosticBundleAndDebugScreenNeverReachIt() {
        // Both feed what a rider can share; the warnings stay on the Ride history screen.
        for (name in listOf("ui/DiagnosticBundle.kt", "ui/DebugScreen.kt")) {
            val code = RepoFiles.mainSource(name).readText()
            val banned = listOf(
                "UrgentWarningEntry",
                "urgentWarnings",
                "urgentWarningRuns",
                "radarDrops",
                "longestRadarDropMs",
                "RideHistoryStore",
                "RideHistoryRecord",
                "RideCheckpointStore",
                "ride-history",
                "rides.jsonl",
                "checkpoint.json",
            )
            for (word in banned) {
                assertFalse("$name names $word", code.contains(word))
            }
        }
    }
}
