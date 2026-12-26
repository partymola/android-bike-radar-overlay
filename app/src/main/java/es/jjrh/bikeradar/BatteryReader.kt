// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** SharedPreferences store name (shared by the known-device cache and the
 *  per-device battery-read throttle) and the throttle key prefix. Top-level so
 *  BikeRadarService (onCreate), [DeviceStarter] (scheduleRead) and
 *  [BatteryReader] resolve them without a cross-class qualifier. */
internal const val PREFS_THROTTLE = "bike_radar_throttle"
internal const val KEY_LAST_TS = "last_ts"

/**
 * One-shot GATT battery reads for the rear radar and the front camera/dashcam.
 * Connects out, reads the standard 0x2A19 battery characteristic, disconnects,
 * then publishes to [BatteryStateBus] and to HA, HA not while alerts are paused
 * (`aPausedRiderSendsNothingToHomeAssistantYetTheReadStillCounts`). A device
 * the paired list lacks is not connected to. [DeviceStarter.scheduleRead] (the
 * BLE-scan dispatch hub) owns the 5-minute SharedPrefs throttle and calls
 * [launch] when a read is due; this class owns only the in-flight guard and
 * the actual GATT read. The dashcam-probe-failure counter is shared with the
 * service's dashcam-refresh loop, and the instant the selected dashcam last
 * answered with the walk-away alarm, so both are injected rather than owned.
 *
 * The HA publish ([publishBattery]) and the GATT read ([readBatteryFn]) are
 * injected as function seams: production wires them to the real
 * [HaPublisher.sendBattery] and the private [readBattery], while tests
 * pass fakes so the whole post-read path (known-device upsert, failure counter,
 * display-name sync, publish-gated throttle) is exercisable without a device.
 * The clocks are injected so a test can run reads in virtual time.
 */
