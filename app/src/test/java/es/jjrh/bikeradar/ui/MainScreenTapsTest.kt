// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.provider.Settings
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.AttentionItem
import es.jjrh.bikeradar.AttentionKind
import es.jjrh.bikeradar.AttentionStore
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/** What a tap on the real home screen does. */
@RunWith(AndroidJUnit4::class)
class MainScreenTapsTest {

    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs
    private lateinit var nav: NavHostController
    private val adapter get() = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val attention get() = AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE))

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        prefs = Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
            pausedUntilEpochMs = 0L
            dashcamOwnership = DashcamOwnership.NO
        }
        shadowOf(adapter).setEnabled(true)
        val radar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(radar).setName("RearVue8")
        shadowOf(adapter).setBondedDevices(setOf(radar))
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        RadarStateBus.clear()
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun show() {
        compose.setContent {
            nav = rememberNavController()
            NavHost(navController = nav, startDestination = "main") {
                composable("main") { MainScreen(navController = nav, prefs = prefs) }
                composable("settings") {}
                composable("settings/radar-device") {}
                composable("settings/ha") {}
            }
        }
        compose.waitForIdle()
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun aSystemRowOpensItsDevicesScreen() {
        show()
        compose.onNodeWithText("Rear radar").performClick()
        compose.waitForIdle()
        assertEquals("settings/radar-device", nav.currentDestination?.route)
        compose.runOnUiThread { nav.popBackStack() }
        compose.waitForIdle()
        tap("Home Assistant")
        assertEquals("settings/ha", nav.currentDestination?.route)
    }

    @Test
    fun resumeEndsThePause() {
        prefs.pausedUntilEpochMs = System.currentTimeMillis() + 600_000L
        show()
        compose.onNodeWithText("Resume").performClick()
        compose.waitForIdle()
        assertEquals(0L, Prefs(app).pausedUntilEpochMs)
    }

    @Test
    fun theBluetoothOffStripUnderAnotherCardOpensBluetoothSettings() {
        prefs.pausedUntilEpochMs = System.currentTimeMillis() + 600_000L
        shadowOf(adapter).setEnabled(false)
        show()
        tap("Tap to enable")
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(app).nextStartedActivity?.action)
    }

    @Test
    fun theCardThatSaysBluetoothIsOffHasNoStripUnderIt() {
        shadowOf(adapter).setEnabled(false)
        show()
        compose.onNodeWithText("Bluetooth is off").assertExists()
        compose.onNodeWithText("Tap to enable").assertDoesNotExist()
    }

    @Test
    fun havingNoDashcamIsStored() {
        prefs.dashcamOwnership = DashcamOwnership.UNANSWERED
        show()
        tap("I don't have one")
        assertEquals(DashcamOwnership.NO, Prefs(app).dashcamOwnership)
        assertEquals("main", nav.currentDestination?.route)
    }

    @Test
    fun settingUpADashcamIsStoredAndOpensSettings() {
        prefs.dashcamOwnership = DashcamOwnership.UNANSWERED
        show()
        tap("Set it up")
        assertEquals(DashcamOwnership.YES, Prefs(app).dashcamOwnership)
        assertEquals("settings", nav.currentDestination?.route)
    }

    @Test
    fun aDismissedAttentionItemStaysDismissed() {
        attention.save(listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 12), AttentionItem(AttentionKind.DASHCAM_BATTERY, 9)))
        show()
        compose.onNodeWithContentDescription("Dismiss: Charge radar", substring = true).performClick()
        compose.waitForIdle()
        assertEquals(listOf(AttentionItem(AttentionKind.DASHCAM_BATTERY, 9)), attention.load())
        compose.onNodeWithContentDescription("Dismiss: Charge radar", substring = true).assertDoesNotExist()
    }
}
