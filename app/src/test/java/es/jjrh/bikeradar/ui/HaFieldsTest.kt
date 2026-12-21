// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.testutil.ComposeTeardownDrain
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A replaced token is not kept in the saved state, and a cleared one leaves no undo history. */
@RunWith(AndroidJUnit4::class)
class HaFieldsTest {

    @get:Rule(order = 0)
    val drain = ComposeTeardownDrain()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private val scope = SaverScope { true }

    private fun <S : Any> Saver<TextFieldState, S>.roundTrip(state: TextFieldState): TextFieldState = restore(with(this) { scope.save(state) }!!)!!

    @Test
    fun theTokenSaverKeepsTheTextAndNoHistory() {
        val state = TextFieldState("old-token")
        compose.setContent {
            UiTheme {
                HaTokenInput(state, visible = true, onToggleVisible = {}, showLabel = "", hideLabel = "", modifier = Modifier)
            }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("new-token")
        compose.waitForIdle()
        // The default saver would carry the old token back: the history is there to lose.
        assertTrue(TextFieldState.Saver.roundTrip(state).undoState.canUndo)
        assertEquals("new-token", with(TokenTextSaver) { scope.save(state) })
        assertEquals("new-token", TokenTextSaver.roundTrip(state).text.toString())
    }

    @Test
    fun forgettingATokenLeavesNothingToUndo() {
        val state = TextFieldState("old-token")
        compose.setContent {
            UiTheme {
                HaTokenInput(state, visible = true, onToggleVisible = {}, showLabel = "", hideLabel = "", modifier = Modifier)
            }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("new-token")
        compose.waitForIdle()
        assertTrue(state.undoState.canUndo)
        state.forget()
        assertEquals("", state.text.toString())
        assertFalse(state.undoState.canUndo)
    }

    /** No screen test can see the undo history (Robolectric's Ctrl+Z types a "z"), so the call sites are read. */
    @Test
    fun clearAndTheChangePillForgetTheToken() {
        for (name in listOf("ui/SettingsHa.kt", "ui/OnboardingHaStep.kt")) {
            val src = RepoFiles.mainSource(name).readText()
            assertTrue(name, "tokenState.forget()" in src)
            assertFalse(name, "clearText" in src)
        }
    }
}
