// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.testutil.accessibilityProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The mount-offset slider as TalkBack and arrow keys move it, in setup and in
 * Settings -> Radar: each adjustment moves one notch of the offsets the slider
 * holds, and saves it. TalkBack's are driven through the node infos, so the
 * platform sizes the request.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class MountOffsetSliderAccessibilityTest {

    @get:Rule val composeRule = createComposeRule()

    private var offsetCm by mutableIntStateOf(0)
    private val saved = mutableListOf<Int>()

    private fun showSetup(startCm: Int) {
        offsetCm = startCm
        composeRule.setContent {
            UiTheme {
                RadarPositionStepContent(
                    offsetCm = offsetCm,
                    onOffsetChange = { offsetCm = it },
                    onOffsetCommit = { saved += offsetCm },
                    onContinue = {},
                )
            }
        }
    }

    private fun showSettings(startCm: Int) {
        offsetCm = startCm
        composeRule.setContent {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = emptyList(),
                    chosenMac = null,
                    activeName = "Tail Unit 8",
                    link = DeviceLinkState.LIVE,
                    batteryPct = null,
                    offerChooser = false,
                    offsetCm = offsetCm,
                    onOffsetChange = { offsetCm = it },
                    onOffsetCommit = { saved += offsetCm },
                )
            }
        }
    }

    private fun slider() = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress), useUnmergedTree = true)
        .performScrollTo()

    /** One TalkBack adjustment, as its volume keys or a swipe up or down send it; whether the slider took it. */
    private fun tryAdjust(action: Int): Boolean {
        val node = slider().fetchSemanticsNode()
        val provider = accessibilityProvider(node)
        var handled = false
        composeRule.runOnUiThread { handled = provider.performAction(node.id, action, null) }
        composeRule.waitForIdle()
        return handled
    }

    private fun adjust(action: Int) {
        assertTrue("the slider refused the adjustment", tryAdjust(action))
    }

    private fun stateDescription(): String = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        .fetchSemanticsNode().config[SemanticsProperties.StateDescription]

    @Test
    fun inSetupOneStepFromCentredIsTheSmallestOffset() {
        showSetup(startCm = 0)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        assertEquals(5, offsetCm)
        assertEquals("5\u00A0cm right", stateDescription())
        assertEquals(listOf(5), saved)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        assertEquals(-5, offsetCm)
        assertEquals(listOf(5, 0, -5), saved)
    }

    @Test
    fun pastTheSmallestOffsetEachStepIsOneCentimetre() {
        showSetup(startCm = 12)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        assertEquals(13, offsetCm)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        assertEquals(11, offsetCm)
        assertEquals(listOf(13, 12, 11), saved)
    }

    @Test
    fun theSmallestOffsetStepsBackToCentred() {
        showSetup(startCm = -5)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        assertEquals(0, offsetCm)
        assertEquals("Centred", stateDescription())
    }

    @Test
    fun atTheLargestOffsetAStepFurtherIsRefusedAndSavesNothing() {
        showSetup(startCm = 20)
        assertFalse(tryAdjust(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        assertEquals(20, offsetCm)
        assertEquals(emptyList<Int>(), saved)
    }

    @Test
    fun atTheLargestLeftOffsetAStepFurtherIsRefusedAndSavesNothing() {
        showSetup(startCm = -20)
        assertFalse(tryAdjust(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        press(Key.DirectionLeft)
        assertEquals(-20, offsetCm)
        assertEquals("20\u00A0cm left", stateDescription())
        assertEquals(emptyList<Int>(), saved)
    }

    @Test
    fun settingTheValueItAlreadyHoldsMovesNothing() {
        showSetup(startCm = 12)
        slider().performSemanticsAction(SemanticsActions.SetProgress) { assertFalse(it(12f)) }
        composeRule.waitForIdle()
        assertEquals(12, offsetCm)
        assertEquals(emptyList<Int>(), saved)
    }

    @Test
    fun aRequestForTheFarEndStillMovesOneNotch() {
        showSetup(startCm = 0)
        slider().performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(20f)) }
        composeRule.waitForIdle()
        assertEquals(5, offsetCm)
        assertEquals(listOf(5), saved)
    }

    private fun press(key: Key) {
        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.performSemanticsAction(SemanticsActions.RequestFocus)
        slider.performKeyInput { pressKey(key) }
        composeRule.waitForIdle()
    }

    /** A keyboard's arrows and a D-pad step the same notches, each press saved once. */
    @Test
    fun eachArrowKeyPressMovesOneNotchAndSavesIt() {
        showSetup(startCm = 0)
        press(Key.DirectionRight)
        assertEquals(5, offsetCm)
        assertEquals(listOf(5), saved)
        press(Key.DirectionLeft)
        press(Key.DirectionDown)
        assertEquals(-5, offsetCm)
        press(Key.DirectionUp)
        assertEquals(0, offsetCm)
        assertEquals(listOf(5, 0, -5, 0), saved)
    }

    @Test
    fun atTheLargestOffsetAnArrowPressSavesNothing() {
        showSetup(startCm = 20)
        press(Key.DirectionRight)
        assertEquals(20, offsetCm)
        assertEquals(emptyList<Int>(), saved)
    }

    /** A number pad's arrows, with Num Lock off, are the same four notches. */
    @Test
    fun eachNumberPadArrowPressMovesOneNotchAndSavesIt() {
        showSetup(startCm = 0)
        press(Key.NumPadDirectionRight)
        assertEquals(5, offsetCm)
        press(Key.NumPadDirectionLeft)
        press(Key.NumPadDirectionDown)
        assertEquals(-5, offsetCm)
        press(Key.NumPadDirectionUp)
        assertEquals(0, offsetCm)
        assertEquals(listOf(5, 0, -5, 0), saved)
    }

    /**
     * Page Up and Page Down are left to the platform slider: a tenth of the
     * range, then snapped, so the first press off centred lands on the
     * smallest offset. Pinned as it is, not as designed.
     */
    @Test
    fun pageUpAndPageDownMoveATenthOfTheRangeEachSavedOnce() {
        showSetup(startCm = 0)
        press(Key.PageUp)
        assertEquals(5, offsetCm)
        press(Key.PageUp)
        assertEquals(9, offsetCm)
        press(Key.PageDown)
        assertEquals(5, offsetCm)
        assertEquals(listOf(5, 9, 5), saved)
    }

    private fun showSetupRightToLeft() {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                UiTheme {
                    RadarPositionStepContent(
                        offsetCm = offsetCm,
                        onOffsetChange = { offsetCm = it },
                        onOffsetCommit = { saved += offsetCm },
                        onContinue = {},
                    )
                }
            }
        }
    }

    /** Right-to-left, the far end is on the left, so the right arrow moves toward the left offsets. */
    @Test
    fun rightToLeftTheRightArrowStepsDown() {
        showSetupRightToLeft()
        press(Key.DirectionRight)
        assertEquals(-5, offsetCm)
        assertEquals(listOf(-5), saved)
    }

    @Test
    fun rightToLeftTheLeftArrowStepsUp() {
        showSetupRightToLeft()
        press(Key.DirectionLeft)
        assertEquals(5, offsetCm)
        press(Key.NumPadDirectionLeft)
        assertEquals(6, offsetCm)
        assertEquals(listOf(5, 6), saved)
    }

    @Test
    fun inSettingsOneStepFromCentredIsTheSmallestOffset() {
        showSettings(startCm = 0)
        adjust(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        assertEquals(-5, offsetCm)
        assertEquals("5\u00A0cm left", stateDescription())
        assertEquals(listOf(-5), saved)
    }
}
