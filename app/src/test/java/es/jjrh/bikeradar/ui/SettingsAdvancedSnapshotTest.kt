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

/** Roborazzi goldens for Settings → Advanced with production default values. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsAdvancedSnapshotTest {

    @Test
    fun defaults() {
        captureRoboImage {
            UiTheme { AdvancedContent() }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun defaultsEs() {
        captureRoboImage {
            UiTheme { AdvancedContent() }
        }
    }

    @Composable
    private fun AdvancedContent() {
        SettingsAdvancedContent(
            onBack = {},
            rideEndAfter = 3,
            onRideEndAfterChange = {},
            onRideEndAfterFinished = {},
            radarLongOfflineThreshold = 5,
            onRadarLongOfflineThresholdChange = {},
            onRadarLongOfflineThresholdFinished = {},
            radarLongOfflineCap = 30,
            onRadarLongOfflineCapChange = {},
            onRadarLongOfflineCapFinished = {},
        )
    }
}
