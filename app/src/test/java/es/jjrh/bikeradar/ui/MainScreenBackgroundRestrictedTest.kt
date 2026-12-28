// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.ActivityManager
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode

/** The home screen reads Android's background restriction, shows the row,
 *  and its button opens App info. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainScreenBackgroundRestrictedTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    private class FakeOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private val owner = FakeOwner()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        prefs = Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
            pausedUntilEpochMs = 0L
        }
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val radar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(radar).setName("RearVue8")
        shadowOf(adapter).setBondedDevices(setOf(radar))
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun grantAll() = shadowOf(app).grantPermissions(
        android.Manifest.permission.BLUETOOTH_SCAN,
        android.Manifest.permission.BLUETOOTH_CONNECT,
        android.Manifest.permission.POST_NOTIFICATIONS,
    )

    private fun restrict(on: Boolean) = shadowOf(app.getSystemService(ActivityManager::class.java)).setBackgroundRestricted(on)

    private fun show() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MainScreen(navController = rememberNavController(), prefs = prefs)
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    private fun leaveAndReturn(whileAway: () -> Unit) {
        composeRule.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        whileAway()
        composeRule.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }

    @Test
    fun theRowGoesOnReturnFromAppInfoWithTheRestrictionLifted() {
        grantAll()
        restrict(true)
        show()
        composeRule.onNodeWithText(LINE).assertExists()

        leaveAndReturn { restrict(false) }

        composeRule.onNodeWithText(LINE).assertDoesNotExist()
        composeRule.onNodeWithText("Waiting for radar").assertExists()
    }

    @Test
    fun theRowAppearsOnReturnWithTheRestrictionSet() {
        grantAll()
        restrict(false)
        show()
        composeRule.onNodeWithText(LINE).assertDoesNotExist()

        leaveAndReturn { restrict(true) }

        composeRule.onNodeWithText(LINE).assertExists()
    }

    @Test
    fun aRiderWhoStoppedScanningGetsNoRow() {
        grantAll()
        prefs.serviceEnabled = false
        restrict(true)
        show()
        // The status card's headline and the radar row.
        composeRule.onAllNodesWithText("Scanning stopped").assertCountEquals(2)
        composeRule.onNodeWithText(LINE).assertDoesNotExist()
    }

    @Test
    fun withoutNearbyDevicesThePermissionCardShowsAndNoRow() {
        restrict(true)
        show()
        composeRule.onNodeWithText("Permissions needed").assertExists()
        composeRule.onNodeWithText(LINE).assertDoesNotExist()
    }

    @Test
    fun theButtonOpensThisAppsAppInfo() {
        grantAll()
        restrict(true)
        show()
        assertNull("nothing opened before the tap", shadowOf(app).nextStartedActivity)

        composeRule.onNodeWithText("Open App info").performClick()

        val intent = shadowOf(app).nextStartedActivity
        assertEquals("android.settings.APPLICATION_DETAILS_SETTINGS", intent?.action)
        assertEquals("package:es.jjrh.bikeradar", intent?.dataString)
    }

    @Test
    fun theButtonIsAFullHeightButton() {
        grantAll()
        restrict(true)
        show()
        val button = composeRule.onNodeWithText("Open App info")
        button.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        button.assertHeightIsAtLeast(48.dp)
    }

    private companion object {
        const val LINE = "Android's battery setting for Bike Radar can stop its alerts mid-ride"
    }
}
