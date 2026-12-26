// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What the front camera link tells the dashcam walk-away alarm. Implemented by
 *  [RadarLinkCoordinator]. */
internal interface DashcamLinkGateway {
    /** A handshake completed: the camera is on, and heard until its link ends. */
    fun markDashcamHeard(mac: String)

    /** The camera ended a link whose handshake completed
     *  ([CameraLightLinkController.isSwitchOff]). */
    fun markDashcamSwitchedOff(mac: String)

    /** A connection ended, whatever ended it: reported from its teardown. */
    fun markDashcamLinkDown()

    /** The link loop ended. Until it starts again, nothing reports the camera. */
    fun markDashcamLinkGone()
}

/**
 * Owns the front camera/light BLE link: the start/reconnect lifecycle, the GATT
 * connect -> AMV handshake (FRONT_CAMERA variant) -> mode-state-notify loop, and
 * the time-of-day light auto-mode (the same pure [LightAutoModeDecider] the
 * radar tail-light uses). A parallel, near-mirror of [RadarLinkController];
 * unlike the radar it owns no shared service state. It reads the radar's
 * off-time [radarOffSinceMs], the "bike parked" proxy for the long-offline
 * reconnect-backoff cap (shared with the radar loop), and reports the camera's
 * handshakes, switch-offs, each connection's end and its loop's end to
 * [dashcamLink].
 *
 * The service keeps `scope`; this controller launches its connection coroutine
 * on the injected scope, so the service's onDestroy scope.cancel() tears it down.
 * Optional accessory: a rider with no Vue front camera simply never has this
 * link start (gated by the dashcam pairing + autoLightModeEnabled).
 */
