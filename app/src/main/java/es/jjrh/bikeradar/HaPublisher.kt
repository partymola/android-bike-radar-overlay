// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.util.Log
import es.jjrh.bikeradar.data.HaCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Outbound Home Assistant MQTT publishing for device-battery state, the front
 * camera's light mode, the eBike's lock state and drive battery, the ride-edge
 * markers and the periodic ride-summary snapshot. The close-pass event does
 * not go through here: the overlay pipeline publishes it itself. Optional -
 * nothing is sent when HA is not configured, so a radar-only rider who never
 * set up HA pays nothing. What is kept then is the eBike lock state last heard
 * ([offerEBikeLock]) and, in memory only, a drive battery level still pending,
 * both sent once Home Assistant is set up.
 *
 * A fresh [HaClient] is built per publish call from [creds] (whose `baseUrl` /
 * `token` getters re-read storage live), so a credential change takes effect
 * on the next publish here without restarting the service; the lock state, and
 * a drive battery level still pending, are sent again at once
 * ([onHaCredentialsChanged]). The front-mode send is the exception: it uses
 * the service-held client, through the `() -> HaClient` provider
 * [offerFrontMode] takes, which the service rebuilds when the stored
 * credentials change, so it follows a mid-session save too.
 *
 * Threading: [publishRideEdgeIfHa], the battery, front-mode and eBike sends
 * and the ride-summary loop launch into the injected [scope]; the summary path
 * runs on IO and reads + marks the [rideStats] accumulator there. The
 * accumulator stays single-writer-on-Main for its tally side (see
 * BikeRadarService.onCue); this IO reader only consumes a consistent snapshot
 * and never mutates the running totals. The accumulator REFERENCE is swapped
 * from the walk-away tick (IO) when a long radar-off gap starts a new ride,
 * and the service field's @Volatile makes the fresh instance visible here on
 * the next loop pass.
 */
