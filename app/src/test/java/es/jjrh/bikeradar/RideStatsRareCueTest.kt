// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** The urgent warnings and radar reconnects a ride keeps for Ride history. */
class RideStatsRareCueTest {

    private var wall = 1_700_000_000_000L
    private var mono = 10_000L
    private var wallThrows = false

    private fun acc() = RideStatsAccumulator({ if (wallThrows) throw IllegalStateException("wall clock") else wall }, { mono })

    private fun at(monoMs: Long) {
        wall += monoMs - mono
        mono = monoMs
    }

    private fun RideStatsAccumulator.urgent(
        slowPath: Boolean = false,
        distanceBehindM: Int = 9,
        closingMs: Float = 12f,
        riderSpeedMs: Float? = 0f,
        onCall: Boolean = false,
    ) = observeUrgent(slowPath, distanceBehindM, closingMs, riderSpeedMs, onCall)

    private fun RideStatsAccumulator.frame() = observeFrame(
        RadarState(source = DataSource.V2),
        6f,
        counting = false,
        turnState = TurnStateDecider.State.IDLE,
    )

    // ── urgent runs ──────────────────────────────────────────────────────────

    @Test
    fun aFireUnderSixSecondsAfterTheLastJoinsItsRun() {
        val a = acc()
        at(10_000L)
        a.urgent()
        at(15_999L)
        a.urgent()
        val s = a.snapshot()
        assertEquals(1, s.urgentWarningRuns)
        assertEquals(listOf(2), s.urgentWarnings.map { it.times })
    }

    @Test
    fun aFireSixSecondsAfterTheLastStartsANewRun() {
        val a = acc()
        at(10_000L)
        a.urgent()
        at(16_000L)
        a.urgent()
        val s = a.snapshot()
        assertEquals(2, s.urgentWarningRuns)
        assertEquals(listOf(1, 1), s.urgentWarnings.map { it.times })
    }

    @Test
    fun theGapIsCountedFromTheLastFireNotTheFirst() {
        val a = acc()
        for (t in listOf(10_000L, 15_000L, 20_500L)) {
            at(t)
            a.urgent()
        }
        assertEquals(listOf(3), a.snapshot().urgentWarnings.map { it.times })
    }

    @Test
    fun theGapIsCountedOnTheMonotonicClock() {
        // The wall clock steps back an hour between the two fires.
        val a = acc()
        at(10_000L)
        a.urgent()
        mono = 20_000L
        wall -= 3_600_000L
        a.urgent()
        assertEquals(2, a.snapshot().urgentWarningRuns)
    }

    @Test
    fun aRunKeepsItsFirstFiresReadingsInWholeUnits() {
        // The call stays on: a call starting or ending is a new run.
        val a = acc()
        at(10_000L)
        a.urgent(slowPath = true, distanceBehindM = 9, closingMs = 11.9f, riderSpeedMs = 3.3f, onCall = true)
        at(12_000L)
        a.urgent(slowPath = false, distanceBehindM = 4, closingMs = 20f, riderSpeedMs = 0f, onCall = true)
        assertEquals(
            listOf(
                UrgentWarningEntry(
                    atMs = 1_700_000_000_000L,
                    slowPath = true,
                    distanceBehindM = 9,
                    closingKmh = 43,
                    riderKmh = 12,
                    onCall = true,
                    times = 2,
                ),
            ),
            a.snapshot().urgentWarnings,
        )
    }

    @Test
    fun aCallStartingOrEndingStartsANewRun() {
        val a = acc()
        for ((t, call) in listOf(10_000L to false, 11_000L to true, 12_000L to true, 13_000L to false)) {
            at(t)
            a.urgent(onCall = call)
        }
        val s = a.snapshot()
        assertEquals(3, s.urgentWarningRuns)
        assertEquals(listOf(false to 1, true to 2, false to 1), s.urgentWarnings.map { it.onCall to it.times })
    }

    @Test
    fun aFireThatFailsBeforeItsEntryLeavesTheGapAsItWas() {
        val a = acc()
        at(10_000L)
        a.urgent()
        at(17_000L)
        wallThrows = true
        assertThrows(IllegalStateException::class.java) { a.urgent() }
        wallThrows = false
        at(19_000L)
        a.urgent()
        val s = a.snapshot()
        assertEquals(2, s.urgentWarningRuns)
        assertEquals(listOf(1, 1), s.urgentWarnings.map { it.times })
    }

    @Test
    fun aFireThatFailsOnACallLeavesTheRunOffTheCall() {
        val a = acc()
        at(10_000L)
        a.urgent(onCall = false)
        at(11_000L)
        wallThrows = true
        assertThrows(IllegalStateException::class.java) { a.urgent(onCall = true) }
        wallThrows = false
        at(12_000L)
        a.urgent(onCall = true)
        val s = a.snapshot()
        assertEquals(2, s.urgentWarningRuns)
        assertEquals(listOf(false to 1, true to 1), s.urgentWarnings.map { it.onCall to it.times })
    }

