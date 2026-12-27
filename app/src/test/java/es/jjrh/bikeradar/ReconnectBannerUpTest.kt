// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RadarLinkVisualDecider.LinkVisual
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** [ReconnectBanner.up] is true exactly while the banner's window is up. */
@RunWith(RobolectricTestRunner::class)
class ReconnectBannerUpTest {

    private var allowed = true
    private var refusal: Throwable? = null

    private val host = object : OverlayHost {
        override fun createView() = RadarOverlayView(ApplicationProvider.getApplicationContext<Context>())
        override fun canDrawOverlays() = allowed
        override fun setRangeOnly(rangeOnly: Boolean) = Unit
        override fun attach(view: RadarOverlayView): Throwable? = refusal
        override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
        override fun detach(view: RadarOverlayView) = Unit
        override fun onConfigurationChanged() = Unit
    }

    private val banner = ReconnectBanner(host, radarStreaming = { false }, clog = {}, journal = {})

    @Before
    fun setUp() {
        ReconnectBanner.clear()
    }

    @Test
    fun itIsUpWhileTheBannerIsShown() {
        banner.show(LinkVisual.RECONNECTING_PLAIN)
        assertTrue(ReconnectBanner.up.value)
        banner.show(LinkVisual.LIVE)
        assertFalse(ReconnectBanner.up.value)
    }

    @Test
    fun stoppingTheServiceTakesItDown() {
        banner.show(LinkVisual.RECONNECTING_PLAIN)
        banner.remove()
        assertFalse(ReconnectBanner.up.value)
    }

    @Test
    fun aBannerThatCouldNotBeShownIsNotUp() {
        allowed = false
        banner.show(LinkVisual.RECONNECTING_PLAIN)
        assertFalse(ReconnectBanner.up.value)
    }

    @Test
    fun aBannerWhoseWindowWasRefusedIsNotUp() {
        refusal = IllegalStateException("window gone")
        banner.show(LinkVisual.RECONNECTING_PLAIN)
        assertFalse(ReconnectBanner.up.value)
    }
}
