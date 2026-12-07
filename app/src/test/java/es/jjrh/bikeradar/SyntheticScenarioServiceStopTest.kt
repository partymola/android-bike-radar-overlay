// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Switching from the synthetic scenario to Replay stops the synthetic run
 * after starting the debug overlay the replay is drawn and sounded in, so
 * only a run that ends on its own may stop that overlay.
 */
@RunWith(RobolectricTestRunner::class)
class SyntheticScenarioServiceStopTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(what, condition())
    }

    private fun runningScenario(): SyntheticScenarioService {
        val s = Robolectric.buildService(SyntheticScenarioService::class.java).create().get()
        awaitTrue("the scenario publishes") { RadarStateBus.state.value.scenarioTimeMs != null }
        return s
    }

    private fun stoppedServices(): List<String> = generateSequence { shadowOf(app).nextStoppedService }.map { it.component!!.className }.toList()

    @Test
    fun aRunStoppedForAReplayLeavesTheDebugOverlayRunning() {
        val s = runningScenario()
        s.onDestroy()
        awaitTrue("the run has ended") { shadowOf(s).isStoppedBySelf }
        assertEquals(emptyList<String>(), stoppedServices())
    }

    @Test
    fun aRunThatEndsOnItsOwnStopsTheDebugOverlay() {
        val s = runningScenario()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        awaitTrue("the run has ended") { shadowOf(s).isStoppedBySelf }
        assertEquals(listOf(DebugOverlayService::class.java.name), stoppedServices())
        s.onDestroy()
    }
}
