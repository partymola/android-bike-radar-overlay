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

/**
 * Roborazzi goldens for Settings → Close passes: counting off, the two
 * subtitles of its switch, counting on with its sliders, and the distance-only
 * radar's line.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsClosePassSnapshotTest {

    @Test
    fun defaults() {
        captureRoboImage {
            UiTheme { ClosePassContent() }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun defaultsEs() {
        captureRoboImage {
            UiTheme { ClosePassContent() }
        }
    }

    @Test
    fun withHa() {
        captureRoboImage {
            UiTheme { ClosePassContent(haConfigured = true) }
        }
    }

    @Test
    fun loggingOn() {
        // Logging on opens the nested sliders, whose helpers state the
        // close-pass gates.
        captureRoboImage {
            UiTheme { ClosePassContent(closePassLogging = true) }
        }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h1100dp-xxhdpi")
    fun loggingOnEs() {
        captureRoboImage {
            UiTheme { ClosePassContent(closePassLogging = true) }
        }
    }

    @Test
    fun distanceOnly() {
        captureRoboImage {
            UiTheme { ClosePassContent(distanceOnly = true) }
        }
    }

    @Composable
    private fun ClosePassContent(
        haConfigured: Boolean = false,
        closePassLogging: Boolean = false,
        distanceOnly: Boolean = false,
    ) {
        SettingsClosePassContent(
            onBack = {},
            haConfigured = haConfigured,
            distanceOnly = distanceOnly,
            closePassLogging = closePassLogging,
            onClosePassLoggingChange = {},
            closePassEmitMinX = 1.0f,
            onClosePassEmitMinXChange = {},
            onClosePassEmitMinXFinished = {},
            closePassRiderFloor = 15,
            onClosePassRiderFloorChange = {},
            onClosePassRiderFloorFinished = {},
            closePassClosingFloor = 6,
            onClosePassClosingFloorChange = {},
            onClosePassClosingFloorFinished = {},
        )
    }
}
