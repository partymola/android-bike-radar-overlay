// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Finds the rider's devices and starts what each one is for. One heard by a
 * scan, replayed from the known-device cache or newly paired goes through
 * [scheduleRead] to the radar link, the camera link or a battery read; a
 * change to the rider's picks is followed here with no sighting. What the
 * links must not do is in `RADAR_LINK.md` and `CAMERA_LINK.md`.
 *
 * The service calls it on the lifecycle, intent, adapter and pause edges, and
 * wires the radar link's bond callbacks and the camera loop's exit to it. The
 * links themselves, and when they end, stay with their controllers.
 */
internal class DeviceStarter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val knownDevices: KnownDevices,
    private val notifications: ServiceNotifications,
    private val radarLinkCoordinator: RadarLinkCoordinator,
    private val radarLink: RadarLinkController,
    private val cameraLink: CameraLightLinkController,
    private val batteryReader: BatteryReader,
    private val ebikeReader: EBikeReaderLifecycle,
    private val slug: (String) -> String,
    private val journal: (String) -> Unit,
) {
    /** Cleared by the service as Bluetooth goes off, which ends the scan. */
    @Volatile var scanRegistered = false

    // Read by scheduleRead's radar-link guard.
    private val radarGattActive get() = radarLinkCoordinator.snapshot().radarGattActive

    // ── the rider's picks ─────────────────────────────────────────────────────

    fun launchRadarPinFollow() {
        // Settings, setup and the home card write only the pref, so a pin
        // changed while a link runs is followed here
        // (`BikeRadarServiceRadarPinTest.aPinChangedWhileLinkedMovesTheLink`),
        // and one written while none runs is started
        // (`aPinSetWhileNoLinkRunsStartsALinkToIt`). The first value of this
        // collector or of the service's pause one also starts a paired radar
        // the cache does not hold
        // (`BikeRadarServiceCachedRadarTest.aServiceStartedWithAPairedRadarTheCacheLacksStartsIt`).
        scope.launch {
            prefs.flow.map { it.radarMac }.distinctUntilChanged().collect {
                followRadarPin(pinChanged = true)
                startRadarIfIdle()
            }
        }
    }

    fun launchCameraPickFollow() {
        // Settings and the picker write only the prefs
        // (`DashcamSwitchOffServiceTest.pickingAnotherCameraDropsTheOldOnesWaitingLink`,
        // `DashcamSwitchOffServiceTest.pickingAnotherPairedCameraWaitsForThatOne`),
        // the radar's pick included, which can name the camera
        // (`DashcamSwitchOffServiceTest.pinningTheCameraAsTheRadarDropsItsWaitingCameraLink`).
        scope.launch {
            prefs.flow.map { Triple(it.activeDashcamMac, it.autoLightModeEnabled, it.radarMac) }.distinctUntilChanged().collect {
                cameraLink.dropUnlessWanted()
                startCameraIfIdle()
            }
        }
    }

    // ── battery scan kickstart ────────────────────────────────────────────────

    suspend fun kickstartFromCache() {
        // An entry a readable paired list lacks is a device not paired: it
        // leaves the cache, so a replay never starts it; an empty list keeps
        // them all (`aStaleCachedAddressDoesNotHoldTheLinkSlot`).
        val cached = knownDevices.load()
        val bondedMacs = RadarSelection.bondedMacs(context)
        val known = cached.filter { (_, mac) -> RadarSelection.mayStartLink(mac, bondedMacs) }
        val dropped = cached.size - known.size
        if (dropped > 0) {
            knownDevices.save(known)
            journal("known devices dropped: not paired (dropped=$dropped)")
        }
        for ((name, mac) in known) scheduleRead(name, mac, sighted = false)

        // Always-on PendingIntent scan (registerEventScan) covers ongoing
        // discovery and post-pairing recovery via BatteryScanReceiver, so
        // the active scan runs only when no cached entry is kept: first run,
        // after a clear, or every entry dropped above.
        if (known.isNotEmpty()) return

        val fresh = scanForDevices(timeoutMs = 3_000)
        if (fresh.isNotEmpty()) {
            knownDevices.save(fresh)
            for ((name, mac) in fresh) scheduleRead(name, mac, sighted = true)
        }
    }

    // ── battery read scheduling + execution ──────────────────────────────────

    /** [sighted]: the device was just heard by a scan. False for the cache
     *  replay and a pairing, which are not scan sightings. [justPaired]: the
     *  rider has just paired it. */
    fun scheduleRead(name: String, mac: String, sighted: Boolean, justPaired: Boolean = false) {
        // Keep the radar link alive for the SELECTED radar. Default is
        // name-match (zero config); if the rider pinned a specific radar
        // (radarMac, still bonded or the paired list unreadable) only that
        // exact device links. That is the guard against silently streaming the
        // wrong rear-facing radar; see RadarSelection. Either way an address a
        // readable paired list lacks never starts, and the list lets a link to
        // such an address give way (`aStaleCachedAddressDoesNotHoldTheLinkSlot`).
        val pinnedRadar = prefs.radarMac
        // ALL bonded MACs, not just radar-named ones: the pin must also work
        // for a radar the name heuristic doesn't know (the "my radar isn't
        // listed" escape hatch). Empty means "cannot tell" to the radar's
        // gates. Read only by the pin and the start gates, so an unpinned
        // sighting of neither a radar nor the camera never reads the list.
        val bondedMacs by lazy { RadarSelection.bondedMacs(context) }
        val selected = if (pinnedRadar == null) {
            isRearDevice(name)
        } else {
            RadarSelection.shouldLinkRadar(
                mac = mac,
                nameMatchesRadar = isRearDevice(name),
                chosenMac = pinnedRadar,
                bondedRadarMacs = bondedMacs,
            )
        }
        val shouldLinkRadar = selected && RadarSelection.mayStartLink(mac, bondedMacs)
        if (shouldLinkRadar) radarLink.start(name, mac, bondedMacs, justPaired = justPaired, sighted = sighted)
        // A pin paired while a link to another radar runs writes no pref, so
        // its sighting or its pairing ([onDeviceBonded]) moves the link
        // (`aPinPairedWhileAnotherRadarIsLinkedMovesTheLinkOnItsSighting`).
        if (shouldLinkRadar && pinnedRadar != null && radarLink.isActive()) scope.launch { followRadarPin(name, mac) }

        // While the radar link loop runs, reconnecting and backing off included,
        // no direct read starts beside it: the radar's battery comes from the
        // link, through the handshake's battery step on each attempt that
        // reaches it and the 0x2a19 notifies in the V2 and legacy decode loops
        // (RadarLinkController). The pin and the linked address count whatever
        // their name (`aPinTheLinkDoesNotHoldIsNotReadBesideIt`,
        // `aLinkKeptWhenThePickMovesToAnUnpairedRadarIsNotReadBesideIt`).
        val radarSighting = isRearDevice(name) ||
            mac.equals(pinnedRadar, ignoreCase = true) ||
            mac.equals(radarLink.currentRadarMac, ignoreCase = true)
        if (radarSighting && (radarGattActive || radarLink.isActive())) {
            Log.d(TAG, "skip $name (radar link loop running; no direct read beside it)")
            return
        }

        // Start or gate the camera light link when this is the configured dashcam.
        val isDashcam = prefs.activeDashcamMac?.equals(mac, ignoreCase = true) == true
        // Unlike the radar's, an empty paired list starts none: with Bluetooth on
        // it means nothing is paired
        // (`DashcamSwitchOffServiceTest.aCameraUnpairedIsNotTakenBackAtTheNextStart`),
        // and [startCameraIfIdle] starts a paired camera as Bluetooth comes on.
        // In AOSP the list is loaded before the adapter reports on.
        if (cameraLink.wanted(mac) && !selected && bondedMacs.any { it.equals(mac, ignoreCase = true) }) {
            cameraLink.start(name, mac, heard = sighted || justPaired)
        }
        if (isDashcam && (cameraLink.isGattActive() || cameraLink.isActive())) {
            // A live link only. The cache replay (kickstartFromCache) and a
            // pairing (onDeviceBonded) are not scan sightings, and must not show
            // a switched-off camera as on while the loop only reconnects. A
            // scan wake is held off too; the dashcam probe stamps a camera that
            // answers
            // (`DashcamSwitchOffServiceTest.aCameraLinkThatIsOnlyReconnectingDoesNotStampTheCameraSeen`).
            // The walk-away alarm reads none of these stamps
            // (`RadarLinkCoordinatorTest.aSightingWithNoContactIsNotHeard`).
            if (cameraLink.isGattActive()) {
                BatteryStateBus.markSeen(slug(name), System.currentTimeMillis(), SystemClock.elapsedRealtime())
            }
            Log.d(TAG, "skip $name (camera light link owns it)")
            return
        }

        val now = System.currentTimeMillis()
        val key = slug(name)
        val throttleKey = "${KEY_LAST_TS}_$key"
        val sp = context.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)
        if (now - sp.getLong(throttleKey, 0L) < THROTTLE_MS) {
            // A sighting proves the device is on though the read is skipped,
            // so its entry stays fresh. A replay or a pairing is not a
            // sighting, and must not show a camera switched off as present
            // (`NoContactSeenServiceTest`).
            if (sighted) BatteryStateBus.markSeen(key, now, SystemClock.elapsedRealtime())
            Log.d(TAG, "skip $name (throttled)")
            return
        }
        batteryReader.launch(name, mac)
    }

    /** A device paired while the service runs, under the scan wake's gate (a
     *  known accessory's name or the pin), routed as its sighting would be,
     *  though a throttled one marks nothing seen
     *  (`aPinPairedWhileAnotherRadarIsLinkedMovesTheLinkWhenItBonds`,
     *  `aDevicePairedThatIsNotARadarIsLeftAlone`). An eBike paired with eBike
     *  data on starts its reader, which looks for the bike only when it starts
     *  (`anEBikePairedWhileTheServiceRunsStartsItsReader`). One whose bike has
     *  left the paired list is replaced
     *  (`anEBikePairedAfterTheReadOneLeftThePairedListReplacesIt`); an empty
     *  list is a failed read and replaces nothing
     *  (`theEBikeReaderStaysThroughPairingEventsThatLeaveItsBikeThere`). */
    fun onDeviceBonded(mac: String, name: String?) {
        if (DeviceNameMatcher.isEBikeName(name)) {
            val served = ebikeReader.ebikeStatusReader?.mac
            val bonded = RadarSelection.bondedMacs(context)
            if (served != null && bonded.isNotEmpty() && bonded.none { it.equals(served, ignoreCase = true) }) {
                ebikeReader.replaceEBikeReader()
            } else {
                ebikeReader.maybeStartEBikeReader()
            }
        }
        // Whatever its name, and during a pause too, which stops no running loop
        // (`DashcamSwitchOffServiceTest.aCameraPairedAgainBeforeItsUnpairingIsHeardIsConnectedAfresh`).
        cameraLink.restartIfNotConnected(mac)
        // With no loop running, a picked camera of a name the check below
        // refuses
        // (`DashcamSwitchOffServiceTest.aCameraWhoseNameTheScanDoesNotKnowIsWaitedForAsItIsPaired`).
        startCameraIfIdle()
        val pinned = prefs.radarMac?.equals(mac, ignoreCase = true) == true
        val shownName = if (pinned) {
            RadarSelection.pinnedLinkName(mac, mac, name, RadarSelection.bondedDevices(context))
        } else {
            name?.takeIf { BatteryScanReceiver.matchesVariaName(it) } ?: return
        }
        // During a pause too: the rider has done what the notice asks
        // (`aRadarPairedAgainDuringAPauseLinksWithASparePaired`,
        // `aFrontCameraPairedDuringAPauseLeavesTheRePairNoticeAndIsNotRead`).
        val isRadar = RadarSelection.shouldLinkRadar(mac, isRearDevice(shownName), prefs.radarMac, RadarSelection.bondedMacs(context))
        if (isRadar) notifications.cancelBondLost()
        // A pause stops no running link, so a radar takes one over now
        // (`aRadarPairedAgainDuringAPauseTakesTheLinkFromASpareThatStreamed`,
        // `aPinPairedAgainDuringAPauseTakesTheLinkAtOnce`); with none running
        // its start waits for the pause to end.
        val held = prefs.isPaused && !(isRadar && radarLink.isActive())
        if (isRadar) pairedInPause.set(if (held) mac else null)
        if (held) return
        journal("device paired; treated as a sighting $shownName")
        scheduleRead(shownName, mac, sighted = false, justPaired = true)
    }

    /** [mac] was unpaired: its light's state is forgotten, the camera loop for
     *  it ends, and the eBike reader of it is replaced. A late broadcast for a
     *  device still in the list does only the first
     *  (`DashcamSwitchOffServiceTest.aPressDoesNotOutliveAnUnpairingHeardLate`,
     *  `DashcamSwitchOffServiceTest.aLateUnpairingOfACameraStillPairedLeavesItsLinkAlone`).
     *  The paired list may then be empty, the device having been the only one
     *  on it. */
    fun onDeviceUnbonded(mac: String) {
        cameraLink.forgetLight(mac)
        if (RadarSelection.bondedMacs(context).any { it.equals(mac, ignoreCase = true) }) return
        cameraLink.dropIfUnpaired(mac)
        // The camera picked during the session that just ended
        // (`DashcamSwitchOffServiceTest.theCameraPickedDuringASessionStartsAsTheOldOneIsUnpaired`).
        startCameraIfIdle()
        if (mac.equals(ebikeReader.ebikeStatusReader?.mac, ignoreCase = true)) ebikeReader.replaceEBikeReader()
    }

    /** Moves a running link only; with none running, [startRadarIfIdle] starts
     *  the pin. A sighting passes its own name and address. Only the pin
     *  collector passes [pinChanged], which records a pin the bonded read
     *  cannot see, once per change. An empty read while a link runs is a
     *  failed read, not an unpaired pin, so it records nothing. */
    private suspend fun followRadarPin(sightedName: String? = null, sightedMac: String? = null, pinChanged: Boolean = false) {
        val pin = prefs.radarMac ?: return
        val bonded = RadarSelection.bondedDevices(context)
        val bondedMacs = bonded.mapTo(HashSet()) { it.mac }
        if (pinChanged && radarLink.isActive() && bonded.isNotEmpty() && bondedMacs.none { it.equals(pin, ignoreCase = true) }) {
            journal("radar pin not bonded; link kept")
        }
        radarLink.followPin(RadarSelection.pinnedLinkName(pin, sightedMac, sightedName, bonded), pin, bondedMacs)
    }

    fun startLinksIfIdle() {
        startRadarIfIdle()
        startCameraIfIdle()
    }

    /** Starts this bike's radar ([RadarSelection.activeRadar]) while alerts are
     *  not paused: the paired pin, else the only paired radar, and none of
     *  several (`aPinSetWhileNoLinkRunsStartsALinkToIt`). The scan reports a
     *  radar already on only once, so one that could not start then gets no
     *  other sighting. An empty list may be Bluetooth off and starts nothing
     *  (`aPinSetWithNothingReadablyPairedStartsNothing`). With a link running,
     *  [RadarLinkController.start] decides: the pin can replace it, a guess
     *  never does. A radar the rider has not picked may be a spare that is not
     *  on the bike, so its start is a guess, which gives way to another radar
     *  (`aRadarUnpairedAndPairedAgainLinksWithASparePaired`).
     *
     *  [pairedInPause] starts here as its pairing would have, if it is still
     *  paired and no other pin holds
     *  (`aRadarPairedDuringAPauseAndUnpairedAgainIsNotStarted`,
     *  `aPinGoesBeforeARadarPairedDuringAPause`). An empty list keeps it for
     *  Bluetooth coming on
     *  (`aRadarPairedDuringAPauseThatEndsWithBluetoothOffLinksWhenItComesOn`). */
    fun startRadarIfIdle() {
        if (prefs.isPaused) return
        val pin = prefs.radarMac
        val bonded = RadarSelection.bondedDevices(context).ifEmpty { return }
        val bondedMacs = bonded.mapTo(HashSet()) { it.mac }
        val pairedMac = pairedInPause.getAndSet(null)
        val paired = bonded.firstOrNull {
            it.mac.equals(pairedMac, ignoreCase = true) && RadarSelection.shouldLinkRadar(it.mac, isRearDevice(it.name), pin, bondedMacs)
        }
        val radar = paired ?: RadarSelection.activeRadar(bonded, pin) ?: return
        val guess = paired == null && !radar.mac.equals(pin, ignoreCase = true)
        // A guess goes by the radar name the cache holds, as its replay does:
        // the name decides the radar's Home Assistant entities
        // (`BikeRadarServiceCachedRadarTest.aRadarPairedUnderAnotherNameKeepsTheCachedOne`).
        // Only a radar's name, since the battery rows look for one
        // (`aCachedNameThatIsNotARadarsDoesNotNameTheLink`). A picked radar
        // (`aPickedRadarStartsUnderItsPairedNameAsBluetoothComesOn`), or one
        // paired during a pause, starts here under its paired name.
        val seenAs = if (guess) {
            knownDevices.load().firstOrNull { it.second.equals(radar.mac, ignoreCase = true) && RadarSelection.isRadarName(it.first) }?.first
        } else {
            null
        }
        radarLink.start(
            RadarSelection.pinnedLinkName(radar.mac, radar.mac, seenAs, bonded),
            radar.mac,
            bondedMacs,
            guess = guess,
            justPaired = paired != null,
        )
    }

    /** The radar last paired during a pause with no link running, for
     *  [startRadarIfIdle] at the pause's end
     *  (`aRadarUnpairedAndPairedAgainDuringAPauseLinksWhenItEnds`,
     *  `ofTwoRadarsPairedDuringAPauseTheLastLinksWhenItEnds`). */
    private val pairedInPause = AtomicReference<String?>(null)

    /** The front camera's [startRadarIfIdle]: a camera already on when its switch
     *  comes back on gets no second sighting
     *  (`DashcamSwitchOffServiceTest.switchingTheCameraBackOnWaitsForItAgain`). */
    fun startCameraIfIdle() {
        val mac = prefs.activeDashcamMac ?: return
        if (!cameraLink.wanted(mac)) return
        // Before the list: read as Bluetooth comes on, it can be empty though
        // the adapter reads on a moment later. No test drives that order.
        val bluetoothOn = context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        val bonded = RadarSelection.bondedDevices(context)
        val paired = bonded.firstOrNull { it.mac.equals(mac, ignoreCase = true) }
        // During a pause too (`DashcamSwitchOffServiceTest.aCameraPairedAndUnpairedDuringAPauseIsJournalledAgainWhenItEnds`).
        if (paired != null) notPairedJournalled.set(null)
        if (prefs.isPaused) return
        if (paired == null) {
            if (bluetoothOn) journalNotPaired(mac)
            return
        }
        // One the radar link takes by its name, as with no pin or a stale one
        // (`DashcamSwitchOffServiceTest.aRadarNoPinNamesPickedAsTheCameraGetsNoCameraLink`).
        if (RadarSelection.shouldLinkRadar(mac, isRearDevice(paired.name), prefs.radarMac, bonded.mapTo(HashSet()) { it.mac })) return
        // A device with no readable name is listed under its address.
        val name = paired.name.takeIf { it != paired.mac } ?: prefs.dashcamDisplayName ?: return
        cameraLink.start(name, paired.mac)
    }

    /** The picked camera last journalled as not paired; null once it is seen
     *  paired. */
    private val notPairedJournalled = AtomicReference<String?>(null)

    /** Once, until the camera is paired or another is picked
     *  (`DashcamSwitchOffServiceTest.aPickedCameraThatIsNotPairedIsJournalledOnceUntilItIsPaired`).
     *  Not with Bluetooth off, when the paired list reads empty and says nothing
     *  (`DashcamSwitchOffServiceTest.withBluetoothOffACameraIsNotJournalledAsNotPaired`). */
    private fun journalNotPaired(mac: String) {
        if (notPairedJournalled.getAndSet(mac) != mac) journal("camera link not started: not paired")
    }

    // ── event scan registration ───────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    fun registerEventScan() {
        if (scanRegistered) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "BLUETOOTH_SCAN missing - event scan deferred")
            return
        }
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = mgr?.adapter?.bluetoothLeScanner ?: run {
            Log.w(TAG, "no BLE scanner")
            return
        }
        val filters = listOf(
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(UUID.fromString("0000fe1f-0000-1000-8000-00805f9b34fb")))
                .build(),
        )
        // FIRST_MATCH + MATCH_LOST: host process wakes once when a known
        // device appears and once when it disappears, instead of for every
        // advert (~1 Hz/device under ALL_MATCHES). Battery values for the
        // radar still refresh continuously via its GATT 0x2a19 notify;
        // dashcam battery refreshes on each new presence episode.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(
                ScanSettings.CALLBACK_TYPE_FIRST_MATCH or
                    ScanSettings.CALLBACK_TYPE_MATCH_LOST,
            )
            .build()
        val rc = try {
            scanner.startScan(filters, settings, buildScanPendingIntent())
        } catch (t: Throwable) {
            Log.w(TAG, "startScan threw", t)
            -1
        }
        scanRegistered = (rc == 0)
        val offloaded = try {
            mgr.adapter.isOffloadedFilteringSupported
        } catch (_: Throwable) {
            false
        }
        Log.i(TAG, "event scan registered rc=$rc offloaded=$offloaded (first-match+match-lost)")
    }

    @SuppressLint("MissingPermission")
    fun unregisterEventScan() {
        if (!scanRegistered) return
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = mgr?.adapter?.bluetoothLeScanner ?: return
        try {
            scanner.stopScan(buildScanPendingIntent())
        } catch (_: Throwable) {}
        scanRegistered = false
    }

    private fun buildScanPendingIntent(): PendingIntent {
        val i = Intent(context, BatteryScanReceiver::class.java).apply {
            action = BatteryScanReceiver.ACTION_SCAN_RESULT
        }
        val flags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(context, SCAN_PI_REQ, i, flags)
    }

    // ── kickstart active scan ─────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    @androidx.annotation.VisibleForTesting
    internal suspend fun scanForDevices(timeoutMs: Long = 12_000): List<Pair<String, String>> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return emptyList()
        if (!adapter.isEnabled) return emptyList()
        val scanner = adapter.bluetoothLeScanner ?: return emptyList()

        val found = ConcurrentHashMap<String, Pair<String, String>>()
        val cb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(cbType: Int, result: android.bluetooth.le.ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device?.name ?: return
                val mac = result.device?.address ?: return
                val bondState = result.device?.bondState ?: BluetoothDevice.BOND_NONE
                // Bond gate: a matching advertised name is NOT authority to act on
                // - the name is attacker-controlled. Only a paired device is real,
                // matching the passive BatteryScanReceiver path.
                if (ScanGate.shouldActOnScanResult(BatteryScanReceiver.matchesVariaName(name), bondState)) {
                    found.putIfAbsent(mac, name to mac)
                }
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        // Both calls throw IllegalStateException once Bluetooth is off, and
        // nothing on this scope would catch it (`StartUpScanTest`). Never
        // around the delay: a cancellation is an IllegalStateException too.
        try {
            scanner.startScan(emptyList(), settings, cb)
        } catch (_: IllegalStateException) {
            Log.w(TAG, "start-up scan not started: Bluetooth went off")
            return emptyList()
        }
        try {
            kotlinx.coroutines.delay(timeoutMs)
        } finally {
            try {
                scanner.stopScan(cb)
            } catch (_: IllegalStateException) {
                Log.w(TAG, "start-up scan already ended: Bluetooth went off")
            }
        }
        return found.values.toList()
    }

    private fun isRearDevice(name: String): Boolean = DeviceNameMatcher.isRearAdvert(name)

    companion object {
        private const val TAG = "BikeRadar"
        private const val SCAN_PI_REQ = 0xB1CC

        const val THROTTLE_MS = 5 * 60 * 1000L
    }
}
