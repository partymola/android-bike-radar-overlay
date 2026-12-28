// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.ConnectionLog
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Before
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.File

/**
 * Harness for the smoke tests of [BikeRadarService] lifecycle entrypoints under
 * Robolectric, which are in its subclasses, by subject. They exercise the
 * synchronous portion of onCreate (notification channel, startForeground,
 * Prefs / HaCredentials init, capture-log prune, BroadcastReceiver
 * registration, coroutine launches) and the action dispatch in onStartCommand.
 *
 * What they do NOT cover: registerEventScan bails out early in Robolectric
 * because the shadow BluetoothLeScanner is null, and a radar link the pin
 * tests start is real but no device answers it, so they see links start and
 * stop, never a handshake; one test attaches a [FakeRadar] to get a stream.
 * Live boot is the only place those paths run further.
 */
abstract class BikeRadarServiceHarness {

    internal val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    @After
    fun resetProcessState() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        // A radar that answered leaves its battery reading for later classes.
        BatteryStateBus.clearForTest()
        // A test that fails before destroy() would otherwise leave the static
        // pointing at a dead coordinator for later classes.
        BikeRadarService.radarLinkStateForUi = null
    }

    internal fun idleMainUntil(timeoutMs: Long = 5_000L, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
    }

    /** Two radars bonded, or only [bonded] of them; returns the service and
     *  the journal file, cleared. [NAMELESS] is a device with no readable
     *  name. */
    internal fun twoRadarService(bonded: List<String>): Triple<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService, ConnectionLog> {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val devices = mapOf(RADAR_A to "RearVue8", RADAR_B to "RTL515").mapValues { (mac, name) ->
            adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) }
        } + (NAMELESS to adapter.getRemoteDevice(NAMELESS))
        shadowOf(adapter).setBondedDevices(bonded.map { devices.getValue(it) }.toSet())
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        return Triple(controller, controller.get(), ConnectionLog(root))
    }

    internal fun readDevice(service: BikeRadarService, name: String, mac: String, id: Int) = service.onStartCommand(
        Intent().apply {
            action = BikeRadarService.ACTION_READ_DEVICE
            putExtra(BikeRadarService.EXTRA_NAME, name)
            putExtra(BikeRadarService.EXTRA_MAC, mac)
        },
        0,
        id,
    )

    internal fun ConnectionLog.starts(name: String) = if (exists()) readLines().count { it.endsWith("radar link start $name") } else 0

    /** [mac] newly paired under [name], or with no readable name, as Android's
     *  Bluetooth app announces it. */
    internal fun pair(mac: String, name: String?) {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val device = adapter.getRemoteDevice(mac).also { if (name != null) shadowOf(it).setName(name) }
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        shadowOf(adapter).setBondedDevices(adapter.bondedDevices + device)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        shadowOf(app.mainLooper).idle()
    }

    internal fun rePairNoticeShown(): Boolean {
        val nm = app.getSystemService(NotificationManager::class.java)
        return shadowOf(nm).allNotifications.any {
            it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == "Radar pairing was removed. Re-pair in Bluetooth settings to resume."
        }
    }

    /** [mac]'s pairing removed, as Android's Bluetooth app announces it. */
    internal fun unpair(mac: String) {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        val device = adapter.getRemoteDevice(mac)
        shadowOf(adapter).setBondedDevices(adapter.bondedDevices.filter { it.address != mac }.toSet())
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        app.sendBroadcast(
            Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        shadowOf(app.mainLooper).idle()
    }

    /** The adapter's own answer for [mac], which lifts the bond-lost gate; the
     *  shadow keeps it apart from the paired list. */
    internal fun reportBonded(mac: String) {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter.getRemoteDevice(mac)).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
    }

    internal fun ConnectionLog.radarStarts() = if (exists()) readLines().count { it.contains("radar link start ") } else 0

    /** [bonded] paired, by address and name, and the service started with the
     *  known-device cache holding [cached]; returns it and its journal, cleared. */
    internal fun serviceWithPairedAndCached(bonded: Map<String, String>, cached: List<Pair<String, String>>): Triple<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService, ConnectionLog> {
        val adapter = (app.getSystemService(Application.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(bonded.map { (mac, name) -> adapter.getRemoteDevice(mac).also { shadowOf(it).setName(name) } }.toSet())
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, android.content.Context.MODE_PRIVATE)).save(cached)
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        return Triple(controller, controller.get(), ConnectionLog(root))
    }

    internal companion object {
        const val RADAR_A = "AA:BB:CC:DD:EE:11"
        const val RADAR_B = "AA:BB:CC:DD:EE:22"
        const val NAMELESS = "AA:BB:CC:DD:EE:33"
        const val UNLISTED = "AA:BB:CC:DD:EE:55"
        const val CAMERA = "AA:BB:CC:DD:EE:66"
    }
}
