// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.provider.Settings
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * The real picker in a NavHost with its fade on: a second tap while it fades
 * out must not leave the screen it returned to as well. The NavHost has no
 * `settledTapsOnly`, so these isolate the picker's own `dropUnlessResumed`.
 */
@RunWith(AndroidJUnit4::class)
class DashcamPickerDoubleTapTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var nav: NavHostController
    private lateinit var back: OnBackPressedDispatcher

    /** Opens the picker over setup, and leaves it [fadeMs] into its fade-in, or settled. */
    private fun showThePicker(fadeMs: Long? = null) {
        val prefs = Prefs(app)
        prefs.dashcamMac = "AA:BB:CC:DD:EE:22"
        composeRule.setContent {
            nav = rememberNavController()
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            NavHost(navController = nav, startDestination = "home") {
                composable("home") { Text("Home") }
                composable("setup") { Text("Setup") }
                composable("dashcam-picker") { DashcamPickerSheet(navController = nav, prefs = prefs, fromOnboarding = true) }
                composable("settings/permissions") { Text("Permissions") }
            }
        }
        composeRule.runOnUiThread { nav.navigate("setup") }
        composeRule.waitForIdle()
        if (fadeMs != null) composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { nav.navigate("dashcam-picker") }
        if (fadeMs != null) composeRule.mainClock.advanceTimeBy(fadeMs) else composeRule.waitForIdle()
    }

    private fun settle() {
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    private fun route() = nav.currentBackStackEntry?.destination?.route

    /** Two taps on [button], the second 100 ms into the picker's fade. */
    private fun doubleTap(button: SemanticsNodeInteraction) {
        composeRule.mainClock.autoAdvance = false
        button.performClick()
        composeRule.mainClock.advanceTimeBy(100)
        button.assertExists()
        button.performClick()
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
    }

    @Test
    fun aDoubleTapOnCancelReturnsOneScreen() {
        showThePicker()
        doubleTap(composeRule.onNodeWithText("Cancel"))
        assertEquals("setup", route())
    }

    @Test
    fun aDoubleTapOnBackReturnsOneScreen() {
        showThePicker()
        doubleTap(composeRule.onNodeWithContentDescription("Back"))
        assertEquals("setup", route())
    }

    /** With Nearby devices not granted, as here, the list asks for it. */
    @Test
    fun aDoubleTapOnThePermissionsCardOpensPermissionsOnce() {
        showThePicker()
        doubleTap(composeRule.onNodeWithText("Permissions needed"))
        assertEquals(listOf("home", "setup", "dashcam-picker", "settings/permissions"), nav.currentBackStack.value.mapNotNull { it.destination.route })
    }

    @Test
    fun aDoubleTapOnSaveReturnsOneScreen() {
        showThePicker()
        composeRule.onNodeWithText("None - I don't have one").performClick()
        composeRule.waitForIdle()
        doubleTap(composeRule.onNodeWithText("Save"))
        assertEquals("setup", route())
    }

    /** The cost of the guard: Cancel waits for the picker to finish fading in. */
    @Test
    fun cancelAsThePickerFadesInDoesNothing() {
        showThePicker(fadeMs = 100)
        composeRule.onNodeWithText("Cancel").performClick()
        settle()
        assertEquals("dashcam-picker", route())
    }

    @Test
    fun systemBackAsThePickerFadesInReturns() {
        showThePicker(fadeMs = 100)
        composeRule.runOnUiThread { back.onBackPressed() }
        settle()
        assertEquals("setup", route())
    }

    /**
     * Android pauses the picker once Bluetooth settings comes up, and a tap
     * that lands after that, as the second of a double tap can, opens nothing
     * more.
     */
    @Test
    fun aTapAfterBluetoothSettingsHasComeUpOpensNothingMore() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.RESUMED
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                DashcamPickerSheet(navController = rememberNavController(), prefs = Prefs(app), fromOnboarding = true)
            }
        }
        val opener = composeRule.onNode(hasText("Pair a new device in Android Settings") or hasText("Bluetooth is off"))
        opener.performClick()
        composeRule.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
        opener.performClick()
        composeRule.waitForIdle()
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(app).nextStartedActivity?.action)
        assertNull("Bluetooth settings opened twice", shadowOf(app).nextStartedActivity)
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }
}
