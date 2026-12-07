// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Debug screen's Replay and Synthetic scenarios publish on the bus the
 * radar link uses, marked with [RadarState.scenarioTimeMs], and the Debug
 * overlay sounds them. With a radar connected the pipeline draws them and
 * keeps them out of the ride: its cues and alert decisions, statistics,
 * close passes and Home Assistant.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OverlayPipelineScenarioFrameTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs
    private lateinit var beeper: AlertBeeper
    private var view: RadarOverlayView? = null
    private var attaches = 0

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        prefs = Prefs(context)
        prefs.closePassLoggingEnabled = true
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ClosePassStateBus.reset()
        es.jjrh.bikeradar.ipc.RadarOverlayGate.reset()
    }

    @After
    fun tearDown() {
        prefs.closePassLoggingEnabled = false
        Dispatchers.resetMain()
        if (::beeper.isInitialized) beeper.release()
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ClosePassStateBus.reset()
    }

    private class RecordingHaClient : HaClient("http://ha.test", "tok") {
        var discoveries = 0
        var events = 0

        override suspend fun publishClosePassDiscovery(slug: String, deviceName: String): Boolean {
            discoveries++
            return true
        }

        override suspend fun publishClosePassEvent(slug: String, eventJson: org.json.JSONObject): Boolean {
            events++
            return true
        }
    }

    private class Run(
        val stats: RideStatsAccumulator,
        val untouched: RideStatsAccumulator,
        val ha: RecordingHaClient,
        val cues: List<String>,
        val captureLines: List<String>,
    )

    private fun TestScope.virtualMono(): () -> Long = { 1_000L + testScheduler.currentTime }

    private fun TestScope.frameAt(t: Long, vehicles: List<Vehicle>, scenario: Boolean) {
        advanceTimeBy(t - testScheduler.currentTime)
        runCurrent()
        RadarStateBus.publish(
            RadarState(
                source = DataSource.V2,
                timestamp = 1_790_000_000_000L + t,
                vehicles = vehicles,
                bikeSpeedMs = 5f,
                scenarioTimeMs = if (scenario) t else null,
            ),
        )
        runCurrent()
    }

    /** A car closing at 8 m/s that draws level 0.75 m away: a close pass once
     *  its track ends. At the default 20 m alert distance it beeps once at
     *  14 m and three times at 3 m. */
    private fun overtaker(d: Int) = Vehicle(id = 7, distanceM = d, speedMs = -8f, lateralPos = 0.25f, rangeXmRaw = 0.75f)

    /** Attach a pipeline with Home Assistant configured and the radar's slug
     *  known, run [frames], and return what reached the ride. The beeper
     *  reports each cue to the ride's alert tally. */
    private suspend fun TestScope.drive(frames: TestScope.() -> Unit): Run {
        val wall = { 1_790_000_000_000L }
        val stats = RideStatsAccumulator(nowMsProvider = wall, monoMsProvider = virtualMono())
        val untouched = RideStatsAccumulator(nowMsProvider = wall, monoMsProvider = virtualMono())
        stats.markPublished()
        val cues = mutableListOf<String>()
        val captureLines = mutableListOf<String>()
        beeper = AlertBeeper(
            audioManager = context.getSystemService(AudioManager::class.java),
            executor = java.util.concurrent.Executor { it.run() },
            playTrackOverride = { true },
            onCue = {
                cues += "${testScheduler.currentTime} $it"
                stats.observeAlertCue(it)
            },
        )
        val ha = RecordingHaClient()
        val pipeline = OverlayPipeline(
            prefs = prefs,
            ha = { ha },
            beeper = beeper,
            overlayHost = object : OverlayHost {
                override fun createView(): RadarOverlayView = RadarOverlayView(context).also { view = it }
                override fun canDrawOverlays(): Boolean = true
                override fun setRangeOnly(rangeOnly: Boolean) {}
                override fun attach(view: RadarOverlayView): Throwable? = null.also { attaches++ }
                override fun detach(view: RadarOverlayView) {}
                override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
                override fun onConfigurationChanged() {}
            },
            phoneBattery = object : PhoneBatterySource {
                override fun readSnapshot(): PhoneBatteryReading? = null
            },
            rideStats = { stats },
            overlayPrefsSnapshot = { prefs.snapshot() },
            ebike = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { mapOf("AA:BB:CC:DD:EE:FF" to "testradar") },
            clog = { captureLines += it },
            clockMono = virtualMono(),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val job = pipeline.attach(this, "TestRadar")
        runCurrent()
        frames()
        job.cancel()
        job.join()
        return Run(stats, untouched, ha, cues, captureLines)
    }

    private fun TestScope.overtake(scenario: Boolean) {
        listOf(20, 14, 3, 2).forEachIndexed { i, d -> frameAt(i * 100L, listOf(overtaker(d)), scenario) }
        frameAt(400L, emptyList(), scenario)
    }

    /** The radar's car heard far back, [between], then its last approach and
     *  its pass. */
    private fun TestScope.liveCarAround(between: TestScope.() -> Unit) {
        frameAt(0L, listOf(overtaker(20)), scenario = false)
        frameAt(100L, listOf(overtaker(14)), scenario = false)
        between()
        frameAt(300L, listOf(overtaker(3)), scenario = false)
        frameAt(400L, listOf(overtaker(2)), scenario = false)
        frameAt(500L, emptyList(), scenario = false)
    }

    @Test
    fun aScenarioIsDrawnButSoundsNothingAndReachesNoRideRecordOrHomeAssistant() = runTest {
        val run = drive { overtake(scenario = true) }
        assertEquals("the overlay is up", 1, attaches)
        assertEquals("and draws the scenario", 400L, view?.shownState?.scenarioTimeMs)
        assertEquals("cues the ride's beeper played", emptyList<String>(), run.cues)
        assertEquals("alert decisions logged", emptyList<String>(), run.captureLines.filter { it.startsWith("# alert") })
        assertEquals("the close-pass counter", 0, ClosePassStateBus.sessionCount.value)
        assertEquals("close-pass events sent", 0, run.ha.events)
        assertEquals("close-pass discovery sent", 0, run.ha.discoveries)
        assertEquals("the ride's statistics", run.untouched.snapshot(), run.stats.snapshot())
        assertFalse("nothing for the ride summary to publish", run.stats.changedSinceLast())
    }

    @Test
    fun theSameFramesFromTheRadarAreTheRidesOwn() = runTest {
        // The control: without it the test above passes on frames that hold
        // no close pass and sound nothing.
        val run = drive { overtake(scenario = false) }
        assertEquals("the ride's beeper", listOf("100 beep count=1", "200 beep count=3"), run.cues)
        assertEquals("both in the ride's alert rate over its 2 m", 1_000f, run.stats.snapshot().alertsPerKm!!, 0.01f)
        assertEquals("the close-pass counter", 1, ClosePassStateBus.sessionCount.value)
        assertEquals("close-pass events sent", 1, run.ha.events)
        assertEquals("close-pass discovery sent", 1, run.ha.discoveries)
        assertEquals("the ride's close passes", 1, run.stats.snapshot().closePassCount)
        assertTrue("for the ride summary to publish", run.stats.changedSinceLast())
    }

    @Test
    fun aPassAScenarioArmsIsNotCountedWhenARadarFrameEndsIt() = runTest {
        // Live frames and a scenario's interleave on the bus, so a scenario
        // car the detector had armed would be logged by the radar frame that
        // ends its track.
        val run = drive {
            listOf(20, 14, 3, 2).forEachIndexed { i, d -> frameAt(i * 100L, listOf(overtaker(d)), scenario = true) }
            frameAt(400L, emptyList(), scenario = false)
        }
        assertEquals("the close-pass counter", 0, ClosePassStateBus.sessionCount.value)
        assertEquals("close-pass events sent", 0, run.ha.events)
        assertEquals("the ride's close passes", 0, run.stats.snapshot().closePassCount)
        assertNull("the ride's tightest clearance", run.stats.snapshot().minLateralClearanceM)
    }

    @Test
    fun aLiveCarWithNoScenarioBetweenSoundsAndPasses() = runTest {
        // The control for the next test, on the same frames at the same times.
        val run = drive { liveCarAround {} }
        assertEquals(listOf("100 beep count=1", "300 beep count=3"), run.cues)
        assertEquals("the ride's close passes", 1, run.stats.snapshot().closePassCount)
        assertEquals("close-pass events sent", 1, run.ha.events)
    }

    @Test
    fun aScenarioBetweenTheLiveCarsFramesChangesNothingForIt() = runTest {
        // The scenario's car shares the live car's track id and sits where the
        // live one arrives next, so a decider fed both would sound the
        // scenario's car at 150 ms and hold the live car's beep back.
        val run = drive {
            liveCarAround {
                listOf(150L, 200L, 250L).forEach { t -> frameAt(t, listOf(overtaker(3)), scenario = true) }
            }
        }
        assertEquals(listOf("100 beep count=1", "300 beep count=3"), run.cues)
        assertEquals("the ride's close passes", 1, run.stats.snapshot().closePassCount)
        assertEquals("close-pass events sent", 1, run.ha.events)
    }
}
