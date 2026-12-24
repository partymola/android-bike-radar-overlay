// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarControlBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * The boundary to the [RadarLinkState] owned by [RadarLinkCoordinator] (the sole
 * writer of the state flow). The controller signals the link edges through this
 * gateway and reads a snapshot for the two fields its connection loop needs
 * (radarGattActive for the light-flip guard, radarOffSinceMs for the
 * reconnect-backoff cap).
 */
internal interface RadarLinkStateGateway {
    /** Service discovery succeeded: the link to [mac] is open. Nothing more;
     *  its readers are listed on [RadarLinkState.radarGattActive]. */
    fun markLinkOpen(mac: String)

    /** The radar's first data frame on this connection, called once. A radar
     *  that opens the link and never streams must not reach this, or the
     *  dead-radar warnings read it as up (`RadarLinkStreamingTest`).
     *  True when it starts a new ride ([RadarLinkState.newRideAtConnect]). */
    fun markConnected(): Boolean

    /** [loss] is what the disconnect callback measured on a V2 link that
     *  streamed and that the app did not end; every other edge has none
     *  (`theDisconnectCallbackHandsTheLossToTheGateway`,
     *  `aLegacyLinkLostJournalsItsGapToo`). */
    fun markDisconnected(loss: LinkLoss? = null)

    fun snapshot(): RadarLinkState
}

/**
 * Owns the rear-radar BLE link: the bond-state watch, the start/reconnect
 * lifecycle, the GATT connect -> AMV handshake -> notify->decode->RadarStateBus
 * loop, the data-flow watchdog, the radar tail-light auto-mode, and the
 * debug-only write-probe. Extracted from BikeRadarService last, because it is
 * the alert hot path and the most service-coupled subsystem.
 *
 * NOT to be confused with [RadarLightController], which only issues tail-light
 * mode-set writes over the link this class owns.
 *
 * The service keeps ownership of `scope` and the warm `AlertBeeper`, and
 * [RadarLinkCoordinator] owns the link state; all are reached here only through
 * injected collaborators (scope passed in, the alert path lives in
 * [OverlayPipeline], the link state via [RadarLinkStateGateway]).
 */