@SuppressLint("MissingPermission")
internal class BatteryReader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val knownDevices: KnownDevices,
    @get:androidx.annotation.VisibleForTesting
    internal val publishBattery: suspend (String, Int) -> Boolean,
    private val macToSlug: MutableMap<String, String>,
    private val slug: (String) -> String,
    private val dashcamProbeFailures: MutableMap<String, Int>,
    /** Monotonic instant each dashcam last answered a read, by upper-case
     *  address: when the read ended, not when the bus entry was built. */
    @get:androidx.annotation.VisibleForTesting
    internal val dashcamAnsweredAtMs: MutableMap<String, Long>,
    /** Called as that instant is written, so the walk-away tick can see the
     *  hearing while the answer's callback still has the phone awake. */
    @get:androidx.annotation.VisibleForTesting
    internal val onDashcamAnswered: () -> Unit,
    private val readBatteryFn: (suspend (String) -> Int?)? = null,
    private val monoClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** Opens the read's GATT client; a test drives its callbacks
     *  (`BatteryReaderGattTest`). */
    private val connectGatt: (BluetoothDevice, BluetoothGattCallback) -> BluetoothGatt? =
        { device, cb -> connectGattLe(context, device, false, cb) { Log.w(TAG, "battery read: connectGatt threw ${it.className()}") } },
) {
    // Per-mac in-flight guard, holding a token per read so one read's teardown
    // never clears a later read's guard (`aLaunchInTheSameMillisecondIsGuardedToo`).
    private val attemptInFlight = ConcurrentHashMap<String, Any>()

    // The last refused byte per mac, so a device answering 0xFF on every read
    // logs once (`aRefusalIsLoggedOnceUntilTheValueOrDeviceChanges`).
    private val lastRefused = ConcurrentHashMap<String, Int>()

    /**
     * Real GATT battery read, bypassing the SharedPrefs throttle but skipped
     * while a read of the same device is in flight, so fires from different
     * paths don't stack. Use this for liveness probes (e.g. dashcam
     * periodic refresh), where scheduleRead's `markSeen` shortcut would keep
     * the entry fresh without the camera answering. Returns whether the read
     * started.
     *
     * The guard ends with the GATT read, not the HA send after it, so the
     * dashcam alarm's armed probe can start the next read at once
     * (`aSlowPublishDoesNotHoldTheNextRead`). [HaPublisher.sendBattery] runs
     * one send per device at a time, the newest reading going out next.
     */
    fun launch(name: String, mac: String): Boolean {
        val token = Any()
        if (attemptInFlight.putIfAbsent(mac, token) != null) {
            Log.d(TAG, "skip $name (attempt in flight)")
            return false
        }
        scope.launch {
            try {
                doReadBattery(name, mac) { attemptInFlight.remove(mac, token) }
            } finally {
                attemptInFlight.remove(mac, token)
            }
        }
        return true
    }

    /** A radar, or the camera the rider is using. Nothing else the name matcher
     *  lets through is read here: a camera switched off, cleared, replaced or
     *  never chosen, or any other accessory with a name the app recognises.
     *  Stated as what MAY be read so that a new way of not choosing a camera
     *  is refused by default.
     *
     *  The radar test is [DeviceNameMatcher.isUnambiguousRadar] and no wider,
     *  because that is the test the dashcam picker excludes on, so no name
     *  both passes here and is offered there. The wider `isRearAdvert` would
     *  read a switched-off camera called "Garmin RearView Dash Cam". Pinned by
     *  aSwitchedOffCameraWithARadarLikeNameIsNotRead here and by
     *  noNameIsBothOfferedAsTheCameraAndReadAsARadar across the two files. */
    private fun mayRead(name: String, mac: String): Boolean = DeviceNameMatcher.isUnambiguousRadar(name) ||
        prefs.radarMac.equals(mac, ignoreCase = true) ||
        prefs.activeDashcamMac.equals(mac, ignoreCase = true)

    @SuppressLint("MissingPermission")
    internal suspend fun doReadBattery(name: String, mac: String, onReadEnded: () -> Unit = {}) {
        // Devices reach this path by advert NAME, so nothing upstream has
        // consulted what the rider chose and the refusal has to be here. Before
        // the GATT read, not after: the point is that this read stops touching
        // the device, not that it stops reporting what it found.
        if (!mayRead(name, mac)) {
            Log.d(TAG, "skip $name (not a radar, and not the camera in use)")
            return
        }
        // Android tries an address it never paired with the wrong address type,
        // and giving up can drop the app's link to the device, paired
        // meanwhile (`aDeviceNotPairedGetsNoBatteryRead`). Unlike the radar
        // link's gate, an empty list refuses it too
        // (`withNothingPairedNothingIsRead`): with Bluetooth off or its
        // permission refused, [readBattery] opens no connection either.
        if (RadarSelection.bondedMacs(context).none { it.equals(mac, ignoreCase = true) }) {
            Log.d(TAG, "skip $name (not paired)")
            return
        }

        val sp = context.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)

        val known = knownDevices.load().toMutableList()
        if (known.none { it.second == mac }) {
            known.removeAll { it.first == name }
            known.add(name to mac)
            knownDevices.save(known)
        }

        val readFn = readBatteryFn ?: { m -> readBattery(m) }
        val read = readFn(mac)
        val answeredAtMs = monoClock()
        onReadEnded()
        val pct = read ?: run {
            Log.w(TAG, "battery read failed: $name ${LogRedaction.mac(mac)}")
            // Count the consecutive failure so the dashcam ticker can back its
            // probe off. Scoped to the dashcam mac (the only one the ticker reads)
            // so this stays in sync with the map's name; only the readBattery==null
            // branch counts - an HA publish failure below is not a read failure.
            if (prefs.activeDashcamMac.equals(mac, ignoreCase = true)) {
                dashcamProbeFailures[mac] = (dashcamProbeFailures[mac] ?: 0) + 1
            }
            return
        }
        // Successful read: the device answered, so clear any backoff.
        dashcamProbeFailures.remove(mac)
        Log.d(TAG, "battery $name: $pct%")
        val s = slug(name)
        macToSlug[mac] = s
        if (prefs.activeDashcamMac.equals(mac, ignoreCase = true)) {
            dashcamAnsweredAtMs[mac.uppercase(Locale.ROOT)] = answeredAtMs
            onDashcamAnswered()
            // Not for the Debug scenario's demo camera, which is never stored
            // (`aDeviceAnsweringAtTheDemoCamerasAddressLeavesNoStoredName`).
            if (!Prefs.demoDashcamLent && prefs.dashcamDisplayName != name) prefs.dashcamDisplayName = name
        }
        // A byte that is not a percentage (0xFF is "unknown") goes nowhere,
        // though the device did answer (`aReadByteThatIsNotAPercentageGoesNowhere`).
        if (!BatteryStateBus.update(BatteryEntry(s, name, pct, readAtMs = wallClock(), lastSeenElapsedMs = answeredAtMs))) {
            if (lastRefused.put(mac, pct) != pct) Log.w(TAG, "battery $name: $pct is not a percentage")
            // Still seen; a device with no earlier valid reading still reads as not seen.
            BatteryStateBus.markSeen(s, wallClock(), answeredAtMs)
            sp.edit().putLong("${KEY_LAST_TS}_$s", wallClock()).apply()
            return
        }
        lastRefused.remove(mac)

        // Checked after the GATT read, so a pause that began during it counts
        // (`aPauseThatStartsDuringTheReadHoldsItsSend`). A paused percentage
        // reading arms no throttle, so it does not hold back the next read.
        if (prefs.isPaused) return

        // Only arm the 5-min throttle if the send this reading went out in
        // succeeded, had nothing new to send, or HA isn't configured at all. On
        // a transient HA failure the next read of the device, whatever starts
        // it, is not held back by the throttle.
        if (publishBattery(name, pct)) {
            sp.edit().putLong("${KEY_LAST_TS}_$s", wallClock()).apply()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readBattery(mac: String, timeoutMs: Long = READ_TIMEOUT_MS): Int? {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
        val adapter = btMgr.adapter ?: return null
        if (!adapter.isEnabled) return null
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val device = try {
            adapter.getRemoteDevice(mac)
        } catch (_: Throwable) {
            return null
        }

        // Disconnected and closed here however the read ends, so no client
        // waits on the stack answering a disconnect (`BatteryReaderGattTest`).
        val gattClose = gattCloser { Log.w(TAG, "battery read: GATT close threw ${it.className()}") }
        try {
            return withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    // The callbacks run on a binder thread and can end the read
                    // before connectGatt has returned the client.
                    val done = AtomicBoolean(false)
                    fun finish(pct: Int?) {
                        if (done.compareAndSet(false, true)) cont.resume(pct)
                    }
                    // A request the client refuses or throws on gets no callback,
                    // and Android drops a callback's throw, so the read ends at
                    // once rather than at the timeout.
                    val cb = object : BluetoothGattCallback() {
                        private fun sent(call: String, request: () -> Boolean): Boolean = try {
                            request()
                        } catch (e: Exception) {
                            Log.w(TAG, "battery read: $call threw ${e.className()}")
                            false
                        }

                        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                            when (newState) {
                                BluetoothProfile.STATE_CONNECTED -> if (!sent("discoverServices") { g.discoverServices() }) finish(null)
                                BluetoothProfile.STATE_DISCONNECTED -> finish(null)
                            }
                        }

                        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                            val ch = g.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY)
                            if (ch == null || !sent("readCharacteristic") { g.readCharacteristic(ch) }) finish(null)
                        }

                        @Deprecated("API < 33 compat")
                        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                            @Suppress("DEPRECATION")
                            finishRead(ch, ch.value ?: ByteArray(0), status)
                        }

                        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                            finishRead(ch, value, status)
                        }

                        private fun finishRead(ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                            val ok = ch.uuid == Uuids.CHAR_BATTERY && status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()
                            finish(if (ok) value[0].toInt() and 0xFF else null)
                        }
                    }
                    val gatt = connectGatt(device, cb)
                    if (gatt == null) {
                        finish(null)
                        return@suspendCancellableCoroutine
                    }
                    gattClose.attach(gatt)
                }
            }
        } finally {
            gattClose.close()
        }
    }

    companion object {
        private const val TAG = "BikeRadar"

        /** The longest one GATT battery read waits for an answer. */
        const val READ_TIMEOUT_MS = 15_000L
    }
}
