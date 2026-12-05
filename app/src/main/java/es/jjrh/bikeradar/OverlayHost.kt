// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Side-effect boundary for the [OverlayPipeline]'s window-manager interactions
 * and the system-overlay permission check, so the pipeline class itself is
 * JVM-constructible without an Android [android.content.Context]. Production
 * code wires [AndroidOverlayHost] in [BikeRadarService]; tests pass a
 * no-op stub.
 */
internal interface OverlayHost {
    /** Create the per-connection overlay [RadarOverlayView]. The pipeline
     *  re-creates the view on every [OverlayPipeline.attach] - this matches
     *  the original inline behaviour where view lifetime was bounded by the
     *  enclosing coroutine. */
    fun createView(): RadarOverlayView

    /** True if the user has granted SYSTEM_ALERT_WINDOW. Checked at the
     *  start of every frame because the OS can revoke it asynchronously. */
    fun canDrawOverlays(): Boolean

    /** Whether the radar on this link reports range only, which the strip's
     *  width depends on. Set before [attach], so the window is added at its
     *  width rather than added and then resized. A host may leave its window
     *  as it is when the window's geometry does not depend on the radar. */
    fun setRangeOnly(rangeOnly: Boolean)

    /** Add [view] to the window manager. Returns null on success, or the
     *  caught throwable when the window could not be added. The caller
     *  folds the throwable into the capture log so a missing overlay is
     *  diagnosable from a post-hoc log pull. */
    fun attach(view: RadarOverlayView): Throwable?

    /** Remove [view] from the window manager. Best-effort: catches removal
     *  exceptions (the view may have been detached by the OS already). */
    fun detach(view: RadarOverlayView)

    /** The width in dp and the window alpha the window was last laid out
     *  with, for the capture log; null before the first layout. */
    fun appliedWidthDpAndAlpha(): Pair<Int, Float>?

    /** Re-apply window-manager layout params for the currently-attached
     *  view after a configuration change, so the window keeps its dp width
     *  at a new density, its pixel width recomputed; the view's drawing
     *  keeps its old density. No-op if nothing is
     *  attached. The host owns the LayoutParams construction so the service
     *  doesn't need to. */
    fun onConfigurationChanged()
}

/**
 * Cached phone-battery snapshot sampled from the sticky
 * `ACTION_BATTERY_CHANGED` broadcast. Pulled out of the [OverlayPipeline]'s
 * frame loop so the class doesn't reach into Context for a registerReceiver
 * call. Production impl returns a fresh sample on each invocation; tests
 * return a fixed snapshot or null.
 */
internal interface PhoneBatterySource {
    fun readSnapshot(): PhoneBatteryReading?
}

internal data class PhoneBatteryReading(
    val level: Int,
    val scale: Int,
    val tempDc: Int,
    val plugged: Int,
)
