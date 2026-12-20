// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM coverage of [EBikeSnapshotCoordinator] - the orchestration around
 * the (separately-tested) [RideEdgeDetector] / [RidingSpeedGate] / capture
 * formatter: snapshot caching, alert-path staleness, the once-per-session
 * odometer baseline, the ride-edge HA publish + clog wiring, the lock and
 * drive battery reports and the riding-speed wiring. Replaces the inline service logic that had no test seam.
 */
class EBikeSnapshotCoordinatorTest {

    private var now = 1_000L
    private val clogLines = mutableListOf<String>()
    private val rideEdges = mutableListOf<Pair<String, String>>()
    private val iso = "ride-iso-stub" // opaque stand-in; production injects Instant.now().toString()

    private val coord = EBikeSnapshotCoordinator(
        clock = { now },
        clog = { clogLines += it },
        publishRideEdge = { edge, t -> rideEdges += (edge to t) },
        nowIso = { iso },
    )

    private fun feed(snap: LiveDataSnapshot, atMs: Long = now) {
        now = atMs
        coord.onSnapshot(snap)
    }

    private fun clogged(token: String) = clogLines.count { it.contains(token) }

    private fun snapshotAt(atMs: Long): LiveDataSnapshot? {
        now = atMs
        return coord.snapshot()
    }

    private fun ridingAt(atMs: Long): Boolean = coord.ridingSinceMs(atMs) != null

    @Test
    fun cachesSnapshotAndTimestamp() {
        val snap = LiveDataSnapshot(batterySoc = 80)
        feed(snap, atMs = 5_000L)
        assertSame(snap, coord.snapshot())
        assertSame(snap, coord.lastSnapshotAnyAge())
        assertEquals(5_000L, coord.snapshotAtMs())
    }

    @Test
    fun startsWithNullSnapshot() {
        assertNull(snapshotAt(0L))
        assertNull(coord.lastSnapshotAnyAge())
        assertEquals(0L, coord.snapshotAtMs())
        assertFalse(coord.hasEverSeenSnapshot())
    }

    // ── staleness on the alert path ──────────────────────────────────────────

    @Test
    fun theAlertSnapshotHoldsForThreeSecondsAndNoLonger() {
        val snap = LiveDataSnapshot(bikeNotDriving = true)
        feed(snap, atMs = 10_000L)
        assertSame(snap, snapshotAt(13_000L))
        assertNull("Flow stopped streaming: the alert path must not see it", snapshotAt(13_001L))
    }

    @Test
    fun aStaleSnapshotIsStillThereForCallersThatGateTheirOwnAge() {
        val snap = LiveDataSnapshot(systemLocked = false)
        feed(snap, atMs = 10_000L)
        assertNull(snapshotAt(40_000L))
        assertSame(snap, coord.lastSnapshotAnyAge())
        assertEquals(10_000L, coord.snapshotAtMs())
    }

    @Test
    fun aLockTheBikeHasStoppedSendingIsForgottenAndNothingElse() {
        // 3_001 ms after the last frame: one past the alert path's freshness.
        val original = LiveDataSnapshot(
            systemLocked = true,
            batterySoc = 64,
            speedRaw = 1800,
            odometerM = 12_000L,
            bikeNotDriving = true,
        )
        feed(original, atMs = 5_000L)
        now = 8_001L
        assertTrue(coord.forgetSilentLock())
        assertEquals(original.copy(systemLocked = null), coord.lastSnapshotAnyAge())
        assertEquals(5_000L, coord.snapshotAtMs())
        assertNull("still too old for the alert path", coord.snapshot())
        assertTrue(coord.hasEverSeenSnapshot())
    }

    @Test
    fun aLockTheBikeIsStillSendingIsKept() {
        feed(LiveDataSnapshot(systemLocked = true), atMs = 5_000L)
        now = 8_000L
        assertFalse(coord.forgetSilentLock())
        assertEquals(true, coord.lastSnapshotAnyAge()?.systemLocked)
    }