@SuppressLint("MissingPermission")
internal class RadarLinkController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val captureLog: CaptureLogManager,
    private val overlayPipeline: OverlayPipeline,
    private val haPublisher: HaPublisher,
    private val notifications: ServiceNotifications,
    private val linkState: RadarLinkStateGateway,
    private val macToSlug: MutableMap<String, String>,
    private val slug: (String) -> String,
    /** Always-on link-event sink ([LinkEventJournal]); unlike the capture
     *  log it records the attempts that never produced a connection. */
    private val journal: (String) -> Unit,
    /** Monotonic clock for the V2 data-flow watchdog, the frame receipt
     *  stamp and the light hold's time limit. Injected as
     *  elapsedRealtime so an NTP/DST wall-clock jump can't make a
     *  silently-dead radar look alive or mis-clear the rider's picked light
     *  mode. */
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** Wall clock, separate from [clock] because the connection probe's stamp
     *  has to survive a reboot and be comparable with the other timestamps in
     *  a diagnostic bundle, and the tail-light plan is set against sunrise and
     *  sunset; elapsedRealtime is neither. Injected so a test can pin both
     *  rather than race them. */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** GATT opener seam, defaulting to the shared LE-transport [connectGattLe].
     *  Injected only by the Robolectric harness so a test can capture the
     *  connection's [BluetoothGattCallback] and drive the callbacks by hand;
     *  production keeps the real connect path unchanged. */
    private val openGatt: (Context, BluetoothDevice, Boolean, BluetoothGattCallback, (Throwable) -> Unit) -> BluetoothGatt? = ::connectGattLe,
    /** GATT-cache clear seam, defaulting to the reflection call. Injected so a
     *  test can drive BOTH outcomes, which no harness can otherwise reach:
     *  under Robolectric the hidden `refresh()` is absent, so the real call
     *  always returns false and every test would silently pin the
     *  refresh-failed branch - which is the branch that refuses the legacy
     *  fallback. Without this seam the fallback's own success path is
     *  unreachable from a test. */
    private val refreshGatt: (BluetoothGatt) -> Boolean = { g -> refreshGattCacheByReflection(g) },
    /** Any device newly paired, with its name if readable. The scan reports a
     *  device on its first match only, until it is lost, so a radar advertising
     *  before it was paired sends no new sighting; the service treats this as
     *  one. */
    private val onBonded: (mac: String, name: String?) -> Unit = { _, _ -> },
    /** The watched radar was unpaired: its loop has stopped, or another radar's
     *  start has taken its place. A replacement paired beside it was refused
     *  the running link's slot, and the scan does not report it again
     *  (`BikeRadarServiceRadarPairingTest.aReplacementPairedBesideTheOldRadarLinksWhenTheOldOneIsUnpaired`). */
    private val onBondLost: () -> Unit,
    /** Any device unpaired, the watched radar included, after its own handling. */
    private val onUnbonded: (mac: String) -> Unit = {},
    /** The connect wakelock, rationed by [RadarConnectHold]. */
    private val acquireConnectWakeLock: (capMs: Long) -> Unit = {},
    private val releaseConnectWakeLock: () -> Unit = {},
) {
    // The connection coroutine; single-slot, guarded by start()'s @Synchronized.
    @Volatile private var radarJob: Job? = null

    // Held by a connection loop from its first line to the end of its finally,
    // so a loop started while a cancelled one still tears down waits for it
    // rather than running beside it (`aStartDuringTheTeardownWaitsForIt`).
    // Taken inside the launched coroutine, never in start(), which is
    // @Synchronized and must not suspend.
    private val loopLock = Mutex()

    // The radar [radarJob] was started for. Set in [start], unlike
    // [currentRadarMac], so [followPin] and [start]'s replace decision know
    // it before the loop runs.
    @Volatile private var jobMac: String? = null

    /** What a loop's hold on the slot rests on. [named]: its radar was
     *  sighted, paired, pinned or replayed from the cache. [streamed]: its
     *  first radar frame came. [heard]: its radar was sighted or paired, not
     *  yet acted on. One per loop, so an old loop's late frame cannot count
     *  for the next one. */
    private class SlotHold(@Volatile var named: Boolean) {
        @Volatile var streamed = false
        val heard = Channel<Unit>(Channel.CONFLATED)
    }

    // [radarJob]'s.
    @Volatile private var slotHold = SlotHold(named = true)

    // One for every loop, so a restarted loop gets no fresh ration.
    private val connectHold = RadarConnectHold(
        acquire = acquireConnectWakeLock,
        release = releaseConnectWakeLock,
        onSpent = { journal("radar connect hold spent; the phone can sleep while the radar connects") },
        clock = clock,
    )

    // True while [followPin] waits for the old loop to finish: a sighting of
    // the old radar then must not take the slot the pinned radar is about to
    // start in (`aSightingDuringTheCutStartsNothingBesideTheOldTeardown`).
    @Volatile private var replacingLink = false

    private val followPinLock = Mutex()

    // MAC currently driven by the link, exposed read-only so the overlay/HA
    // lambdas can resolve the slug.
    @Volatile var currentRadarMac: String? = null
        private set

    // True when the user un-paired the radar in system settings. The reconnect
    // loop bails out instead of looping forever; cleared on re-pair / restart.
    @Volatile private var bondLost = false

    /**
     * The radar whose bond state we are watching, which is NOT the same
     * question as [currentRadarMac] ("which radar are we linked to right
     * now", read by the HA and overlay paths to attribute battery and MQTT).
     *
     * They were one field, and that deadlocked re-pairing: losing the bond
     * cleared the MAC, the receiver matches on the MAC, so the BOND_BONDED
     * branch that clears [bondLost] could never run, and [start] refuses
     * while [bondLost]. This one survives disconnect, so a re-pair on the
     * same address is still recognised from the broadcast.
     *
     * It is not sufficient on its own, and is not the gate's only lift: a
     * re-pair can land on a different address, and a sighting of a second
     * radar moves this field on. [start]'s adapter query covers both.
     */
    @Volatile private var bondWatchMac: String? = null

    // Latches the one-per-episode refusal journal line; cleared when the gate
    // lifts, so the next bond loss records again.
    @Volatile private var bondRefusalJournalled = false

    // Same latch for the reconnect line. Cleared at BOTH ends like the bond one
    // above: at the top of each reconnect loop, and again once a session
    // decodes. Clearing only on decode looks equivalent and is not - a second
    // loop that never decodes would then record no backoff line at all, which
    // is precisely the absent-radar case the journal is read for.
    @Volatile private var reconnectJournalled = false

    // Same latch for an unanswered discovery: once per reconnect episode,
    // cleared at the top of the loop and when a discovery succeeds
    // (`twoUnansweredDiscoveriesInARowJournalOneLineAndALinkStartsANewEpisode`).
    @Volatile private var discoveryUnansweredJournalled = false

    // Whether the last connection had a GATT call throw, so a throw on every
    // connection is journalled once per reconnect episode; a loop start, a
    // connection that streams, or one that reaches its teardown with no throw,
    // ends the episode
    // (`aGattCallThatThrowsOnEveryConnectionIsJournalledOncePerEpisode`,
    // `aConnectionThatThrewAndThenStreamedEndsTheEpisode`).
    @Volatile private var lastConnectionThrew = false

    // Watchdog clock when its counting starts and at each frame the loop
    // consumes. On a V2 link counting starts when the setup job ends.
    @Volatile private var lastV2FrameMs: Long = 0L

    // Owns the change-debounce and the per-answer since= stamps; see
    // LinkProbeRecorder, which the front camera shares.
    private val linkProbe = LinkProbeRecorder(
        load = { prefs.radarLinkProbe },
        store = { prefs.radarLinkProbe = it },
        wallClock = { wallClock() },
    )

    // Wall clock of the FIRST sighting of each distinct answer. A single
    // last-answer slot is not enough: a marginal link that stops at one step on
    // one attempt and another on the next differs from the previous answer
    // every time, so it would rewrite every 1.5 s and restamp on every flip -
    // and a flapping link is exactly the case the stamp is meant to describe.

    // True once this reconnect loop has cleared the GATT cache SUCCESSFULLY,
    // so the next discovery's table came from the device rather than from
    // Android's per-device cache. The legacy fallback requires it. Loop-scoped
    // rather than per-attempt so a genuine legacy radar pays the extra cycle
    // once, and reset by runRadarConnection so a fresh link re-earns it.
    //
    // Named for the guarantee, not the attempt: a refresh that FAILED leaves
    // the table exactly as untrustworthy as before, and a flag called
    // "refreshed" invites the next reader to set it either way.
    @Volatile private var legacyTableVerified = false

    // Set true when the current connection reaches the V2 decode loop; read
    // after connectAndRun returns to decide whether to reset the backoff.
    @Volatile private var lastConnectionReachedDecode = false

    /** The mode [type] the rider last picked with the button of the radar at
     *  [mac], or that a granted app set there since. A press makes a new hold,
     *  so an app's write asked for before it moves only the old one
     *  (`aPressWhileAGrantedAppsWriteAwaitsItsAnswerWins`). */
    private class LightHold(val mac: String, @Volatile var type: Int)

    // While set, auto-mode is held off, and each connect sets the held mode
    // again, unless it is Off or a type the app does not know: a radar switched
    // off and on can come back in its first one
    // (`aPressedModeIsSetAgainOnceAfterAShortOffAndOn`).
    private val radarLightHold = AtomicReference<LightHold?>()

    @Volatile private var radarLightOffSinceMs: Long? = null

    // Set when a tail-light failure alert goes out, cleared by a light write
    // that lands or a connect that starts a new ride. Here, not per
    // connection, so a flapping link alerts once a ride
    // (`aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry`). Written only
    // under [radarLightFailLock]; the one unlocked read decides only whether a
    // report waits on the hold.
    @Volatile private var radarLightFailAlerted = false

    // Light writes landed, counted so a report can tell one landed since its
    // failure. A landing and a report's post take the lock, since a granted
    // app's write lands on a binder thread.
    @Volatile private var radarLightWritesLanded = 0

    private val radarLightFailLock = Any()

    // Live radar GATT + queue, set once the control-service subscribes have
    // gone out and cleared in the connection finally. Used ONLY by the
    // debug-only write-probe.
    @Volatile private var liveRadarGatt: BluetoothGatt? = null

    @Volatile private var liveRadarQueue: BleOpQueue? = null

    private var bondReceiverRegistered = false
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            val mac = device?.address ?: return
            val watched = bondWatchMac?.equals(mac, ignoreCase = true) == true
            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
            when (state) {
                BluetoothDevice.BOND_NONE -> {
                    if (watched) {
                        onRadarBondLost(mac)
                        onBondLost()
                    }
                    onUnbonded(mac)
                }
                BluetoothDevice.BOND_BONDED -> {
                    val name = try {
                        device.name
                    } catch (_: SecurityException) {
                        // Nearby devices revoked; a pin still matches by address.
                        null
                    }
                    // The lift first, so the journal credits the broadcast and not
                    // start()'s adapter query, which would lift it too.
                    if (watched) {
                        liftBondGate(mac, via = "broadcast", name = name)
                        notifications.cancelBondLost()
                    }
                    onBonded(mac, name)
                }
            }
        }
    }

    fun registerBondReceiver() {
        if (bondReceiverRegistered) return
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            // Exported: the Bluetooth app sends this broadcast, not the system
            // uid, and a NOT_EXPORTED receiver never gets it. It is protected,
            // so no ordinary app can send it
            // (`theBondReceiverIsExportedSoTheBluetoothAppCanReachIt`).
            context.registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(bondReceiver, filter)
        }
        bondReceiverRegistered = true
    }

    private fun unregisterBondReceiver() {
        if (!bondReceiverRegistered) return
        try {
            context.unregisterReceiver(bondReceiver)
        } catch (_: Throwable) {}
        bondReceiverRegistered = false
    }

    /**
     * Called when the radar's bond is removed in system Bluetooth settings.
     * Stops the reconnect loop (which would otherwise spin forever against a
     * peer that will refuse the LESC handshake) and posts a notification so
     * the user knows why the link went silent.
     */
    @Synchronized
    private fun onRadarBondLost(mac: String) {
        // Checked again under the monitor: the receiver read the watched radar
        // before taking it, and a start for another radar may have run since.
        if (!mac.equals(bondWatchMac, ignoreCase = true)) return
        Log.w(TAG, "radar bond removed (${LogRedaction.mac(mac)}); stopping reconnect loop")
        journal("radar bond removed; reconnect loop stopped")
        bondLost = true
        // Armed at the START of the episode, not only cleared at its end.
        // liftBondGate is not synchronized and runs on the main thread while
        // start() runs on IO, so a lift landing between start()'s read of
        // bondLost and its write of the latch would leave the latch set with
        // the gate clear - and the NEXT genuine bond loss would then journal
        // nothing at all. Clearing here makes the invariant local.
        bondRefusalJournalled = false
        // The slot is left as it is: a cancelled job reads inactive, so the
        // next start() replaces it.
        radarJob?.cancel()
        linkState.markDisconnected()
        notifications.postBondLost()
    }

    /**
     * Start the link to [mac], unless a loop already runs. A running loop gives
     * way when [bondedMacs] holds [mac] and not the linked radar
     * ([RadarSelection.shouldReplaceUnpairedLink]), since no bond-removed
     * broadcast comes for an address already unpaired to end that loop. One
     * started as a [guess], which nothing but being the only radar paired
     * names, gives way until something names its radar: to a radar
     * [justPaired] always, to one sighted until its own has streamed
     * (`aGuessThatStreamedGivesWayToAPairing`,
     * `aGuessThatStreamedKeepsItsLinkFromASightingAfterADropToo`). A guess
     * itself takes an empty slot only: its paired list can be older than the
     * running loop (`aGuessOnAStalePairedListLeavesARunningLoopAlone`).
     *
     * The old loop is cancelled and a press on its light does not carry over
     * (`aStartForAPairedRadarEndsALinkToAnUnpairedOne`); the new loop takes the
     * loop lock, so it waits out the old one's teardown
     * (`aStartDuringTheTeardownWaitsForIt`). The cut is an ordinary
     * disconnect, as in [followPin]: the rear is uncovered until the new
     * radar's first frame.
     *
     * A running loop whose radar is [sighted] or [justPaired] ends its
     * reconnect wait ([waitToReconnect]).
     */
    @Synchronized
    fun start(
        name: String,
        mac: String,
        bondedMacs: Set<String> = emptySet(),
        guess: Boolean = false,
        justPaired: Boolean = false,
        sighted: Boolean = false,
    ) {
        if (replacingLink) return
        val running = radarJob?.takeIf { it.isActive }
        if (running != null) {
            if (guess) return
            if (mac.equals(jobMac, ignoreCase = true)) {
                slotHold.named = true
                if (sighted || justPaired) slotHold.heard.trySend(Unit)
                return
            }
            if (RadarSelection.shouldReplaceUnpairedLink(jobMac, mac, bondedMacs)) {
                Log.i(TAG, "moving radar link off an unpaired radar to ${LogRedaction.mac(mac)}")
                journal("radar link moving: the linked radar is not paired")
            } else if (!slotHold.named && (justPaired || !slotHold.streamed)) {
                Log.i(TAG, "moving radar link off a radar nothing has seen to ${LogRedaction.mac(mac)}")
                journal("radar link moving: the linked radar was started with no sighting")
            } else {
                return
            }
            running.cancel()
        }
        // Ask the adapter, do not wait to be told. BOND_BONDED is an edge and
        // there are two ordinary ways to miss it: a re-pair can land on a
        // different address (the peer is free to change it), and a sighting of
        // another radar moves [bondWatchMac] on, after which no broadcast for
        // this one can match. Either way the flag would never lift and the link
        // would stay dead for the process. A device the adapter reports as
        // bonded is worth trying, whatever we did or did not hear.
        if (bondLost && deviceIsBonded(mac)) liftBondGate(mac, via = "adapter", name = name)
        bondWatchMac = mac
        if (bondLost) {
            Log.d(TAG, "skip radar link start: bond lost, waiting for re-pair")
            // Once per refusing episode, not once per sighting: the radar can
            // sit unpaired but advertising for days, and a line per re-acquire
            // would push the surrounding link history out of the journal.
            if (!bondRefusalJournalled) {
                journal("radar link start refused: bond lost")
                bondRefusalJournalled = true
            }
            return
        }
        Log.i(TAG, "starting radar link to $name ${LogRedaction.mac(mac)}")
        journal("radar link start $name")
        jobMac = mac
        val hold = SlotHold(named = !guess)
        slotHold = hold
        radarJob = scope.launch { loopLock.withLock { runRadarConnection(mac, name, hold) } }
    }

    /** A sighting during a pause, which stops no running loop: it counts for
     *  a loop already waiting for [mac], and starts or moves nothing
     *  (`RadarConnectServiceTest.aSightingDuringAPauseEndsTheWaitToo`). It also
     *  names the loop's radar, so a later sighting of another does not take a
     *  guess's link (`aGuessSightedDuringAPauseKeepsItsLinkFromALaterSighting`). */
    @Synchronized
    fun sightedWhilePaused(mac: String) {
        if (!isActive() || !mac.equals(jobMac, ignoreCase = true)) return
        slotHold.named = true
        slotHold.heard.trySend(Unit)
    }

    /**
     * Move a running link to the radar the rider pinned, which [start] does
     * only when the linked radar is not paired. Acts only while a link
     * runs and as [RadarSelection.shouldReplaceLink] allows, so the same radar
     * or a failed bonded read leaves the link alone
     * (`aPinTheLinkAlreadyHasOrCannotSeeLeavesTheLinkAlone`), and only while
     * [pinMac] is still the stored pin, which can change between the caller's
     * read of it and this call
     * (`aFollowOfAPinTheRiderHasSinceChangedLeavesTheLinkAlone`). The old
     * connection loop is joined, or waited out by the loop lock when the job is
     * a start still waiting for it, before the pinned radar starts, so its
     * teardown cannot land on the new link
     * (`aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens`).
     *
     * The cut is an ordinary disconnect, deliberately: the rear is uncovered
     * until the new radar's first frame, so the drop banner and cue run as for
     * any drop, and a pinned radar slower to stream than the walk-away
     * threshold can sound that alarm as any drop can (the same test pins the
     * disconnect edge).
     */
    suspend fun followPin(pinName: String, pinMac: String, bondedMacs: Set<String>) = followPinLock.withLock {
        val running = beginReplacement(pinMac, bondedMacs) ?: return@withLock
        try {
            running.cancelAndJoin()
        } catch (t: Throwable) {
            replacingLink = false
            throw t
        }
        finishReplacement(pinName, pinMac)
    }

    @Synchronized
    private fun beginReplacement(pinMac: String, bondedMacs: Set<String>): Job? {
        val running = radarJob?.takeIf { it.isActive } ?: return null
        // A pin stored after this check is the service's pin collector's to follow.
        if (!pinMac.equals(prefs.radarMac, ignoreCase = true)) {
            Log.i(TAG, "stale radar choice not followed")
            return null
        }
        if (!RadarSelection.shouldReplaceLink(jobMac, pinMac, bondedMacs)) return null
        Log.i(TAG, "moving radar link to the pinned radar ${LogRedaction.mac(pinMac)}")
        journal("radar link moving to the pinned radar")
        replacingLink = true
        return running
    }

    @Synchronized
    private fun finishReplacement(name: String, mac: String) {
        replacingLink = false
        start(name, mac)
    }

    /**
     * Lift the bond-lost gate.
     *
     * One place, because the gate lifts from two: the BOND_BONDED broadcast
     * and [start]'s adapter query. [via] records which, since "the fallback
     * saved us" and "the normal path worked" are the informative distinction
     * when a reconnect problem is being read back off the journal. The notice
     * asking the rider to re-pair is not taken down here, since [start] can
     * lift the gate for a radar that is not on the bike
     * (`theRePairNoticeOutlivesAGuess`): a pairing takes it down, or a radar
     * that completes its handshake or streams.
     */
    private fun liftBondGate(mac: String, via: String, name: String?) {
        if (!bondLost) return
        Log.i(TAG, "radar re-paired (${LogRedaction.mac(mac)}, $via); allowing reconnect")
        journal("radar re-paired ($via) $name")
        bondLost = false
        bondRefusalJournalled = false
    }

    /** The adapter's own view of whether [mac] is bonded. False when the
     *  address is malformed or the adapter is unavailable, which keeps the
     *  reconnect loop from spinning against a peer that will refuse it.
     *  Only ever lifts the gate, never sets it, so a false negative preserves
     *  a refusal that already held rather than creating one. */
    private fun deviceIsBonded(mac: String): Boolean = try {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        btMgr?.adapter?.getRemoteDevice(mac)?.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: Throwable) {
        false
    }

    /** True while the connection coroutine is live. */
    fun isActive(): Boolean = radarJob?.isActive == true

    /** Cancel the whole connection coroutine (current attempt AND its
     *  reconnect loop); the cleanup path closes the GATT and marks the link
     *  disconnected. Nothing here starts it again: the Bluetooth-on caller
     *  starts the link afresh, which the Bluetooth-off one waits for, and the
     *  Debug screen's button waits for the next scan sighting of the radar. */
    fun forceReconnect() {
        radarJob?.cancel()
    }

    /** Tear down the bond-state watch on service destroy. The connection
     *  coroutine rides the injected scope, so scope.cancel() in the service
     *  stops it - this only unregisters the receiver. */
    fun shutdown() {
        unregisterBondReceiver()
    }

    @SuppressLint("MissingPermission")
    private suspend fun runRadarConnection(mac: String, name: String, hold: SlotHold) {
        val btMgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        val device = try {
            btMgr.adapter?.getRemoteDevice(mac)
        } catch (_: Throwable) {
            null
        } ?: return

        currentRadarMac = mac
        legacyTableVerified = false
        var backoffMs = RADAR_RECONNECT_BACKOFF_INITIAL_MS
        // Beside the backoff it guards, and for the same reason: this loop's
        // state starts fresh, so a restart that never decodes still records
        // its first backoff.
        reconnectJournalled = false
        discoveryUnansweredJournalled = false
        lastConnectionThrew = false
        try {
            while (true) {
                if (bondLost) {
                    Log.i(TAG, "bond lost for ${LogRedaction.mac(mac)}; reconnect loop suspended")
                    return
                }
                Log.i(TAG, "connect attempt to $name ${LogRedaction.mac(mac)}")
                lastConnectionReachedDecode = false
                val quickReconnect = connectAndRun(device, name, hold)
                // Kept through the short wait after an aborted handshake
                // (`aHandshakeThatFailsKeepsThePhoneAwakeUntilTheQuickReconnect`).
                if (!quickReconnect) connectHold.drop()
                linkState.markDisconnected()
                if (bondLost) {
                    Log.i(TAG, "bond lost during attempt; exiting reconnect loop")
                    return
                }
                if (lastConnectionReachedDecode) {
                    // Healthy session - reset the backoff so the next reconnect
                    // is fast, and let the next off-episode record its own
                    // first backoff line.
                    backoffMs = RADAR_RECONNECT_BACKOFF_INITIAL_MS
                    reconnectJournalled = false
                }
                val delayMs = ReconnectLoopPlanner.nextDelayMs(backoffMs, quickReconnect)
                val tag = when {
                    quickReconnect -> " (post-ABORT)"
                    else -> " (backoff=${backoffMs}ms)"
                }
                Log.i(TAG, "reconnecting in ${delayMs}ms$tag")
                // Once per reconnect loop, like the bond refusal above and for
                // the same reason: against a radar that is simply absent this
                // loop turns over about twice a minute, so a line per attempt
                // fills the journal's 600-line trim in a few hours and pushes
                // out the ride that a report is about. Cleared at the top of
                // the loop and on decode, so a flapping link still records each
                // fresh episode's backoff.
                if (!reconnectJournalled) {
                    journal("radar reconnect in ${delayMs}ms$tag")
                    reconnectJournalled = true
                }
                waitToReconnect(delayMs, hold)
                if (!quickReconnect) {
                    backoffMs = ReconnectLoopPlanner.grow(
                        backoffMs = backoffMs,
                        nowMs = clock(),
                        offSinceMs = linkState.snapshot().radarOffSinceMs,
                        longOfflineThresholdMs = prefs.radarLongOfflineThresholdMinutes * 60_000L,
                        longOfflineCapMs = prefs.radarLongOfflineCapSec * 1_000L,
                    )
                }
            }
        } finally {
            connectHold.drop()
            currentRadarMac = null
            // Transcript mode leaves the file open across attempts; the loop's
            // exit is where it finally closes. Safe no-op otherwise.
            captureLog.close()
        }
    }

    // When a sighting last ended a reconnect wait, on [clock].
    private var waitCutAtMs = -RADAR_RECONNECT_BACKOFF_MAX_MS

    /**
     * Waits [delayMs] of the phone's awake time, or until the awaited radar is
     * sighted or paired: the scan reports a radar once as it comes on, and a
     * sleeping phone stops this wait's clock.
     *
     * A sighting ends the wait at once, but no sooner than 8 s after the last
     * one that did, and never resets the backoff. A radar that fails each
     * connection and is reported each time would otherwise be retried without
     * a pause (`aRadarSightedAfterEveryFailureIsNotRetriedInATightLoop`,
     * `aSightingEndsTheWaitAtOnceAndLeavesTheBackoffAsItWas`). The phone is
     * kept awake from the sighting until the connection has been asked for.
     */
    private suspend fun waitToReconnect(delayMs: Long, hold: SlotHold) {
        withTimeoutOrNull(delayMs) {
            hold.heard.receive()
            connectHold.take()
            delay(waitCutAtMs + RADAR_RECONNECT_BACKOFF_MAX_MS - clock())
            waitCutAtMs = clock()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndRun(device: BluetoothDevice, name: String, hold: SlotHold): Boolean {
        val notifyChannel = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)
        val episodeJournalled = lastConnectionThrew
        val queue = BleOpQueue(onSubmitThrew = { kind, e ->
            if (!episodeJournalled) journal("radar GATT $kind threw ${e.className()}; op failed")
        })
        val discovery = ServiceDiscovery()
        var overlayJob: Job? = null
        // The setup, light and watchdog jobs of a link past its handshake.
        var linkJobs: CoroutineScope? = null
        var v2Decoder: RadarV2Decoder? = null
        var cacheRefreshed = false
        // Set from the binder callback thread, a watchdog's job and this
        // loop's finally.
        val gattClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val gattClose = gattCloser { journal("radar GATT close threw ${it.className()}") }
        // The notify channel still drains frames buffered before the link
        // ended, and marking the radar up on one would start a stream on a dead
        // link (`aFrameDrainedAfterTheDisconnectDoesNotMarkTheRadarUp`). The
        // linkDown clause refuses a frame read while the disconnect callback is
        // still marking the link down, before closeOnce
        // (`aFrameReadWhileTheDropIsMarkedDoesNotMarkTheRadarUp`); the
        // endedByApp clause one read while a teardown the app asked for waits
        // for its answer (`aFirstFrameDuringTheWaitDoesNotMarkTheRadarUp`).
        // Called on a connection's first frame only, by both streams' frame
        // counters; true when it marked the radar up. A connect that starts a
        // new ride re-arms the tail-light failure alert
        // (`aFailureOnANewRideAlertsInFullAgain`,
        // `aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry`).
        val linkLock = Any()
        var linkUp = false
        var linkDown = false
        var streamed = false
        val receipts = StreamReceipts(clock)
        fun markStreaming(): Boolean {
            var newRide = false
            val up = synchronized(linkLock) {
                val live = !linkDown && !receipts.endedByApp
                if (live) {
                    newRide = linkState.markConnected()
                    streamed = true
                    hold.streamed = true
                    connectHold.drop()
                    // A sighting so far is of the radar now streaming; a later
                    // one is of its return
                    // (`aSightingFromBeforeTheRadarStreamedDoesNotShortenTheWaitAfterIt`,
                    // `aSightingDuringTheStreamEndsTheWaitAfterIt`).
                    hold.heard.tryReceive()
                }
                live
            }
            if (newRide) synchronized(radarLightFailLock) { radarLightFailAlerted = false }
            return up
        }
        fun closeOnce() {
            if (!gattClosed.compareAndSet(false, true)) return
            receipts.endingByApp()
            // Before the GATT goes: the handler installed below captures this
            // connection, and a stale one would write to a dead link. Absence
            // is the honest "no radar to talk to" a consumer should see.
            RadarControlBridge.reset()
            gattClose.close()
        }

        // The link's end, from the disconnect callback or, with a null status,
        // from a watchdog: a tick after a disconnect the stack left
        // unanswered, or at once when the disconnect call threw [threw]: a
        // disconnect call that throws is taken as not sent, so no answer is
        // awaited (`aV2WatchdogDisconnectThatThrowsIsJournalledAsThrown`,
        // `aLegacyWatchdogDisconnectThatThrowsIsJournalledAsThrown`). Only the
        // first caller marks this link down and a later one adds nothing, so
        // an end arriving after this connection's teardown adds no edge to the
        // next link (`aLateAnswerAfterTheFallbackAddsNoEdgeToTheNextLink`). The
        // watchdog's line is written before the channel closes, so when the
        // fallback ends the loop it precedes the loop's end-of-link lines; no
        // test pins that order. closeOnce runs before the channel closes,
        // which is what ends the V2 decode loop, the only stage with a bridge
        // handler installed. The thread that wins closeOnce's guard resets the
        // bridge before the GATT closes
        // (`theDisconnectCallbackClosesTheGattBeforeTheLoopEnds`). A cancel,
        // or the other of the disconnect callback and a watchdog, can close
        // the channel while that thread is between the guard and the reset;
        // the loop's finally then runs before the reset; a new handler is
        // installed only after the next connection's handshake. Before that
        // stage queue.cancel() can release a loop waiting on a GATT op first,
        // with no handler to reset. linkDown is set under the lock
        // markStreaming takes, before markDisconnected
        // (`aFrameReadWhileTheDropIsMarkedDoesNotMarkTheRadarUp`), and before
        // queue.cancel(), so setLight reads it set after a cancelled op; no
        // test interleaves there. A loss is measured only on
        // a link that streamed and that the app did not end
        // (`aStreamingLinkLostJournalsHowLongAfterItsLastFrame`,
        // `aWatchdogTeardownJournalsNoGap`), and only a V2 link's reaches the
        // gateway: a range-only radar reports no rider speed, so a mid-ride
        // drop on it could not be told from a walk-away
        // (`aLegacyLinkLostJournalsItsGapToo`).
        fun linkEnded(status: Int?, now: Long, threw: String?) {
            var first = false
            val gapMs = synchronized(linkLock) {
                if (linkDown) return@synchronized null
                linkDown = true
                first = true
                val gap = if (status != null && streamed && !receipts.endedByApp) receipts.gapMs(now) else null
                val loss = if (gap != null && status != null && receipts.stream == Uuids.RADAR_V2) LinkLoss(gap, status) else null
                linkState.markDisconnected(loss)
                gap
            }
            if (gapMs != null) journal("radar link lost status=$status ${gapMs}ms after its last frame")
            if (first && status == null) {
                if (threw != null) {
                    journal("radar disconnect threw $threw; link closed")
                } else {
                    journal("radar disconnect not answered in ${DISCONNECT_ANSWER_MS}ms; link closed")
                }
            }
            queue.cancel()
            closeOnce()
            notifyChannel.close()
            discovery.finish(false)
        }

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                // Before the journal write below, which can take a while.
                val now = clock()
                captureLog.clog("# conn state: status=$status newState=$newState")
                journal("radar conn state status=$status newState=$newState")
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        // The setup's waits stop with a sleeping phone's
                        // clock, and the radar streams only near its end. Not
                        // for a link torn down or streaming already: nothing
                        // would let go
                        // (`aForcedReconnectWhileConnectingLetsThePhoneSleep`,
                        // `aConnectionReportedAgainWhileTheRadarStreamsTakesNothing`).
                        synchronized(linkLock) {
                            linkUp = true
                            if (!linkDown && !streamed) connectHold.take()
                        }
                        discovery.request(g)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> linkEnded(status, now, null)
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                captureLog.clog("# services discovered status=$status services=${g.services.size}")
                val ok = status == BluetoothGatt.GATT_SUCCESS
                val radarPresent = g.getService(Uuids.SVC_RADAR) != null
                if (ok && !cacheRefreshed && (g.services.isEmpty() || !radarPresent)) {
                    // Stale GATT cache from a prior session can leave the
                    // service list empty or missing the radar service even
                    // when the connection is healthy. Clear the cache and
                    // re-discover once before reporting failure; the
                    // re-discovery gets a bound of its own
                    // (`theDiscoveryAfterACacheRefreshGetsABoundOfItsOwn`).
                    cacheRefreshed = true
                    val refreshed = refreshGattCache(g)
                    captureLog.clog("# stale cache detected, refresh=$refreshed, retrying discoverServices")
                    if (refreshed) {
                        discovery.request(g)
                        return
                    }
                }
                discovery.finish(ok)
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
                captureLog.clog("# MTU: $mtu status=$status")
                queue.onMtuChanged(mtu, status)
            }

            @Deprecated("API < 33 compat")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                received(ch.uuid, ch.value ?: ByteArray(0))
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                received(ch.uuid, value)
            }

            private fun received(uuid: UUID, bytes: ByteArray) {
                receipts.onNotify(uuid)
                // Once closed, the next link may be holding its first frames,
                // and this one's late frame would join them
                // (`aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens`).
                if (!gattClosed.get()) captureLog.clogPacket(uuid, bytes)
                notifyChannel.trySend(uuid to bytes)
            }
        }

        // Setup-transcript mode: open the capture file BEFORE the connect, so
        // the connection states, the discovered services and the handshake
        // script lines - dropped on the null writer otherwise - land in it.
        // open() is a no-op when a file is already open, so the aborting
        // attempts of a reconnect loop accumulate into one file rather than
        // spraying one per retry; the per-attempt close below is skipped to
        // match, and the loop's exit closes.
        val setupTranscript = prefs.setupTranscriptEnabled
        if (setupTranscript) captureLog.open()
        // Otherwise the stream's first frames come before the open, and are
        // held until the header below is written.
        captureLog.holdRadarFrames()

        var connectThrew = false
        val gatt = openGatt(context, device, true, cb) {
            connectThrew = true
            captureLog.clog("# connectGatt threw ${it.className()}")
            journal("radar connectGatt threw ${it.className()}")
        } ?: run {
            if (!connectThrew) {
                captureLog.clog("# connectGatt returned null")
                journal("radar connectGatt returned null")
            }
            // Record it too: this and the discovery exits below are the ones
            // that reach no GATT table, and leaving the slot holding the
            // PREVIOUS attempt's answer is worse than saying nothing - a
            // bundle then names a stopping point this attempt never reached.
            recordPreDiscoveryExit(NO_GATT)
            return false
        }
        gattClose.attach(gatt)
        // A hold from the wait before ends here: the connection is asked for,
        // and Bluetooth is left to wake the phone when it comes, unless it
        // already has
        // (`aConnectionReportedBeforeTheOpenerReturnsKeepsThePhoneAwake`).
        synchronized(linkLock) { if (!linkUp) connectHold.drop() }

        val queueJob = scope.launch { queue.run() }

        return try {
            when (discovery.await()) {
                ServiceDiscovery.Outcome.DISCOVERED -> discoveryUnansweredJournalled = false
                ServiceDiscovery.Outcome.FAILED -> {
                    captureLog.clog("# services discovery failed")
                    journal("radar services discovery failed")
                    recordPreDiscoveryExit(DISCOVERY_FAILED)
                    return false
                }
                ServiceDiscovery.Outcome.NOT_ANSWERED -> {
                    captureLog.clog("# services discovery not answered in ${SERVICES_DISCOVERY_BOUND_MS}ms")
                    if (!discoveryUnansweredJournalled) {
                        journal("radar services discovery not answered in ${SERVICES_DISCOVERY_BOUND_MS}ms")
                        discoveryUnansweredJournalled = true
                    }
                    recordPreDiscoveryExit(DISCOVERY_UNANSWERED)
                    return false
                }
            }

            linkState.markLinkOpen(device.address)
            Log.i(TAG, "connected, running handshake")
            journal("radar connected, running handshake")

            // Firmware revision arrives via the DIS read inside the enabling
            // sequence (before runHandshake returns). Persisted so the
            // Settings display and the capture-log line survive a session
            // whose read fails.
            var firmwareRev: String? = null
            val handshakeAbort = EnablingSequence.runHandshake(
                gatt,
                queue,
                notifyChannel,
                onFirmwareRevision = { rev ->
                    firmwareRev = rev
                    prefs.radarFirmwareRev = rev
                },
                // A radar whose handshake aborts never reaches the notify loop
                // that normally feeds this, and the one-shot reader stands
                // down while the link is live, so without this it reports no
                // battery at all for as long as it keeps failing.
                onBatteryPct = { pct ->
                    publishRadarBattery(gatt.device?.address, name, pct)
                },
            ) { msg ->
                captureLog.clog("# script: $msg")
            }
            recordLinkProbe(gatt, handshakeAbort ?: HANDSHAKE_OK)

            if (handshakeAbort != null) {
                val legacyChar = legacyStreamChar(gatt)
                if (legacyChar != null && !legacyTableVerified) {
                    // Do NOT trust a first-look table for this decision. Android
                    // serves discovery from a per-device cache that survives
                    // reboots for a bonded device, so a table can arrive
                    // GATT_SUCCESS yet incomplete - this file already carries
                    // two guards written for exactly that. A cached table
                    // missing only the V2 characteristic would pin a healthy
                    // radar out of its modern stream until it is power-cycled,
                    // which is the one outcome this fallback must never cause.
                    //
                    // So the flag is set from the REFRESH RESULT, not from
                    // having tried. refresh() is a hidden method reached by
                    // reflection and its own KDoc says a future Android could
                    // remove it; on that day every table is unverifiable, and
                    // the honest answer is that this device does not get the
                    // fallback rather than that every radar gets pinned. The
                    // rider degrades to the behaviour they had before the
                    // feature existed. Same handling the stale-cache guard in
                    // onServicesDiscovered already uses on the same call.
                    val refreshed = refreshGattCache(gatt)
                    legacyTableVerified = refreshed
                    captureLog.clog("# legacy candidate; refreshing gatt cache first, refresh=$refreshed")
                    if (refreshed) {
                        journal("radar legacy candidate; cache refresh=true")
                    } else {
                        journal("radar legacy fallback unavailable (cache refresh failed)")
                    }
                    receipts.endingByApp()
                    return true
                }
                if (legacyChar != null) {
                    // Opened BEFORE the first clog, or with the setup
                    // transcript off the writer is still null and the legacy
                    // session's capture never says which stream it is or what
                    // the handshake aborted at - and that capture is the whole
                    // artefact a reporter sends back.
                    captureLog.open()
                    captureLog.clog("# handshake aborted at $handshakeAbort; no V2 char, trying the legacy stream")
                    captureLog.clog("# radar_fw rev=${firmwareRev ?: prefs.radarFirmwareRev ?: "unknown"}")
                    captureLog.clog(OverlayPipeline.alertSettingsLine(prefs.snapshot()))
                    captureLog.releaseHeldFrames()
                    journal("radar legacy stream attempt after $handshakeAbort")
                    // The probe keeps the ABORT token, not a legacy marker:
                    // the token is the diagnostic, and the journal line above
                    // is what records that the fallback ran.
                    overlayJob = overlayPipeline.attach(scope, name)
                    return runLegacyStream(gatt, queue, notifyChannel, legacyChar, name, ::markStreaming, ::linkEnded, receipts)
                }
                receipts.endingByApp()
                // A call that threw can throw again on the next connection,
                // so that one backs off (`aHandshakeWhoseGattCallThrowsBacksOff`).
                if (queue.anySubmitThrew) {
                    captureLog.clog("# handshake aborted after a GATT call threw - closing gatt, backing off")
                    if (!episodeJournalled) journal("radar handshake aborted at $handshakeAbort after a GATT call threw (backoff)")
                    return false
                }
                captureLog.clog("# handshake aborted - closing gatt for quick reconnect")
                journal("radar handshake aborted at $handshakeAbort (quick reconnect)")
                return true
            }

            Log.i(TAG, "handshake complete, decoding frames")
            journal("radar handshake complete")
            notifications.cancelBondLost()
            // Gets a live area only with an app screen open; off screen Android
            // refuses the read and the saved area stands (LocationCache).
            LocationCache.refreshIfStale(context)
            captureLog.open()
            // Overlay + alert coroutine, extracted into OverlayPipeline.
            overlayJob = overlayPipeline.attach(scope, name)

            val rearMac = gatt.device?.address
            captureLog.clog(
                "# radar_fw rev=${firmwareRev ?: prefs.radarFirmwareRev ?: "unknown"}" +
                    " lateral_offset_cm=${prefs.radarLateralOffsetCm}",
            )
            captureLog.clog(OverlayPipeline.alertSettingsLine(prefs.snapshot()))
            // After the header's last line (`aFrameSentWhileTheConnectionIsSetUpIsCapturedAfterTheHeader`).
            captureLog.releaseHeldFrames()
            val v2Dec = RadarV2Decoder(lateralOffsetCm = prefs.radarLateralOffsetCm).also { v2Decoder = it }
            // V2 frames the loop has consumed; a failed light set waits on it.
            val v2Frames = MutableStateFlow(0)
            // The unseen header bits already journalled on this connection.
            var unseenBitsJournalled = 0

            // Mark this connection as healthy so the reconnect loop resets
            // its backoff.
            lastConnectionReachedDecode = true

            // Drop the connection interval from BALANCED to LOW_POWER once
            // the V2 stream is up: the radar pushes notifications at its own
            // cadence, so a tighter interval just wastes the phone radio.
            try {
                val ok = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
                if (!ok) Log.w(TAG, "requestConnectionPriority(LOW_POWER) returned false")
            } catch (t: Throwable) {
                Log.w(TAG, "requestConnectionPriority threw: $t")
            }

            // The control-service subscribes the setup job below sends, after
            // the enabling sequence has finished: the mode-state notify
            // (6a4e2f14) when the light auto-mode or the debug probe needs it,
            // 6a4e2f12 for the probe only. Never touch 6a4e3203 (V1 char) here.
            val controlSvc = gatt.getService(Uuids.SVC_CONTROL)
            val ch2f14 = controlSvc?.getCharacteristic(Uuids.SETTINGS_14)
            val probeOn = prefs.radarSettingsProbeEnabled
            val autoMode = prefs.radarLightAutoModeEnabled
            val probe12 = if (probeOn) controlSvc?.getCharacteristic(Uuids.SETTINGS_12) else null
            if (probeOn) {
                captureLog.clog("# radar_settings_probe svc=${controlSvc != null} 2f14=${ch2f14 != null} 2f12=${probe12 != null}")
            }

            // Radar tail-light auto day/night. The radar light shares THIS
            // connection (no separate device), so the setup job below sets the
            // mode and the dusk/dawn flip is scheduled beside it. The hold is
            // settled before the loop below can read a press. It is dropped
            // with the auto-switch off, since this link's presses then go unseen
            // (`aConnectWithTheAutoSwitchOffDropsThePressedMode`), for another
            // radar (`aRadarStartedWithNoLoopRunningGetsNoModeHeldOnAnother`),
            // and past the time limit
            // (`theAutomaticModeReturnsOnceTheRadarHasBeenOffTwoMinutes`).
            var lastLightKey: Int? = null
            val pressedThisLink = java.util.concurrent.atomic.AtomicBoolean(false)
            val held = radarLightHold.get()?.takeIf { hold ->
                when {
                    !autoMode -> journal("radar light press forgotten: auto-switch off")
                    hold.mac != device.address -> journal("radar light press forgotten: another radar")
                    RadarLightOverrideDecider.shouldClearOverride(radarLightOffSinceMs, clock(), RADAR_LIGHT_HOLD_LIMIT_MS) ->
                        journal("radar light press forgotten: off for over two minutes")
                    else -> return@takeIf true
                }
                false
            }
            radarLightHold.set(held)
            radarLightOffSinceMs = null
            // Neither Off nor a type the app does not know is set again
            // (`aPressToOffIsNeverSetAgain`,
            // `aPressToAModeTheAppDoesNotKnowIsNeverSetAgain`).
            val heldMode = held?.let { RadarLightController.fromType(it.type) }?.takeIf { it != RadarLightMode.OFF }

            val light = if (controlSvc != null) RadarLightController(gatt, queue) else null

            fun modeFor(phase: LightAutoModeDecider.Phase) = if (phase == LightAutoModeDecider.Phase.NIGHT) prefs.radarLightNightMode else prefs.radarLightDayMode

            // Only a link end cancels a light job. The first line is for a set
            // it cuts short mid-try, or whose last try it fails, which
            // `setLight` reads after the try; the second for one whose tries had
            // all failed before it (`aLinkLostDuringTheLightSetSoundsNoLightFailure`,
            // `aLastTryTheDropFailsEndsWithTheLink`,
            // `aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds`).
            fun endedWithTheLink(phase: String, mode: RadarLightMode) = journal("radar light $phase mode=$mode ended with the link")

            fun failedBeforeTheLinkEnded(phase: String, mode: RadarLightMode) = journal("radar light $phase mode=$mode failed before the link ended")

            // Null when the set landed, [stop] ended it or the link's end failed
            // its last try, else the frame count and the landed-write count at
            // its failure. A press stops the retries
            // (`aPressDuringTheSecondTryEndsTheRetries`,
            // `aPressDuringTheLastTryReportsNoFailure`). A try answered after
            // the loop read a press is not taken as landed, as it may have
            // replaced the rider's choice
            // (`aSetAnsweredAfterAPressIsNotJournalledAsApplied`,
            // `aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent`);
            // a write answered before the press is sent stays landed
            // (`aButtonPressAndTheReconnectItHoldsAreJournalled`). No test
            // reaches a press that has arrived but is not yet read. [phase] is
            // DAY, NIGHT, or [HELD] for the held mode.
            suspend fun setLight(
                controller: RadarLightController,
                phase: String,
                mode: RadarLightMode,
                stop: () -> Boolean,
            ): Pair<Int, Int>? {
                val ok = try {
                    applyWithRetry(stop) { controller.setMode(mode) }
                } catch (e: CancellationException) {
                    endedWithTheLink(phase, mode)
                    throw e
                }
                if (ok && pressedThisLink.get()) {
                    Log.i(TAG, "radar light $phase mode=$mode answered after a press")
                    journal("radar light $phase mode=$mode answered after the rider changed the light")
                    return null
                }
                val landedAtFailure = radarLightWritesLanded
                val stopped = !ok && stop()
                Log.i(TAG, "radar light $phase mode=$mode " + if (stopped) "stopped" else "applied=$ok")
                if (ok) {
                    journal("radar light $phase mode=$mode applied=true")
                    radarLightWriteLanded()
                }
                if (ok || stopped) return null
                if (synchronized(linkLock) { linkDown }) {
                    endedWithTheLink(phase, mode)
                    return null
                }
                return v2Frames.value to landedAtFailure
            }

            fun linkGone() = synchronized(linkLock) { linkDown } || receipts.endedByApp

            // Reported only once the radar has streamed since the failure, on a
            // link still up that the app has not ended, and only while [stop] is
            // false. With nothing holding the tone it is posted alerting at once;
            // otherwise silent, then alerting with the tone once the audio is
            // free and the same checks still pass
            // (`aFrameAfterTheAppEndedTheLinkReportsNoFailure`,
            // `aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`,
            // `aHeldFailureIsPostedSilentlyThenAgainWithItsTone`,
            // `aHoldEndingAsTheRadarDisconnectsPostsNothingMore`). After an
            // alert, until a write lands or a new ride starts, it is posted
            // silent only, at once
            // (`aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain`,
            // `twoReportsHeldTogetherAlertOnceAndSoundOnce`). A light write
            // landed since the failure ends the report with nothing more
            // (`aSwitchThatLandsBeforeTheFrameLeavesTheFailureUnreported`,
            // `aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown`,
            // `aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`).
            // An alert is journalled (`aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce`).
            // linkDown is set before the teardown cancels this job, and isActive
            // covers a cancel landing just as the wait returns, which no test
            // does; nor does any test reach the window while the unheld path
            // reads quiet, or a landing just before a silent post.
            suspend fun reportFailedSet(
                phase: String,
                mode: RadarLightMode,
                framesAtFailure: Int,
                landedAtFailure: Int,
                stop: () -> Boolean,
            ) {
                fun landedSince() = radarLightWritesLanded != landedAtFailure
                try {
                    v2Frames.first { it > framesAtFailure }
                } catch (e: CancellationException) {
                    failedBeforeTheLinkEnded(phase, mode)
                    throw e
                }
                if (linkGone()) {
                    failedBeforeTheLinkEnded(phase, mode)
                    return
                }
                if (stop() || landedSince()) return
                journal("radar light $phase mode=$mode applied=false")
                if (!radarLightFailAlerted) {
                    // What it waits on and plays: LightFailAudio.kt.
                    val quiet = lightFailToneQuiet(context, prefs, wallClock, overlayPipeline.cueSounding)
                    if (!quiet.first()) {
                        synchronized(radarLightFailLock) {
                            if (landedSince()) return
                            postRadarLightModeFailNotification(mode, silent = true)
                        }
                        quiet.first { it }
                    }
                    if (!currentCoroutineContext().isActive || linkGone() || stop()) return
                }
                val alert = synchronized(radarLightFailLock) {
                    if (landedSince()) return
                    val first = !radarLightFailAlerted
                    radarLightFailAlerted = true
                    postRadarLightModeFailNotification(mode, silent = !first)
                    first
                }
                if (alert) {
                    journal("radar light $phase mode=$mode alerted")
                    playLightFailTone(TAG, "tail-light")
                }
            }

            val autoLight = if (autoMode) light else null
            var plan: LightAutoModeDecider.Plan? = null
            val planAtMs = wallClock()
            if (autoLight != null) {
                val today = java.time.Instant.ofEpochMilli(planAtMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                // Manual coordinates (if set) -> the approximate area -> London. Log the
                // source only, never the coordinates (a manual location is the
                // rider's home).
                val resolved = RideLocationResolver.resolve(
                    prefs.manualLocationLat,
                    prefs.manualLocationLon,
                    LocationCache.current(),
                )
                val sunriseMs = SunsetCalculator.sunriseEpochMs(today, resolved.lat, resolved.lon)
                val sunsetMs = SunsetCalculator.sunsetEpochMs(today, resolved.lat, resolved.lon)
                Log.i(TAG, "radar light location source=${resolved.source}")
                val night = SunsetCalculator.isNight(planAtMs, sunriseMs, sunsetMs)
                plan = LightAutoModeDecider.plan(planAtMs, sunriseMs, sunsetMs, night, overrideActive = held != null)
                if (held != null && heldMode == null) journal("radar light left alone: the held mode is not one the app sets again")
            }

            val jobs = linkJobsScope()
            linkJobs = jobs

            // The connect-time writes, in one job beside the decode loop, so
            // one left unanswered cannot hold the frames
            // (`aSlowTailLightSetDoesNotHoldTheRadarFrames`,
            // `anUnansweredLightStateSubscribeDoesNotHoldTheRadarFrames`).
            // Sequential, so the subscribes go out before the light set
            // (`theLightStateSubscribeGoesOutBeforeTheFirstLightWrite`,
            // `theDebugProbeSubscribesBothSettingsCharacteristicsBeforeTheLightSet`).
            val initial = plan?.initial
            // Set once a granted app asks for a light mode on this connection.
            // Its choice stands: the connect-time set makes no further try
            // after it (`aGrantedAppsChoiceStandsOverTheConnectTimeSet`,
            // `aGrantedAppsChoiceStandsOverTheHeldMode`).
            val appSetLight = java.util.concurrent.atomic.AtomicBoolean(false)
            // Undispatched, as is the watchdog, so with nothing to write the
            // watchdog counts from before the loop takes its first frame. Only
            // the real-thread `aWatchdogTeardownNamesTheStepTheLoopIsHeldIn`
            // depends on the order, and it fails without it only when the race
            // goes the other way.
            val setup = jobs.launch(start = CoroutineStart.UNDISPATCHED) {
                val lightStateOn = (probeOn || autoMode) && ch2f14 != null && queue.writeCccd(gatt, ch2f14)
                // This link's presses can then go unseen, so its hold is not the
                // next link's: the set below still writes it
                // (`aRefusedLightStateSubscribeEndsTheHoldWithItsLink`). A
                // press that arrives all the same is kept
                // (`aPressThatArrivesThoughTheSubscribeFailedIsHeld`).
                if (autoMode && !lightStateOn && !linkGone()) {
                    journal("radar light state subscribe failed")
                    radarLightHold.compareAndSet(held, null)
                }
                if (probe12 != null) queue.writeCccd(gatt, probe12)
                // Only now can a granted app or the debug probe write, so
                // neither goes out before the subscribes
                // (`nothingIsWrittenToTheRadarBeforeItsSubscribesGoOut`). Under
                // the lock and only while the link is up, so closeOnce's reset
                // and the finally's clear come after.
                synchronized(linkLock) {
                    if (!linkDown) {
                        // A granted consumer sets the tail light independently of
                        // the rider's own auto-mode preference: the two are
                        // different askers, and a rider running the light by
                        // hand has not thereby refused an app they went on to
                        // grant. Reset in closeOnce, so the handler never
                        // outlives this GATT. Writes go through the same queue
                        // as ours, so a consumer's request cannot interleave
                        // with a mode set already in flight.
                        if (light != null) {
                            // Only a changed answer is logged: a consumer may set
                            // the light on every vehicle, and the repeats would
                            // push the rest out of the journal.
                            val lastGrantedWrite = java.util.concurrent.atomic.AtomicReference<Pair<RadarLightMode, Boolean>?>()
                            RadarControlBridge.install { mode ->
                                appSetLight.set(true)
                                val asked = radarLightHold.get()
                                val ok = writeLightForGrantedApp(light::setMode, mode, BRIDGE_WRITE_TIMEOUT_MS)
                                if (ok) {
                                    // Held in the press's place (`aGrantedAppsModeSetAfterAPressIsTheOneSetNext`).
                                    asked?.type = mode.typeByte
                                    radarLightWriteLanded()
                                }
                                if (lastGrantedWrite.getAndSet(mode to ok) != (mode to ok)) {
                                    journal("radar light set for another app mode=$mode applied=$ok")
                                }
                                ok
                            }
                        }
                        if (probeOn) {
                            liveRadarGatt = gatt
                            liveRadarQueue = queue
                        }
                    }
                }
                val phase = if (heldMode != null) HELD else initial?.name
                val mode = heldMode ?: initial?.let(::modeFor)
                if (autoLight != null && phase != null && mode != null) {
                    val stop = { pressedThisLink.get() || appSetLight.get() }
                    // In a job of its own, so the setup ends with its writes.
                    // Undispatched, so a teardown already under way still
                    // reaches the wait and journals the end.
                    setLight(autoLight, phase, mode, stop)?.let { (frames, landed) ->
                        jobs.launch(start = CoroutineStart.UNDISPATCHED) { reportFailedSet(phase, mode, frames, landed, stop) }
                    }
                }
            }
            val flipAt = plan?.flipAtMs
            val flipTo = plan?.flipTo
            if (autoLight != null && flipAt != null && flipTo != null) {
                // A press leaves the job running, but it then writes nothing
                // (`aPressDuringADuskSwitchLeavesNoLightLine`).
                jobs.launch {
                    // A plain delay, deliberately: a streaming radar sends
                    // several frames a second, which is expected to keep the
                    // phone awake.
                    kotlinx.coroutines.delay(flipAt - planAtMs)
                    // After the initial set, which may still be retrying
                    // (`aFlipDueDuringTheInitialSetComesAfterIt`).
                    setup.join()
                    // Read again: the rider can have turned it off since the
                    // connect (`theDuskSwitchWritesNothingOnceTheAutoSwitchIsOff`).
                    if (linkState.snapshot().radarGattActive && !pressedThisLink.get() && prefs.radarLightAutoModeEnabled) {
                        val mode = modeFor(flipTo)
                        // Once it starts, only a press or the link's end stops
                        // it. An app's request does not: the switch still overwrites the app's choice, so
                        // its failure is still the rider's to hear, though an
                        // app's write that lands ends its report as any landed
                        // write does
                        // (`aDuskSwitchStillWritesAfterAGrantedAppSetTheLight`,
                        // `aGrantedAppsRequestBeforeADuskSwitchLeavesItsFailureReported`,
                        // `aGrantedAppsRequestAfterAFailedDuskSwitchLeavesItReported`,
                        // `aGrantedAppsRequestDuringTheHoldStillLeavesADuskSwitchReported`,
                        // `aPressDuringTheHoldLeavesADuskSwitchsSilentPostOnly`,
                        // `aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown`).
                        val stop = { pressedThisLink.get() }
                        val (frames, landed) = setLight(autoLight, flipTo.name, mode, stop) ?: return@launch
                        reportFailedSet(flipTo.name, mode, frames, landed, stop)
                    }
                }
            }

            // Data-flow watchdog: if no V2 frame is consumed for
            // V2_FRAME_STALL_MS, tear down the GATT so the outer loop can
            // reconnect. Catches the case where the stack thinks we are still
            // connected but the radar has gone silent. Silence counts only once
            // the setup job has finished, from when it finished, so a radar that
            // holds its stream while a write goes unanswered is not torn down
            // for it (`aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds`).
            val step = LoopStep()
            jobs.launch(start = CoroutineStart.UNDISPATCHED) {
                setup.join()
                lastV2FrameMs = clock()
                while (true) {
                    delay(V2_WATCHDOG_TICK_MS)
                    val now = clock()
                    val last = lastV2FrameMs
                    if (V2WatchdogDecider.isStale(now, last, V2_FRAME_STALL_MS)) {
                        val ageMs = now - last
                        Log.w(TAG, "V2 stream silent for ${ageMs}ms; tearing down GATT")
                        // Both clocks. The watchdog's counts from the later of
                        // the last frame the loop consumed and the setup job's
                        // end; the receipt clock from the last frame the radar
                        // sent. A receipt more recent than the watchdog's means
                        // the loop was held up, not the radar silent, and the
                        // step says where.
                        val received = receipts.receivedAgo(now)
                        journal("radar V2 stream silent ${ageMs}ms, last received $received, loop=${step.word}; tearing down")
                        receipts.endingByApp()
                        val threw = disconnectThrew(gatt)
                        if (threw == null) delay(DISCONNECT_ANSWER_MS)
                        linkEnded(null, clock(), threw)
                        return@launch
                    }
                }
            }

            for ((uuid, bytes) in notifyChannel) {
                // Reset in a finally, which the `continue` below runs too
                // (`aWatchdogTeardownNamesTheLoopWaiting`).
                try {
                    when (uuid) {
                        Uuids.RADAR_V2 -> {
                            step.word = LoopStep.DECODING
                            lastV2FrameMs = clock()
                            if (v2Frames.value == 0) {
                                // The frame itself is a movement payload, so it
                                // goes the way the handshake replies do. The line
                                // stays on release builds because it is the signal
                                // a live test waits for.
                                Log.i(TAG, if (BuildConfig.DEBUG) "first V2 frame: ${bytes.toHex()}" else "first V2 frame")
                                // The radar counts as up from here, not from the
                                // handshake line above, so a report needs this edge.
                                if (markStreaming()) journal("radar V2 stream live")
                                prefs.rangeOnlyRadarMac = null
                            }
                            // Counted after that edge, so a failure report waiting
                            // on the frame reads a new ride's re-armed latch
                            // (`aNewRideIsReArmedBeforeItsFirstFrameCanReport`).
                            v2Frames.value++
                            v2Dec.feed(bytes)?.let { RadarStateBus.publish(it) }
                            // At once, so a process killed mid-link still
                            // leaves the line (`aV2LinkWithAnUnseenHeaderBitJournalsIt`).
                            if (v2Dec.unseenHeaderBits != unseenBitsJournalled) {
                                unseenBitsJournalled = v2Dec.unseenHeaderBits
                                journal("radar V2 unknown header bits so far ${hexByte(unseenBitsJournalled)}")
                            }
                        }
                        Uuids.SETTINGS_14 -> {
                            step.word = LoopStep.LIGHT_STATE
                            if (prefs.radarSettingsProbeEnabled) captureLog.clog("# radar_2f14 ${bytes.toHex()}")
                            // The switch as the link started, not as it is now: a
                            // press while it is off for a moment still counts
                            // (`aPressWhileTheAutoSwitchIsOffForPartOfALinkCounts`).
                            if (autoMode) {
                                RadarLightController.parseModeState(bytes)?.let { ms ->
                                    val key = RadarLightOverrideDecider.key(ms.slot, ms.type)
                                    // Each press moves the hold, one back to the
                                    // link's first slot too
                                    // (`pressesRoundToTheFirstModeSetThatOneAgain`).
                                    if (RadarLightOverrideDecider.isOverride(lastLightKey, key)) {
                                        radarLightHold.set(LightHold(device.address, ms.type))
                                        captureLog.clog("# radar_light_override (2f14 slot change) slot=${hexByte(ms.slot)} type=${hexByte(ms.type)}")
                                        // Once a link (`eachPressIsCapturedAndTheLinksFirstIsJournalled`).
                                        if (pressedThisLink.compareAndSet(false, true)) {
                                            journal("radar light slot changed on the radar: auto-mode holds off")
                                        }
                                    }
                                    lastLightKey = key
                                }
                            }
                        }
                        Uuids.SETTINGS_12 -> {
                            step.word = LoopStep.SETTINGS
                            if (prefs.radarSettingsProbeEnabled) captureLog.clog("# radar_2f12 ${bytes.toHex()}")
                        }
                        Uuids.CHAR_BATTERY -> {
                            step.word = LoopStep.BATTERY
                            val pct = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: continue
                            if (publishRadarBattery(rearMac, name, pct) && !prefs.isPaused) {
                                haPublisher.offerBattery(name, pct)
                            }
                        }
                    }
                } finally {
                    step.word = LoopStep.WAITING
                }
            }
            false
        } finally {
            // First, so the setup job installs nothing the resets below would
            // miss; no test interleaves there. It also makes a disconnect
            // callback from this connection that arrives during or after this
            // teardown (a forced reconnect, a pin move, Bluetooth off) find
            // the link ended, so it measures no loss and cannot mark the next
            // link down (`aDisconnectCallbackDuringTheCancelTeardownJournalsNoGap`,
            // `aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens`,
            // `RadarLinkFakeRadarTest.aForcedReconnectMidStreamClosesTheLinkAndANewStartStreams`).
            synchronized(linkLock) { linkDown = true }
            // None acts on the next link
            // (`aPinMovedDuringTheLightSetLeavesNothingOfTheOldLinksSet`).
            linkJobs?.cancel()
            lastConnectionThrew = queue.anySubmitThrew && !streamed
            // The hold's 120 s count from the end of the last connection
            // that completed its handshake
            // (`aFailedAttemptDoesNotRestartThePressesTimeLimit`).
            if (radarLightOffSinceMs == null) radarLightOffSinceMs = clock()
            liveRadarGatt = null
            liveRadarQueue = null
            overlayJob?.cancel()
            queue.cancel()
            queueJob.cancel()
            linkState.markDisconnected()
            RadarStateBus.clear()
            // Fire-and-forget final flush of the ride summary so HA sees
            // the latest values before the next reconnect's backoff delay.
            scope.launch(Dispatchers.IO) { haPublisher.publishRideSummaryIfChanged() }
            // A radar that sent status frames, none of them the full one, gave
            // no bike speed all connection
            // (`aV2LinkWhoseStatusFramesAreAllSparseJournalsThatItHadNoBikeSpeed`,
            // `aV2LinkThatSentNoStatusFrameJournalsNoSuchLine`).
            val dec = v2Decoder
            if (streamed && dec != null && dec.sawDeviceStatus && !dec.hasBikeSpeed) {
                journal("radar V2 stream ended with no bike speed")
            }
            // Again as the link ends, whether the radar or the app ended it,
            // so the bits sit near the journal's tail when a report follows
            // the ride (`aV2LinkWithAnUnseenHeaderBitJournalsIt`,
            // `aV2LinkTheAppEndsJournalsTheHeaderBitsToo`).
            if (dec != null && dec.unseenHeaderBits != 0) {
                journal("radar V2 stream ended with unknown header bits ${hexByte(dec.unseenHeaderBits)}")
            }
            closeOnce()
            if (!setupTranscript) captureLog.close()
        }
    }

    /** A watchdog's request that the stack end [gatt]'s link: null when it
     *  went out, else the [className] of what the call threw. */
    private fun disconnectThrew(gatt: BluetoothGatt): String? = try {
        gatt.disconnect()
        null
    } catch (t: Throwable) {
        t.className()
    }

    /** Two hex digits, which the journal's masking always leaves alone
     *  (`aV2LinkWithAnUnseenHeaderBitJournalsIt`). */
    private fun hexByte(v: Int) = "0x%02x".format(v)

    /** The jobs of one link past its handshake: not children of the connection
     *  coroutine, so its teardown cancels them without waiting on them, and
     *  cancelled with [scope] too. */
    private fun linkJobsScope() = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    /** One-shot battery read for the legacy path, best-effort. The standard
     *  service needs no bonding and no enabling sequence on this family, and
     *  the one-shot reader stands down while a link is live. A radar with no
     *  3204 that answers the AMV exchange aborts the sequence at the 3204
     *  subscribe (`v2-cccd`); it and one that aborts at `amv-open` through
     *  `dev-id` have passed the battery step, which sends a 0x2a19 read and
     *  subscribe. This reads 0x2a19 again, and subscribes again only when that
     *  read returns a byte. One that aborts before the battery step, at
     *  `tx-char-missing`, `rx-cccd` or `ack-cccd`, gets its only read here,
     *  and a subscribe on the same condition. Swallows failures because a
     *  missing battery service must not stop the radar streaming. */
    private suspend fun readLegacyBattery(gatt: BluetoothGatt, queue: BleOpQueue, name: String) {
        try {
            val ch = gatt.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY) ?: return
            val pct = queue.read(gatt, ch)?.firstOrNull()?.toInt()?.and(0xFF) ?: return
            if (publishRadarBattery(gatt.device?.address, name, pct)) captureLog.clog("# legacy battery $pct%")
            // Any answer, accepted or not, so one unreadable reading does not
            // cost the notifies (`aLegacyRadarWhoseFirstBatteryReadingIsRefusedStillGetsBatteryNotifies`),
            // and none after a read with no answer
            // (`aLegacyBatteryReadWithNoAnswerSubscribesNothing`).
            queue.writeCccd(gatt, ch)
        } catch (e: CancellationException) {
            // Cooperative cancellation (link teardown) - structured concurrency
            // says re-throw so the launching scope sees it, rather than logging
            // a shutdown as a battery-read failure and running on inside a job
            // that is already dead.
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "legacy battery read failed: $t")
        }
    }

    /**
     * The legacy-stream characteristic, but ONLY on a radar that has no V2
     * characteristic to lose.
     *
     * That condition is the whole safety argument for the fallback, not a
     * tidy-up. Subscribing this CCCD pins a V2-capable radar into the legacy
     * stream, and the pin outlives the connection: every later reconnect gets
     * a silent V2 too, until the unit is power-cycled. Gating on the absence
     * of [Uuids.RADAR_V2] means a radar that HAS V2 can never reach the
     * subscribe, so the pin cannot be applied to a radar it would cost
     * anything. Read off the discovered GATT table rather than the stored
     * probe string, so it cannot drift from what this connection actually saw.
     *
     * Do not relax this to a retry count. A count fires on a healthy radar
     * after a transient handshake failure, which is exactly the case where
     * the pin is expensive. `RadarLinkLegacyStreamTest` pins both
     * directions.
     */
    private fun legacyStreamChar(gatt: BluetoothGatt): BluetoothGattCharacteristic? {
        val svc = gatt.getService(Uuids.SVC_RADAR) ?: return null
        if (svc.getCharacteristic(Uuids.RADAR_V2) != null) return null
        return svc.getCharacteristic(Uuids.RADAR_V1)
    }

    /**
     * Decode the legacy stream until the link drops.
     *
     * Returns false so the reconnect loop treats this like an ordinary session
     * end rather than a quick post-abort retry.
     *
     * The stream carries range only. [RadarV1Decoder] documents what that
     * costs and `RadarV1SafetyTest` pins which cues stay closed; nothing here
     * should try to synthesise the missing channels.
     */
    private suspend fun runLegacyStream(
        gatt: BluetoothGatt,
        queue: BleOpQueue,
        notifyChannel: Channel<Pair<UUID, ByteArray>>,
        v1Char: BluetoothGattCharacteristic,
        name: String,
        markStreaming: () -> Boolean,
        linkEnded: (status: Int?, now: Long, threw: String?) -> Unit,
        receipts: StreamReceipts,
    ): Boolean {
        receipts.stream = Uuids.RADAR_V1
        val subscribed = queue.writeCccd(gatt, v1Char)
        captureLog.clog("# legacy stream subscribe ok=$subscribed")
        journal("radar legacy stream subscribe ok=$subscribed")
        if (!subscribed) {
            receipts.endingByApp()
            return false
        }

        val dec = RadarV1Decoder()
        var frames = 0
        val step = LoopStep()
        val jobs = linkJobsScope()
        try {
            // The legacy stream has no device-status frame, so the standard
            // battery service is the only reading available; [readLegacyBattery]
            // says which handshake aborts have already read it. Beside the
            // decode loop, so a read left unanswered cannot hold the frames
            // (`aLegacyBatteryReadWithNoAnswerDoesNotHoldTheLegacyFrames`). The
            // connection-priority request follows the read and its subscribe
            // (`theLegacyBatteryOpsGoOutBeforeTheConnectionPriorityRequest`).
            jobs.launch {
                readLegacyBattery(gatt, queue, name)
                // Same radio treatment as the V2 path: the radar pushes at its
                // own cadence, so a tighter connection interval only costs power.
                try {
                    gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER)
                } catch (t: Throwable) {
                    Log.w(TAG, "requestConnectionPriority threw: $t")
                }
            }

            // Same watchdog as the V2 path. EVERY payload counts as liveness,
            // including heartbeats, because a legacy radar with no traffic
            // behind it emits nothing but heartbeats and is perfectly healthy.
            lastV2FrameMs = clock()
            jobs.launch {
                while (true) {
                    delay(V2_WATCHDOG_TICK_MS)
                    val now = clock()
                    if (V2WatchdogDecider.isStale(now, lastV2FrameMs, V2_FRAME_STALL_MS)) {
                        val ageMs = now - lastV2FrameMs
                        Log.w(TAG, "legacy stream silent for ${ageMs}ms; tearing down")
                        val received = receipts.receivedAgo(now)
                        journal("radar legacy stream silent ${ageMs}ms, last received $received, loop=${step.word}; tearing down")
                        receipts.endingByApp()
                        val threw = disconnectThrew(gatt)
                        if (threw == null) delay(DISCONNECT_ANSWER_MS)
                        linkEnded(null, clock(), threw)
                        return@launch
                    }
                }
            }

            for ((uuid, bytes) in notifyChannel) {
                // Reset in a finally, which the `continue`s run too.
                try {
                    if (uuid == Uuids.CHAR_BATTERY) {
                        step.word = LoopStep.BATTERY
                        val pct = bytes.firstOrNull()?.toInt()?.and(0xFF) ?: continue
                        if (publishRadarBattery(gatt.device?.address, name, pct) && !prefs.isPaused) {
                            haPublisher.offerBattery(name, pct)
                        }
                        continue
                    }
                    if (uuid != Uuids.RADAR_V1) continue
                    step.word = LoopStep.DECODING
                    lastV2FrameMs = clock()
                    if (frames++ == 0) {
                        Log.i(TAG, "first legacy frame")
                        // Only now is this a session worth resetting the backoff
                        // for. A radar that ACKs the subscribe and then streams
                        // nothing is not delivering, and treating the ACK as
                        // success would pin the retry delay at its floor and
                        // churn the radio for the whole ride.
                        lastConnectionReachedDecode = true
                        if (markStreaming()) {
                            journal("radar legacy stream live")
                            // This radar completes no handshake, where the V2
                            // path takes the notice down.
                            notifications.cancelBondLost()
                        }
                        // On a frame, not the subscribe
                        // (`aLegacyStreamThatNeverDeliversIsNotRemembered`).
                        gatt.device?.address?.let { prefs.rangeOnlyRadarMac = it }
                    }
                    // Published on EVERY payload, not only the ones that change the
                    // track set. Heartbeats are the only traffic on an empty road,
                    // and a consumer scoring liveness off the published timestamp
                    // would otherwise call a healthy radar stale within seconds of
                    // the road clearing.
                    RadarStateBus.publish(dec.feed(bytes) ?: dec.currentState())
                } finally {
                    step.word = LoopStep.WAITING
                }
            }
        } finally {
            jobs.cancel()
            // The one line that separates the ways this stream can fail on
            // hardware nobody here owns. Silent, heartbeat-only, unparsable,
            // and parsed-to-nothing all present identically from outside:
            // link up, no targets. Journalled unconditionally rather than to
            // the capture log, so a reporter who never finds that toggle
            // still sends something actionable. Stored too, because a
            // flapping link scrolls the journal's line cap.
            val tally = dec.sessionTally(frames)
            journal("radar legacy stream ended $tally")
            captureLog.clog("# legacy stream ended $tally")
            prefs.radarLegacyTally = tally
            dec.reset()
        }
        return false
    }

    /**
     * Record an attempt that stopped BEFORE there was a service table to
     * describe.
     *
     * The table is the useful half of a probe, and these exits have none: one
     * never opened a GATT, the others never completed discovery. They are
     * recorded anyway because the alternative is silence, and silence here is
     * not neutral - the slot keeps the previous attempt's answer, so a bundle
     * reports a stopping point that this attempt never reached. An outcome
     * with no table says plainly how far it got.
     *
     * It shares the debounce with [recordLinkProbe], so a radar failing this
     * way every 1.5 s still writes once and keeps its `since=`.
     */
    private fun recordPreDiscoveryExit(outcome: String) {
        linkProbe.record(LinkProbe.format(emptyList(), outcome))
    }

    /**
     * Persist what this attempt found and where it stopped, for the
     * diagnostic bundle.
     *
     * The debounce, the per-answer `since=` stamps and their eviction all live
     * in [LinkProbeRecorder], which the front camera shares.
     *
     * [HANDSHAKE_OK] means the sequence completed, NOT that targets will
     * stream: the battery read and subscribe inside the handshake ignore their
     * own results, and that step is what keeps the radar off its legacy
     * stream. The discovered table beside it is what shows a missing battery
     * service, so record the table even on success.
     *
     * The exits before service discovery reach [recordPreDiscoveryExit].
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
            // Swallowed on purpose: this is a diagnostic, and the connection
            // coroutine rides a scope with no exception handler, so an escaping
            // throw would take the process down over a bug report field.
            Log.w(TAG, "link probe failed: $t")
            return
        }
        linkProbe.record(body)
    }

    /**
     * Invokes the hidden BluetoothGatt.refresh() method via reflection.
     *
     * Known Android workaround for stale GATT cache after a firmware-side
     * service change; widely used in OSS BLE projects (Punch Through,
     * Stack Overflow). Android caches the remote GATT database between
     * connections; if the peer's services have changed since the cache
     * was populated, service discovery returns the stale list. The
     * @hide refresh() method clears that cache so the next
     * discoverServices() sees the live characteristics.
     *
     * The method is @hide and could in theory be removed in a future
     * Android release, so the call is wrapped in try/catch and the
     * caller falls back to the original behaviour on failure.
     */
    private fun refreshGattCache(gatt: BluetoothGatt): Boolean = refreshGatt(gatt)

    /**
     * Put one radar battery reading on the battery bus, which refuses a
     * reading that is not a percentage ([BatteryStateBus.update]). Returns
     * the bus's answer; on false nothing was published and the caller must
     * not forward it either.
     *
     * The Home Assistant offer stays at the two notify loops, behind the
     * pause; the handshake's and the legacy read's readings go to the bus
     * only. The return value keeps the two in step: an unpublishable reading
     * must not reach HA either.
     *
     * [mac] is nullable because one caller reads it off a GATT whose device
     * can be absent; a missing MAC costs the slug mapping, not the reading.
     */
    private fun publishRadarBattery(mac: String?, name: String, pct: Int): Boolean {
        val s = slug(name)
        if (!BatteryStateBus.update(BatteryEntry(s, name, pct))) return false
        if (mac != null) macToSlug[mac] = s
        return true
    }

    /** Posts the tail-light failure notification, [silent] or alerting;
     *  `reportFailedSet` decides which and when. The radar cannot be read
     *  back, so a write it ACKs and the light then ignores goes unseen. */
    private fun postRadarLightModeFailNotification(mode: RadarLightMode, silent: Boolean) {
        val modeName = context.getString(
            when (mode) {
                RadarLightMode.NIGHT_FLASH -> R.string.settings_lightmode_night_flash
                RadarLightMode.DAY_FLASH -> R.string.settings_lightmode_day_flash
                RadarLightMode.SOLID -> R.string.settings_lightmode_solid
                RadarLightMode.PELOTON -> R.string.settings_lightmode_peloton
                RadarLightMode.OFF -> R.string.settings_lightmode_off
            },
        )

        notifications.postRadarLightFail(modeName, silent)
    }

    /** An ACKed tail-light write, ours or a granted app's, is taken as the end
     *  of the fault: the entry leaves the shade and the next failure alerts in
     *  full (`aLandedSetTakesTheFailureOffTheShade`, `aFailureAfterALandedSetAlertsAgain`,
     *  `aGrantedAppsLandedWriteTakesTheFailureOffTheShadeAndRearmsItsAlert`).
     *  Our own write whose answer reaches the set after the loop has read a
     *  press on the light's button is not: the phone cannot tell which mode
     *  the radar ended in, so the entry stays and its alert stays spent
     *  (`aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent`). */
    private fun radarLightWriteLanded() = synchronized(radarLightFailLock) {
        radarLightWritesLanded++
        radarLightFailAlerted = false
        notifications.cancelRadarLightFail()
    }

    /**
     * Debug-only radar tail-light mode-set write-probe. Writes `07 00 NN` to
     * the radar's SETTINGS_ACK (6a4e2f11), mirroring the front camera's mode-set,
     * so a bench sweep can find which command sets the tail-light mode (and
     * whether NN selects a cycle-slot or a stable mode-type). The write lands
     * on the live radar connection if one is up. Its only entry point is the
     * dev-only [RemoteControlReceiver] with the probe toggle on, which is not
     * a supported route, so in practice reach the same write through
     * [probeWriteRadarRaw] from the Debug screen's raw-hex field. Not a
     * shipping path - the production controller will be derived once the
     * encoding is pinned.
     */
    fun probeWriteRadarLight(nn: Int) {
        if (nn !in 0..0xFF) {
            captureLog.clog("# radar_probe_write skipped (bad nn=$nn)")
            return
        }
        probeWriteRadar(byteArrayOf(0x07, 0x00, nn.toByte()))
    }

    /** Parse a hex string (spaces ignored) and write it raw to the radar's
     *  control char. Lets the bench probe send any command - mode-set by type
     *  (`06 09 01 TT`), slot-list config (`06 09 05 ...`), etc. - not just
     *  the `07 00 NN` slot select. */
    fun probeWriteRadarRaw(hex: String) {
        val clean = hex.filterNot { it.isWhitespace() }
        val bytes = try {
            require(clean.isNotEmpty() && clean.length % 2 == 0)
            clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        } catch (_: Exception) {
            captureLog.clog("# radar_probe_write skipped (bad hex='$hex')")
            return
        }
        probeWriteRadar(bytes)
    }

    private fun probeWriteRadar(payload: ByteArray) {
        val label = payload.joinToString(" ") { "%02x".format(it) }
        if (!prefs.radarSettingsProbeEnabled) {
            captureLog.clog("# radar_probe_write skipped (probe off) [$label]")
            return
        }
        val gatt = liveRadarGatt
        val queue = liveRadarQueue
        if (gatt == null || queue == null) {
            captureLog.clog("# radar_probe_write skipped (no live radar) [$label]")
            return
        }
        val ch = gatt.getService(Uuids.SVC_CONTROL)?.getCharacteristic(Uuids.SETTINGS_ACK)
        if (ch == null) {
            captureLog.clog("# radar_probe_write skipped (no 2f11) [$label]")
            return
        }
        scope.launch {
            val ok = queue.write(gatt, ch, payload, noResponse = false)
            captureLog.clog("# radar_probe_write [$label] ok=$ok")
        }
    }

    companion object {

        /**
         * Answer a granted app's tail-light request on the binder thread it is
         * blocking.
         *
         * A named function rather than a lambda, because this is the only path in
         * the app that writes to the rider's hardware because a third-party app
         * asked, and a handler that ignored the requested mode and wrote a constant
         * would look the same from a connection harness.
         * `RadarLightWriteForGrantedAppTest` drives it.
         *
         * Blocking, because the AIDL call is synchronous and the consumer is
         * waiting on the answer.
         *
         * The timeout is the load-bearing part. This runs on a binder pool thread,
         * OUTSIDE the controller's scope, so nothing here is cancelled when the
         * link tears down. `BleOpQueue.cancel()` completes only the op already
         * pending: one still buffered is completed only if the consumer reaches
         * it before the teardown cancels the consumer, and otherwise its
         * `await()` would suspend forever, burning one of the process's ~16
         * binder threads permanently. Enough of those and the app answers no
         * transactions at all.
         *
         * Both failures are logged, because this is the only place a maintainer can
         * learn whether a consumer was told no by the clock or by the radio, and
         * the two want different fixes. The throw is caught for a second reason:
         * `runBlocking` rethrows on the binder thread, which the consumer sees as
         * an exception where the contract promises false.
         */
        internal fun writeLightForGrantedApp(
            setMode: suspend (RadarLightMode) -> Boolean,
            mode: RadarLightMode,
            timeoutMs: Long,
        ): Boolean = runCatching {
            runBlocking {
                withTimeoutOrNull(timeoutMs) { setMode(mode) }
                    ?: false.also { Log.w(TAG, "tail-light write for a granted app gave up after ${timeoutMs}ms") }
            }
        }.getOrElse {
            Log.w(TAG, "tail-light write for a granted app threw: $it")
            false
        }
        private const val TAG = "BikeRadar.Radar"

        // V2 data-flow watchdog: if no V2 notification arrives for
        // V2_FRAME_STALL_MS, the link is considered stuck and the GATT is torn
        // down so the outer loop reconnects. The stall must outlast the silence
        // before a walked-away radar's link times out (3 to 4 s on the one phone
        // and radar measured), or the teardown ends the link first and the
        // radar-left-on alarm never hears of it
        // (`aWalkAwayGapOutlastsTheWatchdogsTicksBeforeTheTimeout`).
        const val V2_WATCHDOG_TICK_MS = 2_000L
        const val V2_FRAME_STALL_MS = 5_000L

        /** How long the app waits, before ending the link itself, for the
         *  stack to answer a disconnect that went out: one tick
         *  (`anUnansweredTeardownReadsDownTwoSecondsLater`,
         *  `watchdogTearsDownSilentLegacyStream`). A disconnect call that
         *  throws is taken as not sent, so no answer is awaited. */
        const val DISCONNECT_ANSWER_MS = V2_WATCHDOG_TICK_MS

        /** Probe outcome for a handshake that ran to the end. Says the sequence
         *  completed, not that the radar will stream - see [recordLinkProbe]. */
        const val HANDSHAKE_OK = "handshake-ok"

        /** Stopped before a GATT existed. */
        const val NO_GATT = "no-gatt"

        /** A GATT opened, service discovery did not complete. */
        const val DISCOVERY_FAILED = "discovery-failed"

        /** A discovery request went unanswered for [SERVICES_DISCOVERY_BOUND_MS]. */
        const val DISCOVERY_UNANSWERED = "discovery-unanswered"

        /**
         * Ceiling on a granted app's tail-light write, measured on the binder
         * thread it blocks.
         *
         * Above `BleOpQueue.DEFAULT_TIMEOUT_MS` so a write that reaches the
         * radio has room to answer. That is a claim about an IDLE queue only:
         * the queue is single in-flight, our own auto-mode flips and battery
         * reads use it too, and one op already timing out ahead leaves this
         * one about a second. So a consumer can be told false about a write
         * that later lands - `withTimeoutOrNull` abandons the wait, not the
         * queued op. [writeLightForGrantedApp] logs which of the two happened.
         *
         * It is NOT under every ANR window: it stays under the 20 s service and
         * 10 s broadcast ones and exceeds the 5 s input-dispatch one, so a
         * consumer calling this from its main thread while handling a tap can
         * still ANR. That is a consumer-side bug we cannot fix from here - a
         * radio write to a device that may be asleep has no fast failure - so
         * the AIDL tells consumer authors to call it off the main thread
         * rather than this timeout pretending to make it safe.
         */
        internal const val BRIDGE_WRITE_TIMEOUT_MS = 6_000L

        private const val RADAR_LIGHT_HOLD_LIMIT_MS = 120_000L

        /** The light lines' word for setting the held mode again, where an
         *  automatic set has DAY or NIGHT. */
        private const val HELD = "HELD"
    }
}

