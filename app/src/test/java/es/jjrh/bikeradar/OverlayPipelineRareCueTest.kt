// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The ride's record of urgent warnings and radar reconnects, as the live
 * pipeline feeds it. The replay gates build a bare decider and cannot see
 * this hook, so what keeps it off the warning's way is pinned here: it runs
 * after the cue is handed to the player, and nothing it throws reaches the
 * collect loop.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OverlayPipelineRareCueTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs
    private lateinit var beeper: AlertBeeper

    /** What the beeper played, each led by the virtual time, plus the
     *  ride's warning runs as the cue was played. */
    private val cues = mutableListOf<String>()
    private var stats: RideStatsAccumulator? = null

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        prefs = Prefs(context)
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ClosePassStateBus.reset()
        es.jjrh.bikeradar.ipc.RadarOverlayGate.reset()
    }

    @After
    fun tearDown() {
        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
        Dispatchers.resetMain()
        if (::beeper.isInitialized) beeper.release()
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ClosePassStateBus.reset()
    }

    private fun TestScope.recordingBeeper() {
        beeper = AlertBeeper(
            audioManager = context.getSystemService(AudioManager::class.java),
            executor = java.util.concurrent.Executor { it.run() },
            playTrackOverride = { true },
            onCue = { cues += "${testScheduler.currentTime} $it runs=${stats?.snapshot()?.urgentWarningRuns}" },
        )
    }

    private fun TestScope.virtualMono(): () -> Long = { 1_000L + testScheduler.currentTime }

    private fun TestScope.pipeline(
        ebike: EBikeSnapshotCoordinator = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
        rideStats: () -> RideStatsAccumulator,
    ): OverlayPipeline {
        recordingBeeper()
        return OverlayPipeline(
            prefs = prefs,
            ha = { HaClient("", "") },
            beeper = beeper,
            overlayHost = object : OverlayHost {
                override fun createView(): RadarOverlayView = RadarOverlayView(context)
                override fun canDrawOverlays(): Boolean = true
                override fun setRangeOnly(rangeOnly: Boolean) {}
                override fun attach(view: RadarOverlayView): Throwable? = null
                override fun detach(view: RadarOverlayView) {}
                override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
                override fun onConfigurationChanged() {}
            },
            phoneBattery = object : PhoneBatterySource {
                override fun readSnapshot(): PhoneBatteryReading? = null
            },
            rideStats = rideStats,
            overlayPrefsSnapshot = { prefs.snapshot() },
            ebike = ebike,
            currentRadarMac = { null },
            macToSlug = { emptyMap() },
            clog = {},
            clockMono = virtualMono(),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun TestScope.advanceTo(t: Long) {
        advanceTimeBy(t - testScheduler.currentTime)
        runCurrent()
    }

    private fun TestScope.frameAt(t: Long, vehicles: List<Vehicle>, bikeSpeedMs: Float = 0f, scenario: Boolean = false) {
        advanceTo(t)
        RadarStateBus.publish(
            RadarState(
                source = DataSource.V2,
                timestamp = 1_000L + t,
                vehicles = vehicles,
                bikeSpeedMs = bikeSpeedMs,
                scenarioTimeMs = if (scenario) t else null,
            ),
        )
        runCurrent()
    }

    private val slowNear = Vehicle(id = 3, distanceM = 8, speedMs = -1f, rangeXm = 1f)
    private val fastFar = Vehicle(id = 9, distanceM = 15, speedMs = -8f, rangeXm = -1f)

    /** A stopped rider: the urgent sounds at 2.6 s, and again at 6.5 s. */
    private fun TestScope.stoppedUrgents(scenario: Boolean = false) {
        frameAt(0L, emptyList(), scenario = scenario)
        frameAt(2_500L, listOf(slowNear, fastFar), scenario = scenario)
        frameAt(2_600L, listOf(slowNear, fastFar), scenario = scenario)
        frameAt(6_500L, listOf(slowNear, fastFar), scenario = scenario)
    }

    private val wallBase = 1_790_000_000_000L

    private fun TestScope.heldStats(wall: () -> Long = { wallBase + testScheduler.currentTime }) = RideStatsAccumulator(nowMsProvider = wall, monoMsProvider = virtualMono()).also { stats = it }

    @Test
    fun anUrgentIsRecordedWithTheReadingsItFiredOn() = runTest {
        val s = heldStats()
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        stoppedUrgents()
        job.cancel()
        job.join()
        assertEquals(
            listOf(
                UrgentWarningEntry(
                    atMs = wallBase + 2_600L,
                    slowPath = false,
                    distanceBehindM = 15,
                    closingKmh = 29,
                    riderKmh = 0,
                    onCall = false,
                    times = 2,
                ),
            ),
            s.snapshot().urgentWarnings,
        )
    }

    @Test
    fun theUrgentIsHandedToThePlayerBeforeItIsRecorded() = runTest {
        val s = heldStats()
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        stoppedUrgents()
        job.cancel()
        job.join()
        assertEquals(listOf("2600 urgent runs=0", "6500 urgent runs=1"), cues)
    }

    @Test
    fun aRecorderThatThrowsLetsThisAndTheNextWarningPlay() = runTest {
        // The wall clock is read on a ride's first frame and by the recorder,
        // so arming it after the first frame makes only the recorder throw.
        var armed = false
        val s = heldStats(wall = { if (armed) throw IllegalStateException("disk gone") else wallBase })
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        frameAt(0L, emptyList())
        armed = true
        frameAt(2_500L, listOf(slowNear, fastFar))
        frameAt(2_600L, listOf(slowNear, fastFar))
        frameAt(6_500L, listOf(slowNear, fastFar))
        assertEquals(listOf("2600 urgent runs=0", "6500 urgent runs=0"), cues)
        assertTrue("the collect loop must survive", job.isActive)
        job.cancel()
        job.join()
    }

    @Test
    fun aCancellationFromTheRecorderIsNotSwallowed() = runTest {
        var armed = false
        val s = heldStats(wall = { if (armed) throw CancellationException("scope ending") else wallBase })
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        frameAt(0L, emptyList())
        armed = true
        frameAt(2_500L, listOf(slowNear, fastFar))
        frameAt(2_600L, listOf(slowNear, fastFar))
        assertFalse("a cancellation must end the loop", job.isActive)
        job.join()
    }

    @Test
    fun scenarioFramesRecordNothing() = runTest {
        // The frames anUrgentIsRecordedWithTheReadingsItFiredOn records, marked
        // as a replay or a synthetic scenario: the Debug overlay sounds those,
        // and the ride neither sounds nor records them.
        val s = heldStats()
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        stoppedUrgents(scenario = true)
        job.cancel()
        job.join()
        assertEquals(emptyList<String>(), cues)
        assertEquals(0, s.snapshot().urgentWarningRuns)
    }

    @Test
    fun anUrgentDuringACallIsRecordedAsSilent() = runTest {
        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_IN_CALL
        val s = heldStats()
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        stoppedUrgents()
        job.cancel()
        job.join()
        assertEquals(listOf(true), s.snapshot().urgentWarnings.map { it.onCall })
    }

    @Test
    fun aSlowPathUrgentKeepsTheRadarsRiderSpeed() = runTest {
        // No eBike: the speed the decider gated on is the radar's own, 3 m/s.
        val s = heldStats()
        val job = pipeline { s }.attach(this, "TestRadar")
        runCurrent()
        val closer = { d: Int -> Vehicle(id = 9, distanceM = d, speedMs = -12f, rangeXm = -1f) }
        frameAt(0L, listOf(closer(16)), bikeSpeedMs = 3f)
        frameAt(100L, listOf(closer(15)), bikeSpeedMs = 3f)
        frameAt(200L, listOf(closer(14)), bikeSpeedMs = 3f)
        job.cancel()
        job.join()
        val e = s.snapshot().urgentWarnings
        assertEquals("$cues", listOf(true), e.map { it.slowPath })
        assertEquals(listOf<Int?>(11), e.map { it.riderKmh })
    }

    @Test
    fun theSpeedKeptIsTheOneTheDeciderGatedOn() = runTest {
        // Flow streams 3 m/s while the radar reads 5 m/s: the eBike's speed
        // opens the slow path, and it is the one kept.
        val coord = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" })
        coord.onSnapshot(LiveDataSnapshot(speedRaw = 1080))
        val s = heldStats()
        val job = pipeline(ebike = coord) { s }.attach(this, "TestRadar")
        runCurrent()
        val closer = { d: Int -> Vehicle(id = 9, distanceM = d, speedMs = -12f, rangeXm = -1f) }
        frameAt(0L, listOf(closer(16)), bikeSpeedMs = 5f)
        frameAt(100L, listOf(closer(15)), bikeSpeedMs = 5f)
        frameAt(200L, listOf(closer(14)), bikeSpeedMs = 5f)
        job.cancel()
        job.join()
        assertEquals("$cues", listOf<Int?>(11), s.snapshot().urgentWarnings.map { it.riderKmh })
    }

    @Test
    fun aFrameThatSoundsAnUrgentReadsTheRideOnce() = runTest {
        // The tick can swap the ride's accumulator; one read per frame keeps a
        // frame and its warning in the same ride.
        var reads = 0
        val s = heldStats()
        val job = pipeline {
            reads++
            s
        }.attach(this, "TestRadar")
        runCurrent()
        frameAt(0L, emptyList())
        frameAt(2_500L, listOf(slowNear, fastFar))
        val before = reads
        frameAt(2_600L, listOf(slowNear, fastFar))
        job.cancel()
        job.join()
        assertEquals(listOf("2600 urgent runs=0"), cues)
        assertEquals(1, reads - before)
    }

    @Test
    fun eachAttachIsANewConnectionOfTheRide() = runTest {
        val s = heldStats()
        val p = pipeline { s }
        val first = p.attach(this, "TestRadar")
        runCurrent()
        frameAt(0L, emptyList(), bikeSpeedMs = 5f)
        first.cancel()
        first.join()
        // The link's teardown clears the bus.
        RadarStateBus.clear()
        val second = p.attach(this, "TestRadar")
        runCurrent()
        frameAt(16_000L, emptyList(), bikeSpeedMs = 5f)
        frameAt(16_100L, emptyList(), bikeSpeedMs = 5f)
        second.cancel()
        second.join()
        assertEquals(1, s.snapshot().radarDrops)
        assertEquals(16_000L, s.snapshot().longestRadarDropMs)
    }
}