    @Test
    fun anUnlockedReadingIsNeverForgotten() {
        // The forgot-to-lock reminder fires only on a last reading of unlocked.
        feed(LiveDataSnapshot(systemLocked = false), atMs = 5_000L)
        now = 60_000L
        assertFalse(coord.forgetSilentLock())
        assertEquals(false, coord.lastSnapshotAnyAge()?.systemLocked)
    }

    @Test
    fun forgettingTheLockLeavesTheRidingConfirmationAlone() {
        val sustained = RidingSpeedGate.SUSTAIN_MS
        feed(LiveDataSnapshot(speedRaw = 1800), atMs = 0L)
        feed(LiveDataSnapshot(systemLocked = true, speedRaw = 1800), atMs = sustained)
        val later = sustained + 3_001L
        assertTrue(ridingAt(later))
        now = later
        coord.forgetSilentLock()
        assertNull(coord.lastSnapshotAnyAge()?.systemLocked)
        assertTrue(ridingAt(later))
    }

    @Test
    fun forgettingBeforeAnySnapshotLeavesNone() {
        now = 60_000L
        assertFalse(coord.forgetSilentLock())
        assertNull(coord.lastSnapshotAnyAge())
        assertFalse(coord.hasEverSeenSnapshot())
    }

    @Test
    fun forgettingStartsAgainAsIfNoBikeHadStreamed() {
        // Riding, mid-ride and with an odometer baseline, then the rider
        // switches eBike data off.
        feed(LiveDataSnapshot(systemLocked = true, odometerM = 1_000L, speedRaw = riding), atMs = 0L)
        feed(LiveDataSnapshot(systemLocked = false, bikeNotDriving = false, speedRaw = riding), atMs = 30_000L)
        assertTrue(ridingAt(30_000L))
        assertEquals(listOf("started" to iso), rideEdges)

        coord.forget()
        assertNull(coord.lastSnapshotAnyAge())
        assertEquals(0L, coord.snapshotAtMs())
        assertFalse(coord.hasEverSeenSnapshot())
        assertFalse(ridingAt(30_000L))

        // The next frames are a new bike's first: a fresh odometer baseline
        // and a ride edge from scratch.
        feed(LiveDataSnapshot(systemLocked = true, odometerM = 5_000L), atMs = 31_000L)
        assertTrue(clogLines.last { it.startsWith("ebike") }.contains("odo_delta_m=0"))
        feed(LiveDataSnapshot(systemLocked = false, bikeNotDriving = false), atMs = 32_000L)
        assertEquals(listOf("started" to iso, "started" to iso), rideEdges)
    }

    @Test
    fun aFreshFrameRevivesTheAlertSnapshot() {
        feed(LiveDataSnapshot(speedRaw = 0), atMs = 10_000L)
        assertNull(snapshotAt(20_000L))
        val next = LiveDataSnapshot(speedRaw = 1800)
        feed(next, atMs = 20_000L)
        assertSame(next, coord.snapshot())
    }

    @Test
    fun hasEverSeenSnapshotIsStickyAfterFirstFrame() {
        assertFalse(coord.hasEverSeenSnapshot())
        feed(LiveDataSnapshot(batterySoc = 50))
        assertTrue(coord.hasEverSeenSnapshot())
    }

    @Test
    fun odometerBaselineCapturedOnceAcrossSnapshots() {
        // First snapshot fixes the baseline; the capture line logs the delta
        // from it, so a later snapshot's delta is measured against the FIRST
        // odometer, not refreshed each frame.
        feed(LiveDataSnapshot(odometerM = 1_000L))
        feed(LiveDataSnapshot(odometerM = 1_250L))
        val lastLine = clogLines.last { it.startsWith("ebike") }
        assertTrue("expected delta 250 vs baseline 1000, got: $lastLine", lastLine.contains("odo_delta_m=250"))
    }

