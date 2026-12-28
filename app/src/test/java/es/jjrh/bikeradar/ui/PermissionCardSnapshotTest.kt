// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the [PermissionCardContent] leaf shared by the
 * Settings → Permissions screen and the onboarding PermissionsStep.
 *
 * `permanentlyDenied` is covered here so the "Open App info" CTA copy can't
 * silently regress. The granted and refused cards are drawn by
 * [OnboardingPermissionsStepSnapshotTest].
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class PermissionCardSnapshotTest {

    // The production spec, so the golden shows the mark the screen shows.
    private val nearby = PERMISSIONS.single { "android.permission.BLUETOOTH_CONNECT" in it.permissions }

    /** Mirrors the gap + horizontal padding of the parent column on
     *  Settings → Permissions, so each card sits at the position it
     *  would on the real screen. */
    @Composable
    private fun PermShell(content: @Composable () -> Unit) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            content()
        }
    }

    @Test
    fun permanentlyDenied() {
        captureRoboImage {
            OnAppBackground {
                PermShell {
                    PermissionCardContent(
                        spec = nearby,
                        granted = false,
                        permanentlyDenied = true,
                        onAction = {},
                    )
                }
            }
        }
    }
}
