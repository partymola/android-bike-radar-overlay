// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.SystemClock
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
 * markers, the periodic ride-summary snapshot and each finished ride
 * ([offerRideFinal]). The close-pass event does not go through here: the
 * overlay pipeline publishes it itself. Optional - nothing is sent when HA is
 * not configured, so a radar-only rider who never set up HA sends nothing. What
 * is kept then is the eBike lock state last heard ([offerEBikeLock]) and, in
 * memory only, a drive battery level still pending, both sent once Home
 * Assistant is set up; no ride written meanwhile is ever sent.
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
 * Threading: [publishRideEdgeIfHa], the battery, front-mode and eBike sends,
 * the ride-final pass and its retry or wait timer, and the ride-summary loop
 * launch into the injected [scope]; the summary path runs on IO and reads +
 * marks the [rideStats] accumulator there. The accumulator stays
 * single-writer-on-Main for its tally side (see BikeRadarService.onCue); this
 * IO reader only consumes a consistent snapshot and never mutates the running
 * totals. The accumulator REFERENCE is swapped by [RideEndReporter] as a new
 * ride starts, on whichever thread runs its pass, and the service field's
 * @Volatile makes the fresh instance visible here on the next loop pass.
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
    /** The ride history, which is the `ride_final` queue. */
    private val rideHistory: () -> List<RideHistoryRecord> = { emptyList() },
    /** What the `ride_final` send keeps across restarts; the service's is
     *  [StoredRideFinalMemory]. */
    private val rideFinalMemory: RideFinalMemory = RideFinalMemory(),
    /** For how long Home Assistant has been answering, and when a `ride_final`
     *  wait ends. Uptime, the clock [delay] runs on, so deep sleep neither
     *  stretches a wait into a restart nor counts as answers. That [delay]
     *  leaves deep sleep out is the platform's behaviour; no unit test can
     *  drive it. */
    private val monoClock: () -> Long = { SystemClock.uptimeMillis() },
) {

    /** What the Home Assistant the credentials name has been sent, by slug. */
    private class Announced {
        val discoveredSlugs: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val lastHaPublishMs = ConcurrentHashMap<String, Long>()
        val lastPublishedPct = ConcurrentHashMap<String, Int>()
        val rideSummaryDiscoveredSlugs: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val frontModeDiscoveredSlugs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    // Replaced, never cleared, by new credentials. Each send reads it once,
    // before its client, so one still out marks only the object it began with
    // (`newCredentialsSavedAsABatterySendBuildsItsClientStillGetTheDiscovery`,
    // `aBatterySendInFlightWhenTheCredentialsChangeDoesNotMarkItsDeviceSentOnTheNewOnes`).
    @Volatile private var announced = Announced()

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
     * (`RadarLinkStreamingTest.aHungBatterySendDoesNotHoldTheRadarFrames`).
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
        val discovered = announced.frontModeDiscoveredSlugs
        sendFrontMode(ha(), discovered, deviceSlug, name, mode)
    }

    private suspend fun sendFrontMode(ha: HaClient, discovered: MutableSet<String>, s: String, name: String, mode: String?): Boolean {
        if (!ha.isConfigured()) return true
        if (discovered.add(s) && !ha.publishFrontModeDiscovery(s, name)) discovered.remove(s)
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
        // ones is not taken for one on the new. [HaHealthBus] reads it under
        // its own lock, so volatile rather than taking this one there.
        @Volatile var credentials = 0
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
     *  [LOCK_NOT_RETRIED] ends it, the last four only while the credentials
     *  stay the same ([endRetirement]), so a retirement left pending is still run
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
     *  the pause, or by a retirement new credentials run again, whose pass
     *  sends it, or was offered just after a retirement's last check, when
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
            if (!ha.publishEBikeBatteryDiscovery()) return batteryFailed(ha, credentials, "eBike battery discovery failed")
            synchronized(lockSlot) { if (lockSlot.credentials == credentials) lockSlot.batteryDiscovered = true }
        }
        val level = claimLevel() ?: return unclaimed()
        if (!ha.publishEBikeBatteryState(level)) return batteryFailed(ha, credentials, "eBike battery publish failed")
        // A newer level offered meanwhile stays (`driveBatteryOffersDuringAHungSendCollapseToTheNewest`),
        // and one that landed on the old credentials goes to the new
        // (`aDriveBatteryStateInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes`).
        synchronized(lockSlot) { if (lockSlot.level == level && lockSlot.credentials == credentials) lockSlot.level = null }
        HaHealthBus.reportOk(HaFamily.EBIKE_BATTERY) { lockSlot.credentials == credentials }
        return null
    }

    private fun batteryFailed(ha: HaClient, credentials: Int, message: String): HaFailure {
        Log.w(TAG, "HA $message")
        val cause = ha.lastFailure ?: HaFailure.UNKNOWN
        HaHealthBus.reportError(HaFamily.EBIKE_BATTERY, message, cause) { lockSlot.credentials == credentials }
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
     *  (`newCredentialsDoNotSendTheDriveBatteryLevelAgainByThemselves`). Every
     *  ride not yet delivered goes too, after its radar's event discovery has
     *  landed on the new server and a wait
     *  (`HaPublisherRideFinalTest.aRefusedTokenWaitsForNewCredentialsWhichSendTheRide`,
     *  `newCredentialsSendTheEventDiscoveryAgainBeforeAnyRide`). A device's
     *  battery, front-light mode and ride summary go with their discovery at
     *  the next reading, mode or change, not from here
     *  (`newCredentialsGetTheNextBatteryReadingAndItsDiscoveryThoughTheLevelIsTheSame`,
     *  `newCredentialsGetTheFrontModeDiscoveryWithTheNextMode`,
     *  `newCredentialsGetTheRideSummaryDiscoveryWithItsNextChange`). Saving
     *  the same credentials again does not call this
     *  (`HaCredentialsTest.savingTheSameValuesAgainTellsNoListener`). */
    fun onHaCredentialsChanged() {
        announced = Announced()
        synchronized(rideFinal) {
            rideFinal.credentials++
            rideFinal.landedAtMs.clear()
            rideFinal.answeringSinceMs = null
            rideFinal.failures = 0
            rideFinal.eventFailed = false
            rideFinal.timer?.cancel()
            rideFinal.timer = null
        }
        offerRideFinal()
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
    private inline fun reportingThrows(family: HaFamily, credentials: Int, step: () -> HaFailure?): HaFailure? = try {
        step()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Log.w(TAG, "HA eBike send threw: ${t.javaClass.simpleName}")
        HaHealthBus.reportError(family, "eBike send threw", HaFailure.UNKNOWN) { lockSlot.credentials == credentials }
        HaFailure.UNKNOWN
    }

    private suspend fun sendEBike(): Boolean {
        // Before the client, so new credentials saved as it is built count as
        // new (`newCredentialsSavedAsASendBuildsItsClientStillGetTheDiscovery`).
        val credentials = lockSlot.credentials
        val failure = reportingThrows(HaFamily.EBIKE_LOCK, credentials) { reconcileEBike(credentials) }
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
    private suspend fun reconcileEBike(credentials: Int): HaFailure? {
        val ha = client()
        if (!ha.isConfigured()) {
            synchronized(lockSlot) { if (lockSlot.retire) endRetirement(credentials) }
            return null
        }
        retire(ha, credentials)?.let { return it }
        sendLock(ha, credentials)?.let { return it }
        return reportingThrows(HaFamily.EBIKE_BATTERY, credentials) { sendLevel(ha, credentials) }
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
    private suspend fun retire(ha: HaClient, credentials: Int): HaFailure? {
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
            if (!ha.retireEBikeLock()) return retirementFailed(ha, credentials)
            if (synchronized(lockSlot) { lockSlot.level == null }) {
                synchronized(lockSlot) { lockSlot.batteryDiscovered = false }
                if (!ha.retireEBikeBattery()) return retirementFailed(ha, credentials)
                endRetirement(credentials)
            }
            HaHealthBus.reportOk(HaFamily.EBIKE_LOCK) { lockSlot.credentials == credentials }
        } else {
            HaHealthBus.forget(HaFamily.EBIKE_LOCK)
        }
        synchronized(lockSlot) {
            // As in [endRetirement]
            // (`aLockRetirementLandingOnReplacedCredentialsWithALevelWaitingStillRunsOnTheNewOnes`).
            if (lockSlot.level != null && lockSlot.credentials == credentials) {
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

    private fun retirementFailed(ha: HaClient, credentials: Int): HaFailure {
        val cause = lockFailed(ha, credentials, "eBike retirement failed")
        // Not retried, so ended as with Home Assistant not set up
        // (`aRetirementRefusedForItsTokenEndsAndTimesNoRetry`).
        if (cause in LOCK_NOT_RETRIED) endRetirement(credentials)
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
            if (!ha.publishEBikeLockDiscovery()) return lockFailed(ha, credentials, "eBike lock discovery failed")
            synchronized(lockSlot) { if (lockSlot.credentials == credentials) lockSlot.discovered = true }
        }
        if (!ha.publishEBikeLockState(wanted.locked, wanted.sinceIso)) return lockFailed(ha, credentials, "eBike lock publish failed")
        synchronized(lockSlot) {
            // Landed on the server the credentials now name.
            if (lockSlot.credentials == credentials) {
                if (lockMemory.heard == wanted) lockMemory.delivered = true
                if (lockSlot.lockRequests == requests) lockSlot.lockToSend = false
            }
        }
        HaHealthBus.reportOk(HaFamily.EBIKE_LOCK) { lockSlot.credentials == credentials }
        return null
    }

    /** Ends it only for the server its pass began with: new credentials saved
     *  meanwhile get the retirement too
     *  (`aRetirementRefusedForAReplacedTokenStillRunsOnTheNewOne`,
     *  `aRetirementLandingOnReplacedCredentialsStillRunsOnTheNewOnes`,
     *  `homeAssistantSetUpAsARetirementBuildsItsClientStillGetsTheRetirement`). */
    private fun endRetirement(credentials: Int) {
        synchronized(lockSlot) { if (lockSlot.credentials == credentials) lockMemory.retirePending = false }
    }

    private fun lockFailed(ha: HaClient, credentials: Int, message: String): HaFailure {
        Log.w(TAG, "HA $message")
        val cause = ha.lastFailure ?: HaFailure.UNKNOWN
        HaHealthBus.reportError(HaFamily.EBIKE_LOCK, message, cause) { lockSlot.credentials == credentials }
        return cause
    }

    /** What a `ride_final` pass keeps besides [rideFinalMemory]; guarded by
     *  itself, and its functions run under that lock. */
    private class RideFinalSlot {
        /** Each radar's link name by slug, as its connects gave it. */
        val names = HashMap<String, String>()

        /** The name each radar's event discovery last landed under, kept
         *  across new credentials: the last name it is sent under
         *  (`aRideWhoseRadarNoLongerHasANameGoesUnderTheNameItsDiscoveryLandedWith`). */
        val landedNames = HashMap<String, String>()

        /** When each radar's event discovery landed on these credentials. */
        val landedAtMs = HashMap<String, Long>()

        /** Since when every ride-final and ride-summary publish has landed;
         *  null after one failed, or with none landed yet. */
        var answeringSinceMs: Long? = null
        var lastAnswerMs = 0L

        /** Whether the last pass to build a client found Home Assistant set
         *  up; null before one has. */
        var configured: Boolean? = null

        // Moved on by new credentials, and volatile, as the eBike's is.
        @Volatile var credentials = 0
        var failures = 0

        /** A ride's own publish failed and none has landed since, so a retry's
         *  discovery landing does not clear the failure
         *  (`aFailedEventStaysReportedUntilTheRideLands`). New credentials do
         *  (`newCredentialsClearAFailedEventOnceTheirDiscoveryLands`). */
        var eventFailed = false

        /** Radars whose rides the last pass held for want of a name. */
        var unnamed = 0

        /** The next pass: a retry, or the end of a wait. */
        var timer: Job? = null

        /** [answeringSinceMs], or null once nothing has answered for
         *  [RIDE_FINAL_QUIET_MS]: Home Assistant may have restarted unseen
         *  (`aQuietGapLongerThanTheWaitRestartsIt`). */
        fun liveSince(now: Long): Long? = answeringSinceMs?.takeIf { now - lastAnswerMs <= RIDE_FINAL_QUIET_MS }

        fun answered(ok: Boolean, now: Long) {
            if (!ok) {
                answeringSinceMs = null
                return
            }
            if (liveSince(now) == null) answeringSinceMs = now
            lastAnswerMs = now
        }

        /** When [s]'s rides may go, or null while its discovery has to go
         *  first: it has not landed on these credentials, or the answers
         *  stopped. */
        fun readyAt(s: String, now: Long): Long? {
            val landed = landedAtMs[s] ?: return null
            val since = liveSince(now) ?: return null
            return maxOf(landed, since) + RIDE_FINAL_SETTLE_MS
        }
    }

    private val rideFinal = RideFinalSlot()

    private sealed interface RideFinalPass {
        object Done : RideFinalPass

        class WaitUntil(val atMs: Long) : RideFinalPass

        class Failed(val cause: HaFailure) : RideFinalPass
    }

    /**
     * Sends Home Assistant each ride in the history it has not got, oldest
     * first, and returns at once. Called at the start and after each history
     * write; the queued closure is the pass, never one ride, so offers made
     * while a send hangs lose nothing
     * (`HaPublisherRideFinalTest.twoRidesWrittenWhileASendHangsBothGoOutInOrder`).
     */
    fun offerRideFinal() = enqueue(RIDE_FINAL_KEY, null) { sendRideFinals() }

    /** A radar connected under [name]: its event discovery goes now, so the
     *  entity is subscribed before a ride ends
     *  (`aRadarConnectSendsItsEventDiscoveryOnceWithNothingToSend`). */
    fun offerRideFinalDiscovery(name: String) {
        synchronized(rideFinal) { rideFinal.names[slug(name)] = name }
        offerRideFinal()
    }

    /** A 2xx shows Home Assistant took the publish, not that an event entity
     *  heard it: at its own start it answers before its retained configs have
     *  subscribed their entities. So an event waits for [RIDE_FINAL_SETTLE_MS]
     *  of answers (`aRideSummaryFailureRestartsTheWait`). */
    private fun noteAnswer(ok: Boolean) {
        val now = monoClock()
        synchronized(rideFinal) { rideFinal.answered(ok, now) }
    }

    private suspend fun sendRideFinals(): Boolean {
        val credentials = rideFinal.credentials
        val pass = try {
            passRideFinals(credentials)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "HA ride-final pass threw: ${t.javaClass.simpleName}")
            HaHealthBus.reportError(HaFamily.RIDE_FINAL, "ride-final pass threw", HaFailure.UNKNOWN) { rideFinal.credentials == credentials }
            RideFinalPass.Failed(HaFailure.UNKNOWN)
        }
        synchronized(rideFinal) {
            rideFinal.timer?.cancel()
            rideFinal.timer = null
            val waitMs = when (pass) {
                RideFinalPass.Done -> null
                is RideFinalPass.WaitUntil -> pass.atMs - monoClock()
                is RideFinalPass.Failed -> if (pass.cause in LOCK_NOT_RETRIED) {
                    null
                } else {
                    LOCK_RETRY_MS[minOf(rideFinal.failures, LOCK_RETRY_MS.lastIndex)]
                }
            }
            // A wait keeps the count, since each retry lands a discovery and then
            // waits (`anEventThatKeepsFailingBacksOffToFiveMinutes`); a delivery
            // resets it in the pass (`aDeliveryStartsTheBackoffAgainForTheRideAfterIt`).
            when (pass) {
                is RideFinalPass.Failed -> rideFinal.failures++
                RideFinalPass.Done -> rideFinal.failures = 0
                is RideFinalPass.WaitUntil -> Unit
            }
            if (waitMs != null) {
                rideFinal.timer = scope.launch {
                    delay(waitMs)
                    offerRideFinal()
                }
            }
        }
        return pass !is RideFinalPass.Failed
    }

    /**
     * One pass over the history. With Home Assistant not set up it sends
     * nothing and moves the baseline to the newest ride, so setting it up
     * later sends no earlier ride; the first pass ever, and the first after
     * Home Assistant is set up, set it the same way
     * (`nothingIsSentWithHomeAssistantNotSetUpAndNoRideFromThenAfterItIs`,
     * `theFirstRunSendsNoRideTheHistoryAlreadyHeld`,
     * `aRideWrittenAsHomeAssistantIsSetUpIsNotSent`). Then the newest
     * [RIDE_FINAL_MAX] rides after the baseline not delivered go, oldest
     * first, each once its radar's event discovery has landed and Home
     * Assistant has answered for [RIDE_FINAL_SETTLE_MS]. A radar whose rides
     * cannot go yet holds back only its own
     * (`aRadarWithNoNameDoesNotHoldBackAnotherRadarsRide`).
     */
    private suspend fun passRideFinals(credentials: Int): RideFinalPass {
        val rows = rideHistory().sortedByDescending { it.startedAtMs }
        val newest = rows.firstOrNull()?.startedAtMs
        if (newest == null) {
            // Holds back no ride, and a ride written with Home Assistant not
            // set up moves it on below.
            if (rideFinalMemory.baseline == null) rideFinalMemory.baseline = Long.MIN_VALUE
            // Nothing to send, so no client is built
            // (`HaPublisherTest.newCredentialsWithNothingHeardSendNothing`).
            if (synchronized(rideFinal) { rideFinal.names.isEmpty() }) return RideFinalPass.Done
        }
        val ha = client()
        val configured = ha.isConfigured()
        val wasConfigured = synchronized(rideFinal) { rideFinal.configured.also { rideFinal.configured = configured } }
        // Unknown counts as set up, or a start would drop the rides still to send.
        if (newest != null && (!configured || wasConfigured == false)) {
            val stored = rideFinalMemory.baseline
            // Not written again unchanged (`theBaselineIsWrittenOnlyWhenItMoves`).
            if (stored == null || stored < newest) rideFinalMemory.baseline = newest
        }
        if (!configured) return RideFinalPass.Done
        val baseline = rideFinalMemory.baseline ?: (newest ?: Long.MIN_VALUE).also { rideFinalMemory.baseline = it }
        val window = rows.filter { it.radarSlug != null && it.startedAtMs > baseline }.take(RIDE_FINAL_MAX)
        val delivered = rideFinalMemory.delivered
        val due = window.filter { it.startedAtMs !in delivered }.asReversed()
        val dueSlugs = due.mapNotNullTo(HashSet()) { it.radarSlug }
        // A connected radar's entity, before its first ride ends. A failure
        // here times no retry and is not reported, since nothing retries it
        // before its next connect or ride, or the next start
        // (`aConnectedRadarsFailedDiscoveryWithNothingDueTimesNoRetry`).
        val connected = synchronized(rideFinal) { rideFinal.names.keys.filter { it !in dueSlugs && it !in rideFinal.landedAtMs } }
        for (s in connected) discover(ha, s, credentials, reportsFailure = false)
        // Of the whole history, not the window: a ride pushed out of the window
        // can come back into it (`aDeliveredRideIsNotSentAgainWhenANewerOneLeavesTheHistory`).
        val starts = rows.mapTo(HashSet()) { it.startedAtMs }
        val held = HashSet<String>()
        var unnamed = 0
        var wakeAtMs: Long? = null
        for (row in due) {
            val s = row.radarSlug ?: continue
            if (s in held) continue
            val readyAt = synchronized(rideFinal) { rideFinal.readyAt(s, monoClock()) }
                ?: when (val sent = discover(ha, s, credentials, reportsFailure = true)) {
                    is RideFinalPass.WaitUntil -> sent.atMs
                    is RideFinalPass.Failed -> return sent
                    RideFinalPass.Done -> null
                    // No name yet: its connect sends it
                    // (`aRideWhoseRadarHasNoNameYetWaitsForItsConnect`).
                    null -> null.also { unnamed++ }
                }
            if (readyAt == null || monoClock() < readyAt) {
                held += s
                if (readyAt != null) wakeAtMs = minOf(wakeAtMs ?: readyAt, readyAt)
                continue
            }
            val ok = ha.publishRideFinal(s, row)
            noteAnswer(ok)
            synchronized(rideFinal) { if (rideFinal.credentials == credentials) rideFinal.eventFailed = !ok }
            if (!ok) return rideFinalFailed(ha, credentials, "ride-final publish failed")
            HaHealthBus.reportOk(HaFamily.RIDE_FINAL) { rideFinal.credentials == credentials }
            // Landed on the old server: the new credentials' pass sends it.
            if (synchronized(rideFinal) { rideFinal.credentials != credentials }) return RideFinalPass.Done
            synchronized(rideFinal) { rideFinal.failures = 0 }
            rideFinalMemory.delivered = rideFinalMemory.delivered.intersect(starts) + row.startedAtMs
        }
        val moreUnnamed = synchronized(rideFinal) { (unnamed > rideFinal.unnamed).also { rideFinal.unnamed = unnamed } }
        if (moreUnnamed) Log.i(TAG, "HA ride-final: rides of $unnamed radar(s) wait for the radar's name")
        return wakeAtMs?.let { RideFinalPass.WaitUntil(it) } ?: RideFinalPass.Done
    }

    /**
     * Sends [s]'s event discovery under the name its link gave, the
     * known-device cache holds or it last landed under, never a made-up one,
     * which would rename its device. Null with no such name;
     * [RideFinalPass.Done] when it landed on credentials since replaced, whose
     * own pass sends it
     * (`aDiscoveryLandingOnReplacedCredentialsIsNotLoggedAsARadarWithNoName`);
     * otherwise [RideFinalPass.Failed] (reported to [HaHealthBus] only when
     * [reportsFailure]), or, when its rides may go, read with the answer so no
     * failure elsewhere falls between them
     * (`aRideSummaryFailureAsThePassReadsTheClockStillLeavesTheRideATimer`).
     */
    private suspend fun discover(ha: HaClient, s: String, credentials: Int, reportsFailure: Boolean): RideFinalPass? {
        val name = synchronized(rideFinal) { rideFinal.names[s] }
            ?: loadKnownDevices().firstOrNull { slug(it.first) == s }?.first
            ?: synchronized(rideFinal) { rideFinal.landedNames[s] }
            ?: return null
        val ok = ha.publishRideFinalDiscovery(s, name)
        val now = monoClock()
        val (readyAt, eventFailed) = synchronized(rideFinal) {
            rideFinal.answered(ok, now)
            if (ok) rideFinal.landedNames[s] = name
            if (ok && rideFinal.credentials == credentials) rideFinal.landedAtMs.putIfAbsent(s, now)
            rideFinal.readyAt(s, now) to rideFinal.eventFailed
        }
        if (!ok) return rideFinalFailed(ha, credentials, "ride-final discovery failed", reportsFailure)
        if (!eventFailed) HaHealthBus.reportOk(HaFamily.RIDE_FINAL) { rideFinal.credentials == credentials }
        return readyAt?.let { RideFinalPass.WaitUntil(it) } ?: RideFinalPass.Done
    }

    private fun rideFinalFailed(ha: HaClient, credentials: Int, message: String, reports: Boolean = true): RideFinalPass {
        Log.w(TAG, "HA $message")
        val cause = ha.lastFailure ?: HaFailure.UNKNOWN
        if (reports) HaHealthBus.reportError(HaFamily.RIDE_FINAL, message, cause) { rideFinal.credentials == credentials }
        return RideFinalPass.Failed(cause)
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
        val sent = announced
        val now = wallClock()
        val lastMs = sent.lastHaPublishMs[s] ?: 0L
        val due = pct != sent.lastPublishedPct[s] || (now - lastMs) >= BATTERY_HA_HEARTBEAT_MS
        if (!due) return true
        val ok = publishBatteryToHa(name, pct, sent)
        if (ok) {
            sent.lastHaPublishMs[s] = now
            sent.lastPublishedPct[s] = pct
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
            val sent = announced
            val ha = client()
            if (!ha.isConfigured()) return@launch
            val ok = ha.publishRideEdge(edgeName, timestampIso)
            if (ok) {
                HaHealthBus.reportOk(HaFamily.RIDE_EDGE) { sent === announced }
            } else {
                HaHealthBus.reportError(
                    HaFamily.RIDE_EDGE,
                    "ride-edge publish failed",
                    ha.lastFailure ?: HaFailure.UNKNOWN,
                ) { sent === announced }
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
    private suspend fun publishBatteryToHa(name: String, pct: Int, sent: Announced): Boolean {
        val ha = client()
        if (!ha.isConfigured()) return true

        val s = slug(name)
        var newlyDiscovered = false
        if (sent.discoveredSlugs.add(s)) {
            val ok = ha.publishBatteryDiscovery(s, name)
            if (!ok) {
                sent.discoveredSlugs.remove(s)
                Log.w(TAG, "HA discovery failed for ${HaClient.NS}_${s}_battery")
                // Reported, not just logged: a token broken from the first
                // publish makes discovery fail on every attempt, and a family
                // that never reports reads in the bundle as "no result
                // recorded" - which is the wording for a quiet stream,
                // not a failing one.
                HaHealthBus.reportError(
                    HaFamily.BATTERY,
                    "battery discovery failed",
                    ha.lastFailure ?: HaFailure.UNKNOWN,
                ) { sent === announced }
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
            HaHealthBus.reportOk(HaFamily.BATTERY) { sent === announced }
        } else {
            HaHealthBus.reportError(
                HaFamily.BATTERY,
                "battery publish failed",
                ha.lastFailure ?: HaFailure.UNKNOWN,
            ) { sent === announced }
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
     * Discovery is published once per slug per service lifetime, and again
     * after new credentials. A discovery failure is rolled back so
     * the next call retries. The state sent with a discovery is not marked
     * published, so the next call sends it again: Home Assistant subscribes
     * to a new config's topic after a short wait, and the state is not
     * retained (`theStateSentWithItsDiscoveryIsSentAgainOnTheNextCall`).
     */
    suspend fun publishRideSummaryIfChanged() {
        val sent = announced
        val discovered = sent.rideSummaryDiscoveredSlugs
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

        val discovering = discovered.add(slug)
        if (discovering) {
            val ok = ha.publishRideSummaryDiscovery(slug, deviceName)
            noteAnswer(ok)
            if (!ok) {
                discovered.remove(slug)
                Log.w(TAG, "ride-summary discovery publish failed; will retry")
                HaHealthBus.reportError(
                    HaFamily.RIDE_SUMMARY,
                    "ride-summary discovery failed",
                    ha.lastFailure ?: HaFailure.UNKNOWN,
                ) { sent === announced }
                return
            }
            Log.i(TAG, "ride-summary discovery published for $slug")
        }

        val ok = ha.publishRideSummaryState(slug, stats.snapshot())
        // The publish that runs every minute of a ride, so the one that sees
        // Home Assistant restart under it.
        noteAnswer(ok)
        if (ok) {
            if (!discovering) stats.markPublished()
            HaHealthBus.reportOk(HaFamily.RIDE_SUMMARY) { sent === announced }
        } else {
            Log.w(TAG, "ride-summary state publish failed")
            HaHealthBus.reportError(
                HaFamily.RIDE_SUMMARY,
                "ride-summary publish failed",
                ha.lastFailure ?: HaFailure.UNKNOWN,
            ) { sent === announced }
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
        private const val RIDE_FINAL_KEY = "ride_final"

        /** The most rides one pass sends, the newest, so new credentials after
         *  a long refusal do not flood Home Assistant with a season. */
        private const val RIDE_FINAL_MAX = 20

        /** How long Home Assistant must have answered before a ride goes.
         *  Sized from its own subscribe cooldowns (0.5 s and 5 s) with room for
         *  a large install's retained configs, not measured. */
        private const val RIDE_FINAL_SETTLE_MS = 60_000L

        /** How long Home Assistant may go unasked before its answers count as
         *  stopped: [RIDE_FINAL_SETTLE_MS], plus a few seconds so that wait's
         *  own timer waking late does not count (`aWaitThatEndsLateStillSendsTheRide`).
         *  The margin is not measured. */
        private const val RIDE_FINAL_QUIET_MS = RIDE_FINAL_SETTLE_MS + 5_000L

        /** The wait before each retry of a failed eBike send, lock, drive
         *  battery or retirement, and of a failed ride-final pass; the last
         *  repeats. */
        private val LOCK_RETRY_MS = longArrayOf(5_000L, 15_000L, 60_000L, 5 * 60_000L)

        /** Failures only new credentials can fix, so no retry is timed: a
         *  lock state goes again with those, the next offer or the next start
         *  (`HaPublisherTest.aRefusedTokenIsNotRetried` and the two beside
         *  it), a pending level, kept in memory only, with those or the next
         *  offer, and a retirement ends; a ride waits for those, the next
         *  ride, its radar's connect or the next start. A missing MQTT integration is
         *  retried, since Home Assistant answers before its MQTT has set up
         *  (`aMissingMqttIntegrationIsRetried`). */
        private val LOCK_NOT_RETRIED = setOf(HaFailure.AUTH, HaFailure.URL_INVALID, HaFailure.INSECURE_REFUSED)
    }
}

/** What the `ride_final` send keeps across restarts, in memory unless a
 *  subclass stores it: the start times delivered among the rides still in
 *  the history, and the start at or before which no ride is sent. */
open class RideFinalMemory {
    open var delivered: Set<Long> = emptySet()
    open var baseline: Long? = null
}

/** [RideFinalMemory] kept across restarts (`StoredRideFinalMemoryTest`), in
 *  the file left out of backups and the phone-to-phone transfer
 *  ([es.jjrh.bikeradar.data.Prefs.LEARNED_FILE],
 *  `RadarLeftOnCalibrationPrefsTest.theBackupRulesLeaveItOutOfBoth`), beside
 *  the ride history it refers to, which is left out too. Written with
 *  commit(), not apply(), so a delivered ride is written before the next is
 *  sent. Its result is not read: a write that fails sends the ride again
 *  after a restart, which a consumer can drop by `ride_started_at`. */
internal class StoredRideFinalMemory(private val learned: SharedPreferences) : RideFinalMemory() {
    override var delivered: Set<Long>
        get() = learned.getStringSet(KEY_DELIVERED, null).orEmpty().mapNotNullTo(HashSet()) { it.toLongOrNull() }

        @SuppressLint("ApplySharedPref")
        set(v) {
            learned.edit().putStringSet(KEY_DELIVERED, v.mapTo(HashSet()) { it.toString() }).commit()
        }

    override var baseline: Long?
        get() = if (learned.contains(KEY_BASELINE)) learned.getLong(KEY_BASELINE, 0L) else null

        @SuppressLint("ApplySharedPref")
        set(v) {
            val e = learned.edit()
            if (v == null) e.remove(KEY_BASELINE) else e.putLong(KEY_BASELINE, v)
            e.commit()
        }

    private companion object {
        const val KEY_DELIVERED = "ride_final_delivered"
        const val KEY_BASELINE = "ride_final_baseline"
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
