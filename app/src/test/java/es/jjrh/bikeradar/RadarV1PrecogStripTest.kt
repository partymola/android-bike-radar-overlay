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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/**
 * "Predict overtake paths" on a distance-only radar, which Settings →
 * Experimental says it has no effect on: the strip drawn from each state of
 * the recorded range-only stream is the same with it on and off.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RadarV1PrecogStripTest {

    private fun strip(state: RadarState, precog: Boolean): Bitmap {
        val view = RadarOverlayView(ApplicationProvider.getApplicationContext<Context>())
        view.measure(
            View.MeasureSpec.makeMeasureSpec(WIDTH_PX, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(HEIGHT_PX, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, WIDTH_PX, HEIGHT_PX)
        view.setPrecog(precog)
        view.setState(state)
        return Bitmap.createBitmap(WIDTH_PX, HEIGHT_PX, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }

    @Test
    fun theRecordedRangeOnlyStripIsTheSameWithPredictionOnAndOff() {
        var clock = 0L
        val decoder = RadarV1Decoder(nowMs = { clock })
        val differing = mutableListOf<Long>()
        var withTraffic = 0
        for ((ms, bytes) in RadarV1ReplayTest.loadV1Fixture()) {
            clock = ms
            val state = decoder.feed(bytes) ?: continue
            if (state.vehicles.isNotEmpty()) withTraffic++
            if (!strip(state, precog = false).sameAs(strip(state, precog = true))) differing += ms
        }
        assertTrue("states with a vehicle: $withTraffic", withTraffic > 100)
        assertEquals(emptyList<Long>(), differing)
    }

    /** The comparison can tell: a closing vehicle moves under prediction. */
    @Test
    fun aClosingVehicleIsDrawnElsewhereUnderPrediction() {
        val state = RadarState(
            vehicles = listOf(Vehicle(id = 1, distanceM = 30, speedMs = -10f)),
            source = DataSource.V2,
        )

        assertFalse(strip(state, precog = false).sameAs(strip(state, precog = true)))
    }

    /** On the stream with closing speed, 10 m at 10 m/s is predicted at 0 m and
     *  still drawn; 9 m is predicted past the rider and is not. */
    @Test
    fun aClosingVehiclePredictedAtZeroIsStillDrawn() {
        fun at(distanceM: Int) = strip(
            RadarState(vehicles = listOf(Vehicle(id = 1, distanceM = distanceM, speedMs = -10f)), source = DataSource.V2),
            precog = true,
        )

        assertFalse(at(10).sameAs(at(9)))
        // Against one beyond the strip, since two drawn this near can look alike.
        val nothingDrawn = at(200)
        assertTrue(at(9).sameAs(nothingDrawn))
        assertTrue(at(8).sameAs(nothingDrawn))
    }

    private companion object {
        const val WIDTH_PX = 130
        const val HEIGHT_PX = 400
    }
}
