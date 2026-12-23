// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowLog

/**
 * A throttled call to `scheduleRead` marks the device seen only for a scan
 * sighting. The cache replay and a pairing are not sightings, so a camera
 * already switched off must stay as last heard.
 */
@RunWith(RobolectricTestRunner::class)
class NoContactSeenServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var controller: ServiceController<BikeRadarService>? = null

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        BatteryStateBus.clearForTest()
        ShadowLog.clear()
        Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            dashcamMac = CAM
            dashcamDisplayName = NAME
            autoLightModeEnabled = false
        }
        // Read just now, so each path below reaches the throttle.
        app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE).edit()
            .putLong("${KEY_LAST_TS}_$SLUG", System.currentTimeMillis()).commit()
    }

    @After
    fun tearDown() {
        // Here rather than in each test, so a failed assertion does not leave
        // the service's loops running into the next test.
        try {
            controller?.destroyAndWait()
        } finally {
            HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
            BikeRadarService.radarLinkStateForUi = null
            BatteryStateBus.clearForTest()
        }
    }

    private fun startService(): BikeRadarService = Robolectric.buildService(BikeRadarService::class.java).also {
        controller = it
        it.create()
    }.get()

    private fun heardAMinuteAgo(): Long {
        val heardAt = android.os.SystemClock.elapsedRealtime() - 60_000L
        BatteryStateBus.update(BatteryEntry(SLUG, NAME, 80, readAtMs = 0L, lastSeenElapsedMs = heardAt))
        return heardAt
    }

    private fun awaitThrottled() {
        val deadline = System.currentTimeMillis() + 5_000L
        fun throttled() = ShadowLog.getLogsForTag("BikeRadar").any { it.msg.startsWith("skip $NAME (throttled)") }
        while (!throttled() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(20)
        }
        assertTrue("the path never reached the throttle", throttled())
    }

    @Test
    fun theCacheReplayDoesNotMarkACameraSeen() {
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)).save(listOf(NAME to CAM))
        val heardAt = heardAMinuteAgo()
        startService()
        awaitThrottled()
        assertEquals(heardAt, BatteryStateBus.entries.value[SLUG]?.lastSeenElapsedMs)
    }

    @Test
    fun aPairingDoesNotMarkACameraSeen() {
        startService()
        val heardAt = heardAMinuteAgo()
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val device = adapter.getRemoteDevice(CAM).also { shadowOf(it).setName(NAME) }
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(adapter.bondedDevices + device)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        awaitThrottled()
        assertEquals(heardAt, BatteryStateBus.entries.value[SLUG]?.lastSeenElapsedMs)
    }

    @Test
    fun aScanSightingStillMarksTheCameraSeen() {
        val service = startService()
        val heardAt = heardAMinuteAgo()
        service.onStartCommand(
            Intent(app, BikeRadarService::class.java)
                .setAction(BikeRadarService.ACTION_READ_DEVICE)
                .putExtra(BikeRadarService.EXTRA_NAME, NAME)
                .putExtra(BikeRadarService.EXTRA_MAC, CAM),
            0,
            1,
        )
        assertFalse("no camera link takes it before the throttle", service.cameraLink.isActive())
        assertTrue(BatteryStateBus.entries.value[SLUG]!!.lastSeenElapsedMs > heardAt)
    }

    private companion object {
        const val CAM = "CC:CC:CC:CC:CC:01"
        const val NAME = "VUE-12345"
        const val SLUG = "vue_12345"
    }
}
