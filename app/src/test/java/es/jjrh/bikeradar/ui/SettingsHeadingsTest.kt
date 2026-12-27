// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaHealth
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** A screen reader can jump between a Settings screen's title and its section labels. */
@RunWith(AndroidJUnit4::class)
class SettingsHeadingsTest {

    @get:Rule val composeRule = createComposeRule()

    private val isHeading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    @Test
    fun theTitleAndTheSectionLabelsAreHeadingsAndBackStaysItsOwnButton() {
        composeRule.setContent {
            UiTheme {
                SettingsMenuBody(
                    navController = rememberNavController(),
                    devUnlocked = false,
                    prefsSnap = SnapshotFixtures.defaultPrefsSnapshot(),
                    btEnabled = true,
                    missingPermission = null,
                    radarLink = DeviceLinkState.LIVE,
                    dashcamLink = DeviceLinkState.NOT_PAIRED,
                    radarBattery = null,
                    dashcamBattery = null,
                    ebikeReceiving = false,
                    ebikeStage = EBikeStage.NOT_STARTED,
                    haConfigured = false,
                    haHealth = HaHealth.Unknown,
                    permissionsGrantedCount = 3,
                    permissionsRequiredMissing = 0,
                    permissionsTotal = 3,
                    radarGrants = emptyList(),
                )
            }
        }
        listOf("Settings", "QUICK STATUS", "RIDE", "CONNECTIONS", "SYSTEM").forEach {
            composeRule.onNodeWithText(it).assert(isHeading)
        }
        composeRule.onNodeWithContentDescription("Back").assertHasClickAction().assert(!isHeading)
    }

    @Test
    fun thePrivacySectionLabelsAreHeadings() {
        composeRule.setContent { UiTheme { SettingsPrivacy(rememberNavController()) } }
        listOf(
            "What stays on your phone",
            "What goes to your Home Assistant",
            "Sharing with other apps",
            "Bluetooth",
            "Networking",
            "Permissions",
            "Source",
        ).forEach {
            composeRule.onNodeWithText(it).assert(isHeading)
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun theCameraPickerSectionLabelsAreHeadings() {
        composeRule.setContent {
            UiTheme {
                DashcamPickerContent(
                    devices = listOf(
                        DashcamCandidate("AA:AA:AA:AA:AA:AA", "Front Cam 8", likely = true),
                        DashcamCandidate("BB:BB:BB:BB:BB:BB", "Headphones", likely = false),
                    ),
                    selectedMac = null,
                    saveEnabled = false,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    onCancel = {},
                    onSave = {},
                    onBack = {},
                )
            }
        }
        listOf("LIKELY MATCHES", "OTHER PAIRED DEVICES").forEach {
            composeRule.onNodeWithText(it).assert(isHeading)
        }
    }
}
