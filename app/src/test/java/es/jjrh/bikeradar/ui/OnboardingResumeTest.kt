// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Setup closed part-way (swiped away, force-stopped, the phone restarted)
 * reopens on the screen the rider left. Android's saved state is gone then,
 * unlike on a rotation, so a relaunch here composes setup from nothing.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class OnboardingResumeTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var launch by mutableIntStateOf(0)

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(*NEARBY)
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun open() {
        composeRule.setContent {
            key(launch) {
                OnboardingScreen(navController = rememberNavController(), prefs = Prefs(app), onFinished = {})
            }
        }
        pause()
    }

    private fun relaunch() {
        composeRule.runOnUiThread { launch++ }
        // Composed first, or the pause runs out before setup is there.
        composeRule.waitForIdle()
        pause()
    }

    /** A rider's pause: setup ignores a tap too soon after it appears or after the last tap. */
    private fun pause() {
        composeRule.mainClock.advanceTimeBy(1_000L)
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

    private fun assertOn(title: String) {
        composeRule.onNodeWithText(title).assertIsDisplayed()
    }

    @Test
    fun aRelaunchReopensOnTheScreenTheRiderLeft() {
        open()
        assertOn("What you'll hear")
        for (title in listOf("Set the alert volume", "Grant permissions", "Pair your devices", "Where's your radar mounted?", "Connect to Home Assistant")) {
            tap("Continue")
            assertOn(title)
            relaunch()
            assertOn(title)
        }
        tap("Not for me")
        assertOn("Your eBike status")
        relaunch()
        assertOn("Your eBike status")
    }

    @Test
    fun backStillWalksTheWholeWayAfterARelaunch() {
        open()
        repeat(3) { tap("Continue") }
        assertOn("Pair your devices")
        relaunch()
        back()
        assertOn("Grant permissions")
        back()
        assertOn("Set the alert volume")
        back()
        assertOn("What you'll hear")
    }

    @Test
    fun aRelaunchAfterBackReopensOnTheScreenBackLedTo() {
        open()
        repeat(3) { tap("Continue") }
        back()
        back()
        assertOn("Set the alert volume")
        relaunch()
        assertOn("Set the alert volume")
        back()
        relaunch()
        assertOn("What you'll hear")
    }

    /** Android can take a grant back between launches, and Continue on that step waits for it. */
    @Test
    fun aRelaunchWithoutNearbyDevicesReopensOnPermissions() {
        open()
        repeat(4) { tap("Continue") }
        assertOn("Where's your radar mounted?")
        shadowOf(app).denyPermissions(*NEARBY)
        relaunch()
        assertOn("Grant permissions")
    }

    @Test
    fun aRelaunchWithoutNearbyDevicesStaysOnAScreenBeforePermissions() {
        shadowOf(app).denyPermissions(*NEARBY)
        open()
        tap("Continue")
        relaunch()
        assertOn("Set the alert volume")
    }

    @Test
    fun thePlaceIsKeptOutsideTheSettingsFileTheBackupCarries() {
        open()
        repeat(2) { tap("Continue") }
        fun stored(file: String) = app.getSharedPreferences(file, Context.MODE_PRIVATE).all
        assertEquals(2, stored("bike_radar_learned")["setup_screen"])
        assertFalse(stored("bike_radar_prefs").containsKey("setup_screen"))
    }

    private companion object {
        val NEARBY = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    }
}
