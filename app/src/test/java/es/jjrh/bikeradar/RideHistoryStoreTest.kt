// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.nio.file.Files

/**
 * Robolectric (for org.json + android.util.Log). Pins the JSON-lines
 * round-trip, null-field handling, the [RideHistoryStore.MAX_RIDES]
 * trim, corrupt-line tolerance and one entry per ride start - the
 * contract the Ride history screen reads against.
 */
@RunWith(RobolectricTestRunner::class)
class RideHistoryStoreTest {

    private fun fullRecord(start: Long = 1_000L) = RideHistoryRecord(
        startedAtMs = start,
        endedAtMs = start + 1_800_000L,
        overtakes = 48,
        closePasses = 2,
        grazingPasses = 1,
        hgvClosePasses = 1,
        peakClosingKmh = 52,
        closingSpeedP90Kmh = 38,
        distanceKm = 12.4f,
        exposureSeconds = 950L,
        alertsPerKm = 1.4f,
        tightestPassClearanceM = 0.8f,
        tightestPassClosingKmh = 32,
    )

    private fun emptyRideRecord() = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 2_000L,
        overtakes = 0,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        distanceKm = 0f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
    )

    @Test fun roundTripPreservesAllFields() {
        val rec = fullRecord()
        val parsed = RideHistoryRecord.fromJsonLine(rec.toJsonLine())
        assertEquals(rec, parsed)
    }

    @Test fun roundTripPreservesNulls() {
        val rec = emptyRideRecord()
        val parsed = RideHistoryRecord.fromJsonLine(rec.toJsonLine())
        assertEquals(rec, parsed)
    }

    @Test fun roundTripPreservesThePassedCountIncludingZero() {
        for (passed in listOf(8, 0)) {
            val rec = fullRecord().copy(vehiclesPassed = passed)
            val line = rec.toJsonLine()
            assertTrue(line, line.contains("\"vehicles_passed\":$passed"))
            assertEquals(rec, RideHistoryRecord.fromJsonLine(line))
        }
    }

    @Test fun aRideWithNoPassedCountWritesNoKeyAndReadsBackUnknown() {
        val line = fullRecord().toJsonLine()
        assertTrue(line, !line.contains("vehicles_passed"))
        assertNull(RideHistoryRecord.fromJsonLine(line)!!.vehiclesPassed)
    }

    @Test fun roundTripPreservesARestartedRideAndOnlyThenWritesTheKey() {
        val rec = fullRecord().copy(restarted = true)
        val line = rec.toJsonLine()
        assertTrue(line, line.contains("\"restarted\":true"))
        assertEquals(rec, RideHistoryRecord.fromJsonLine(line))
        val plain = fullRecord().toJsonLine()
        assertTrue(plain, !plain.contains("restarted"))
    }

    @Test fun aLineWithNoRestartedKeyReadsAsNotRestarted() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"distance_km":1.0,"exposure_s":0}"""
        assertEquals(false, RideHistoryRecord.fromJsonLine(stored)!!.restarted)
    }

    /** A stored row can hold `min_lateral_m`, which the app does not read. */
    @Test fun aRowWithAMinLateralKeyStillLoads() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"min_lateral_m":0.8,"tightest_m":0.9,"distance_km":1.0,"exposure_s":0}"""
        val rec = RideHistoryRecord.fromJsonLine(stored)!!
        assertEquals(3, rec.overtakes)
        assertEquals(0.9f, rec.tightestPassClearanceM!!, 0.001f)
    }

    @Test fun aRideStoredBeforeThePassedCountExistedReadsAsUnknown() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"distance_km":1.0,"exposure_s":0}"""
        val rec = RideHistoryRecord.fromJsonLine(stored)!!
        assertEquals(3, rec.overtakes)
        assertNull(rec.vehiclesPassed)
        assertNull(RideHistoryRecord.fromJsonLine("""${stored.removeSuffix("}")},"vehicles_passed":null}""")!!.vehiclesPassed)
    }

    @Test fun aSnapshotWithNoPassedCountStoresNone() {
        val snap = RideStatsAccumulator().snapshot()
        assertNull(snap.vehiclesPassed)
        assertNull(RideHistoryRecord.fromSnapshot(snap, endedAtMs = 1L).vehiclesPassed)
    }

    @Test fun fromSnapshotMapsEveryField() {
        val snap = RideStatsSnapshot(
            overtakesTotal = 48,
            closePassCount = 2,
            grazingCount = 1,
            hgvClosePassCount = 1,
            peakClosingKmh = 52,
            closingSpeedP90Kmh = 38,
            distanceRiddenKm = 12.4f,
            exposureSeconds = 950L,
            tightestPass = TightestPass(
                tsMs = 5_000L,
                side = ClosePassDetector.Side.LEFT,
                vehicleSize = VehicleSize.TRUCK,
                clearanceM = 0.8f,
                closingKmh = 32,
                rangeYM = 1.5f,
            ),
            rideStartedAtMs = 1_000L,
            alertsPerKm = 1.4f,
            alertsPerHourOfRide = 6.5f,
            vehiclesPassed = 31,
        )
        val rec = RideHistoryRecord.fromSnapshot(snap, endedAtMs = 9_000L)
        assertEquals(31, rec.vehiclesPassed)
        assertEquals(1_000L, rec.startedAtMs)
        assertEquals(9_000L, rec.endedAtMs)
        assertEquals(48, rec.overtakes)
        assertEquals(2, rec.closePasses)
        assertEquals(1, rec.grazingPasses)
        assertEquals(1, rec.hgvClosePasses)
        assertEquals(52, rec.peakClosingKmh)
        assertEquals(38, rec.closingSpeedP90Kmh)
        assertEquals(12.4f, rec.distanceKm, 0.001f)
        assertEquals(950L, rec.exposureSeconds)
        assertEquals(1.4f, rec.alertsPerKm!!, 0.001f)
        assertEquals(0.8f, rec.tightestPassClearanceM!!, 0.001f)
        assertEquals(32, rec.tightestPassClosingKmh)
    }

    @Test fun appendThenReadAllReturnsNewestFirst() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 1_000L))
        store.append(fullRecord(start = 2_000L))
        store.append(fullRecord(start = 3_000L))
        val all = store.readAll()
        assertEquals(3, all.size)
        assertEquals(3_000L, all[0].startedAtMs)
        assertEquals(1_000L, all[2].startedAtMs)
    }

    @Test fun aRideWrittenTwiceIsReadOnce() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 1_000L))
        store.append(fullRecord(start = 2_000L))
        store.append(fullRecord(start = 2_000L))
        assertEquals(listOf(2_000L, 1_000L), store.readAll().map { it.startedAtMs })
    }

    @Test fun theLaterOfTwoCompleteCopiesWins() {
        // Summary line, then the checkpoint recovered on restart: the two ends
        // come from separate clock conversions and can differ by milliseconds.
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_003L))
        val all = store.readAll()
        assertEquals(1, all.size)
        assertEquals(6_003L, all[0].endedAtMs)
    }

    @Test fun aRestartMarkOnAnyCopyStaysOnTheOneRead() {
        // The recovered checkpoint carries no mark and can end later than the summary.
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L, restarted = true))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_003L))
        val ride = store.readAll().single()
        assertEquals(6_003L, ride.endedAtMs)
        assertEquals(true, ride.restarted)
    }

    @Test fun aCompleteCopyBeatsALaterPartialOne() {
        // A failed checkpoint rewrite can leave the slot partial, then recovery
        // appends it after the complete summary line.
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 5_000L, partial = true))
        val all = store.readAll()
        assertEquals(1, all.size)
        assertEquals(6_000L, all[0].endedAtMs)
        assertEquals(false, all[0].partial)
    }

    @Test fun aCompleteCopyBeatsAPartialOneEndingLater() {
        // A wall-clock step can stamp a stale partial copy after the summary's.
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 9_000L, partial = true))
        val all = store.readAll()
        assertEquals(1, all.size)
        assertEquals(false, all[0].partial)
    }

    @Test fun ofTwoCopiesEndingTogetherTheLaterLineWins() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L, distanceKm = 10f))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L, distanceKm = 11f))
        assertEquals(11f, store.readAll().single().distanceKm, 0.001f)
    }

    @Test fun aCompleteCopyBeatsAPartialOneEndingTogether() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 6_000L, partial = true))
        assertEquals(false, store.readAll().single().partial)
    }

    @Test fun ofTwoPartialCopiesTheOneEndingLaterWins() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 7_000L, partial = true))
        store.append(fullRecord(start = 2_000L).copy(endedAtMs = 5_000L, partial = true))
        assertEquals(7_000L, store.readAll().single().endedAtMs)
    }

    @Test fun readAllIsEmptyWhenNoFileExists() {
        val root = Files.createTempDirectory("ridehist").toFile()
        assertTrue(RideHistoryStore({ root }).readAll().isEmpty())
    }

    @Test fun readAllIsEmptyWhenDirUnavailable() {
        assertTrue(RideHistoryStore({ null }).readAll().isEmpty())
    }

    @Test fun appendSaysWhyTheRideIsNotInTheFile() {
        val root = Files.createTempDirectory("ridehist").toFile()
        assertNull(RideHistoryStore({ root }).append(fullRecord()))
        assertEquals("no-storage", RideHistoryStore({ null }).append(fullRecord()))
        assertEquals("IllegalStateException", RideHistoryStore({ throw IllegalStateException("no storage") }).append(fullRecord()))
        // A folder where the file belongs.
        val full = Files.createTempDirectory("ridehist").toFile()
        assertTrue(File(File(full, "ride-history"), "rides.jsonl").mkdirs())
        assertEquals("FileNotFoundException", RideHistoryStore({ full }).append(fullRecord()))
    }

    /** Asked again every 2 s for as long as the storage fails. */
    @Test fun aRunOfFailuresIsWarnedOfOnce() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val inTheWay = File(File(root, "ride-history"), "rides.jsonl")
        val store = RideHistoryStore({ root })
        ShadowLog.clear()
        for (run in 1..2) {
            assertTrue(inTheWay.mkdirs())
            repeat(3) { store.append(fullRecord()) }
            assertEquals("run $run", run, ShadowLog.getLogsForTag("BikeRadar.RideHistory").size)
            assertTrue(inTheWay.delete())
            assertNull(store.append(fullRecord()))
            assertTrue(inTheWay.delete())
        }
    }

    @Test fun aRideWrittenAfterATornLineIsReadBack() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 1_000L))
        val file = File(File(root, "ride-history"), "rides.jsonl")
        file.appendText("{\"v\":2,\"start_ms\":15")
        assertNull(store.append(fullRecord(start = 2_000L)))
        assertEquals(listOf(2_000L, 1_000L), store.readAll().map { it.startedAtMs })
        store.append(fullRecord(start = 3_000L))
        assertEquals("no empty line after a whole one", 4, file.readLines().size)
    }

    @Test fun aTrimThatFailsKeepsEveryRide() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        repeat(200) { store.append(fullRecord(start = it + 1L)) }
        // A folder where the trim's own file belongs.
        val trimmed = File(File(root, "ride-history"), "rides.jsonl.tmp")
        assertTrue(File(trimmed, "in the way").mkdirs())
        assertNull(store.append(fullRecord(start = 201L)))
        assertEquals(201, store.readAll().size)
        assertTrue(trimmed.deleteRecursively())
        store.append(fullRecord(start = 202L))
        assertEquals((3L..202L).toList().asReversed(), store.readAll().map { it.startedAtMs })
        assertTrue("nothing left beside the history", !trimmed.exists())
    }

    /** The ride is in the file, and appended again it would push another out. */
    @Test fun aRideWrittenIsInTheFileThoughTheTrimCannotReadIt() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 1_000L))
        val file = File(File(root, "ride-history"), "rides.jsonl")
        // Read as the ride's line is made, between the file's two reads.
        val unreadableFromHere = object : AbstractList<UrgentWarningEntry>() {
            override val size: Int get() = 0.also { file.setReadable(false) }
            override fun get(index: Int) = throw IndexOutOfBoundsException()
        }
        assertNull(store.append(fullRecord(start = 2_000L).copy(urgentWarnings = unreadableFromHere)))
        assertTrue("unreadable, or this shows nothing", !file.canRead())
        assertTrue(file.setReadable(true))
        assertEquals(listOf(2_000L, 1_000L), store.readAll().map { it.startedAtMs })
    }

    /** Read back as a stored one would be. */
    @Test fun aFigureThatIsNotFiniteDoesNotKeepTheRideOut() {
        for (v in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val line = fullRecord().copy(distanceKm = v, alertsPerKm = v, tightestPassClearanceM = v).toJsonLine()
            assertEquals("$v", fullRecord().copy(distanceKm = 0f, alertsPerKm = null, tightestPassClearanceM = null), RideHistoryRecord.fromJsonLine(line))
        }
    }

    @Test fun corruptLinesAreSkippedOnRead() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        store.append(fullRecord(start = 1_000L))
        val file = File(File(root, RideHistoryStore.HISTORY_DIR), RideHistoryStore.FILE_NAME)
        file.appendText("{truncated-mid-wri\n")
        file.appendText("\n")
        store.append(fullRecord(start = 2_000L))
        val all = store.readAll()
        assertEquals(2, all.size)
        assertEquals(2_000L, all[0].startedAtMs)
        assertEquals(1_000L, all[1].startedAtMs)
    }

    @Test fun fromJsonLineRejectsGarbage() {
        assertNull(RideHistoryRecord.fromJsonLine(""))
        assertNull(RideHistoryRecord.fromJsonLine("not json"))
        assertNull(RideHistoryRecord.fromJsonLine("""{"v":1}"""))
    }

    @Test fun aLineMissingACountEveryRideHoldsIsSkipped() {
        assertNull(RideHistoryRecord.fromJsonLine("""{"v":2,"start_ms":1,"end_ms":2,"close_passes":1,"distance_km":1.0,"exposure_s":0}"""))
        assertNull(RideHistoryRecord.fromJsonLine("""{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"distance_km":1.0,"exposure_s":0}"""))
    }

    @Test fun aNegativeFigureAlwaysStoredReadsAsZero() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":-3,"close_passes":-1,"grazing":-2,""" +
            """"hgv_close_passes":-4,"distance_km":-12.4,"exposure_s":0}"""
        val rec = RideHistoryRecord.fromJsonLine(stored)!!
        assertEquals(0, rec.overtakes)
        assertEquals(0, rec.closePasses)
        assertEquals(0, rec.grazingPasses)
        assertEquals(0, rec.hgvClosePasses)
        assertEquals(0f, rec.distanceKm, 0f)
    }

    // org.json refuses a bare NaN or Infinity, which loses the whole line, but
    // getDouble reads one written as a string.

    @Test fun aNonFiniteOrNegativeFigureAlwaysStoredReadsAsZero() {
        for (v in listOf("\"NaN\"", "\"Infinity\"", "\"-Infinity\"", "-5")) {
            val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"distance_km":$v,"exposure_s":$v}"""
            val rec = RideHistoryRecord.fromJsonLine(stored)!!
            assertEquals(v, 0f, rec.distanceKm, 0f)
            assertEquals(v, 0L, rec.exposureSeconds)
        }
    }

    @Test fun aNonFiniteFigureThatMayBeMissingReadsAsNoData() {
        for (v in listOf("NaN", "Infinity", "-Infinity")) {
            val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,""" +
                """"alerts_per_km":"$v","tightest_m":"$v","vehicles_passed":"$v","peak_closing_kmh":"$v",""" +
                """"closing_p90_kmh":"$v","tightest_kmh":"$v","distance_km":1.0,"exposure_s":0}"""
            val rec = RideHistoryRecord.fromJsonLine(stored)!!
            assertNull(v, rec.alertsPerKm)
            assertNull(v, rec.tightestPassClearanceM)
            assertNull(v, rec.vehiclesPassed)
            assertNull(v, rec.peakClosingKmh)
            assertNull(v, rec.closingSpeedP90Kmh)
            assertNull(v, rec.tightestPassClosingKmh)
        }
    }

    @Test fun aNonFiniteCountReadsAsZero() {
        for (v in listOf("NaN", "Infinity", "-Infinity")) {
            val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":"$v","close_passes":"$v","grazing":"$v",""" +
                """"hgv_close_passes":"$v","radar_drops":"$v","urgent_runs":"$v","longest_drop_ms":"$v",""" +
                """"distance_km":1.0,"exposure_s":0}"""
            val rec = RideHistoryRecord.fromJsonLine(stored)!!
            assertEquals(v, 0, rec.overtakes)
            assertEquals(v, 0, rec.closePasses)
            assertEquals(v, 0, rec.grazingPasses)
            assertEquals(v, 0, rec.hgvClosePasses)
            assertEquals(v, 0, rec.radarDrops)
            assertEquals(v, 0, rec.urgentWarningRuns)
            assertEquals(v, 0L, rec.longestRadarDropMs)
        }
    }

    @Test fun aNegativeFigureThatMayBeMissingReadsAsNoData() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"vehicles_passed":-5,""" +
            """"peak_closing_kmh":-52,"closing_p90_kmh":-38,"tightest_kmh":-32,""" +
            """"alerts_per_km":-1.4,"tightest_m":-0.9,"distance_km":1.0,"exposure_s":0}"""
        val rec = RideHistoryRecord.fromJsonLine(stored)!!
        assertNull(rec.vehiclesPassed)
        assertNull(rec.peakClosingKmh)
        assertNull(rec.closingSpeedP90Kmh)
        assertNull(rec.tightestPassClosingKmh)
        assertNull(rec.alertsPerKm)
        assertNull(rec.tightestPassClearanceM)
    }

    @Test fun aZeroFigureThatMayBeMissingReadsAsZero() {
        val stored = """{"v":2,"start_ms":1,"end_ms":2,"overtakes":3,"close_passes":1,"vehicles_passed":0,""" +
            """"peak_closing_kmh":0,"closing_p90_kmh":0,"tightest_kmh":0,""" +
            """"alerts_per_km":0.0,"tightest_m":0.0,"distance_km":0.0,"exposure_s":0}"""
        val rec = RideHistoryRecord.fromJsonLine(stored)!!
        assertEquals(0, rec.vehiclesPassed)
        assertEquals(0, rec.peakClosingKmh)
        assertEquals(0, rec.closingSpeedP90Kmh)
        assertEquals(0, rec.tightestPassClosingKmh)
        assertEquals(0f, rec.alertsPerKm!!, 0f)
        assertEquals(0f, rec.tightestPassClearanceM!!, 0f)
    }

    @Test fun appendTrimsToMaxRides() {
        val root = Files.createTempDirectory("ridehist").toFile()
        val store = RideHistoryStore({ root })
        repeat(RideHistoryStore.MAX_RIDES + 5) { i ->
            store.append(fullRecord(start = i.toLong()))
        }
        val all = store.readAll()
        assertEquals(RideHistoryStore.MAX_RIDES, all.size)
        // Newest survives, oldest five were dropped.
        assertEquals((RideHistoryStore.MAX_RIDES + 4).toLong(), all.first().startedAtMs)
        assertEquals(5L, all.last().startedAtMs)
    }

    @Test fun v2RecordsSayVersionTwo() {
        // Several fields changed meaning at version 2, and the stored marker
        // is the only thing that tells a new record from an old one.
        assertEquals(2, org.json.JSONObject(fullRecord().toJsonLine()).getInt("v"))
    }

    @Test fun unknownKeysAreTolerated() {
        val line = fullRecord().toJsonLine().removeSuffix("}") + ""","future_field":"x"}"""
        val parsed = RideHistoryRecord.fromJsonLine(line)
        assertEquals(fullRecord(), parsed)
    }
}
