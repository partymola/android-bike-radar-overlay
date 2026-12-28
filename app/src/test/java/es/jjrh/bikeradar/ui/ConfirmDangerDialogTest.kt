// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The question asked before something costly to undo. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ConfirmDangerDialogTest {

    @get:Rule val composeRule = createComposeRule()

    /** Outside touch mode, a keyboard's Enter straight after the dialog opens
     *  answers it with Cancel. */
    @Test
    fun enterAsTheDialogOpensCancels() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        var confirmed = 0
        var dismissed = 0
        composeRule.setContent {
            UiTheme {
                ConfirmDangerDialog(
                    title = "Question",
                    body = "Body",
                    confirmLabel = "Do it",
                    onConfirm = { confirmed++ },
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNode(isDialog()).performKeyInput { pressKey(Key.Enter) }
        composeRule.waitForIdle()
        assertEquals("cancelled 1, confirmed 0", "cancelled $dismissed, confirmed $confirmed")
    }

    /** A question that lists things can be taller than a short screen. */
    @Test
    fun aLongQuestionScrolls() {
        val body = List(60) { "line $it" }.joinToString("\n")
        composeRule.setContent {
            UiTheme {
                ConfirmDangerDialog(title = "Question", body = body, confirmLabel = "Do it", onConfirm = {}, onDismiss = {})
            }
        }
        composeRule.onNode(hasText(body) and hasScrollAction()).assertExists()
    }

    /** Compose draws no scrollbar: a hairline on an edge says more of the
     *  question lies past it. */
    @Test
    fun aLineMarksTheEdgeAQuestionGoesOnPast() {
        val body = List(60) { "line $it" }.joinToString("\n")
        composeRule.setContent {
            UiTheme {
                ConfirmDangerDialog(title = "Question", body = body, confirmLabel = "Do it", onConfirm = {}, onDismiss = {})
            }
        }
        composeRule.onNodeWithTag("confirmTopDivider").assertDoesNotExist()
        composeRule.onNodeWithTag("confirmBottomDivider").assertExists()

        composeRule.onNode(hasText(body)).performTouchInput { repeat(10) { swipeUp() } }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("confirmTopDivider").assertExists()
        composeRule.onNodeWithTag("confirmBottomDivider").assertDoesNotExist()
    }

    @Test
    fun aQuestionThatFitsHasNoLine() {
        composeRule.setContent {
            UiTheme {
                ConfirmDangerDialog(title = "Question", body = "Body", confirmLabel = "Do it", onConfirm = {}, onDismiss = {})
            }
        }
        composeRule.onNodeWithTag("confirmTopDivider").assertDoesNotExist()
        composeRule.onNodeWithTag("confirmBottomDivider").assertDoesNotExist()
    }
}
