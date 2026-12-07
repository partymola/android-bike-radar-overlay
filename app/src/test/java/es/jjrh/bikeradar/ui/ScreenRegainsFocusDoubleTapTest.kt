// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.os.Looper
import android.view.View
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RadarLightMode
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Gives a window the focus or takes it away, as a dialog, a permission prompt
 * or another app does, through the window's root: Robolectric moves no focus
 * for a dialog of its own.
 */
private fun windowFocus(decorView: View, focused: Boolean) {
    val root = decorView.rootView.parent
    root.javaClass.getMethod("windowFocusChanged", Boolean::class.javaPrimitiveType).invoke(root, focused)
    shadowOf(Looper.getMainLooper()).idle()
}

/**
 * The window beneath a dialog gets the focus back when the dialog closes, and
 * the second tap of the double tap that closed it lands there. Each test holds
 * the clock from the focus coming back and touches a spot whose control is
 * checked to be under the finger first: inside the platform's 300 ms
 * double-tap timeout the touch does nothing, past it the control acts. The
 * focus goes a rider's pause before it comes back, so only its return arms.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
class ScreenRegainsFocusDoubleTapTest :
    LeaveOnceHarness({
        safetyNoticeAcknowledged = true
        firstRunComplete = true
        serviceEnabled = false
        radarLightAutoModeEnabled = true
        radarLightNightMode = RadarLightMode.SOLID
        dashcamOwnership = DashcamOwnership.NO
    }) {

    private val inDialog = hasAnyAncestor(isDialog())

    private fun dialogShown() = compose.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()

    private fun focus(focused: Boolean) = compose.runOnUiThread { windowFocus(compose.activity.window.decorView, focused) }

    private fun openLights() {
        tap("Settings", scroll = false)
        tap("Light auto-mode")
    }

    /** Where [text]'s control sits, while nothing covers it. */
    private fun spotOf(text: String): Offset = control(text).fetchSemanticsNode().boundsInRoot.center

    /**
     * Opens the Night mode picker, which takes the focus, and after a rider's
     * pause picks [option], which closes it, then gives the screen the focus
     * back. The clock is held from the pick.
     */
    private fun pickAndComeBack(option: String) {
        tap("Night mode")
        assertTrue("the picker must be open, or nothing closes it", dialogShown())
        focus(false)
        pause()
        compose.mainClock.autoAdvance = false
        compose.onNode(hasText(option) and inDialog and hasClickAction()).performClick()
        repeat(5) { if (dialogShown()) compose.mainClock.advanceTimeByFrame() }
        assertFalse("the pick must close the picker", dialogShown())
        focus(true)
    }

    /** A touch at [spot], [afterMs] after the focus came back, once [text]'s control is under it. */
    private fun touchAfter(afterMs: Long, spot: Offset, text: String) {
        compose.mainClock.advanceTimeBy(afterMs)
        assertTrue(
            "no $text under the finger, so this tap could not act",
            control(text).fetchSemanticsNode().boundsInRoot.contains(spot),
        )
        compose.onRoot().performTouchInput {
            down(spot)
            up()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    private fun touchTheNightModeRowAfterPickingNightFlash(afterMs: Long) {
        openLights()
        val row = spotOf("Night mode")
        pickAndComeBack("Night flash")
        touchAfter(afterMs, row, "Night mode")
    }

    @Test
    fun aTapOnTheRowBeneathJustAfterThePickerClosesLeavesItClosed() {
        touchTheNightModeRowAfterPickingNightFlash(afterMs = 240)
        assertFalse("the tap reopened the picker", dialogShown())
        assertEquals(RadarLightMode.NIGHT_FLASH, Prefs(app).radarLightNightMode)
    }

    @Test
    fun aTapOnTheRowBeneathPastTheTimeoutReopensThePicker() {
        touchTheNightModeRowAfterPickingNightFlash(afterMs = 320)
        assertTrue(dialogShown())
    }

    private fun touchTheDashcamRowAfterPickingOff(afterMs: Long) {
        openLights()
        val row = spotOf("Dashcam light")
        pickAndComeBack("Off")
        touchAfter(afterMs, row, "Dashcam light")
    }

    @Test
    fun aTapOnALinkBeneathJustAfterThePickerClosesStaysOnTheScreen() {
        touchTheDashcamRowAfterPickingOff(afterMs = 240)
        assertEquals("Light auto-mode", screen())
        assertEquals(RadarLightMode.OFF, Prefs(app).radarLightNightMode)
    }

    @Test
    fun aTapOnALinkBeneathPastTheTimeoutOpensIt() {
        touchTheDashcamRowAfterPickingOff(afterMs = 320)
        assertEquals("Dashcam", screen())
    }

    /** Settings loses the focus to another window and, a rider's pause later, gets it back with the clock held. */
    private fun settingsComesBack() {
        tap("Settings", scroll = false)
        focus(false)
        pause()
        compose.mainClock.autoAdvance = false
        focus(true)
    }

    @Test
    fun aTapJustAfterTheFocusComesBackIsIgnored() {
        settingsComesBack()
        touchAfter(240, spotOf("Alerts"), "Alerts")
        assertEquals("Settings", screen())
    }

    @Test
    fun aTapPastTheTimeoutAfterTheFocusComesBackLands() {
        settingsComesBack()
        touchAfter(320, spotOf("Alerts"), "Alerts")
        assertEquals("Alerts", screen())
    }

    /** TalkBack acts through semantics, which the guard leaves alone, at the moment a touch is ignored. */
    @Test
    fun anAccessibilityClickAsTheFocusComesBackGoesThrough() {
        settingsComesBack()
        val spot = spotOf("Alerts")
        compose.onRoot().performTouchInput {
            down(spot)
            up()
        }
        compose.mainClock.advanceTimeBy(100)
        assertEquals("a touch this early must be ignored, or this tests nothing", "Settings", screen())
        control("Alerts").performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("Alerts", screen())
    }
}

/**
 * A navigation and a focus gain close together: the focus gain holds touches
 * for its own timeout, not for what is left of the navigation's. Animations
 * off, so no fade holds the tap instead.
 */
@RunWith(AndroidJUnit4::class)
class ScreenRegainsFocusAfterNavigatingTest :
    LeaveOnceHarness(
        {
            safetyNoticeAcknowledged = true
            firstRunComplete = true
            serviceEnabled = false
        },
        ComposeUiTestConfig(
            effectContext = object : MotionDurationScale {
                override val scaleFactor = 0f
            },
        ),
    ) {

    /** Opens Alerts from Settings, optionally gives the focus back 200 ms later, and taps Back 400 ms after opening. */
    private fun tapBackInAlerts(regainFocusAt200Ms: Boolean): String {
        tap("Settings", scroll = false)
        control("Alerts").performScrollTo()
        compose.runOnUiThread { windowFocus(compose.activity.window.decorView, false) }
        pause()
        compose.mainClock.autoAdvance = false
        control("Alerts").performClick()
        compose.mainClock.advanceTimeBy(200)
        if (regainFocusAt200Ms) compose.runOnUiThread { windowFocus(compose.activity.window.decorView, true) }
        compose.mainClock.advanceTimeBy(200)
        assertEquals("Alerts must have replaced Settings, or Back is not under the finger", "Alerts", screen())
        val spot = back().fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput {
            down(spot)
            up()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        return screen()
    }

    @Test
    fun aTapPastTheNavigationsTimeoutButInsideTheFocusGainsIsIgnored() {
        assertEquals("Alerts", tapBackInAlerts(regainFocusAt200Ms = true))
    }

    /** The same tap with no focus gain lands, so the one above can fail. */
    @Test
    fun aTapPastTheNavigationsTimeoutLands() {
        assertEquals("Settings", tapBackInAlerts(regainFocusAt200Ms = false))
    }
}

/**
 * A keyboard's Enter is a key event, which the guard leaves alone at the moment
 * the focus comes back. A graph wired as the app's is, as the real activity
 * gives a test no handle on its input mode.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ScreenRegainsFocusKeyTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun aKeyboardEnterAsTheFocusComesBackGoesThrough() {
        lateinit var view: View
        lateinit var inputModes: InputModeManager
        var pressed = 0
        composeRule.setContent {
            view = LocalView.current
            inputModes = LocalInputModeManager.current
            val nav = rememberNavController()
            NavHost(navController = nav, startDestination = "only", modifier = Modifier.settledTapsOnly(nav, rememberArriving(nav))) {
                composable("only") { TextButton(onClick = { pressed++ }) { Text("Go") } }
            }
        }
        val go = composeRule.onNode(hasText("Go") and hasClickAction())
        composeRule.runOnUiThread { windowFocus(view, false) }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { windowFocus(view, true) }
        go.performClick()
        assertEquals("a tap this early must be ignored, or this tests nothing", 0, pressed)
        composeRule.runOnUiThread { inputModes.requestInputMode(InputMode.Keyboard) }
        go.performSemanticsAction(SemanticsActions.RequestFocus)
        go.performKeyInput { pressKey(Key.Enter) }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(1, pressed)
    }
}
