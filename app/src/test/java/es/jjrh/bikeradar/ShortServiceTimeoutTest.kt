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

    private val services = listOf(DebugOverlayService::class.java, ReplayService::class.java, SyntheticScenarioService::class.java)

    @Test
    fun eachStopsAtTheTimeout() {
        ShadowSettings.setCanDrawOverlays(true)
        for (type in services) {
            val s = Robolectric.buildService(type).get()
            // The other two are not created: a created run stops itself on its
            // own schedule.
            if (s is DebugOverlayService) s.onCreate()
            try {
                assertFalse("${type.simpleName} running before the timeout", shadowOf(s).isStoppedBySelf)
                s.onTimeout(1)
                assertTrue(type.simpleName, shadowOf(s).isStoppedBySelf)
            } finally {
                if (s is DebugOverlayService) s.onDestroy()
            }
        }
    }

    @Test
    fun noneIsRestartedAfterItsProcessDies() {
        for (type in services) {
            val s = Robolectric.buildService(type).get()
            assertEquals(type.simpleName, Service.START_NOT_STICKY, s.onStartCommand(null, 0, 1))
        }
    }
}
