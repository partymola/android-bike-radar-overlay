// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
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
}