@SuppressLint("MissingPermission")
internal class CameraLightLinkController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    /** Provider, not an instance - see OverlayPipeline: the service
     *  rebuilds its HaClient when stored credentials change. */
    private val ha: () -> HaClient,
    private val haPublisher: HaPublisher,
    private val notifications: ServiceNotifications,
    private val macToSlug: MutableMap<String, String>,
    private val slug: (String) -> String,
    private val radarOffSinceMs: () -> Long?,
    /** Always-on link-event sink ([LinkEventJournal]); this link has no
     *  capture log at all, so the journal is its only persistent trace. */
    private val journal: (String) -> Unit,
    /** No default: a link reporting to nothing would leave a switched-off
     *  camera counted as on. */
    @get:androidx.annotation.VisibleForTesting
    internal val dashcamLink: DashcamLinkGateway,
    /** Whether one of the ride's cues is sounding ([OverlayPipeline.cueSounding]),
     *  which the light-failure alert waits out. No default: a link wired to
     *  nothing would sound its alert over every cue. */
    @get:androidx.annotation.VisibleForTesting
    internal val cueSounding: Flow<Boolean>,
    /** The loop ended by itself, not by [stop], and [start] takes the next
     *  camera. No default: without it, a camera picked during a session with
     *  another is not started. */
    private val onLoopExit: () -> Unit,
    /** Monotonic clock for how long the camera has been off; elapsedRealtime
     *  so a wall-clock jump can't mis-clear the rider's manual override. */
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** Wall clock the light plan is set against sunrise and sunset by, which
     *  elapsedRealtime is not, and the clock a rider's pause deadline is read
     *  against while a failure alert is held. Injected so a test can pin it. */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** GATT opener seam, defaulting to the shared LE-transport [connectGattLe].
     *  Injected only by the Robolectric harness so a test can capture the
     *  connection's [BluetoothGattCallback] and drive the callbacks by hand;
     *  production keeps the real connect path unchanged. */
    private val openGatt: (Context, BluetoothDevice, Boolean, BluetoothGattCallback, (Throwable) -> Unit) -> BluetoothGatt? = ::connectGattLe,
) {
    private val linkProbe = LinkProbeRecorder(
        load = { prefs.cameraLinkProbe },
        store = { prefs.cameraLinkProbe = it },
    )

    /**
     * Record an attempt that stopped before there was a service table to
     * describe, matching the radar's handling.
     *
     * Silence is not neutral here: the slot keeps the previous attempt's
     * answer, so a bundle would report a camera stopping point this attempt
     * never reached. Shares the debounce with [recordLinkProbe], so a camera
     * failing this way on every retry still writes once and keeps its stamp.
     */
    private fun recordPreDiscoveryExit(outcome: String) {
        linkProbe.record(LinkProbe.format(emptyList(), outcome))
    }

    /**
     * Persist what this attempt found and where it stopped, for the
     * diagnostic bundle. Same contract as the radar's, and the same reason:
     * without it a camera that connects and never completes its handshake
     * produces no capture log at all, so nothing names the failing step.
     *
     * The exits before service discovery reach [recordPreDiscoveryExit]
     * instead, so the slot never reports a stopping point this attempt did
     * not reach.
     */
    private fun recordLinkProbe(gatt: BluetoothGatt, outcome: String) {
        val body = try {
            LinkProbe.format(
                gatt.services.map { svc ->
                    svc.uuid.toString().substring(4, 8) to
                        svc.characteristics.map { it.uuid.toString().substring(4, 8) }
                },
                outcome,
            )
        } catch (t: Throwable) {
            // Swallowed on purpose: a diagnostic must not take down a link,
            // and this coroutine rides a scope with no exception handler.
            Log.w(TAG, "camera link probe failed: $t")
            return
        }
        linkProbe.record(body)
    }

    // The connection coroutine; single-slot, guarded by start()'s @Synchronized.
    @Volatile private var cameraLightJob: Job? = null

    // Held by a connection loop from its first line to the end of its finally,
    // so a loop started while a stopped one still tears down waits for it, and
    // the old loop's end reaches the walk-away alarm before the new link's
    // handshake (`anOldLoopsTeardownEndsBeforeANewLoopStarts`). Taken inside
    // the launched coroutine, never in start(), which is @Synchronized and
    // must not suspend.
    private val loopLock = Mutex()

    // The connection whose link is up, past service discovery. Each connection
    // clears only its own, so a late end of an old one leaves a newer link up
    // (`aLateDisconnectFromTheOldConnectionLeavesTheNewLinkActive`).
    private val cameraLightGatt = AtomicReference<Any?>(null)

    @Volatile private var cameraLightUserOverride = false

    @Volatile private var cameraLightLastWrittenMode: CameraLightMode? = null

    // The mode a set is writing, so the camera's echo of it, which can reach
    // the notify loop before the write's answer reaches the set, is not read as
    // a press (`anEchoOfTheSetBeforeItsAnswerIsNotAPress`). A set clears only
    // the value it set, so a cancelled set of an old connection cannot clear a
    // newer one's. No test reaches that case.
    private class Setting(val mode: CameraLightMode)

    private val cameraLightSetting = AtomicReference<Setting?>(null)

    @Volatile private var cameraLightOffSinceMs: Long? = null

    // Set when a failure alert goes out, cleared by a light write that lands, a
    // connect that starts a new ride or a different camera. Here, not per
    // connection, so a flapping link alerts once a ride
    // (`aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`).
    // Written only under [lightFailLock]; the one unlocked read decides only
    // whether a report waits on the hold.
    @Volatile private var lightFailAlerted = false

    // Light writes landed, counted so a report can tell one landed since its
    // failure.
    @Volatile private var lightWritesLanded = 0

    private val lightFailLock = Any()

    // The current connection's ended-by-app flag, so stop() can mark it before
    // the cancel reaches the connection's own teardown
    // (`theLoopEndingReportsTheLinkGoneAndALinkTheAppEndedIsNoSwitchOff`).
    @Volatile private var connectionEndedByApp: AtomicBoolean? = null

    // The current connection's handshake-done flag; null or false between
    // connections.
    @Volatile private var connectionHandshaken: AtomicBoolean? = null

    // The current connection's connected flag, from STATE_CONNECTED on, which
    // comes before [cameraLightGatt]; null between connections.
    @Volatile private var connectionUp: AtomicBoolean? = null

    @Volatile private var jobMac: String? = null

    @Volatile private var jobName: String? = null

    // The camera whose press, last mode and spent alert are held; null for none,
    // or for one unpaired since ([forgetLight]).
    @Volatile private var lightStateMac: String? = null

    // Once per reconnect episode, as the radar's: cleared when the loop starts
    // and when a discovery succeeds
    // (`twoUnansweredDiscoveriesInARowJournalOneLineAndAnAnsweredOneStartsANewEpisode`).
    @Volatile private var discoveryUnansweredJournalled = false

    // Whether the last connection had a GATT call throw, so a throw on every
    // connection is journalled once per reconnect episode, as the discovery
    // line is; a loop start, or a connection that reaches its teardown with no
    // throw, ends the episode
    // (`aGattCallThatThrowsOnEveryConnectionIsJournalledOncePerEpisode`).
    @Volatile private var lastConnectionThrew = false

    // Whether the last connection was handshaken and not ended by the app, so
    // the next wait starts over (`aGoodConnectionStartsTheWaitOver`). One ended
    // by a GATT throw is not (`aThrowAfterEveryHandshakeKeepsBackingOff`).
    @Volatile private var lastSessionGood = false

    // The loop's camera was sighted or paired, not yet acted on.
    private val sighting = Channel<Unit>(Channel.CONFLATED)

    // One for every loop, as the radar's.
    private val reconnectWait = ReconnectWait(clock)

    /** Starts the link to [mac], unless a loop already runs. A running loop
     *  whose camera was just [heard], by a scan or paired, ends its reconnect
     *  wait ([ReconnectWait]). */
    @Synchronized
    fun start(name: String, mac: String, heard: Boolean = false) {
        if (cameraLightJob?.isActive == true) {
            if (heard && mac.equals(jobMac, ignoreCase = true)) sighting.trySend(Unit)
            return
        }
        // The last loop's (`aSightingInTheLastLoopDoesNotShortenTheNextOnesWait`).
        sighting.tryReceive()
        Log.i(TAG, "starting camera light link to $name ${LogRedaction.mac(mac)}")
        journal("camera link start $name")
        jobMac = mac
        jobName = name
        val job = scope.launch {
            loopLock.withLock {
                forgetAnotherCamerasLight(mac)
                runCameraLightConnection(mac, name)
            }
        }
        cameraLightJob = job
        // On completion, not from the loop, which start() still counts as active
        // (`theCameraPickedDuringASessionCanStartAsTheOldLoopEnds`). A cancel
        // is stop()'s and tells nobody (`aLoopTheAppStopsAsksForNoOther`).
        job.invokeOnCompletion { cause -> if (cause == null) onLoopExit() }
    }

    /** Whether the rider wants the app to connect to [mac] and set its light. A
     *  device picked as both radar and camera is the radar's
     *  (`DashcamSwitchOffServiceTest.theRadarPickedAsTheCameraTooGetsNoCameraLink`). */
    fun wanted(mac: String?): Boolean = prefs.autoLightModeEnabled &&
        mac != null &&
        prefs.activeDashcamMac.equals(mac, ignoreCase = true) &&
        !prefs.radarMac.equals(mac, ignoreCase = true)

    /**
     * Ends the loop when the settings no longer want its camera ([wanted]).
     * Nothing else reads them while an attempt waits for its camera, which it
     * does without limit
     * (`aWaitingLinkIsDroppedWhenTheRiderSwitchesItsCameraOff`,
     * `aWaitingLinkToTheOldCameraDoesNotHoldUpTheNewOne`). A camera past its
     * handshake keeps that session until it drops, deliberately
     * (`aConnectedCameraKeepsItsSessionWhenItIsSwitchedOff`).
     */
    @Synchronized
    fun dropUnlessWanted() {
        if (!isActive() || wanted(jobMac) || connectionHandshaken?.get() == true) return
        recordUnwantedExit()
        stop()
    }

    /**
     * [mac] was just paired: a running loop for it that has no connection
     * starts afresh. An unpairing heard only after the camera is paired again
     * leaves one running. In AOSP, unpairing a device drops a connection still
     * pending to it and tells the app nothing, so a loop waiting then would
     * wait for good (`aCameraPairedAgainWhileItsLinkWaitsIsConnectedAfresh`).
     * A camera connected, its handshake done or not, is left alone
     * (`aPairingLeavesACameraThatIsStillConnectingAlone`,
     * `aPairingLeavesAConnectedCamerasSessionAlone`).
     */
    @Synchronized
    fun restartIfNotConnected(mac: String) {
        val name = jobName ?: return
        val linkMac = jobMac ?: return
        if (!isActive() || !mac.equals(linkMac, ignoreCase = true) || !wanted(linkMac) || connectionUp?.get() == true) return
        stop()
        start(name, linkMac)
    }

    /**
     * [mac] has left the paired list: ends a running loop for it, connected or
     * waiting. A loop left running reconnects and sets the light of a camera the
     * rider unpaired, and a connected camera does not advertise, so it cannot
     * be paired again
     * (`DashcamSwitchOffServiceTest.aCameraUnpairedWhileItsLinkWaitsIsLetGo`,
     * `aConnectedCameraUnpairedHasItsSessionEnded`,
     * `aCameraUnpairedBetweenAttemptsIsNotConnectedAgain`). A stop tells
     * [onLoopExit] nothing, so the caller starts any other camera.
     */
    @Synchronized
    fun dropIfUnpaired(mac: String) {
        if (!isActive() || !mac.equals(jobMac, ignoreCase = true)) return
        Log.i(TAG, "camera no longer paired; exiting")
        journal("camera link exit: no longer paired")
        stop()
    }

    /** [mac] was unpaired: the next loop for it starts as for a new camera, so
     *  the light of one paired again is set whatever was pressed before
     *  (`DashcamSwitchOffServiceTest.aPressDoesNotOutliveTheCamerasPairing`). */
    fun forgetLight(mac: String) {
        if (mac.equals(lightStateMac, ignoreCase = true)) lightStateMac = null
    }

    private fun recordUnwantedExit() {
        Log.i(TAG, "camera link no longer wanted; exiting")
        if (prefs.autoLightModeEnabled) {
            journal("camera link exit: no longer the selected camera")
        } else {
            journal("camera link exit: auto-switch off")
        }
    }

    /** One camera's button press, last mode and spent alert are not the next
     *  one's (`aPressOnOneCameraDoesNotHoldTheNextOnesLight`,
     *  `theNextCamerasFirstModeIsNotReadAgainstTheLastOnes`,
     *  `theNextCamerasFailureAlertsInFull`). */
    private fun forgetAnotherCamerasLight(mac: String) {
        val held = lightStateMac
        if (mac == held) return
        if (cameraLightUserOverride) {
            if (held == null) journal("camera light press forgotten: unpaired") else journal("camera light press forgotten: another camera")
        }
        lightStateMac = mac
        cameraLightUserOverride = false
        cameraLightLastWrittenMode = null
        synchronized(lightFailLock) { lightFailAlerted = false }
    }

    /** True while the connection coroutine is live. */
    fun isActive(): Boolean = cameraLightJob?.isActive == true

    /** True while a front-camera GATT link is up (post service-discovery). */
    fun isGattActive(): Boolean = cameraLightGatt.get() != null

    /** Ends the loop: on service destroy, as Bluetooth goes off or comes on,
     *  when the settings no longer want it, when its camera is unpaired, or for
     *  [restartIfNotConnected]. */
    fun stop() {
        connectionEndedByApp?.set(true)
        cameraLightJob?.cancel()
    }

    @SuppressLint("MissingPermission")
    private suspend fun runCameraLightConnection(mac: String, name: String) {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val device = try {
            btMgr.adapter?.getRemoteDevice(mac)
        } catch (_: Throwable) {
            null
        } ?: return

        var backoffMs = RADAR_RECONNECT_BACKOFF_INITIAL_MS
        discoveryUnansweredJournalled = false
        lastConnectionThrew = false
        try {
            while (true) {
                // The captured mac, not merely a non-null one: a rider who turns
                // the ownership switch off mid-session, or picks a different
                // camera, must not leave this loop reconnecting to the old one.
                // Between sessions; [dropUnlessWanted] ends an attempt still
                // waiting.
                // `aCameraTheRiderSwitchedOffIsNeverConnectedTo` and
                // `aLiveLinkDropsWhenItIsNoLongerTheSelectedCamera` pin the two
                // entries.
                if (!wanted(mac)) {
                    recordUnwantedExit()
                    return
                }
                Log.i(TAG, "connect attempt to $name ${LogRedaction.mac(mac)}")
                lastSessionGood = false
                val quickReconnect = connectAndRunCameraLight(device, name)
                if (lastSessionGood) backoffMs = RADAR_RECONNECT_BACKOFF_INITIAL_MS
                val delayMs = ReconnectLoopPlanner.nextDelayMs(backoffMs, quickReconnect)
                Log.i(TAG, "reconnecting in ${delayMs}ms")
                reconnectWait.await(delayMs, sighting)
                backoffMs = if (!quickReconnect) {
                    ReconnectLoopPlanner.grow(
                        backoffMs = backoffMs,
                        nowMs = clock(),
                        offSinceMs = radarOffSinceMs(),
                        longOfflineThresholdMs = prefs.radarLongOfflineThresholdMinutes * 60_000L,
                        longOfflineCapMs = prefs.radarLongOfflineCapSec * 1_000L,
                    )
                } else {
                    RADAR_RECONNECT_BACKOFF_INITIAL_MS
                }
            }
        } finally {
            dashcamLink.markDashcamLinkGone()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndRunCameraLight(device: BluetoothDevice, name: String): Boolean {
        val notifyChannel = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        // Read on the binder thread that delivers the disconnect.
        val handshakeDone = AtomicBoolean(false).also { connectionHandshaken = it }
        val endedByApp = AtomicBoolean(false).also { connectionEndedByApp = it }
        val up = AtomicBoolean(false).also { connectionUp = it }
        val episodeJournalled = lastConnectionThrew
        val queue = BleOpQueue(
            onSubmitThrew = { kind, e ->
                if (!episodeJournalled) journal("camera GATT $kind threw ${e.className()}; op failed")
            },
            // A throw can leave the client busy, so every later op on it would
            // fail. After the handshake the app ends the link on any throw, and
            // the next connection, on a fresh client, backs off
            // (`aLightWriteThatThrowsEndsTheLinkAndTheNextOneBacksOff`,
            // `aThrowAfterOneTheHandshakeToleratedStillEndsTheLink`,
            // `aThrowTheHandshakeToleratesLeavesTheLinkUp`). Marked app-ended
            // before the close, so a disconnect landing before the teardown is
            // no switch-off (`aSwitchOffStatusAfterAThrowEndedTheLinkIsNoSwitchOff`).
            onEachSubmitThrow = {
                if (handshakeDone.get()) {
                    endedByApp.set(true)
                    notifyChannel.close()
                }
            },
        )
        val discovery = ServiceDiscovery()
        val connection = Any()
        // Set by the disconnect callback before it fails the pending write, so
        // a set that failed because of it reads the link as gone.
        val linkDown = AtomicBoolean(false)
        val gattClose = gattCloser { journal("camera GATT close threw ${it.className()}") }

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                journal("camera conn state status=$status newState=$newState")
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        up.set(true)
                        discovery.request(g)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        up.set(false)
                        linkDown.set(true)
                        // Before notifyChannel.close(), which lets the connection's
                        // finally run and set endedByApp.
                        val adapterOn = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                            ?.adapter?.state == BluetoothAdapter.STATE_ON
                        if (isSwitchOff(status, adapterOn, handshakeDone.get(), endedByApp.get())) {
                            dashcamLink.markDashcamSwitchedOff(device.address)
                        }
                        cameraLightGatt.compareAndSet(connection, null)
                        queue.cancel()
                        notifyChannel.close()
                        discovery.finish(false)
                        gattClose.close()
                    }
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                discovery.finish(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                queue.onDescriptorWrite(d, status)
            }

            @Deprecated("API < 33 compat")
            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                queue.onCharacteristicRead(ch, ch.value ?: ByteArray(0), status)
            }

            override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                queue.onCharacteristicRead(ch, value, status)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                queue.onCharacteristicWrite(ch, status)
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                queue.onMtuChanged(mtu, status)
            }

            @Deprecated("API < 33 compat")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                notifyChannel.trySend(ch.uuid to (ch.value ?: ByteArray(0)))
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                notifyChannel.trySend(ch.uuid to value)
            }
        }

        var connectThrew = false
        val gatt = openGatt(context, device, true, cb) {
            connectThrew = true
            journal("camera connectGatt threw ${it.className()}")
        } ?: run {
            if (!connectThrew) {
                Log.w(TAG, "connectGatt returned null")
                journal("camera connectGatt returned null")
            }
            recordPreDiscoveryExit(RadarLinkController.NO_GATT)
            return false
        }
        gattClose.attach(gatt)

        val queueJob = scope.launch { queue.run() }

        // The initial set and the dusk or dawn switch, which a link's end
        // cancels without waiting on them.
        val jobs = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val lightSwitch = WakeTimer(context.getSystemService(AlarmManager::class.java), jobs, "BikeRadar:camera-light-switch")
        return try {
            when (discovery.await()) {
                ServiceDiscovery.Outcome.DISCOVERED -> discoveryUnansweredJournalled = false
                ServiceDiscovery.Outcome.FAILED -> {
                    Log.w(TAG, "service discovery failed")
                    journal("camera services discovery failed")
                    recordPreDiscoveryExit(RadarLinkController.DISCOVERY_FAILED)
                    return false
                }
                ServiceDiscovery.Outcome.NOT_ANSWERED -> {
                    if (!discoveryUnansweredJournalled) {
                        journal("camera services discovery not answered in ${SERVICES_DISCOVERY_BOUND_MS}ms")
                        discoveryUnansweredJournalled = true
                    }
                    recordPreDiscoveryExit(RadarLinkController.DISCOVERY_UNANSWERED)
                    return false
                }
            }

            cameraLightGatt.set(connection)
            val offSince = cameraLightOffSinceMs
            // The rider's parked time as it is now
            // (`aPressIsForgottenAtTheParkedTimePickedWhileTheCameraIsOff`).
            if (CameraLightOverrideDecider.shouldClearOverride(offSince, clock(), prefs.radarLongOfflineThresholdMinutes * 60_000L)) {
                if (cameraLightUserOverride) journal("camera light press forgotten: off past the parked time")
                cameraLightUserOverride = false
                // With it, or a report before the next set lands is read against
                // the last session's mode
                // (`aCameraBackAfterTheParkedTimeIsNotReadAgainstItsLastSession`).
                cameraLightLastWrittenMode = null
                Log.i(TAG, "override cleared after ${(clock() - (offSince ?: 0)) / 1000}s off")
            }
            // A new ride for the failure alert is the camera back after the
            // new-ride gap, read on the camera's own off time so it holds with no
            // radar (`aFailureOnANewRideAlertsInFullAgain`,
            // `aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry`,
            // `theNewRideGapIsNotTheRidersParkedTime`).
            if (offSince != null &&
                RideSummaryNotificationDecider.shouldStartNewRide(clock() - offSince, RideSummaryNotificationDecider.NEW_RIDE_GAP_MS)
            ) {
                synchronized(lightFailLock) { lightFailAlerted = false }
            }
            Log.i(TAG, "connected, running handshake")

            val handshakeAbort = EnablingSequence.runHandshake(
                gatt,
                queue,
                notifyChannel,
                DeviceVariant.FRONT_CAMERA,
                // The camera notifies its level only when it changes, and a
                // sighting starts no battery read while this link runs
                // (`theHandshakesBatteryReadIsSentWithNoNotify`).
                onBatteryPct = { pct -> publishBattery(name, pct) },
                // Debug builds only: the script lines carry the raw handshake
                // exchange with the camera, which no release sink records.
            ) { msg -> if (BuildConfig.DEBUG) Log.d(TAG, msg) }

            recordLinkProbe(gatt, handshakeAbort ?: RadarLinkController.HANDSHAKE_OK)

            if (handshakeAbort != null) {
                // As the radar's: a call that threw can throw again on the
                // next connection, so that one backs off
                // (`aHandshakeWhoseGattCallThrowsBacksOff`).
                if (queue.anySubmitThrew) {
                    Log.w(TAG, "handshake failed after a GATT call threw; backing off")
                    if (!episodeJournalled) journal("camera handshake failed at $handshakeAbort after a GATT call threw (backoff)")
                    return false
                }
                Log.w(TAG, "handshake failed; closing for quick reconnect")
                journal("camera handshake failed at $handshakeAbort (quick reconnect)")
                return true
            }

            // A setting changed during the handshake can get here before
            // [dropUnlessWanted] does (`aCameraSwitchedOffDuringItsHandshakeGetsNoLight`).
            if (!wanted(device.address)) {
                Log.i(TAG, "camera no longer wanted after its handshake; closing")
                return false
            }

            Log.i(TAG, "handshake complete; subscribing mode-state notify")
            journal("camera handshake complete")
            // Heard first: a switch-off landing between the two is then not
            // counted, rather than counted and at once cleared.
            dashcamLink.markDashcamHeard(device.address)
            handshakeDone.set(true)
            // A sighting so far is of the camera now connected; a later one is
            // of its return
            // (`aSightingFromBeforeTheHandshakeDoesNotShortenTheWaitAfterTheSession`,
            // `aSightingDuringTheSessionEndsTheWaitAfterIt`).
            sighting.tryReceive()
            // Not at discovery, or an attempt whose handshake fails would start
            // the off time over (`aFailedHandshakeDoesNotRestartThePressesTimeLimit`).
            cameraLightOffSinceMs = null
            // As at the radar's handshake: a live area only with an app screen
            // open, else the saved one (LocationCache).
            LocationCache.refreshIfStale(context)
            val ch14 = gatt.getService(Uuids.SVC_CONTROL)?.getCharacteristic(Uuids.SETTINGS_14)
            // With no subscribe, this link's presses go unseen.
            if ((ch14 == null || !queue.writeCccd(gatt, ch14)) && !linkDown.get() && !endedByApp.get()) {
                journal("camera light state subscribe failed")
            }

            val lightSlugEarly = slug(name)
            val lightMacEarly = gatt.device?.address
            if (lightMacEarly != null) macToSlug[lightMacEarly] = lightSlugEarly
            haPublisher.offerFrontMode(ha, lightSlugEarly, name, null)

            val controller = CameraLightController(gatt, queue)
            val nowMs = wallClock()
            val today = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            // Manual coordinates (if set) -> the approximate area -> London. The
            // resolver re-validates every input, so a corrupt pref can't reach
            // the solar calc.
            val resolved = RideLocationResolver.resolve(
                prefs.manualLocationLat,
                prefs.manualLocationLon,
                LocationCache.current(),
            )
            val sunriseMs = SunsetCalculator.sunriseEpochMs(today, resolved.lat, resolved.lon)
            val sunsetMs = SunsetCalculator.sunsetEpochMs(today, resolved.lat, resolved.lon)
            val isNight = SunsetCalculator.isNight(nowMs, sunriseMs, sunsetMs)

            // The radar tail light's plan, but not its timer, via the shared
            // pure LightAutoModeDecider: DAY -> cameraLightDayMode, NIGHT ->
            // cameraLightNightMode. A manual side-button override suppresses both
            // the initial apply and the scheduled flip; the flip also re-checks
            // the override, the link and the settings when it falls due.
            val plan = LightAutoModeDecider.plan(nowMs, sunriseMs, sunsetMs, isNight, cameraLightUserOverride)
            // Provenance only, never the coordinates: this goes to release logcat.
            Log.i(TAG, "auto-mode: night=$isNight override=$cameraLightUserOverride location=${resolved.source}")

            fun linkGone() = linkDown.get() || endedByApp.get()

            // An answered read of the camera's battery: the link's proof of life.
            // False after the queue's own op timeout, if the read was not
            // submitted, if the link ended, or if the camera answered with an
            // error status. A camera with no battery characteristic never proves
            // itself, so its failure is never reported, deliberately
            // (`aCameraWithNoBatteryToReadNeverProvesItAnswers`). On a phone, after
            // a write the camera never answered, the platform's GATT client stays
            // busy until its own timeout, so this read is usually refused at submit
            // and nothing is reported; that leaves
            // `unansweredWritesAreReportedOnceTheCameraAnswersARead` covering a
            // late answer.
            suspend fun linkAnswers(): Boolean {
                val battery = gatt.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY) ?: return false
                return queue.read(gatt, battery) != null
            }

            // The mode that failed and the landed-write count at its failure, or
            // null when the set landed.
            suspend fun setLight(phase: LightAutoModeDecider.Phase, label: String): Pair<CameraLightMode, Int>? {
                val mode = if (phase == LightAutoModeDecider.Phase.NIGHT) {
                    prefs.cameraLightNightMode
                } else {
                    prefs.cameraLightDayMode
                }
                fun endedWithTheLink() = journal("camera light $phase mode=$mode ended with the link")
                val setting = Setting(mode)
                cameraLightSetting.set(setting)
                // A press of the light's button does not stop the remaining tries,
                // deliberately: the app cannot tell a press from any other change
                // of mode the camera makes, and stopping on one would leave the
                // light in that mode
                // (`aPressDuringATryDoesNotStopTheRemainingTries`).
                val ok = try {
                    applyWithRetry { controller.setMode(mode) }.also { if (it) cameraLightLastWrittenMode = mode }
                } catch (e: CancellationException) {
                    // Only a link's end cancels a set.
                    endedWithTheLink()
                    throw e
                } finally {
                    cameraLightSetting.compareAndSet(setting, null)
                }
                val landedAtFailure = lightWritesLanded
                Log.i(TAG, "$label mode=$mode applied=$ok")
                if (!ok && linkGone()) endedWithTheLink() else journal("camera light $phase mode=$mode applied=$ok")
                if (ok) {
                    haPublisher.offerFrontMode(ha, lightSlugEarly, name, mode.name)
                    lightWriteLanded()
                }
                return if (ok) null else mode to landedAtFailure
            }

            // Beside the notify loop below, so a write left unanswered cannot
            // hold the camera's notifications
            // (`anUnansweredLightSetDoesNotHoldTheCamerasNotifications`). Its
            // report is a job of its own, so the setup ends with its writes.
            val setup = jobs.launch {
                if (plan.initial != null) {
                    setLight(plan.initial, "initial")?.let { (mode, landed) ->
                        jobs.launch { reportFailedSet(mode, landed, ::linkGone, ::linkAnswers) }
                    }
                } else {
                    Log.i(TAG, "initial mode skipped (manual override active)")
                    journal("camera light left alone: auto-mode is held off")
                }
            }
            val flipAt = plan.flipAtMs
            val flipTo = plan.flipTo
            if (flipAt != null && flipTo != null) {
                // The timer's alarm keeps the phone awake only until this block
                // returns. No lock is taken for the write, deliberately, so one
                // refused or unanswered at first can wait for the next wake.
                lightSwitch.setAfter(flipAt - nowMs) {
                    jobs.launch {
                        // After the initial set, which may still be retrying
                        // (`aFlipDueDuringTheInitialSetComesAfterIt`).
                        setup.join()
                        // The session outlives the settings that asked for it; its
                        // switch does not
                        // (`theSunsetSwitchWritesNothingToACameraTheRiderSwitchedOff`).
                        if (isGattActive() && !cameraLightUserOverride && wanted(device.address)) {
                            val (mode, landed) = setLight(
                                flipTo,
                                if (flipTo == LightAutoModeDecider.Phase.NIGHT) "sunset" else "sunrise",
                            ) ?: return@launch
                            reportFailedSet(mode, landed, ::linkGone, ::linkAnswers)
                        }
                    }
                }
            }

            // The mode last reported on this connection. A press is a change from
            // it (`aPressBackToTheModeTheCameraCameUpInIsAPress`): the camera also
            // reports its own mode because it was subscribed to, before, during or
            // after the first write
            // (`theCamerasOwnReportBeforeThePlanIsNotAPress`,
            // `theCamerasOwnReportAfterTheWritesAnswerIsNotAPress`).
            var reported: CameraLightMode? = null
            var changeJournalled = false
            for ((uuid, bytes) in notifyChannel) {
                when (uuid) {
                    Uuids.CHAR_BATTERY -> {
                        val pct = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: continue
                        publishBattery(name, pct)
                    }
                    Uuids.SETTINGS_14 -> {
                        val mode = CameraLightController.parseModeStateNotify(bytes) ?: continue
                        if (BuildConfig.DEBUG) Log.d(TAG, "mode-state notify: $mode")
                        val changed = CameraLightOverrideDecider.isChange(reported, mode)
                        reported = mode
                        // The setting first: a set stores the landed mode and then
                        // clears the setting, so read in the other order a frame
                        // between the two reads sees the old landed mode and no
                        // setting, and takes the echo for a press. No test can
                        // reach it on a single-threaded dispatcher.
                        val setting = cameraLightSetting.get()?.mode
                        val expected = cameraLightLastWrittenMode
                        if (changed && mode != setting && CameraLightOverrideDecider.isOverride(expected, mode)) {
                            cameraLightUserOverride = true
                            // Once a link (`eachLinksFirstChangeOnTheCameraIsJournalled`).
                            if (!changeJournalled) {
                                changeJournalled = true
                                Log.i(TAG, "override detected: expected=$expected device=$mode")
                                journal("camera light changed on the camera: auto-mode holds off")
                            }
                        }
                        haPublisher.offerFrontMode(ha, lightSlugEarly, name, mode.name)
                    }
                }
            }
            // Before the finally, which marks every end the app's.
            lastSessionGood = !endedByApp.get()
            false
        } finally {
            // Its alarm is not one of [jobs] (`aLinksEndTakesItsSwitchsAlarmAway`).
            lightSwitch.cancel()
            // Whatever ended it, a callback after this is the app's close
            // (`aLinkEndedByItsScopeIsNoSwitchOff`).
            endedByApp.set(true)
            connectionHandshaken = null
            connectionUp = null
            dashcamLink.markDashcamLinkDown()
            cameraLightGatt.compareAndSet(connection, null)
            if (cameraLightOffSinceMs == null) cameraLightOffSinceMs = clock()
            lastConnectionThrew = queue.anySubmitThrew
            jobs.cancel()
            queueJob.cancel()
            queue.cancel()
            gattClose.close()
        }
    }

    /** One camera battery reading, the handshake's or a notify's. The bus
     *  refuses 0xFF and the like, and then nothing is sent
     *  (`aBatteryByteThatIsNotAPercentageGoesNowhere`). */
    private fun publishBattery(name: String, pct: Int) {
        val s = slug(name)
        if (!BatteryStateBus.update(BatteryEntry(s, name, pct))) {
            // Still seen; a camera with no earlier valid reading still reads as
            // not seen (`aRefusedBatteryByteStillMarksTheCameraSeen`).
            BatteryStateBus.markSeen(s)
        } else if (!prefs.isPaused) {
            haPublisher.offerBattery(name, pct)
        }
    }

    /** An ACKed light write is taken as the end of the fault: the entry leaves
     *  the shade and the next failure alerts in full
     *  (`aLandedSetTakesTheFailureOffTheShade`, `aFailureAfterALandedSetAlertsAgain`). */
    private fun lightWriteLanded() = synchronized(lightFailLock) {
        lightWritesLanded++
        lightFailAlerted = false
        notifications.cancelLightFail()
    }

    /**
     * Reports a failed set once the camera has answered a read of its battery
     * since the failure ([linkAnswers]). The queue reports a write the camera
     * refused and one it never answered alike, so every failure waits on that
     * read, which gives up at the queue's own op timeout: a camera out of
     * range but not yet flagged disconnected reports nothing
     * (`unansweredWritesAreReportedOnceTheCameraAnswersARead`,
     * `unansweredWritesAndAnUnansweredReadReportNothing`,
     * `aRefusedSetWhoseFollowingReadGoesUnansweredReportsNothing`). A link
     * flagged down or ended by the app, a press of the light's button (read as
     * one only once a set has landed since the camera was last off for the
     * rider's parked time), or a write landed since the failure ends the report
     * (`aSetTheLinksEndFailedReportsNothingBeforeTheTeardownReachesIt`,
     * `aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`,
     * `aPressDuringTheSetLeavesTheAlertedEntryAsItWas`, and for a press that
     * lands before the read is answered
     * `aPressWhileTheProofReadIsPendingReportsNothing`). A camera with no
     * battery characteristic never answers the read, so reports nothing
     * (`aCameraWithNoBatteryToReadNeverProvesItAnswers`). With nothing
     * holding the tone it is posted alerting at once; otherwise silent, then
     * alerting with the tone once the audio is free and the same checks still
     * pass (`aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`,
     * `aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
     * `aHeldFailToneNeverSoundsOnceTheLinkEnds`,
     * `aHoldEndingAsTheCameraDisconnectsPostsNothingMore`,
     * `aPressDuringTheHoldLeavesTheSilentPostOnly`). After an alert, until a
     * write lands or a new ride starts, it is posted silent only, at once
     * (`aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain`). No test
     * reaches a cancel landing just as the wait returns, which the isActive
     * check covers.
     */
    private suspend fun reportFailedSet(
        mode: CameraLightMode,
        landedAtFailure: Int,
        linkGone: () -> Boolean,
        linkAnswers: suspend () -> Boolean,
    ) {
        // A landed write is read where a post is made, under the lock.
        fun landedSince() = lightWritesLanded != landedAtFailure
        fun due() = !linkGone() && !cameraLightUserOverride
        if (!linkAnswers() || !due()) return
        if (!lightFailAlerted) {
            val quiet = lightFailToneQuiet(context, prefs, wallClock, cueSounding)
            if (!quiet.first()) {
                synchronized(lightFailLock) {
                    if (landedSince()) return
                    postLightModeFailNotification(mode, silent = true)
                }
                quiet.first { it }
            }
            if (!currentCoroutineContext().isActive || !due()) return
        }
        val alert = synchronized(lightFailLock) {
            if (landedSince()) return
            val first = !lightFailAlerted
            lightFailAlerted = true
            postLightModeFailNotification(mode, silent = !first)
            first
        }
        if (alert) playLightFailTone(TAG, "dashcam light")
    }

    private fun postLightModeFailNotification(mode: CameraLightMode, silent: Boolean) {
        val modeName = context.getString(
            when (mode) {
                CameraLightMode.HIGH -> R.string.settings_lightmode_high
                CameraLightMode.MEDIUM -> R.string.settings_lightmode_medium
                CameraLightMode.LOW -> R.string.settings_lightmode_low
                CameraLightMode.NIGHT_FLASH -> R.string.settings_lightmode_night_flash
                CameraLightMode.DAY_FLASH -> R.string.settings_lightmode_day_flash
                CameraLightMode.OFF -> R.string.settings_lightmode_off
            },
        )

        notifications.postLightFail(modeName, silent)
    }

    companion object {
        private const val TAG = "BikeRadar.Light"

        /** What one phone reported for one camera ending the link itself: 19,
         *  and 257 after an OS update (257 is also Android's GATT_FAILURE).
         *  Kept apart from the radar's `RadarLeftOnDecider.REMOTE_END_STATUSES`. */
        private val SWITCH_OFF_STATUSES = setOf(19, 257)

        /** A disconnect counted as the camera switched off: one of those
         *  statuses, with Bluetooth on, on a connection whose handshake
         *  completed and that the app did not end. A link still in setup can
         *  end the same way with the camera still on; any other status changes
         *  nothing (`onlyTheCamerasOwnEndingCountsAsASwitchOff`). */
        internal fun isSwitchOff(status: Int, adapterOn: Boolean, handshakeDone: Boolean, endedByApp: Boolean): Boolean = status in SWITCH_OFF_STATUSES && adapterOn && handshakeDone && !endedByApp
    }
}
