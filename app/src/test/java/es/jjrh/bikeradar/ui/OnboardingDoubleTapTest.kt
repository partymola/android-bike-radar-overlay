// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.view.View
import android.view.ViewConfiguration
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeUp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ComposeTeardownDrain
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Setup with the system's animations off, where the next screen has settled
 * under the finger by the time of a double tap's second tap. A tap within the
 * platform's double-tap timeout (300 ms) of the last one, of setup appearing
 * or of its window regaining focus, or while it has none, must not land; a
 * tap past it does. Drags and scrolls starting in that window are dropped;
 * TalkBack and keys are not.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class OnboardingDoubleTapTest {

    @get:Rule(order = 0)
    val drain = ComposeTeardownDrain()

    @get:Rule(order = 1)
    val composeRule = createComposeRule(
        ComposeUiTestConfig(
            effectContext = object : MotionDurationScale {
                override val scaleFactor = 0f
            },
        ),
    )

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var finished = 0

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        assertEquals("the window these tests size", 300, ViewConfiguration.getDoubleTapTimeout())
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private lateinit var view: View
    private lateinit var inputModes: InputModeManager

    private fun showSetup() {
        composeRule.setContent {
            view = LocalView.current
            inputModes = LocalInputModeManager.current
            OnboardingScreen(navController = rememberNavController(), prefs = Prefs(app), onFinished = { finished += 1 })
        }
    }

    /**
     * Gives setup's window the focus or takes it away, as a dialog, a
     * permission prompt or another app does. Through the window's root, since
     * Robolectric moves no focus for a dialog of its own.
     */
    private fun focus(focused: Boolean) {
        composeRule.runOnUiThread {
            val root = view.rootView.parent
            root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType).invoke(root, focused)
        }
        composeRule.waitForIdle()
    }

    private fun leaveAndComeBack() {
        focus(false)
        focus(true)
    }

    /** One tap on the placed [text], [afterMs] from now, and no pause after it. */
    private fun tapAfter(text: String, afterMs: Long) {
        val spot = placed(text).single().boundsInRoot.center
        composeRule.mainClock.autoAdvance = false
        if (afterMs > 0) composeRule.mainClock.advanceTimeBy(afterMs, ignoreFrameDuration = true)
        composeRule.waitForIdle()
        composeRule.onRoot().performTouchInput {
            down(spot)
            up()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    private fun pause() {
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
    }

    /** A tap on the placed [text], then a rider's pause. */
    private fun tap(text: String) {
        composeRule.onNode(hasText(text) and SemanticsMatcher("is placed") { it.layoutInfo.isPlaced }).performClick()
        pause()
    }

    /** Opens setup and taps Continue [times] times, pausing like a rider before each. */
    private fun showAfterContinuing(times: Int) {
        showSetup()
        pause()
        repeat(times) { tap("Continue") }
    }

    /** Placed ones only: the pager keeps pages composed on either side of the one shown. */
    private fun placed(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }

    /**
     * Taps the middle of [on], then the same spot [gapMs] after lifting, once
     * [leaving] has gone and [under] lies under the finger.
     */
    private fun doubleTap(on: String, gapMs: Long, leaving: String, under: String) {
        composeRule.onNodeWithText(leaving).assertIsDisplayed()
        val spot = placed(on).single().boundsInRoot.center
        composeRule.mainClock.autoAdvance = false
        composeRule.onRoot().performTouchInput {
            down(spot)
            up()
        }
        composeRule.mainClock.advanceTimeBy(gapMs, ignoreFrameDuration = true)
        composeRule.waitForIdle()
        // Settled: what it left is gone and the next control is under the
        // finger, so only the guard can stop the second tap.
        assertTrue("$leaving is still placed after $gapMs ms", placed(leaving).isEmpty())
        assertTrue("no $under under the finger after $gapMs ms", placed(under).any { it.boundsInRoot.contains(spot) })
        composeRule.onRoot().performTouchInput {
            down(spot)
            up()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    private fun doubleTapContinue(gapMs: Long, leaving: String) = doubleTap(on = "Continue", gapMs = gapMs, leaving = leaving, under = "Continue")

    @Test
    fun aSecondTapJustInsideTheTimeoutStopsOnTheNextStep() {
        showAfterContinuing(times = 3)
        doubleTapContinue(gapMs = 280, leaving = "Pair your devices")
        composeRule.onNodeWithText("Where's your radar mounted?").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 3\u00a0OF\u00a05").assertIsDisplayed()
    }

    @Test
    fun aSecondTapJustPastTheTimeoutMovesOn() {
        showAfterContinuing(times = 3)
        doubleTapContinue(gapMs = 320, leaving = "Pair your devices")
        composeRule.onNodeWithText("Connect to Home Assistant").assertIsDisplayed()
    }

    /** The volume screen replaces the sound demo at once, Continue under Continue. */
    @Test
    fun aDoubleTapOnTheSoundDemosContinueStopsOnTheVolumeScreen() {
        showAfterContinuing(times = 0)
        doubleTapContinue(gapMs = 150, leaving = "What you'll hear")
        composeRule.onNodeWithText("Set the alert volume").assertIsDisplayed()
    }

    @Test
    fun aSecondTapPastTheTimeoutOnTheVolumeScreenMovesOn() {
        showAfterContinuing(times = 0)
        doubleTapContinue(gapMs = 320, leaving = "What you'll hear")
        composeRule.onNodeWithText("Grant permissions").assertIsDisplayed()
    }

    /** The steps replace the volume screen at once, Continue under Continue. */
    @Test
    fun aSecondTapJustInsideTheTimeoutOnTheVolumeScreenStopsOnTheFirstStep() {
        showAfterContinuing(times = 1)
        doubleTapContinue(gapMs = 280, leaving = "Set the alert volume")
        composeRule.onNodeWithText("Grant permissions").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 1\u00a0OF\u00a05").assertIsDisplayed()
    }

    @Test
    fun aSecondTapJustPastTheTimeoutOnTheVolumeScreenMovesOnFromTheFirstStep() {
        showAfterContinuing(times = 1)
        doubleTapContinue(gapMs = 320, leaving = "Set the alert volume")
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
    }

    /** "Go back" swaps the step back to its chooser on the same screen, an answer under the finger. */
    @Test
    fun aDoubleTapOnTheEBikeStepsGoBackStaysOnTheChooser() {
        showAfterContinuing(times = 5)
        tap("Not for me")
        tap("I have one")
        doubleTap(on = "Don't have a Bosch eBike? Go back", gapMs = 150, leaving = "Install Bosch Flow", under = "I have one")
        composeRule.onNodeWithText("I don't have one").assertIsDisplayed()
        assertTrue(placed("Install Bosch Flow").isEmpty())
        assertEquals(0, finished)
    }

    /** Only a tap that landed opens the window, so a third tap past it moves on. */
    @Test
    fun aThirdTapPastTheTimeoutOfTheFirstMovesOn() {
        showAfterContinuing(times = 3)
        val spot = placed("Continue").single().boundsInRoot.center
        composeRule.mainClock.autoAdvance = false
        for (gapMs in listOf(0L, 150L, 170L)) {
            composeRule.mainClock.advanceTimeBy(gapMs, ignoreFrameDuration = true)
            composeRule.waitForIdle()
            composeRule.onRoot().performTouchInput {
                down(spot)
                up()
            }
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Connect to Home Assistant").assertIsDisplayed()
    }

    /**
     * The dashcam picker is a screen of its own, so leaving it brings setup
     * back: its Cancel sits over the Pair step's Continue.
     */
    @Test
    fun aDoubleTapOnTheDashcamPickersCancelStopsOnThePairStep() {
        composeRule.setContent {
            val nav = rememberNavController()
            NavHost(navController = nav, startDestination = "onboarding") {
                composable("onboarding") {
                    OnboardingScreen(navController = nav, prefs = Prefs(app), onFinished = { finished += 1 })
                }
                composable("dashcam-picker?fromOnboarding={fromOnboarding}") {
                    UiTheme {
                        DashcamPickerContent(
                            devices = emptyList(),
                            selectedMac = null,
                            saveEnabled = false,
                            onSelect = {},
                            onOpenBluetoothSettings = {},
                            onCancel = { nav.popBackStack() },
                            onSave = {},
                            onBack = { nav.popBackStack() },
                        )
                    }
                }
            }
        }
        pause()
        repeat(3) { tap("Continue") }
        tap("Pick device")
        doubleTap(on = "Cancel", gapMs = 150, leaving = "Cancel", under = "Continue")
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 2\u00a0OF\u00a05").assertIsDisplayed()
    }

    /** The riding-aid notice's button was the first tap; this one lands as setup appears. */
    @Test
    fun aTapAsSetupAppearsDoesNotSkipTheSoundDemo() {
        showSetup()
        composeRule.onNodeWithText("Continue").performClick()
        pause()
        composeRule.onNodeWithText("What you'll hear").assertIsDisplayed()
        tap("Continue")
        composeRule.onNodeWithText("Set the alert volume").assertIsDisplayed()
    }

    @Test
    fun aTapJustInsideTheTimeoutAfterSetupAppearsIsSwallowed() {
        showSetup()
        tapAfter("Continue", afterMs = 250)
        composeRule.onNodeWithText("What you'll hear").assertIsDisplayed()
    }

    @Test
    fun aTapJustPastTheTimeoutAfterSetupAppearsGoesThrough() {
        showSetup()
        tapAfter("Continue", afterMs = 320)
        composeRule.onNodeWithText("Set the alert volume").assertIsDisplayed()
    }

    /** A double tap on a dialog's or a permission prompt's button can land its second tap as setup has the focus back. */
    @Test
    fun aTapAsSetupRegainsTheFocusIsSwallowed() {
        showAfterContinuing(times = 3)
        leaveAndComeBack()
        tapAfter("Continue", afterMs = 0)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 2\u00a0OF\u00a05").assertIsDisplayed()
    }

    /** Armed as soon as the focus goes, so a tap that arrives before the focus is back is swallowed too. */
    @Test
    fun aTapWhileSetupHasNoFocusIsSwallowed() {
        showAfterContinuing(times = 3)
        focus(false)
        tapAfter("Continue", afterMs = 1_000)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 2\u00a0OF\u00a05").assertIsDisplayed()
    }

    /** Only the first tap into an unfocused window is swallowed: it opens the usual window, and a tap past that lands. */
    @Test
    fun aTapPastTheTimeoutOfOneSwallowedWithoutFocusMovesOn() {
        showAfterContinuing(times = 3)
        focus(false)
        tapAfter("Continue", afterMs = 1_000)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        tapAfter("Continue", afterMs = 320)
        composeRule.onNodeWithText("Where's your radar mounted?").assertIsDisplayed()
    }

    @Test
    fun aTapInsideTheTimeoutOfOneSwallowedWithoutFocusIsSwallowed() {
        showAfterContinuing(times = 3)
        focus(false)
        tapAfter("Continue", afterMs = 1_000)
        tapAfter("Continue", afterMs = 150)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 2\u00a0OF\u00a05").assertIsDisplayed()
    }

    /** A tap swallowed without focus does not stand in for the window that regaining it opens. */
    @Test
    fun aTapAsSetupRegainsTheFocusIsSwallowedAfterOneSwallowedWithoutIt() {
        showAfterContinuing(times = 3)
        focus(false)
        tapAfter("Continue", afterMs = 1_000)
        pause()
        focus(true)
        tapAfter("Continue", afterMs = 0)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 2\u00a0OF\u00a05").assertIsDisplayed()
    }

    @Test
    fun aTapJustInsideTheTimeoutAfterSetupRegainsTheFocusIsSwallowed() {
        showAfterContinuing(times = 3)
        leaveAndComeBack()
        tapAfter("Continue", afterMs = 280)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onNodeWithText("STEP 2\u00a0OF\u00a05").assertIsDisplayed()
    }

    @Test
    fun aTapPastTheTimeoutAfterSetupRegainsTheFocusMovesOn() {
        showAfterContinuing(times = 3)
        leaveAndComeBack()
        tapAfter("Continue", afterMs = 320)
        composeRule.onNodeWithText("Where's your radar mounted?").assertIsDisplayed()
    }

    /** TalkBack acts through semantics, which the guard leaves alone. */
    @Test
    fun anAccessibilityClickAsSetupAppearsGoesThrough() {
        showSetup()
        composeRule.onNodeWithText("Continue").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Set the alert volume").assertIsDisplayed()
    }

    /** A keyboard's Enter on a focused button is a key event, which the guard leaves alone. */
    @Test
    fun aKeyboardEnterAsSetupAppearsGoesThrough() {
        showSetup()
        composeRule.runOnUiThread { inputModes.requestInputMode(InputMode.Keyboard) }
        val button = composeRule.onNodeWithText("Continue")
        button.performSemanticsAction(SemanticsActions.RequestFocus)
        button.performKeyInput { pressKey(Key.Enter) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Set the alert volume").assertIsDisplayed()
    }

    /** A drag that starts inside the window is dropped whole, so the slider stays where it was. */
    @Test
    fun aDragStraightAfterATapDoesNotMoveTheSlider() {
        showAfterContinuing(times = 3)
        tapAfter("Continue", afterMs = 0)
        dragTheSlider()
        slider().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Centred"))
        pause()
        dragTheSlider()
        slider().assert(!SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Centred"))
    }

    private fun scrolled(): Float = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        .fetchSemanticsNodes().single { it.layoutInfo.isPlaced && it.boundsInRoot.left == 0f }
        .config[SemanticsProperties.VerticalScrollAxisRange].value()

    /** A scroll that starts inside the window is dropped too. */
    @Test
    fun aScrollStraightAfterATapDoesNotMoveTheStep() {
        showAfterContinuing(times = 2)
        tapAfter("Continue", afterMs = 0)
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        composeRule.onRoot().performTouchInput { swipeUp(startY = centerY, endY = centerY - 400f) }
        composeRule.waitForIdle()
        assertEquals(0f, scrolled())
        pause()
        composeRule.onRoot().performTouchInput { swipeUp(startY = centerY, endY = centerY - 400f) }
        composeRule.waitForIdle()
        assertTrue("the step did not scroll", scrolled() > 0f)
    }

    private fun showTheHomeAssistantField(): SemanticsNodeInteraction {
        showAfterContinuing(times = 5)
        tap("I use Home Assistant")
        val field = composeRule.onAllNodes(hasSetTextAction())[0]
        field.performTextReplacement("alpha beta")
        pause()
        return field
    }

    private fun SemanticsNodeInteraction.selection() = fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

    /**
     * The trade made for the guard: a double tap in a text field no longer
     * selects a word. A long press still does; Robolectric cannot show it, as
     * its selection magnifier has no surface. For the same reason, without the
     * guard this run fails in the magnifier, not on the assertion.
     */
    @Test
    fun aDoubleTapInAHomeAssistantFieldSelectsNoWord() {
        val field = showTheHomeAssistantField()
        field.performTouchInput { doubleClick(centerLeft + Offset(60f, 0f)) }
        composeRule.waitForIdle()
        assertTrue("a word was selected: ${field.selection()}", field.selection().collapsed)
    }

    /** Only a tap opens the window: a drag is never half of a double tap. */
    @Test
    fun aTapStraightAfterDraggingTheSliderGoesThrough() {
        showAfterContinuing(times = 4)
        dragTheSlider()
        slider().assert(!SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Centred"))
        composeRule.onNode(hasText("Continue") and SemanticsMatcher("is placed") { it.layoutInfo.isPlaced }).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Connect to Home Assistant").assertIsDisplayed()
    }

    private fun slider() = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))

    /** A drag from the slider's middle toward its right end. */
    private fun dragTheSlider() {
        slider().performTouchInput {
            down(center)
            moveBy(Offset(100f, 0f))
            moveBy(Offset(100f, 0f))
            up()
        }
        composeRule.waitForIdle()
    }
}
