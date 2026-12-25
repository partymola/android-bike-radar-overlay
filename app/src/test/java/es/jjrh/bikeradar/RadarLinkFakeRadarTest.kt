// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarControlBridge
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToneGenerator
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * [RadarLinkController] against a [FakeRadar], on virtual time: how the link
 * answers stack events the tests on the hand-driven [RadarLinkHarness] do
 * not reach, a 133 storm, a drop mid-setup, a link lost as its handshake
 * begins, a radar silent or slow as it ends, a discovery that never answers, a
 * forced reconnect mid-stream and a teardown the stack answers late or never.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkFakeRadarTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val mac = "AA:BB:CC:DD:EE:FF"
    private val journal = Collections.synchronizedList(mutableListOf<String>())

    /** Each journal line with the virtual time it was written at. */
    private val journalAt = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
    private lateinit var beeper: AlertBeeper

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ShadowToneGenerator.reset()
        beeper = AlertBeeper(
            audioManager = app.getSystemService(AudioManager::class.java),
            executor = { it.run() },
            playTrackOverride = { true },
            onCue = {},
        )
    }

    @After fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        beeper.release()
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        RadarControlBridge.reset()
    }

    // ── wiring ──────────────────────────────────────────────────────────────────

    /** Paused, which skips the notify loop's Home Assistant battery send. */
    private fun prefs(radarLightAutoMode: Boolean = false) = Prefs(app).apply {
        radarLightAutoModeEnabled = radarLightAutoMode
        pausedUntilEpochMs = Long.MAX_VALUE
    }

    /** The link edges in order, and with [now] the time of each. Its snapshot
     *  never reads the radar off, so the backoff stays under its ordinary 8 s
     *  cap. */
    private class FakeGateway(private val now: () -> Long = { 0L }) : RadarLinkStateGateway {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val eventsAt: MutableList<Pair<String, Long>> = Collections.synchronizedList(mutableListOf())
        val opens get() = events.count { it == "open" }
        val connects get() = events.count { it == "connected" }
        private fun record(event: String) {
            events += event
            eventsAt += event to now()
        }
        override fun markLinkOpen(mac: String) = record("open")
        override fun markConnected(): Boolean {
            record("connected")
            return false
        }
        override fun markDisconnected(loss: LinkLoss?) = record("disconnected")
        override fun snapshot(): RadarLinkState = RadarLinkState()
    }

    private class FakeOverlayHost(private val ctx: android.content.Context) : OverlayHost {
        override fun createView(): RadarOverlayView = RadarOverlayView(ctx)
        override fun canDrawOverlays(): Boolean = true
        override fun setRangeOnly(rangeOnly: Boolean) {}
        override fun attach(view: RadarOverlayView): Throwable? = null
        override fun detach(view: RadarOverlayView) {}
        override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = 130 to 0.8f
        override fun onConfigurationChanged() {}
    }

    private fun TestScope.fakeRadar() = FakeRadar(backgroundScope, now = { testScheduler.currentTime })

    private fun TestScope.controller(fake: FakeRadar, gateway: FakeGateway, prefs: Prefs = prefs()): RadarLinkController = RadarLinkController(
        context = app,
        scope = backgroundScope,
        prefs = prefs,
        captureLog = CaptureLogManager(externalFilesDir = { null }, captureLoggingEnabled = { false }),
        overlayPipeline = OverlayPipeline(
            prefs = prefs,
            ioDispatcher = Dispatchers.Unconfined,
            ha = { HaClient("", "") },
            beeper = beeper,
            overlayHost = FakeOverlayHost(app),
            phoneBattery = object : PhoneBatterySource {
                override fun readSnapshot(): PhoneBatteryReading? = null
            },
            rideStats = { RideStatsAccumulator() },
            overlayPrefsSnapshot = { prefs.snapshot() },
            ebike = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
            currentRadarMac = { mac },
            macToSlug = { emptyMap() },
            clog = {},
        ),
        haPublisher = HaPublisher(
            scope = backgroundScope,
            creds = HaCredentials(app),
            rideStats = { RideStatsAccumulator() },
            currentRadarMac = { mac },
            macToSlug = { ConcurrentHashMap() },
            loadKnownDevices = { emptyList() },
            slug = { it.lowercase() },
            newClient = { _, _ -> RecordingHaClient() },
        ),
        notifications = ServiceNotifications(app) { Prefs(app) },
        linkState = gateway,
        macToSlug = ConcurrentHashMap(),
        slug = { it.lowercase() },
        journal = {
            journal += it
            journalAt += it to testScheduler.currentTime
        },
        clock = { 1_000L + testScheduler.currentTime },
        refreshGatt = { true },
        openGatt = { ctx, dev, _, cb, _ ->
            @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
            dev.connectGatt(ctx, false, cb).also { fake.attach(it) }
        },
        onBondLost = {},
    )

    private suspend fun TestScope.pumpUntil(timeoutMs: Long = 30_000, cond: () -> Boolean): Boolean = withTimeoutOrNull(timeoutMs) {
        while (!cond()) {
            runCurrent()
            delay(10)
        }
        true
    } ?: false

    private fun journalHas(needle: String) = journal.toList().any { it.contains(needle) }

    private fun reconnectLines() = journal.toList().filter { it.startsWith("radar reconnect in ") }

    private fun busHasTargets() = RadarStateBus.state.value.vehicles.isNotEmpty()

    /** Started, through setup, with the first frame on the bus. */
    private suspend fun TestScope.streaming(controller: RadarLinkController, gateway: FakeGateway) {
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertTrue(pumpUntil { busHasTargets() })
    }

    // ── a teardown the stack never answers ──────────────────────────────────────

    @Test fun aWatchdogTeardownTheStackNeverAnswersStillEndsTheLinkAndReconnects() = runTest {
        // The radar falls silent and the disconnect the watchdog asks for is
        // never called back: the link must still read down and come back.
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        streaming(controller, gateway)

        fake.answersDisconnect = false
        fake.silent = true
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 15_000) { journalHas("radar V2 stream silent") })
        val reconnected = pumpUntil { fake.connections.size >= 2 }
        assertTrue(
            "no drop edge reached the gateway after the teardown; events=${gateway.events}",
            gateway.events.drop(gateway.events.indexOf("connected") + 1).contains("disconnected"),
        )
        assertTrue("the loop opened no new connection within 30 s; journal=$journal", reconnected)
        controller.forceReconnect()
    }

    private val notAnswered = "radar disconnect not answered in 2000ms; link closed"

    private fun silentLineAt() = journalAt.toList().first { it.first.startsWith("radar V2 stream silent ") }.second

    /** The first drop edge after the radar was marked up, with its time. */
    private fun dropEdgeAt(gateway: FakeGateway) = gateway.eventsAt.toList().dropWhile { it.first != "connected" }.first { it.first == "disconnected" }.second

    @Test fun anUnansweredTeardownReadsDownTwoSecondsLater() = runTest {
        val fake = fakeRadar()
        val gateway = FakeGateway { testScheduler.currentTime }
        val controller = controller(fake, gateway)
        streaming(controller, gateway)
        val first = fake.connections.single()

        fake.answersDisconnect = false
        fake.silent = true
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 15_000) { journalHas(notAnswered) })
        val silentAt = silentLineAt()
        assertEquals("events=${gateway.eventsAt}", 2_000L, dropEdgeAt(gateway) - silentAt)
        assertEquals(2_000L, journalAt.toList().single { it.first == notAnswered }.second - silentAt)
        assertTrue("the GATT must be closed", shadowOf(first.gatt).isClosed)
        assertEquals(notAnswered, LogRedaction.shareable(notAnswered))
        controller.forceReconnect()
    }

    @Test fun anAnswerJustInsideTheBoundEndsTheLinkWithNoFallback() = runTest {
        val fake = fakeRadar()
        val gateway = FakeGateway { testScheduler.currentTime }
        val controller = controller(fake, gateway)
        streaming(controller, gateway)

        fake.disconnectAnswerDelayMs = 1_999L
        fake.silent = true
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 15_000) { journalHas("radar V2 stream silent") })
        val silentAt = silentLineAt()
        assertTrue("journal=$journal", pumpUntil { fake.connections.size == 2 })
        assertEquals(
            "journal=$journalAt",
            listOf("radar conn state status=0 newState=0" to silentAt + 1_999L),
            journalAt.toList().filter { it.first.endsWith("newState=0") },
        )
        assertEquals("events=${gateway.eventsAt}", 1_999L, dropEdgeAt(gateway) - silentAt)
        assertFalse("journal=$journal", journalHas("not answered"))
        controller.forceReconnect()
    }

    @Test fun aLateAnswerAfterTheFallbackAddsNoEdgeToTheNextLink() = runTest {
        // The old link's answer arrives once the next link streams, as a
        // callback already running when the app closed the old GATT can.
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        streaming(controller, gateway)
        val first = fake.connections.single()

        fake.answersDisconnect = false
        fake.silent = true
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 15_000) { journalHas(notAnswered) })
        fake.answersDisconnect = true
        fake.silent = false
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 2 })
        val second = fake.connections.last()
        assertTrue("the next link must take a granted app's handler", pumpUntil { RadarControlBridge.available })

        fake.answerHeldDisconnect(first)
        runCurrent()
        assertEquals("the answer must reach the old link; journal=$journal", 1, journal.count { it == "radar conn state status=0 newState=0" })
        assertEquals("events=${gateway.events}", "connected", gateway.events.last())
        assertTrue(busHasTargets())
        assertFalse("the next link's GATT must stay open", shadowOf(second.gatt).isClosed)
        assertTrue("the next link's handler must stay", RadarControlBridge.available)
        assertFalse("journal=$journal", journalHas("radar link lost"))
        controller.forceReconnect()
    }

    @Test fun aForcedReconnectDuringTheWaitJournalsNoUnansweredDisconnect() = runTest {
        // What Bluetooth going off calls. This pins only that no not-answered
        // line follows: the cancel's own teardown closes the link either way.
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        streaming(controller, gateway)
        val first = fake.connections.single()

        fake.answersDisconnect = false
        fake.silent = true
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 15_000) { journalHas("radar V2 stream silent") })
        delay(1_000)
        controller.forceReconnect()
        assertTrue("the GATT must be closed", pumpUntil { shadowOf(first.gatt).isClosed })
        assertEquals("the link must read down", "disconnected", gateway.events.last())
        delay(5_000)
        assertFalse("journal=$journal", journalHas("not answered"))
        assertEquals("nothing reopens by itself", 1, fake.connections.size)

        fake.answersDisconnect = true
        fake.silent = false
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 2 })
        controller.forceReconnect()
    }

    @Test fun aFirstFrameDuringTheWaitDoesNotMarkTheRadarUp() = runTest {
        // A radar that never streamed is torn down, and its first frame
        // arrives while the disconnect goes unanswered.
        val fake = fakeRadar().apply {
            silent = true
            answersDisconnect = false
        }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 15_000) { journalHas("radar V2 stream silent") })

        fake.silent = false
        assertTrue("the loop must read the frame", pumpUntil(timeoutMs = 1_000) { busHasTargets() })
        assertTrue("journal=$journal", pumpUntil { journalHas(notAnswered) })
        assertFalse("events=${gateway.events}", gateway.events.contains("connected"))
        assertFalse("journal=$journal", journalHas("radar V2 stream live"))
        controller.forceReconnect()
    }

    // ── a forced reconnect mid-stream ───────────────────────────────────────────

    @Test fun aForcedReconnectMidStreamClosesTheLinkAndANewStartStreams() = runTest {
        // What the service's Bluetooth-off and Bluetooth-on paths call
        // (`BikeRadarServiceSmokeTest.bluetoothGoingOffClosesTheRadarLinksGatt`).
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        streaming(controller, gateway)
        val old = fake.connections.single()
        val first = old.gatt

        // The answer to the teardown's disconnect is held, and comes once the
        // next link streams.
        fake.answersDisconnect = false
        controller.forceReconnect()
        assertTrue("the GATT must be closed", pumpUntil { shadowOf(first).isClosed })
        assertFalse("the bus must be cleared", busHasTargets())
        assertEquals(0L, RadarStateBus.state.value.timestamp)
        assertEquals("the link must read down", "disconnected", gateway.events.last())
        delay(5_000)
        assertEquals("nothing reopens by itself", 1, fake.connections.size)

        fake.answersDisconnect = true
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 2 })
        assertTrue(pumpUntil { busHasTargets() })
        assertEquals("on a new GATT", 2, fake.connections.size)

        fake.answerHeldDisconnect(old)
        runCurrent()
        assertEquals("the answer must reach the old link; journal=$journal", 1, journal.count { it == "radar conn state status=0 newState=0" })
        assertEquals("events=${gateway.events}", "connected", gateway.events.last())
        controller.forceReconnect()
    }

    // ── a status-133 storm before discovery ─────────────────────────────────────

    @Test fun aStatus133StormBacksOffWithinItsJitterAndADecodeResetsTheBackoff() = runTest {
        val fake = fakeRadar().apply { connectFailures = 5 }
        val gateway = FakeGateway()
        val p = prefs()
        // A previous attempt's answer, which the storm's must replace.
        p.radarLinkProbe = LinkProbe.render(1_000L, LinkProbe.format(emptyList(), "handshake-ok"))
        val controller = controller(fake, gateway, p)
        controller.start("TestRadar", mac)

        assertTrue(pumpUntil { fake.failedAt.size == 1 })
        assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=discovery-failed") == true })
        assertFalse("probe=${p.radarLinkProbe}", p.radarLinkProbe!!.contains("handshake-ok"))

        assertTrue("journal=$journal", pumpUntil(timeoutMs = 60_000) { gateway.connects == 1 })
        assertEquals(6, fake.connections.size)
        assertEquals(5, journal.count { it == "radar services discovery failed" })
        // Each wait is the backoff, doubling to its 8 s cap, within +/-20 %.
        val waits = (0 until 5).map { fake.connections[it + 1].openedAt - fake.failedAt[it] }
        val ranges = listOf(800L..1_200L, 1_600L..2_400L, 3_200L..4_800L, 6_400L..9_600L, 6_400L..9_600L)
        waits.zip(ranges).forEach { (w, r) -> assertTrue("waits=$waits", w in r) }
        assertEquals("one line for the whole storm; journal=$journal", 1, reconnectLines().size)
        assertTrue(reconnectLines().single(), Regex("""radar reconnect in \d+ms \(backoff=1000ms\)""").matches(reconnectLines().single()))
        assertEquals("events=${gateway.events}", 1, gateway.opens)

        fake.drop(8)
        val droppedAt = requireNotNull(fake.connections.last().droppedAt)
        assertTrue(pumpUntil { fake.connections.size == 7 })
        val wait = fake.connections.last().openedAt - droppedAt
        assertTrue("wait after the decode was $wait ms", wait in 800L..1_200L)
        assertEquals("journal=$journal", 2, reconnectLines().size)
        assertTrue(reconnectLines().last(), Regex("""radar reconnect in \d+ms \(backoff=1000ms\)""").matches(reconnectLines().last()))
        controller.forceReconnect()
    }

    // ── a drop between the setup replies ────────────────────────────────────────

    @Test fun aDropBetweenSetupRepliesReconnectsQuicklyWithNoConnectEdgeOrLightWrite() = runTest {
        // Answered: the open and command 0x04. Dropped: in place of command
        // 0x01's reply, so the wait for 0x16's ends with the link.
        val fake = fakeRadar().apply { dropAfterReplies = 2 }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway, prefs(radarLightAutoMode = true))
        controller.start("TestRadar", mac)

        assertTrue("journal=$journal", pumpUntil { fake.connections.size == 2 })
        val dropped = fake.connections.first()
        assertTrue("journal=$journal", journalHas("radar handshake aborted at amv-16 (quick reconnect)"))
        assertEquals("journal=$journal", listOf("radar reconnect in 1500ms (post-ABORT)"), reconnectLines())
        val wait = fake.connections.last().openedAt - requireNotNull(dropped.droppedAt)
        assertEquals(1_500L, wait)
        assertFalse(journalHas("radar handshake complete"))
        assertEquals("events=${gateway.events}", 0, gateway.connects)
        assertEquals("writes=${dropped.writes}", emptyList<String>(), dropped.lightWrites())

        // The next connection completes, sets the light and streams.
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertTrue("writes=${fake.connections.last().writes}", pumpUntil { fake.connections.last().lightWrites().isNotEmpty() })
        controller.forceReconnect()
    }

    // ── a handshake that begins on a lost link, or ends slowly ──────────────────

    @Test fun aLinkLostAsItsDiscoveryIsAnsweredNeverReadsOpen() = runTest {
        // Both callbacks land before the loop runs again.
        val fake = fakeRadar().apply { answersDiscovery = false }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("newState=2") })
        val lost = fake.connections.single()
        lost.app.onServicesDiscovered(lost.gatt, BluetoothGatt.GATT_SUCCESS)
        lost.drop(8)

        fake.answersDiscovery = true
        assertTrue("journal=$journal", pumpUntil { fake.connections.size == 2 })
        assertFalse("the discovery must have been answered; journal=$journal", journalHas("radar services discovery failed"))
        assertFalse("events=${gateway.events}", gateway.events.contains("open"))
        assertFalse("journal=$journal", journalHas("radar connected, running handshake"))
        assertTrue("journal=$journal", journalHas("radar handshake aborted at rx-cccd (quick reconnect)"))
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertEquals("only the next link reads open; events=${gateway.events}", 1, gateway.opens)
        controller.forceReconnect()
    }

    /** Started, with a frame every 100 ms from the subscribe on, and the
     *  handshake's last read left unanswered, so it ends 5 230 ms after that
     *  subscribe: 230 ms to the read, then its 5 s timeout. Returns with the
     *  last frame [lastFrameMs] after the subscribe when that is given. */
    private suspend fun TestScope.lastReadUnanswered(fake: FakeRadar, controller: RadarLinkController, lastFrameMs: Long? = null) {
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { fake.connections.lastOrNull()?.writes?.contains("cccd 3204") == true })
        delay(170)
        fake.opAnswerDelayMs = 1_000_000L
        if (lastFrameMs == null) return
        delay(lastFrameMs + 50 - 170)
        fake.silent = true
    }

    private fun handshakeEndedAt() = journalAt.toList().first { it.first == "radar handshake complete" }.second

    @Test fun aRadarThatDiesDuringTheHandshakesLastReadNeverReadsUp() = runTest {
        // Android never says the link is dead, and the frames that came wait
        // in the channel until the read times out.
        val fake = fakeRadar().apply { answersDisconnect = false }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        lastReadUnanswered(fake, controller, lastFrameMs = 3_200)
        assertTrue("journal=$journal", pumpUntil { busHasTargets() || journalHas(notAnswered) })

        assertFalse("targets over 2 s old reached the bus", busHasTargets())
        assertFalse("events=${gateway.events}", gateway.events.contains("connected"))
        assertFalse("journal=$journal", journalHas("radar V2 stream live"))
        assertEquals(
            "journal=$journal",
            listOf("radar V2 stream silent 6000ms, last received 8030ms ago, loop=waiting; tearing down"),
            journal.toList().filter { it.startsWith("radar V2 stream silent") },
        )

        fake.silent = false
        fake.opAnswerDelayMs = 0L
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertEquals(2, fake.connections.size)
        controller.forceReconnect()
    }

    @Test fun aRadarHeardInTheHandshakesLastTwoSecondsReadsUp() = runTest {
        // One frame later than in the test above.
        val fake = fakeRadar()
        val gateway = FakeGateway { testScheduler.currentTime }
        val controller = controller(fake, gateway)
        lastReadUnanswered(fake, controller, lastFrameMs = 3_300)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertEquals("events=${gateway.eventsAt}", handshakeEndedAt(), gateway.eventsAt.toList().single { it.first == "connected" }.second)
        controller.forceReconnect()
    }

    @Test fun aRadarStreamingThroughASlowHandshakeReadsUpAsItEnds() = runTest {
        // The first frames waiting are well past the 2 s limit, the newest is not.
        val fake = fakeRadar()
        val gateway = FakeGateway { testScheduler.currentTime }
        val controller = controller(fake, gateway)
        lastReadUnanswered(fake, controller)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertEquals("events=${gateway.eventsAt}", handshakeEndedAt(), gateway.eventsAt.toList().single { it.first == "connected" }.second)
        assertTrue(pumpUntil { busHasTargets() })
        controller.forceReconnect()
    }

    @Test fun aRadarQuietAsItsHandshakeEndsReadsUpAtItsNextFrame() = runTest {
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        lastReadUnanswered(fake, controller, lastFrameMs = 3_200)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        delay(1_000)
        assertFalse("events=${gateway.events}", gateway.events.contains("connected"))

        fake.silent = false
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 100) { gateway.connects == 1 && busHasTargets() })
        delay(10_000)
        assertFalse("journal=$journal", journalHas("radar V2 stream silent"))
        assertEquals("on the same link", 1, fake.connections.size)
        controller.forceReconnect()
    }

    // ── a discovery that never answers ──────────────────────────────────────────

    private val unanswered = "radar services discovery not answered in 60000ms"

    @Test fun aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect() = runTest {
        val fake = fakeRadar().apply { answersDiscovery = false }
        val gateway = FakeGateway()
        val p = prefs()
        val controller = controller(fake, gateway, p)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("newState=2") })
        val connectedAt = journalAt.toList().single { it.first == "radar conn state status=0 newState=2" }.second
        val held = fake.connections.single()

        advanceTimeBy(connectedAt + 59_999L - testScheduler.currentTime)
        runCurrent()
        assertFalse("journal=$journal", journalHas(unanswered))
        assertTrue("still waiting at 59 999 ms", held.up)

        advanceTimeBy(1)
        runCurrent()
        assertEquals("journal=$journalAt", listOf(unanswered to connectedAt + 60_000L), journalAt.toList().filter { it.first == unanswered })
        assertEquals(unanswered, LogRedaction.shareable(unanswered))
        assertFalse("journal=$journal", journalHas("radar services discovery failed"))
        assertTrue("probe=${p.radarLinkProbe}", p.radarLinkProbe!!.endsWith(" out=discovery-unanswered"))
        assertTrue("the GATT must be closed", shadowOf(held.gatt).isClosed)
        assertFalse("events=${gateway.events}", gateway.events.contains("open"))

        // An ordinary failed attempt: the backoff, not the quick reconnect.
        assertTrue("journal=$journal", pumpUntil { fake.connections.size == 2 })
        assertTrue(reconnectLines().single(), Regex("""radar reconnect in \d+ms \(backoff=1000ms\)""").matches(reconnectLines().single()))
        controller.forceReconnect()
    }

    @Test fun twoUnansweredDiscoveriesInARowJournalOneLineAndALinkStartsANewEpisode() = runTest {
        val fake = fakeRadar().apply { answersDiscovery = false }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 200_000) { fake.connections.size == 3 })
        assertEquals("two attempts ended unanswered; journal=$journal", 1, journal.count { it == unanswered })

        fake.answersDiscovery = true
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        fake.answersDiscovery = false
        fake.drop(8)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 90_000) { journal.count { it == unanswered } == 2 })
        assertEquals(4, fake.connections.size)
        controller.forceReconnect()
    }

    @Test fun aRestartedLinkJournalsItsFirstUnansweredDiscoveryAgain() = runTest {
        val fake = fakeRadar().apply { answersDiscovery = false }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 90_000) { journal.count { it == unanswered } == 1 })
        controller.forceReconnect()
        val opened = fake.connections.size
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 90_000) { journal.count { it == unanswered } == 2 })
        assertEquals("the restarted loop's first attempt", opened + 1, fake.connections.size)
        controller.forceReconnect()
    }

    @Test fun aForcedReconnectDuringTheDiscoveryWaitClosesTheLinkAtOnce() = runTest {
        val fake = fakeRadar().apply { answersDiscovery = false }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("newState=2") })
        val connectedAt = journalAt.toList().single { it.first == "radar conn state status=0 newState=2" }.second
        val held = fake.connections.single()

        advanceTimeBy(connectedAt + 10_000L - testScheduler.currentTime)
        runCurrent()
        val forcedAt = testScheduler.currentTime
        controller.forceReconnect()
        assertTrue("the GATT must be closed", pumpUntil(timeoutMs = 100) { shadowOf(held.gatt).isClosed })
        assertTrue("closed ${testScheduler.currentTime - forcedAt} ms after the forced reconnect", testScheduler.currentTime - forcedAt <= 100L)
        assertEquals("events=${gateway.events}", "disconnected", gateway.events.last())
        delay(5_000)
        assertEquals("nothing reopens by itself", 1, fake.connections.size)
        assertFalse("journal=$journal", journalHas(unanswered))

        fake.answersDiscovery = true
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        controller.forceReconnect()
    }

    // ── a GATT call that throws on every connection ─────────────────────────────

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aGattCallThatThrowsOnEveryConnectionIsJournalledOncePerEpisode() = runTest {
        // Every connection's handshake throws at its first write but the
        // third's, which streams. The throw is turned off while the third
        // waits for its connect.
        val threw = "radar GATT write threw SecurityException; op failed"
        val backoff = "radar handshake aborted at amv-open after a GATT call threw (backoff)"
        fun lines() = journal.toList().let { j -> j.count { it == threw } to j.count { it == backoff } }
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
        ThrowingGatt.on = setOf(Uuids.HANDSHAKE_TX)
        try {
            val fake = fakeRadar()
            val gateway = FakeGateway()
            val controller = controller(fake, gateway)
            controller.start("TestRadar", mac)
            assertTrue("journal=$journal", pumpUntil { fake.connections.size == 3 })
            ThrowingGatt.calls = emptySet()
            assertEquals("two throwing connections in a row; journal=$journal", 1 to 1, lines())
            assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
            ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
            fake.drop(8)
            assertTrue("a connection with no throw starts a new episode; journal=$journal", pumpUntil { lines() == 2 to 2 })
            controller.forceReconnect()
            controller.start("TestRadar", mac)
            assertTrue("a restarted loop starts a new episode; journal=$journal", pumpUntil { lines() == 3 to 3 })
            controller.forceReconnect()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aConnectionThatThrewAndThenStreamedEndsTheEpisode() = runTest {
        // The first connection's MTU request throws, which its setup survives,
        // and it streams. Every later one throws at its first setup write.
        val threw = "radar GATT write threw SecurityException; op failed"
        val backoff = "radar handshake aborted at amv-open after a GATT call threw (backoff)"
        fun lines() = journal.toList().let { j -> j.count { it == threw } to j.count { it == backoff } }
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.MTU)
        try {
            val fake = fakeRadar()
            val gateway = FakeGateway()
            val controller = controller(fake, gateway)
            controller.start("TestRadar", mac)
            assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
            assertTrue("journal=$journal", journalHas("radar GATT MTU threw SecurityException; op failed"))
            ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
            ThrowingGatt.on = setOf(Uuids.HANDSHAKE_TX)
            fake.drop(8)
            assertTrue("journal=$journal", pumpUntil { fake.connections.size == 4 })
            assertEquals("journal=$journal", 1 to 1, lines())
            controller.forceReconnect()
        } finally {
            ThrowingGatt.reset()
        }
    }
}
