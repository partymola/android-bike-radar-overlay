// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.media.AudioManager
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

/**
 * The strip's window as the real pipeline adds it through the real host: its
 * width follows the radar on the link, and it is added at that width rather
 * than added and then resized.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "xxhdpi")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OverlayWindowWidthTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val wm = RecordingWindowManager()
    private lateinit var beeper: AlertBeeper

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ShadowSettings.setCanDrawOverlays(true)
        beeper = AlertBeeper(audioManager = context.getSystemService(AudioManager::class.java), onCue = {})
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        es.jjrh.bikeradar.ipc.RadarOverlayGate.reset()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        beeper.release()
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
    }

    private fun pipeline(host: OverlayHost): OverlayPipeline {
        val prefs = Prefs(context)
        return OverlayPipeline(
            prefs = prefs,
            ha = { HaClient("", "") },
            beeper = beeper,
            overlayHost = host,
            phoneBattery = object : PhoneBatterySource {
                override fun readSnapshot(): PhoneBatteryReading? = null
            },
            rideStats = { RideStatsAccumulator() },
            overlayPrefsSnapshot = { prefs.snapshot() },
            ebike = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
            currentRadarMac = { null },
            macToSlug = { emptyMap() },
            clog = {},
            clockMono = { 0L },
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun frame(source: DataSource, ts: Long) = RadarState(
        source = source,
        timestamp = ts,
        vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f, lateralUnknown = source == DataSource.V1)),
        bikeSpeedMs = if (source == DataSource.V2) 5f else null,
    )

    private fun calls() = wm.calls.map { "${it.first} ${it.second}" }

    @Test
    fun aRangeOnlyRadarAddsTheNarrowStripOnceAtItsWidth() = runTest {
        val host = AndroidOverlayHost(context, OverlayGeometry.stripLayout(onLeft = false, narrow = true), wm)
        val job = pipeline(host).attach(this, "TestRadar")
        runCurrent()
        (1..5).forEach {
            RadarStateBus.publish(frame(DataSource.V1, it * 100L))
            runCurrent()
        }
        // What the service's settings collector does on any settings write.
        host.setLayout(OverlayGeometry.stripLayout(onLeft = false, narrow = true))
        assertEquals(listOf("add 144"), calls())
        job.cancel()
        job.join()
    }

    @Test
    fun aRadarWithLateralDataAfterARangeOnlyOneGetsTheNarrowWidthBack() = runTest {
        val host = AndroidOverlayHost(context, OverlayGeometry.stripLayout(onLeft = false, narrow = true), wm)
        val pipeline = pipeline(host)
        for ((source, ts) in listOf(DataSource.V1 to 100L, DataSource.V2 to 200L)) {
            val job = pipeline.attach(this, "TestRadar")
            runCurrent()
            RadarStateBus.publish(frame(source, ts))
            runCurrent()
            job.cancel()
            job.join()
            RadarStateBus.clear()
        }
        assertEquals(listOf("add 144", "remove 0", "add 240", "remove 0"), calls())
    }

    @Test
    fun withNarrowOffARangeOnlyRadarKeepsTheFullWidth() = runTest {
        val host = AndroidOverlayHost(context, OverlayGeometry.stripLayout(onLeft = false, narrow = false), wm)
        val job = pipeline(host).attach(this, "TestRadar")
        runCurrent()
        RadarStateBus.publish(frame(DataSource.V1, 100L))
        runCurrent()
        assertEquals(listOf("add 390"), calls())
        job.cancel()
        job.join()
    }

    private class RecordingWindowManager : WindowManager {
        val calls = mutableListOf<Pair<String, Int>>()

        override fun addView(view: View, params: ViewGroup.LayoutParams) {
            calls += "add" to params.width
        }

        override fun updateViewLayout(view: View, params: ViewGroup.LayoutParams) {
            calls += "update" to params.width
        }

        override fun removeView(view: View) {
            calls += "remove" to 0
        }

        override fun removeViewImmediate(view: View) = removeView(view)

        @Deprecated("Unused by the host")
        override fun getDefaultDisplay(): Display = throw UnsupportedOperationException()
    }
}
