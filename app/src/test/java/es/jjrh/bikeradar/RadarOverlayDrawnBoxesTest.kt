// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The boxes [RadarOverlayView] actually draws, measured off the canvas rather
 * than through the render math, across both strip orientations, every window
 * length and every range inside it, for each template the radar sends.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// 395 dp wide is the short side of a mounted phone, which a landscape strip
// runs along.
@Config(qualifiers = "w395dp-h997dp-xxhdpi")
class RadarOverlayDrawnBoxesTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    // One per view, reused for every draw: a fresh bitmap per draw, even
    // recycled, takes this class's test JVM past 13 GB.
    private class BoxRecorder(private val bmp: Bitmap) : Canvas(bmp) {
        val rects = mutableListOf<RectF>()
        private val row = IntArray(bmp.width)
        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
            rects += RectF(rect)
            super.drawRoundRect(rect, rx, ry, paint)
        }
        fun clear() {
            rects.clear()
            bmp.eraseColor(0)
        }

        /** Whether any pixel from row [y] to the bottom is not transparent. */
        fun paintsFromRow(y: Int): Boolean = (y until bmp.height).any { r ->
            bmp.getPixels(row, 0, bmp.width, 0, r, bmp.width, 1)
            row.any { it ushr 24 != 0 }
        }
    }

    private fun RadarOverlayView.recorder() = BoxRecorder(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))

    private data class Target(val name: String, val vehicle: (distanceM: Int, lateralPos: Float) -> Vehicle)

    private val targets = listOf(
        Target("unlocked car") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x) },
        Target("unlocked truck") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x, size = VehicleSize.TRUCK) },
        Target("4 x 1.75") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x, templateLengthM = 4f, templateWidthM = 1.75f) },
        Target("15 x 2.25") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x, size = VehicleSize.TRUCK, templateLengthM = 15f, templateWidthM = 2.25f) },
        Target("2 x 1") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x, templateLengthM = 2f, templateWidthM = 1f) },
        Target("truck class, car template") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x, size = VehicleSize.TRUCK, templateLengthM = 4f, templateWidthM = 1.75f) },
        Target("parked alongside") { d, x -> Vehicle(id = 1, distanceM = d, speedMs = 0f, lateralPos = x, isAlongsideStationary = true) },
    )

    private val garbageWidth = Target("width byte 0xFF") { d, x ->
        Vehicle(id = 1, distanceM = d, speedMs = -5f, lateralPos = x, templateLengthM = 4f, templateWidthM = 63.75f)
    }

    private fun overlay(portrait: Boolean, heightPx: Int? = null): RadarOverlayView {
        val metrics = context.resources.displayMetrics
        val widthPx = (130 * metrics.density).toInt()
        val heightPx = heightPx ?: if (portrait) metrics.heightPixels else metrics.widthPixels
        return RadarOverlayView(context).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, widthPx, heightPx)
        }
    }

    /** The boxes [view] draws for [vehicle] alone. The background and the
     *  danger border span the view, so they are left out. */
    private fun RadarOverlayView.boxesFor(vehicle: Vehicle, canvas: BoxRecorder): List<RectF> {
        setState(RadarState(vehicles = listOf(vehicle), source = DataSource.V2, bikeSpeedMs = 1f))
        canvas.clear()
        draw(canvas)
        return canvas.rects.filter { it.width() < width - 4 * resources.displayMetrics.density }
    }

    private fun boxesDrawn(portrait: Boolean, check: (Target, String, RectF, Float) -> Unit) {
        val view = overlay(portrait)
        val canvas = view.recorder()
        for (window in listOf(10, 15, 20, 30, 55, 80)) {
            view.setVisualMaxM(window)
            for (target in targets + garbageWidth) {
                for (distance in (0..window step 3) + window) {
                    for (lateral in listOf(0f, 1f)) {
                        val boxes = view.boxesFor(target.vehicle(distance, lateral), canvas)
                        val where = "${target.name} at $distance m of $window, lateral $lateral, ${if (portrait) "portrait" else "landscape"}"
                        assertTrue("$where: nothing drawn", boxes.isNotEmpty())
                        boxes.forEach { check(target, where, it, view.width.toFloat()) }
                    }
                }
            }
        }
    }

    private fun assertLongerThanWide(where: String, box: RectF) = assertTrue("$where: ${box.width()} wide, ${box.height()} long", box.width() <= box.height() + 0.01f)

    @Test
    fun onALandscapeStripNoBoxIsWiderThanItIsLong() = boxesDrawn(portrait = false) { _, where, box, _ -> assertLongerThanWide(where, box) }

    @Test
    fun onAPortraitStripNoBoxIsWiderThanItIsLong() = boxesDrawn(portrait = true) { _, where, box, _ -> assertLongerThanWide(where, box) }

    @Test
    fun noRealTemplateDrawsPastTheStrip() {
        // The rect only: the 2.5 dp stroke of a 15 x 2.25 m box at the edge
        // already clips by about 1 dp.
        for (portrait in listOf(false, true)) {
            boxesDrawn(portrait) { target, where, box, width ->
                if (target != garbageWidth) {
                    assertTrue("$where: ${box.left}..${box.right} of $width", box.left >= 0f && box.right <= width)
                }
            }
        }
    }

    // ── a shortened strip ────────────────────────────────────────────────
    //
    // The landscape strip is 1185 px tall (395 dp at xxhdpi), so at 80% it
    // ends on row 948 exactly. A fast closer raises the danger border and its
    // 40 dp tail, and the battery and camera warnings are drawn too. Only the
    // cut is checked here; where the warnings sit is the shortenedTo70Percent
    // golden's.

    private val fastCloser = { d: Int -> Vehicle(id = 1, distanceM = d, speedMs = -16f) }
    private val longTemplate = { d: Int -> Vehicle(id = 1, distanceM = d, speedMs = -5f, size = VehicleSize.TRUCK, templateLengthM = 15f, templateWidthM = 2.25f) }

    private fun RadarOverlayView.withWarnings() = apply {
        setDashcamStatus(DashcamStatus.Missing, "dc1")
        setBatteryLow(setOf("rearvue8"), showLabels = true)
    }

    private fun RadarOverlayView.render(vehicle: Vehicle, canvas: BoxRecorder) {
        setState(RadarState(vehicles = listOf(vehicle), source = DataSource.V2, bikeSpeedMs = 1f))
        canvas.clear()
        draw(canvas)
    }

    @Test
    fun atAShortenedHeightNothingIsDrawnBelowTheStrip() {
        val view = overlay(portrait = false).withWarnings().apply { setHeightPercent(80) }
        val canvas = view.recorder()
        for (window in listOf(20, 55, 80)) {
            view.setVisualMaxM(window)
            for (vehicle in listOf(fastCloser, longTemplate)) {
                for (distance in (0..window step 5) + window) {
                    view.render(vehicle(distance), canvas)
                    val where = "${vehicle(distance)} of $window m"
                    assertTrue("$where: nothing painted just above the cut", canvas.paintsFromRow(940))
                    assertTrue("$where: painted below row 948", !canvas.paintsFromRow(948))
                    canvas.rects.forEach { assertTrue("$where: rect to ${it.bottom}", it.bottom <= 948f) }
                }
            }
        }
    }

    @Test
    fun atFullHeightTheSameFramesReachTheBottom() {
        // The control: at full height the same frames paint below row 948, so
        // the cut above is the setting's doing.
        val view = overlay(portrait = false).withWarnings()
        val canvas = view.recorder()
        view.setVisualMaxM(55)
        view.render(fastCloser(55), canvas)
        assertTrue(canvas.paintsFromRow(948))
    }

    @Test
    fun aShortViewKeepsTheStripsMinimumHeight() {
        // 600 px is 200 dp; 70% of it is 420 px, under the 160 dp (480 px) floor.
        val view = overlay(portrait = false, heightPx = 600).withWarnings().apply { setHeightPercent(70) }
        val canvas = view.recorder()
        view.render(fastCloser(20), canvas)
        assertTrue("drawn down to the floor", canvas.paintsFromRow(470))
        assertTrue("and no further", !canvas.paintsFromRow(480))
    }

    @Test
    fun aCarOnALandscapeStripIsDrawnCarShaped() {
        // A width on the lateral scale would draw this car square: the length
        // cap alone cannot tell that from the right shape.
        val view = overlay(portrait = false).apply { setVisualMaxM(55) }
        val car = Vehicle(id = 1, distanceM = 30, speedMs = -5f, templateLengthM = 4f, templateWidthM = 1.75f)
        view.boxesFor(car, view.recorder()).forEach { box ->
            assertTrue("${box.width()} wide, ${box.height()} long", box.width() < 0.6f * box.height())
        }
    }
}