/**
 * One connection's record of when it last RECEIVED a frame of the stream it
 * runs, and whether the app chose to end the link.
 *
 * Stamped on the callback thread, not when the decode loop consumes the frame,
 * which can be seconds later (`aStreamingLinkLostJournalsHowLongAfterItsLastFrame`).
 * Only [stream] counts: a V2 radar knocked into its legacy stream still sends
 * heartbeats there, and those must not make its silent V2 stream look alive.
 * A link the app ended has no gap worth recording, since the app chose when.
 * That includes a watchdog teardown, so on a phone whose link takes longer to
 * time out than the watchdog's stall window, a radar walked away from records
 * no gap at all, deliberately (`aWatchdogTeardownJournalsNoGap`).
 */
internal class StreamReceipts(private val clock: () -> Long) {
    @Volatile var stream: UUID = Uuids.RADAR_V2

    private val lastMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val appEnded = java.util.concurrent.atomic.AtomicBoolean(false)

    fun onNotify(uuid: UUID) {
        if (uuid == stream) lastMs.set(clock())
    }

    /** Before the app ends a link, and in closeOnce, which also runs after
     *  the radar ended the link
     *  (`aStreamingLinkCancelledByTheAppJournalsNoGap`). */
    fun endingByApp() = appEnded.set(true)

