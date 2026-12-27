// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.ServiceNotifications
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * On both screens that switch a walk-away alarm on: the row saying it will be
 * harder to stop while its notification cannot show, for each way that
 * happens, in place of the Do Not Disturb row.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsWalkAwayNotificationsOffTest(private val dashcamScreen: Boolean) {

    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val nm = app.getSystemService(NotificationManager::class.java)
    private val owner = FakeOwner()
    private lateinit var prefs: Prefs

    private class FakeOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    /** Notifications able to show, so each test takes away one thing. */
    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            dashcamMac = "11:22:33:44:55:66"
            dashcamDisplayName = "Front Cam"
            walkAwayAlarmEnabled = true
            radarLeftOnAlarmEnabled = true
        }
        ServiceNotifications(app) { prefs }.ensureChannels()
        shadowOf((app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter).setEnabled(true)
        shadowOf(app).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    private fun blockTheAlarmsChannel() {
        val channel = nm.getNotificationChannel(ServiceNotifications.WALKAWAY_CHANNEL_ID)
        channel.importance = NotificationManager.IMPORTANCE_NONE
        nm.createNotificationChannel(channel)
        assertEquals(
            "fixture: the block reads back",
            NotificationManager.IMPORTANCE_NONE,
            nm.getNotificationChannel(ServiceNotifications.WALKAWAY_CHANNEL_ID).importance,
        )
    }

    private fun show() = compose.setContent {
        CompositionLocalProvider(LocalLifecycleOwner provides owner) {
            if (dashcamScreen) {
                SettingsDashcam(rememberNavController(), prefs)
            } else {
                SettingsRadarDevice(rememberNavController(), prefs)
            }
        }
    }

    private fun warning() = compose.onNodeWithText("The alarm's notification is off")

    private fun dndRow() = compose.onNodeWithText("Show during Do Not Disturb")

    private fun assertWarned() {
        warning().performScrollTo().assertExists()
        compose.onNodeWithText("The alarm will be harder to stop: you'll have to open Bike Radar. Tap to turn its notification on.")
            .assertExists()
        dndRow().assertDoesNotExist()
    }

    private fun assertNotWarned() {
        dndRow().performScrollTo().assertExists()
        warning().assertDoesNotExist()
    }

    @Test
    fun withNotificationsAbleToShowThereIsNoWarning() {
        show()
        assertNotWarned()
    }

    @Test
    fun theRefusedPermissionIsWarnedOf() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        show()
        assertWarned()
    }

    /** The only way to refuse them below Android 13, which has no such permission. */
    @Test
    fun aBlockInAndroidsSettingsIsWarnedOf() {
        shadowOf(nm).setNotificationsEnabled(false)
        show()
        assertWarned()
    }

    @Test
    fun aBlockOnTheAlarmsOwnNotificationsIsWarnedOf() {
        blockTheAlarmsChannel()
        show()
        assertWarned()
    }

    @Test
    fun theAlarmSwitchedOffIsWarnedOfNothing() {
        prefs.walkAwayAlarmEnabled = false
        prefs.radarLeftOnAlarmEnabled = false
        shadowOf(nm).setNotificationsEnabled(false)
        show()
        warning().assertDoesNotExist()
        dndRow().assertDoesNotExist()
    }

    @Test
    fun turningThemOnInAndroidBringsTheDoNotDisturbRowBack() {
        shadowOf(nm).setNotificationsEnabled(false)
        show()
        assertWarned()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        shadowOf(nm).setNotificationsEnabled(true)
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        assertNotWarned()
    }

    @Test
    fun aTapOpensTheAppsNotificationPage() {
        shadowOf(nm).setNotificationsEnabled(false)
        show()
        warning().performScrollTo().performClick()
        compose.waitForIdle()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals("android.settings.APP_NOTIFICATION_SETTINGS", opened?.action)
        assertEquals(app.packageName, opened?.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    /** The app's page has no switch for a block on the one channel. */
    @Test
    fun aTapOnABlockOfTheAlarmsOwnOpensThatNotificationsPage() {
        blockTheAlarmsChannel()
        show()
        warning().performScrollTo().performClick()
        compose.waitForIdle()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals("android.settings.CHANNEL_NOTIFICATION_SETTINGS", opened?.action)
        assertEquals(app.packageName, opened?.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals("bike_radar_walkaway_v3", opened?.getStringExtra(Settings.EXTRA_CHANNEL_ID))
    }

    /** With the app's notifications off too, the channel's page cannot turn them on. */
    @Test
    fun aTapWithBothBlockedOpensTheAppsNotificationPage() {
        blockTheAlarmsChannel()
        shadowOf(nm).setNotificationsEnabled(false)
        show()
        warning().performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("android.settings.APP_NOTIFICATION_SETTINGS", shadowOf(app).nextStartedActivity?.action)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "dashcamScreen={0}")
        fun screens() = listOf(arrayOf<Any>(true), arrayOf<Any>(false))
    }
}
