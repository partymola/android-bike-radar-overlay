// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.EmptyPairedList
import es.jjrh.bikeradar.PublicReport
import es.jjrh.bikeradar.ServiceNotifications
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowSettings

/**
 * Each permission, the pause, Home Assistant and the paired list reach their
 * own field, one at a time so two swapped in the gatherer fail, and the
 * screen reads the live report rather than a placeholder.
 */
@RunWith(RobolectricTestRunner::class)
class ReportGathererGrantsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val prefs = Prefs(app)

    private fun gather() = gatherReportInput(app, prefs, null, emptyMap(), EBikeStage.NOT_STARTED)

    private val permissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    @Test
    fun eachGrantReachesItsOwnLine() {
        val reads: List<(PublicReport.Input) -> Boolean> = listOf(
            { it.nearbyDevicesGranted },
            { it.notificationsShown },
            { it.overlayGranted },
            { it.locationGranted },
        )
        val grants: List<() -> Unit> = listOf(
            { shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) },
            { shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS) },
            { ShadowSettings.setCanDrawOverlays(true) },
            { shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION) },
        )
        for (index in grants.indices) {
            shadowOf(app).denyPermissions(*permissions)
            ShadowSettings.setCanDrawOverlays(false)
            grants[index]()
            val input = gather()
            assertEquals("grant $index", List(grants.size) { it == index }, reads.map { it(input) })
        }
    }

    @Test
    fun notificationsBlockedInSystemSettingsReadAsNotShownWhileGranted() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        manager.setNotificationsEnabled(false)
        assertFalse(gather().notificationsShown)
        manager.setNotificationsEnabled(true)
        assertTrue(gather().notificationsShown)
    }

    @Test
    fun aBlockOnTheAlarmsOwnNotificationsReachesItsOwnLine() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ServiceNotifications(app) { prefs }.ensureChannels()
        assertTrue(gather().walkAwayNotificationShown)
        val manager = app.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel("bike_radar_walkaway_v3")
        channel.importance = NotificationManager.IMPORTANCE_NONE
        manager.createNotificationChannel(channel)
        assertEquals(listOf(true, false), gather().let { listOf(it.notificationsShown, it.walkAwayNotificationShown) })
    }

    @Test
    @Config(sdk = [33])
    fun beforeAndroid14TheExactAlarmPermissionReachesItsLine() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertEquals(false, gather().exactAlarmsAllowed)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        assertEquals(true, gather().exactAlarmsAllowed)
    }

    @Test
    @Config(sdk = [34])
    fun fromAndroid14ThereIsNoExactAlarmPermissionToReport() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        assertNull(gather().exactAlarmsAllowed)
    }

    @Test
    fun thePauseAndHomeAssistantReachTheirLines() {
        val fresh = gather()
        assertEquals(listOf(false, false, false, false, false), listOf(fresh.paused, fresh.haSetUp, fresh.radarPinned, fresh.cameraSetUp, fresh.rangeOnlyStream))
        prefs.pausedUntilEpochMs = System.currentTimeMillis() + 600_000
        assertEquals(listOf(true, false), gather().let { listOf(it.paused, it.haSetUp) })
        prefs.pausedUntilEpochMs = 0
        HaCredentials(app).save("https://ha.example.net", "abc")
        assertEquals(listOf(false, true), gather().let { listOf(it.paused, it.haSetUp) })
    }

    @Test
    fun pairedDeviceNamesFeedTheSweep() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val device = adapter.getRemoteDevice("AA:BB:CC:00:00:07")
        shadowOf(device).setName("Bonded 77")
        shadowOf(adapter).setBondedDevices(setOf(device))
        assertTrue(gather().knownDeviceNames.contains("Bonded 77"))
    }

    @Test
    fun theCamerasPairingIsReadFromThePairedListWhenThatCanBeRead() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        prefs.dashcamMac = "aa:bb:cc:00:00:07"
        prefs.dashcamOwnership = DashcamOwnership.YES
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val shadow = shadowOf(adapter)
        shadow.setEnabled(true)
        shadow.setBondedDevices(setOf(adapter.getRemoteDevice("AA:BB:CC:00:00:08")))
        assertEquals("another device only", false, gather().cameraPaired)
        shadow.setBondedDevices(setOf(adapter.getRemoteDevice("AA:BB:CC:00:00:07")))
        assertEquals(true, gather().cameraPaired)
        shadow.setBondedDevices(emptySet())
        assertEquals("nothing paired", false, gather().cameraPaired)
        shadow.setEnabled(false)
        assertNull("Bluetooth off lists nothing", gather().cameraPaired)
        shadow.setEnabled(true)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        assertNull("nor does it without Nearby devices", gather().cameraPaired)
    }

    private fun bluetoothChangingAsThePairedListIsReadLeavesTheCamerasPairingUnknown(onBefore: Boolean) {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        prefs.dashcamMac = "aa:bb:cc:00:00:07"
        prefs.dashcamOwnership = DashcamOwnership.YES
        val adapter = app.getSystemService(BluetoothManager::class.java).adapter
        val shadow = shadowOf(adapter)
        shadow.setEnabled(onBefore)
        shadow.setBondedDevices(EmptyPairedList { shadow.setEnabled(!onBefore) })
        assertNull(gather().cameraPaired)
        assertEquals("the list was read", !onBefore, adapter.isEnabled)
    }

    @Test
    fun bluetoothGoingOffAsThePairedListIsReadLeavesTheCamerasPairingUnknown() = bluetoothChangingAsThePairedListIsReadLeavesTheCamerasPairingUnknown(onBefore = true)

    @Test
    fun bluetoothComingOnAsThePairedListIsReadLeavesTheCamerasPairingUnknown() = bluetoothChangingAsThePairedListIsReadLeavesTheCamerasPairingUnknown(onBefore = false)

    @Test
    fun theScreenReadsTheLiveReportOffTheMainThread() {
        // Wiring the tests cannot drive: the screen's goldens and wiring tests
        // hand the body a fixture. What `readPublicReport` reads is tested in
        // `ReportGathererTest`.
        val src = RepoFiles.mainSource("ui/ReportProblem.kt").readText()
        for (call in listOf(
            "readReport = { withContext(Dispatchers.IO) { readPublicReport(ctx, prefs, System.currentTimeMillis(), TimeZone.getDefault()) } }",
            "onOpenUrl = { openLink(ctx, it) }",
        )) {
            assertTrue("the screen no longer calls $call", src.contains(call))
        }
    }
}
