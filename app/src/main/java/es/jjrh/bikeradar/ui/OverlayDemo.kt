// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.provider.Settings
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import es.jjrh.bikeradar.OverlayGeometry
import es.jjrh.bikeradar.OverlayLook
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarOverlayView
import es.jjrh.bikeradar.applyLook
import kotlinx.coroutines.delay

/**
 * The example's time, a few steps a second while the page is on screen. With
 * Android's animations turned off it stands still.
 */
@Composable
private fun rememberOverlayDemoClock(): () -> Long {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var elapsedMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val scale = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            while (scale != 0f) {
                delay(STEP_MS)
                elapsedMs += STEP_MS
            }
        }
    }
    return remember { { elapsedMs } }
}

/** The width of the strip a ride would draw with these settings. */
@Composable
internal fun overlayStripWidth(onLeft: Boolean, narrow: Boolean, rangeOnly: Boolean): Dp {
    val density = LocalDensity.current
    val widthPx = OverlayGeometry.strip(onLeft, narrow, rangeOnly).widthPx(density.density)
    return with(density) { widthPx.toDp() }
}

/**
 * The app's own strip with example traffic, on plain light grey, inside the
 * page rather than in a window of its own, so it needs no permission and goes
 * with the page. [mark] is the low-battery mark to show, true for the letter,
 * or null for none. The example's clock runs only while this is composed
 * (`theExamplesClockDoesNotRunWhileNoStripIsShown`); [demoMs] replaces it for
 * pictures and tests. The time is read where the strip is updated, so a step
 * of the example redraws the strip alone.
 */
@Composable
internal fun OverlayDemoStrip(
    look: OverlayLook,
    rangeOnly: Boolean,
    mark: Boolean?,
    demoMs: (() -> Long)?,
    width: Dp,
    modifier: Modifier = Modifier,
) {
    val time = demoMs ?: rememberOverlayDemoClock()
    Box(modifier.width(width).fillMaxHeight().background(EXAMPLE_BACKGROUND)) {
        AndroidView(
            factory = { context ->
                RadarOverlayView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
            },
            update = { view ->
                view.applyLook(look)
                view.setBatteryLow(if (mark == null) emptySet() else setOf(EXAMPLE_LOW_DEVICE), mark == true)
                view.setState(overlayDemoState(time(), rangeOnly))
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * The switch beside the page's title that starts and stops the example. Where
 * there is none to offer ([shown] false) it keeps its size, unseen and
 * unheard, so the page does not move under a finger
 * (`theTitleRowKeepsItsHeightWhenThePillGoes`).
 */
@Composable
internal fun OverlayDemoPill(on: Boolean, onChange: (Boolean) -> Unit, shown: Boolean) {
    val br = LocalBrColors.current
    val shape = RoundedCornerShape(50)
    val description = stringResource(R.string.settings_overlay_demo_a11y)
    Row(
        modifier = Modifier
            .alpha(if (shown) 1f else 0f)
            .minimumInteractiveComponentSize()
            .clip(shape)
            .background(if (on) br.brand.copy(alpha = 0.16f) else Color.Transparent)
            .border(1.dp, if (on) br.brand else br.hairline2, shape)
            .then(
                if (shown) {
                    Modifier
                        .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
                        .semantics { contentDescription = description }
                } else {
                    Modifier.clearAndSetSemantics {}
                },
            )
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(if (on) br.brand else br.fgDim))
        Text(
            text = stringResource(R.string.settings_overlay_demo),
            color = if (on) br.fg else br.fgMuted,
            fontSize = 12.sp,
            modifier = Modifier.clearAndSetSemantics {},
        )
    }
}

private const val STEP_MS = 200L

/** A battery slug no device has, to draw the low-battery mark. */
private const val EXAMPLE_LOW_DEVICE = "example"

private val EXAMPLE_BACKGROUND = Color(0xFFC9CED6)
