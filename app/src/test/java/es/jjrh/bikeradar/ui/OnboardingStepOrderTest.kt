// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.accessibleText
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
 * Setup's five steps come in this order, each under its own mark, and the
 * quickest way off each one leads to the next. Held as the titles and marks a
 * rider sees, so a reordered pager or a mark left behind fails here.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class OnboardingStepOrderTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var finished = 0

    private data class Step(val title: String, val mark: String)

    private val permissions = Step("Grant permissions", "STEP 1\u00a0OF\u00a05")
    private val pair = Step("Pair your devices", "STEP 2\u00a0OF\u00a05")
    private val radarPosition = Step("Where's your radar mounted?", "STEP 3\u00a0OF\u00a05")
    private val homeAssistant = Step("Connect to Home Assistant", "STEP 4\u00a0OF\u00a05")
    private val eBike = Step("Your eBike status", "LAST STEP")

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    /** Opens setup past the sound demo and the volume, on its first step. */
    private fun show(restore: StateRestorationTester? = null) {
        val prefs = Prefs(app)
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            OnboardingScreen(navController = rememberNavController(), prefs = prefs, onFinished = { finished += 1 })
        }
        if (restore != null) restore.setContent(content) else composeRule.setContent(content)
        pause()
        tap("Continue")
        tap("Continue")
        assertOn(permissions)
    }

    /** A rider's pause: setup ignores a tap too soon after it appears or after the last tap. */
    private fun pause() {
        composeRule.mainClock.advanceTimeBy(PAUSE_MS)
        composeRule.waitForIdle()
    }

    private fun tap(text: String) {
        composeRule.onNodeWithText(text).performClick()
        pause()
    }

    private fun back() {
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        pause()
    }

    private fun assertOn(step: Step, left: Step? = null) {
        composeRule.onNodeWithText(step.title).assertIsDisplayed()
        composeRule.onNodeWithText(step.mark).assertIsDisplayed()
        if (left != null) composeRule.onNodeWithText(left.title).assertDoesNotExist()
    }

    /** Each step's quickest way on: Home Assistant's "Not for me" in one tap. */
    private fun walkToTheEBikeStep() {
        tap("Continue")
        assertOn(pair, left = permissions)
        tap("Continue")
        assertOn(radarPosition, left = pair)
        tap("Continue")
        assertOn(homeAssistant, left = radarPosition)
        tap("Not for me")
        assertOn(eBike, left = homeAssistant)
    }

    @Test
    fun theStepsComeInOrderAndOnlyTheLastOneEndsSetup() {
        show()
        walkToTheEBikeStep()
        assertEquals(0, finished)
        tap("I don't have one")
        assertEquals(1, finished)
    }

    @Test
    fun backFromTheEBikeStepReturnsToHomeAssistantAsSkipped() {
        show()
        walkToTheEBikeStep()
        back()
        assertOn(homeAssistant, left = eBike)
        composeRule.onNodeWithText("Skipped").assertIsDisplayed()
        tap("Continue")
        assertOn(eBike, left = homeAssistant)
        assertEquals(0, finished)
    }

    @Test
    fun aRotationOnTheHomeAssistantStepKeepsTheRiderThere() {
        val restore = StateRestorationTester(composeRule)
        show(restore)
        tap("Continue")
        tap("Continue")
        tap("Continue")
        assertOn(homeAssistant)
        restore.emulateSavedInstanceStateRestore()
        assertOn(homeAssistant)
        // Setup appears again, so the guard swallows a tap straight away and
        // lets one through after a pause.
        composeRule.onNodeWithText("Not for me").performClick()
        composeRule.waitForIdle()
        assertOn(homeAssistant)
        pause()
        tap("Not for me")
        assertOn(eBike, left = homeAssistant)
    }

    private fun token() = composeRule.onNode(hasContentDescription("Long-lived access token") and hasSetTextAction())

    private fun showToken() {
        token().performScrollTo()
        composeRule.onNodeWithContentDescription("Show token").performClick()
        pause()
    }

    /** On the Home Assistant step with a token typed and showing. */
    private fun typeAndShowAToken() {
        show()
        repeat(3) { tap("Continue") }
        tap("I use Home Assistant")
        token().performTextReplacement("typed")
        showToken()
        assertEquals("typed", accessibleText(token()))
    }

    private fun assertTokenKeptButHidden() {
        assertOn(homeAssistant)
        assertEquals("•••••", accessibleText(token()))
        showToken()
        assertEquals("typed", accessibleText(token()))
    }

    @Test
    fun aTypedTokenIsKeptButHiddenOnComingBackFromTheNextStep() {
        typeAndShowAToken()
        tap("Skip for now")
        assertOn(eBike)
        back()
        assertTokenKeptButHidden()
    }

    @Test
    fun aTypedTokenIsKeptButHiddenOnReturningFromTheStepBefore() {
        typeAndShowAToken()
        back()
        assertOn(radarPosition)
        // The step left stays composed while its field has focus, with a
        // Continue of its own off screen.
        composeRule.onAllNodesWithText("Continue").filterToOne(isEnabled()).performClick()
        pause()
        assertTokenKeptButHidden()
    }

    /**
     * The next step's Continue slides in under the finger, so a quick second
     * tap on the same spot would otherwise reach it and skip that step.
     */
    @Test
    fun aDoubleTapOnContinueStopsOnTheNextStep() {
        show()
        val leaving = composeRule.onNodeWithText("Continue").fetchSemanticsNode()
        val spot = leaving.boundsInRoot.center
        composeRule.mainClock.autoAdvance = false
        composeRule.onRoot().performTouchInput { click(spot) }
        var elapsed = 0L
        while (elapsed < DOUBLE_TAP_GAP_MS) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            elapsed += FRAME_MS
        }
        val underTheFinger = composeRule.onAllNodesWithText("Continue").fetchSemanticsNodes()
            .filter { it.id != leaving.id && it.boundsInRoot.contains(spot) }
        assertTrue("no other Continue under the finger after $DOUBLE_TAP_GAP_MS ms", underTheFinger.isNotEmpty())
        composeRule.onRoot().performTouchInput { click(spot) }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertOn(pair, left = permissions)
    }

    /**
     * A step sliding out is still composed, and its Continue can still be
     * activated (TalkBack acts through semantics, under any touch guard). It
     * must lead to the step after it whatever page the pager has reached.
     */
    @Test
    fun aContinueFromAStepSlidingOutLeadsToTheStepAfterIt() {
        show()
        tap("Continue")
        tap("Continue")
        assertOn(radarPosition)
        fun titleLeft() = composeRule.onAllNodesWithText(radarPosition.title).fetchSemanticsNodes().singleOrNull()?.positionInRoot?.x
        val start = titleLeft()!!
        val width = composeRule.activity.window.decorView.width
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithText("Continue").performSemanticsAction(SemanticsActions.OnClick)
        // Past half way the pager's current page is already the next step.
        val trail = mutableListOf<Float?>()
        while (trail.size < 120) {
            val x = titleLeft()
            trail += x
            if (x == null || start - x >= width * 0.6f) break
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        assertTrue("the step never slid past half way: $trail", trail.last() != null && start - trail.last()!! >= width * 0.6f)
        composeRule.onNodeWithText("Continue").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertOn(homeAssistant, left = radarPosition)
    }

    private companion object {
        const val FRAME_MS = 16L
        const val DOUBLE_TAP_GAP_MS = 150L
        const val PAUSE_MS = 1_000L
    }
}
