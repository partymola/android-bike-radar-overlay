// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.data.DashcamOwnership
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Quick Status card at the top of Settings: the dashcam's chip is there
 * only for a rider who has said they have one, and a device's state word is in
 * the readable grey.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsHomeQuickStatusTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun aRiderWhoHasNotSaidTheyHaveADashcamGetsNoChipForIt() {
        show(DashcamOwnership.UNANSWERED)
        composeRule.onNodeWithText("Cam").assertDoesNotExist()
    }

    @Test
    fun aRiderWithoutADashcamGetsNoChipForIt() {
        show(DashcamOwnership.NO)
        composeRule.onNodeWithText("Cam").assertDoesNotExist()
    }

    @Test
    fun aDashcamOwnerGetsItsChip() {
        show(DashcamOwnership.YES)
        composeRule.onNodeWithText("Cam").assertIsDisplayed()
    }

    @Test
    fun theStateWordIsInTheMutedGrey() {
        show(DashcamOwnership.NO)
        // The chip's word is the only "Live" on the screen: the Radar row reads
        // "Paired · Live".
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText("Live", useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        assertEquals(Color(0xFF9CA6B4), results.single().layoutInput.style.color)
    }

    private fun show(ownership: DashcamOwnership) {
        composeRule.setContent {
            UiTheme {
                SettingsMenuBody(
                    navController = rememberNavController(),
                    devUnlocked = false,
                    prefsSnap = SnapshotFixtures.defaultPrefsSnapshot().copy(dashcamOwnership = ownership),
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
        composeRule.onRoot().assertIsDisplayed()
    }
}