    val endedByApp: Boolean get() = appEnded.get()

    /** Never negative: a frame landing after [now] was read means the link was up then. */
    fun gapMs(now: Long): Long = maxOf(0L, now - lastMs.get())

    fun receivedAgo(now: Long): String = lastMs.get().let { if (it == 0L) "never" else "${now - it}ms ago" }
}

/**
 * What one connection's decode loop is doing, named in its watchdog's line so
 * a teardown says whether the loop was waiting for a frame or held in a step.
 * Written only by the loop, and a volatile field so marking a step adds no
 * suspension or lock to it. The words are lowercase and digit-free, so the
 * journal's masking leaves them alone (`aWatchdogTeardownNamesTheLoopWaiting`).
 */
internal class LoopStep {
    @Volatile var word: String = WAITING

    companion object {
        const val WAITING = "waiting"
        const val DECODING = "decoding"
        const val LIGHT_STATE = "lightstate"
        const val SETTINGS = "settings"
        const val BATTERY = "battery"
    }
}

/**
 * Clears Android's cached GATT database for a device via the hidden
 * `BluetoothGatt.refresh()`.
 *
 * Known Android workaround for a stale cache after a firmware-side service
 * change; widely used in OSS BLE projects. Android caches the remote GATT
 * database between connections, so if the peer's services changed since the
 * cache was populated, discovery returns the stale list.
 *
 * The method is `@hide` and a future Android release could remove it, which is
 * why this returns a Boolean rather than throwing: callers must decide what an
 * unverifiable table means for them, and both callers in this file refuse to
 * act on one rather than proceeding.
 */
private fun refreshGattCacheByReflection(gatt: BluetoothGatt): Boolean = try {
    val method = BluetoothGatt::class.java.getMethod("refresh")
    method.invoke(gatt) as? Boolean ?: false
} catch (t: Throwable) {
    Log.w("BikeRadar.Radar", "BluetoothGatt.refresh() unavailable: $t")
    false
}
