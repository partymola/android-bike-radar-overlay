// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.CameraLightMode
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarLightMode
import es.jjrh.bikeradar.data.DashcamOwnership
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the consolidated Settings → Light auto-mode screen,
 * using the stateless [SettingsLightsContent] leaf (no Context-backed
 * permission state / launcher). Pins: the radar + dashcam sub-sections, the
 * radar-only no-read-back disclosure line, the SHARED location card (shown
 * whenever either auto-mode is on, granted or not), and the no-dashcam
 * degradation (front section collapses to a deep-link row).
 *
 * These inject their own [PermissionAlternative] into the slot, so they pin
 * how the card LOOKS, never that the production screen wires one up - see
 * `SettingsLightsCoordinatesTest` for that.
 *
 * Renders via Robolectric Native Graphics. Verify with
 * `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsLightsSnapshotTest {

    private val location = PermissionSpec(
        permissions = listOf("android.permission.ACCESS_COARSE_LOCATION"),
        titleRes = R.string.permission_location_title,
        // The production SettingsLights screen overrides the base location
        // rationale with this lights-specific copy, so the golden mirrors it.
        rationaleRes = R.string.settings_lights_loc_rationale,
        required = false,
        markLabelRes = R.string.common_optional,
    )

    private fun fakeLocationAlternative(summary: String?) = PermissionAlternative(
        actionLabelRes = R.string.settings_lights_loc_enter_coords,
        setTitleRes = R.string.settings_lights_loc_manual_set_title,
        summary = summary,
        onEnter = {},
        onClear = {},
    )

    @Test
    fun bothOnLocationDenied() {
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.YES,
                    frontAuto = true,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                    locationCard = {
                        PermissionCardContent(
                            spec = location,
                            granted = false,
                            permanentlyDenied = false,
                            onAction = {},
                            alternative = fakeLocationAlternative(summary = null),
                        )
                    },
                )
            }
        }
    }

    @Test
    fun manualLocationSet() {
        // GPS-decliner path: manual coordinates set -> the card's green value row
        // in place of the "or / Enter coordinates" choice. Synthetic coordinates.
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.YES,
                    frontAuto = true,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                    locationCard = {
                        PermissionCardContent(
                            spec = location,
                            granted = false,
                            permanentlyDenied = false,
                            onAction = {},
                            alternative = fakeLocationAlternative(summary = "51.5074, -0.1278"),
                        )
                    },
                )
            }
        }
    }

    @Test
    fun manualLocationSetAndGranted() {
        // Rider granted GPS but also has a manual override set (manual wins in
        // the resolver): granted card + green value row, no Enable / choice.
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.YES,
                    frontAuto = true,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                    locationCard = {
                        PermissionCardContent(
                            spec = location,
                            granted = true,
                            permanentlyDenied = false,
                            onAction = {},
                            alternative = fakeLocationAlternative(summary = "51.5074, -0.1278"),
                        )
                    },
                )
            }
        }
    }

    @Test
    fun bothOnLocationGranted() {
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.SOLID,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.YES,
                    frontAuto = true,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.LOW,
                    parkedAfterMin = 5,
                    locationCard = {
                        PermissionCardContent(
                            spec = location,
                            granted = true,
                            permanentlyDenied = false,
                            onAction = {},
                            alternative = fakeLocationAlternative(summary = null),
                        )
                    },
                )
            }
        }
    }

    @Test
    fun bothOff() {
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = false,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.YES,
                    frontAuto = false,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                )
            }
        }
    }

    /** Tall enough for the line under each light, in English. */
    @Test
    @Config(qualifiers = "w448dp-h1400dp-xxhdpi")
    fun wholeScreen() {
        captureRoboImage { UiTheme { BothOn() } }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h1500dp-xxhdpi")
    fun wholeScreenEs() {
        captureRoboImage { UiTheme { BothOn() } }
    }

    @Composable
    private fun BothOn() {
        SettingsLightsContent(
            onBack = {},
            onOpenAdvanced = {},
            rearAuto = true,
            radarDay = RadarLightMode.DAY_FLASH,
            radarNight = RadarLightMode.NIGHT_FLASH,
            dashcamOwnership = DashcamOwnership.YES,
            frontAuto = true,
            dashcamDay = CameraLightMode.DAY_FLASH,
            dashcamNight = CameraLightMode.NIGHT_FLASH,
            parkedAfterMin = 5,
            locationCard = {
                PermissionCardContent(
                    spec = location,
                    granted = true,
                    permanentlyDenied = false,
                    onAction = {},
                    alternative = fakeLocationAlternative(summary = null),
                )
            },
        )
    }

    @Test
    fun radarOnDashcamOff() {
        // Independent toggles: radar auto on, dashcam owned but its auto off.
        // Pins the mixed layout (live radar pickers + radar caveat above greyed
        // dashcam pickers) the two-toggle independence allows.
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.YES,
                    frontAuto = false,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                    locationCard = {
                        PermissionCardContent(
                            spec = location,
                            granted = true,
                            permanentlyDenied = false,
                            onAction = {},
                            alternative = fakeLocationAlternative(summary = null),
                        )
                    },
                )
            }
        }
    }

    /** A distance-only radar: the tail light's section says so, its modes are
     *  dimmed and no location is asked for. */
    @Test
    fun distanceOnlyRadar() {
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.NO,
                    frontAuto = false,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                    distanceOnly = true,
                )
            }
        }
    }

    @Test
    fun noDashcam() {
        captureRoboImage {
            UiTheme {
                SettingsLightsContent(
                    onBack = {},
                    onOpenAdvanced = {},
                    rearAuto = true,
                    radarDay = RadarLightMode.DAY_FLASH,
                    radarNight = RadarLightMode.NIGHT_FLASH,
                    dashcamOwnership = DashcamOwnership.NO,
                    frontAuto = false,
                    dashcamDay = CameraLightMode.DAY_FLASH,
                    dashcamNight = CameraLightMode.NIGHT_FLASH,
                    parkedAfterMin = 5,
                    locationCard = {
                        PermissionCardContent(
                            spec = location,
                            granted = true,
                            permanentlyDenied = false,
                            onAction = {},
                            alternative = fakeLocationAlternative(summary = null),
                        )
                    },
                )
            }
        }
    }
}
