// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import es.jjrh.bikeradar.access.RadarGrant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * With several apps allowed, a TalkBack user moving through the list hears
 * which app each bin stops sharing with, not the same "Stop sharing" for all.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsRadarAccessBinNameTest {

    @get:Rule val composeRule = createComposeRule()

    private fun grant(pkg: String, label: String) = RadarGrant(pkg, "aa11", label, 0L, 0L, read = true, control = false)

    private fun showTwo() {
        composeRule.setContent {
            UiTheme {
                SettingsRadarAccessContent(
                    grants = listOf(grant("com.example.buddy", "Trail Buddy"), grant("com.example.other", "Another Navigator")),
                    onRevoke = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun eachBinNamesTheAppItStopsSharingWith() {
        showTwo()

        for (description in listOf("Stop sharing with Trail Buddy", "Stop sharing with Another Navigator")) {
            composeRule.onAllNodesWithContentDescription(description).assertCountEquals(1)
            val bin = composeRule.onNodeWithContentDescription(description)
            bin.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            assertEquals(
                description,
                "stop sharing",
                bin.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label,
            )
        }
    }

    @Test
    fun noBinIsNamedOnlyStopSharing() {
        showTwo()

        composeRule.onAllNodesWithContentDescription("Stop sharing").assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "es")
    fun theSpanishBinNamesTheApp() {
        showTwo()

        composeRule.onAllNodesWithContentDescription("Dejar de compartir con Trail Buddy").assertCountEquals(1)
    }

    @Test
    @Config(qualifiers = "pl")
    fun thePolishBinNamesTheApp() {
        showTwo()

        composeRule.onAllNodesWithContentDescription("Zatrzymaj udostępnianie aplikacji Trail Buddy").assertCountEquals(1)
    }
}
