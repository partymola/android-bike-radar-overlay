// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothProfile
import android.media.AudioManager
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** The tail light's failure report: when its tone and notification are held,
 *  alert once per fault per ride, and stand down. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkTailLightReportTest : RadarLinkTailLightHarness() {

    /** The journal's record of each failure report that alerted in full. */
    private fun alertedLines() = journal.toList().filter { it.startsWith("radar light ") && it.endsWith(" alerted") }

    private val alertedLine = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) alerted""")

    // ── the failure tone waits for the audio to be free ─────────────────────────

    private val main get() = shadowOf(android.os.Looper.getMainLooper())

    @Test fun theFailToneWaitsForACueToEnd() = runTest {
        val (link, controller) = aRefusedSet()
        beeper.play(1)
        streams(link)
        assertTrue("posted at once", pumpUntil { radarLightFailNotified() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("held while the cue sounds", 0, nackTones())
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("once", 1, nackTones())
        controller.forceReconnect()
    }

    @Test fun theFailToneWaitsForAResume() = runTest {
        val p = autoLightPrefs().apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (link, controller) = aRefusedSet(prefs = p)
        streams(link)
        assertTrue("posted at once", pumpUntil { radarLightFailNotified() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("held while paused", 0, nackTones())
        p.pausedUntilEpochMs = 0L
        main.idle()
        assertTrue(pumpUntil { nackTones() == 1 })
        controller.forceReconnect()
    }

    @Test fun theFailToneWaitsForAPauseToRunOut() = runTest {
        val base = 1_790_000_000_000L
        val wall = { base + testScheduler.currentTime }
        val p = autoLightPrefs()
        val (link, controller) = aRefusedSet(prefs = p, wallClock = wall)
        p.pausedUntilEpochMs = wall() + 4_000L
        streams(link)
        assertTrue("posted at once", pumpUntil { radarLightFailNotified() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("held while the pause lasts", 0, nackTones())
        assertTrue(pumpUntil(timeoutMs = 2_000) { nackTones() == 1 })
        controller.forceReconnect()
    }

    @Test fun theFailToneWaitsForACallToEnd() = runTest {
        val audio = app.getSystemService(AudioManager::class.java)
        try {
            val (link, controller) = aRefusedSet()
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            main.idle()
            streams(link)
            assertTrue("posted at once", pumpUntil { radarLightFailNotified() })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("held during the call", 0, nackTones())
            audio.mode = AudioManager.MODE_NORMAL
            main.idle()
            assertTrue(pumpUntil { nackTones() == 1 })
            controller.forceReconnect()
        } finally {
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    private val silentOnly = listOf("silent after 0 tones")

    private val silentThenAlerting = listOf("silent after 0 tones", "alerting after 0 tones")

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHeldFailureIsPostedSilentlyThenAgainWithItsTone() = runTest {
        val (link, controller) = aRefusedSet()
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("held while the cue sounds", silentOnly, posts())
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(pumpUntil { nackTones() == 1 })
        assertEquals(silentThenAlerting, posts())
        val alerting = radarLightFail()
        assertEquals(null, alerting.group)
        assertEquals(android.app.Notification.GROUP_ALERT_ALL, alerting.groupAlertBehavior)
        assertEquals(0, alerting.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce() = runTest {
        val (link, controller) = aRefusedSet()
        streams(link)
        assertTrue(pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
        assertTrue("journal=$journal", alertedLine.matches(alertedLines().single()))
        controller.forceReconnect()
    }

    /** A refused set reported while a cue holds its alert: posted silent. */
    private suspend fun TestScope.aHeldReport(): Pair<Link, RadarLinkController> {
        val (link, controller) = aRefusedSet()
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        return link to controller
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aPressDuringTheHoldLeavesTheSilentPostOnly() = runTest {
        val (link, controller) = aHeldReport()
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aGrantedAppsRequestDuringTheHoldLeavesTheSilentPostOnly() = runTest {
        val (_, controller) = aHeldReport()
        aGrantedAppSetsTheLight()
        assertEquals("still held", silentOnly, posts())
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    /** Every write refused, so the connect-time set and the sunset switch 9 s
     *  in both fail with no frame between; then a cue holds both reports and
     *  [duringTheHold] runs before the cue ends. */
    private suspend fun TestScope.bothReportsHeld(duringTheHold: suspend (Link) -> Unit) {
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = wall,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            val switchFailed = { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg == "radar light NIGHT mode=PELOTON applied=false" } }
            assertTrue(pumpUntil { switchFailed() })
            beeper.play(1)
            streams(link)
            assertTrue(pumpUntil { posts().size == 2 })
            duringTheHold(link)
            main.idleFor(java.time.Duration.ofSeconds(1))
            pumpUntil(timeoutMs = 3_000) { false }
            controller.forceReconnect()
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aPressDuringTheHoldLeavesADuskSwitchsSilentPostOnly() = runTest {
        bothReportsHeld { link ->
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        }
        assertEquals(listOf("silent after 0 tones", "silent after 0 tones"), posts())
        assertEquals(0, nackTones())
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aGrantedAppsRequestDuringTheHoldStillLeavesADuskSwitchReported() = runTest {
        bothReportsHeld { aGrantedAppSetsTheLight() }
        assertEquals(listOf("silent after 0 tones", "silent after 0 tones", "alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
        assertEquals(
            "the switch's report is the one that alerted",
            "Couldn't switch the tail light to Peloton. Check it while you're stopped.",
            radarLightFail().extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
        )
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHeldFailToneNeverSoundsOnceTheLinkEnds() = runTest {
        val (link, controller) = aRefusedSet()
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHoldEndingAsTheRadarDisconnectsPostsNothingMore() = runTest {
        // The cue ends inside the disconnect callback: the link already reads
        // down, and the teardown has not yet cancelled the wait.
        val gateway = FakeGateway()
        val (link, controller) = aRefusedSet(gateway = gateway)
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            main.idleFor(java.time.Duration.ofSeconds(1))
            testScheduler.runCurrent()
        }
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHoldEndingAfterTheAppEndedTheLinkPostsNothingMore() = runTest {
        // The watchdog ends the link during a call and the stack does not call
        // the disconnect back, so the wait is still running when the call ends
        // inside the 2 s before the app ends the link itself.
        val audio = app.getSystemService(AudioManager::class.java)
        try {
            val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
            val (link, controller) = aRefusedSet(clock = { clockMs.get() })
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            main.idle()
            streams(link)
            assertTrue(pumpUntil { posts().isNotEmpty() })
            clockMs.set(8_000L)
            assertTrue("journal=$journal", pumpUntil { journalHas("V2 stream silent") })
            audio.mode = AudioManager.MODE_NORMAL
            main.idle()
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(silentOnly, posts())
            assertEquals(0, nackTones())
            controller.forceReconnect()
        } finally {
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHeldFailToneNeverSoundsOnceTheBeeperIsReleased() = runTest {
        // The service releases the beeper before it cancels the scope the
        // report waits in.
        val (link, controller) = aRefusedSet()
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        beeper.release()
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFailureReportedAfterTheBeeperIsReleasedSoundsNothing() = runTest {
        val (link, controller) = aRefusedSet()
        beeper.release()
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    // ── one alert per fault, across reconnects ──────────────────────────────────

    /** A refused set reported in full, with nothing in the way. */
    private suspend fun TestScope.anAlertedFailure(
        refusesOn: (connection: Int) -> Boolean = { true },
        clock: () -> Long = { 0L },
    ): Pair<Link, RadarLinkController> {
        val (link, controller) = aRefusedSet(refusesOn = refusesOn, clock = clock)
        streams(link)
        assertTrue(pumpUntil { nackTones() == 1 })
        return link to controller
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry() = runTest {
        val (link, controller) = anAlertedFailure()
        reconnect(link)
        assertTrue(pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        assertEquals("journal=$journal", 2, autoLightLines().count { autoLightLine(applied = false).matches(it) })
        assertEquals("only the first report alerted; journal=$journal", 1, alertedLines().size)
        assertTrue(radarLightFailNotified())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain() = runTest {
        val (link, controller) = anAlertedFailure()
        reconnect(link)
        assertTrue(pumpUntil { failedSetsLogged() == 2 })
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().size == 2 })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        controller.forceReconnect()
    }

    @Test fun aLandedSetTakesTheFailureOffTheShade() = runTest {
        val (link, controller) = anAlertedFailure(refusesOn = { it != 2 })
        assertTrue(radarLightFailNotified())
        reconnect(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().any { autoLightLine(applied = true).matches(it) } })
        assertFalse(radarLightFailNotified())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFailureAfterALandedSetAlertsAgain() = runTest {
        val (link, controller) = anAlertedFailure(refusesOn = { it != 2 })
        reconnect(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().any { autoLightLine(applied = true).matches(it) } })
        reconnect(link)
        assertTrue(pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { nackTones() == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "alerting after 1 tones"), posts())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aGrantedAppsLandedWriteTakesTheFailureOffTheShadeAndRearmsItsAlert() = runTest {
        val (link, controller) = anAlertedFailure()
        // The radar takes writes again.
        val control = requireNotNull(link.gatt).getService(Uuids.SVC_CONTROL)
        control.characteristics.removeAll { it.uuid == Uuids.SETTINGS_ACK }
        control.addCharacteristic(char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true))
        aGrantedAppSetsTheLight()
        assertTrue("journal=$journal", journalHas("radar light set for another app mode=DAY_FLASH applied=true"))
        assertFalse(radarLightFailNotified())
        reconnect(link)
        assertTrue(pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { nackTones() == 2 })
        assertEquals(listOf("alerting after 0 tones", "alerting after 1 tones"), posts())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aGrantedAppsRefusedWriteLeavesTheFailureInTheShade() = runTest {
        val (link, controller) = anAlertedFailure()
        aGrantedAppSetsTheLight()
        assertTrue("journal=$journal", journalHas("radar light set for another app mode=DAY_FLASH applied=false"))
        assertTrue(radarLightFailNotified())
        reconnect(link)
        assertTrue(pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aPressNeitherTakesTheFailureOffTheShadeNorRearmsItsAlert() = runTest {
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val (link, controller) = anAlertedFailure(clock = { clockMs.get() })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 300) { false }
        assertTrue(radarLightFailNotified())
        // Back past the press's time limit, so the next connection sets the light again.
        reconnect(link) { clockMs.set(401_000L) }
        assertTrue("journal=$journal", pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHoldThatEndsWithTheLinkLeavesTheNextFailureToAlert() = runTest {
        val (link, controller) = aRefusedSet()
        beeper.play(1)
        streams(link)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        reconnect(link)
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("silent after 0 tones", "alerting after 0 tones"), posts())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun twoReportsHeldTogetherAlertOnceAndSoundOnce() = runTest {
        bothReportsHeld { }
        assertEquals(
            listOf("silent after 0 tones", "silent after 0 tones", "alerting after 0 tones", "silent after 1 tones"),
            posts(),
        )
        assertEquals(1, nackTones())
        assertEquals(
            "the shade ends on the switch's mode",
            "Couldn't switch the tail light to Peloton. Check it while you're stopped.",
            radarLightFail().extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
        )
    }

    // ── one alert per fault per ride ────────────────────────────────────────────

    /** The real [RadarLinkCoordinator] as the gateway, on [clockMs], so a
     *  reconnect starts a new ride by the app's own rule. No eBike and no front
     *  camera, as in the rest of this harness. [onConnected] runs inside each
     *  first-frame edge, after the coordinator has handled it. */
    private class RideGateway(private val inner: RadarLinkCoordinator) : RadarLinkStateGateway by inner {
        @Volatile var onConnected: () -> Unit = {}

        override fun markConnected(): Boolean = inner.markConnected().also { onConnected() }
    }

    private fun rideGateway(p: Prefs, clockMs: java.util.concurrent.atomic.AtomicLong) = RideGateway(
        RadarLinkCoordinator(
            clock = { clockMs.get() },
            prefs = p,
            postWalkAwayNotification = {},
            cancelWalkAwayNotification = {},
            startWalkAwayAlarm = {},
            stopWalkAwayAlarm = {},
            alertBeeper = { null },
            clog = {},
            journal = {},
            setReconnectBanner = {},
            resolveDashcamSlug = { null },
            dashcamAnsweredAtMs = { null },
            eBikeSnapshot = { null },
            eBikeSnapshotAtMs = { 0L },
            eBikeRidingSinceMs = { null },
            hasLinkableRadar = { true },
            hasEBikeSignal = { false },
            everSawTrack = { false },
            postForgotToLock = {},
            cancelForgotToLock = {},
            cancelWalkAwaySnooze = {},
            clearDashcamBackoff = {},
            lastRidingActivityMs = { null },
            lastTrackActivityMs = { null },
            clearTrackActivity = {},
            forgetEBikeLock = {},
            wakeTick = {},
            acquireRideWakeLock = {},
            releaseRideWakeLock = {},
        ),
    )

    /** A refused set alerted in full on a link to [gateway]; the entry stays
     *  in the shade. */
    private suspend fun TestScope.anAlertedFailureOnARide(p: Prefs, gateway: RideGateway): Pair<Link, RadarLinkController> {
        val (link, controller) = aRefusedSet(prefs = p, gateway = gateway)
        streams(link)
        assertTrue(pumpUntil { nackTones() == 1 })
        assertTrue(radarLightFailNotified())
        return link to controller
    }

    /** The radar drops, stays off [offMs] on the coordinator's clock, comes
     *  back, refuses the connect-time set again and streams. */
    private suspend fun TestScope.offFor(link: Link, clockMs: java.util.concurrent.atomic.AtomicLong, offMs: Long, failures: Int) {
        reconnect(link) { clockMs.addAndGet(offMs) }
        assertTrue(pumpUntil { failedSetsLogged() == failures })
        streams(link)
        assertTrue(pumpUntil { posts().size == failures })
        pumpUntil(timeoutMs = 3_000) { false }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFailureOnANewRideAlertsInFullAgain() = runTest {
        // Off for exactly the 30 min new-ride gap.
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val p = autoLightPrefs()
        val gateway = rideGateway(p, clockMs)
        val (link, controller) = anAlertedFailureOnARide(p, gateway)
        offFor(link, clockMs, offMs = 1_800_000L, failures = 2)
        assertEquals(listOf("alerting after 0 tones", "alerting after 1 tones"), posts())
        assertEquals(2, nackTones())
        assertEquals("journal=$journal", 2, alertedLines().size)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry() = runTest {
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val p = autoLightPrefs()
        val gateway = rideGateway(p, clockMs)
        val (link, controller) = anAlertedFailureOnARide(p, gateway)
        offFor(link, clockMs, offMs = 1_740_000L, failures = 2)
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        assertEquals("journal=$journal", 1, alertedLines().size)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun theNewRideGapIsNotTheRidersParkedTime() = runTest {
        // Parked after 7 min: off 10 min is still the same ride, off 30 min a
        // new one.
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val p = autoLightPrefs().apply { radarLongOfflineThresholdMinutes = 7 }
        val gateway = rideGateway(p, clockMs)
        val (link, controller) = anAlertedFailureOnARide(p, gateway)
        offFor(link, clockMs, offMs = 600_000L, failures = 2)
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        offFor(link, clockMs, offMs = 1_800_000L, failures = 3)
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones", "alerting after 1 tones"), posts())
        assertEquals(2, nackTones())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aNewRideIsReArmedBeforeItsFirstFrameCanReport() = runTest {
        // The connect-time set fails before the new ride's first frame, so its
        // report waits for that frame. Anything waiting is run inside the
        // first-frame edge, before it returns.
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val p = autoLightPrefs()
        val gateway = rideGateway(p, clockMs)
        val (link, controller) = anAlertedFailureOnARide(p, gateway)
        gateway.onConnected = { testScheduler.runCurrent() }
        offFor(link, clockMs, offMs = 1_800_000L, failures = 2)
        assertEquals(listOf("alerting after 0 tones", "alerting after 1 tones"), posts())
        assertEquals(2, nackTones())
        controller.forceReconnect()
    }

    // ── a light write that lands stands an earlier failure's report down ────────

    /** A status frame every 100 ms until cancelled: the radar streaming, with
     *  no car for a cue to sound for. */
    private fun TestScope.feedStatus(link: Link) = backgroundScope.launch {
        while (isActive) {
            streams(link)
            delay(100)
        }
    }

    private val switchLanded = "radar light NIGHT mode=PELOTON applied=true"

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown() = runTest {
        // The connect-time set's three tries go unanswered; the sunset switch's
        // first does too, and its second lands while a cue holds the report.
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = slowLightLink(
                swallowedWrites = 4,
                prefs = p,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
                wallClock = wall,
            )
            beeper.play(1)
            val feeder = feedStatus(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 30_000) { posts().isNotEmpty() })
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 10_000) { journalHas(switchLanded) })
            assertFalse(radarLightFailNotified())
            main.idleFor(java.time.Duration.ofSeconds(1))
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(listOf("silent after 0 tones"), posts())
            assertEquals(0, nackTones())
            assertEquals("journal=$journal", emptyList<String>(), alertedLines())
            assertFalse(radarLightFailNotified())
            feeder.cancel()
            // A later failure still alerts in full.
            reconnect(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 30_000) { failedSetsLogged() == 2 })
            streams(link)
            assertTrue(pumpUntil { nackTones() == 1 })
            assertEquals(listOf("silent after 0 tones", "alerting after 0 tones"), posts())
            controller.forceReconnect()
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aGrantedAppsWriteThatLandsDuringTheHoldStandsTheSwitchsReportDown() = runTest {
        // Both the connect-time set and the sunset switch are refused and held
        // by a cue; then the radar takes writes again and an app's lands. The
        // app's request alone stops only the connect-time report.
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = wall,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            assertTrue(pumpUntil { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg == "radar light NIGHT mode=PELOTON applied=false" } })
            beeper.play(1)
            streams(link)
            assertTrue(pumpUntil { posts().size == 2 })
            val control = requireNotNull(link.gatt).getService(Uuids.SVC_CONTROL)
            control.characteristics.removeAll { it.uuid == Uuids.SETTINGS_ACK }
            control.addCharacteristic(char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true))
            aGrantedAppSetsTheLight()
            assertTrue("journal=$journal", journalHas("radar light set for another app mode=DAY_FLASH applied=true"))
            assertFalse(radarLightFailNotified())
            main.idleFor(java.time.Duration.ofSeconds(1))
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(listOf("silent after 0 tones", "silent after 0 tones"), posts())
            assertEquals(0, nackTones())
            assertFalse(radarLightFailNotified())
            // A later failure still alerts in full.
            reconnect(link)
            assertTrue("journal=$journal", pumpUntil { failedSetsLogged() == 3 })
            streams(link)
            assertTrue(pumpUntil { nackTones() == 1 })
            assertEquals(listOf("silent after 0 tones", "silent after 0 tones", "alerting after 0 tones"), posts())
            controller.forceReconnect()
        }
    }

    @Test fun aSwitchThatLandsBeforeTheFrameLeavesTheFailureUnreported() = runTest {
        // The connect-time set's three tries go unanswered and the radar sends
        // nothing until the sunset switch has landed.
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = slowLightLink(
                swallowedWrites = 3,
                prefs = p,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
                wallClock = wall,
            )
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 30_000) { journalHas(switchLanded) })
            streams(link)
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("journal=$journal", listOf(switchLanded), autoLightLines())
            assertFalse(radarLightFailNotified())
            assertEquals(0, nackTones())
            controller.forceReconnect()
        }
    }
}
