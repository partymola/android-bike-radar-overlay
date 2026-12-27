// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Roborazzi goldens for Settings → Overlay with production default values, tall enough for all of it. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h1500dp-xxhdpi")
class SettingsOverlaySnapshotTest {

    @Test
    fun defaults() {
        captureRoboImage {
            UiTheme { OverlayContent() }
        }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h1600dp-xxhdpi")
    fun defaultsEs() {
        captureRoboImage {
            UiTheme { OverlayContent() }
        }
    }

    @Composable
    private fun OverlayContent() {
        SettingsOverlayContent(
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
            fadeDistant = true,
            onFadeDistantChange = {},
            overlayOnLeft = false,
            onOverlayOnLeftChange = {},
            overlayNarrow = false,
            onOverlayNarrowChange = {},
            rangeOnly = false,
            adaptive = true,
            onAdaptiveChange = {},
            bannerPersistent = false,
            onBannerPersistentChange = {},
            batteryThreshold = 20,
            onBatteryThresholdChange = {},
            onBatteryThresholdFinished = {},
            batteryShowLabels = false,
            onBatteryShowLabelsChange = {},
        )
    }
}
