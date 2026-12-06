// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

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
import org.robolectric.shadows.ShadowToneGenerator
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * [RadarLinkController] against a [FakeRadar], on virtual time: how the link
 * answers stack events the hand-driven [RadarLinkControllerHarnessTest] does
 * not reach, a 133 storm, a drop mid-setup, a discovery that never answers and
 * a forced reconnect mid-stream.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkFakeRadarTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val mac = "AA:BB:CC:DD:EE:FF"
    private val journal = Collections.synchronizedList(mutableListOf<String>())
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

    /** The link edges in order. Its snapshot never reads the radar off, so the
     *  backoff stays under its ordinary 8 s cap. */
    private class FakeGateway : RadarLinkStateGateway {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val opens get() = events.count { it == "open" }
        val connects get() = events.count { it == "connected" }
        override fun markLinkOpen(mac: String) {
            events += "open"
        }
        override fun markConnected(): Boolean {
            events += "connected"
            return false
        }
        override fun markDisconnected(loss: LinkLoss?) {
            events += "disconnected"
        }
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
        journal = { journal += it },
        clock = { 1_000L + testScheduler.currentTime },
        refreshGatt = { true },
        openGatt = { ctx, dev, _, cb ->
            @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
            dev.connectGatt(ctx, false, cb).also { fake.attach(it) }
        },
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

    // ── a forced reconnect mid-stream ───────────────────────────────────────────

    @Test fun aForcedReconnectMidStreamClosesTheLinkAndANewStartStreams() = runTest {
        // What the service's Bluetooth-off and Bluetooth-on paths call
        // (`BikeRadarServiceSmokeTest.bluetoothGoingOffClosesTheRadarLinksGatt`).
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        streaming(controller, gateway)
        val first = fake.connections.single().gatt

        controller.forceReconnect()
        assertTrue("the GATT must be closed", pumpUntil { shadowOf(first).isClosed })
        assertFalse("the bus must be cleared", busHasTargets())
        assertEquals(0L, RadarStateBus.state.value.timestamp)
        assertEquals("the link must read down", "disconnected", gateway.events.last())
        delay(5_000)
        assertEquals("nothing reopens by itself", 1, fake.connections.size)

        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 2 })
        assertTrue(pumpUntil { busHasTargets() })
        assertEquals("on a new GATT", 2, fake.connections.size)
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

    // ── a discovery that never answers ──────────────────────────────────────────

    @Test fun aDiscoveryThatNeverAnswersHoldsTheAttemptUntilAForcedReconnect() = runTest {
        // The attempt waits on discovery with no timeout of its own; this
        // expectation changes if discovery gains one. On a phone, Android's
        // ATT timeout may end such a discovery with a disconnect.
        val fake = fakeRadar().apply { answersDiscovery = false }
        val gateway = FakeGateway()
        val controller = controller(fake, gateway)
        controller.start("TestRadar", mac)

        delay(60_000)
        assertEquals(1, fake.connections.size)
        assertTrue(fake.connections.single().up)
        assertEquals("events=${gateway.events}", emptyList<String>(), gateway.events.toList())
        assertFalse("journal=$journal", journalHas("discovery failed"))
        assertEquals("journal=$journal", emptyList<String>(), reconnectLines())
        assertTrue(controller.isActive())

        controller.forceReconnect()
        val held = fake.connections.single().gatt
        assertTrue("the GATT must be closed", pumpUntil { shadowOf(held).isClosed })
        assertTrue("events=${gateway.events}", gateway.events.contains("disconnected"))
        assertFalse(gateway.events.contains("open"))

        fake.answersDiscovery = true
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertEquals(2, fake.connections.size)
        controller.forceReconnect()
    }
}
