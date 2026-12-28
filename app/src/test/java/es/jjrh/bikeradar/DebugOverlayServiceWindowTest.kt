// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DebugOverlayServiceWindowTest {

    // Process-wide: a frame another test left there would set the strip's width.
    @Before
    fun clearTheBus() = RadarStateBus.clear()

    @Test
    fun theDebugOverlayUsesTheSharedWindowAndRemovesItOnStop() {
        ShadowSettings.setCanDrawOverlays(true)
        val controller = Robolectric.buildService(DebugOverlayService::class.java).create()
        val wm = controller.get().getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val shadow = Shadow.extract<ShadowWindowManagerImpl>(wm)
        val params = shadow.views.single().layoutParams as WindowManager.LayoutParams
        assertEquals(0x35, params.gravity)
        assertEquals(390, params.width)
        assertEquals(-1, params.height)
        assertEquals(2038, params.type)

        controller.destroy()
        assertTrue(shadow.views.isEmpty())
    }

    @Test
    fun aConfigurationChangeReLaysOutTheDebugOverlay() {
        ShadowSettings.setCanDrawOverlays(true)
        val controller = Robolectric.buildService(DebugOverlayService::class.java).create()
        val wm = controller.get().getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = Shadow.extract<ShadowWindowManagerImpl>(wm).views.single()
        val before = view.layoutParams

        controller.get().onConfigurationChanged(Configuration(controller.get().resources.configuration))

        assertNotSame(before, view.layoutParams)
        assertEquals(0x35, (view.layoutParams as WindowManager.LayoutParams).gravity)
        controller.destroy()
    }

    @Test
    fun aReplayShowsTheStripWhereTheRiderPutItAndFollowsAChange() {
        ShadowSettings.setCanDrawOverlays(true)
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.overlayOnLeft = true
        prefs.overlayNarrow = true
        // onCreate called directly: the controller idles the main looper, which
        // would let the settings collector move a window opened in the wrong place.
        val controller = Robolectric.buildService(DebugOverlayService::class.java)
        val service = controller.get()
        service.onCreate()
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = Shadow.extract<ShadowWindowManagerImpl>(wm).views.single()
        fun params() = view.layoutParams as WindowManager.LayoutParams
        assertEquals(0x33, params().gravity)
        assertEquals(240, params().width)

        prefs.overlayOnLeft = false
        val deadline = System.currentTimeMillis() + 5_000L
        while (params().gravity != 0x35 && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(0x35, params().gravity)
        assertEquals(240, params().width)
        service.onDestroy()
    }

    @Test
    fun aReplayOpensWithTheStoredLookAndFollowsAChange() {
        ShadowSettings.setCanDrawOverlays(true)
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.overlayHeightPercent = 80
        prefs.overlayFadeDistant = false
        prefs.overlayOpacity = 0.75f
        // onCreate called directly, so nothing the settings collector does has
        // run when the view is first read.
        val service = Robolectric.buildService(DebugOverlayService::class.java).get()
        service.onCreate()
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = Shadow.extract<ShadowWindowManagerImpl>(wm).views.single() as RadarOverlayView
        try {
            assertEquals(80, view.heightPercentSetting)
            assertEquals(false, view.fadeChoiceSetting)
            assertEquals(0.75f, view.alpha, 1e-4f)

            prefs.overlayHeightPercent = 72
            prefs.overlayFadeDistant = true
            prefs.overlayOpacity = 0.5f
            val deadline = System.currentTimeMillis() + 5_000L
            fun followed() = view.heightPercentSetting == 72 && view.fadeChoiceSetting == true && view.alpha == 0.5f
            while (!followed() && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(72, view.heightPercentSetting)
            assertEquals(true, view.fadeChoiceSetting)
            assertEquals(0.5f, view.alpha, 1e-4f)
        } finally {
            service.onDestroy()
        }
    }

    private val lookChanges = listOf<Pair<String, (Prefs) -> Unit>>(
        "visual distance" to { it.visualMaxDistanceM = 70 },
        "alert distance" to { it.alertMaxDistanceM = 35 },
        "adaptive colours" to { it.adaptiveAlertsEnabled = false },
        "predicted paths" to { it.precogEnabled = true },
    )

    private fun viewOf(service: DebugOverlayService) = Shadow.extract<ShadowWindowManagerImpl>(
        service.getSystemService(Context.WINDOW_SERVICE) as WindowManager,
    ).views.single() as RadarOverlayView

    @Test
    fun aReplayOpensWithTheOtherLookSettingsToo() {
        ShadowSettings.setCanDrawOverlays(true)
        val context = ApplicationProvider.getApplicationContext<Context>()

        // What the strip draws as it opens: onCreate called directly, so the
        // settings collector has not run.
        fun opened(change: (Prefs) -> Unit): android.graphics.Bitmap {
            context.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().commit()
            change(Prefs(context))
            val service = Robolectric.buildService(DebugOverlayService::class.java).get()
            service.onCreate()
            try {
                return viewOf(service).apply { setState(lookTraffic) }.drawnStrip()
            } finally {
                service.onDestroy()
            }
        }
        val unchanged = opened {}
        assertTrue("the same settings draw the same strip", unchanged.sameAs(opened {}))
        lookChanges.forEach { (name, change) ->
            assertFalse("$name did not reach the strip", unchanged.sameAs(opened(change)))
        }
    }

    @Test
    fun aReplayFollowsAChangeOfTheOtherLookSettings() {
        ShadowSettings.setCanDrawOverlays(true)
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        val service = Robolectric.buildService(DebugOverlayService::class.java).get()
        service.onCreate()
        try {
            RadarStateBus.publish(lookTraffic)
            shadowOf(Looper.getMainLooper()).idle()
            val view = viewOf(service)
            var before = view.drawnStrip()
            lookChanges.forEach { (name, change) ->
                change(prefs)
                val deadline = System.currentTimeMillis() + 5_000L
                while (view.drawnStrip().sameAs(before) && System.currentTimeMillis() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(10)
                }
                val after = view.drawnStrip()
                assertFalse("$name did not reach the strip", before.sameAs(after))
                before = after
            }
        } finally {
            service.onDestroy()
            RadarStateBus.clear()
        }
    }

    private val rangeOnlyFrame = RadarState(
        source = DataSource.V1,
        timestamp = 100L,
        vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f, lateralUnknown = true)),
    )

    private fun narrowReplay(): Pair<DebugOverlayService, () -> Int> {
        ShadowSettings.setCanDrawOverlays(true)
        Prefs(ApplicationProvider.getApplicationContext()).overlayNarrow = true
        val service = Robolectric.buildService(DebugOverlayService::class.java).get()
        service.onCreate()
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = Shadow.extract<ShadowWindowManagerImpl>(wm).views.single()
        return service to { (view.layoutParams as WindowManager.LayoutParams).width }
    }

    @Test
    fun aRangeOnlyReplayAlreadyRunningOpensTheNarrowestStrip() {
        RadarStateBus.publish(rangeOnlyFrame)
        val (service, width) = narrowReplay()
        try {
            assertEquals(144, width())
        } finally {
            service.onDestroy()
            RadarStateBus.clear()
        }
    }

    @Test
    fun aRangeOnlyReplayNarrowsTheStrip() {
        val (service, width) = narrowReplay()
        try {
            assertEquals(240, width())
            RadarStateBus.publish(rangeOnlyFrame)
            val deadline = System.currentTimeMillis() + 5_000L
            while (width() != 144 && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(144, width())
        } finally {
            service.onDestroy()
            RadarStateBus.clear()
        }
    }

    @Test
    fun aClearedBusKeepsTheWidthOfAReplayWithLateralData() {
        // A cleared bus carries no source; read as one, it would narrow the strip.
        RadarStateBus.publish(rangeOnlyFrame.copy(source = DataSource.V2, vehicles = emptyList()))
        val (service, width) = narrowReplay()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(240, width())
            RadarStateBus.clear()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(240, width())
        } finally {
            service.onDestroy()
            RadarStateBus.clear()
        }
    }
}
