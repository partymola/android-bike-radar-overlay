// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.AudioManager
import android.view.View
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RadarLinkVisualDecider.LinkVisual
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The slow drift of what the overlay keeps in one place for a whole ride
 * ([StripDrift]): its amount, what moves and what does not, and that the ride's
 * strip and the dead-radar banner both follow the clock with the rider's
 * setting on. 3 px to the dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w395dp-h997dp-xxhdpi")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StripDriftTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ReconnectBanner.clear()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ReconnectBanner.clear()
    }

    private fun RadarOverlayView.sized() = apply {
        measure(
            View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY),
        )
        layout(0, 0, W, H)
    }

    /** The drawing's pixels, row after row. */
    private fun RadarOverlayView.pixels(): IntArray {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp))
        return IntArray(W * H).also { bmp.getPixels(it, 0, W, 0, 0, W, H) }
    }

    /** The first column of [row] painted other than its side. */
    private fun RadarOverlayView.firstMarkOnRow(row: Int): Int {
        val p = pixels()
        return (0 until W).first { p[row * W + it] != p[row * W] }
    }

    /** Where a drawing puts its marks, in px. */
    private class Recorder(bmp: Bitmap) : Canvas(bmp) {
        val rects = mutableListOf<RectF>()
        val circles = mutableListOf<Pair<Float, Float>>()
        val upright = mutableListOf<Float>()

        /** Each level line: its two ends, then its height. */
        val level = mutableListOf<Triple<Float, Float, Float>>()
        val texts = mutableListOf<Triple<String, Float, Float>>()

        /** The rider marker, the only path drawn. */
        val marker = RectF()

        override fun drawPath(path: Path, paint: Paint) {
            path.computeBounds(marker, true)
        }
        override fun drawRoundRect(rect: RectF, rx: Float, ry: Float, paint: Paint) {
            rects += RectF(rect)
        }
        override fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
            circles += cx to cy
        }
        override fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
            if (startY == stopY) level += Triple(startX, stopX, startY) else upright += startX
        }
        override fun drawText(text: String, x: Float, y: Float, paint: Paint) {
            texts += Triple(text, x, y)
        }
    }

    private fun RadarOverlayView.drawn() = Recorder(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)).also { draw(it) }

    @Test
    fun theDriftTakesAStepEveryFiveMinutesOutAndBackBothWaysAndShrinksTheMarkerByAFifth() {
        fun check(at: String, ms: Long, side: Float, down: Float, scale: Float) {
            val d = StripDrift.at(ms, enabled = true)
            assertEquals("$at: sideways", side, d.side, 0.001f)
            assertEquals("$at: down", down, d.down, 0.001f)
            assertEquals("$at: the marker's size", scale, d.markerScale, 0.001f)
        }
        val step = 300_000L
        check("start", 0L, 0f, 0f, 1f)
        check("just short of a step", step - 1, 0f, 0f, 1f)
        check("step 1", step, 0.167f, 0.143f, 0.96f)
        check("step 5", 5 * step, 0.833f, 0.714f, 0.8f)
        check("step 6", 6 * step, 1f, 0.857f, 0.84f)
        check("step 7", 7 * step, 0.833f, 1f, 0.88f)
        check("step 10", 10 * step, 0.333f, 0.571f, 1f)
        check("step 15", 15 * step, -0.5f, -0.143f, 0.8f)
        check("step 18", 18 * step, -1f, -0.571f, 0.92f)
        check("step 21", 21 * step, -0.5f, -1f, 0.96f)
        check("step 24", 24 * step, 0f, -0.571f, 0.84f)
        // 90 days and 25 minutes up.
        check("a phone up for months", 25_925 * step, 0.833f, -0.429f, 0.8f)
    }

    @Test
    fun theMarkerMovesBothWaysAndShrinksAboutItsMiddleOnAClearRoadAndWithACarBehind() {
        val car = Vehicle(id = 1, distanceM = 12, speedMs = -5f)
        for (vehicles in listOf(emptyList(), listOf(car))) {
            val view = RadarOverlayView(context).sized().apply { setState(RadarState(source = DataSource.V2, vehicles = vehicles)) }
            val where = "${vehicles.size} cars"
            assertEquals(where, RectF(165f, 60f, 225f, 132f), view.drawn().marker)
            view.setDrift(StripDrift(1f, 1f, 1f))
            assertEquals("$where: right and down", RectF(183f, 72f, 243f, 144f), view.drawn().marker)
            view.setDrift(StripDrift(-1f, -1f, 1f))
            assertEquals("$where: left and up", RectF(147f, 48f, 207f, 120f), view.drawn().marker)
            view.setDrift(StripDrift(0f, 0f, 0.5f))
            assertEquals("$where: half size", RectF(180f, 78f, 210f, 114f), view.drawn().marker)
        }
    }

    @Test
    fun withoutLateralDataTheMarkerGoesHalfAsFarSideways() {
        val view = RadarOverlayView(context).sized().apply { setState(RadarState(source = DataSource.V1)) }
        for ((side, centre) in listOf(1f to 204f, -1f to 186f)) {
            view.setDrift(StripDrift(side, 0f, 1f))
            assertEquals(centre, view.drawn().marker.centerX(), 0.01f)
        }
    }

    @Test
    fun theCameraIconGoesUpItsOwnHeightOntoClearSpaceAndBack() {
        val view = RadarOverlayView(context).sized().apply {
            setState(RadarState(source = DataSource.V2))
            setDashcamStatus(DashcamStatus.Missing, "dc1")
        }

        // The icon's two places, 84 px square, 12 px in from the left.
        fun place(top: Int) = view.pixels().let { p -> (top until top + 84).flatMap { y -> (12 until 96).map { x -> p[y * W + x] } } }
        val icon = place(1077)
        val clear = place(993)
        assertTrue("the icon is in the left corner", icon.distinct().size > 1)
        assertEquals("nothing above the icon", 1, clear.distinct().size)
        view.setDrift(StripDrift(-0.1f, 1f, 1f))
        assertEquals("up", icon, place(993))
        assertEquals("clear where it was", clear, place(1077))
        view.setDrift(StripDrift(1f, -1f, 1f))
        assertEquals("back down", icon, place(1077))
    }

    @Test
    fun theDashcamsLowBatteryIsOnTheLeftAndTheRadarsOnTheRightAndBothGoIn() {
        val low = listOf(emptySet(), setOf("dc1"), setOf("tail_unit_8"), setOf("dc1", "tail_unit_8"))
        for (dashcam in listOf(DashcamStatus.Ok, DashcamStatus.Missing)) {
            for (slugs in low) {
                // The camera icon stands in for the dashcam's own mark.
                val d = "dc1" in slugs && dashcam == DashcamStatus.Ok
                val r = "tail_unit_8" in slugs
                val view = RadarOverlayView(context).sized().apply {
                    setState(RadarState(source = DataSource.V2))
                    setDashcamStatus(dashcam, "dc1")
                }
                for ((drift, dAt, rAt) in listOf(
                    Triple(StripDrift.NONE, 33f to 1152f, 357f to 1152f),
                    Triple(StripDrift(1f, 1f, 1f), 33f to 1152f, 357f to 1152f),
                    Triple(StripDrift(-1f, 1f, 1f), 69f to 1152f, 321f to 1152f),
                )) {
                    val where = "$dashcam, low $slugs, $drift"
                    view.setDrift(drift)
                    view.setBatteryLow(slugs, showLabels = false)
                    assertEquals("$where: dots", listOfNotNull(dAt.takeIf { d }, rAt.takeIf { r }), view.drawn().circles)
                    view.setBatteryLow(slugs, showLabels = true)
                    val texts = view.drawn().texts
                    assertEquals("$where: letters", listOfNotNull(("D" to dAt.first).takeIf { d }, ("R" to rAt.first).takeIf { r }), texts.map { it.first to it.second })
                    // A letter's foot is half its height, about 5 dp, under its middle.
                    texts.forEach { (letter, _, foot) ->
                        val middle = if (letter == "D") dAt.second else rAt.second
                        assertEquals("$where: $letter", middle + 15f, foot, 3f)
                    }
                }
            }
        }
    }

    @Test
    fun behindTheMarkerOnlyTheAlertLineAndItsLabelMove() {
        val view = RadarOverlayView(context).sized().apply {
            setVisualMaxM(50)
            setAlertMaxM(20)
            setState(RadarState(source = DataSource.V2, vehicles = listOf(Vehicle(id = 1, distanceM = 12, speedMs = -5f, lateralPos = 0.3f))))
        }
        val still = view.drawn()
        assertEquals("the track line and the vehicle's tail", 2, still.upright.size)
        // 20 m of 50 is at 536.4. All the way down the dashes are half their
        // 11 dp repeat along, 16.5 px, and the label 6 dp in.
        for ((drift, line, labelX) in listOf(
            Triple(StripDrift.NONE, Triple(12f, 378f, 536.4f), 372f),
            Triple(StripDrift(1f, 1f, 0.8f), Triple(28.5f, 394.5f, 542.4f), 354f),
            Triple(StripDrift(-1f, -1f, 0.8f), Triple(-4.5f, 361.5f, 530.4f), 354f),
        )) {
            view.setDrift(drift)
            val drawn = view.drawn()
            assertEquals("$drift: the background and the vehicle's box", still.rects, drawn.rects)
            assertEquals("$drift: the track line and the vehicle's tail", still.upright, drawn.upright)
            val (left, right, y) = drawn.level.single()
            assertEquals("$drift: the 20 m line's left end", line.first, left, 0.01f)
            assertEquals("$drift: the 20 m line's right end", line.second, right, 0.01f)
            assertEquals("$drift: the 20 m line", line.third, y, 0.01f)
            val (_, x, foot) = drawn.texts.single()
            assertEquals("$drift: the label's right edge", labelX, x, 0.01f)
            // Below the line its foot is a digit's height further off.
            if (drift.side >= 0f) assertEquals("$drift: the label", -9f, foot - y, 0.01f) else assertTrue("$drift: the label's foot is ${foot - y} px below", foot - y in 25f..39f)
        }
    }

    @Test
    fun onlyANewDriftAsksForARedraw() {
        val view = RadarOverlayView(context).sized()
        shadowOf(view).clearWasInvalidated()
        view.setDrift(StripDrift(0f, 0f, 1f))
        assertFalse(shadowOf(view).wasInvalidated())
        view.setDrift(StripDrift(0f, 0f, 0.9f))
        assertTrue(shadowOf(view).wasInvalidated())
    }

    @Test
    fun theRidesStripFollowsTheClockWithNoFrameWhilePausedAndOnceTheBusIsCleared() = runTest {
        val host = Host()
        val prefs = Prefs(context).apply {
            pausedUntilEpochMs = Long.MAX_VALUE
            overlayDriftEnabled = true
        }
        val beeper = AlertBeeper(context.getSystemService(AudioManager::class.java), onCue = {})
        // Up 20 minutes as the radar connects.
        val clock = { 1_200_000L + testScheduler.currentTime }
        val stats = RideStatsAccumulator(clock, clock)
        val job = OverlayPipeline(
            prefs = prefs,
            ha = { HaClient("", "") },
            beeper = beeper,
            overlayHost = host,
            phoneBattery = object : PhoneBatterySource {
                override fun readSnapshot(): PhoneBatteryReading? = null
            },
            rideStats = { stats },
            overlayPrefsSnapshot = { prefs.snapshot() },
            ebike = EBikeSnapshotCoordinator(clock = clock, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
            currentRadarMac = { null },
            macToSlug = { emptyMap() },
            clog = {},
            clockMono = clock,
            ioDispatcher = Dispatchers.Unconfined,
        ).attach(this, "TestRadar")
        try {
            runCurrent()
            RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = 1L))
            runCurrent()
            val view = host.view!!.sized()
            assertEquals("4 dp right at 20 minutes", 207f, view.drawn().marker.centerX(), 0.01f)

            advanceTimeBy(300_000L)
            runCurrent()
            assertEquals("5 minutes later", 210f, view.drawn().marker.centerX(), 0.01f)

            RadarStateBus.clear()
            advanceTimeBy(300_000L)
            runCurrent()
            assertEquals("and with no radar state", 213f, view.drawn().marker.centerX(), 0.01f)

            // The switch acts within a tick, both ways.
            for ((on, centre) in listOf(false to 195f, true to 213f)) {
                prefs.overlayDriftEnabled = on
                advanceTimeBy(2_000L)
                runCurrent()
                assertEquals("switched to $on", centre, view.drawn().marker.centerX(), 0.01f)
            }
        } finally {
            job.cancel()
            job.join()
            beeper.release()
            prefs.pausedUntilEpochMs = 0L
        }
    }

    @Test
    fun theDeadRadarBannerMovesUpAndDownToo() {
        val view = RadarOverlayView(context).sized().apply { setReconnecting(LinkVisual.NO_RADAR) }
        fun top() = view.pixels().let { p -> (0 until H).first { p[it * W + W / 2] != 0 } }
        assertEquals(48, top())
        view.setDrift(StripDrift(0f, 1f, 1f))
        assertEquals(60, top())
        view.setDrift(StripDrift(0f, -1f, 1f))
        assertEquals(36, top())
    }

    @Test
    fun theMarksStayStillUntilTheRiderSwitchesItOn() {
        fun assertStored(on: Boolean) {
            assertEquals(on, Prefs(context).overlayDriftEnabled)
            assertEquals(on, Prefs(context).snapshot().overlayDriftEnabled)
            assertTrue(Prefs(context).dumpAll().contains("overlay_drift_enabled=$on"))
        }
        assertStored(false)
        Prefs(context).overlayDriftEnabled = true
        assertStored(true)
        // Under another name, a rider who switched it on would find it off.
        assertTrue(context.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).getBoolean("overlay_drift_enabled", false))
        val halfAnHour = 1_800_000L
        assertEquals(1f, StripDrift.at(halfAnHour, enabled = true).side, 0.001f)
        assertEquals(StripDrift(0f, 0f, 1f), StripDrift.at(halfAnHour, enabled = false))
    }

    @Test
    fun theDeadRadarBannerFollowsTheClockFromWhenItIsShown() {
        var now = 1_500_000L
        val host = Host()
        val banner = ReconnectBanner(host, radarStreaming = { false }, clog = {}, journal = {}, drift = { StripDrift.at(now, enabled = true) })
        banner.show(LinkVisual.NO_RADAR)
        // Its pill starts 24 px in; row 90 is clear of its rounded corners.
        val view = host.view!!.sized()
        assertEquals("5 dp at 25 minutes", 39, view.firstMarkOnRow(90))
        now = 1_800_000L
        banner.show(LinkVisual.NO_RADAR)
        assertEquals("5 minutes later", 42, view.firstMarkOnRow(90))
    }

    private inner class Host : OverlayHost {
        var view: RadarOverlayView? = null
        override fun createView() = RadarOverlayView(context).also { view = it }
        override fun canDrawOverlays() = true
        override fun setRangeOnly(rangeOnly: Boolean) {}
        override fun attach(view: RadarOverlayView): Throwable? = null
        override fun detach(view: RadarOverlayView) {}
        override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
        override fun onConfigurationChanged() {}
    }

    private companion object {
        /** A strip 130 by 395 dp, in px. */
        const val W = 390
        const val H = 1185
    }
}
