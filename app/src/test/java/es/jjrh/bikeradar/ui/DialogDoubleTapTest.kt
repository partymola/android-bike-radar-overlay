// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RadarLightMode
import es.jjrh.bikeradar.access.RadarGrant
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowDialog

/**
 * A dialog is a window of its own, outside the navigation graph's touch guard,
 * so the second tap of the double tap that opened it lands on whatever is under
 * the finger in it, or outside it. Each test opens a real dialog with the clock
 * held and taps a set time after the dialog first shows: inside the platform's
 * 300 ms double-tap timeout the tap does nothing, past it the tap lands, and
 * TalkBack and a key press go through at once.
 */
@RunWith(RobolectricTestRunner::class)
class DialogDoubleTapTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs
    private var revoked: String? = null

    // The platform's double-tap timeout is 300 ms: one tap well inside it, one just past it.
    private val insideTheTimeoutMs = 240L
    private val pastTheTimeoutMs = 320L

    private val inDialog = hasAnyAncestor(isDialog())
    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        prefs = Prefs(app)
    }

    @After
    fun tearDown() {
        prefs.radarLightAutoModeEnabled = false
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun dialogShown() = composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()

    /** Runs [open] with the clock held, then steps a frame at a time until the dialog shows. */
    private fun openHoldingTheClock(open: () -> Unit) {
        composeRule.mainClock.autoAdvance = false
        open()
        repeat(10) {
            if (dialogShown()) return
            composeRule.mainClock.advanceTimeByFrame()
        }
        fail("no dialog opened")
    }

    private fun openTheNightModePicker() {
        prefs.radarLightAutoModeEnabled = true
        prefs.radarLightNightMode = RadarLightMode.OFF
        composeRule.setContent { SettingsLights(navController = rememberNavController(), prefs = prefs) }
        val row = composeRule.onNode(hasText("Night mode") and hasClickAction()).performScrollTo()
        openHoldingTheClock { row.performClick() }
    }

    private fun nightFlash() = composeRule.onNode(isRadio and inDialog and hasText("Night flash"))

    private fun openTheRevokeQuestion() {
        val grant = RadarGrant("com.example.trailbuddy", "aa11", "Trail Buddy", 0L, 0L, read = true, control = false)
        composeRule.setContent {
            UiTheme { SettingsRadarAccessContent(grants = listOf(grant), onRevoke = { revoked = it }, onBack = {}) }
        }
        val bin = composeRule.onNodeWithContentDescription("Stop sharing with Trail Buddy")
        openHoldingTheClock { bin.performClick() }
    }

    private fun stopSharing() = composeRule.onNode(hasText("Stop sharing") and inDialog and hasClickAction())

    /**
     * A tap above and to the left of the dialog, in its window's coordinates,
     * sent to that window as the platform sends one. The window, not Compose,
     * closes the dialog on a tap outside it, and the test rule can only tap
     * inside the dialog's content.
     */
    private fun tapOutsideTheDialog() {
        val decor = ShadowDialog.getLatestDialog().window!!.decorView
        composeRule.runOnUiThread {
            val at = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(at, at, action, -40f, -40f, 0)
                decor.dispatchTouchEvent(event)
                event.recycle()
            }
        }
    }

    /** Lets the clock run until everything settles. */
    private fun settle() {
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    @Test
    fun aTapOnAModeAsThePickerOpensChoosesNothing() {
        openTheNightModePicker()
        composeRule.mainClock.advanceTimeBy(insideTheTimeoutMs)
        nightFlash().performClick()
        settle()
        assertEquals(RadarLightMode.OFF, prefs.radarLightNightMode)
        assertTrue("the picker must still be open", dialogShown())
    }

    @Test
    fun aTapOnAModePastTheDoubleTapTimeoutChoosesIt() {
        openTheNightModePicker()
        composeRule.mainClock.advanceTimeBy(pastTheTimeoutMs)
        nightFlash().performClick()
        settle()
        assertEquals(RadarLightMode.NIGHT_FLASH, prefs.radarLightNightMode)
        assertFalse("choosing closes the picker", dialogShown())
    }

    @Test
    fun aTapOutsideThePickerAsItOpensLeavesItOpen() {
        openTheNightModePicker()
        composeRule.mainClock.advanceTimeBy(insideTheTimeoutMs)
        tapOutsideTheDialog()
        settle()
        assertTrue("the picker must still be open", dialogShown())
    }

    @Test
    fun aTapOutsideThePickerPastTheDoubleTapTimeoutClosesIt() {
        openTheNightModePicker()
        composeRule.mainClock.advanceTimeBy(pastTheTimeoutMs)
        tapOutsideTheDialog()
        settle()
        assertFalse("a tap outside closes the picker", dialogShown())
        assertEquals(RadarLightMode.OFF, prefs.radarLightNightMode)
    }

    /** TalkBack acts through semantics, which the guard leaves alone. */
    @Test
    fun anAccessibilityClickOnAModeAsThePickerOpensChoosesIt() {
        openTheNightModePicker()
        nightFlash().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals(RadarLightMode.NIGHT_FLASH, prefs.radarLightNightMode)
    }

    @Test
    fun aTapOnTheConfirmButtonAsTheQuestionOpensRevokesNothing() {
        openTheRevokeQuestion()
        composeRule.mainClock.advanceTimeBy(insideTheTimeoutMs)
        stopSharing().performClick()
        settle()
        assertNull(revoked)
        assertTrue("the question must still be open", dialogShown())
    }

    @Test
    fun aTapOnTheConfirmButtonPastTheDoubleTapTimeoutRevokes() {
        openTheRevokeQuestion()
        composeRule.mainClock.advanceTimeBy(pastTheTimeoutMs)
        stopSharing().performClick()
        settle()
        assertEquals("com.example.trailbuddy", revoked)
    }

    @Test
    fun anAccessibilityClickOnTheConfirmButtonAsTheQuestionOpensRevokes() {
        openTheRevokeQuestion()
        stopSharing().performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals("com.example.trailbuddy", revoked)
    }

    /**
     * A keyboard's Enter on a focused button goes through at once. The dialog is
     * a window with its own input mode, so the title hands the test that one.
     */
    @Test
    fun anEnterPressOnTheConfirmButtonAsTheDialogOpensGoesThrough() {
        lateinit var inputModes: InputModeManager
        var confirmed = 0
        openHoldingTheClock {
            composeRule.setContent {
                SettledAlertDialog(
                    onDismissRequest = {},
                    confirmButton = { TextButton(onClick = { confirmed++ }) { Text("Confirm") } },
                    title = {
                        inputModes = LocalInputModeManager.current
                        Text("Question")
                    },
                )
            }
        }
        val confirm = composeRule.onNode(hasText("Confirm") and hasClickAction())
        confirm.performClick()
        assertEquals("a tap this early must be ignored, or this tests nothing", 0, confirmed)
        composeRule.runOnUiThread { inputModes.requestInputMode(InputMode.Keyboard) }
        confirm.performSemanticsAction(SemanticsActions.RequestFocus)
        confirm.performKeyInput { pressKey(Key.Enter) }
        settle()
        assertEquals(1, confirmed)
    }
}