    @Test
    fun allNullSnapshotLogsNoCaptureLine() {
        feed(LiveDataSnapshot())
        assertEquals(0, clogLines.count { it.startsWith("ebike") })
    }

    @Test
    fun firstSnapshotDoesNotSynthesizeRideEdge() {
        // The first observation of a locked+stopped bike must not fabricate an
        // "ended" (or "started") edge.
        feed(LiveDataSnapshot(systemLocked = true))
        assertEquals(0, rideEdges.size)
        assertEquals(0, clogged("ride_edge"))
    }

    @Test
    fun rideEdgeStartedPublishesAndLogs() {
        feed(LiveDataSnapshot(systemLocked = true)) // seed: parked, firstSnapshotSeen
        feed(LiveDataSnapshot(systemLocked = false, bikeNotDriving = false)) // unlock + wheel turning
        assertEquals(listOf("started" to iso), rideEdges)
        assertEquals(1, clogged("ride_edge=started"))
    }

    @Test
    fun rideEdgeEndedPublishesAndLogs() {
        feed(LiveDataSnapshot(systemLocked = true))
        feed(LiveDataSnapshot(systemLocked = false, bikeNotDriving = false)) // STARTED
        feed(LiveDataSnapshot(systemLocked = true)) // lock -> ENDED
        assertEquals(listOf("started" to iso, "ended" to iso), rideEdges)
        assertEquals(1, clogged("ride_edge=ended"))
    }

    @Test
    fun midRideTrafficStopDoesNotPublishEdge() {
        feed(LiveDataSnapshot(systemLocked = true))
        feed(LiveDataSnapshot(systemLocked = false, bikeNotDriving = false)) // STARTED
        rideEdges.clear()
        feed(LiveDataSnapshot(systemLocked = false, bikeNotDriving = true)) // wheel at rest, still unlocked
        assertEquals(0, rideEdges.size)
    }

    @Test
    fun cachesTimestampOnEverySnapshot() {
        feed(LiveDataSnapshot(batterySoc = 50), atMs = 5_000L)
        assertEquals(5_000L, coord.snapshotAtMs())
        feed(LiveDataSnapshot(batterySoc = 51), atMs = 9_000L)
        assertEquals(9_000L, coord.snapshotAtMs()) // freshness advances; the radar-drop gate relies on it
    }

    // ── the lock state reported to Home Assistant ────────────────────────────

    private val locks = mutableListOf<Pair<Boolean, String>>()
    private var lockIsoCalls = 0
    private val lockCoord = EBikeSnapshotCoordinator(
        clock = { now },
        clog = {},
        publishRideEdge = { _, _ -> },
        nowIso = { "1970-01-01T00:00:0${++lockIsoCalls}Z" },
        reportLock = { locked, t -> locks += locked to t },
    )

    private fun heard(locked: Boolean?) = lockCoord.onSnapshot(LiveDataSnapshot(systemLocked = locked, batterySoc = 50))

    @Test
    fun aFrameWithNoLockReportsNothingAndTheFirstLockReportsOnce() {
        heard(null)
        assertEquals(emptyList<Pair<Boolean, String>>(), locks)
        heard(true)
        assertEquals(listOf(true to "1970-01-01T00:00:01Z"), locks)
    }

    @Test
    fun aRepeatedLockIsReportedOnce() {
        heard(true)
        heard(true)
        heard(true)
        assertEquals(listOf(true to "1970-01-01T00:00:01Z"), locks)
    }

    @Test
    fun anUnlockHeardAfterAReconnectionIsReported() {
        // A reconnection starts from an empty snapshot, so its first frames
        // carry no lock.
        heard(true)
        heard(null)
        heard(null)
        heard(false)
        assertEquals(listOf(true to "1970-01-01T00:00:01Z", false to "1970-01-01T00:00:02Z"), locks)
    }

