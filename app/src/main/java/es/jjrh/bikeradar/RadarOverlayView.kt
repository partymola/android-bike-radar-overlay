// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.RoundedCorner
import android.view.View
import android.view.WindowInsets
import kotlin.math.abs
import kotlin.math.roundToInt

class RadarOverlayView(context: Context) : View(context) {

    // Taken once per view: dp() runs ~20x per onDraw. A density change reaches
    // the window's width through the host, and this drawing only from the next
    // view built. Declared first so the paint initializers below, which call
    // dp() at construction, see it.
    private val density = resources.displayMetrics.density

    // The Canvas overlay is otherwise invisible to accessibility services.
    // We expose a spoken state summary via contentDescription, but only build
    // it when an a11y service is actually listening so non-TalkBack riders
    // (the overwhelming majority) pay nothing per frame. A full per-vehicle
    // accessibility node tree would be richer but is a separate feature.
    private val a11yManager =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager

    private var state: RadarState = RadarState()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dangerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        color = Color.rgb(220, 40, 40)
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(1.5f)
        style = Paint.Style.STROKE
    }
    private val riderFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(66, 133, 244)
    }
    private val riderStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(220, 20, 20, 20)
    }
    private val riderPath = android.graphics.Path()
    private val tmpRect = RectF()
    private val textBounds = android.graphics.Rect()
    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
    }
    private val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(3f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    /** Dark line round each box when the fade is off, so solid boxes of one
     *  colour bunched on the centre line stay apart. The rider marker's
     *  outline, as its own paint: [drawRider] rewrites that one's alpha. */
    private val boxOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = Color.argb(220, 20, 20, 20)
    }

    /** Hollow outline used for [Vehicle.isAlongsideStationary] targets
     *  (parked car next to a crawling rider). Thinner stroke + neutral
     *  grey is the pre-attentive cue for "noted, not a threat" - the
     *  rider's eye lands on filled coloured boxes for active threats
     *  instead. See [shouldEdgeDockStationary] for the trigger logic. */
    private val parkedOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        color = Color.argb(180, 200, 200, 200)
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.LEFT
        textSize = dp(12f)
        color = Color.argb(220, 220, 220, 220)
        typeface = android.graphics.Typeface.MONOSPACE
    }

    /** Dashed line showing where the user-configured alert max distance
     *  sits against the full visualisation window. A target whose range is
     *  inside alertMaxM can beep; one further out is drawn but silent. A
     *  sized box's front can cross the line before its range does.
     *  Dashed pattern signals "threshold, not boundary"; longer dashes +
     *  higher alpha than the original 1.5dp/150-alpha so it reads against
     *  a light app underneath at a glance. */
    private val alertLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        color = Color.argb(210, 230, 170, 40)
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
    }
    private val alertLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        textSize = dp(10f)
        color = Color.argb(230, 230, 170, 40)
        typeface = android.graphics.Typeface.MONOSPACE
    }

    private var visualMaxM: Int = DEFAULT_VISUAL_MAX_M
    private var alertMaxM: Int = 20
    private var adaptiveAlerts: Boolean = true
    private var precog: Boolean = false
    private var heightPercent: Int = 100
    private var fadeChoice: Boolean? = null
    private var drift = StripDrift.NONE
    private var cornerLeft: RoundedCorner? = null
    private var cornerRight: RoundedCorner? = null

    // Battery warning state: slugs currently below threshold
    private var batteryLowSlugs: Set<String> = emptySet()
    private var batteryShowLabels: Boolean = false
    private var dashcamStatus: DashcamStatus = DashcamStatus.Ok
    private var dashcamSlug: String? = null

    // Non-LIVE means the view draws ONLY the dead-radar banner (the rear-radar
    // link is down past the visual threshold, or a ride has no radar) and skips
    // the radar canvas. The variant picks the message. Set by the
    // service-owned reconnect overlay, never by the per-connection pipeline
    // (which is torn down during the drop). See RadarLinkVisualDecider.
    private var reconnectVisual = RadarLinkVisualDecider.LinkVisual.LIVE

    private val batteryDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_AMBER
    }
    private val batteryLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = dp(14f)
        color = COLOR_AMBER
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
    }

    // Read once: the view is built per radar connection, so a language change
    // shows from the next one.
    private val batteryLetterRadar: String = context.getString(R.string.overlay_battery_letter_radar)
    private val batteryLetterDashcam: String = context.getString(R.string.overlay_battery_letter_dashcam)
    private val cameraOffDrawable: android.graphics.drawable.Drawable? =
        androidx.core.content.res.ResourcesCompat.getDrawable(
            resources,
            R.drawable.ic_videocam_off,
            null,
        )

    private val reconnectBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(225, 20, 20, 20)
    }

    // TextPaint (not Paint) so the banner can wrap via StaticLayout - the
    // "Rear radar disconnected" / "...but bike unlocked" copy is too long for one
    // line of the banner's 130dp window. Alignment is the layout's
    // (ALIGN_CENTER), so the paint stays LEFT-aligned.
    private val reconnectTitlePaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(12f)
        color = COLOR_AMBER
        typeface = android.graphics.Typeface.create(
            android.graphics.Typeface.MONOSPACE,
            android.graphics.Typeface.BOLD,
        )
    }
    private val reconnectSubPaint = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(9.5f)
        color = Color.argb(210, 215, 215, 215)
        typeface = android.graphics.Typeface.MONOSPACE
    }

    fun setState(s: RadarState) {
        // Gate on the rendered content, not full equality: RadarState carries a
        // fresh timestamp every frame, so `s == state` almost never holds and the
        // overlay would redraw each frame even when the picture is unchanged.
        // See [overlayRenderEquivalent].
        if (overlayRenderEquivalent(s, state)) return
        state = s
        updateA11y()
        postInvalidate()
    }

    fun setVisualMaxM(m: Int) {
        if (m == visualMaxM) return
        visualMaxM = m.coerceIn(MIN_VISUAL_MAX_M, MAX_VISUAL_MAX_M)
        postInvalidate()
    }

    fun setAlertMaxM(m: Int) {
        if (m == alertMaxM) return
        alertMaxM = m
        postInvalidate()
    }

    fun setAdaptiveAlerts(enabled: Boolean) {
        if (enabled == adaptiveAlerts) return
        adaptiveAlerts = enabled
        postInvalidate()
    }

    fun setPrecog(enabled: Boolean) {
        if (enabled == precog) return
        precog = enabled
        postInvalidate()
    }

    /** Draw the strip into the top [percent] of the view and leave the rest
     *  clear ([drawnStripHeightPx]). */
    fun setHeightPercent(percent: Int) {
        if (percent == heightPercent) return
        heightPercent = percent
        postInvalidate()
    }

    @get:androidx.annotation.VisibleForTesting
    internal val heightPercentSetting: Int get() = heightPercent

    /** The rider's "Distant vehicles" choice, true for Faded, or null to
     *  follow the radar ([fadesWithDistance]). */
    fun setFadeChoice(choice: Boolean?) {
        if (choice == fadeChoice) return
        fadeChoice = choice
        postInvalidate()
    }

    @get:androidx.annotation.VisibleForTesting
    internal val fadeChoiceSetting: Boolean? get() = fadeChoice

    @get:androidx.annotation.VisibleForTesting
    internal val markedBatterySlugs: Set<String> get() = batteryLowSlugs

    @get:androidx.annotation.VisibleForTesting
    internal val shownState: RadarState get() = state

    @get:androidx.annotation.VisibleForTesting
    internal val shownDrift: StripDrift get() = drift

    /** Move the marks that keep one place for a whole ride: the rider marker,
     *  which also shrinks, and the dead-radar banner by a few dp, the alert line
     *  by 2 dp with its dashes and its label sliding along it. While
     *  [StripDrift.side] is negative that label is below its line where it fits,
     *  and the warnings at the foot are a place along ([drawWarnings]). Vehicles
     *  and the track line stay, so a car straight behind is on that line and the
     *  marker can be off it. Main thread only. */
    internal fun setDrift(d: StripDrift) {
        if (d == drift) return
        drift = d
        invalidate()
    }

    fun setBatteryLow(lowSlugs: Set<String>, showLabels: Boolean) {
        if (lowSlugs == batteryLowSlugs && showLabels == batteryShowLabels) return
        batteryLowSlugs = lowSlugs
        batteryShowLabels = showLabels
        updateA11y()
        postInvalidate()
    }

    fun setDashcamStatus(status: DashcamStatus, slug: String?) {
        if (status == dashcamStatus && slug == dashcamSlug) return
        dashcamStatus = status
        dashcamSlug = slug
        updateA11y()
        postInvalidate()
    }

    /** Set the dead-radar banner state. Non-LIVE makes [onDraw] render only the
     *  banner (PLAIN, UNLOCKED with "...but bike unlocked", or NO_RADAR).
     *  Driven by the service-owned reconnect overlay off [RadarLinkVisualDecider];
     *  the per-connection pipeline never sets it. */
    fun setReconnecting(visual: RadarLinkVisualDecider.LinkVisual) {
        if (visual == reconnectVisual) return
        reconnectVisual = visual
        contentDescription = when (visual) {
            RadarLinkVisualDecider.LinkVisual.LIVE -> null
            RadarLinkVisualDecider.LinkVisual.RECONNECTING_PLAIN ->
                context.getString(R.string.overlay_radar_disconnected)
            RadarLinkVisualDecider.LinkVisual.RECONNECTING_UNLOCKED ->
                context.getString(R.string.overlay_radar_disconnected) + ", " +
                    context.getString(R.string.overlay_radar_disconnected_unlocked)
            // Two sentences; the second line is a question and carries its own
            // mark (theNoRadarBannerIsSpokenAsAQuestion).
            RadarLinkVisualDecider.LinkVisual.NO_RADAR ->
                context.getString(R.string.overlay_radar_not_on) + ". " +
                    context.getString(R.string.overlay_radar_not_on_sub)
        }
        postInvalidate()
    }

    /** Spoken state summary for accessibility services - built only when one
     *  is listening (see [a11yManager]). The state logic is the pure,
     *  unit-tested [buildOverlayA11yModel]; [overlayA11yDescription] resolves
     *  it to the localized, translatable spoken string. */
    private fun updateA11y() {
        if (!a11yManager.isEnabled) return
        val model = buildOverlayA11yModel(state, dashcamStatus, batteryLowSlugs.isNotEmpty())
        contentDescription = context.overlayA11yDescription(model)
    }

    /**
     * The range the strip will actually draw [v] at, or null when it does not draw
     * the target at all.
     *
     * The single answer to "is this target on screen, and how far out": with
     * precog on the strip works in predicted range and drops anything
     * predicted to have passed the rider, so any other consumer asking the
     * measured distance is asking a different question and will disagree.
     *
     * Behind-the-rider targets return null here too, so this is the complete
     * answer to "does the strip draw this" rather than one clause of it.
     */
    private fun drawnRangeM(v: Vehicle): Float? {
        if (v.isBehind) return null
        val r: Float
        if (precog) {
            r = v.distanceM + v.speedMs * PRECOG_LOOKAHEAD_S
            // Below 0 only: a vehicle at 0 m that is not closing has not passed.
            // So one closing and predicted at exactly 0 m is drawn at the
            // rider's line too (`RadarV1PrecogStripTest`).
            if (r < 0f) return null
        } else {
            r = v.distanceM.toFloat()
        }
        return if (r > visualMaxM) null else r
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val saved = canvas.save()
        if (reconnectVisual != RadarLinkVisualDecider.LinkVisual.LIVE) {
            canvas.translate(dp(6f * drift.side), dp(4f * drift.down))
            drawReconnecting(canvas, w)
            canvas.restoreToCount(saved)
            return
        }
        val h = minOf(drawnStripHeightPx(height.toFloat(), heightPercent, dp(MIN_DRAWN_HEIGHT_DP)), cornerFoot(w))
        // A vehicle's tail runs up to 40 dp past its box, so the clip is what
        // keeps the part below the strip clear (RadarOverlayDrawnBoxesTest).
        canvas.clipRect(0f, 0f, w, h)
        drawStrip(canvas, w, h)
        canvas.restoreToCount(saved)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        cornerLeft = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)
        cornerRight = insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)
        invalidate()
        return super.onApplyWindowInsets(insets)
    }

    /** Where the strip must end for the screen's rounded corners to leave the
     *  warnings whole. The camera icon goes furthest into one: 4 dp in from the
     *  strip's side, 8 dp above its foot. A bar under the strip mostly keeps it
     *  out of the corner, so this matters where an app hides that bar.
     *
     *  Only for a strip that is its own window: the examples in Settings and the
     *  sound demo are inside a page, where the corners are not the strip's. */
    private fun cornerFoot(w: Float): Float {
        if (rootView !== this) return Float.MAX_VALUE
        val left = cornerLeft?.lowestRowAt(dp(4f))
        val right = cornerRight?.lowestRowAt(w - dp(4f))
        return minOf(left ?: Float.MAX_VALUE, right ?: Float.MAX_VALUE) + dp(8f)
    }

    private fun RoundedCorner.lowestRowAt(x: Float): Float {
        val centre = center
        return lowestRowInCorner(centre.y.toFloat(), radius.toFloat(), abs(x - centre.x))
    }

    /** The live strip, [h] tall: everything below it is left clear. */
    private fun drawStrip(canvas: Canvas, w: Float, h: Float) {
        val clear = state.isClear

        val bgAlpha = if (clear) 12 else 100
        val trackAlpha = if (clear) 0 else 35
        val riderAlpha = if (clear) 200 else 255

        bgPaint.color = Color.argb(bgAlpha, 10, 10, 10)
        tmpRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(tmpRect, dp(8f), dp(8f), bgPaint)

        state.scenarioTimeMs?.let { ms ->
            val secs = (ms / 1000).toInt()
            val label = "t+%02ds".format(secs)
            canvas.drawText(label, dp(6f), dp(14f), timePaint)
        }

        // Cache adaptive thresholds for this frame: one computation, one
        // read of state.bikeSpeedMs, then the per-vehicle loop just
        // passes closing-speed in. Convert to km/h at the presentation
        // boundary - the speed-band thresholds are tuned in km/h.
        val bikeKmh = state.bikeSpeedMs?.let { (it * 3.6f).roundToInt() }
        val bands = if (adaptiveAlerts) adaptiveSpeedBands(bikeKmh) else FIXED_SPEED_BANDS

        // Gated on the SAME range the strip draws at, via drawnRangeM, not on
        // the measured distance. With precog on the two diverge: the strip
        // works in predicted range and drops targets predicted past the rider,
        // so a measured-distance border painted the whole screen red over an
        // empty strip, and missed a target the strip did draw in red.
        // Stays keyed on closing speed, so it can NEVER fire on a range-only
        // source. That is intended, not an oversight left behind by the
        // capability work: on range-only data every overtake ends close, so a
        // border scored on range would paint the screen on each one and the
        // alarm-parsimony rule would be lost. The tiers on the strip already
        // carry the range story there. Do not "fix" this to read
        // ThreatLevel.DANGER
        // (`RadarOverlayViewTest.rangeOnlySourceIsColouredByRange`).
        if (!clear &&
            state.vehicles.any {
                drawnRangeM(it) != null && it.closingKmh >= bands.redKmh
            }
        ) {
            val half = dangerBorderPaint.strokeWidth / 2f
            tmpRect.set(half, half, w - half, h - half)
            canvas.drawRoundRect(tmpRect, dp(8f), dp(8f), dangerBorderPaint)
        }

        val trackX = w / 2f
        val topY = dp(20f)
        val bottomY = h - dp(20f)

        if (clear) {
            // No vehicles to overpaint, so the rider can draw early.
            drawRider(canvas, riderAlpha, trackX, topY)
            drawWarnings(canvas, w, h)
            return
        }

        val riderBottom = topY + dp(RIDER_HEIGHT_DP) + dp(4f)

        trackPaint.color = Color.argb(trackAlpha, 255, 255, 255)
        canvas.drawLine(trackX, riderBottom, trackX, bottomY, trackPaint)

        val fade = fadesWithDistance(fadeChoice, state.source)

        if (alertMaxM in 1..visualMaxM) {
            val alertY = distToY(alertMaxM.toFloat(), riderBottom, bottomY) + dp(2f * drift.side)
            // Half a dash and its gap each way.
            val dashDrift = dp(5.5f * drift.down)
            canvas.drawLine(dp(4f) + dashDrift, alertY, w - dp(4f) + dashDrift, alertY, alertLinePaint)
            val label = "${alertMaxM}m"
            val carHalfExtent = drawnBoxHalfExtentPx(
                vehicleHalfWidth(VehicleSize.CAR),
                boxStrokePaint.strokeWidth,
                boxOutlinePaint.strokeWidth,
                fade,
            )
            if (alertLabelClearsACentredCar(w, alertLabelPaint.measureText(label), dp(ALERT_LABEL_INSET_DP), carHalfExtent)) {
                alertLabelPaint.getTextBounds(label, 0, label.length, textBounds)
                val below = alertY + dp(3f) + textBounds.height()
                // Below its line only where it clears the radar's low-battery mark.
                val labelY = if (drift.side < 0f && below <= h - dp(20f)) below else alertY - dp(3f)
                canvas.drawText(label, w - dp(ALERT_LABEL_INSET_DP + 6f * abs(drift.down)), labelY, alertLabelPaint)
            }
        }

        val maxLateralPx = (trackX - dp(18f)).coerceAtLeast(dp(10f))

        // Farthest first by the range actually drawn (predicted under precog),
        // so a nearer box is painted over a longer one behind it.
        val drawn = state.vehicles.mapNotNull { v -> drawnRangeM(v)?.let { v to it } }.sortedByDescending { it.second }
        for ((v, rangeYm) in drawn) {
            // Precog: render each vehicle at its predicted position one
            // PRECOG_LOOKAHEAD_S from now, extrapolated from the radar's
            // speedY + speedXMs fields. The visual jump from current to
            // 1 s ahead is the point — overtakers swinging wide show the
            // swing a beat before it happens. Targets predicted to have
            // passed the rider drop out of the frame; they're about to
            // stop being useful to track.
            val currentLateralM = v.lateralPos * RadarV2Decoder.LATERAL_FULL_M
            val lateralMeters = if (precog) {
                currentLateralM + (v.speedXMs ?: 0) * PRECOG_LOOKAHEAD_S
            } else {
                currentLateralM
            }

            val (nearM, farM) = boxSpanM(rangeYm, v.templateLengthM)
            val nearY = distToY(nearM, riderBottom, bottomY)
            val farY = distToY(farM, riderBottom, bottomY)
                .coerceAtLeast(nearY + 2f * vehicleHalfHeight(v.size))
                .coerceAtMost(h - dp(2f))
            val halfW = boxHalfWidthPx(
                drawnLengthPx = farY - nearY,
                rangePxPerM = (bottomY - riderBottom) / visualMaxM,
                lateralPxPerM = maxLateralPx / RadarV2Decoder.LATERAL_FULL_M,
                templateLengthM = v.templateLengthM,
                templateWidthM = v.templateWidthM,
                minLengthPx = 2f * vehicleHalfHeight(v.size),
                minHalfWidthPx = vehicleHalfWidth(v.size),
            )

            // Edge-dock decision (incl. the renderer-side parked-car
            // fallback the decoder dwell gate can miss) is the pure,
            // unit-tested shouldEdgeDockStationary.
            if (shouldEdgeDockStationary(
                    isAlongsideStationary = v.isAlongsideStationary,
                    isBehind = v.isBehind,
                    lateralUnknown = v.lateralUnknown,
                    speedMs = v.speedMs,
                    distanceM = v.distanceM,
                    lateralPos = v.lateralPos,
                    bikeSpeedMs = state.bikeSpeedMs,
                    speedXMs = v.speedXMs,
                )
            ) {
                // Edge-dock hollow render. X snaps to the nearest panel
                // edge (side from sign(lateralPos)); Y stays true. No
                // fill, no tail, no class colour - the box outline alone
                // says "vehicle present, not a threat". The moment the
                // decoder drops the flag, the next frame paints a filled
                // coloured box at the true X and the visual jump is the
                // attention cue.
                val edgeX = if (v.lateralPos >= 0f) trackX + maxLateralPx else trackX - maxLateralPx
                tmpRect.set(edgeX - halfW, nearY, edgeX + halfW, farY)
                canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), parkedOutlinePaint)
                continue
            }

            val clampedLateral = (lateralMeters / RadarV2Decoder.LATERAL_FULL_M).coerceIn(-1f, 1f)
            val centreX = trackX + clampedLateral * maxLateralPx
            val color = threatColor(threatLevelFor(v, state.source, bands, visualMaxM))

            // Tail length grows with CLOSING speed, so it is driven by the
            // negated wire value like the colour above; a receding target
            // pins to the floor.
            val tailLen = (-v.speedMs * dp(3f)).coerceIn(dp(6f), dp(40f))
            val alphas = boxAlphas(rangeYm, visualMaxM, fade)
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)

            tailPaint.color = Color.argb(alphas.tail, r, g, b)
            canvas.drawLine(centreX, farY, centreX, farY + tailLen, tailPaint)

            boxFillPaint.color = Color.argb(alphas.fill, r, g, b)
            tmpRect.set(centreX - halfW, nearY, centreX + halfW, farY)
            canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), boxFillPaint)

            boxStrokePaint.color = Color.argb(alphas.stroke, r, g, b)
            // tmpRect still holds the box rect from the fill above; do not
            // mutate it between fill and stroke.
            canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), boxStrokePaint)

            if (!fade) {
                // Just outside the coloured stroke, so the colour keeps its width.
                val out = (boxStrokePaint.strokeWidth + boxOutlinePaint.strokeWidth) / 2f
                tmpRect.inset(-out, -out)
                canvas.drawRoundRect(tmpRect, dp(3f) + out, dp(3f) + out, boxOutlinePaint)
            }
        }

        // Rider chevron sits above every vehicle box so a target painted
        // at rangeY ≈ 0 / lateral ≈ 0 (e.g. a parked car alongside a
        // crawling rider whose alongside-stationary gate didn't fire)
        // can never obscure the self-marker.
        drawRider(canvas, riderAlpha, trackX, topY)

        // Painted last so it sits on top of any vehicle in its corner.
        drawWarnings(canvas, w, h)
    }

    /** Draws the "rear link down" pill near the top of the strip (where the
     *  rider marker normally sits, so a glance to the usual spot reads it).
     *  Honest status, not an alarm: amber on a dark pill, no danger border. */
    private fun drawReconnecting(canvas: Canvas, w: Float) {
        val pad = dp(8f)
        val top = dp(16f)
        val innerPad = dp(8f)
        val vPad = dp(10f)
        // The radar-only banner is the title alone. Both lines wrap to the
        // pill via StaticLayout (the copy is too long for one line at 130dp).
        val (title, sub) = when (reconnectVisual) {
            RadarLinkVisualDecider.LinkVisual.NO_RADAR -> R.string.overlay_radar_not_on to R.string.overlay_radar_not_on_sub
            RadarLinkVisualDecider.LinkVisual.RECONNECTING_UNLOCKED -> R.string.overlay_radar_disconnected to R.string.overlay_radar_disconnected_unlocked
            else -> R.string.overlay_radar_disconnected to null
        }
        val innerWidth = (w - 2f * pad - 2f * innerPad).toInt().coerceAtLeast(1)
        val titleLayout = bannerLayout(context.getString(title), reconnectTitlePaint, innerWidth)
        val subLayout = sub?.let { bannerLayout(context.getString(it), reconnectSubPaint, innerWidth) }
        val gap = if (subLayout != null) dp(3f) else 0f
        val contentH = titleLayout.height + (subLayout?.height ?: 0) + gap
        val bottom = top + vPad + contentH + vPad
        tmpRect.set(pad, top, w - pad, bottom)
        canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), reconnectBgPaint)
        val textLeft = pad + innerPad
        canvas.save()
        canvas.translate(textLeft, top + vPad)
        titleLayout.draw(canvas)
        if (subLayout != null) {
            canvas.translate(0f, titleLayout.height + gap)
            subLayout.draw(canvas)
        }
        canvas.restore()
    }

    private fun bannerLayout(text: String, paint: android.text.TextPaint, width: Int): android.text.StaticLayout = android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
        .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
        .setIncludePad(false)
        .build()

    /** The dashcam's warnings in the bottom left corner and the radar's low
     *  battery in the right one: the top of the strip is the rider's glance
     *  zone, and a car straight behind comes up the middle. Each is solid, so
     *  the drift draws it a place along half the time, clear of where it was:
     *  the camera icon up, a low battery inwards, where the alert line and its
     *  label cannot reach it.
     *
     *  At 48 dp the camera icon reaches the middle whatever its corner, so it
     *  stays at the foot, off all but the farthest cars. A low battery goes up
     *  there, since inwards is the middle, and can be over the alert line. */
    private fun drawWarnings(canvas: Canvas, w: Float, h: Float) {
        val moved = drift.side < 0f
        val narrowest = w < dp(60f)
        val lowIn = dp(if (moved && !narrowest) 23f else 11f)
        val lowY = h - dp(if (moved && narrowest) 23f else 11f)
        // The camera icon takes precedence over the dashcam's low battery.
        if (dashcamStatus != DashcamStatus.Ok) {
            val foot = h - dp(22f)
            drawDashcamIndicator(canvas, dp(18f), if (moved && !narrowest) foot - dp(28f) else foot, dashcamStatus)
        } else if (dashcamSlug in batteryLowSlugs) {
            drawLowBattery(canvas, lowIn, lowY, batteryLetterDashcam)
        }
        if (batteryLowSlugs.any { it != dashcamSlug }) {
            drawLowBattery(canvas, w - lowIn, lowY, batteryLetterRadar)
        }
    }

    /** The rider's choice of [letter] or dot, centred on ([cx], [cy]). */
    private fun drawLowBattery(canvas: Canvas, cx: Float, cy: Float, letter: String) {
        if (batteryShowLabels) {
            batteryLabelPaint.getTextBounds(letter, 0, letter.length, textBounds)
            canvas.drawText(letter, cx, cy - textBounds.exactCenterY(), batteryLabelPaint)
        } else {
            canvas.drawCircle(cx, cy, dp(5f), batteryDotPaint)
        }
    }

    /** Colour = urgency. Using a videocam-off glyph rather than a generic
     *  warning triangle makes the signal semantically specific: the rider
     *  reads "camera problem" at a glance instead of parsing a context-free
     *  exclamation mark. */
    private fun drawDashcamIndicator(canvas: Canvas, cx: Float, cy: Float, status: DashcamStatus) {
        val (tint, alpha) = when (status) {
            DashcamStatus.Dropped -> COLOR_RED to 255
            DashcamStatus.Missing -> COLOR_AMBER to 255
            DashcamStatus.Searching -> COLOR_AMBER to 130
            DashcamStatus.Ok -> return
        }
        val d = cameraOffDrawable ?: return
        val size = dp(28f).toInt()
        val half = size / 2
        val left = (cx - half).toInt()
        val top = (cy - half).toInt()
        d.setBounds(left, top, left + size, top + size)
        androidx.core.graphics.drawable.DrawableCompat.setTint(d, tint)
        d.alpha = alpha
        d.draw(canvas)
    }

    /** Upward-pointing nav chevron ("self" marker on a top-down radar).
     *  Apex points in the direction of travel; the inverted-V notch on
     *  the base reinforces "forward" and keeps the silhouette distinct
     *  from the car rectangles drawn elsewhere on the panel. Filled with the
     *  #4285F4 blue riders already read as "you are here", and given a dark
     *  hairline stroke so it survives both a bright app underneath and a
     *  dark one. Its tip is at ([trackX], [topY]) before the drift, which
     *  shrinks it about its middle. A radar without lateral data draws every
     *  car on the centre line, so there the marker goes half as far from it. */
    private fun drawRider(canvas: Canvas, alpha: Int, trackX: Float, topY: Float) {
        val halfW = dp(RIDER_WIDTH_DP) / 2f * drift.markerScale
        val height = dp(RIDER_HEIGHT_DP) * drift.markerScale
        val sideReach = dp(if (state.source.hasLateral) 6f else 3f)
        val cx = trackX + sideReach * drift.side
        val tipY = topY + dp(4f * drift.down) + (dp(RIDER_HEIGHT_DP) - height) / 2f
        val baseY = tipY + height
        val notchY = tipY + height * RIDER_NOTCH_FRAC
        riderPath.reset()
        riderPath.moveTo(cx, tipY)
        riderPath.lineTo(cx + halfW, baseY)
        riderPath.lineTo(cx, notchY)
        riderPath.lineTo(cx - halfW, baseY)
        riderPath.close()

        // Modulate paint alpha directly instead of saveLayerAlpha to avoid
        // an offscreen buffer + composite per frame. Stroke paint's base
        // colour has alpha 220, so scale it the same way the layer would
        // have (220 * alpha/255) to preserve the original blend.
        riderFillPaint.alpha = alpha
        riderStrokePaint.alpha = (220 * alpha + 127) / 255
        canvas.drawPath(riderPath, riderFillPaint)
        canvas.drawPath(riderPath, riderStrokePaint)
    }

    /** Minimum box half-sizes. The box is drawn to scale from the template
     *  ([boxSpanM], [boxHalfWidthPx]); these floors bite for a short template
     *  or a long visual range, including a car on a landscape strip. The width
     *  floor yields to [boxHalfWidthPx]'s length cap. */
    private fun vehicleHalfWidth(size: VehicleSize): Float = when (size) {
        VehicleSize.CAR -> dp(7f)
        VehicleSize.TRUCK -> dp(11f)
    }

    private fun vehicleHalfHeight(size: VehicleSize): Float = when (size) {
        VehicleSize.CAR -> dp(12f)
        VehicleSize.TRUCK -> dp(18f)
    }

    /** 0m -> topY (rider), visualMaxM -> bottomY (farthest). Position
     *  fraction is the pure, unit-tested [distToYFraction]. */
    private fun distToY(dist: Float, topY: Float, bottomY: Float): Float = topY + (bottomY - topY) * distToYFraction(dist, visualMaxM)

    /** Maps the pure [threatLevel] to its Canvas fill colour. */
    private fun threatColor(level: ThreatLevel): Int = when (level) {
        ThreatLevel.SAFE -> Color.rgb(50, 200, 70)
        ThreatLevel.WARNING -> Color.rgb(230, 170, 20)
        ThreatLevel.DANGER -> Color.rgb(220, 40, 40)
    }

    // COMPLEX_UNIT_DIP is defined as value * density, so the cached-density
    // multiply is identical to TypedValue.applyDimension - just without the
    // per-call resources.displayMetrics lookup.
    private fun dp(v: Float) = v * density

    companion object {
        const val MIN_VISUAL_MAX_M = 10
        const val MAX_VISUAL_MAX_M = 80
        const val DEFAULT_VISUAL_MAX_M = 50

        /** Lookahead horizon used when Precog rendering is enabled. One
         *  second is long enough for the swing-out of an overtaker to be
         *  visible before it happens, but short enough that the
         *  quantised 0.5 m/s velocity data doesn't make predictions
         *  jitter wildly. */
        private const val PRECOG_LOOKAHEAD_S = 1.0f

        /** The shortest the strip is drawn, whatever the height setting: room
         *  for the rider marker at the top, the warnings at the foot and some
         *  range between them. Pinned by
         *  `RadarOverlayDrawnBoxesTest.aShortViewKeepsTheStripsMinimumHeight`
         *  and `RadarThreatRenderTest.drawnStripHeight_neverFallsBelowTheFloor`. */
        private const val MIN_DRAWN_HEIGHT_DP = 160f

        private const val ALERT_LABEL_INSET_DP = 6f

        private const val RIDER_WIDTH_DP = 20f
        private const val RIDER_HEIGHT_DP = 24f
        private const val RIDER_NOTCH_FRAC = 0.67f

        private val COLOR_AMBER = Color.rgb(230, 150, 20)
        private val COLOR_RED = Color.rgb(220, 40, 40)
    }
}
