// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager

internal enum class OverlayEdge { LEFT, RIGHT }

/** A window's geometry given whether the radar on the link reports range only. */
internal typealias OverlayLayout = (rangeOnly: Boolean) -> OverlayGeometry

/** Which screen edge the overlay window sits on, and how wide it is. */
internal data class OverlayGeometry(
    val edge: OverlayEdge,
    val widthDp: Int,
) {
    companion object {
        private const val WIDE_DP = 130
        private const val NARROW_DP = 80
        private const val RANGE_ONLY_NARROW_DP = 48

        /** The ride strip's window. A range-only radar draws every car on the centreline,
         *  so when the rider picks Narrow its strip is narrower still. */
        fun strip(onLeft: Boolean, narrow: Boolean, rangeOnly: Boolean): OverlayGeometry = OverlayGeometry(
            edge(onLeft),
            when {
                !narrow -> WIDE_DP
                rangeOnly -> RANGE_ONLY_NARROW_DP
                else -> NARROW_DP
            },
        )

        /** The strip for the rider's settings, its width settled by the radar's source. */
        fun stripLayout(onLeft: Boolean, narrow: Boolean): OverlayLayout = { rangeOnly -> strip(onLeft, narrow, rangeOnly) }

        /** The dead-radar banner's window: the strip's edge, never narrowed, as its copy wraps to 130 dp. */
        fun banner(onLeft: Boolean): OverlayGeometry = OverlayGeometry(edge(onLeft), WIDE_DP)

        private fun edge(onLeft: Boolean) = if (onLeft) OverlayEdge.LEFT else OverlayEdge.RIGHT
    }

    // Physical LEFT/RIGHT, never START/END: the setting names a physical edge.
    val gravity: Int
        get() = Gravity.TOP or when (edge) {
            OverlayEdge.LEFT -> Gravity.LEFT
            OverlayEdge.RIGHT -> Gravity.RIGHT
        }

    fun widthPx(density: Float): Int = (widthDp * density).toInt()

    fun layoutParams(density: Float, windowAlpha: Float): WindowManager.LayoutParams = WindowManager.LayoutParams(
        widthPx(density),
        // Not the display height: the view would be measured at it while the frame stops at the navigation bar,
        // drawing its bottom off-screen. AndroidOverlayHostTest pins the -1; only a device shows the clipping.
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).also {
        it.gravity = gravity
        it.x = 0
        it.y = 0
        // DEFAULT, not SHORT_EDGES: the strip is meant to sit off a camera cutout, not under it.
        it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        // Android 12 does not cap this itself: above the system's obscuring limit every tap through
        // the strip is dropped. AndroidOverlayHostTest pins the value; only a device shows the drop.
        it.alpha = windowAlpha
    }
}