    @Test
    fun theSameLockHeardAfterAReconnectionIsNotReportedAgain() {
        heard(true)
        heard(null)
        heard(true)
        assertEquals(listOf(true to "1970-01-01T00:00:01Z"), locks)
    }

    @Test
    fun everyChangeIsReportedInTheOrderHeard() {
        heard(false)
        heard(true)
        heard(false)
        assertEquals(
            listOf(false to "1970-01-01T00:00:01Z", true to "1970-01-01T00:00:02Z", false to "1970-01-01T00:00:03Z"),
            locks,
        )
    }

    @Test
    fun droppingASilentLockDoesNotMakeTheNextLockNew() {
        lockCoord.onSnapshot(LiveDataSnapshot(systemLocked = true))
        now += 3_001L
        assertTrue(lockCoord.forgetSilentLock())
        assertEquals(listOf(true to "1970-01-01T00:00:01Z"), locks)
        heard(true)
        assertEquals(listOf(true to "1970-01-01T00:00:01Z"), locks)
    }

    @Test
    fun afterForgettingTheBikeTheNextLockIsReportedAgain() {
        heard(true)
        lockCoord.forget()
        heard(true)
        assertEquals(listOf(true to "1970-01-01T00:00:01Z", true to "1970-01-01T00:00:02Z"), locks)
    }

    // ── the drive battery level offered to Home Assistant ────────────────────

    private val levels = mutableListOf<Int>()
    private var paused = false
    private val batteryCoord = EBikeSnapshotCoordinator(
        clock = { now },
        clog = {},
        publishRideEdge = { _, _ -> },
        nowIso = { iso },
        reportBattery = { levels += it },
        isPaused = { paused },
    )

    private fun level(soc: Int?, atMs: Long = now) {
        now = atMs
        batteryCoord.onSnapshot(LiveDataSnapshot(batterySoc = soc))
    }

    @Test
    fun aRepeatedLevelIsOfferedOnce() {
        // Several frames a second while Flow streams.
        for (t in 0L..1_000L step 200L) level(72, atMs = 10_000L + t)
        level(71, atMs = 11_200L)
        level(71, atMs = 11_400L)
        assertEquals(listOf(72, 71), levels)
    }

    @Test
    fun anUnchangedLevelIsOfferedAgainAtTheHeartbeat() {
        level(72, atMs = 10_000L)
        level(72, atMs = 309_999L)
        assertEquals(listOf(72), levels)
        level(72, atMs = 310_000L)
        assertEquals(listOf(72, 72), levels)
        level(72, atMs = 609_999L)
        assertEquals("the heartbeat runs from the last offer", listOf(72, 72), levels)
    }

    @Test
    fun noLevelIsMadeUpWhenTheFrameCarriesNoneOrOneOutOfRange() {
        level(null)
        level(-1)
        level(101)
        assertEquals(emptyList<Int>(), levels)
        level(0)
        level(100)
        assertEquals(listOf(0, 100), levels)
    }

    @Test
    fun noLevelIsOfferedWhileAlertsArePaused() {
        paused = true
        level(72, atMs = 10_000L)
        level(71, atMs = 400_000L)
        assertEquals(emptyList<Int>(), levels)
    }

    @Test
    fun aLevelHeardDuringAPauseGoesOutAtTheFirstFrameAfterIt() {
        level(72, atMs = 10_000L)
        paused = true
        level(71, atMs = 11_000L)
        paused = false
        level(71, atMs = 11_200L)
        assertEquals(listOf(72, 71), levels)
    }

    @Test
    fun anUnchangedLevelWhoseHeartbeatFellDueDuringAPauseGoesOutAfterIt() {
        level(72, atMs = 10_000L)
        paused = true
        level(72, atMs = 400_000L)
        paused = false
        level(72, atMs = 400_200L)
        assertEquals(listOf(72, 72), levels)
    }

