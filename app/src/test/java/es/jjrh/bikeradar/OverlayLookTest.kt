// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// A car closing at 11.5 m/s (41 km/h), drifting sideways, with the rider at
// 2.2 m/s: red on adaptive bands, amber on fixed ones, and elsewhere one
// second on.
internal val lookTraffic = RadarState(
    vehicles = listOf(Vehicle(id = 1, distanceM = 30, speedMs = -11.5f, lateralPos = 0.3f, speedXMs = -2)),
    source = DataSource.V2,
    bikeSpeedMs = 2.2f,
)

/** What the strip draws in a 260 x 1200 window. */
internal fun RadarOverlayView.drawnStrip(): Bitmap {
    measure(
        View.MeasureSpec.makeMeasureSpec(260, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
    )
    layout(0, 0, 260, 1200)
    return Bitmap.createBitmap(260, 1200, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) }
}

/** [applyLook] hands every setting to the strip. Most have no getter on the
 *  view, so each is read off what the view then draws. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w395dp-h800dp-xhdpi")
class OverlayLookTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private val base = OverlayLook(
        visualMaxM = 50,
        alertMaxM = 20,
        heightPercent = 100,
        fadeChoice = true,
        adaptiveColours = true,
        predictedPaths = false,
        opacity = 1f,
    )

    private fun view(look: OverlayLook) = RadarOverlayView(context).apply {
        applyLook(look)
        setState(lookTraffic)
    }

    private fun drawn(look: OverlayLook): Bitmap = view(look).drawnStrip()

    private fun assertDraws(changed: OverlayLook) = assertFalse(drawn(base).sameAs(drawn(changed)))

    @Test fun theVisualDistanceReachesTheStrip() = assertDraws(base.copy(visualMaxM = 70))

    @Test fun theAlertDistanceReachesTheStrip() = assertDraws(base.copy(alertMaxM = 35))

    @Test fun theHeightReachesTheStrip() = assertDraws(base.copy(heightPercent = 75))

    @Test fun theFadeChoiceReachesTheStrip() = assertDraws(base.copy(fadeChoice = false))

    @Test
    fun noFadeChoiceReachesTheStripAsNone() {
        // The strip then follows the radar's kind.
        val strip = view(base).apply { applyLook(base.copy(fadeChoice = null)) }
        assertNull(strip.fadeChoiceSetting)
    }

    @Test fun adaptiveColoursReachTheStrip() = assertDraws(base.copy(adaptiveColours = false))

    @Test fun predictedPathsReachTheStrip() = assertDraws(base.copy(predictedPaths = true))

    @Test
    fun theOpacityReachesTheStrip() {
        assertEquals(0.5f, view(base.copy(opacity = 0.5f)).alpha, 0.001f)
    }

    @Test
    fun theStoredSettingsAreTheLook() {
        context.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        val prefs = Prefs(context)
        assertNull("no fade choice stored", prefs.snapshot().overlayLook().fadeChoice)
        prefs.visualMaxDistanceM = 33
        prefs.alertMaxDistanceM = 27
        prefs.overlayHeightPercent = 85
        prefs.overlayFadeDistant = false
        prefs.adaptiveAlertsEnabled = false
        prefs.precogEnabled = true
        prefs.overlayOpacity = 0.5f

        assertEquals(
            OverlayLook(
                visualMaxM = 33,
                alertMaxM = 27,
                heightPercent = 85,
                fadeChoice = false,
                adaptiveColours = false,
                predictedPaths = true,
                opacity = 0.5f,
            ),
            prefs.snapshot().overlayLook(),
        )
    }
}
