// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.os.Looper
import android.view.WindowManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/**
 * The Debug overlay sounds a scenario's frames only. A radar linked while a
 * scenario runs publishes on the same bus; its frames are the ride's to
 * sound, and are drawn here but never decided on. Each new scenario starts
 * with a fresh decider.
 */
@RunWith(RobolectricTestRunner::class)
class DebugOverlayServiceScenarioCueTest {

    private class RecordingPlayer : CuePlayer {
        val cues = mutableListOf<String>()
        override fun play(beeps: Int) {
            cues += "beep $beeps"
        }
        override fun playClear() {
            cues += "clear"
        }
        override fun playUrgent() {
            cues += "urgent"
        }
        override fun playRadarDropped() {
            cues += "radar_drop"
        }
        override fun playRadarReconnected() {
            cues += "radar_reconnect"
        }
    }

    private val player = RecordingPlayer()
    private lateinit var service: DebugOverlayService
    private var frame = 0L

    @Before
    fun setUp() {
        RadarStateBus.clear()
        ShadowSettings.setCanDrawOverlays(true)
        service = Robolectric.buildService(DebugOverlayService::class.java).get()
        service.cuePlayerOverride = player
        service.onCreate()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        service.onDestroy()
        RadarStateBus.clear()
    }

    /** One car closing at 8 m/s, the same track id in every frame. */
    private fun publish(distanceM: Int, scenario: Boolean) {
        frame++
        RadarStateBus.publish(
            RadarState(
                source = DataSource.V2,
                timestamp = 1_790_000_000_000L + frame,
                vehicles = listOf(Vehicle(id = 7, distanceM = distanceM, speedMs = -8f, lateralPos = 0.25f, rangeXmRaw = 0.75f)),
                scenarioTimeMs = if (scenario) frame * 100L else null,
            ),
        )
        shadowOf(Looper.getMainLooper()).idle()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
    }

    private fun approach(scenario: Boolean) = listOf(20, 14, 3).forEach { publish(it, scenario) }

    @Test
    fun aScenarioIsSounded() {
        // The control for the tests below.
        approach(scenario = true)
        assertEquals(listOf("beep 1", "beep 3"), player.cues)
    }

    @Test
    fun aRadarFrameIsDrawnButNotSounded() {
        approach(scenario = false)
        assertEquals(emptyList<String>(), player.cues)
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = Shadow.extract<ShadowWindowManagerImpl>(wm).views.single() as RadarOverlayView
        assertEquals(3, view.shownState.vehicles.single().distanceM)
    }

    @Test
    fun aRadarFrameBetweenAScenariosFramesChangesNothing() {
        // The radar's car shares the scenario car's track id and sits where
        // the scenario's arrives next, so a decider fed both would sound the
        // radar's car and hold the scenario's beep back.
        publish(20, scenario = true)
        publish(3, scenario = false)
        publish(14, scenario = true)
        publish(3, scenario = true)
        assertEquals(listOf("beep 1", "beep 3"), player.cues)
    }

    @Test
    fun aNewScenarioIsSoundedAfresh() {
        approach(scenario = true)
        service.onStartCommand(null, 0, 2)
        approach(scenario = true)
        assertEquals(listOf("beep 1", "beep 3", "beep 1", "beep 3"), player.cues)
    }
}
