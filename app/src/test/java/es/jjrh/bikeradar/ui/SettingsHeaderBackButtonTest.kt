// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Every Settings screen's back arrow is announced as a button, and goes back. */
@RunWith(RobolectricTestRunner::class)
class SettingsHeaderBackButtonTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun theBackArrowIsAButtonThatGoesBack() {
        var backs = 0
        composeRule.setContent { UiTheme { SettingsHeader(title = "Alerts", onBack = { backs++ }) } }

        val back = composeRule.onNodeWithContentDescription("Back")
        back.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        back.performClick()
        assertEquals(1, backs)
    }
}
