// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for Settings → Overlay, at one moment of its live demo:
 * the whole page on tall screens, then a phone's screenful in each state.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w393dp-h873dp-440dpi")
class SettingsOverlaySnapshotTest {

    private fun capture(content: @Composable () -> Unit) = captureRoboImage { UiTheme { content() } }

    @Test
    @Config(qualifiers = "w448dp-h1560dp-xxhdpi")
    fun defaults() = capture { OverlayContent() }

    @Test
    @Config(qualifiers = "es-w448dp-h1640dp-xxhdpi")
    fun defaultsEs() = capture { OverlayContent() }

    @Test
    fun exampleOnTheRight() = capture { OverlayContent() }

    @Test
    fun exampleOnTheLeftNarrow() = capture { OverlayContent(onLeft = true, narrow = true, markShown = true) }

    @Test
    fun exampleOff() = capture { OverlayContent(demoChoice = false) }

    @Test
    fun radarConnected() = capture { OverlayContent(connected = true) }

    @Test
    fun distanceOnlyRadar() = capture { OverlayContent(narrow = true, rangeOnly = true) }

    /** The whole page with a distance-only radar and no dashcam: Adaptive
     *  alert colours says it has no effect. */
    @Test
    @Config(qualifiers = "w448dp-h1800dp-xxhdpi")
    fun distanceOnlyRadarWholePage() = capture { OverlayContent(rangeOnly = true, dashcamUsed = false) }

    @Test
    fun permissionMissing() = capture { OverlayContent(canDraw = false) }

    @Test
    @Config(qualifiers = "es-w360dp-h780dp-440dpi")
    fun spanish() = capture { OverlayContent(canDraw = false) }

    @Test
    @Config(qualifiers = "pl-w360dp-h780dp-440dpi")
    fun polish() = capture { OverlayContent(canDraw = false) }

    @Test
    fun largestText() {
        RuntimeEnvironment.setFontScale(2f)
        capture { OverlayContent() }
    }

    @Test
    @Config(qualifiers = "w873dp-h393dp-land-440dpi")
    fun landscape() = capture { OverlayContent() }

    @Composable
    private fun OverlayContent(
        onLeft: Boolean = false,
        narrow: Boolean = false,
        rangeOnly: Boolean = false,
        connected: Boolean = false,
        canDraw: Boolean = true,
        demoChoice: Boolean? = null,
        markShown: Boolean = false,
        dashcamUsed: Boolean = true,
    ) {
        SettingsOverlayContent(
            dashcamUsed = dashcamUsed,
            onBack = {},
            visualDist = 50,
            onVisualDistChange = {},
            onVisualDistFinished = {},
            overlayOpacity = 1.0f,
            onOverlayOpacityChange = {},
            onOverlayOpacityFinished = {},
            overlayHeight = 100,
            onOverlayHeightChange = {},
            onOverlayHeightFinished = {},
            fadeDistant = !rangeOnly,
            onFadeDistantChange = {},
            overlayOnLeft = onLeft,
            onOverlayOnLeftChange = {},
            overlayNarrow = narrow,
            onOverlayNarrowChange = {},
            rangeOnly = rangeOnly,
            adaptive = true,
            onAdaptiveChange = {},
            bannerPersistent = false,
            onBannerPersistentChange = {},
            batteryThreshold = 20,
            onBatteryThresholdChange = {},
            onBatteryThresholdFinished = {},
            batteryShowLabels = markShown,
            onBatteryShowLabelsChange = {},
            demoChoice = demoChoice,
            onDemoChange = {},
            radarConnected = connected,
            bannerUp = false,
            canDrawOverlays = canDraw,
            onAllowOverlay = {},
            demoMs = { 0L },
            alertMaxM = 20,
            predictedPaths = false,
            windowOpacity = 0.8f,
            markShown = markShown,
        )
    }
}
