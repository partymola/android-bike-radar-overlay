// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioManager
import java.util.concurrent.Executor

/**
 * Invokes the real [RadarLinkCoordinator] - the safety-critical walk-away /
 * radar-drop state machine - with a controllable clock and spy effects, and
 * asserts on the resulting [RadarLinkState] and the effects fired. This
 * replaces the old hand-copied "mirror" in [RadarLinkStateTest], which
 * re-implemented the transition arithmetic in the test and so could never catch
 * a regression in the production code.
 *
 * Pins the things that have no pure decider behind them: the connect/disconnect
 * arithmetic (off-instant stamped on the FIRST disconnect, session-time
 * integration, the any->IDLE cluster clear), the arm/disarm gating, the
 * exactly-once IDLE effects, and the `setReconnectBanner`-before-`isPaused`
 * ordering in the radar-drop evaluation.
 */
@RunWith(RobolectricTestRunner::class)
class RadarLinkCoordinatorTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    private var now = 1_000_000L
    private var ebike: LiveDataSnapshot? = null
    private var ebikeAtMs = 0L
    private var dashcamSlug: String? = null

    // When the dashcam last answered a battery read; null, never.
    private var answeredMs: Long? = null
    private var hasEBike = false
    private var sawTrack = true // default: a real ride where the radar saw traffic

    // Last riding-activity instant. Default null: no fresh radar-activity, so the
    // radar-activity confirmation path is OFF unless a test sets it. This keeps
    // the eBike-only tests below asserting their original behaviour.
    private var lastRidingMs: Long? = null

    // Last track sighting from a radar with no speed channel. Default null so the
    // track-presence fallback is OFF unless a test sets it, leaving every
    // pre-existing assertion above measuring what it always did.
    private var lastTrackMs: Long? = null
    private var trackClearCount = 0

    // eBike speed-based riding confirmation (RidingSpeedGate). Default true so the
    // pre-existing eBike tests keep asserting their original behaviour; the garage
    // tests below set it false, which is what a powered-on but unridden bike gives.
    private var ebikeRiding = true

    // When the current riding confirmation began. Default 0: riding since before
    // any radar event, so every pre-existing test's radar counts as up this ride.
    private var ridingSinceMs = 0L

    // Whether a radar is paired for this bike. Default true: a rider who has one.
    private var radarPaired = true

    private val live = RadarLinkVisualDecider.LinkVisual.LIVE
    private val plain = RadarLinkVisualDecider.LinkVisual.RECONNECTING_PLAIN
    private val unlocked = RadarLinkVisualDecider.LinkVisual.RECONNECTING_UNLOCKED
    private val noRadar = RadarLinkVisualDecider.LinkVisual.NO_RADAR

    private var postWalkAwayCount = 0
    private var cancelWalkAwayCount = 0
    private var alarmStartCount = 0
    private var alarmStopCount = 0

    // Starts and stops in order, and a hook run as the alert is posted, so a
    // test can land a reconnect between the FIRE decision and the tone.
    private val alarmEvents = mutableListOf<String>()
    private var onWalkAwayPosted: () -> Unit = {}
    private var snoozeCancelCount = 0
    private var dashcamBackoffClearCount = 0
    private var forgotToLockPostCount = 0
    private var forgotToLockCancelCount = 0

    // The forgot-to-lock reminder's timer: every length it was set for, and
    // the block it holds now.
    private val lockTimerSets = mutableListOf<Long>()
    private var lockTimer: (() -> Unit)? = null
    private var wakeTickCount = 0
    private var wakeLockAcquireCount = 0
    private var wakeLockReleaseCount = 0

    // Null for most tests (the clog line is the assertion surface); the
    // coordinator->beeper edge test swaps in a real AlertBeeper so a
    // regression that logs the cue but drops the play call is caught.
    private var beeper: AlertBeeper? = null
    private val bannerStates = mutableListOf<RadarLinkVisualDecider.LinkVisual>()
    private val clogLines = mutableListOf<String>()
    private val journalLines = mutableListOf<String>()

    private lateinit var coordinator: RadarLinkCoordinator

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        BatteryStateBus.clearForTest()
        prefs = Prefs(app)
        coordinator = RadarLinkCoordinator(
            clock = { now },
            prefs = prefs,
            postWalkAwayNotification = {
                postWalkAwayCount++
                onWalkAwayPosted()
            },
            cancelWalkAwayNotification = { cancelWalkAwayCount++ },
            startWalkAwayAlarm = {
                alarmStartCount++
                alarmEvents += "start"
            },
            stopWalkAwayAlarm = {
                alarmStopCount++
                alarmEvents += "stop"
            },
            alertBeeper = { beeper },
            clog = { clogLines += it },
            journal = { journalLines += it },
            setReconnectBanner = { bannerStates += it },
            resolveDashcamSlug = { dashcamSlug },
            dashcamAnsweredAtMs = { answeredMs },
            eBikeSnapshot = { ebike },
            eBikeSnapshotAtMs = { ebikeAtMs },
            eBikeRidingSinceMs = { if (ebikeRiding) ridingSinceMs else null },
            hasLinkableRadar = { radarPaired },
            hasEBikeSignal = { hasEBike },
            everSawTrack = { sawTrack },
            postForgotToLock = { forgotToLockPostCount++ },
            cancelForgotToLock = { forgotToLockCancelCount++ },
            setForgotToLockTimer = { delayMs, block ->
                lockTimerSets += delayMs
                lockTimer = block
            },
            cancelForgotToLockTimer = { lockTimer = null },
            cancelWalkAwaySnooze = { snoozeCancelCount++ },
            clearDashcamBackoff = { dashcamBackoffClearCount++ },
            lastRidingActivityMs = { lastRidingMs },
            lastTrackActivityMs = { lastTrackMs },
            clearTrackActivity = {
                lastTrackMs = null
                trackClearCount++
            },
            // Mirrors EBikeSnapshotCoordinator.forgetSilentLock, whose own
            // tests pin the 3 s freshness boundary.
            forgetEBikeLock = {
                if (ebike?.systemLocked == true && now - ebikeAtMs > 3_000L) ebike = ebike?.copy(systemLocked = null)
            },
            wakeTick = { wakeTickCount++ },
            acquireRideWakeLock = { wakeLockAcquireCount++ },
            releaseRideWakeLock = { wakeLockReleaseCount++ },
        )
    }

    @After
    fun tearDown() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        BatteryStateBus.clearForTest()
    }

    private fun snap() = coordinator.snapshot()
    private fun clogged(token: String) = clogLines.count { it.contains(token) }

    /** The sequence production makes: the link opens at discovery, then the
     *  first frame marks the radar up. */
    private fun connectAt(t: Long) {
        now = t
        coordinator.markLinkOpen(RADAR)
        coordinator.markConnected()
    }

    private fun disconnectAt(t: Long) {
        now = t
        coordinator.markDisconnected()
    }

    // ── connect / disconnect arithmetic ──────────────────────────────────────

    @Test
    fun firstConnectSetsGattActiveAndStartAnchor() {
        // Without the link-open call before it, which production always makes.
        now = 1_000L
        coordinator.markConnected()
        val s = snap()
        assertTrue(s.radarGattActive)
        assertEquals(1_000L, s.radarConnectStartMs)
        assertNull(s.radarOffSinceMs)
        // No prior off-episode: no IDLE-transition effects, just the
        // unconditional dashcam-backoff clear + banner hide.
        assertEquals(1, dashcamBackoffClearCount)
        assertEquals(live, bannerStates.last())
        assertEquals(0, snoozeCancelCount)
        assertEquals(0, cancelWalkAwayCount)
        assertEquals(0, clogged("state=IDLE"))
    }

    @Test
    fun connectThenDisconnectIntegratesSessionTime() {
        connectAt(1_000L)
        disconnectAt(4_000L)
        val s = snap()
        assertFalse(s.radarGattActive)
        assertNull(s.radarConnectStartMs)
        assertEquals(3_000L, s.sessionRadarConnectedMs)
        assertEquals(4_000L, s.radarOffSinceMs)
    }

    @Test
    fun firstDisconnectArmsWhenNoEBike() {
        ebike = null
        connectAt(1_000L)
        disconnectAt(4_000L)
        assertTrue(snap().walkAwayArmed)
        assertEquals(1, clogged("state=ARMED"))
        assertEquals(0, clogged("state=BLANK"))
    }

    @Test
    fun firstDisconnectDoesNotArmWhenFreshlyUnlocked() {
        // eBike reports system_locked=false and the reading is fresh (age 4 s <
        // 30 s) at the disconnect instant: rider is on the bike, a radar BLE
        // blip must not arm.
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000_000L)
        ebikeAtMs = 1_004_000L // fresh stamp before the disconnect is read
        disconnectAt(1_004_000L)
        assertFalse(snap().walkAwayArmed)
        assertEquals(1, clogged("state=BLANK"))
        assertEquals(0, clogged("state=ARMED"))
    }

    @Test
    fun staleUnlockedSnapshotStillArms() {
        // system_locked=false but the snapshot is older than the 30 s trust
        // window at the disconnect instant: the eBike link itself dropped, so
        // "unlocked" can't be believed - arm.
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000_000L)
        ebikeAtMs = 1_004_000L - 40_000L // 40 s stale at the disconnect
        disconnectAt(1_004_000L)
        assertTrue(snap().walkAwayArmed)
        assertEquals(1, clogged("state=ARMED"))
    }

    @Test
    fun lockedEBikeArms() {
        ebike = LiveDataSnapshot(systemLocked = true) // locked -> always arms
        ebikeAtMs = 1_000_000L // still being sent as the radar comes up, so kept
        connectAt(1_000_000L)
        ebikeAtMs = 1_004_000L
        disconnectAt(1_004_000L)
        assertTrue(snap().walkAwayArmed)
        assertEquals(1, clogged("state=ARMED transition_reason=radar-disconnected ebike_locked=true"))
    }

    @Test
    fun midEpisodeStutterKeepsOffInstantAndDoesNotReLog() {
        ebike = null
        connectAt(1_000L)
        disconnectAt(4_000L) // off-instant 4000, armed, one ARMED log
        disconnectAt(9_000L) // stutter: prev.radarOffSinceMs != null
        val s = snap()
        assertEquals("off-instant must not slide forward", 4_000L, s.radarOffSinceMs)
        assertEquals("no second transition log on a stutter", 1, clogged("state=ARMED"))
        assertEquals("no session time added with no connect anchor", 3_000L, s.sessionRadarConnectedMs)
    }

    @Test
    fun reconnectClearsWalkAwayClusterAndFiresIdleEffectsOnce() {
        ebike = null
        connectAt(1_000L)
        disconnectAt(4_000L) // armed
        coordinator.markWalkAwayDismissed(snoozed = false) // dismissed
        assertTrue(snap().walkAwayArmed)
        assertTrue(snap().walkAwayDismissed)

        connectAt(9_000L)
        val s = snap()
        assertNull(s.radarOffSinceMs)
        assertFalse(s.walkAwayArmed)
        assertFalse(s.walkAwayDismissed)
        assertNull(s.lastWalkAwayFireMs)
        assertEquals(9_000L, s.radarConnectStartMs)
        assertTrue(s.radarGattActive)
        // IDLE effects fire exactly once for the observed off->on transition.
        assertEquals(1, snoozeCancelCount)
        assertEquals(1, cancelWalkAwayCount)
        assertEquals(1, clogged("state=IDLE"))
        assertEquals(1, clogged("prev_state=ARMED"))
        assertEquals(live, bannerStates.last())
    }

    @Test
    fun connectWithNoPriorOffDoesNotFireIdleEffects() {
        connectAt(1_000L)
        connectAt(2_000L) // still no off-episode between the two
        assertEquals(0, snoozeCancelCount)
        assertEquals(0, cancelWalkAwayCount)
        assertEquals(0, alarmStopCount)
        assertEquals(0, clogged("state=IDLE"))
        assertEquals(2_000L, snap().radarConnectStartMs)
        // dashcam-backoff clear + banner hide are unconditional, so they fire
        // on every connect.
        assertEquals(2, dashcamBackoffClearCount)
    }

    // ── tickWalkAwayState dashcam-stale BLANK disarm ──────────────────────────

    @Test
    fun tickDisarmsArmedOnceDashcamStale() {
        ebike = null
        dashcamSlug = "cam" // never heard -> anchor = offAt
        connectAt(1_000L)
        disconnectAt(4_000L) // armed, off-instant 4000
        // anchor = 4000; disarm once now - 4000 > 20 s
        coordinator.tickWalkAwayState(nowMs = 4_000L + 20_001L, elapsedMs = 2_000L)
        assertFalse(snap().walkAwayArmed)
        assertEquals(1, clogged("dashcam-stale"))
    }

    @Test
    fun tickDoesNotDisarmAtTheStaleBoundary() {
        ebike = null
        dashcamSlug = "cam"
        connectAt(1_000L)
        disconnectAt(4_000L)
        // exactly at the window (strictly-greater-than), still armed
        coordinator.tickWalkAwayState(nowMs = 4_000L + 20_000L, elapsedMs = 2_000L)
        assertTrue(snap().walkAwayArmed)
        assertEquals(0, clogged("dashcam-stale"))
    }

    @Test
    fun aCameraHeardAfterTheDropMovesTheStaleWindow() {
        ebike = null
        dashcamSlug = "cam"
        connectAt(1_000L)
        disconnectAt(4_000L)
        answeredMs = 10_000L
        coordinator.tickWalkAwayState(nowMs = 30_000L, elapsedMs = 2_000L)
        assertTrue(snap().walkAwayArmed)
        coordinator.tickWalkAwayState(nowMs = 30_001L, elapsedMs = 2_000L)
        assertFalse(snap().walkAwayArmed)
    }

    @Test
    fun tickIsNoOpWhenNotArmed() {
        connectAt(1_000L) // connected, never armed
        coordinator.tickWalkAwayState(nowMs = 10_000_000L, elapsedMs = 2_000L)
        assertFalse(snap().walkAwayArmed)
        assertEquals(0, clogged("dashcam-stale"))
    }

    // ── evaluateWalkAway FIRE / auto-dismiss wiring ───────────────────────────

    /** Drive the coordinator to an ARMED, threshold-exceeded, fresh-dashcam
     *  state from which the decider returns FIRE. Returns the off-instant. */
    private fun armForFire(onTheRide: () -> Unit = {}): Long {
        prefs.walkAwayAlarmEnabled = true
        prefs.dashcamWarnWhenOff = true
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.dashcamMac = "CC:CC:CC:CC:CC:01"
        dashcamSlug = "cam"
        ebike = null
        // 61 s connected clears the 60 s cold-start grace, then disconnect arms.
        connectAt(1_000_000L)
        onTheRide()
        disconnectAt(1_061_000L)
        return 1_061_000L
    }

    @Test
    fun evaluateWalkAwayFireWiring() {
        val off = armForFire()
        val fireAt = off + 31_000L // off 31 s > 30 s threshold
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(1, postWalkAwayCount)
        assertEquals(1, alarmStartCount)
        assertEquals(fireAt, snap().lastWalkAwayFireMs)
    }

    @Test
    fun evaluateWalkAwayAutoDismissWiring() {
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt) // FIRE, lastFire set
        assertEquals(fireAt, snap().lastWalkAwayFireMs)

        // Dashcam now goes unheard (>20 s since it last answered) -> AUTO_DISMISS_NOT_HEARD.
        val dismissAt = fireAt + 25_000L
        coordinator.evaluateWalkAway(dismissAt)
        assertEquals(1, cancelWalkAwayCount)
        assertEquals(1, alarmStopCount)
        assertNull(snap().lastWalkAwayFireMs)
        assertEquals("walk-away alarm stopped: dashcam no longer heard", journalLines.last())
    }

    @Test
    fun aCameraWhoseNameCannotBeResolvedDoesNotStopTheAlarm() {
        // Still the rider's camera, still heard: no setting changed.
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt)
        dashcamSlug = null
        coordinator.evaluateWalkAway(fireAt + 2_000L)
        assertEquals(1, postWalkAwayCount)
        assertEquals(0, alarmStopCount)
        assertEquals(0, cancelWalkAwayCount)
    }

    @Test
    fun theRadarComingBackStopsTheToneWithTheAlert() {
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(1, alarmStartCount)
        assertEquals(0, alarmStopCount)
        // The first frame, not the link opening: a failing attempt opens the
        // link too, and must not silence the alarm.
        now = fireAt + 5_000L
        coordinator.markLinkOpen(RADAR)
        assertEquals(0, alarmStopCount)
        coordinator.markConnected()
        assertEquals(1, cancelWalkAwayCount)
        assertEquals(1, alarmStopCount)
    }

    @Test
    fun aReconnectBetweenTheFireDecisionAndTheToneStillLeavesItStopped() {
        // The tick decides FIRE on a snapshot with the radar off; the radar's
        // first frame then lands before the tick posts and starts. Its cancel
        // and stop run first, so the tick must undo what it started.
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        onWalkAwayPosted = {
            now = fireAt + 1L
            coordinator.markLinkOpen(RADAR)
            coordinator.markConnected()
        }
        coordinator.evaluateWalkAway(fireAt)
        assertEquals("the tick still started it", 1, alarmStartCount)
        assertEquals("the last word is a stop", "stop", alarmEvents.last())
        assertEquals(2, cancelWalkAwayCount)
        assertNull("no fire time left for the next episode's rate limit", snap().lastWalkAwayFireMs)
    }

    @Test
    fun aSecondDropBetweenTheFireDecisionAndTheToneStillLeavesItStopped() {
        // The radar returns and drops again in the window: a new episode,
        // which has not reached its own threshold.
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        onWalkAwayPosted = {
            now = fireAt + 1L
            coordinator.markLinkOpen(RADAR)
            coordinator.markConnected()
            disconnectAt(fireAt + 2L)
        }
        coordinator.evaluateWalkAway(fireAt)
        assertEquals("stop", alarmEvents.last())
        assertNull(snap().lastWalkAwayFireMs)
        assertEquals(fireAt + 2L, snap().radarOffSinceMs)
    }

    @Test
    fun aDismissBetweenTheFireDecisionAndTheToneStillLeavesItStopped() {
        // The rider taps Dismiss (or Snooze) as a re-fire is decided; the
        // service stops the tone, then the tick would start it again.
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        onWalkAwayPosted = { coordinator.markWalkAwayDismissed(snoozed = false) }
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(1, alarmStartCount)
        assertEquals("stop", alarmEvents.last())
        assertEquals(1, cancelWalkAwayCount)
    }

    @Test
    fun aDismissWithTheRadarOnLeavesTheNextDropsAlarmToSound() {
        // An alert left up by a killed process, swiped away on the ride.
        armForFire(onTheRide = { coordinator.markWalkAwayDismissed(snoozed = false) })
        assertFalse(snap().walkAwayDismissed)
        answeredMs = 1_091_000L
        coordinator.evaluateWalkAway(1_092_000L)
        assertEquals(1, alarmStartCount)
    }

    @Test
    fun aSnoozeWithTheRadarOnNeitherSilencesTheNextDropNorReArmsIt() {
        // Left running, its timer would sound the new drop's alarm again.
        armForFire(onTheRide = { coordinator.markWalkAwayDismissed(snoozed = true) })
        assertEquals("the reminder's timer goes at the drop", 1, snoozeCancelCount)
        answeredMs = 1_091_000L
        coordinator.evaluateWalkAway(1_092_000L)
        assertEquals(1, alarmStartCount)
    }

    @Test
    fun aFailedAttemptAfterADismissKeepsItDismissed() {
        armForFire()
        coordinator.markWalkAwayDismissed(snoozed = false)
        disconnectAt(1_070_000L)
        answeredMs = 1_091_000L
        coordinator.evaluateWalkAway(1_092_000L)
        assertEquals(0, alarmStartCount)
    }

    @Test
    fun aRadarBackPastTheNewRideGapStillStopsTheTone() {
        // The tone re-fires every 5 min while the alarm stays armed, so it can
        // be playing when the rider comes back after the new-ride gap.
        val off = armForFire()
        val fireAt = off + 1_810_000L
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(1, alarmStartCount)
        connectAt(fireAt + 5_000L)
        assertTrue("a new ride", snap().newRideAtConnect)
        assertEquals(1, alarmStopCount)
    }

    @Test
    fun evaluateWalkAwayDoesNothingBelowThreshold() {
        val off = armForFire()
        answeredMs = off
        coordinator.evaluateWalkAway(off + 1_000L) // 1 s off, well under 30 s
        assertEquals(0, postWalkAwayCount)
        assertEquals(0, alarmStartCount)
        assertNull(snap().lastWalkAwayFireMs)
    }

    @Test
    fun aSightingWithNoContactIsNotHeard() {
        // The battery bus is also stamped by a cache replay or a pairing, with
        // no word from the camera. Fresh there and unanswered for 25 s, the
        // camera is not heard: the alarm reads only when it last answered.
        val off = armForFire()
        val fireAt = off + 31_000L
        BatteryStateBus.update(BatteryEntry("cam", "Cam", 80, readAtMs = fireAt - 1_000L, lastSeenElapsedMs = fireAt - 1_000L))
        answeredMs = fireAt - 25_000L
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(0, postWalkAwayCount)
        assertEquals(0, alarmStartCount)
    }

    @Test
    fun evaluateWalkAwayNeverSeenDashcamDoesNotFire() {
        // A dashcam is chosen but never answered this session, so it reads as
        // never heard; the alarm must not fire.
        val off = armForFire() // sets dashcamSlug = "cam", answeredMs stays null
        coordinator.evaluateWalkAway(off + 31_000L)
        assertEquals(0, postWalkAwayCount)
        assertEquals(0, alarmStartCount)
    }

    // ── End ride, the rider's own parked declaration ─────────────────────────

    @Test
    fun endRideHidesTheBannerTheSameWayAnEbikeLockDoes() {
        // One concept, two sources. A radar-only rider had no way to say "I
        // finished", so the app was left inferring it from traffic. This is the
        // same declaration `systemLocked` already makes, and it must reach the
        // same effects rather than opening a second path.
        prefs.pausedUntilEpochMs = 0L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.markRideEndedByRider()
        bannerStates.clear()
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(live), bannerStates)
    }

    @Test
    fun endRideSuppressesTheDropCue() {
        // The point of the control, driven in the state it is actually offered
        // in: a radar-only rider who was moving right up to the drop, past the
        // 60 s threshold, ticking at the service's cadence. All three matter.
        // A single evaluation under the threshold, or one with no riding
        // activity latched at the drop, cannot fail however the cue behaves,
        // because the cue is unreachable in that fixture either way.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L // moving right up to the disconnect
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.markRideEndedByRider()
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(6) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals("the rider said the ride is over", 0, clogged("radar_drop_cue"))
    }

    @Test
    fun theNextRadarConnectSpendsTheDeclaration() {
        // Why a mis-tap is cheap, and why the flag cannot leak into tomorrow's
        // ride. The re-arm edge is the same one the eBike lock already uses.
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.markRideEndedByRider()
        assertTrue("the rider has declared the ride over", snap().rideEndedByRider)
        connectAt(20_000L)
        assertFalse("a new radar link re-arms the cue", snap().rideEndedByRider)
    }

    @Test
    fun aDeclarationMadeWhileTheRadarIsUpIsAlsoSpent() {
        // The other branch of markConnected, and the window it closes: the
        // control is offered while the radar is down, but the radar can come
        // back between the tap and the intent arriving. Cleared only on the
        // was-down branch, the flag would then sit armed through the NEXT
        // genuine mid-ride drop and silence it.
        connectAt(1_000L)
        coordinator.markRideEndedByRider()
        assertTrue(snap().rideEndedByRider)
        connectAt(2_000L) // already up: the else branch
        assertFalse("a connect must spend it whichever branch runs", snap().rideEndedByRider)
    }

    @Test
    fun theRidersDeclarationReachesTheAlwaysOnJournal() {
        // Scoped to what the TAP wrote: asserting the whole list would also pass
        // with the line moved onto the connect or disconnect edge, which records
        // the wrong thing while looking identical here.
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        coordinator.markRideEndedByRider()
        assertEquals(listOf("ride ended by rider"), journalLines.drop(before))
    }

    /** Literal threshold: 10_000 is RADAR_DROP_VISUAL_THRESHOLD_MS. */
    private fun asked(t: Long) = RadarLinkStatus.canEndRide(snap(), nowMs = t, visualThresholdMs = 10_000L)

    @Test
    fun theBikesLockReachesTheStateTheHomeScreenAsksFrom() {
        // The home screen decides whether to ask "Finished your ride?" from
        // this state, not from the snapshot, so a lock the tick does not
        // publish leaves the question up after every eBike ride. Eight hours
        // old: the bike drops its link as it sleeps, so a real lock reading is
        // always old by then, and any age gate would bring the question back.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = true)
        connectAt(1_000L)
        disconnectAt(4_000L)
        ebikeAtMs = 15_000L - 8L * 60L * 60L * 1_000L
        coordinator.evaluateRadarDrop(15_000L)
        assertTrue(snap().bikeLocked)
        assertFalse(asked(15_000L))
    }

    @Test
    fun theQuestionFollowsTheBikeAsItLocksAndWakes() {
        // The field order: the radar goes off with the bike still awake, so
        // the rider is asked; the bike locks, so the question goes; the bike
        // wakes again, so it comes back.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(15_000L)
        assertTrue("asked while the bike is awake", asked(15_000L))
        ebike = LiveDataSnapshot(systemLocked = true)
        coordinator.evaluateRadarDrop(17_000L)
        assertFalse("withdrawn once the bike locks", asked(17_000L))
        ebike = LiveDataSnapshot(systemLocked = false)
        coordinator.evaluateRadarDrop(19_000L)
        assertTrue("asked again once it wakes", asked(19_000L))
        // Not a transition the decoder produces, since it keeps a field once
        // seen. It is what fails if the reading is made sticky.
        ebike = LiveDataSnapshot(systemLocked = true)
        coordinator.evaluateRadarDrop(21_000L)
        assertFalse(asked(21_000L))
        ebike = null
        coordinator.evaluateRadarDrop(23_000L)
        assertTrue(asked(23_000L))
    }

    @Test
    fun aBikeThatHasNotReportedALockLeavesTheQuestionToTheRider() {
        // The two unknowns production does produce: a radar-only rider, and a
        // streaming bike whose lock field has not arrived yet.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(15_000L)
        assertTrue("radar-only rider", asked(15_000L))
        hasEBike = true
        ebike = LiveDataSnapshot(speedRaw = 1_800)
        ebikeAtMs = 16_000L
        bannerStates.clear()
        coordinator.evaluateRadarDrop(17_000L)
        assertTrue("lock not reported yet", asked(17_000L))
        // Plain, not "but bike unlocked", for a bike streaming without a lock.
        assertEquals(listOf(plain), bannerStates)
    }

    /** One ride locks up and parks; the next starts [gapMs] after that radar
     *  went off, with the bike never streaming again, and its radar dies while
     *  the rider is moving. Returns the instant past the drop cue's threshold. */
    private fun lockThenRideAgainAfter(gapMs: Long): Long {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebikeRiding = false
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        ebike = LiveDataSnapshot(systemLocked = true) // the bike locks as the ride ends
        ebikeAtMs = 4_000L
        val next = 4_000L + gapMs
        connectAt(next)
        lastRidingMs = next + 60_000L
        disconnectAt(next + 61_000L)
        return next + 61_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
    }

    @Test
    fun aNewRideForgetsTheLastRidesLock() {
        // Held over, the last ride's lock would veto the drop cue on a genuine
        // mid-ride failure whenever Flow is not holding the bike's link. 30 min
        // 1 s is one second past the new-ride boundary.
        val t = lockThenRideAgainAfter(1_801_000L)
        // 20 s down: plain, not "but bike unlocked", since the app no longer
        // knows the lock.
        bannerStates.clear()
        coordinator.evaluateRadarDrop(t - RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 19_000L)
        assertEquals(listOf(plain), bannerStates)
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_cue"))
        assertTrue("and the rider can say the ride is over", asked(t))
    }

    @Test
    fun aReconnectWithinTheSameRideKeepsTheLock() {
        // One second inside the boundary: a stop shorter than the new-ride
        // gap is the same ride, and forgetting the lock there would let the
        // activity latch cue a rider parked at a locked bike.
        val t = lockThenRideAgainAfter(1_799_000L)
        bannerStates.clear()
        coordinator.evaluateRadarDrop(t - RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 19_000L)
        assertEquals("parked: no banner at 20 s down", listOf(live), bannerStates)
        coordinator.evaluateRadarDrop(t)
        assertEquals(0, clogged("radar_drop_cue"))
        assertFalse(asked(t))
    }

    @Test
    fun theFirstRadarOfTheSessionForgetsAnEarlierLock() {
        // A lock that reached the app before the session's first radar connect
        // (the service restarted between rides) is an earlier ride's too.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebikeRiding = false
        ebike = LiveDataSnapshot(systemLocked = true)
        ebikeAtMs = 1_000L
        connectAt(605_000L)
        lastRidingMs = 665_000L
        disconnectAt(666_000L)
        val t = 666_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_cue"))
        assertTrue(asked(t))
    }

    @Test
    fun theFirstRadarForgetsAnEarlierLockEvenAfterAFailedAttempt() {
        // An attempt that never connects still reports a disconnect, so the
        // off-instant cannot say whether the radar has connected yet.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebikeRiding = false
        ebike = LiveDataSnapshot(systemLocked = true)
        ebikeAtMs = 1_000L
        disconnectAt(604_000L) // the failed attempt
        connectAt(605_000L)
        lastRidingMs = 665_000L
        disconnectAt(666_000L)
        val t = 666_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_cue"))
        assertTrue(asked(t))
    }

    // ── evaluateRadarDrop banner ordering + cue ──────────────────────────────

    @Test
    fun pauseHidesBannerBeforeEarlyReturn() {
        // Banner toggle MUST run before the isPaused early-return, so a pause
        // hides an already-shown banner instead of leaving it stuck.
        prefs.pausedUntilEpochMs = Long.MAX_VALUE // paused
        connectAt(1_000L)
        disconnectAt(4_000L) // radarEverLive (session 3000 > 0), off 4000
        bannerStates.clear()
        coordinator.evaluateRadarDrop(4_000L + 11_000L) // down 11 s > 10 s visual
        assertEquals(listOf(live), bannerStates) // hidden, even though paused
    }

    @Test
    fun bannerShownWhenDownPastVisualThresholdAndNotPaused() {
        prefs.pausedUntilEpochMs = 0L
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(plain), bannerStates) // radar-only (no eBike) -> plain message
    }

    @Test
    fun bannerEbikeUnlockedVariantWhileRiding() {
        // eBike rider, bike unlocked + fresh -> the "...but bike unlocked" variant.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        ebikeAtMs = 4_000L + 11_000L - 1_000L // fresh
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(unlocked), bannerStates)
    }

    @Test
    fun bannerHidesWhenEbikeExplicitlyLocked() {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = true) // parked
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        ebikeAtMs = 4_000L + 11_000L - 1_000L // fresh lock
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(live), bannerStates) // locked hides it (fresh here; staleness covered by bannerStaleEbikeLockHidesBanner)
    }

    @Test
    fun bannerStaleEbikeLockHidesBanner() {
        // Locked-then-stale repro: the bike was locked, and locking it is what
        // dropped the eBike link, so the lock reading aged out (40 s stale).
        // Locked is sticky - a stale-but-locked snapshot is a just-parked bike,
        // not a mid-ride dropout, so the banner hides instead of falsely claiming
        // the bike is unlocked.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = true)
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        ebikeAtMs = (4_000L + 11_000L) - 40_000L // 40 s stale
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(live), bannerStates)
    }

    @Test
    fun bannerStaleEbikeUnlockedKeepsShowing() {
        // The half the fix must preserve: a stale snapshot whose last reading was
        // UNLOCKED is the ambiguous mid-ride Flow+radar dual dropout, so the banner
        // must stay up (rider not blinded). Only the stale-LOCKED case hides.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        ebikeAtMs = (4_000L + 11_000L) - 40_000L // 40 s stale, last reading unlocked
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(unlocked), bannerStates)
    }

    @Test
    fun bannerRadarOnlyRetiresAtCap() {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = false
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        // Down to the 40 s radar-only cap (inclusive) -> hidden.
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_BANNER_RADAR_ONLY_MAX_MS)
        assertEquals(listOf(live), bannerStates)
    }

    @Test
    fun bannerRadarOnlyPersistsWithToggle() {
        prefs.pausedUntilEpochMs = 0L
        prefs.reconnectBannerPersistent = true
        hasEBike = false
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_BANNER_RADAR_ONLY_MAX_MS + 60_000L)
        assertEquals(listOf(plain), bannerStates) // toggle keeps it up past the cap
    }

    @Test
    fun forgotToLockFiresWhenLeftUnlocked() {
        // Walked off (radar down 35s, eBike snapshot 35s stale) with the bike
        // last seen unlocked -> the wrist-haptic reminder fires once.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val at = 4_000L + 35_000L
        ebikeAtMs = at - 35_000L // age 35s >= 30s fresh -> stale
        coordinator.evaluateRadarDrop(at)
        assertEquals(1, forgotToLockPostCount)
        assertEquals(1, clogged("forgot_to_lock_alert"))
    }

    @Test
    fun forgotToLockWaitsUntilTheRadarHasBeenDownThirtySeconds() {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        ebikeAtMs = 0L // already stale at both instants
        coordinator.evaluateRadarDrop(33_999L)
        assertEquals(0, forgotToLockPostCount)
        coordinator.evaluateRadarDrop(34_000L)
        assertEquals(1, forgotToLockPostCount)
    }

    @Test
    fun forgotToLockLatchesThenResetsOnReconnect() {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val at = 4_000L + 35_000L
        ebikeAtMs = at - 35_000L
        coordinator.evaluateRadarDrop(at)
        coordinator.evaluateRadarDrop(at + 5_000L) // latched -> no second fire
        assertEquals(1, forgotToLockPostCount)
        connectAt(at + 10_000L) // radar back -> cancel + re-arm
        assertEquals(1, forgotToLockCancelCount)
        disconnectAt(at + 11_000L)
        val at2 = at + 11_000L + 35_000L
        ebikeAtMs = at2 - 35_000L
        coordinator.evaluateRadarDrop(at2)
        assertEquals(2, forgotToLockPostCount)
    }

    @Test
    fun forgotToLockSuppressedWhenDisabled() {
        prefs.pausedUntilEpochMs = 0L
        prefs.forgotToLockAlertEnabled = false
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val at = 4_000L + 35_000L
        ebikeAtMs = at - 35_000L
        coordinator.evaluateRadarDrop(at)
        assertEquals(0, forgotToLockPostCount)
    }

    @Test
    fun forgotToLockDoesNotFireWhenLocked() {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = true) // locked before leaving
        connectAt(1_000L)
        disconnectAt(4_000L)
        val at = 4_000L + 35_000L
        ebikeAtMs = at - 35_000L
        coordinator.evaluateRadarDrop(at)
        assertEquals(0, forgotToLockPostCount)
    }

    @Test
    fun forgotToLockSuppressedWhenPaused() {
        // A paused session early-returns before the forgot-to-lock check.
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val at = 4_000L + 35_000L
        ebikeAtMs = at - 35_000L
        coordinator.evaluateRadarDrop(at)
        assertEquals(0, forgotToLockPostCount)
    }

    // ── the forgot-to-lock reminder's timer ──────────────────────────────────

    /** The radar streamed and went off at 100 s with the bike read unlocked
     *  that instant. */
    private fun offBesideTheUnlockedBike() {
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        ebikeAtMs = 100_000L
        disconnectAt(100_000L)
    }

    private fun readingAt(t: Long, locked: Boolean) {
        now = t
        ebike = LiveDataSnapshot(systemLocked = locked)
        ebikeAtMs = t
        coordinator.onEBikeReading()
    }

    /** The alarm wakes the phone: a set timer is spent as its block runs. */
    private fun lockTimerFiresAt(t: Long) {
        now = t
        val block = requireNotNull(lockTimer) { "no timer set" }
        lockTimer = null
        block()
    }

    @Test
    fun theLockTimerFollowsTheReadingsWithoutBeingSetAtEach() {
        offBesideTheUnlockedBike()
        assertEquals("30 s and two ticks", listOf(34_000L), lockTimerSets)
        // Beside the bike for 20 s more, four readings a second.
        for (t in 100_250L..120_000L step 250L) readingAt(t, locked = false)
        assertEquals(listOf(34_000L), lockTimerSets)
        lockTimerFiresAt(134_000L)
        assertEquals("14 s since the last reading", 0, forgotToLockPostCount)
        assertEquals("the 16 s missing and two ticks", listOf(34_000L, 20_000L), lockTimerSets)
        lockTimerFiresAt(154_000L)
        assertEquals(1, forgotToLockPostCount)
        assertNull("once per off-episode", lockTimer)
        readingAt(155_000L, locked = false)
        coordinator.evaluateRadarDrop(200_000L)
        assertEquals(1, forgotToLockPostCount)
        assertEquals(2, lockTimerSets.size)
    }

    @Test
    fun onAPhoneThatStaysAwakeTheTickStillBringsTheLockReminder() {
        offBesideTheUnlockedBike()
        for (t in 102_000L..128_000L step 2_000L) coordinator.evaluateRadarDrop(t)
        assertEquals(0, forgotToLockPostCount)
        coordinator.evaluateRadarDrop(130_000L)
        assertEquals("before the timer's 134 s", 1, forgotToLockPostCount)
        assertNull(lockTimer)
        assertEquals(1, lockTimerSets.size)
    }

    @Test
    fun aLockTakesTheTimerAwayAndAnUnlockBringsItBack() {
        offBesideTheUnlockedBike()
        readingAt(105_000L, locked = true)
        assertNull(lockTimer)
        // Unlocked again long after the drop, on a phone that sleeps between
        // readings: no tick runs.
        readingAt(300_000L, locked = false)
        assertEquals(listOf(34_000L, 34_000L), lockTimerSets)
        lockTimerFiresAt(334_000L)
        assertEquals(1, forgotToLockPostCount)
    }

    @Test
    fun theRadarBackTakesTheLockTimerAway() {
        offBesideTheUnlockedBike()
        connectAt(110_000L)
        assertNull(lockTimer)
        readingAt(111_000L, locked = false)
        assertEquals("none with the radar on", 1, lockTimerSets.size)
    }

    @Test
    fun theSwitchOffOrTheEBikeForgottenTakesTheLockTimerAway() {
        offBesideTheUnlockedBike()
        prefs.forgotToLockAlertEnabled = false
        coordinator.evaluateRadarDrop(102_000L)
        assertNull(lockTimer)
        prefs.forgotToLockAlertEnabled = true
        coordinator.evaluateRadarDrop(104_000L)
        assertEquals("the 26 s missing and two ticks", listOf(34_000L, 30_000L), lockTimerSets)
        ebike = null
        coordinator.evaluateRadarDrop(106_000L)
        assertNull(lockTimer)
    }

    @Test
    fun bluetoothOffLeavesTheLockTimer() {
        // The last reading stands, and the tick reminds from it too.
        offBesideTheUnlockedBike()
        coordinator.markAdapterOff()
        lockTimerFiresAt(134_000L)
        assertEquals(1, forgotToLockPostCount)
    }

    @Test
    fun noLockTimerWithoutAnEBikeOrWithTheSwitchOffOrBeforeTheRadarWasOn() {
        connectAt(1_000L)
        disconnectAt(100_000L)
        coordinator.evaluateRadarDrop(102_000L)
        assertEquals("no eBike", emptyList<Long>(), lockTimerSets)
        connectAt(200_000L)
        prefs.forgotToLockAlertEnabled = false
        ebike = LiveDataSnapshot(systemLocked = false)
        ebikeAtMs = 300_000L
        disconnectAt(300_000L)
        readingAt(301_000L, locked = false)
        coordinator.evaluateRadarDrop(302_000L)
        assertEquals("switched off", emptyList<Long>(), lockTimerSets)
    }

    @Test
    fun noLockTimerForARadarThatHasNotStreamed() {
        ebike = LiveDataSnapshot(systemLocked = false)
        ebikeAtMs = 100_000L
        disconnectAt(100_000L) // the first attempt fails
        readingAt(101_000L, locked = false)
        assertEquals(emptyList<Long>(), lockTimerSets)
    }

    @Test
    fun aPauseHoldsTheLockReminderAndItsEndSetsTheTimer() {
        offBesideTheUnlockedBike()
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        lockTimerFiresAt(134_000L)
        readingAt(140_000L, locked = false)
        assertEquals(0, forgotToLockPostCount)
        assertEquals("none while paused", 1, lockTimerSets.size)
        prefs.pausedUntilEpochMs = 0L
        now = 400_000L
        coordinator.onPauseEnded()
        assertEquals("already due, so two ticks", listOf(34_000L, 4_000L), lockTimerSets)
        assertEquals("the tick's to bring on a phone awake", 0, forgotToLockPostCount)
        lockTimerFiresAt(404_000L)
        assertEquals(1, forgotToLockPostCount)
    }

    @Test
    fun bannerSuppressedWhenNoTrackEverSeen() {
        // Radar connected + dropped but never saw traffic this session -> bench
        // test -> banner stays hidden (both cohorts; here radar-only).
        prefs.pausedUntilEpochMs = 0L
        sawTrack = false
        hasEBike = false
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        coordinator.evaluateRadarDrop(4_000L + 11_000L)
        assertEquals(listOf(live), bannerStates)
    }

    @Test
    fun bannerEbikeRetiresAtForgotToLockBackstop() {
        // Confirms the coordinator wires RADAR_BANNER_EBIKE_MAX_MS as ebikeMaxMs:
        // a still-unlocked eBike banner retires at the 5-min backstop. Keep the
        // snapshot fresh at the eval instant so only the backstop is under test.
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        val at = 4_000L + RadarLinkCoordinator.RADAR_BANNER_EBIKE_MAX_MS
        ebikeAtMs = at - 1_000L // fresh
        coordinator.evaluateRadarDrop(at)
        assertEquals(listOf(live), bannerStates)
    }

    @Test
    fun bannerEbikeJustUnderBackstopStillShows() {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        bannerStates.clear()
        val at = 4_000L + RadarLinkCoordinator.RADAR_BANNER_EBIKE_MAX_MS - 1_000L
        ebikeAtMs = at - 1_000L // fresh
        coordinator.evaluateRadarDrop(at)
        assertEquals(listOf(unlocked), bannerStates)
    }

    @Test
    fun radarDropCueFiresPastThresholdWhenRidingConfirmedThenLatches() {
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L) // radarEverLive, off 4000
        val fireAt = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = fireAt - 1_000L // fresh
        coordinator.evaluateRadarDrop(fireAt)
        assertEquals(1, clogged("radar_drop_cue"))
        // Within the cadence window the cue must not re-fire (latch).
        ebikeAtMs = fireAt // still fresh
        coordinator.evaluateRadarDrop(fireAt + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun radarDropSuppressedWhenLockedAndLogsOnce() {
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = true) // locked -> riding not confirmed
        connectAt(1_000L)
        disconnectAt(4_000L)
        val t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = t - 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(0, clogged("radar_drop_cue"))
        assertEquals(1, clogged("radar_drop_suppressed"))
        // One suppression line per down-episode, not per tick.
        coordinator.evaluateRadarDrop(t + 2_000L)
        assertEquals(1, clogged("radar_drop_suppressed"))
    }

    @Test
    fun noRadarDropCueForRadarOnlyRiderWithoutFreshActivity() {
        // No eBike AND no fresh riding activity at the drop (lastRidingMs null):
        // neither confirmation path opens, so no cue, and the logs say why.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = null
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
        assertEquals(1, clogged("radar_drop_suppressed"))
    }

    @Test
    fun radarDropCueFiresForRadarOnlyRiderWhenMovingJustBeforeDrop() {
        // The F-Droid path: no eBike, but the rider was moving above walking pace
        // seconds before the radar dropped, so the activity latch (sampled at the
        // disconnect) confirms riding and the cue fires past the threshold.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L // moving right up to the disconnect
        connectAt(1_000L)
        disconnectAt(4_000L) // activity age at drop = 1 s < 30 s -> fresh
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun aRadarBackDuringAPauseIsAcknowledgedWhenThePauseEnds() {
        // A drop cues, the rider pauses, the radar returns during the pause.
        // The last thing the rider heard was "radar dropped", so "radar back"
        // plays when the pause ends. Late, but true: a delayed cue is preferred
        // to a false one, and silence here would leave the drop unanswered.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val cueAt = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        coordinator.evaluateRadarDrop(cueAt)
        assertEquals(1, clogged("radar_drop_cue"))
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        connectAt(cueAt + 10_000L)
        coordinator.evaluateRadarDrop(cueAt + 12_000L)
        assertEquals("silent while paused", 0, clogged("radar_reconnect_cue"))
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(cueAt + 600_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aSecondDropInsideThePauseStartsItsOwnCues() {
        // The latch held over a pause belongs to the drop that set it. Here that
        // drop ran the latch-only cap to three, the radar came back and dropped
        // again, all inside the pause. The second drop must cue on its own count,
        // and must not get a "back" pulse, since the radar is down again.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(3) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals("the first drop ran the cap", 3, clogged("radar_drop_cue"))
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        connectAt(t)
        coordinator.evaluateRadarDrop(t + 2_000L)
        lastRidingMs = t + 20_000L
        disconnectAt(t + 30_000L)
        coordinator.evaluateRadarDrop(t + 32_000L)
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(t + 30_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals("the second drop cues", 4, clogged("radar_drop_cue"))
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aSecondDropAfterAShortPauseCuesAtItsOwnThreshold() {
        // The cadence half of the same reset. The first drop cued once at
        // 65 s; carried over, its cue time would hold the second drop's first
        // cue until 245 s instead of 136 s. The "back" pulse then answers the
        // second drop, which is the one the rider last heard.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(65_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        connectAt(70_000L)
        coordinator.evaluateRadarDrop(72_000L)
        lastRidingMs = 74_000L
        disconnectAt(75_000L)
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(136_000L)
        assertEquals("the second drop cues at its own threshold", 2, clogged("radar_drop_cue"))
        connectAt(140_000L)
        coordinator.evaluateRadarDrop(142_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aDropAfterAReturnNoTickSawStartsItsOwnCues() {
        // No pause: the radar returns and drops again inside one 2 s tick, so
        // no tick sees it up. The capped first drop must not silence the second.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(3) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals("the first drop ran the cap", 3, clogged("radar_drop_cue"))
        connectAt(t)
        lastRidingMs = t + 500L
        disconnectAt(t + 1_000L)
        coordinator.evaluateRadarDrop(t + 1_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals("the second drop cues", 4, clogged("radar_drop_cue"))
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aDropThatStartsAndEndsInsideAPauseIsNeverAnnounced() {
        // The same drop cues unpaused (radarDropCueFiresForRadarOnlyRiderWhenMovingJustBeforeDrop).
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(65_000L)
        connectAt(70_000L)
        coordinator.evaluateRadarDrop(72_000L)
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(74_000L)
        assertEquals(0, clogged("radar_drop_cue"))
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aSecondDropInsideThePauseLogsItsOwnSuppression() {
        // The near-miss line is once per drop, and the second drop is a
        // different one even though no tick saw the radar up between them.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = true)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = t - 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_suppressed"))
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        connectAt(t + 1_000L)
        coordinator.evaluateRadarDrop(t + 2_000L)
        disconnectAt(t + 3_000L)
        prefs.pausedUntilEpochMs = 0L
        val t2 = t + 3_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = t2 - 1_000L
        coordinator.evaluateRadarDrop(t2)
        assertEquals(2, clogged("radar_drop_suppressed"))
    }

    @Test
    fun aPauseSilencesADropCueThatWouldOtherwiseSound() {
        // The drive of radarDropCueFiresForRadarOnlyRiderWhenMovingJustBeforeDrop,
        // which cues.
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals("paused", 0, clogged("radar_drop_cue"))
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(t + 1_000L)
        assertEquals("the same drop cues once the pause ends", 1, clogged("radar_drop_cue"))
    }

    @Test
    fun radarOnlyDropCueStopsAtTheLatchOnlyCap() {
        // The coordinator seam of the endless-repeat fix: with no eBike, the
        // activity latch is the only confirmation, so the cue must stop at
        // MAX_LATCH_ONLY_CUES per off-episode. A wiring regression (dropping
        // the cueCount write-back, or hardcoding the cap flag) brings
        // back the beep-every-cadence-forever field bug and must fail here.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L) // latch sampled fresh at the drop
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(RadarDropDecider.MAX_LATCH_ONLY_CUES + 3) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        // Literal 3, not the constant: asserting MAX_LATCH_ONLY_CUES against a
        // loop bound derived from it passes for any value.
        assertEquals(3, clogged("radar_drop_cue"))
    }

    @Test
    fun liveEBikeDropCueKeepsRepeatingPastTheCap() {
        // The cap applies ONLY to latch-only confirmation. A live unlocked
        // eBike re-confirms riding every tick, so the cue keeps repeating on
        // cadence past the cap - a rider genuinely still on the bike with a
        // dead radar must not go silent.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        val rounds = RadarDropDecider.MAX_LATCH_ONLY_CUES + 2
        repeat(rounds) {
            ebikeAtMs = t - 1_000L // fresh live signal on every tick
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals(rounds, clogged("radar_drop_cue"))
    }

    @Test
    fun poweringTheBikeOnIndoorsDoesNotCueADeadRadar() {
        // The garage/office bug. The service survives across rides, so the radar
        // counts as "ever live" and the off-episode has been running since the END
        // of the previous ride - hours past the threshold. Switching the bike on
        // then publishes a fresh `unlocked` snapshot, which used to be the whole
        // riding confirmation: the cue fired immediately, indoors, and repeated on
        // cadence until the radar connected. Speed is what says the rider is
        // actually riding, and a bike being wheeled out or fitted with kit has
        // none.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        ebikeRiding = false // powered on, not ridden
        connectAt(1_000L) // yesterday's ride
        disconnectAt(4_000L) // ...and its end
        var t = 4_000L + 8L * 60L * 60L * 1_000L // next morning, radar still down
        repeat(4) {
            ebikeAtMs = t - 1_000L // bike awake, snapshot fresh
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals(0, clogged("radar_drop_cue"))
        // ...and once the rider is genuinely riding with the radar still dead,
        // the cue is NOT suppressed - the safety case the gate must never break.
        // It is today's ride with no radar, not yesterday's drop, so it waits
        // the same grace as any other ride whose radar is not on yet.
        ebikeRiding = true
        ridingSinceMs = t
        ebikeAtMs = t - 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(0, clogged("radar_drop_cue") + clogged("no_radar_cue"))
        ebikeAtMs = t + 90_000L - 1_000L
        coordinator.evaluateRadarDrop(t + 90_000L)
        assertEquals(1, clogged("no_radar_cue"))
    }

    @Test
    fun aDropWhileStoppedMidRideStillCuesOnceTheRiderSetsOffAgain() {
        // The coverage the speed gate must not cost: the radar dies while the
        // rider is stopped in traffic, and the stop outlasts the riding-freshness
        // window. Nothing sounds at the standstill - the rider is not exposed
        // there - but the moment they are riding again with a dead radar behind
        // them, the cue must fire. A silent resumed ride is the failure this
        // whole feature exists to prevent.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L) // radar dies as the rider sits at a light
        ebikeRiding = false // stopped for longer than the freshness window
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(2) {
            ebikeAtMs = t - 1_000L
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals(0, clogged("radar_drop_cue"))
        ebikeRiding = true // rolling again
        ebikeAtMs = t - 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun lockingTheBikeClosesOutTheCueLatchSoNoStaleReconnectPulse() {
        // A genuine mid-ride drop cues, the radar never comes back, and the rider
        // parks and locks up. The reconnect acknowledgement is armed by that cue
        // latch - so without closing it out, TOMORROW's radar connect would fire a
        // lone pulse acknowledging a drop the rider heard yesterday.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val dropTick = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = dropTick - 1_000L
        coordinator.evaluateRadarDrop(dropTick)
        assertEquals(1, clogged("radar_drop_cue"))
        // Rider parks and locks.
        ebike = LiveDataSnapshot(systemLocked = true)
        ebikeAtMs = dropTick + 60_000L
        coordinator.evaluateRadarDrop(dropTick + 60_000L)
        // Next morning the radar reconnects.
        connectAt(dropTick + 8L * 60L * 60L * 1_000L)
        coordinator.evaluateRadarDrop(dropTick + 8L * 60L * 60L * 1_000L + 2_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun lockedBikeVetoesTheDropCueEvenWithAFreshActivityLatch() {
        // The parked-and-locked field case: the rider stops and locks within
        // the latch's freshness window of still moving. The latch alone must
        // not keep the cue alive against a last-known-locked bike.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = true)
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L) // latch fresh at the drop
        ebikeAtMs = 3_500L
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun radarDropCueReachesTheBeeperNotJustTheLog() {
        // The coordinator->beeper edge: same drive as the radar-only moving-drop
        // test, but with a real AlertBeeper wired in. A regression that emits
        // the clog line while dropping the playRadarDropped() call must fail
        // here - the cue's own onCue chokepoint (which fires only after a
        // successful play) is the assertion surface.
        val cueTags = mutableListOf<String>()
        beeper = AlertBeeper(
            audioManager = RuntimeEnvironment.getApplication()
                .getSystemService(android.media.AudioManager::class.java),
            executor = Executor { it.run() },
            playTrackOverride = { true },
            onCue = { cueTags += it },
        )
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(listOf("radar_drop"), cueTags)
    }

    @Test
    fun rideWakeLockCapOutlastsTheFirstCueAndItsFirstRepeat() {
        // The cap is the wakelock's only backstop when every release path is
        // missed. It must keep the CPU up past the 60 s drop cue AND its first
        // 180 s repeat, or a wedged off-episode goes silent exactly when the
        // insurance matters. Pins the constant relationship the service wiring
        // relies on (acquire(RIDE_WAKELOCK_CAP_MS)).
        assertTrue(
            RadarLinkCoordinator.RIDE_WAKELOCK_CAP_MS >=
                RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS +
                RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS,
        )
    }

    @Test
    fun noRadarDropCueForRadarOnlyDismount() {
        // Dismount: the rider rolled to a stop well before powering the radar
        // off, so the last moving frame is older than the freshness window at
        // the drop instant -> latch stale -> silence (the hard constraint).
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 4_000L - (RadarLinkCoordinator.RADAR_DROP_ACTIVITY_FRESH_MS + 1_000L)
        connectAt(1_000L)
        disconnectAt(4_000L) // activity age at drop = 31 s >= 30 s -> stale
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun radarActivityLatchSampledAtDropNotReReadEachTick() {
        // The latch is fixed at the disconnect instant. Even if riding activity
        // goes stale later in the down-episode (it always does - the radar is
        // dead), a cue that qualified at the drop keeps qualifying on cadence.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L) // fresh at drop -> latched true
        lastRidingMs = null // would be "stale" if re-read, but the latch is fixed
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun radarActivityLatchResetsOnReconnect() {
        // A fresh-at-drop latch must not carry into the NEXT off-episode: after a
        // reconnect, a later drop with no fresh activity gets no cue.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L) // latched true
        connectAt(5_000L) // radar back: latch reset
        lastRidingMs = null // no fresh activity for the second episode
        disconnectAt(6_000L)
        coordinator.evaluateRadarDrop(6_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    // ── first-tick kick + ride wakelock wiring ───────────────────────────────

    @Test
    fun disconnectWakesTickLoopOnceOnFreshOffEpisode() {
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        assertEquals(1, wakeTickCount) // flip the loop to fast cadence immediately
        disconnectAt(9_000L) // stutter mid-off-episode: not a fresh episode
        assertEquals(1, wakeTickCount)
    }

    @Test
    fun rideWakeLockHeldForLiveRideOffEpisodeAndReleasedOnReconnect() {
        lastRidingMs = 3_000L // moving right before the drop
        connectAt(1_000L)
        disconnectAt(4_000L)
        assertEquals(1, wakeLockAcquireCount)
        assertEquals(0, wakeLockReleaseCount)
        connectAt(9_000L) // radar back: episode over
        assertEquals(1, wakeLockReleaseCount)
    }

    @Test
    fun rideWakeLockNotAcquiredWhenRadarDropsLongAfterParking() {
        // Rider parked well before the radar finally dropped: activity older than
        // the wakelock window -> no acquire (the manifest's parked-phone concern).
        now = 4_000L
        lastRidingMs = 4_000L - (RadarLinkCoordinator.RIDE_WAKELOCK_ACTIVITY_FRESH_MS + 1_000L)
        connectAt(1_000L)
        disconnectAt(4_000L)
        assertEquals(0, wakeLockAcquireCount)
    }

    @Test
    fun rideWakeLockReleasedWhenOffEpisodeGoesBlank() {
        // Moving 60 s before the drop: inside the wakelock's window, outside
        // the 30 s riding gate, so the walk-away alarm arms.
        lastRidingMs = 4_000L - 60_000L
        ebike = null
        dashcamSlug = "cam" // never heard -> anchor = offAt
        connectAt(1_000L)
        disconnectAt(4_000L) // armed, wakelock held
        assertEquals(1, wakeLockAcquireCount)
        coordinator.tickWalkAwayState(nowMs = 4_000L + 20_001L, elapsedMs = 2_000L)
        assertFalse(snap().walkAwayArmed)
        assertEquals(1, wakeLockReleaseCount) // BLANK resolves the episode
    }

    @Test
    fun suppressLatchResetsOnRadarReturn() {
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = true)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = t - 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_suppressed"))

        // The latch names its drop, so the next one is logged too.
        connectAt(t + 1_000L)
        coordinator.evaluateRadarDrop(t + 2_000L)
        // New down-episode, suppressed again -> logs a second time.
        disconnectAt(t + 3_000L)
        val t2 = t + 3_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = t2 - 1_000L
        coordinator.evaluateRadarDrop(t2)
        assertEquals(2, clogged("radar_drop_suppressed"))
    }

    @Test
    fun radarReconnectCueFiresAfterDropCueOnRadarReturn() {
        // After a real drop cue, the tick that sees the radar back up
        // acknowledges with a reconnect cue (closes the "back vs still dead"
        // ambiguity). This is the coordinator wiring the decider tests can't see.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val dropAt = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        ebikeAtMs = dropAt - 1_000L
        coordinator.evaluateRadarDrop(dropAt)
        assertEquals(1, clogged("radar_drop_cue"))

        connectAt(dropAt + 1_000L) // radar back: off-instant cleared
        coordinator.evaluateRadarDrop(dropAt + 2_000L) // downForMs == null
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun noReconnectCueWhenNoDropCueWasRaised() {
        // A brief drop that never reached the cue threshold must not produce a
        // reconnect acknowledgement on return.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + 11_000L) // 11 s: banner only, no cue
        assertEquals(0, clogged("radar_drop_cue"))
        connectAt(20_000L)
        coordinator.evaluateRadarDrop(21_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    // ── track-presence fallback (range-only radar, no eBike) ─────────────────

    @Test
    fun dropCueFiresForARangeOnlyRiderConfirmedByTraffic() {
        // The cohort the fallback exists for: no eBike and a radar that never
        // reports rider speed, so lastRidingMs stays null for the whole ride and
        // both original confirmation paths are unreachable. Traffic seen just
        // before the drop is what opens the cue instead.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L) // track age at drop = 1 s < 30 s -> fresh
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(1, clogged("radar_drop_latch source=track-presence"))
    }

    @Test
    fun aSpeedConfirmedDropDoesNotLogATrackLatch() {
        // The latch line tells a report reader which signal this drop was
        // sampled on, so it must not appear where rider speed answered. Both
        // latches are fresh here; speed is the one that took it.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = 3_000L
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(0, clogged("radar_drop_latch source=track-presence"))
    }

    @Test
    fun staleTrafficAtTheDropDoesNotConfirmARide() {
        // The ride-end case: the rider parked, the last traffic passed a while
        // ago, then they powered the radar off. Ages are LITERAL, not derived
        // from the window constant - a test that computes its own stale instant
        // from the production value stays green when that value moves, which is
        // the one regression this is here to catch. 30.001 s at the drop,
        // against a 30 s window: with the sibling test's 29.999 s the pair
        // brackets the constant to the millisecond, so no other value passes
        // both.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 9_999L
        connectAt(1_000L)
        disconnectAt(40_000L)
        coordinator.evaluateRadarDrop(40_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun trafficJustInsideTheWindowStillConfirmsARide() {
        // The other side of the same boundary, also on literals: 29.999 s at
        // the drop is inside the 30 s window. With the sibling's 30.001 s these
        // two pin the constant to the millisecond in both directions.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 10_001L
        connectAt(1_000L)
        disconnectAt(40_000L)
        coordinator.evaluateRadarDrop(40_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun theTrackFallbackIsOffWhenTheRiderTurnsItOff() {
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackFallbackEnabled = false
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun trafficDoesNotConfirmARideForAnEBikeRider() {
        // An eBike answers the riding question itself, and carries a locked veto
        // this proxy has no equivalent of. Here the bike has been seen but its
        // snapshot says nothing usable, which must stay silent rather than fall
        // through to traffic.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = true
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
        // The cue count alone leaves the eBike gate unpinned: hardcoding it
        // false keeps this silent for a different reason while still taking a
        // wakelock for a cohort that answers the riding question itself.
        assertEquals(0, wakeLockAcquireCount)
    }

    @Test
    fun aTrackConfirmedDropStopsAtTheLatchOnlyCap() {
        // Traffic confirmation is latched and can never be un-confirmed, so a
        // rider who parks beside a busy road would otherwise be beeped at on
        // cadence for the rest of the evening. Same cap as the speed latch.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(RadarDropDecider.MAX_LATCH_ONLY_CUES + 3) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        // Literal 3, not the constant: asserting MAX_LATCH_ONLY_CUES against a
        // loop bound derived from it passes for any value.
        assertEquals(3, clogged("radar_drop_cue"))
    }

    @Test
    fun turningTheFallbackOffSilencesTheRestOfTheEpisode() {
        // The pref is read per tick, not frozen at the drop. A rider who hears
        // an unwanted cue after parking and switches the toggle off must not
        // get the remaining repeats: the setting's own subtitle offers it as
        // the way out, and a next-episode-only effect would not be one.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        coordinator.evaluateRadarDrop(t)
        assertEquals(1, clogged("radar_drop_cue"))
        prefs.radarDropTrackFallbackEnabled = false
        repeat(3) {
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
            coordinator.evaluateRadarDrop(t)
        }
        assertEquals("no repeat may survive the toggle going off", 1, clogged("radar_drop_cue"))
    }

    @Test
    fun aTrackConfirmedLiveRideHoldsTheWakeLock() {
        // The cue is driven by delay() timers that deep Doze can sleep past,
        // and this cohort has no BLE wakeups once the radar dies. Gating the
        // acquire on rider speed alone left them with a confirmed live-ride
        // off-episode and no wakelock, which fails only with the screen off and
        // so passes every bench test.
        //
        // 119 s at the drop, one second inside the 120 s window, against the
        // sibling's 121 s. Literal on both sides so the pair brackets the
        // window rather than leaving a corridor any value in it would pass.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(120_000L)
        assertEquals(1, wakeLockAcquireCount)
    }

    @Test
    fun aDropLongAfterTheLastTrafficDoesNotHoldTheWakeLock() {
        // The other half: at the DEFAULT window the wakelock must not be taken
        // by a radar that drops long after the rider parked, which is what its
        // own window is for. 121 s at the drop, one second outside it. The
        // stretched window's own bracket is aDropOutsideEvenTheStretchedWindow.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(122_000L)
        assertEquals(0, wakeLockAcquireCount)
    }

    @Test
    fun theWakeLockIgnoresTheDropCueToggle() {
        // The lock protects the walk-away timers as well, and a rider who
        // switched the drop cue off still has those. So the toggle silences the
        // cue (asserted separately) and must NOT cost them the Doze protection
        // those timers depend on.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackFallbackEnabled = false
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        assertEquals(1, wakeLockAcquireCount)
    }

    @Test
    fun aTrackConfirmedRideEndLeavesNoReconnectPulseForTomorrow() {
        // The reconnect acknowledgement fires only when a drop cue was raised
        // this episode, and nothing else clears that latch for a rider with no
        // eBike - the eBike cohort gets it from an explicit lock. Without the
        // new-ride reset, the next morning's first connect opens with a lone
        // beep acknowledging a drop the rider heard yesterday.
        //
        // The boundary is bracketed to the second against the sibling below,
        // so it is pinned rather than merely a corridor between 90 s and
        // eight hours.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        // 30 min 1 s after the drop: one second past the boundary.
        val nextMorning = 4_000L + 1_801_000L
        connectAt(nextMorning)
        coordinator.evaluateRadarDrop(nextMorning + 1_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aMidRideReconnectStillAcknowledgesTheDropForTheTrackCohort() {
        // The reset above must not swallow the acknowledgement it exists
        // alongside: a genuine mid-ride return still gets its one pulse. 29 min
        // 59 s, one second inside the same boundary.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        val backAt = 4_000L + 1_799_000L
        connectAt(backAt)
        coordinator.evaluateRadarDrop(backAt + 1_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aRadarBackAfterTenMinutesIsStillTheSameRide() {
        // Past the 5 min a radar is parked after unless the rider picks
        // another time, and inside the new-ride gap, which is not that time.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(65_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        connectAt(604_000L)
        assertFalse("the same ride", snap().newRideAtConnect)
        assertEquals(0, trackClearCount)
        coordinator.evaluateRadarDrop(606_000L)
        assertEquals("the back pulse", 1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aNewRideDropsTheTrackSightingSoItCannotConfirmTomorrowsDrop() {
        // The call count is the pin here, not the cue count. A new ride needs a
        // gap of 30 min, so the carried sighting is already far outside the
        // 30 s freshness window at the second drop and the window would reject
        // it whether or not the clear ran. The silent cue is the outcome either
        // way; only trackClearCount goes red if the clear is removed.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val nextRide = 4_000L + 1_801_000L
        connectAt(nextRide)
        assertEquals(1, trackClearCount)
        disconnectAt(nextRide + 3_000L)
        coordinator.evaluateRadarDrop(
            nextRide + 3_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L,
        )
        assertEquals("yesterday's traffic must not confirm today's drop", 0, clogged("radar_drop_cue"))
    }

    @Test
    fun aBleStutterDoesNotReSampleTheTrackLatch() {
        // The latch is sampled inside the first-disconnect guard on purpose. A
        // stutter later in the same off-episode must not re-read a sighting the
        // dead radar cannot have refreshed, or a genuine mid-ride cue is lost.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        disconnectAt(60_000L)
        coordinator.evaluateRadarDrop(60_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals("a stutter must not re-sample the track latch", 1, clogged("radar_drop_cue"))
    }

    @Test
    fun aBleStutterDoesNotReSampleTheSpeedLatch() {
        // Same guard, the pre-existing speed latch.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastTrackMs = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        disconnectAt(60_000L)
        coordinator.evaluateRadarDrop(60_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals("a stutter must not re-sample the speed latch", 1, clogged("radar_drop_cue"))
    }

    @Test
    fun aNewRideResetsTheCueCountSoTheFirstDropStillSounds() {
        // Yesterday's ride exhausted the repeat cap. markConnected must zero the
        // count, because a new ride's first drop can arrive before any tick runs
        // with the radar up: markConnected does not call wakeTick.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(6) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals("cap reached on the first ride", 3, clogged("radar_drop_cue"))
        val nextRide = t + 1_801_000L
        connectAt(nextRide)
        lastTrackMs = nextRide + 1_000L
        disconnectAt(nextRide + 2_000L)
        coordinator.evaluateRadarDrop(
            nextRide + 2_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L,
        )
        assertEquals("a new ride starts the cap again", 4, clogged("radar_drop_cue"))
    }

    @Test
    fun aMidRideReconnectKeepsTheTrackSightingSoAFlappingLinkStillCues() {
        // The other side of that scope, and the reason the clear is confined to
        // a new ride. A radar that drops, returns after the corpus-median 8 s
        // and drops again over an empty stretch is a genuine mid-ride drop
        // whose only evidence is the traffic seen before the first drop.
        // Clearing on every reconnect would lose it, and a missed cue is the
        // worse error.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        connectAt(12_000L)
        assertEquals("a mid-ride return must not wipe the sighting", 0, trackClearCount)
        disconnectAt(20_000L) // sighting is 17 s old, inside the 30 s window
        coordinator.evaluateRadarDrop(20_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    // ── the rider's own traffic window ───────────────────────────────────────

    @Test
    fun aLongerWindowConfirmsTrafficTheDefaultWouldHaveRejected() {
        // The point of the setting: on a quiet road the last vehicle can be
        // minutes back, and at the default window the cue is simply unreachable
        // for that rider. Literals on both sides here and in the sibling below,
        // so the pair brackets the CHOSEN window rather than any value above 30 s.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 300
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(300_000L) // 299 s since the sighting, inside the 300 s window
        coordinator.evaluateRadarDrop(300_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        // The line a report reads has to name the window the drop was judged
        // on, or the same tally means different things on two phones. Asserted
        // as the WHOLE line: a substring would pass on window_s=300000, which
        // is the units mistake this field invites.
        assertEquals(
            listOf("# radar_drop_latch source=track-presence window_s=300"),
            clogLines.filter { it.startsWith("# radar_drop_latch") },
        )
    }

    @Test
    fun trafficOlderThanTheChosenWindowStillDoesNotConfirm() {
        // 301 s against the same 300 s window: the setting moves the boundary,
        // it does not remove it.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 300
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(302_000L)
        coordinator.evaluateRadarDrop(302_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun theSpeedGateKeepsItsOwnWindowWhateverTheRiderChooses() {
        // The two windows were measured separately and happened to agree at
        // 30 s, so until now nothing could tell them apart. A rider stretching
        // the traffic window must not also stretch the speed gate: that gate's
        // 30 s is what keeps a dismount silent, and it was measured against
        // ride-ends, not against empty roads.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 300
        ebike = null
        hasEBike = false
        lastTrackMs = null
        lastRidingMs = 9_999L // 31 s before the drop: stale for the speed gate
        connectAt(500L)
        disconnectAt(41_000L)
        coordinator.evaluateRadarDrop(41_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun theWindowIsReadAtTheDropNotEveryTick() {
        // Sampled with the latch it belongs to. Widening the window after the
        // radar has died cannot retroactively make an old sighting evidence
        // that this drop happened mid-ride.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(101_000L) // 100 s back: outside the default window
        prefs.radarDropTrackWindowSec = 300 // ...widened after the drop
        coordinator.evaluateRadarDrop(101_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun narrowingTheWindowMidEpisodeDoesNotSilenceTheCue() {
        // The positive half of the same sampling rule, and the one that can
        // fail: a drop that qualified keeps qualifying even though the rider
        // has since narrowed the window under it. Asserted rather than left
        // implied, because it is the asymmetry against the on/off toggle - that
        // one IS read per tick, since silencing an unwanted cue is safe and
        // opening one after the fact is not. A rider who wants this episode
        // quiet has the toggle and the park declaration; the slider is not a
        // third route, deliberately.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 300
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(101_000L) // 100 s back: inside the 300 s window at the drop
        prefs.radarDropTrackWindowSec = 30 // ...narrowed after it
        coordinator.evaluateRadarDrop(101_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun aNewRideDropsTheSightingEvenAtTheLongestWindow() {
        // At the default window the sighting-clear is depth: a new ride needs
        // 30 minutes, so yesterday's traffic is already outside 30 s and the
        // window would reject it anyway. At an hour it is the only thing
        // standing between the last vehicle of one ride and a cue on the
        // next, so this is where that clear starts carrying weight.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 3600
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val nextRide = 4_000L + 1_801_000L // one second past the new-ride boundary
        connectAt(nextRide)
        assertEquals(1, trackClearCount)
        disconnectAt(nextRide + 3_000L)
        coordinator.evaluateRadarDrop(
            nextRide + 3_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L,
        )
        assertEquals("yesterday's traffic must not confirm today's drop", 0, clogged("radar_drop_cue"))
    }

    @Test
    fun aLongWindowWidensTheRideWakeLockWithIt() {
        // The cue is driven by delay() timers that deep Doze sleeps through,
        // and this cohort has no BLE wakeups once the radar dies. Leaving the
        // lock on its own 120 s while the cue looks back 10 minutes would
        // confirm a live-ride off-episode and then not protect its timers -
        // which fails only with the screen off, so every bench test passes.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 600
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(300_000L) // 299 s back: outside 120 s, inside the chosen 600 s
        assertEquals(1, wakeLockAcquireCount)
    }

    @Test
    fun aShortWindowDoesNotNarrowTheRideWakeLock() {
        // The other direction: the lock's own 120 s is a floor, not a mirror.
        // At the default 30 s window a drop 60 s after the last vehicle gets no
        // cue, and the walk-away timers still get their lock.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(61_000L) // 60 s back: outside the 30 s window, inside 120 s
        assertEquals(1, wakeLockAcquireCount)
        coordinator.evaluateRadarDrop(61_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun aDropOutsideEvenTheStretchedWindowHoldsNothing() {
        // The upper bracket the widening needs: without it, a mutant that
        // acquires unconditionally once the window is stretched passes, since
        // the sibling above only brackets the DEFAULT window. 601 s against a
        // chosen 600 s.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 600
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(602_000L)
        assertEquals(0, wakeLockAcquireCount)
    }

    @Test
    fun theStretchedWakeLockGoesWithTheCueItServes() {
        // The base 120 s ignores the drop-cue toggle on purpose - it protects
        // the walk-away timers a rider keeps after switching the cue off.
        // Everything past it exists for the cue alone, so with the
        // cue off there is nothing for it to serve: a 299 s-old sighting must
        // hold nothing, exactly as it did before the window was configurable.
        prefs.pausedUntilEpochMs = 0L
        prefs.radarDropTrackWindowSec = 600
        prefs.radarDropTrackFallbackEnabled = false
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 1_000L
        connectAt(500L)
        disconnectAt(300_000L)
        assertEquals(0, wakeLockAcquireCount)
    }

    // ── riding with no radar this ride ───────────────────────────────────────

    /** An eBike ride confirmed from [since] with the radar never up this
     *  session. Ages are literal: 90 s is the grace, 180 s the repeat. */
    private fun rideWithNoRadarFrom(since: Long) {
        prefs.pausedUntilEpochMs = 0L
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        ebikeRiding = true
        ridingSinceMs = since
    }

    private fun tick(t: Long) {
        ebikeAtMs = t - 1_000L
        coordinator.evaluateRadarDrop(t)
    }

    @Test
    fun aRideWithNoRadarIsSilentUntilTheGraceThenWarns() {
        rideWithNoRadarFrom(100_000L)
        tick(100_000L)
        tick(189_999L)
        assertEquals("not before 90 s of riding", 0, clogged("no_radar_cue"))
        tick(190_000L)
        assertEquals(listOf("# no_radar_cue ride_ms=90000 system_locked=false cue_count=1"), clogLines.filter { "no_radar_cue" in it })
        assertEquals("it is not a drop", 0, clogged("radar_drop_cue"))
    }

    @Test
    fun theWarningReachesTheBeeperAsTheRadarLostSound() {
        val cueTags = mutableListOf<String>()
        beeper = AlertBeeper(
            audioManager = RuntimeEnvironment.getApplication()
                .getSystemService(android.media.AudioManager::class.java),
            executor = Executor { it.run() },
            playTrackOverride = { true },
            onCue = { cueTags += it },
        )
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        assertEquals(listOf("radar_drop"), cueTags)
    }

    @Test
    fun theRadarArrivingInsideTheGraceIsSilent() {
        rideWithNoRadarFrom(100_000L)
        tick(130_000L)
        connectAt(140_000L)
        tick(190_000L)
        tick(400_000L)
        assertEquals(0, clogged("no_radar_cue") + clogged("radar_drop_cue"))
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun theRadarArrivingAfterTheWarningGetsOneBackPulse() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        connectAt(200_000L)
        tick(202_000L)
        tick(204_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun theBackPulseSurvivesARadarConnectThatStartsANewRide() {
        // Yesterday's off-episode makes today's first connect a new ride, and
        // that edge resets the drop cue's bookkeeping. It must not take the
        // pulse answering today's warning with it.
        connectAt(1_000L)
        disconnectAt(4_000L)
        val today = 4_000L + 8L * 60L * 60L * 1_000L
        rideWithNoRadarFrom(today)
        tick(today + 90_000L)
        assertEquals(1, clogged("no_radar_cue"))
        connectAt(today + 100_000L)
        tick(today + 102_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aStopLongerThanTheRidingWindowNeitherPulsesNorRestartsTheGrace() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        ebikeRiding = false // a long red light
        tick(250_000L)
        tick(380_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
        ebikeRiding = true
        ridingSinceMs = 400_000L // a fresh confirmation after the stop
        tick(400_000L)
        // Due on cadence (180 s after the first), not 90 s after setting off.
        assertEquals(2, clogged("no_radar_cue"))
    }

    @Test
    fun aRideWithNoRadarWarnsThreeTimesAtMost() {
        rideWithNoRadarFrom(100_000L)
        var t = 190_000L
        repeat(6) {
            tick(t)
            t += 180_000L
        }
        assertEquals(3, clogged("no_radar_cue"))
    }

    @Test
    fun everyWarningReachesTheJournal() {
        rideWithNoRadarFrom(100_000L)
        var t = 190_000L
        repeat(4) {
            tick(t)
            t += 180_000L
        }
        assertEquals(
            listOf(
                "no-radar alert sounded (cue 1, 90 s into the ride, grace 90 s)",
                "no-radar alert sounded (cue 2, 270 s into the ride, grace 90 s)",
                "no-radar alert sounded (cue 3, 450 s into the ride, grace 90 s)",
            ),
            journalLines,
        )
    }

    @Test
    fun theBannerComesUpOnTheTickTheWarningSounds() {
        rideWithNoRadarFrom(100_000L)
        tick(150_000L)
        assertEquals(live, bannerStates.last())
        tick(190_000L)
        assertEquals(noRadar, bannerStates.last())
        connectAt(200_000L)
        assertEquals(live, bannerStates.last())
    }

    @Test
    fun theBannerGoesOnceTheBikeNoLongerShowsTheRide() {
        // Flow gone or the bike switched off without a lock: the banner must
        // not sit over every app for the rest of the new-ride gap.
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        assertEquals(noRadar, bannerStates.last())
        ebikeRiding = false
        tick(250_000L)
        assertEquals(live, bannerStates.last())
    }

    @Test
    fun lockingTheBikeEndsTheRideAndLeavesNoPulseForTomorrow() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        ebike = LiveDataSnapshot(systemLocked = true)
        tick(300_000L)
        assertEquals(live, bannerStates.last())
        val tomorrow = 300_000L + 8L * 60L * 60L * 1_000L
        connectAt(tomorrow)
        tick(tomorrow + 2_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aLongSpellWithoutRidingEndsTheRideWithoutALock() {
        // No lock reading at all: the new-ride gap ends it instead.
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        ebikeRiding = false
        tick(190_000L + 1_800_000L)
        assertEquals(live, bannerStates.last())
        connectAt(190_000L + 2_100_000L)
        tick(190_000L + 2_102_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aRadarConnectingJustInsideTheGapGetsTheBackPulse() {
        // The connect lands half a second before the gap runs out and the
        // next tick after it: the ride ends on that tick, and the pulse is
        // still owed.
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        ebikeRiding = false
        tick(190_000L + 1_799_000L)
        connectAt(190_000L + 1_799_500L)
        tick(190_000L + 1_802_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aRadarConnectingLongAfterTheRideGetsNoPulse() {
        // No tick ran between the gap running out and a connect hours later
        // (the phone asleep): that connect is a new ride's, not this one's.
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        ebikeRiding = false
        val later = 190_000L + 1_800_000L + 3L * 60L * 60L * 1_000L
        connectAt(later)
        tick(later + 2_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aRadarConnectingAtTheGapGetsNoPulse() {
        // The other side of the boundary: exactly at the gap is too late.
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        ebikeRiding = false
        tick(190_000L + 1_799_000L)
        connectAt(190_000L + 1_800_000L)
        tick(190_000L + 1_802_000L)
        assertEquals(0, clogged("radar_reconnect_cue"))
    }

    @Test
    fun aParkedTapDoesNotSilenceTheNextRideWithoutTheRadar() {
        // Ride with the radar, tap "I've parked", ride again later with the
        // radar left off: the tap ended the first ride, not this one.
        hasEBike = true
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        now = 20_000L
        coordinator.markRideEndedByRider()
        ebikeRiding = false
        tick(60_000L)
        val today = 8L * 60L * 60L * 1_000L
        rideWithNoRadarFrom(today)
        tick(today)
        tick(today + 89_999L)
        assertEquals(0, clogged("no_radar_cue"))
        tick(today + 90_000L)
        assertEquals(1, clogged("no_radar_cue"))
    }

    @Test
    fun aParkedTapDuringTheRunItEndedStillHolds() {
        // A riding run that began before the tap is the ride the tap ended.
        rideWithNoRadarFrom(100_000L)
        now = 150_000L
        coordinator.markRideEndedByRider()
        tick(150_000L)
        tick(400_000L)
        assertEquals(0, clogged("no_radar_cue"))
    }

    @Test
    fun aShortLockThenRidingOnWaitsTheGraceAgain() {
        // The riding run outlives a short lock, so without the park date the
        // ride would start 90 s in the past and cue at once.
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        assertEquals(1, clogged("no_radar_cue"))
        ebike = LiveDataSnapshot(systemLocked = true)
        tick(200_000L)
        ebike = LiveDataSnapshot(systemLocked = false)
        tick(210_000L)
        tick(289_999L)
        assertEquals(1, clogged("no_radar_cue"))
        tick(290_000L)
        assertEquals(2, clogged("no_radar_cue"))
    }

    @Test
    fun aDropWhileWheelingOutStaysOnTheDropPath() {
        // The radar was up 120 s before the ride was dated: it joined this
        // ride, so this is a drop, not a radar left off.
        connectAt(50_000L)
        disconnectAt(80_000L)
        rideWithNoRadarFrom(200_000L)
        tick(200_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(0, clogged("no_radar_cue"))
    }

    @Test
    fun aRadarUpBeforeTheRidingWindowIsNoRadarThisRide() {
        // One millisecond earlier than the sibling's window edge.
        connectAt(50_000L)
        disconnectAt(80_000L)
        rideWithNoRadarFrom(200_001L)
        tick(200_001L)
        assertEquals(0, clogged("radar_drop_cue") + clogged("no_radar_cue"))
        tick(290_001L)
        assertEquals(1, clogged("no_radar_cue"))
    }

    @Test
    fun aStaleEBikeSnapshotHoldsTheWarning() {
        // Flow quiet for 30 s mid-ride: the bike no longer says the rider is
        // on it.
        rideWithNoRadarFrom(100_000L)
        tick(100_000L)
        ebikeAtMs = 190_000L - 30_000L
        coordinator.evaluateRadarDrop(190_000L)
        assertEquals(0, clogged("no_radar_cue"))
        ebikeAtMs = 192_000L - 29_999L
        coordinator.evaluateRadarDrop(192_000L)
        assertEquals(1, clogged("no_radar_cue"))
    }

    @Test
    fun theGraceOutlastsALongReconnectPause() {
        // A 120 s reconnect cap sleeps up to 144 s; 30 s more for the connect.
        prefs.radarLongOfflineCapSec = 120
        rideWithNoRadarFrom(100_000L)
        tick(273_999L)
        assertEquals(0, clogged("no_radar_cue"))
        tick(274_000L)
        assertEquals(1, clogged("no_radar_cue"))
    }

    @Test
    fun theGraceStaysAt90SecondsUpToA50SecondReconnectPause() {
        assertEquals(90_000L, RadarLinkCoordinator.noRadarGraceMs(30))
        assertEquals(90_000L, RadarLinkCoordinator.noRadarGraceMs(50))
        assertEquals(91_200L, RadarLinkCoordinator.noRadarGraceMs(51))
    }

    @Test
    fun aRiderWithNoRadarPairedGetsNoWarning() {
        // No radar to ask about, so no warning and no banner.
        radarPaired = false
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        tick(400_000L)
        assertEquals(0, clogged("no_radar_cue"))
        assertTrue(bannerStates.isNotEmpty())
        assertTrue(bannerStates.all { it == live })
        assertFalse(coordinator.needsFastTick())
    }

    @Test
    fun aFailedConnectAttemptDuringTheGraceIsNotTheRadarBeingUp() {
        rideWithNoRadarFrom(100_000L)
        disconnectAt(130_000L) // an attempt that never connected
        tick(190_000L)
        assertEquals(1, clogged("no_radar_cue"))
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun aDropAfterTheRadarWasUpThisRideStaysOnTheDropPath() {
        rideWithNoRadarFrom(100_000L)
        tick(105_000L)
        connectAt(110_000L)
        disconnectAt(200_000L)
        tick(259_999L)
        assertEquals(0, clogged("radar_drop_cue"))
        tick(260_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(0, clogged("no_radar_cue"))
    }

    @Test
    fun aRadarDeadSinceATenMinuteStopIsStillThisRidesDrop() {
        // The radar was up earlier this ride and died at the stop, so the
        // cue comes as the rider sets off: no 90 s grace for a ride without
        // the radar.
        rideWithNoRadarFrom(100_000L)
        tick(105_000L)
        connectAt(110_000L)
        tick(190_000L)
        ebikeRiding = false
        disconnectAt(200_000L)
        for (t in 230_000L..770_000L step 30_000L) tick(t)
        assertEquals("silent while stopped", 0, clogged("radar_drop_cue"))
        ebikeRiding = true
        ridingSinceMs = 790_000L // ten minutes after the last ridden tick
        tick(790_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(0, clogged("no_radar_cue"))
    }

    @Test
    fun switchingTheWarningOffSilencesItAndYesterdaysDropToo() {
        prefs.noRadarRideWarningEnabled = false
        connectAt(1_000L)
        disconnectAt(4_000L)
        val today = 4_000L + 8L * 60L * 60L * 1_000L
        rideWithNoRadarFrom(today)
        var t = today
        repeat(4) {
            tick(t)
            t += 180_000L
        }
        assertEquals(0, clogged("no_radar_cue") + clogged("radar_drop_cue"))
        assertTrue(bannerStates.isNotEmpty())
        assertTrue(bannerStates.all { it == live })
    }

    @Test
    fun switchingTheWarningOffMidRideTakesTheBannerAndTheRepeats() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        tick(192_000L)
        assertEquals(noRadar, bannerStates.last())
        prefs.noRadarRideWarningEnabled = false
        tick(194_000L)
        assertEquals(live, bannerStates.last())
        tick(400_000L)
        assertEquals(1, clogged("no_radar_cue"))
    }

    @Test
    fun aPauseSilencesTheWarning() {
        rideWithNoRadarFrom(100_000L)
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        tick(190_000L)
        tick(192_000L)
        assertEquals(0, clogged("no_radar_cue"))
        assertTrue(bannerStates.all { it == live })
    }

    @Test
    fun aRiderWithNoEBikeGetsNoWarning() {
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        ridingSinceMs = 100_000L
        tick(190_000L)
        tick(400_000L)
        assertEquals(0, clogged("no_radar_cue"))
        // No ride is dated without a live eBike, so nothing else changes either.
        assertTrue(bannerStates.isNotEmpty())
        assertTrue(bannerStates.all { it == live })
        assertFalse(coordinator.needsFastTick())
    }

    @Test
    fun aBikeAwakeButNotRiddenGetsNoWarning() {
        rideWithNoRadarFrom(100_000L)
        ebikeRiding = false
        tick(190_000L)
        tick(400_000L)
        assertEquals(0, clogged("no_radar_cue"))
    }

    @Test
    fun theTickRunsFastOnlyWhileARideHasNoRadar() {
        assertFalse(coordinator.needsFastTick())
        rideWithNoRadarFrom(100_000L)
        tick(100_000L)
        assertTrue(coordinator.needsFastTick())
        connectAt(110_000L)
        assertFalse(coordinator.needsFastTick())
    }

    @Test
    fun theFastTickEndsWithTheRide() {
        rideWithNoRadarFrom(100_000L)
        tick(100_000L)
        assertTrue(coordinator.needsFastTick())
        ebike = LiveDataSnapshot(systemLocked = true)
        tick(110_000L)
        assertFalse("a lock ends it", coordinator.needsFastTick())
        ebike = LiveDataSnapshot(systemLocked = false)
        tick(120_000L)
        assertTrue(coordinator.needsFastTick())
        ebikeRiding = false
        tick(120_000L + 1_800_000L)
        assertFalse("so does the new-ride gap", coordinator.needsFastTick())
    }

    @Test
    fun theFastTickRunsWhileTheRadarIsDown() {
        connectAt(1_000L)
        assertFalse(coordinator.needsFastTick())
        disconnectAt(4_000L)
        assertTrue(coordinator.needsFastTick())
    }

    @Test
    fun aRideFirstSeenAfterASleepLongerThanTheGapStartsAfresh() {
        // No tick ran between yesterday's last ridden tick and today's ride
        // already being confirmed: yesterday's ride and its spent cues must
        // not carry over.
        rideWithNoRadarFrom(100_000L)
        var t = 190_000L
        repeat(3) {
            tick(t)
            t += 180_000L
        }
        assertEquals(3, clogged("no_radar_cue"))
        val today = 8L * 60L * 60L * 1_000L
        ridingSinceMs = today
        tick(today)
        tick(today + 89_999L)
        assertEquals(3, clogged("no_radar_cue"))
        tick(today + 90_000L)
        assertEquals(4, clogged("no_radar_cue"))
    }

    @Test
    fun theFastTickNeedsTheWarningSwitchedOn() {
        rideWithNoRadarFrom(100_000L)
        tick(100_000L)
        prefs.noRadarRideWarningEnabled = false
        assertFalse(coordinator.needsFastTick())
    }

    @Test
    fun aRadarConnectedSinceBeforeTheRideNeverWarns() {
        // The ordinary morning: radar on at home, minutes of wheeling out and
        // fitting kit, then riding, with the link up throughout. Its last
        // connect is far older than the riding window before the ride.
        connectAt(1_000L)
        rideWithNoRadarFrom(300_000L)
        tick(300_000L)
        tick(390_000L)
        tick(570_000L)
        assertEquals(0, clogged("no_radar_cue") + clogged("radar_drop_cue"))
        assertTrue(bannerStates.isNotEmpty())
        assertTrue(bannerStates.none { it == noRadar })
        assertFalse(coordinator.needsFastTick())
    }

    @Test
    fun aPauseTakesTheBannerDown() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        assertEquals(noRadar, bannerStates.last())
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        tick(192_000L)
        assertEquals(live, bannerStates.last())
        tick(370_000L)
        assertEquals("no repeat while paused", 1, clogged("no_radar_cue"))
    }

    @Test
    fun theRepeatWaitsThreeMinutes() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        tick(369_999L)
        assertEquals(1, clogged("no_radar_cue"))
        tick(370_000L)
        assertEquals(2, clogged("no_radar_cue"))
    }

    @Test
    fun theBannerStaysAfterTheLastWarning() {
        rideWithNoRadarFrom(100_000L)
        var t = 190_000L
        repeat(3) {
            tick(t)
            t += 180_000L
        }
        tick(700_000L)
        assertEquals(3, clogged("no_radar_cue"))
        assertEquals(noRadar, bannerStates.last())
    }

    @Test
    fun theJournalKeepsTheGraceTheFirstCueWaited() {
        // The rider lowers the reconnect interval after the first cue: the
        // later lines still name the wait that applied.
        prefs.radarLongOfflineCapSec = 120
        rideWithNoRadarFrom(100_000L)
        tick(274_000L)
        prefs.radarLongOfflineCapSec = 30
        tick(454_000L)
        assertEquals(
            listOf(
                "no-radar alert sounded (cue 1, 174 s into the ride, grace 174 s)",
                "no-radar alert sounded (cue 2, 354 s into the ride, grace 174 s)",
            ),
            journalLines,
        )
    }

    @Test
    fun anOnTimeCueNeverReadsAsEarlierThanItsGrace() {
        // A 51 s pause gives a 91.2 s grace, shown as 92 s. Rounded down, the
        // cue on time at 91.2 s would read as 91 s into the ride.
        prefs.radarLongOfflineCapSec = 51
        rideWithNoRadarFrom(100_000L)
        tick(191_199L)
        tick(191_200L)
        assertEquals(listOf("no-radar alert sounded (cue 1, 92 s into the ride, grace 92 s)"), journalLines)
    }

    @Test
    fun theGraceRoundsUpToTheSecond() {
        assertEquals(90, RadarLinkCoordinator.noRadarGraceSec(30))
        assertEquals(92, RadarLinkCoordinator.noRadarGraceSec(51))
        assertEquals(174, RadarLinkCoordinator.noRadarGraceSec(120))
    }

    @Test
    fun switchingTheWarningOffLeavesAMidRideDropCue() {
        prefs.noRadarRideWarningEnabled = false
        rideWithNoRadarFrom(100_000L)
        tick(105_000L)
        connectAt(110_000L)
        disconnectAt(200_000L)
        tick(259_999L)
        assertEquals(0, clogged("radar_drop_cue"))
        tick(260_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(unlocked, bannerStates.last())
    }

    @Test
    fun switchingTheWarningOffLeavesARadarOnlyDropCue() {
        prefs.noRadarRideWarningEnabled = false
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(15_000L)
        assertEquals(plain, bannerStates.last())
        coordinator.evaluateRadarDrop(65_000L)
        assertEquals(1, clogged("radar_drop_cue"))
    }

    @Test
    fun noRadarPairedLeavesAMidRideDropCue() {
        radarPaired = false
        rideWithNoRadarFrom(100_000L)
        tick(105_000L)
        connectAt(110_000L)
        disconnectAt(200_000L)
        tick(260_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(unlocked, bannerStates.last())
    }

    @Test
    fun aRadarThatDiedBeforeALockGetsTheNoRadarWarningAfterIt() {
        // Deliberate: a lock ends the ride, so riding on with the radar still
        // dead is a ride without it. It waits the grace and is capped, and the
        // switch silences it, where the drop cue would have repeated at once.
        rideWithNoRadarFrom(100_000L)
        connectAt(110_000L)
        disconnectAt(200_000L)
        tick(260_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        ebike = LiveDataSnapshot(systemLocked = true)
        tick(300_000L)
        tick(600_000L)
        ebike = LiveDataSnapshot(systemLocked = false)
        tick(602_000L)
        tick(689_999L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(0, clogged("no_radar_cue"))
        tick(690_000L)
        assertEquals(1, clogged("no_radar_cue"))
        assertEquals(noRadar, bannerStates.last())
    }

    @Test
    fun theSwitchSilencesARadarThatDiedBeforeALock() {
        // The after-a-lock half of the switch: off, the dead radar is silent
        // once the rider rides on, where the drop cue would have repeated.
        rideWithNoRadarFrom(100_000L)
        connectAt(110_000L)
        disconnectAt(200_000L)
        tick(260_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        prefs.noRadarRideWarningEnabled = false
        ebike = LiveDataSnapshot(systemLocked = true)
        tick(300_000L)
        tick(600_000L)
        ebike = LiveDataSnapshot(systemLocked = false)
        var t = 602_000L
        repeat(6) {
            tick(t)
            t += 180_000L
        }
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(0, clogged("no_radar_cue"))
        assertEquals(live, bannerStates.last())
    }

    // ── a radar that opens its link and never streams ────────────────────────
    //
    // The calls a radar failing its handshake on every attempt produces: the
    // link opens at service discovery, and closes about two seconds later
    // with no frame in between. Attempts here run every 3 s, ticks land while
    // the link is open, which is when a wrong reading of it does damage.

    private fun failingAttempts(from: Long, until: Long, eachTick: (Long) -> Unit = { tick(it) }) {
        var t = from
        while (t < until) {
            now = t
            coordinator.markLinkOpen(RADAR)
            eachTick(t + 1_000L)
            disconnectAt(t + 2_000L)
            t += 3_000L
        }
    }

    @Test
    fun linkOpenLeavesTheEpisodeAlone() {
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = snap()
        val counts = listOf(wakeTickCount, wakeLockAcquireCount, wakeLockReleaseCount, snoozeCancelCount, dashcamBackoffClearCount, alarmStopCount)
        failingAttempts(from = 10_000L, until = 40_000L) { }
        val after = snap()
        // The connecting stretch is the only other field: the home card's
        // advice reads it, and no alert does.
        assertEquals(before.copy(radarLinkClosedAtMs = 39_000L, connectingSinceMs = 10_000L), after)
        assertEquals(counts, listOf(wakeTickCount, wakeLockAcquireCount, wakeLockReleaseCount, snoozeCancelCount, dashcamBackoffClearCount, alarmStopCount))
        assertEquals(0, clogged("state=IDLE"))
        disconnectAt(45_000L) // an attempt that never opened the link
        assertEquals(39_000L, snap().radarLinkClosedAtMs)
    }

    @Test
    fun aFailingRadarUndoesNothingTheRiderDid() {
        // A fired and dismissed walk-away alarm and an "I've parked" tap: each
        // attempt opening the link must leave all of it as it was.
        val off = armForFire()
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(1, postWalkAwayCount)
        coordinator.markWalkAwayDismissed(snoozed = false)
        now = fireAt + 1_000L
        coordinator.markRideEndedByRider()
        val before = snap()
        fun effects() = listOf(
            cancelWalkAwayCount,
            alarmStopCount,
            forgotToLockCancelCount,
            snoozeCancelCount,
            trackClearCount,
            dashcamBackoffClearCount,
            wakeLockReleaseCount,
            bannerStates.size,
        )
        val counts = effects()
        failingAttempts(from = fireAt + 3_000L, until = fireAt + 108_000L) { }
        assertEquals(before.copy(radarLinkClosedAtMs = fireAt + 107_000L, connectingSinceMs = fireAt + 3_000L), snap())
        assertEquals(counts, effects())
    }

    @Test
    fun theParkedTapStillSilencesTheDropCueThroughAnAbortLoop() {
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.markRideEndedByRider()
        failingAttempts(from = 6_000L, until = 600_000L) { coordinator.evaluateRadarDrop(it) }
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun aStreamAfterAnAbortLoopLongerThanTheGapIsANewRide() {
        // The loop is the radar being down, so the new-ride gap runs from the
        // drop, not from the last failing attempt.
        connectAt(1_000L)
        disconnectAt(4_000L)
        failingAttempts(from = 10_000L, until = 1_804_000L) { }
        connectAt(1_806_000L)
        assertTrue(snap().newRideAtConnect)
        assertEquals(1, trackClearCount)
    }

    @Test
    fun anAbortLoopAfterADropStillCuesOnTime() {
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        failingAttempts(from = 6_000L, until = 60_000L) {
            tick(it)
            assertTrue("fast ticks while a failing attempt holds the link", coordinator.needsFastTick())
        }
        tick(63_999L)
        assertEquals(0, clogged("radar_drop_cue"))
        tick(64_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        failingAttempts(from = 66_000L, until = 300_000L)
        assertEquals("on cadence through the loop", 2, clogged("radar_drop_cue"))
        assertEquals("no false 'back' while it keeps failing", 0, clogged("radar_reconnect_cue"))
        assertEquals(unlocked, bannerStates.last())
        // Its first frame is the radar coming back.
        connectAt(301_000L)
        tick(302_000L)
        assertEquals(1, clogged("radar_reconnect_cue"))
    }

    @Test
    fun anAbortLoopDuringARideIsARideWithoutTheRadar() {
        rideWithNoRadarFrom(100_000L)
        failingAttempts(from = 105_000L, until = 188_000L)
        tick(189_999L)
        assertEquals(0, clogged("no_radar_cue"))
        tick(190_000L)
        assertEquals(1, clogged("no_radar_cue"))
        failingAttempts(from = 191_000L, until = 1_000_000L)
        assertEquals("the cap holds through the loop", 3, clogged("no_radar_cue"))
        assertEquals(0, clogged("radar_drop_cue"))
    }

    @Test
    fun aRadarOnlyLatchSurvivesAnAbortLoop() {
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        failingAttempts(from = 6_000L, until = 12L * 60_000L) { coordinator.evaluateRadarDrop(it) }
        assertEquals(3, clogged("radar_drop_cue"))
    }

    @Test
    fun aFailingAttemptDoesNotHoldOffTheWalkAwayAlarm() {
        val off = armForFire()
        now = off + 30_000L
        coordinator.markLinkOpen(RADAR)
        val fireAt = off + 31_000L
        answeredMs = fireAt - 1_000L
        coordinator.evaluateWalkAway(fireAt)
        assertEquals(1, postWalkAwayCount)
    }

    @Test
    fun anAbortingRadarKeepsReadingConnecting() {
        connectAt(1_000L)
        disconnectAt(4_000L)
        failingAttempts(from = 10_000L, until = 13_000L) { }
        // The off-episode began at 4 s; the link last closed at 12 s.
        assertTrue(RadarLinkStatus.isConnecting(snap(), 16_999L))
        assertFalse(RadarLinkStatus.isConnecting(snap(), 17_000L))
    }

    // ── snooze re-arm helper ─────────────────────────────────────────────────

    @Test
    fun silencingTheDismountAlarmAndItsReArmBothReachTheJournal() {
        // Same class as the ride-end declaration: the rider silences a safety
        // cue and, without this, only logcat said so - nothing on a release
        // build.
        armForFire()
        val before = journalLines.size
        coordinator.markWalkAwayDismissed(snoozed = true)
        coordinator.clearWalkAwayDismissalForReArm()
        assertEquals(
            listOf("walk-away alarm snoozed by rider", "walk-away snooze over, alarm re-armed"),
            journalLines.drop(before),
        )
    }

    @Test
    fun aSnoozeIsDistinguishableFromADismissalAtTheMomentItHappens() {
        // The re-arm line cannot carry this on its own: a reconnect inside the
        // snooze window cancels the job that writes it, and a later dismissal
        // cancels it too, so a snooze would read back afterwards as a
        // dismissal nobody took back. The two are the same state change and
        // must stay so; only the record distinguishes them.
        ebike = null
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        coordinator.markWalkAwayDismissed(snoozed = true)
        connectAt(20_000L) // radar back inside the window: no re-arm line follows
        assertEquals(listOf("walk-away alarm snoozed by rider"), journalLines.drop(before))
    }

    @Test
    fun theAlertSoundingReachesTheJournalAndNotOnlyTheCaptureLog() {
        // Without this the app records a rider silencing the alert and never
        // the alert itself, so a report reads as the rider silencing nothing.
        // The capture line beside it is written after the link teardown has
        // closed the writer, which is every install bar a transcript session.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        coordinator.evaluateRadarDrop(4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L)
        assertEquals(1, clogged("radar_drop_cue"))
        assertEquals(listOf("dead-radar alert sounded (cue 1)"), journalLines.drop(before))
    }

    @Test
    fun onlyTheFirstCueOfAnEpisodeReachesTheJournal() {
        // The live-eBike path never caps, so it re-fires every cadence for as
        // long as the bike says unlocked - a bike parked in range with the
        // radar off writes a line every three minutes indefinitely, filling
        // the journal's trim in about a day and taking the ride a report is
        // about with it. That the alert fired, and when, is what a report
        // needs; the repeats are the capture log's job.
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(5) {
            ebikeAtMs = t - 1_000L
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals("five cues sounded", 5, clogged("radar_drop_cue"))
        assertEquals(listOf("dead-radar alert sounded (cue 1)"), journalLines.drop(before))
    }

    @Test
    fun everyCueOfACappedEpisodeReachesTheJournal() {
        // The other cohort, and the opposite answer. A range-only rider's cue
        // is bounded at MAX_LATCH_ONLY_CUES by construction, so it cannot flood
        // - and whether a stop ran that cap to completion is the diagnostic the
        // cap was added from, which matters more now the window is a rider
        // setting with nothing measured past 45 s.
        prefs.pausedUntilEpochMs = 0L
        ebike = null
        hasEBike = false
        lastRidingMs = null
        lastTrackMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        var t = 4_000L + RadarLinkCoordinator.RADAR_DROP_THRESHOLD_MS + 1_000L
        repeat(5) {
            coordinator.evaluateRadarDrop(t)
            t += RadarLinkCoordinator.RADAR_DROP_CUE_INTERVAL_MS
        }
        assertEquals("the cap holds the cue at three", 3, clogged("radar_drop_cue"))
        assertEquals(
            listOf(
                "dead-radar alert sounded (cue 1)",
                "dead-radar alert sounded (cue 2)",
                "dead-radar alert sounded (cue 3)",
            ),
            journalLines.drop(before),
        )
    }

    private fun heldBack() = journalLines.filter { it.startsWith("dead-radar alert held back") }

    /** The radar off for the alert's minute and more, at the service's cadence. */
    private fun downFrom(off: Long) {
        for (t in off + 2_000L..off + 120_000L step 2_000L) coordinator.evaluateRadarDrop(t)
    }

    /** An ordinary ride's end is one of these too, so it is one line a drop. */
    @Test
    fun anAlertHeldBackJournalsWhyOncePerDrop() {
        prefs.pausedUntilEpochMs = 0L
        // No eBike, and no riding just before the drop.
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(63_999L)
        assertEquals("not due yet", emptyList<String>(), heldBack())
        downFrom(4_000L)
        assertEquals(listOf("dead-radar alert held back: riding not confirmed"), heldBack())

        connectAt(200_000L)
        lastRidingMs = 203_000L
        disconnectAt(204_000L)
        coordinator.markRideEndedByRider()
        downFrom(204_000L)

        connectAt(400_000L)
        ebike = LiveDataSnapshot(systemLocked = true)
        ebikeAtMs = 404_000L
        disconnectAt(404_000L)
        downFrom(404_000L)
        assertEquals(
            listOf(
                "dead-radar alert held back: riding not confirmed",
                "dead-radar alert held back: the rider ended the ride",
                "dead-radar alert held back: the eBike read locked",
            ),
            heldBack(),
        )
    }

    /** The bike is locked only after the rider has said the ride is over. */
    @Test
    fun aRideTheRiderEndedAndThenLockedIsHeldBackByWhatTheRiderSaid() {
        prefs.pausedUntilEpochMs = 0L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.markRideEndedByRider()
        ebike = LiveDataSnapshot(systemLocked = true)
        ebikeAtMs = 20_000L
        downFrom(4_000L)
        assertEquals(listOf("dead-radar alert held back: the rider ended the ride"), heldBack())
    }

    /** Once a drop, and it leaves the reason that holds after the pause its
     *  own line. It names no alert, since none may have been due. */
    @Test
    fun aPauseWithTheRadarOffIsJournalledOncePerDrop() {
        fun lines() = journalLines.filter { it.startsWith("alerts paused") || it.startsWith("dead-radar alert") }
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(63_999L)
        assertEquals("not a minute off yet", emptyList<String>(), lines())
        downFrom(4_000L)
        val paused = "alerts paused with the radar off"
        assertEquals(listOf(paused), lines())
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(126_000L)
        val first = listOf(paused, "dead-radar alert held back: riding not confirmed")
        assertEquals(first, lines())

        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        coordinator.evaluateRadarDrop(128_000L)
        assertEquals("the same drop", first, lines())
        connectAt(200_000L)
        lastRidingMs = 203_000L
        disconnectAt(204_000L)
        prefs.pausedUntilEpochMs = 0L
        coordinator.evaluateRadarDrop(265_000L)
        prefs.pausedUntilEpochMs = Long.MAX_VALUE
        downFrom(264_000L)
        assertEquals("a pause after the alert", first + "dead-radar alert sounded (cue 1)" + paused, lines())
    }

    /** A ride without the radar comes between two looks at the same drop. */
    @Test
    fun aRideWithNoRadarAfterADropDoesNotJournalItsHeldAlertAgain() {
        prefs.pausedUntilEpochMs = 0L
        ebikeRiding = false
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        tick(65_000L)
        assertEquals(1, heldBack().size)
        val today = 8L * 60L * 60L * 1_000L
        rideWithNoRadarFrom(today)
        tick(today)
        ebike = LiveDataSnapshot(systemLocked = true)
        tick(today + 60_000L)
        tick(today + 62_000L)
        assertEquals(1, heldBack().size)
    }

    /** A beeper on the phone's own audio mode, playing every cue inline. */
    private fun audibleBeeper(cueTags: MutableList<String>): AudioManager {
        val audio = app.getSystemService(AudioManager::class.java)
        beeper = AlertBeeper(audioManager = audio, executor = Executor { it.run() }, playTrackOverride = { true }, onCue = { cueTags += it })
        return audio
    }

    @Test
    fun aDeadRadarAlertACallKeptSilentIsNotJournalledAsSounded() {
        val cueTags = mutableListOf<String>()
        val audio = audibleBeeper(cueTags)
        prefs.pausedUntilEpochMs = 0L
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        audio.mode = AudioManager.MODE_IN_CALL
        coordinator.evaluateRadarDrop(65_000L)
        audio.mode = AudioManager.MODE_NORMAL
        coordinator.evaluateRadarDrop(245_000L)
        assertEquals("only the second one sounded", listOf("radar_drop"), cueTags)
        assertEquals(
            listOf("dead-radar alert kept silent by a call (cue 1)", "dead-radar alert sounded (cue 2)"),
            journalLines.drop(before),
        )
    }

    /** The eBike's path logs no other repeat, so without it the log would say
     *  the rider never heard one. */
    @Test
    fun theFirstDeadRadarAlertToSoundAfterACallIsJournalledForAnEBikeRiderToo() {
        val cueTags = mutableListOf<String>()
        val audio = audibleBeeper(cueTags)
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        audio.mode = AudioManager.MODE_IN_CALL
        tick(65_000L)
        tick(245_000L)
        audio.mode = AudioManager.MODE_NORMAL
        tick(425_000L)
        tick(605_000L)
        assertEquals("the last two sounded", listOf("radar_drop", "radar_drop"), cueTags)
        val first = listOf("dead-radar alert kept silent by a call (cue 1)", "dead-radar alert sounded (cue 3)")
        assertEquals(first, journalLines.drop(before))

        connectAt(700_000L)
        disconnectAt(704_000L)
        tick(765_000L)
        assertEquals("the next drop has its own", first + "dead-radar alert sounded (cue 1)", journalLines.drop(before))
    }

    /** One line for each that says the alert sounded. The beeper reports after
     *  the tick has gone on, on a thread of its own. */
    @Test
    fun anAlertThatCannotPlayIsJournalledForEachLineThatSaysItSounded() {
        prefs.pausedUntilEpochMs = 0L
        connectAt(1_000L)
        lastRidingMs = 3_000L
        disconnectAt(4_000L)
        val before = journalLines.size
        for (t in listOf(65_000L, 245_000L)) {
            tick(t)
            coordinator.onRadarLostCueFailed()
        }
        assertEquals(
            listOf(
                "dead-radar alert sounded (cue 1)",
                "dead-radar alert could not play (cue 1)",
                "dead-radar alert sounded (cue 2)",
                "dead-radar alert could not play (cue 2)",
            ),
            journalLines.drop(before),
        )
    }

    /** The eBike's path logs one alert a drop, and one that failed is not the
     *  one the rider heard. */
    @Test
    fun theAlertAfterOneThatCouldNotPlayIsJournalledForAnEBikeRider() {
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        connectAt(1_000L)
        disconnectAt(4_000L)
        val before = journalLines.size
        tick(65_000L)
        coordinator.onRadarLostCueFailed()
        tick(245_000L)
        tick(425_000L)
        assertEquals(
            listOf("dead-radar alert sounded (cue 1)", "dead-radar alert could not play (cue 1)", "dead-radar alert sounded (cue 2)"),
            journalLines.drop(before),
        )
    }

    /** An eBike's alert repeats for as long as the bike reads unlocked. The
     *  beeper here reports before the tick's own line is written, as its
     *  thread can. */
    @Test
    fun aPhoneThatCanPlayNothingJournalsTwoOfAnEBikesAlertsADrop() {
        beeper = AlertBeeper(
            audioManager = app.getSystemService(AudioManager::class.java),
            executor = Executor { it.run() },
            playTrackOverride = { false },
            onCue = { if (it == AlertBeeper.RADAR_LOST_FAILED) coordinator.onRadarLostCueFailed() },
        )
        prefs.pausedUntilEpochMs = 0L
        ebike = LiveDataSnapshot(systemLocked = false)
        for (drop in listOf(4_000L, 1_004_000L)) {
            connectAt(drop - 3_000L)
            disconnectAt(drop)
            val before = journalLines.size
            for (cue in 0..3) tick(drop + 61_000L + cue * 180_000L)
            assertEquals(
                listOf(
                    "dead-radar alert could not play (cue 1)",
                    "dead-radar alert sounded (cue 1)",
                    "dead-radar alert could not play (cue 2)",
                    "dead-radar alert sounded (cue 2)",
                ),
                journalLines.drop(before),
            )
        }
    }

    @Test
    fun aNoRadarAlertThatCannotPlayIsJournalledAsItsOwn() {
        rideWithNoRadarFrom(100_000L)
        tick(190_000L)
        coordinator.onRadarLostCueFailed()
        assertEquals(
            listOf("no-radar alert sounded (cue 1, 90 s into the ride, grace 90 s)", "no-radar alert could not play (cue 1)"),
            journalLines,
        )
    }

    /** The phone's audio, whose mode only the beeper can read. */
    @Implements(AudioManager::class)
    class ModeOnlyTheBeeperReads : ShadowAudioManager() {
        @Implementation
        public override fun getMode(): Int {
            if (inTheBeeper) return AudioManager.MODE_NORMAL
            cuesAtEachAsk += handedOver.size
            throw IllegalStateException("no audio service")
        }
    }

    /** The coordinator asks for the log's line alone. */
    @Test
    @Config(shadows = [ModeOnlyTheBeeperReads::class])
    fun aCallCheckThatThrowsNeitherHoldsTheDeadRadarAlertNorEndsTheTick() {
        handedOver.clear()
        cuesAtEachAsk.clear()
        beeper = AlertBeeper(
            audioManager = app.getSystemService(AudioManager::class.java),
            executor = Executor {
                inTheBeeper = true
                it.run()
                inTheBeeper = false
            },
            playTrackOverride = { true },
            onCue = { handedOver += it },
        )
        prefs.pausedUntilEpochMs = 0L
        lastRidingMs = 3_000L
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.evaluateRadarDrop(65_000L)
        assertEquals(listOf("radar_drop"), handedOver)
        assertEquals("the alert goes first", listOf(1), cuesAtEachAsk)
        assertEquals("the tick went on", 1, clogged("radar_drop_cue"))
        assertEquals("dead-radar alert sounded (cue 1)", journalLines.last())
    }

    @Test
    fun aNoRadarAlertACallKeptSilentIsNotJournalledAsSounded() {
        val cueTags = mutableListOf<String>()
        val audio = audibleBeeper(cueTags)
        rideWithNoRadarFrom(100_000L)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        tick(190_000L)
        audio.mode = AudioManager.MODE_NORMAL
        tick(370_000L)
        assertEquals("only the second one sounded", listOf("radar_drop"), cueTags)
        assertEquals(
            listOf(
                "no-radar alert kept silent by a call (cue 1, 90 s into the ride, grace 90 s)",
                "no-radar alert sounded (cue 2, 270 s into the ride, grace 90 s)",
            ),
            journalLines,
        )
    }

    @Test
    fun clearWalkAwayDismissalForReArmResetsBothGates() {
        ebike = null
        connectAt(1_000L)
        disconnectAt(4_000L)
        coordinator.markWalkAwayDismissed(snoozed = false)
        assertTrue(snap().walkAwayDismissed)
        coordinator.clearWalkAwayDismissalForReArm()
        assertFalse(snap().walkAwayDismissed)
        assertNull(snap().lastWalkAwayFireMs)
    }

    private companion object {
        const val RADAR = "AA:AA:AA:AA:AA:01"

        // [ModeOnlyTheBeeperReads]'s: whether the beeper is the one asking, the
        // cues it has played, and how many it had at each ask by another.
        var inTheBeeper = false
        val handedOver = mutableListOf<String>()
        val cuesAtEachAsk = mutableListOf<Int>()
    }
}