    @Test
    fun afterForgettingTheBikeTheSameLevelIsOfferedAgain() {
        level(72, atMs = 10_000L)
        batteryCoord.forget()
        level(72, atMs = 10_200L)
        assertEquals(listOf(72, 72), levels)
    }

    @Test
    fun framesCarryingALockAndALevelReportEachOnItsOwnTerms() {
        // Real streams are cumulative: every frame after the first level carries it.
        val bothLocks = mutableListOf<Pair<Boolean, String>>()
        val bothLevels = mutableListOf<Int>()
        var isoCalls = 0
        val both = EBikeSnapshotCoordinator(
            clock = { now },
            clog = {},
            publishRideEdge = { _, _ -> },
            nowIso = { "1970-01-01T00:00:0${++isoCalls}Z" },
            reportLock = { locked, t -> bothLocks += locked to t },
            reportBattery = { bothLevels += it },
        )
        now = 10_000L
        both.onSnapshot(LiveDataSnapshot(systemLocked = true, batterySoc = 72))
        now = 10_200L
        both.onSnapshot(LiveDataSnapshot(systemLocked = false, batterySoc = 72))
        assertEquals(listOf(true to "1970-01-01T00:00:01Z", false to "1970-01-01T00:00:02Z"), bothLocks)
        assertEquals(listOf(72), bothLevels)
    }

    // ── speed-based riding confirmation (RidingSpeedGate wiring) ─────────────

    /** Speed raw is 1/100 km/h; 1800 = 18 km/h = 5 m/s, well above walking pace. */
    private val riding = 1800

    @Test
    fun ridingFreshOnlyAfterASustainedSpellAboveWalkingPace() {
        // The real wiring the radar-drop cue depends on: decoded frame -> speed
        // field -> gate. A single above-pace frame is not a ride...
        feed(LiveDataSnapshot(speedRaw = riding), atMs = 0L)
        assertFalse(ridingAt(0L))
        // ...a sustained spell is.
        feed(LiveDataSnapshot(speedRaw = riding), atMs = RidingSpeedGate.SUSTAIN_MS)
        assertTrue(ridingAt(RidingSpeedGate.SUSTAIN_MS))
    }

    @Test
    fun anAwakeButUnriddenBikeIsNeverRidingFresh() {
        // The garage/office case end to end: the bike streams snapshots (it is
        // switched on) but never moves, so the drop cue's confirmation stays shut.
        feed(LiveDataSnapshot(speedRaw = 0), atMs = 0L)
        feed(LiveDataSnapshot(speedRaw = 0), atMs = 60_000L)
        feed(LiveDataSnapshot(speedRaw = 300), atMs = 120_000L) // 3 km/h - wheeled
        assertFalse(ridingAt(120_000L))
    }

    @Test
    fun theRideIsDatedFromTheFrameThatConfirmedIt() {
        feed(LiveDataSnapshot(speedRaw = riding), atMs = 2_000L)
        assertNull(coord.ridingSinceMs(2_000L))
        feed(LiveDataSnapshot(speedRaw = riding), atMs = 12_000L)
        feed(LiveDataSnapshot(speedRaw = riding), atMs = 30_000L)
        assertEquals(12_000L, coord.ridingSinceMs(30_000L))
    }

    @Test
    fun ridingConfirmationSurvivesAStopThenExpires() {
        feed(LiveDataSnapshot(speedRaw = riding), atMs = 0L)
        feed(LiveDataSnapshot(speedRaw = riding), atMs = RidingSpeedGate.SUSTAIN_MS)
        val stopped = RidingSpeedGate.SUSTAIN_MS
        // A long light must not un-confirm the ride (a radar dying at a red light
        // still has to cue)...
        assertTrue(ridingAt(stopped + RidingSpeedGate.FRESH_MS - 1))
        // ...but a bike left standing does stop counting as ridden.
        assertFalse(ridingAt(stopped + RidingSpeedGate.FRESH_MS))
    }
}
