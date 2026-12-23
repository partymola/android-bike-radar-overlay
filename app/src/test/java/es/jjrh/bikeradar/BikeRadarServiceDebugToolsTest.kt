// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSettings

/** The Debug screen's scenarios and cue preview leave the ride service's own records alone. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceDebugToolsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var service: BikeRadarService? = null

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        ShadowSettings.setCanDrawOverlays(true)
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        try {
            service?.destroyAndWait()
        } finally {
            HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
            BikeRadarService.radarLinkStateForUi = null
            RadarStateBus.clear()
        }
    }

    private fun startedService(): BikeRadarService = Robolectric.buildService(BikeRadarService::class.java).get().also {
        service = it
        it.onCreate()
    }

    /** Traffic on a range-only stream with the rider above walking pace: a
     *  frame that stamps every activity reading the radar-drop cue and the
     *  dead-radar banner read. */
    private val busyFrame = RadarState(
        source = DataSource.V1,
        vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = -5f)),
        bikeSpeedMs = 6f,
    )

    @Test
    fun aScenarioFrameLeavesTheRadarActivityReadingsAlone() {
        val s = startedService()
        s.observeRadarFrame(busyFrame.copy(scenarioTimeMs = 1_000L))
        assertNull("riding activity", s.lastRidingActivityMs)
        assertNull("track activity", s.lastTrackActivityMs)
        assertFalse("a track seen", s.sawTrack)
        // The control: the same frame from the radar stamps all three.
        s.observeRadarFrame(busyFrame)
        assertNotNull("riding activity", s.lastRidingActivityMs)
        assertNotNull("track activity", s.lastTrackActivityMs)
        assertTrue("a track seen", s.sawTrack)
    }

    @Test
    fun aPreviewCueIsNotCountedAsTheRidesFailedCue() {
        val s = startedService()
        s.onStartCommand(
            Intent(app, BikeRadarService::class.java)
                .setAction(BikeRadarService.ACTION_PREVIEW_CUE)
                .putExtra(BikeRadarService.EXTRA_CUE, BikeRadarService.CUE_BEEP_2),
            0,
            1,
        )
        // No AudioTrack plays under Robolectric, so every cue fails. The ride's
        // own cue queues behind the preview on the beeper's one thread and is
        // the only failure the ride may count; the settle gives a preview
        // counted ahead of it time to show as a second.
        s.alertBeeper!!.playClear()
        val deadline = System.currentTimeMillis() + 10_000L
        while (s.cueFailedThisRide == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(SETTLE_MS)
        assertEquals(1, s.cueFailedThisRide)
    }

    private companion object {
        const val SETTLE_MS = 500L
    }
}
