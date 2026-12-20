// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the Privacy screen (en + es) - lock header + intro
 * paragraph + first section at the top of the screen.
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsPrivacySnapshotTest {

    @Test
    fun top() {
        captureRoboImage {
            SettingsPrivacy(navController = rememberNavController())
        }
    }

    /** Spanish runs longest of the three locales. */
    @Test
    @Config(qualifiers = "+es")
    fun topEs() {
        captureRoboImage {
            SettingsPrivacy(navController = rememberNavController())
        }
    }
}
