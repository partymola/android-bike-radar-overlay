// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Service
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSettings

/**
 * Each short foreground service stops when Android reports its time is up;
 * one still running a few seconds later gets the app an ANR. The Debug
 * overlay stays up across a switch between scenarios, so it is the one
 * that can reach the limit. None is restarted after its process dies, since
 * none has a run to resume.
 */
@RunWith(RobolectricTestRunner::class)
class ShortServiceTimeoutTest {

    @After
    fun tearDown() = RadarStateBus.clear()

    @Test
    fun theDebugOverlayStopsAtTheTimeout() {
        ShadowSettings.setCanDrawOverlays(true)
        val s = Robolectric.buildService(DebugOverlayService::class.java).get()
        s.onCreate()
        try {
            assertFalse("running before the timeout", shadowOf(s).isStoppedBySelf)
            s.onTimeout(1)
            assertTrue(shadowOf(s).isStoppedBySelf)
        } finally {
            s.onDestroy()
        }
    }

    // Not created: a created run stops itself on its own schedule.
    @Test
    fun theReplayStopsAtTheTimeout() {
        val s = Robolectric.buildService(ReplayService::class.java).get()
        assertFalse("running before the timeout", shadowOf(s).isStoppedBySelf)
        s.onTimeout(1)
        assertTrue(shadowOf(s).isStoppedBySelf)
    }

    @Test
    fun theSyntheticScenarioStopsAtTheTimeout() {
        val s = Robolectric.buildService(SyntheticScenarioService::class.java).get()
        assertFalse("running before the timeout", shadowOf(s).isStoppedBySelf)
        s.onTimeout(1)
        assertTrue(shadowOf(s).isStoppedBySelf)
    }

    @Test
    fun theDebugOverlayIsNotRestartedAfterItsProcessDies() {
        val s = Robolectric.buildService(DebugOverlayService::class.java).get()
        assertEquals(Service.START_NOT_STICKY, s.onStartCommand(null, 0, 1))
    }

    @Test
    fun theReplayIsNotRestartedAfterItsProcessDies() {
        val s = Robolectric.buildService(ReplayService::class.java).get()
        assertEquals(Service.START_NOT_STICKY, s.onStartCommand(null, 0, 1))
    }

    @Test
    fun theSyntheticScenarioIsNotRestartedAfterItsProcessDies() {
        val s = Robolectric.buildService(SyntheticScenarioService::class.java).get()
        assertEquals(Service.START_NOT_STICKY, s.onStartCommand(null, 0, 1))
    }
}