internal class HaPublisher(
    private val scope: CoroutineScope,
    private val creds: HaCredentials,
    private val rideStats: () -> RideStatsAccumulator,
    private val currentRadarMac: () -> String?,
    private val macToSlug: () -> ConcurrentHashMap<String, String>,
    private val loadKnownDevices: () -> List<Pair<String, String>>,
    private val slug: (String) -> String,
    private val newClient: (baseUrl: String, token: String) -> HaClient = ::HaClient,
    /** Stamps the battery heartbeat. */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** What the eBike lock send keeps across restarts; the service's is in
     *  [es.jjrh.bikeradar.data.Prefs]. */
    private val lockMemory: EBikeLockMemory = EBikeLockMemory(),
    /** Alerts paused: a drive battery level waits until they are not. */
    private val isPaused: () -> Boolean = { false },
) {

    // Per-slug HA discovery + throttle state. One HaPublisher is built per
    // service lifetime, so these start empty for each ride.
    private val discoveredSlugs = ConcurrentHashMap.newKeySet<String>()
    private val lastHaPublishMs = ConcurrentHashMap<String, Long>()
    private val lastPublishedPct = ConcurrentHashMap<String, Int>()
    private val rideSummaryDiscoveredSlugs = ConcurrentHashMap.newKeySet<String>()
    private val frontModeDiscoveredSlugs = ConcurrentHashMap.newKeySet<String>()

    private fun client() = newClient(creds.baseUrl, creds.token)

    private class PendingSend(val send: suspend () -> Boolean, val waiters: List<CompletableDeferred<Boolean>>)

    private class SendSlot {
        var draining = false
        var pending: PendingSend? = null
    }

    // Per device and entity; guarded by itself.
    private val sendSlots = HashMap<String, SendSlot>()

    /**
     * Queues a battery reading for Home Assistant and returns at once: the
     * send runs on this publisher's scope, never on the caller's, so a
     * connection loop never waits on Home Assistant
     * (`RadarLinkControllerHarnessTest.aHungBatterySendDoesNotHoldTheRadarFrames`).
     * One send per device runs at a time, and a reading offered while one runs
     * replaces any still waiting (`offersDuringAHungSendCollapseToTheNewest`).
     */
    fun offerBattery(name: String, pct: Int) = enqueueBattery(name, pct, null)

    /**
     * [offerBattery], then waits for the send this reading went out in: its
     * own, or the newer one that replaced it. True when nothing needed
     * sending or the send succeeded, so a caller's throttle arms; false on a
     * failed send.
     */
    suspend fun sendBattery(name: String, pct: Int): Boolean {
        val result = CompletableDeferred<Boolean>()
        enqueueBattery(name, pct, result)
        return result.await()
    }

    private fun enqueueBattery(name: String, pct: Int, waiter: CompletableDeferred<Boolean>?) {
        val s = slug(name)
        enqueue("$s/battery", waiter) { sendBatteryIfDue(s, name, pct) }
    }

    /**
     * Queues the front camera's light [mode] for Home Assistant, or only its
     * discovery when [mode] is null, and returns at once, as [offerBattery]
     * does and on a queue of its own
     * (`CameraLightLinkControllerHarnessTest.aHungFrontModeSendDoesNotHoldTheCameraLoop`,
     * `theNewestFrontModeGoesNextWhenSeveralWaitBehindAHungSend`). Each send
     * publishes the discovery first until one succeeds, so a discovery-only
     * offer never replaces a mode still waiting
     * (`aDiscoveryOnlyOfferDoesNotReplaceAWaitingMode`). [ha] is read when the
     * send runs (`theFrontModeGoesToTheClientCurrentWhenItsSendRuns`).
     */
    fun offerFrontMode(ha: () -> HaClient, deviceSlug: String, name: String, mode: String?) = enqueue("$deviceSlug/front_mode", null, yieldsToWaiting = mode == null) {
        sendFrontMode(ha(), deviceSlug, name, mode)
    }

    private suspend fun sendFrontMode(ha: HaClient, s: String, name: String, mode: String?): Boolean {
        if (!ha.isConfigured()) return true
        if (frontModeDiscoveredSlugs.add(s) && !ha.publishFrontModeDiscovery(s, name)) frontModeDiscoveredSlugs.remove(s)
        return mode == null || ha.publishFrontModeState(s, mode)
    }

    /** What Home Assistant should hold for the eBike; guarded by itself. All
     *  eBike traffic, lock, drive battery and retirement, goes through one
     *  queue whose pass reads this when it runs, so no pass starts with an
     *  older state than the newest offered
     *  (`HaPublisherTest.lockOffersDuringAHungSendCollapseToTheNewest`) and a
     *  retirement waits for the pass in flight
     *  (`aRetirementWaitsForTheDriveBatterySendInFlightAndThenRemovesIt`). */
    private class LockSlot {
        var wanted: EBikeLockReport? = null

        // [wanted] still has to reach Home Assistant, so a pass run for a
        // level does not publish the retained lock again
        // (`aDriveBatteryLevelDoesNotSendTheLockAgain`). Set through
        // [requestLock], whose count keeps an offer made while a send is out
        // from being cleared when that send lands, even for an equal state.
        var lockToSend = false
        var lockRequests = 0

        fun requestLock() {
            lockToSend = true
            lockRequests++
        }

        // The drive battery level still to send, in memory only. Cleared once
        // it lands on the credentials its pass began with, and by the
        // switch-off; never by a failure or the pause.
        var level: Int? = null
        var retire = false
        var firstOffer = true
        var discovered = false

        // The drive battery's discovery, which the retirement and new
        // credentials reset with the lock's.
        var batteryDiscovered = false

        // Moved on by new credentials, so a discovery that lands on the old
        // ones is not taken for one on the new.
        var credentials = 0
        var failures = 0
        var retry: Job? = null
    }

    // Also guards this publisher's reads and writes of [lockMemory];
    // Prefs.eBikeDataEnabled writes the stored state outside it.
    private val lockSlot = LockSlot()

    /**
     * Queues the eBike's lock state for Home Assistant and returns at once,
     * since it is offered from the eBike read loop
     * (`EBikeStatusReaderLoopTest.aHungLockSendDoesNotHoldTheEBikeFrames`). The
     * newest offer goes next and replaces a waiting retry
     * (`HaPublisherTest.lockOffersDuringAHungSendCollapseToTheNewest`,
     * `aNewerOfferDuringTheBackoffIsWhatGetsSentAndNeverTheFailedOne`). A failed
     * send is tried again on [LOCK_RETRY_MS] with no new offer
     * (`aFailedLockSendIsRetriedOnABackoffWithNoNewOffer`), unless only new
     * credentials can fix it ([LOCK_NOT_RETRIED]).
     *
     * The state is stored as heard, whether or not it is sent, and marked
     * delivered once its own publish lands
     * (`aStateLandingAfterANewerOneWasHeardLeavesTheNewerUndelivered`). The
     * first offer after a restart that hears the stored state sends it with
     * its stored time, so a restart does not move the time Home Assistant
     * shows (`aRestartHearingTheStoredStateSendsItWithItsStoredTime`), and a
     * change that never reached Home Assistant before the restart still does
     * (`aChangeHeardButNeverDeliveredBeforeARestartIsSentAfterIt`), as it
     * does at the start itself ([resendHeardLock]). A lock heard ends a
     * pending retirement.
     */
    fun offerEBikeLock(locked: Boolean, sinceIso: String) {
        synchronized(lockSlot) {
            val stored = lockMemory.heard
            val report = if (lockSlot.firstOffer && stored != null && stored.locked == locked) stored else EBikeLockReport(locked, sinceIso)
            lockSlot.firstOffer = false
            // The same pair stays delivered (`theDeliveredStateHeardAgainAfterARestartStaysDelivered`).
            if (report != stored) lockMemory.heard = report
            lockMemory.retirePending = false
            lockSlot.wanted = report
            lockSlot.requestLock()
            lockSlot.retire = false
            cancelLockRetry()
        }
        enqueueEBike()
    }

    /** At a start with eBike data on, and when it is switched back on: sends
     *  a stored lock state that never reached Home Assistant, with its stored
     *  time, since the bike may not be heard again for days
     *  (`aStartSendsAStoredLockThatNeverLandedWithItsStoredTime`,
     *  `aStartSendsNothingForAStoredLockThatLanded`). New credentials still
     *  get one that did (`newCredentialsGetTheStoredLockThatLandedOnTheOldOnes`).
     *  Leaves a pending retirement alone: only a lock heard, a landed
     *  retirement, one that keeps the battery entity for a level offered
     *  since ([retire]), Home Assistant not set up or a refusal in
     *  [LOCK_NOT_RETRIED] ends it, so a retirement left pending is still run
     *  by the next switch-off (`aStartWithEBikeDataOnKeepsAPendingRetirement`,
     *  `aRetirementLeftPendingAcrossAStartWithEBikeDataOnRunsAtTheNextSwitchOff`,
     *  `eBikeDataBackOnLetsAFailingRetirementFinish`). Nothing once a state is
     *  wanted (`aSecondResendSendsNothingMore`). */
    fun resendHeardLock() {
        synchronized(lockSlot) {
            val heard = lockMemory.heard
            if (heard == null || lockSlot.wanted != null) return
            lockSlot.wanted = heard
            if (lockMemory.delivered) return
            lockSlot.requestLock()
        }
        enqueueEBike()
    }

    /** At eBike data switched off, and at a start with it off: deletes the
     *  stored lock state at once, whether or not Home Assistant can be
     *  reached (`aRetirementDeletesTheStoredLockAtOnceEvenIfItFails`), and
     *  asks Home Assistant to remove the lock and drive-battery entities while
     *  a retirement is pending, which a drive battery publish attempted with
     *  no lock heard also sets (`aDriveBatterySentWithNoLockIsRetiredAtTheSwitchOff`)
     *  (`retiringWithNothingStoredSendsNothingAndTimesNoRetry`,
     *  `aStartWithARetirementPendingAndEBikeDataOffRetiresAgain`). New
     *  credentials during a failed retirement's backoff retry it at once
     *  (`newCredentialsDuringARetirementsBackoffRetireAtOnce`). With Home
     *  Assistant not set up the retirement ends, so credentials saved later
     *  get none
     *  (`newCredentialsAfterARetirementWithHomeAssistantUnconfiguredSendNothing`);
     *  so does one refused for a cause in [LOCK_NOT_RETRIED]. A lock heard
     *  after any retirement gets its own time
     *  (`aMatchingLockAfterAFailedRetirementGetsItsOwnTime`). Drops a level
     *  not yet sent (`aDriveBatteryLevelWaitingAtTheSwitchOffIsNotSent`), and
     *  runs behind the pass already in flight
     *  (`aRetirementWaitingBehindAHungSendRemovesWhatThatSendDelivered`). */
    fun retireEBikeLock() {
        synchronized(lockSlot) {
            lockMemory.forgetHeard()
            lockSlot.retire = true
            lockSlot.firstOffer = false
            lockSlot.wanted = null
            lockSlot.lockToSend = false
            lockSlot.level = null
            cancelLockRetry()
        }
        HaHealthBus.forget(HaFamily.EBIKE_BATTERY)
        enqueueEBike()
    }

    /**
     * Queues the eBike's drive battery level for Home Assistant and returns at
     * once, since it is offered from the eBike read loop
     * (`EBikeStatusReaderLoopTest.aHungDriveBatterySendDoesNotHoldTheEBikeFrames`).
     * The newest level waiting replaces an older one, and the lock still to
     * send goes too (`HaPublisherTest.aDriveBatteryOfferDoesNotReplaceAWaitingLockSend`).
     * Its discovery goes before the first level, and again after new
     * credentials or a retirement
     * (`aDriveBatterySentAfterARetirementSendsItsDiscoveryAgain`). A failed
     * level is retried on the eBike backoff
     * (`aFailedDriveBatteryLevelIsRetriedOnTheBackoff`). None goes while
     * alerts are paused: a level the pause holds keeps that backoff running
     * and goes at its first retry after the pause
     * (`aLevelWhoseRetryFallsInAPauseGoesAfterThePause`).
     */
    fun offerEBikeBattery(pct: Int) {
        synchronized(lockSlot) { lockSlot.level = pct }
        enqueueEBike()
    }

    /** The level to publish now, or null, in one block with the mark that
     *  Home Assistant may hold the entity: a switch-off before it finds no
     *  level to send, and one after it has the entity to retire
     *  (`aDriveBatterySendStartingAsEBikeDataIsSwitchedOffSendsNothing`,
     *  `aDriveBatteryDiscoveryThatFailsIsStillRetiredAtTheSwitchOff`). A level
     *  offered while a retirement is still to run waits for it
     *  (`aLevelOfferedWithEBikeDataBackOnWhileADiscoveryIsOutIsKept`), and
     *  none is claimed while alerts are paused, the state publish after a
     *  discovery included (`aPauseStartingDuringTheDriveBatteryDiscoveryHoldsItsLevel`). */
    private fun claimLevel(): Int? {
        val paused = isPaused()
        return synchronized(lockSlot) {
            val level = lockSlot.level
            if (level == null || lockSlot.retire || paused) return null
            if (!lockMemory.batterySent) lockMemory.batterySent = true
            level
        }
    }

    /** After [claimLevel] claimed nothing, a level still pending is held by
     *  the pause, or was offered just after a retirement's last check, when
     *  the offer's own queued pass sends it. A cause the backoff retries,
     *  reported nowhere, keeps a pass timed for after the pause, since the
     *  bike may stream nothing more
     *  (`aLevelWhoseRetryFallsInAPauseGoesAfterThePause`,
     *  `aLevelOfferedBeforeAPauseWhosePassRunsInItGoesAfterThePause`). */
    private fun unclaimed(): HaFailure? = synchronized(lockSlot) {
        if (lockSlot.level != null) HaFailure.UNKNOWN else null
    }

    /** Null once the pending level has landed, or none is due; otherwise
     *  why it failed, or [unclaimed]'s cause for one the pause holds. Either
     *  leaves the level pending. */
    private suspend fun sendLevel(ha: HaClient, credentials: Int): HaFailure? {
        if (!synchronized(lockSlot) { lockSlot.batteryDiscovered }) {
            claimLevel() ?: return unclaimed()
            if (!ha.publishEBikeBatteryDiscovery()) return batteryFailed(ha, "eBike battery discovery failed")
            synchronized(lockSlot) { if (lockSlot.credentials == credentials) lockSlot.batteryDiscovered = true }
        }
        val level = claimLevel() ?: return unclaimed()
        if (!ha.publishEBikeBatteryState(level)) return batteryFailed(ha, "eBike battery publish failed")
        // A newer level offered meanwhile stays (`driveBatteryOffersDuringAHungSendCollapseToTheNewest`),
        // and one that landed on the old credentials goes to the new
        // (`aDriveBatteryStateInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes`).
        synchronized(lockSlot) { if (lockSlot.level == level && lockSlot.credentials == credentials) lockSlot.level = null }
        HaHealthBus.reportOk(HaFamily.EBIKE_BATTERY)
        return null
    }

    private fun batteryFailed(ha: HaClient, message: String): HaFailure {
        Log.w(TAG, "HA $message")
        val cause = ha.lastFailure ?: HaFailure.UNKNOWN
        HaHealthBus.reportError(HaFamily.EBIKE_BATTERY, message, cause)
        return cause
    }

    /** New Home Assistant credentials: the lock's discovery and state go again,
     *  to the server they now name, and a waiting retry goes at once
     *  (`newCredentialsGetTheLockAndItsDiscoveryAgain`,
     *  `aLockHeardBeforeHomeAssistantWasSetUpGoesOutOnceItIs`,
     *  `newCredentialsDuringTheBackoffSendAtOnceAndStartItAgain`), as does
     *  one that failed in a way no retry fixes
     *  (`newCredentialsSendAgainAfterAFailureNoRetryCanFix`). The stored state
     *  counts as undelivered until the new server gets it
     *  (`aStoredLockThatNewCredentialsDidNotGetIsSentAtTheNextStart`). A level
     *  still pending goes too; one already delivered waits for the next offer
     *  (`newCredentialsDoNotSendTheDriveBatteryLevelAgainByThemselves`). */
    fun onHaCredentialsChanged() {
        val send = synchronized(lockSlot) {
            lockMemory.delivered = false
            lockSlot.discovered = false
            lockSlot.batteryDiscovered = false
            lockSlot.credentials++
            if (lockSlot.wanted != null) lockSlot.requestLock()
            cancelLockRetry()
            lockSlot.lockToSend || lockSlot.retire || lockSlot.level != null
        }
        if (send) enqueueEBike()
    }

    private fun enqueueEBike() = enqueue(EBIKE_KEY, null) { sendEBike() }

    /** Under [lockSlot]. */
    private fun cancelLockRetry() {
        lockSlot.failures = 0
        lockSlot.retry?.cancel()
        lockSlot.retry = null
    }

    /** [step], with a throw reported under [family], the half that threw, so
     *  that half's next success clears it
     *  (`aDriveBatterySendThatThrowsIsReportedAsTheBatterysNotTheLocks`). */
    private inline fun reportingThrows(family: HaFamily, step: () -> HaFailure?): HaFailure? = try {
        step()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "HA eBike send threw: ${t.javaClass.simpleName}")
        HaHealthBus.reportError(family, "eBike send threw", HaFailure.UNKNOWN)
        HaFailure.UNKNOWN
    }

    private suspend fun sendEBike(): Boolean {
        val failure = reportingThrows(HaFamily.EBIKE_LOCK) { reconcileEBike() }
        synchronized(lockSlot) {
            // An earlier send's retry may still wait (`aFailedSendWithAnotherWaitingBehindItLeavesOneRetry`).
            lockSlot.retry?.cancel()
            lockSlot.retry = null
            if (failure == null) {
                lockSlot.failures = 0
            } else if (failure !in LOCK_NOT_RETRIED) {
                val wait = LOCK_RETRY_MS[minOf(lockSlot.failures, LOCK_RETRY_MS.lastIndex)]
                lockSlot.failures++
                lockSlot.retry = scope.launch {
                    delay(wait)
                    enqueueEBike()
                }
            }
        }
        return failure == null
    }

    /** One pass over [lockSlot]: the retirement, then the lock still to send,
     *  then the pending level. Null when Home Assistant holds what it should,
     *  or HA is not set up, which leaves the lock and the level for
     *  [onHaCredentialsChanged] to send
     *  (`aDriveBatteryLevelOfferedBeforeHomeAssistantWasSetUpGoesOutOnceItIs`)
     *  and ends a retirement; otherwise why it failed, or the cause
     *  [unclaimed] gives a level the pause holds. */
    private suspend fun reconcileEBike(): HaFailure? {
        // Before the client, so new credentials saved as it is built count as
        // new (`newCredentialsSavedAsASendBuildsItsClientStillGetTheDiscovery`).
        val credentials = synchronized(lockSlot) { lockSlot.credentials }
        val ha = client()
        if (!ha.isConfigured()) {
            synchronized(lockSlot) { if (lockSlot.retire) lockMemory.retirePending = false }
            return null
        }
        retire(ha)?.let { return it }
        sendLock(ha, credentials)?.let { return it }
        return reportingThrows(HaFamily.EBIKE_BATTERY) { sendLevel(ha, credentials) }
    }

    /** With eBike data off, removes the lock and drive battery entities while
     *  a retirement is pending. A level pending when it runs was offered with
     *  eBike data back on, since the switch-off drops one: the battery entity
     *  is kept for it, and only the lock's half runs
     *  (`aLevelSentWithEBikeDataBackOnSurvivesTheRetirementsBackoff`). The
     *  retirement ends before the pass publishes anything else, so a
     *  switch-off after that marks its own
     *  (`aSwitchOffWhileALockHeardDuringARetirementIsSentRetiresIt`,
     *  `aSwitchOffWhileALevelHeardDuringARetirementIsSentRetiresIt`). */
    private suspend fun retire(ha: HaClient): HaFailure? {
        val pending = synchronized(lockSlot) {
            if (!lockSlot.retire) return null
            lockMemory.retirePending
        }
        // A level failure the pass before the switch-off reported
        // (`aDriveBatteryLevelFailingAfterTheSwitchOffLeavesNoFailureBehind`).
        HaHealthBus.forget(HaFamily.EBIKE_BATTERY)
        if (pending) {
            // Before the attempt: one that removes an entity and then fails
            // has taken its discovery with it.
            synchronized(lockSlot) { lockSlot.discovered = false }
            if (!ha.retireEBikeLock()) return retirementFailed(ha)
            if (synchronized(lockSlot) { lockSlot.level == null }) {
                synchronized(lockSlot) { lockSlot.batteryDiscovered = false }
                if (!ha.retireEBikeBattery()) return retirementFailed(ha)
                endRetirement()
            }
            HaHealthBus.reportOk(HaFamily.EBIKE_LOCK)
        } else {
            HaHealthBus.forget(HaFamily.EBIKE_LOCK)
        }
        synchronized(lockSlot) {
            if (lockSlot.level != null) {
                lockSlot.retire = false
                if (lockMemory.retirePending) {
                    // The battery entity was kept, so the next switch-off
                    // retires it. Marked first: a stop between the two stored
                    // writes then leaves the retirement pending, not lost.
                    lockMemory.batterySent = true
                    lockMemory.retirePending = false
                }
            }
        }
        return null
    }

    private fun retirementFailed(ha: HaClient): HaFailure {
        val cause = lockFailed(ha, "eBike retirement failed")
        // Not retried, so ended as with Home Assistant not set up
        // (`aRetirementRefusedForItsTokenEndsAndTimesNoRetry`).
        if (cause in LOCK_NOT_RETRIED) endRetirement()
        return cause
    }

    /** Null once the lock still to send has landed, or none is; otherwise
     *  why it failed. */
    private suspend fun sendLock(ha: HaClient, credentials: Int): HaFailure? {
        val (wanted, requests) = synchronized(lockSlot) {
            val wanted = lockSlot.wanted
            if (wanted == null || !lockSlot.lockToSend || lockSlot.retire) return null
            wanted to lockSlot.lockRequests
        }
        if (!synchronized(lockSlot) { lockSlot.discovered }) {
            if (!ha.publishEBikeLockDiscovery()) return lockFailed(ha, "eBike lock discovery failed")
            synchronized(lockSlot) { if (lockSlot.credentials == credentials) lockSlot.discovered = true }
        }
        if (!ha.publishEBikeLockState(wanted.locked, wanted.sinceIso)) return lockFailed(ha, "eBike lock publish failed")
        synchronized(lockSlot) {
            // Landed on the server the credentials now name.
            if (lockSlot.credentials == credentials) {
                if (lockMemory.heard == wanted) lockMemory.delivered = true
                if (lockSlot.lockRequests == requests) lockSlot.lockToSend = false
            }
        }
        HaHealthBus.reportOk(HaFamily.EBIKE_LOCK)
        return null
    }

    private fun endRetirement() {
        synchronized(lockSlot) { lockMemory.retirePending = false }
    }

    private fun lockFailed(ha: HaClient, message: String): HaFailure {
        Log.w(TAG, "HA $message")
        val cause = ha.lastFailure ?: HaFailure.UNKNOWN
        HaHealthBus.reportError(HaFamily.EBIKE_LOCK, message, cause)
        return cause
    }

    /** An offer replaces the one waiting for [key], unless it [yieldsToWaiting]. */
    private fun enqueue(
        key: String,
        waiter: CompletableDeferred<Boolean>?,
        yieldsToWaiting: Boolean = false,
        send: suspend () -> Boolean,
    ) {
        val startDrain = synchronized(sendSlots) {
            val slot = sendSlots.getOrPut(key) { SendSlot() }
            val waiting = slot.pending
            val kept = if (yieldsToWaiting && waiting != null) waiting.send else send
            slot.pending = PendingSend(kept, waiting?.waiters.orEmpty() + listOfNotNull(waiter))
            val idle = !slot.draining
            slot.draining = true
            idle
        }
        if (startDrain) scope.launch { drain(key) }
    }

    private suspend fun drain(key: String) {
        while (true) {
            val next = synchronized(sendSlots) {
                val slot = sendSlots.getValue(key)
                val p = slot.pending
                slot.pending = null
                if (p == null) slot.draining = false
                p
            } ?: return
            val ok = try {
                next.send()
            } catch (e: CancellationException) {
                val queued = synchronized(sendSlots) {
                    val slot = sendSlots.getValue(key)
                    slot.draining = false
                    slot.pending.also { slot.pending = null }
                }
                (next.waiters + queued?.waiters.orEmpty()).forEach { it.cancel(e) }
                throw e
            } catch (t: Throwable) {
                // Swallowed on purpose: the drain rides a scope with no exception
                // handler, so a throw escaping here would take the process down.
                Log.w(TAG, "HA send for $key threw: ${t.javaClass.simpleName}")
                false
            }
            next.waiters.forEach { it.complete(ok) }
        }
    }

    /**
     * Sends [pct] when it differs from the last value sent for this device,
     * or [BATTERY_HA_HEARTBEAT_MS] after it, so HA's last-update stays recent;
     * records it on success. Decided when the send runs, not when the reading
     * was offered, so a repeat of the reading in flight is not sent twice.
     */
    private suspend fun sendBatteryIfDue(s: String, name: String, pct: Int): Boolean {
        val now = wallClock()
        val lastMs = lastHaPublishMs[s] ?: 0L
        val due = pct != lastPublishedPct[s] || (now - lastMs) >= BATTERY_HA_HEARTBEAT_MS
        if (!due) return true
        val ok = publishBatteryToHa(name, pct)
        if (ok) {
            lastHaPublishMs[s] = now
            lastPublishedPct[s] = pct
        }
        return ok
    }

    /**
     * Fire-and-forget HA publish for ride-edge events. Called from
     * the BLE callback thread; launches into [scope] so the BLE thread is
     * never blocked. Silently no-ops when HA isn't configured; the
     * decider still keeps state, just nothing reaches the dashboard for
     * radar-only riders who never set up HA.
     */
    fun publishRideEdgeIfHa(edgeName: String, timestampIso: String) {
        scope.launch {
            val ha = client()
            if (!ha.isConfigured()) return@launch
            val ok = ha.publishRideEdge(edgeName, timestampIso)
            if (ok) {
                HaHealthBus.reportOk(HaFamily.RIDE_EDGE)
            } else {
                HaHealthBus.reportError(
                    HaFamily.RIDE_EDGE,
                    "ride-edge publish failed",
                    ha.lastFailure ?: HaFailure.UNKNOWN,
                )
                Log.w(TAG, "HA ride-edge publish failed: $edgeName")
            }
        }
    }

    /**
     * Publishes a battery percentage. Returns true on success, and also when
     * HA isn't configured at all, so the 5-minute read throttle, which arms on
     * [sendBattery]'s answer, arms. A transient HA failure returns false and
     * leaves that throttle unarmed: the device's next scan sighting, the cache
     * replay at service start or Bluetooth on, or its pairing reads it again
     * rather than skipping it as throttled. The scan reports a device once per
     * presence, not per advert.
     */
    private suspend fun publishBatteryToHa(name: String, pct: Int): Boolean {
        val ha = client()
        if (!ha.isConfigured()) return true

        val s = slug(name)
        var newlyDiscovered = false
        if (discoveredSlugs.add(s)) {
            val ok = ha.publishBatteryDiscovery(s, name)
            if (!ok) {
                discoveredSlugs.remove(s)
                Log.w(TAG, "HA discovery failed for ${HaClient.NS}_${s}_battery")
                // Reported, not just logged: a token broken from the first
                // publish makes discovery fail on every attempt, and a family
                // that never reports reads in the bundle as "not published
                // this session" - which is the wording for a quiet stream,
                // not a failing one.
                HaHealthBus.reportError(
                    HaFamily.BATTERY,
                    "battery discovery failed",
                    ha.lastFailure ?: HaFailure.UNKNOWN,
                )
                return false
            }
            Log.i(TAG, "HA discovery published for ${HaClient.NS}_${s}_battery")
            newlyDiscovered = true
        }
        val ok = ha.publishBatteryState(s, pct)
        if (newlyDiscovered) {
            // Retire this device's entities from the naming generations the
            // app has shipped, so the old ones do not sit beside the new.
            // Launched, never awaited: a couple of dozen sequential round
            // trips would hold this device's next battery send behind them.
            scope.launch {
                val retired = ha.cleanupStaleDiscoveryTopics(listOf(s))
                Log.i(TAG, "HA stale-entity cleanup for $s: ok=$retired")
            }
        }
        if (ok) {
            HaHealthBus.reportOk(HaFamily.BATTERY)
        } else {
            HaHealthBus.reportError(
                HaFamily.BATTERY,
                "battery publish failed",
                ha.lastFailure ?: HaFailure.UNKNOWN,
            )
            Log.w(TAG, "HA state publish failed for ${HaClient.NS}/$s/battery")
        }
        return ok
    }

    fun launchRideSummaryPublishLoop() {
        scope.launch(Dispatchers.IO) {
            while (true) {
                delay(RIDE_SUMMARY_PUBLISH_PERIOD_MS)
                publishRideSummaryIfChanged()
            }
        }
    }

    /**
     * Publishes the current ride-summary snapshot if anything changed since
     * the last successful publish. Called periodically by the publish loop
     * and ad-hoc on radar disconnect for a snappier final value.
     *
     * Discovery is published once per slug per service lifetime, gated by
     * [rideSummaryDiscoveredSlugs]. A discovery failure is rolled back so
     * the next call retries. The state sent with a discovery is not marked
     * published, so the next call sends it again: Home Assistant subscribes
     * to a new config's topic after a short wait, and the state is not
     * retained (`theStateSentWithItsDiscoveryIsSentAgainOnTheNextCall`).
     */
    suspend fun publishRideSummaryIfChanged() {
        val ha = client()
        if (!ha.isConfigured()) return
        val stats = rideStats()
        if (!stats.changedSinceLast()) return
        val mac = currentRadarMac() ?: return
        val map = macToSlug()
        val slug = map[mac]
            ?: map[mac.uppercase(Locale.ROOT)]
            ?: return
        val deviceName = loadKnownDevices()
            .firstOrNull { it.second.equals(mac, ignoreCase = true) }
            ?.first
            ?: "radar"

        val discovering = rideSummaryDiscoveredSlugs.add(slug)
        if (discovering) {
            val ok = ha.publishRideSummaryDiscovery(slug, deviceName)
            if (!ok) {
                rideSummaryDiscoveredSlugs.remove(slug)
                Log.w(TAG, "ride-summary discovery publish failed; will retry")
                HaHealthBus.reportError(
                    HaFamily.RIDE_SUMMARY,
                    "ride-summary discovery failed",
                    ha.lastFailure ?: HaFailure.UNKNOWN,
                )
                return
            }
            Log.i(TAG, "ride-summary discovery published for $slug")
        }

        val ok = ha.publishRideSummaryState(slug, stats.snapshot())
        if (ok) {
            if (!discovering) stats.markPublished()
            HaHealthBus.reportOk(HaFamily.RIDE_SUMMARY)
        } else {
            Log.w(TAG, "ride-summary state publish failed")
            HaHealthBus.reportError(
                HaFamily.RIDE_SUMMARY,
                "ride-summary publish failed",
                ha.lastFailure ?: HaFailure.UNKNOWN,
            )
        }
    }

    companion object {
        private const val TAG = "BikeRadar"

        const val BATTERY_HA_HEARTBEAT_MS = 5 * 60 * 1000L

        // Ride-summary publish cadence. The accumulator only changes on
        // radar events, so most ticks short-circuit via changedSinceLast.
        // 60 s is fine-grained enough that a close-pass shows up in HA
        // within a minute, while still cheap when the rider is parked.
        const val RIDE_SUMMARY_PUBLISH_PERIOD_MS = 60_000L

        private const val EBIKE_KEY = "ebike"

        /** The wait before each retry of a failed eBike send, lock, drive
         *  battery or retirement; the last repeats. */
        private val LOCK_RETRY_MS = longArrayOf(5_000L, 15_000L, 60_000L, 5 * 60_000L)

        /** Failures only new credentials can fix, so no retry is timed: a
         *  lock state goes again with those, the next offer or the next start
         *  (`HaPublisherTest.aRefusedTokenIsNotRetried` and the two beside
         *  it), a pending level, kept in memory only, with those or the next
         *  offer, and a retirement ends. A missing MQTT integration is
         *  retried, since Home Assistant answers before its MQTT has set up
         *  (`aMissingMqttIntegrationIsRetried`). */
        private val LOCK_NOT_RETRIED = setOf(HaFailure.AUTH, HaFailure.URL_INVALID, HaFailure.INSECURE_REFUSED)
    }
}

/** An eBike lock state and when the phone first heard the bike in it. */
data class EBikeLockReport(val locked: Boolean, val sinceIso: String)

/** What the eBike lock send keeps across restarts, in memory unless a
 *  subclass stores it. Storing [heard] clears [delivered]. */
open class EBikeLockMemory {
    open var heard: EBikeLockReport? = null
        set(v) {
            field = v
            delivered = false
        }

    /** Home Assistant got [heard]. */
    open var delivered = false

    /** Home Assistant may still hold a state [forgetHeard] deleted, or the
     *  drive battery's entity. */
    open var retirePending = false

    /** Home Assistant may hold the drive battery's entity: set before a
     *  publish is attempted
     *  (`HaPublisherTest.aDriveBatteryDiscoveryThatFailsIsStillRetiredAtTheSwitchOff`),
     *  and when a retirement keeps the entity for a level
     *  (`aDriveBatteryLevelOfferedBeforeTheRetirementRunsIsSentOnceTheLockIsRetired`). */
    open var batterySent = false

    /** Deletes [heard] and clears [batterySent], setting [retirePending] if
     *  either was there. */
    open fun forgetHeard() {
        if (heard == null && !batterySent) return
        retirePending = true
        heard = null
        batterySent = false
    }
}
