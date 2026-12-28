// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.data.PrefsSnapshot

/** The rider's settings that decide how the strip is drawn. The drift
 *  ([StripDrift]) is not among them: it is the ride's and the banner's alone. */
internal data class OverlayLook(
    val visualMaxM: Int,
    val alertMaxM: Int,
    val heightPercent: Int,
    val fadeChoice: Boolean?,
    val adaptiveColours: Boolean,
    val predictedPaths: Boolean,
    val opacity: Float,
)

internal fun PrefsSnapshot.overlayLook() = OverlayLook(
    visualMaxM = visualMaxDistanceM,
    alertMaxM = alertMaxDistanceM,
    heightPercent = overlayHeightPercent,
    fadeChoice = overlayFadeDistant,
    adaptiveColours = adaptiveAlertsEnabled,
    predictedPaths = precogEnabled,
    opacity = overlayOpacity,
)

/** The one place a strip takes these settings: the ride's, the Debug overlay's
 *  and the Overlay page's example (`OverlayLookTest`). */
internal fun RadarOverlayView.applyLook(look: OverlayLook) {
    setVisualMaxM(look.visualMaxM)
    alpha = look.opacity
    setHeightPercent(look.heightPercent)
    setFadeChoice(look.fadeChoice)
    setAlertMaxM(look.alertMaxM)
    setAdaptiveAlerts(look.adaptiveColours)
    setPrecog(look.predictedPaths)
}
