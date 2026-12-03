// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.access

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import es.jjrh.bikeradar.ui.UiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * That the screen actually renders what `consentPrimaryAction` decides, what
 * the second button and the line above the buttons say, and that the buttons
 * stay put as the switches change. The pure rule passing says nothing about
 * which button the rider sees, and the goldens render one state each rather
 * than following a toggle.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RadarConsentAskButtonTest {

    @get:Rule val composeRule = createComposeRule()

    /** The screen renders read first, then control. */
    private val readToggle = 0

    private var saved: Pair<Boolean, Boolean>? = null

    private fun grant(read: Boolean, control: Boolean) = RadarGrant("com.example.trailbuddy", "aa11", "Trail Buddy", 0L, 0L, read, control)

    private fun show(current: RadarGrant?, setUp: Boolean = true) {
        composeRule.setContent {
            UiTheme {
                RadarConsentAsk(
                    request = ConsentRequest.Ask("com.example.trailbuddy", "Trail Buddy", current),
                    bikeRadarSetUp = setUp,
                    onCancel = {},
                    onSave = { r, c -> saved = r to c },
                )
            }
        }
        composeRule.waitForIdle()
    }

    /**
     * The screen scrolls and the buttons sit at the bottom of it, so a tap
     * aimed off-screen is dropped with no error - which reads as "the button
     * did nothing", the very thing these tests are checking for. Scrolling
     * first is what makes a click that lands prove something.
     */
    private fun tap(label: String) {
        composeRule.onNodeWithText(label).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun aFirstAskWithNothingChosenCannotBeConfirmed() {
        show(current = null)

        composeRule.onNodeWithText("Allow").assertIsNotEnabled()
        tap("Allow")

        assertNull("a disabled button must not answer for the rider", saved)
    }

    @Test
    fun choosingSomethingEnablesIt() {
        show(current = null)

        composeRule.onAllNodes(isToggleable())[readToggle].performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Allow").assertIsEnabled()
        composeRule.onNodeWithText(HOW_TO_STOP).assertDoesNotExist()
        composeRule.onNodeWithText(WILL_STOP).assertDoesNotExist()
        tap("Allow")
        assertEquals(true to false, saved)
    }

    @Test
    fun turningEverythingOffOverAnExistingGrantOffersToStop() {
        show(current = grant(read = true, control = false))

        composeRule.onNodeWithText("Save").assertIsEnabled()
        composeRule.onNodeWithText(HOW_TO_STOP).assertExists()
        composeRule.onAllNodes(isToggleable())[readToggle].performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(HOW_TO_STOP).assertDoesNotExist()
        composeRule.onNodeWithText("Stop sharing").assertIsEnabled()
        // The button changed under the rider's finger; the line says what it now does.
        composeRule.onNodeWithText(WILL_STOP).assert(announcedPolitely)
        tap("Stop sharing")
        assertEquals(false to false, saved)
    }

    /**
     * The second button changes nothing, so over an existing grant it must not
     * read "Don't allow": a rider who came back to stop an app would tap it and
     * keep sharing. Stopping is the primary button with both switches off.
     */
    @Test
    fun overAnExistingGrantTheSecondButtonSaysCancel() = assertCancelAndHowToStop(grant(read = true, control = false))

    /** The grant shape where the rider most wants the off switch: the app can act, not just read. */
    @Test
    fun overAControlOnlyGrantTooTheScreenSaysCancelAndHowToStop() = assertCancelAndHowToStop(grant(read = false, control = true))

    @Test
    fun overAFullGrantTooTheScreenSaysCancelAndHowToStop() = assertCancelAndHowToStop(grant(read = true, control = true))

    private fun assertCancelAndHowToStop(current: RadarGrant) {
        show(current = current)

        composeRule.onNodeWithText("Cancel").assertExists()
        composeRule.onNodeWithText("Don't allow").assertDoesNotExist()
        composeRule.onNodeWithText(HOW_TO_STOP).assertExists()
        composeRule.onNodeWithText("Change what you share?").assertExists()
        composeRule.onNodeWithText("Trail Buddy already has access to your rear radar.").assertExists()
        composeRule.onNodeWithText("Share your radar?").assertDoesNotExist()
        composeRule.onNodeWithText("Save").assertExists()
        composeRule.onNodeWithText("Allow").assertDoesNotExist()
    }

    /**
     * The line above the buttons changes under a switch the rider just
     * flipped, away from a screen reader's focus, so it is marked for screen
     * readers to announce. Checked on each line it can show; the one after the
     * last switch goes off is in turningEverythingOffOverAnExistingGrantOffersToStop.
     */
    @Test
    fun theStopSharingLineIsMarkedForAnnouncement() {
        show(current = grant(read = true, control = false))
        composeRule.onNodeWithText(HOW_TO_STOP).assert(announcedPolitely)
    }

    @Test
    fun theFirstAskHelperIsMarkedForAnnouncement() {
        show(current = null)
        composeRule.onNodeWithText(HELPER).assert(announcedPolitely)
    }

    private val announcedPolitely = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    /** A grant can be made before setup is finished, so the line shows over one too. */
    @Test
    fun theSetupLineShowsOverAnExistingGrantToo() {
        show(current = grant(read = true, control = false), setUp = false)
        composeRule.onNodeWithText("Bike Radar isn't set up yet.", substring = true).assertExists()
    }

    /**
     * The slot above the buttons must not change height when its text does,
     * or the buttons move under a finger already on its way. Over a grant it
     * shows one of two lines, so each layout below is one where a different
     * line is strictly the taller: in Spanish at the default size the
     * how-to-stop line wraps to two lines and the Stop sharing line fits on
     * one, and in English at 1.6x it is the other way round. A slot sized for
     * only one of them moves the buttons in one of these, and each test first
     * checks its layout still separates the two, so a copy or font change
     * that evens them out fails loudly instead of passing. The gap is taken
     * between two nodes in the same scrolling column, so it does not depend
     * on how far the screen has scrolled.
     */
    @Test
    @Config(qualifiers = "es-w360dp-h800dp-xxhdpi")
    fun theButtonsStayPutWhenStoppingIsOffered() {
        show(current = grant(read = true, control = false))
        val before = gapAboveThePrimaryButton("Guardar", "Tu elección se guarda")
        val hintHeight = lineHeight("Desactiva las dos opciones para dejar de compartir.")

        composeRule.onAllNodes(isToggleable())[readToggle].performScrollTo().performClick()
        composeRule.waitForIdle()

        assertTrue(
            "this layout no longer makes the how-to-stop line the taller; choose another",
            hintHeight > lineHeight("«Dejar de compartir» le quita el acceso."),
        )
        assertEquals(before, gapAboveThePrimaryButton("Dejar de compartir", "Tu elección se guarda"))
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi", fontScale = 1.6f)
    fun theButtonsStayPutWhenStoppingIsOfferedInEnglish() {
        show(current = grant(read = true, control = false))
        val before = gapAboveThePrimaryButton("Save", BACKUP_NOTE_START)
        val hintHeight = lineHeight(HOW_TO_STOP)

        composeRule.onAllNodes(isToggleable())[readToggle].performScrollTo().performClick()
        composeRule.waitForIdle()

        assertTrue(
            "this layout no longer makes the Stop sharing line the taller; choose another",
            hintHeight < lineHeight(WILL_STOP),
        )
        assertEquals(before, gapAboveThePrimaryButton("Stop sharing", BACKUP_NOTE_START))
    }

    private fun lineHeight(text: String) = composeRule.onNodeWithText(text).fetchSemanticsNode().size.height

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi", fontScale = 2.0f)
    fun theButtonsStayPutWhenAFirstChoiceIsMade() {
        show(current = null)
        composeRule.onNodeWithText(HELPER).assertExists()
        val before = gapAboveThePrimaryButton("Allow", BACKUP_NOTE_START)

        composeRule.onAllNodes(isToggleable())[readToggle].performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Allow").assertIsEnabled()
        composeRule.onNodeWithText(HELPER).assertDoesNotExist()
        assertEquals(before, gapAboveThePrimaryButton("Allow", BACKUP_NOTE_START))
    }

    // Unclipped: at a large font size the buttons sit below the visible screen,
    // where clipped bounds read as zero.
    private fun gapAboveThePrimaryButton(label: String, noteStart: String): Float {
        val note = composeRule.onNodeWithText(noteStart, substring = true).fetchSemanticsNode()
        val button = composeRule.onNodeWithText(label).fetchSemanticsNode()
        return button.positionInRoot.y - (note.positionInRoot.y + note.size.height)
    }

    @Test
    fun aFirstAskStillOffersDontAllow() {
        show(current = null)

        composeRule.onNodeWithText("Don't allow").assertExists()
        composeRule.onNodeWithText("Cancel").assertDoesNotExist()
        composeRule.onNodeWithText(HOW_TO_STOP).assertDoesNotExist()
        composeRule.onNodeWithText("Share your radar?").assertExists()
        composeRule.onNodeWithText("Change what you share?").assertDoesNotExist()
    }

    private companion object {
        const val HELPER = "Choose at least one to allow."
        const val HOW_TO_STOP = "Turn both off to stop sharing."
        const val WILL_STOP = "\"Stop sharing\" removes that app's access."
        const val BACKUP_NOTE_START = "Your choice is kept on this phone"
    }
}
