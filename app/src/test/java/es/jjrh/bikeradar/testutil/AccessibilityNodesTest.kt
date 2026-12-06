// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.ui.BrSlider
import es.jjrh.bikeradar.ui.UiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** [spokenParts] reads what TalkBack is handed, the synthetic children included. */
@RunWith(AndroidJUnit4::class)
class AccessibilityNodesTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun aMergingNodesOwnDescriptionIsReadAlongsideItsLabel() {
        composeRule.setContent {
            Box(
                Modifier
                    .testTag("button")
                    .semantics { contentDescription = "Grant: Notifications" }
                    .clickable(role = Role.Button, onClick = {}),
            ) { Text("Grant") }
        }
        val button = composeRule.onNodeWithTag("button", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(listOf("Grant: Notifications", "Grant"), spokenParts(button))
    }

    /**
     * Why a slider's name is its text: a content description is handed over on
     * a child, and the slider's own node info carries none.
     */
    @Test
    fun aSlidersOwnDescriptionIsHandedOverOnAChild() {
        composeRule.setContent {
            UiTheme {
                BrSlider(value = 0f, valueRange = -20f..20f, onValueChange = {}, modifier = Modifier.semantics { contentDescription = "Mount offset" })
            }
        }
        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress), useUnmergedTree = true).fetchSemanticsNode()
        val info = nodeInfo(slider)
        assertNull(info.contentDescription)
        assertNull(info.text)
        assertEquals(listOf("Mount offset"), spokenParts(slider))
    }
}
