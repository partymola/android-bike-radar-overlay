// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DashcamProbeHarness.Companion.DROP_MS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A pause holds the dashcam probe's readings from Home Assistant, and nothing
 * else: the probe still reads, so the walk-away alarm still hears a camera
 * left on ([DashcamProbeHarness]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DashcamPausedTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() = clear()

    @After
    fun tearDown() = clear()

    private fun clear() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(DashcamProbeHarness.KNOWN_DEVICES, Context.MODE_PRIVATE).edit().clear().commit()
        BatteryStateBus.clearForTest()
    }

    @Test
    fun aPausedRidersCameraLeftOnStillSoundsAndSendsNothing() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L)
        h.prefs.pausedUntilEpochMs = System.currentTimeMillis() + 3_600_000L
        h.runUntil(DROP_MS + 120_000L)
        assertTrue(h.launches.isNotEmpty())
        assertEquals(1, h.posts)
        assertEquals(0, h.stops)
        assertEquals(emptyList<Int>(), h.published)
    }

    @Test
    fun theSameCameraUnpausedSendsItsReadings() = runTest {
        val h = DashcamProbeHarness(this, app, thresholdSec = 15, readMs = 14_999L)
        h.runUntil(DROP_MS + 120_000L)
        assertEquals(1, h.posts)
        assertTrue(h.published.isNotEmpty())
    }
}
