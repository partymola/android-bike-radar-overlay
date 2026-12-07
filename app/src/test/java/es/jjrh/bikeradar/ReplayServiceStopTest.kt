// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
 * A replay leaves none of its frames on the bus, stopped or finished. Only
 * one that ends on its own stops the Debug overlay: switching to the
 * synthetic scenario stops the replay after starting the overlay that
 * scenario plays in.
 */
@RunWith(RobolectricTestRunner::class)
class ReplayServiceStopTest {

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

    private fun runningReplay(): ReplayService {
        val s = Robolectric.buildService(ReplayService::class.java).create().get()
        awaitTrue("the replay publishes") { RadarStateBus.state.value.scenarioTimeMs != null }
        return s
    }

    private fun stoppedServices(): List<String> = generateSequence { shadowOf(app).nextStoppedService }.map { it.component!!.className }.toList()

    @Test
    fun aReplayStoppedEarlyClearsItsFrameAndLeavesTheDebugOverlayRunning() {
        val s = runningReplay()
        s.onDestroy()
        awaitTrue("the replay's frame is cleared") { RadarStateBus.state.value.scenarioTimeMs == null }
        assertEquals(emptyList<String>(), stoppedServices())
    }

    @Test
    fun aReplayThatEndsOnItsOwnClearsItsFrameAndStopsTheDebugOverlay() {
        val s = runningReplay()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        awaitTrue("the replay has ended") { shadowOf(s).isStoppedBySelf }
        assertNull(RadarStateBus.state.value.scenarioTimeMs)
        assertEquals(listOf(DebugOverlayService::class.java.name), stoppedServices())
        s.onDestroy()
    }
}
