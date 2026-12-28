// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.data.DashcamOwnership
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the Dashcam settings screen using the
 * stateless [SettingsDashcamContent] leaf so the test does not depend
 * on Prefs, the battery bus, or `NotificationManager`.
 *
 * Variants cover the ownership states the screen renders: NO (top
 * toggle only), NO with a camera still remembered (toggle + the Clear
 * row, in both locales), YES with no device picked (toggle + Pick card),
 * and YES with a device picked (full set: device card, Behaviour
 * toggle, Walk-away alarm + DnD row + threshold slider). A picked
 * camera that is not advertising gets its own golden: it is the state
 * a rider arrives in from the home row, and while it had none the card
 * could stop naming the state without a pixel changing. So does a picked
 * camera with Bluetooth off, with the card above it naming the cause.
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsDashcamSnapshotTest {

    @Test
    fun ownershipNo() {
        captureRoboImage {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.NO,
                    dashcamMac = null,
                    dashcamDisplayName = null,
                    dashcamWarnWhenOff = false,
                    dashcamConnected = false,
                    bluetoothOn = true,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = null,
                    walkAwayAlarmEnabled = false,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = {},
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }

    @Test
    fun ownershipNoRemembered() = switchedOffWithACameraRemembered()

    @Test
    @Config(qualifiers = "es-w448dp-h997dp-xxhdpi")
    fun ownershipNoRememberedEs() = switchedOffWithACameraRemembered()

    private fun switchedOffWithACameraRemembered() {
        captureRoboImage {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.NO,
                    dashcamMac = "00:11:22:33:44:55",
                    dashcamDisplayName = "Front cam",
                    dashcamWarnWhenOff = true,
                    dashcamConnected = false,
                    bluetoothOn = true,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = null,
                    walkAwayAlarmEnabled = true,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = {},
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }

    @Test
    fun ownershipYesNotPicked() {
        captureRoboImage {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.YES,
                    dashcamMac = null,
                    dashcamDisplayName = null,
                    dashcamWarnWhenOff = false,
                    dashcamConnected = false,
                    bluetoothOn = true,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = null,
                    walkAwayAlarmEnabled = false,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = {},
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }

    @Test
    fun ownershipYesPickedNoSignal() {
        captureRoboImage {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.YES,
                    dashcamMac = "00:11:22:33:44:55",
                    dashcamDisplayName = "Front cam",
                    dashcamWarnWhenOff = true,
                    dashcamConnected = false,
                    bluetoothOn = true,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = null,
                    walkAwayAlarmEnabled = true,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = {},
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }

    @Test
    fun bluetoothOff() {
        captureRoboImage {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.YES,
                    dashcamMac = "00:11:22:33:44:55",
                    dashcamDisplayName = "Front cam",
                    dashcamWarnWhenOff = true,
                    dashcamConnected = false,
                    bluetoothOn = false,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = null,
                    walkAwayAlarmEnabled = true,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = {},
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }

    @Test
    fun ownershipYesPicked() = pickedAndConnected(notificationShows = true)

    // The row that takes the Do Not Disturb row's place.
    @Test
    fun walkAwayNotificationsOff() = pickedAndConnected(notificationShows = false)

    @Test
    @Config(qualifiers = "es-w448dp-h1100dp-xxhdpi")
    fun walkAwayNotificationsOffEs() = pickedAndConnected(notificationShows = false)

    private fun pickedAndConnected(notificationShows: Boolean) {
        captureRoboImage {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    walkAwayNotificationShows = notificationShows,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.YES,
                    dashcamMac = "00:11:22:33:44:55",
                    dashcamDisplayName = "Front cam",
                    dashcamWarnWhenOff = true,
                    dashcamConnected = true,
                    bluetoothOn = true,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = 64,
                    walkAwayAlarmEnabled = true,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = {},
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }
}