    @Test
    fun noRiderSpeedIsKeptAsUnknown() {
        val a = acc()
        a.urgent(riderSpeedMs = null)
        assertEquals(listOf<Int?>(null), a.snapshot().urgentWarnings.map { it.riderKmh })
    }

    @Test
    fun theFirstTwentyRunsAreKeptAndEveryRunIsCounted() {
        val a = acc()
        repeat(25) { i ->
            at(10_000L + i * 10_000L)
            a.urgent(distanceBehindM = i)
        }
        val s = a.snapshot()
        assertEquals(25, s.urgentWarningRuns)
        assertEquals((0 until 20).toList(), s.urgentWarnings.map { it.distanceBehindM })
    }

    @Test
    fun aRepeatInARunPastTheCapLeavesTheLastKeptRunAlone() {
        val a = acc()
        repeat(21) { i ->
            at(10_000L + i * 10_000L)
            a.urgent()
        }
        at(10_000L + 20 * 10_000L + 1_000L)
        a.urgent()
        val s = a.snapshot()
        assertEquals(21, s.urgentWarningRuns)
        assertEquals(List(20) { 1 }, s.urgentWarnings.map { it.times })
    }

    @Test
    fun aSnapshotIsNotChangedByLaterFires() {
        val a = acc()
        at(10_000L)
        a.urgent()
        val before = a.snapshot()
        at(11_000L)
        a.urgent()
        at(30_000L)
        a.urgent()
        assertEquals(1, before.urgentWarningRuns)
        assertEquals(listOf(1), before.urgentWarnings.map { it.times })
    }

    @Test
    fun aSnapshotIsNotChangedByALaterRun() {
        // Read off Main while the next run is added, so the list it holds must
        // never be the one being appended to.
        val a = acc()
        at(10_000L)
        a.urgent()
        val before = a.snapshot()
        at(30_000L)
        a.urgent()
        assertEquals(1, before.urgentWarnings.size)
        assertEquals(2, a.snapshot().urgentWarnings.size)
    }

    @Test
    fun anUrgentIsNotAChangeToPublish() {
        // The Home Assistant summary carries none of it.
        val a = acc()
        a.markPublished()
        a.urgent()
        assertFalse(a.changedSinceLast())
    }

    // ── radar reconnects ─────────────────────────────────────────────────────

    @Test
    fun theFirstConnectionOfARideIsNoDrop() {
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        at(60_000L)
        a.frame()
        assertEquals(0, a.snapshot().radarDrops)
    }

    @Test
    fun aReconnectCountsOneDropWithItsLength() {
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        a.markNewConnection()
        at(26_000L)
        a.frame()
        at(26_100L)
        a.frame()
        val s = a.snapshot()
        assertEquals(1, s.radarDrops)
        assertEquals(16_000L, s.longestRadarDropMs)
    }

    @Test
    fun theLongestDropIsKept() {
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        a.markNewConnection()
        at(26_000L)
        a.frame()
        a.markNewConnection()
        at(31_000L)
        a.frame()
        val s = a.snapshot()
        assertEquals(2, s.radarDrops)
        assertEquals(16_000L, s.longestRadarDropMs)
    }

    @Test
    fun aGapJustUnderThreeMinutesIsADrop() {
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        a.markNewConnection()
        at(189_999L)
        a.frame()
        assertEquals(1, a.snapshot().radarDrops)
        assertEquals(179_999L, a.snapshot().longestRadarDropMs)
    }

    @Test
    fun aGapOfThreeMinutesIsAStopNotADrop() {
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        a.markNewConnection()
        at(190_000L)
        a.frame()
        at(190_100L)
        a.frame()
        assertEquals(0, a.snapshot().radarDrops)
        assertEquals(0L, a.snapshot().longestRadarDropMs)
    }

    @Test
    fun framesStoppingWithoutAReconnectAreNoDrop() {
        // A quiet range-only link sends heartbeats, and a stall the link does
        // not end is not a reconnect.
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        at(40_000L)
        a.frame()
        assertEquals(0, a.snapshot().radarDrops)
    }

    @Test
    fun aDropIsNotAChangeToPublish() {
        val a = acc()
        a.markNewConnection()
        at(10_000L)
        a.frame()
        a.markPublished()
        a.markNewConnection()
        at(20_000L)
        a.frame()
        assertEquals(1, a.snapshot().radarDrops)
        assertFalse(a.changedSinceLast())
    }

    // ── no I/O and no lock on the cue path ───────────────────────────────────

    @Test
    fun theAccumulatorDoesNoFileIoAndTakesNoLock() {
        // The urgent hook runs on the collect loop right after the cue is handed
        // to the player. Comments are dropped so the KDoc can name what it avoids.
        val code = RepoFiles.mainSource("RideStatsAccumulator.kt").readText()
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .lines()
            .joinToString("\n") { it.substringBefore("//") }
        val banned = listOf(
            "java.io",
            "java.nio",
            "synchronized",
            "withLock",
            "Mutex",
            "ReentrantLock",
            "java.util.concurrent.locks",
            "kotlinx.coroutines",
        )
        for (name in banned) {
            assertFalse("RideStatsAccumulator.kt names $name", code.contains(name, ignoreCase = true))
        }
    }
}
