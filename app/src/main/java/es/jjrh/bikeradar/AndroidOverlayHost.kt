// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.os.BatteryManager
import android.provider.Settings
import android.util.Log
import android.view.WindowManager

/**
 * Production [OverlayHost] backed by the Android [WindowManager]. Tracks the
 * attached view and lays it out from its [OverlayLayout] on attach, whenever
 * the layout or the radar's source changes the geometry, and after a
 * configuration change ([onConfigurationChanged]), which re-issues the window
 * parameters so the window keeps its dp width at a new density, its pixel
 * width recomputed. The view's drawing keeps the density it was built with.
 *
 * Main thread only.
 */
internal class AndroidOverlayHost(
    private val context: Context,
    private var layout: OverlayLayout,
    private val wm: WindowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager,
) : OverlayHost {

    /** A window whose geometry does not depend on the radar, such as the dead-radar banner. */
    constructor(
        context: Context,
        geometry: OverlayGeometry,
        wm: WindowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager,
    ) : this(context, { _ -> geometry }, wm)

    private var attachedView: RadarOverlayView? = null
    private var rangeOnly = false
    private var applied: Pair<Int, Float>? = null

    override fun createView(): RadarOverlayView = RadarOverlayView(context)

    override fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    override fun setRangeOnly(rangeOnly: Boolean) = relayoutIfMoved { this.rangeOnly = rangeOnly }

    override fun attach(view: RadarOverlayView): Throwable? = try {
        layOut { wm.addView(view, it) }
        attachedView = view
        null
    } catch (t: Throwable) {
        Log.w(TAG, "overlay addView failed: $t")
        t
    }

    override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = applied

    override fun detach(view: RadarOverlayView) {
        try {
            wm.removeView(view)
        } catch (t: Throwable) {
            Log.w(TAG, "removeView failed", t)
        } finally {
            // Only clear the tracked reference if it still pointed to this
            // view; a fast detach->attach cycle could otherwise null out the
            // newer attached view.
            if (attachedView === view) attachedView = null
        }
    }

    override fun onConfigurationChanged() = relayout()

    /** Re-lays out an attached view; a detached host applies it on the next attach. */
    fun setLayout(layout: OverlayLayout) = relayoutIfMoved { this.layout = layout }

    fun setGeometry(geometry: OverlayGeometry) = setLayout { _ -> geometry }

    // Compares geometries, not layouts: the service hands over a fresh layout
    // on every settings write, and only a different window should move it.
    private inline fun relayoutIfMoved(change: () -> Unit) {
        val before = geometry()
        change()
        if (geometry() != before) relayout()
    }

    private fun geometry() = layout(rangeOnly)

    private fun relayout() {
        val view = attachedView ?: return
        try {
            layOut { wm.updateViewLayout(view, it) }
        } catch (t: Throwable) {
            // Defensive: throws only if the view was removed outside this host;
            // a revoked overlay permission hides the window rather than removing it.
            Log.w(TAG, "updateViewLayout failed", t)
        }
    }

    /** Hands [apply] the window's parameters and, once it returns, records them. */
    private inline fun layOut(apply: (WindowManager.LayoutParams) -> Unit) {
        val geometry = geometry()
        val params = geometry.layoutParams(
            context.resources.displayMetrics.density,
            context.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch,
        )
        apply(params)
        applied = geometry.widthDp to params.alpha
    }

    private companion object {
        private const val TAG = "BikeRadar.OverlayHost"
    }
}

/**
 * Production [PhoneBatterySource] backed by the sticky
 * `ACTION_BATTERY_CHANGED` broadcast. Each call re-reads the broadcast (the
 * OS keeps the most-recent intent cached) so the snapshot is always fresh.
 * Returns null if the OS has no cached broadcast yet.
 */
internal class AndroidPhoneBatterySource(
    private val context: Context,
) : PhoneBatterySource {
    override fun readSnapshot(): PhoneBatteryReading? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        return PhoneBatteryReading(
            level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100),
            tempDc = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE),
            plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
        )
    }
}
