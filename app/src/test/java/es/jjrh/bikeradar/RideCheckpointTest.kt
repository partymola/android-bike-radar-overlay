// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog

/**
 * Pins the crash-checkpoint contract (see RideCheckpoint.kt): the decider
 * writes only on record-relevant change (time-derived snapshot drift and
 * end-time drift must NOT write - the off-episode ticks every 2 s), marks
 * in-flight rides partial and finished rides complete (ended at the radar-off
 * instant), a ride that is over leaves the slot only once the history holds
 * it, and the store's read survives corruption.
 * Robolectric for the real org.json (the plain-JVM stub no-ops).
 */
@RunWith(RobolectricTestRunner::class)
class RideCheckpointTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun store() = RideCheckpointStore({ tmp.root })

    /** A snapshot over the meaningful-ride floor (exposure). */
    private fun meaningfulSnap(overtakes: Int = 5): RideStatsSnapshot = RideStatsAccumulator().snapshot().copy(
        exposureSeconds = RideSummaryNotificationDecider.MIN_EXPOSURE_SECONDS,
        overtakesTotal = overtakes,
    )

    private fun benchSnap(): RideStatsSnapshot = RideStatsAccumulator().snapshot()

    // ── decider ──────────────────────────────────────────────────────────

    @Test
    fun plan_firstMeaningfulSnapshot_checkpointsPartial() {
        val record = RideCheckpointDecider.plan(
            prevRecord = null,
            snap = meaningfulSnap(),
            radarOffSinceMs = null,
            nowMonoMs = 50_000L,
            nowWallMs = 1_000_000L,
        )
        assertNotNull(record)
        assertTrue("an in-flight ride must checkpoint as partial", record!!.partial)
        assertEquals("in-flight end time is 'now'", 1_000_000L, record.endedAtMs)
    }

    @Test
    fun plan_timeDerivedDriftOnly_writesNothing() {
        // Between two ticks with no riding change, the snapshot still
        // differs in its time-derived rate field and the candidate's end
        // time advances. Neither is record-relevant data: the off-episode's
        // 2 s ticks and the in-flight idle ticks must not hit flash.
        val snap = meaningfulSnap()
        val prev = RideCheckpointDecider.plan(null, snap, null, 50_000L, 1_000_000L)!!

        val drifted = snap.copy(alertsPerHourOfRide = 12.3f)
        val record = RideCheckpointDecider.plan(
            prevRecord = prev,
            snap = drifted,
            radarOffSinceMs = null,
            nowMonoMs = 80_000L,
            nowWallMs = 1_030_000L,
        )
        assertNull("rate/end-time drift alone must never write", record)
    }

    @Test
    fun plan_offEpisodeTicks_afterTheEdgeRewrite_writeNothing() {
        val snap = meaningfulSnap()
        val edge = RideCheckpointDecider.plan(null, snap, 90_000L, 100_000L, 2_000_000L)!!
        assertFalse(edge.partial)

        // 2 s later, same stats, same off instant: the conversion re-bases
        // on a fresh now-pair but the record-relevant data is unchanged.
        val next = RideCheckpointDecider.plan(
            prevRecord = edge,
            snap = snap,
            radarOffSinceMs = 90_000L,
            nowMonoMs = 102_000L,
            nowWallMs = 2_002_000L,
        )
        assertNull("the off-episode dwell must be write-free", next)
    }

    @Test
    fun plan_benchBlip_neverCheckpoints() {
        val record = RideCheckpointDecider.plan(
            prevRecord = null,
            snap = benchSnap(),
            radarOffSinceMs = null,
            nowMonoMs = 50_000L,
            nowWallMs = 1_000_000L,
        )
        assertNull("a non-meaningful ride must never checkpoint", record)
    }

    @Test
    fun plan_offEdge_rewritesCompleteWithOffInstantEnd() {
        // Same stats, but the radar-off edge flips partial -> complete: the
        // final rewrite must fire even though the ride data is unchanged, and
        // its end time is the off instant converted to wall time.
        val snap = meaningfulSnap()
        val prev = RideCheckpointDecider.plan(null, snap, null, 50_000L, 1_000_000L)!!
        val record = RideCheckpointDecider.plan(
            prevRecord = prev,
            snap = snap,
            radarOffSinceMs = 90_000L,
            nowMonoMs = 100_000L, // off 10 s ago
            nowWallMs = 2_000_000L,
        )
        assertNotNull("the off-edge must rewrite the checkpoint as complete", record)
        assertFalse(record!!.partial)
        assertEquals("ended at the off instant, not 'now'", 2_000_000L - 10_000L, record.endedAtMs)
    }

    @Test
    fun plan_realRidingChange_writes() {
        val prev = RideCheckpointDecider.plan(null, meaningfulSnap(overtakes = 5), null, 1L, 10L)!!
        val record = RideCheckpointDecider.plan(
            prevRecord = prev,
            snap = meaningfulSnap(overtakes = 6),
            radarOffSinceMs = null,
            nowMonoMs = 2L,
            nowWallMs = 20L,
        )
        assertNotNull("a real stats change must write", record)
        assertEquals(6, record!!.overtakes)
    }

    // ── store ────────────────────────────────────────────────────────────

    @Test
    fun writeThenRead_roundTrips_andNoRidesLeaveNoSlot() {
        val s = store()
        val finished = RideCheckpointDecider.plan(null, meaningfulSnap(overtakes = 7), 40_000L, 50_000L, 1_000_000L)!!
        val running = RideCheckpointDecider.plan(null, meaningfulSnap(overtakes = 8), null, 50_000L, 1_000_000L)!!
        assertTrue(s.write(listOf(finished, running)))
        assertEquals(listOf(finished, running), s.read())
        assertEquals("a read leaves the slot", listOf(finished, running), s.read())

        assertTrue(s.write(emptyList()))
        assertFalse(java.io.File(java.io.File(tmp.root, "ride-history"), "checkpoint.json").exists())
    }

    @Test
    fun write_saysWhetherTheSlotHoldsTheRide() {
        val record = RideCheckpointDecider.plan(null, meaningfulSnap(), null, 1L, 10L)!!
        assertTrue(store().write(listOf(record)))
        assertFalse("no storage", RideCheckpointStore({ null }).write(listOf(record)))
        assertFalse("storage that throws", RideCheckpointStore({ throw IllegalStateException("no storage") }).write(listOf(record)))
        val unreadable = object : AbstractList<UrgentWarningEntry>() {
            override val size = 1
            override fun get(index: Int) = throw IllegalStateException("no entry")
        }
        assertFalse("a ride with no line", store().write(listOf(record.copy(urgentWarnings = unreadable))))
    }

    @Test
    fun read_aSlotItCannotRead_isNullAndLeavesTheSlot() {
        val record = RideCheckpointDecider.plan(null, meaningfulSnap(), null, 1L, 10L)!!
        store().write(listOf(record))
        assertNull("storage that throws", RideCheckpointStore({ throw IllegalStateException("no storage") }).read())
        assertNull("no storage", RideCheckpointStore({ null }).read())
        assertEquals(listOf(record), store().read())
    }

    @Test
    fun read_corruptSlot_isEmptyAndClears() {
        val s = store()
        val dir = java.io.File(tmp.root, RideHistoryStore.HISTORY_DIR)
        dir.mkdirs()
        java.io.File(dir, RideCheckpointStore.FILE_NAME).writeText("{not json")

        assertEquals("a corrupt checkpoint must be discarded, not fatal", emptyList<RideHistoryRecord>(), s.read())
        assertFalse(
            "the corrupt slot must be deleted so it can't wedge future starts",
            java.io.File(dir, RideCheckpointStore.FILE_NAME).exists(),
        )
    }

    @Test
    fun write_overwritesThePreviousSlot() {
        val s = store()
        val first = RideCheckpointDecider.plan(null, meaningfulSnap(1), null, 1L, 10L)!!
        val second = RideCheckpointDecider.plan(null, meaningfulSnap(9), null, 2L, 20L)!!
        s.write(listOf(first))
        s.write(listOf(second))
        assertEquals("the newest write wins", listOf(second), s.read())
    }

    @Test
    fun read_missingDir_isEmpty() {
        assertEquals(emptyList<RideHistoryRecord>(), store().read())
    }

    // ── coordinator lifecycle ────────────────────────────────────────────

    private class CoordinatorHarness(root: java.io.File) {
        val store = RideCheckpointStore({ root })
        val history = mutableListOf<RideHistoryRecord>()
        val journal = mutableListOf<String>()

        /** Whether the slot still held the ride as each row was written. */
        val slotAtAppend = mutableListOf<Boolean>()

        /** Why the history takes no ride, or null when it does. */
        var refusal: String? = null
        var now = 0L

        /** How long the history takes to write a ride. */
        var writeMs = 0L
        private val slot = java.io.File(java.io.File(root, "ride-history"), "checkpoint.json")
        val coordinator = RideCheckpointCoordinator(
            store = store,
            appendToHistory = {
                if (refusal == null) {
                    slotAtAppend.add(slot.exists())
                    history.add(it)
                    now += writeMs
                }
                refusal
            },
            journal = { journal.add(it) },
            clock = { now },
        )
    }

    @Test
    fun coordinator_recoverOnStart_flushesAndJournals() {
        val h = CoordinatorHarness(tmp.root)
        val leftover = RideCheckpointDecider.plan(null, meaningfulSnap(), null, 1L, 10L)!!
        h.store.write(listOf(leftover))

        assertEquals(
            "a recovered checkpoint is returned (feeds the restarted-mid-ride flag)",
            leftover,
            h.coordinator.recoverOnStart(),
        )

        assertEquals(listOf(leftover), h.history)
        assertEquals(1, h.journal.size)
        assertTrue("journal line must carry the partial flag", h.journal[0].contains("partial=true"))
        assertEquals("the ride is in the history before the slot goes", listOf(true), h.slotAtAppend)
        assertEquals("the flushed slot must be cleared", emptyList<RideHistoryRecord>(), h.store.read())
    }

    @Test
    fun coordinator_recoverOnStart_returnsTheRideThatWasRunningAndSavesBoth() {
        val h = CoordinatorHarness(tmp.root)
        val finished = RideCheckpointDecider.plan(null, meaningfulSnap(overtakes = 1), 1L, 2L, 10L)!!
        val running = RideCheckpointDecider.plan(null, meaningfulSnap(overtakes = 2), null, 3L, 30L)!!
        h.store.write(listOf(finished, running))
        assertEquals(running, h.coordinator.recoverOnStart())
        assertEquals(listOf(finished, running), h.history)
        assertEquals(
            listOf("ride found in the checkpoint and added to the history (partial=false)", "ride found in the checkpoint and added to the history (partial=true)"),
            h.journal,
        )
    }

    @Test
    fun coordinator_recoverOnStart_noCheckpoint_isSilent() {
        val h = CoordinatorHarness(tmp.root)
        assertNull(
            "no checkpoint means no mid-ride death",
            h.coordinator.recoverOnStart(),
        )
        assertTrue(h.history.isEmpty())
        assertTrue(h.journal.isEmpty())
    }

    @Test
    fun coordinator_tick_writesThenStaysQuiet() {
        val h = CoordinatorHarness(tmp.root)
        val snap = meaningfulSnap()
        h.coordinator.tick({ snap }, null, 1L, 10L)
        h.coordinator.tick({ snap.copy(alertsPerHourOfRide = 9f) }, null, 2L, 20L)

        // One write happened; the drift-only second tick must not replace it.
        assertEquals(10L, h.store.read()!!.single().endedAtMs)
    }

    @Test
    fun aCheckpointThatFailedIsWrittenAgainByTheNextTick() {
        val h = CoordinatorHarness(tmp.root)
        val inTheWay = java.io.File(tmp.root, "ride-history").apply { writeText("a file where the folder belongs") }
        h.coordinator.tick({ meaningfulSnap() }, null, 1L, 10L)
        assertTrue("still a ride to save", h.coordinator.holdsRide)
        assertTrue(inTheWay.delete())
        h.coordinator.tick({ meaningfulSnap() }, null, 2L, 20L)
        assertEquals(20L, h.store.read()!!.single().endedAtMs)
    }

    @Test
    fun coordinator_rideOver_savesTheCheckpointedRideOnce() {
        val h = CoordinatorHarness(tmp.root)
        h.coordinator.tick({ meaningfulSnap() }, null, 1L, 10L)
        h.coordinator.rideOver(restarted = false, offSinceMs = 1_000L)
        assertFalse(h.coordinator.holdsRide)
        h.now = 184_900L
        h.writeMs = 1_000L
        assertTrue(h.coordinator.saveWaiting())
        val row = h.history.single()
        assertEquals(5, row.overtakes)
        assertEquals(300L, row.exposureSeconds)
        assertEquals(10L, row.endedAtMs)
        assertTrue(row.partial)
        assertFalse(row.restarted)
        assertEquals("the ride is in the history before the slot goes", listOf(true), h.slotAtAppend)
        assertEquals(emptyList<RideHistoryRecord>(), h.store.read())
        assertEquals("the write's second counts", listOf("ride saved 184 s after the radar went off"), h.journal)
        h.coordinator.rideOver(restarted = false, offSinceMs = 1_000L)
        assertFalse(h.coordinator.saveWaiting())
        assertEquals(1, h.history.size)
    }

    /** A summary's own record is newer than the slot's, and is what a death
     *  before the history takes it must leave. */
    @Test
    fun coordinator_ridesTheHistoryCannotTake_waitInTheSlotOldestFirst() {
        val h = CoordinatorHarness(tmp.root)
        h.refusal = "no-storage"
        h.coordinator.tick({ meaningfulSnap(1) }, 1L, 2L, 10L)
        val summary = RideHistoryRecord.fromSnapshot(meaningfulSnap(2), endedAtMs = 11L)
        h.coordinator.rideOver(restarted = true, offSinceMs = 0L, record = summary)
        assertFalse(h.coordinator.saveWaiting())
        assertEquals(listOf(summary.copy(restarted = true)), h.store.read())
        h.coordinator.tick({ meaningfulSnap(3) }, null, 200_000L, 20L)
        h.coordinator.onStop(restarted = false, offSinceMs = null)
        assertEquals(listOf(2 to true, 3 to false), h.store.read()?.map { it.overtakes to it.restarted })
        val refused = "ride not saved yet: the history did not take it (no-storage)"
        assertEquals("once, however often it is asked", listOf(refused), h.journal)

        h.refusal = null
        h.now = 400_000L
        assertTrue(h.coordinator.saveWaiting())
        assertEquals(listOf(summary.copy(restarted = true)), h.history)
        assertEquals("the ride still running stays", listOf(3), h.store.read()?.map { it.overtakes })
        val waited = "ride waited to be saved: the history had not taken it (no-storage)"
        assertEquals(listOf(refused, "ride saved 400 s after the radar went off", waited), h.journal)
    }

    @Test
    fun eachRideTheHistoryRefusesIsLoggedOnce() {
        val h = CoordinatorHarness(tmp.root)
        fun refusedRide(overtakes: Int) {
            h.refusal = "IOException"
            h.coordinator.tick({ meaningfulSnap(overtakes) }, 0L, 0L, 10L)
            h.coordinator.rideOver(restarted = false, offSinceMs = 0L)
            repeat(3) { h.coordinator.saveWaiting() }
        }
        val refused = "ride not saved yet: the history did not take it (IOException)"
        refusedRide(1)
        assertEquals(listOf(refused), h.journal)
        h.refusal = null
        assertTrue(h.coordinator.saveWaiting())
        refusedRide(2)
        val waited = "ride waited to be saved: the history had not taken it (IOException)"
        assertEquals(listOf(refused, "ride saved 0 s after the radar went off", waited, refused), h.journal)
    }

    @Test
    fun aSlotUnreadAtTheStartIsReadByTheFirstPassThatCan() {
        val h = CoordinatorHarness(tmp.root)
        val earlier = RideCheckpointDecider.plan(null, meaningfulSnap(1), 1L, 2L, 10L)!!
        h.store.write(listOf(earlier))
        val slot = java.io.File(java.io.File(tmp.root, "ride-history"), "checkpoint.json")
        assertTrue(slot.setReadable(false))
        assertNull(h.coordinator.recoverOnStart())
        assertFalse(h.coordinator.saveWaiting())
        assertTrue(slot.setReadable(true))
        assertTrue(h.coordinator.saveWaiting())
        assertEquals(listOf(earlier), h.history)
        assertEquals(listOf("ride found in the checkpoint and added to the history (partial=false)"), h.journal)
        assertFalse(slot.exists())
    }

    @Test
    fun aSlotUnreadAtTheStartIsReadBeforeTheNextRideIsWritten() {
        val h = CoordinatorHarness(tmp.root)
        val earlier = RideCheckpointDecider.plan(null, meaningfulSnap(1), 1L, 2L, 10L)!!
        h.store.write(listOf(earlier))
        val slot = java.io.File(java.io.File(tmp.root, "ride-history"), "checkpoint.json")
        assertTrue(slot.setReadable(false))
        assertNull(h.coordinator.recoverOnStart())
        assertTrue(slot.setReadable(true))
        h.coordinator.tick({ meaningfulSnap(2) }, null, 3L, 30L)
        assertEquals(listOf(1, 2), h.store.read()?.map { it.overtakes })
        assertTrue(h.coordinator.saveWaiting())
        assertEquals(listOf(earlier), h.history)
        assertEquals(listOf("ride found in the checkpoint and added to the history (partial=false)"), h.journal)
        assertEquals("only the ride still running stays", listOf(2), h.store.read()?.map { it.overtakes })
    }

    @Test
    fun aSlotFirstReadAsARideEndsPutsItsRideAheadOfThatOne() {
        val earlier = RideCheckpointDecider.plan(null, meaningfulSnap(1), 1L, 2L, 10L)!!
        store().write(listOf(earlier))
        var root: java.io.File? = null
        val history = mutableListOf<Int>()
        val coordinator = RideCheckpointCoordinator(
            store = RideCheckpointStore({ root }),
            appendToHistory = {
                history.add(it.overtakes)
                null
            },
            journal = {},
        )
        assertNull(coordinator.recoverOnStart())
        coordinator.tick({ meaningfulSnap(2) }, 3L, 3L, 30L)
        root = tmp.root
        coordinator.rideOver(restarted = false, offSinceMs = 3L)
        assertEquals(listOf(1, 2), store().read()?.map { it.overtakes })
        assertTrue(coordinator.saveWaiting())
        assertEquals(listOf(1, 2), history)
    }

    /** Or the ride under way, and every later one, would have no checkpoint. */
    @Test
    fun aSlotStillUnreadableGivesWayToTheNextRide() {
        val h = CoordinatorHarness(tmp.root)
        h.store.write(listOf(RideCheckpointDecider.plan(null, meaningfulSnap(1), 1L, 2L, 10L)!!))
        assertTrue(java.io.File(java.io.File(tmp.root, "ride-history"), "checkpoint.json").setReadable(false))
        assertNull(h.coordinator.recoverOnStart())
        h.coordinator.tick({ meaningfulSnap(2) }, null, 3L, 30L)
        assertEquals(listOf(2), h.store.read()?.map { it.overtakes })
        h.coordinator.tick({ meaningfulSnap(3) }, null, 4L, 40L)
        assertEquals("nor is its own ride taken for the one before", listOf(3), h.store.read()?.map { it.overtakes })
        assertEquals(listOf("crash checkpoint could not be read and was replaced; any ride in it is lost"), h.journal)
    }

    @Test
    fun aCorruptSlotIsLoggedAsItIsDeleted() {
        val slot = java.io.File(java.io.File(tmp.root, "ride-history").apply { mkdirs() }, "checkpoint.json").apply { writeText("{not json") }
        val h = CoordinatorHarness(tmp.root)
        assertNull(h.coordinator.recoverOnStart())
        h.coordinator.saveWaiting()
        assertFalse(slot.exists())
        assertEquals(listOf("crash checkpoint held no readable ride and was deleted"), h.journal)
    }

    private val dir get() = java.io.File(tmp.root, "ride-history")

    @Test
    fun aCorruptSlotThatCannotBeDeletedIsNotLoggedAsDeleted() {
        val slot = java.io.File(dir.apply { mkdirs() }, "checkpoint.json").apply { writeText("{not json") }
        val h = CoordinatorHarness(tmp.root)
        assertTrue(dir.setWritable(false))
        try {
            assertNull(h.coordinator.recoverOnStart())
            h.coordinator.saveWaiting()
            assertTrue(slot.exists())
            assertEquals(listOf("crash checkpoint held no readable ride and could not be deleted"), h.journal)
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun aTornRideBesideAReadableOneIsLogged() {
        val whole = RideCheckpointDecider.plan(null, meaningfulSnap(1), 1L, 2L, 10L)!!
        java.io.File(dir.apply { mkdirs() }, "checkpoint.json").writeText(whole.toJsonLine() + "\n" + whole.toJsonLine().dropLast(20))
        val h = CoordinatorHarness(tmp.root)
        assertEquals(whole, h.coordinator.recoverOnStart())
        assertEquals(listOf(whole), h.history)
        assertEquals(
            listOf("crash checkpoint held an unreadable ride beside a readable one", "ride found in the checkpoint and added to the history (partial=false)"),
            h.journal,
        )
    }

    /** The next start finds it there and adds it again. */
    @Test
    fun aSavedRideThatStaysInTheSlotIsLoggedOnce() {
        val h = CoordinatorHarness(tmp.root)
        h.coordinator.tick({ meaningfulSnap() }, 0L, 0L, 10L)
        h.coordinator.rideOver(restarted = false, offSinceMs = 0L)
        assertTrue(dir.setWritable(false))
        try {
            assertTrue(h.coordinator.saveWaiting())
            assertFalse(h.coordinator.saveWaiting())
            assertEquals(1, h.history.size)
            assertEquals(1, h.store.read()?.size)
            assertEquals(listOf("ride saved 0 s after the radar went off", "crash checkpoint could not be cleared of a ride that was saved"), h.journal)
        } finally {
            dir.setWritable(true)
        }
    }

    /** Every pass asks for the slot again while it cannot be read or written. */
    @Test
    fun aSlotThatStaysUnusableIsWarnedOfOncePerRunOfFailures() {
        val record = RideCheckpointDecider.plan(null, meaningfulSnap(), null, 1L, 10L)!!
        var root: java.io.File? = null
        val s = RideCheckpointStore({ root ?: throw IllegalStateException("no storage") })
        ShadowLog.clear()
        fun warnings() = ShadowLog.getLogsForTag("BikeRadar.RideHistory").map { it.msg.substringBefore(" failed") }
        for (run in 1..2) {
            root = null
            repeat(3) {
                assertNull(s.read())
                assertFalse(s.write(listOf(record)))
            }
            assertEquals(run, warnings().count { it == "checkpoint read" })
            assertEquals(run, warnings().count { it == "checkpoint write" })
            root = tmp.root
            assertTrue(s.write(listOf(record)))
            assertEquals(listOf(record), s.read())
        }
    }

    @Test
    fun coordinator_tick_swallowsSnapshotRaces() {
        // The snapshot read can race the Main-thread stats writer; the tick
        // must log and survive - a throw would skip the rest of the ride's end.
        val h = CoordinatorHarness(tmp.root)
        ShadowLog.clear()
        fun warnings() = ShadowLog.getLogsForTag("BikeRadar").count { it.msg.startsWith("ride checkpoint skipped") }
        for (run in 1..2) {
            // Asked for again every 2 s.
            repeat(3) { h.coordinator.tick({ throw ConcurrentModificationException("torn read") }, null, 1L, 10L) }
            assertEquals("once a run of failures", run, warnings())
            assertEquals(emptyList<RideHistoryRecord>(), h.store.read())
            // Nothing to write, which is not a failure.
            h.coordinator.tick({ benchSnap() }, null, 1L, 10L)
        }
    }

    // ── record partial flag ──────────────────────────────────────────────

    @Test
    fun partialFlag_roundTripsThroughJson_andDefaultsFalse() {
        val partial = RideCheckpointDecider.plan(null, meaningfulSnap(), null, 1L, 10L)!!
        assertTrue(RideHistoryRecord.fromJsonLine(partial.toJsonLine())!!.partial)

        val complete = partial.copy(partial = false)
        val line = complete.toJsonLine()
        assertFalse(
            "complete records must serialize without the key (old readers unchanged)",
            line.contains("partial"),
        )
        assertFalse(RideHistoryRecord.fromJsonLine(line)!!.partial)
    }
}
