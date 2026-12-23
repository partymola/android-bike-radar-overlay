// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Starts, stops and replaces the one [EBikeStatusReader], and hands each frame
 * it decodes to [EBikeSnapshotCoordinator], [RadarLinkCoordinator] and
 * [EBikeStateBus]. It follows the eBike data switch itself; [DeviceStarter]
 * tells it of a pairing or an unpairing, and the service of the Bluetooth
 * adapter's edges and the start intent.
 *
 * Main thread only, but for [onEBikeFrame], which runs on the reader's loop.
 */
internal class EBikeReaderLifecycle(
    private val context: Context,
    private val scope: CoroutineScope,
    private val prefs: Prefs,
    private val haPublisher: HaPublisher,
    private val ebikeSnapshotCoordinator: EBikeSnapshotCoordinator,
    private val radarLinkCoordinator: RadarLinkCoordinator,
    private val journal: (String) -> Unit,
    private val clog: (String) -> Unit,
) {
    // Read-only reader for the bike's proprietary live-data stream (the channel
    // the Bosch Flow app uses). Sources the live snapshot. Null unless a reader
    // is running: eBike data off, no permission, no bonded eBike, Bluetooth
    // off, or while a replacement waits.
    @Volatile var ebikeStatusReader: EBikeStatusReader? = null

    // Waits out the reader of an unpaired bike; read and written on Main only.
    private var ebikeReplacement: Job? = null

    /** Starts the reader if the switch is on, and from then on starts and stops
     *  it with the switch. */
    fun launchSwitchFollow() {
        // Follows the switch both ways: Settings and onboarding write only the
        // pref. Collected on Main, like every other caller, so two starts
        // cannot race; the snapshot it maps from is built off Main. The
        // switch-off suspends while the old reader stops, and another start
        // can run on Main meanwhile, so it clears only if none did.
        scope.launch(Dispatchers.Main) {
            prefs.flow.map { it.eBikeDataEnabled }.distinctUntilChanged().flowOn(Dispatchers.IO).collect { enabled ->
                if (enabled) {
                    // Sends a stored state that never reached Home Assistant
                    // (`EBikeLockServiceTest.aStartWithEBikeDataOnSendsTheStoredLockWithNoFrame`).
                    // The switch-off deleted any state stored before it.
                    haPublisher.resendHeardLock()
                    maybeStartEBikeReader()
                } else {
                    // Joined first: the reader still hands over frames it had
                    // received before the cancel, and one landing after
                    // forget() would put the reading back. The bus is reset
                    // again for the same reason: such a frame republishes it
                    // (`aFrameStillBeingHandledWhenTheSwitchGoesOffIsForgottenToo`).
                    val stopped = stopEBikeReader()
                    // Also an unpaired bike's reader still stopping, whose last
                    // frame would otherwise store its lock after the retirement
                    // (`aSwitchOffWhileAnUnpairedBikesReaderStopsStillDropsItsLock`).
                    // Read first: the replacement clears the field as it ends.
                    val replacing = ebikeReplacement
                    stopped?.join()
                    replacing?.join()
                    if (ebikeStatusReader == null) {
                        // Logged only when there was something to forget: the
                        // first emission at every start with eBike data off
                        // lands here too.
                        if (stopped != null || ebikeSnapshotCoordinator.hasEverSeenSnapshot()) {
                            journal("ebike data switched off")
                            clog("# ebike data switched off")
                        }
                        EBikeStateBus.reset()
                        ebikeSnapshotCoordinator.forget()
                        // At every start with eBike data off too; it publishes
                        // only while a retirement is pending.
                        haPublisher.retireEBikeLock()
                    }
                }
            }
        }
    }

    /** Returns the stopped reader's job, for a caller that must wait out the
     *  frames it is still handing over. */
    fun stopEBikeReader(): Job? {
        val job = ebikeStatusReader?.shutdown()
        ebikeStatusReader = null
        EBikeStateBus.reset()
        return job
    }

    /**
     * Lifecycle: start the read-only eBike live-data reader when the feature
     * flag is on AND BLE permissions are granted. [EBikeStatusReader]
     * subscribes to the bike's proprietary status stream (the channel the
     * Bosch Flow app uses) over the existing bonded link, and pushes snapshots
     * into [EBikeSnapshotCoordinator] (for the AlertDecider stationary override +
     * walk-away gate) and [EBikeStateBus] (for the SYSTEM-card eBike row). It
     * never writes the bike's command channel.
     *
     * Flag off / permission missing / no bonded eBike → reader not started,
     * the coordinator snapshot stays null, all downstream consumers fall back to
     * the radar's own bike-speed reading. Graceful degradation for radar-only riders.
     */
    @SuppressLint("MissingPermission")
    fun maybeStartEBikeReader() {
        // Started during a replacement, the new reader would be handed the old
        // one's last frames
        // (`aReplacementPairedWhileTheOldReaderStopsIsReadAfterItsLastFrame`).
        if (ebikeStatusReader != null || ebikeReplacement?.isActive == true) return
        if (!prefs.eBikeDataEnabled) return
        val ebikeMac = if (hasBlePermissions()) EBikeStatusReader.findBondedEBikeMac(context) else null
        val startStage = eBikeStartStage(
            featureEnabled = true,
            blePermitted = hasBlePermissions(),
            bondedMac = ebikeMac,
        )
        EBikeStateBus.setStage(startStage)
        if (startStage != EBikeStage.WAITING || ebikeMac == null) {
            journal("ebike reader not started: $startStage")
            return
        }
        val reader = EBikeStatusReader(
            context = context,
            scope = scope,
            mac = ebikeMac,
            onSnapshot = ::onEBikeFrame,
            // Journalled as well as logged: every stage of this link used to
            // reach logcat only, so a connect failure, a missing status
            // characteristic and a failed subscribe all left the same trace as
            // a healthy idle link - none. The journal is where the other two
            // BLE links already record theirs, and it survives the session.
            log = { m ->
                Log.i("BikeRadar.EBikeStatus", m)
                journal(m)
            },
            // Sink for the Debug "log unknown eBike object IDs" pinning
            // workflow. Always wired so flipping the toggle takes effect on
            // the next frame; the closure no-ops when the pref is off.
            onUnknownRecord = { objId, value ->
                if (prefs.eBikeUnknownObjectLogEnabled) {
                    clog("ebike_unk obj=0x${"%04x".format(objId)} val=$value")
                }
            },
        )
        ebikeStatusReader = reader
        reader.start()
        clog("# ebike status-reader started")
    }

    /** Stops the reader of a bike the paired list no longer holds, forgets
     *  what was heard from it and reads the next paired eBike, if any. A second
     *  eBike paired beside the first changes nothing
     *  (`aSecondEBikeIsReadOnlyOnceTheFirstIsUnpaired`).
     *
     *  The Home Assistant lock and drive-battery entities are kept, unlike at
     *  the switch-off: they stand for the rider's eBike, not this one, and the
     *  next bike heard updates them
     *  (`unpairingTheEBikeBeingReadStopsItsReaderAndTheReplacementIsRead`). */
    fun replaceEBikeReader() {
        journal("ebike unpaired; reader stopped")
        clog("# ebike unpaired")
        val stopped = stopEBikeReader()
        ebikeReplacement = scope.launch(Dispatchers.Main) {
            // As at the switch-off: the old reader still hands over frames.
            stopped?.join()
            EBikeStateBus.reset()
            ebikeSnapshotCoordinator.forget()
            ebikeReplacement = null
            maybeStartEBikeReader()
        }
    }

    /** What the running reader does with each decoded frame. */
    fun onEBikeFrame(snap: LiveDataSnapshot) {
        ebikeSnapshotCoordinator.onSnapshot(snap)
        radarLinkCoordinator.onEBikeReading()
        EBikeStateBus.setSnapshot(snap)
    }

    private fun hasBlePermissions(): Boolean {
        // The eBike reader is a read-only GATT client connecting to a bonded
        // device by address - it needs BLUETOOTH_CONNECT only. It does not
        // advertise (the old peripheral link did; it's gone) and does not scan
        // (the address comes from the bonded-device list).
        return ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
    }
}
