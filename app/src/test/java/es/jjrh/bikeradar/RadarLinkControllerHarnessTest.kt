// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarControlBridge
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowToneGenerator
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Robolectric harness for [RadarLinkController.runRadarConnection] and its inner
 * connect-and-run loop - the rear-radar reconnect -> AMV handshake ->
 * service-discovery -> CCCD-subscribe -> V2-decode loop, the safety-critical
 * alert hot path. The heavier twin of [CameraLightLinkControllerHarnessTest]
 * (adds the V2 decode and the data-flow watchdog).
 *
 * Driving model (see [CameraLightLinkControllerHarnessTest] / [EnablingSequenceHarnessTest]):
 *  - The controller's [BluetoothGattCallback] is captured through the injected
 *    [openGatt] seam; the test hand-drives connect/discover/notify. The shadow
 *    answers writes, CCCD writes and the MTU request inside the submit call,
 *    through that callback, and a background driver answers the reads it
 *    leaves unanswered.
 *  - The four RADAR handshake replies are pushed onto the notify channel in
 *    `awaitNotify` order; V2 + battery frames are fed only after the handshake
 *    completes (an `awaitNotify` loop would otherwise drop a non-RX frame).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkControllerHarnessTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val mac = "AA:BB:CC:DD:EE:FF"

    /** Noon UTC on midsummer's day: a wall clock hours from the London
     *  fallback's sunrise and sunset, so no light switch falls inside a test. */
    private val midday = 1_782_043_200_000L
    private val journal = Collections.synchronizedList(mutableListOf<String>())

    /** Each journal line with the virtual time it was written at. */
    private val journalAt = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
    private lateinit var beeper: AlertBeeper

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ShadowToneGenerator.reset()
        RecordingNotifications.posts.clear()
        // Inline, and every play reported as sounding, so a test can hold a cue
        // until it idles the main looper past the cue's end.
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
        // Process-global, and a connected test leaves a handler holding this
        // test's GATT. Left behind it would answer a later test's questions.
        RadarControlBridge.reset()
        ScriptedDisconnect.onDisconnect = {}
    }

    // ── construction ───────────────────────────────────────────────────────────

    /** Paused by default, which skips the notify loop's Home Assistant battery
     *  send, so a test sees only the BatteryStateBus update. */
    private fun prefs(radarLightAutoMode: Boolean = false, paused: Boolean = true) = Prefs(app).apply {
        radarLightAutoModeEnabled = radarLightAutoMode
        pausedUntilEpochMs = if (paused) Long.MAX_VALUE else 0L
    }

    private fun overlayPipeline(prefs: Prefs): OverlayPipeline = OverlayPipeline(
        prefs = prefs,
        // Inline, like the other pipeline tests: this harness never reaches the
        // publish path, but leaving a real IO dispatcher here is the shape that
        // made the close-pass test flaky.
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
    )

    private fun haPublisher(scope: kotlinx.coroutines.CoroutineScope, ha: RecordingHaClient) = HaPublisher(
        scope = scope,
        creds = HaCredentials(app),
        rideStats = { RideStatsAccumulator() },
        currentRadarMac = { mac },
        macToSlug = { ConcurrentHashMap() },
        loadKnownDevices = { emptyList() },
        slug = { it.lowercase() },
        newClient = { _, _ -> ha },
    )

    /** A [RadarLinkStateGateway] double recording the link edges in order. */
    private class FakeGateway : RadarLinkStateGateway {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** The device each open was reported for, in order. */
        val openMacs: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val opens get() = events.count { it == "open" }
        val connects get() = events.count { it == "connected" }

        /** Runs inside each disconnect edge, so a test can act mid-teardown. */
        @Volatile var onDisconnect: () -> Unit = {}

        /** Runs inside the connected edge, so a test can hold the loop there. */
        @Volatile var onConnected: () -> Unit = {}

        /** What each disconnect edge carried, in order. */
        val losses: MutableList<LinkLoss?> = Collections.synchronizedList(mutableListOf())
        override fun markLinkOpen(mac: String) {
            events += "open"
            openMacs += mac
        }
        override fun markConnected(): Boolean {
            events += "connected"
            onConnected()
            return false
        }
        override fun markDisconnected(loss: LinkLoss?) {
            events += "disconnected"
            losses += loss
            onDisconnect()
        }

        /** What [snapshot] answers. */
        @Volatile var state = RadarLinkState()
        override fun snapshot(): RadarLinkState = state
    }

    /** Captured handle on the connection the controller opened. */
    private class Link {
        @Volatile var cb: BluetoothGattCallback? = null

        @Volatile var gatt: BluetoothGatt? = null

        @Volatile var openCount = 0

        /** The address of each connection opened, in order. */
        val openedMacs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    }

    private fun TestScope.controller(
        link: Link,
        // A real thread pool for the tests that need two loops to overlap,
        // which the single-threaded test dispatcher never lets happen.
        scope: CoroutineScope = backgroundScope,
        prefs: Prefs = prefs(),
        gateway: RadarLinkStateGateway = FakeGateway(),
        clock: () -> Long = { 0L },
        // Matches production, so a test that does not care about the stamp
        // still exercises the real default rather than a synthetic one.
        wallClock: () -> Long = { System.currentTimeMillis() },
        returnNull: Boolean = false,
        setUp: (BluetoothGatt) -> Unit = ::setUpRadarServices,
        captureLog: CaptureLogManager = CaptureLogManager(externalFilesDir = { null }, captureLoggingEnabled = { false }),
        // Defaults to SUCCESS, which is what a supported Android does. The real
        // reflection call cannot be used here at all: Robolectric has no hidden
        // refresh(), so it always returns false, and every legacy test would
        // pin the refresh-FAILED branch - the one that refuses the fallback -
        // while appearing to test the fallback itself.
        refreshGatt: (BluetoothGatt) -> Boolean = { true },
        macToSlug: MutableMap<String, String> = ConcurrentHashMap(),
        ha: RecordingHaClient = RecordingHaClient(),
        // The real opener, for a test of a connect that throws.
        openGatt: ((android.content.Context, android.bluetooth.BluetoothDevice, Boolean, BluetoothGattCallback, (Throwable) -> Unit) -> BluetoothGatt?)? = null,
    ): RadarLinkController = RadarLinkController(
        context = app,
        scope = scope,
        prefs = prefs,
        captureLog = captureLog,
        overlayPipeline = overlayPipeline(prefs),
        haPublisher = haPublisher(backgroundScope, ha),
        notifications = ServiceNotifications(app) { Prefs(app) },
        linkState = gateway,
        macToSlug = macToSlug,
        slug = { it.lowercase() },
        journal = {
            journal += it
            journalAt += it to testScheduler.currentTime
        },
        clock = clock,
        wallClock = wallClock,
        refreshGatt = refreshGatt,
        openGatt = openGatt ?: { ctx, dev, _, cb, _ ->
            link.openCount++
            link.openedMacs += dev.address
            link.cb = cb
            if (returnNull) {
                null
            } else {
                @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
                val g = dev.connectGatt(ctx, false, cb)
                setUp(g)
                link.gatt = g
                g
            }
        },
        onBondLost = {},
    )

    // ── service maps ─────────────────────────────────────────────────────────

    private val propWrite = BluetoothGattCharacteristic.PROPERTY_WRITE
    private val propWriteNoResp = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
    private val propNotify = BluetoothGattCharacteristic.PROPERTY_NOTIFY
    private val propIndicate = BluetoothGattCharacteristic.PROPERTY_INDICATE
    private val propRead = BluetoothGattCharacteristic.PROPERTY_READ

    private fun char(uuid: UUID, props: Int, cccd: Boolean = false): BluetoothGattCharacteristic {
        val ch = BluetoothGattCharacteristic(
            uuid,
            props,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        if (cccd) {
            ch.addDescriptor(
                BluetoothGattDescriptor(
                    Uuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
        }
        return ch
    }

    private fun addService(gatt: BluetoothGatt, svc: UUID, vararg chars: BluetoothGattCharacteristic) {
        val s = BluetoothGattService(svc, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        chars.forEach { s.addCharacteristic(it) }
        shadowOf(gatt).addDiscoverableService(s)
    }

    /** Full rear-radar service map (config/control/battery/radar/DIS), plus the
     *  2f14 state-notify the radar-light auto-mode subscribes, and with
     *  [with2f12] the settings notify only the debug probe subscribes. */
    private fun setUpRadarServices(gatt: BluetoothGatt) = setUpRadarServices(gatt, with2f12 = false)

    private fun setUpRadarServices(gatt: BluetoothGatt, with2f12: Boolean) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
        )
        val control = listOfNotNull(
            char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true),
            char(Uuids.SETTINGS_14, propNotify, cccd = true),
            if (with2f12) char(Uuids.SETTINGS_12, propNotify, cccd = true) else null,
        )
        addService(gatt, Uuids.SVC_CONTROL, *control.toTypedArray())
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V2, propNotify, cccd = true))
        addService(
            gatt,
            Uuids.SVC_DIS,
            char(Uuids.DIS_MODEL_NUMBER, propRead),
            char(Uuids.DIS_FIRMWARE_REV, propRead),
            char(Uuids.DIS_SERIAL_NUMBER, propRead),
        )
        gatt.discoverServices()
    }

    /** Config service WITHOUT the handshake-TX char: the AMV handshake aborts at
     *  its TX-present check, exercising the quick-reconnect branch. */
    private fun setUpServicesMissingTx(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.HANDSHAKE_RX, propNotify, cccd = true))
        gatt.discoverServices()
    }

    /** A legacy radar: the radar service carries the V1 characteristic and NO
     *  V2 one, and there is no config service, so the handshake aborts at
     *  `tx-char-missing` and the legacy fallback is eligible. */
    private fun setUpLegacyOnlyRadar(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V1, propNotify, cccd = true))
        gatt.discoverServices()
    }

    /** The same legacy radar, plus the standard battery service. That service
     *  is the only battery reading such a radar can give: it aborts before the
     *  setup sequence reaches its own battery step. */
    private fun setUpLegacyOnlyRadarWithBattery(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V1, propNotify, cccd = true))
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propNotify or propRead, cccd = true))
        gatt.discoverServices()
    }

    /** A V2-capable radar whose handshake still aborts: the radar service has
     *  BOTH characteristics, so the fallback must refuse it however the
     *  handshake ends. This is the shape that would be pinned into the legacy
     *  stream if the gate ever regressed. */
    private fun setUpV2RadarWithFailingHandshake(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.HANDSHAKE_RX, propNotify, cccd = true))
        addService(
            gatt,
            Uuids.SVC_RADAR,
            char(Uuids.RADAR_V2, propNotify, cccd = true),
            char(Uuids.RADAR_V1, propNotify, cccd = true),
        )
        gatt.discoverServices()
    }

    /** No `discoverServices()` call, so Robolectric never auto-fires the SUCCESS
     *  `onServicesDiscovered`; the test then injects a FAILURE status by hand. */
    private fun setUpNoDiscover(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.HANDSHAKE_RX, propNotify, cccd = true))
    }

    // ── driving helpers ────────────────────────────────────────────────────────

    /** Bootstrap the connection: drive STATE_CONNECTED, which re-runs
     *  `discoverServices()`. The service-map setup already auto-fired the SUCCESS
     *  `onServicesDiscovered`, so this only covers the connection-state branch. */
    private fun bootstrap(link: Link) {
        val cb = requireNotNull(link.cb) { "openGatt was not called - controller never connected" }
        cb.onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
    }

    /** Background loop answering the reads ShadowBluetoothGatt leaves
     *  unanswered, and every CCCD and the MTU besides, routed through the
     *  controller's own callback. A null [batteryByte] leaves the battery read
     *  unanswered. With [answer2f14] false, once the handshake is complete it
     *  leaves the light-state subscribe unanswered, as [SwallowingLightWrites]
     *  leaves its in-call answer, and goes on answering every other CCCD: those
     *  answers must not complete the held subscribe. */
    private fun TestScope.startDriver(
        link: Link,
        scope: CoroutineScope = backgroundScope,
        batteryByte: Byte? = 0x64,
        answer2f14: Boolean = true,
    ) {
        scope.launch {
            while (isActive) {
                val cb = link.cb
                val gatt = link.gatt
                if (cb != null && gatt != null) {
                    val hold2f14 = !answer2f14 && journalHas("radar handshake complete")
                    cb.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
                    completeCccd(cb, gatt, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX)
                    completeCccd(cb, gatt, Uuids.SVC_CONTROL, Uuids.SETTINGS_ACK)
                    if (!hold2f14) completeCccd(cb, gatt, Uuids.SVC_CONTROL, Uuids.SETTINGS_14)
                    completeCccd(cb, gatt, Uuids.SVC_RADAR, Uuids.RADAR_V2)
                    gatt.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY)?.let {
                        if (batteryByte != null) cb.onCharacteristicRead(gatt, it, byteArrayOf(batteryByte), BluetoothGatt.GATT_SUCCESS)
                        cb.onDescriptorWrite(gatt, it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
                    }
                    gatt.getService(Uuids.SVC_DIS)?.let { dis ->
                        listOf(Uuids.DIS_MODEL_NUMBER, Uuids.DIS_FIRMWARE_REV, Uuids.DIS_SERIAL_NUMBER).forEach { u ->
                            dis.getCharacteristic(u)?.let { cb.onCharacteristicRead(gatt, it, byteArrayOf(0x00), BluetoothGatt.GATT_SUCCESS) }
                        }
                    }
                }
                delay(10)
            }
        }
    }

    private fun completeCccd(cb: BluetoothGattCallback, gatt: BluetoothGatt, svc: UUID, ch: UUID) {
        gatt.getService(svc)?.getCharacteristic(ch)?.getDescriptor(Uuids.CCCD)
            ?.let { cb.onDescriptorWrite(gatt, it, BluetoothGatt.GATT_SUCCESS) }
    }

    /** Push a notify frame onto the controller's channel via its callback. */
    private fun notify(link: Link, svc: UUID, ch: UUID, hex: String) {
        val cb = requireNotNull(link.cb)
        val gatt = requireNotNull(link.gatt)
        cb.onCharacteristicChanged(gatt, gatt.getService(svc).getCharacteristic(ch), hex.hexToBytes())
    }

    /** The four RADAR handshake replies on RX (2811), in await order. */
    private fun feedHandshakeReplies(link: Link) {
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "000600") // AMV open
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "0001000000000000000004000040") // cmd-04
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "0001000000000000000016000000") // cmd-16
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "80000102030405060708090a0b0c0d0e0f1011121314") // devId
    }

    // One 9-byte target struct behind a non-status header: tid 1, CLASS_MODERATE,
    // rangeX 0.0 m, rangeY 5.0 m, speedY -8.0 m/s, lateral-velocity sentinel.
    private val v2TargetFrame = "000001170090011008f080"

    private suspend fun TestScope.pumpUntil(timeoutMs: Long = 30_000, cond: () -> Boolean): Boolean = withTimeoutOrNull(timeoutMs) {
        while (!cond()) {
            runCurrent()
            delay(10)
        }
        true
    } ?: false

    private fun journalHas(needle: String) = journal.toList().any { it.contains(needle) }

    // ── happy path: connect -> handshake -> V2 decode + battery ─────────────────

    @Test fun connectsHandshakesAndDecodesV2() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val p = prefs()
        p.radarLinkProbe = null
        val controller = controller(link, prefs = p, gateway = gateway)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue("openGatt must be called and the callback captured", pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)

        assertTrue("handshake must complete; journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertEquals("the link opens at discovery", 1, gateway.opens)
        assertEquals("a finished handshake is not data", 0, gateway.connects)
        assertFalse("nor is it the stream going live in the journal", journalHas("radar V2 stream live"))

        // A working radar records its table too, so a later report has a
        // baseline to compare an aborting one against.
        assertTrue(pumpUntil { p.radarLinkProbe != null })
        val probe = requireNotNull(p.radarLinkProbe)
        assertTrue("expected the radar service in the table, got: $probe", probe.contains("3200[3204]"))
        assertTrue("expected the completed-handshake outcome, got: $probe", probe.endsWith(" out=handshake-ok"))
        // This construction takes the production stamp source. A maintainer who
        // swapped it for the monotonic clock beside it, or for a constant, would
        // leave every rider a well-formed probe nobody can date.
        val stamp = requireNotNull(probe.removePrefix("since=").substringBefore(' ').toLongOrNull()) {
            "expected a numeric since= stamp, got: $probe"
        }
        val now = System.currentTimeMillis()
        assertTrue("stamp $stamp is not a wall-clock reading (now=$now)", stamp in (now - 600_000)..now)

        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(
            "a V2 target frame must decode onto RadarStateBus",
            pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() },
        )
        val v = RadarStateBus.state.value.vehicles.single()
        assertEquals(1, v.id)
        assertEquals(5, v.distanceM)
        assertEquals(-8f, v.speedMs)
        assertEquals("the first frame marks the radar up", 1, gateway.connects)
        // A battery notify after a second frame is the witness that the loop
        // read that frame: the channel is first in, first out.
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        assertEquals("once per connection, not per frame", 1, gateway.connects)
        // The edge a report reads to tell an open link from a streaming radar.
        assertEquals(1, journal.count { it == "radar V2 stream live" })

        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50") // 0x50 = 80%
        // Waits for the VALUE, not merely for an entry to exist. The handshake
        // publishes its own battery read before this point, so "an entry
        // appeared" is satisfied the moment the link comes up and would let
        // this assert the handshake's reading instead of the notify's.
        assertTrue(
            "battery notify must reach BatteryStateBus",
            pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 80 },
        )
        assertEquals(80, BatteryStateBus.entries.value["testradar"]?.pct)

        // A live link is what lets a granted app set the tail light, and the
        // install is the whole of that wiring. Without this the block could be
        // deleted and every consumer would silently be told "no radar" for the
        // life of the app, with the suite green.
        assertTrue("a connected radar must be reachable by a granted app", RadarControlBridge.available)

        controller.forceReconnect()
    }

    /** A streaming V2 link with [ha] behind the publisher. */
    private suspend fun TestScope.streamingLink(
        ha: RecordingHaClient,
        prefs: Prefs,
        clock: () -> Long = { 0L },
    ): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(link, prefs = prefs, ha = ha, clock = clock)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        return link to controller
    }

    private suspend fun TestScope.assertBatteryStatesSent(ha: RecordingHaClient, expected: List<String>) {
        val sent = pumpUntil { ha.batteryStates("testradar") == expected }
        assertTrue("sends=${ha.sends}", sent)
    }

    @Test fun aBatteryNotifyIsSentToHomeAssistant() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = streamingLink(ha, prefs(paused = false))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertBatteryStatesSent(ha, listOf("60"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertBatteryStatesSent(ha, listOf("60", "59"))
        controller.forceReconnect()
    }

    @Test fun aPausedRiderSendsNoBatteryToHomeAssistant() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = streamingLink(ha, prefs(paused = true))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 59 })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        controller.forceReconnect()
    }

    @Test fun aPausedLegacyLinkSendsNoBatteryToHomeAssistant() = runTest {
        val ha = RecordingHaClient()
        val link = Link()
        val controller = controller(link, prefs = prefs(paused = true), ha = ha, setUp = ::setUpLegacyOnlyRadarWithBattery)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        controller.forceReconnect()
    }

    // ── a Home Assistant send that never answers ────────────────────────────────

    /** Holds [slug]'s battery state send until [release] completes, deaf to
     *  cancellation when [ignoringCancel]. */
    private fun hangBatterySend(ha: RecordingHaClient, slug: String, release: CompletableDeferred<Unit>, ignoringCancel: Boolean = false) {
        ha.answer = { topic, _ ->
            if (topic == "bikeradar/$slug/battery") {
                if (ignoringCancel) withContext(NonCancellable) { release.await() } else release.await()
            }
            true
        }
    }

    /** One V2 target, tid 1, [metres] behind and closing at 8 m/s. */
    private fun v2FrameAt(metres: Int): String {
        val packed = (metres * 10) shl 11
        return "00000117" + "%02x%02x%02x".format(packed and 0xFF, (packed shr 8) and 0xFF, packed shr 16) + "1008f080"
    }

    /** Feeds one frame every 100 ms for 8 s, at 100 m, 101 m and on, and
     *  returns the distances not yet on RadarStateBus 100 ms after their frame. */
    private suspend fun TestScope.framesLateOnTheBus(feed: (metres: Int) -> Unit): List<Int> {
        val late = mutableListOf<Int>()
        val start = testScheduler.currentTime
        for (i in 0 until 80) {
            val metres = 100 + i
            val due = start + i * 100L
            if (due > testScheduler.currentTime) delay(due - testScheduler.currentTime)
            feed(metres)
            if (!pumpUntil(timeoutMs = 100) { RadarStateBus.state.value.vehicles.any { it.distanceM == metres } }) late += metres
        }
        return late
    }

    @Test fun aHungBatterySendDoesNotHoldTheRadarFrames() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangBatterySend(ha, "testradar", release)
        val (link, controller) = streamingLink(ha, prefs(paused = false), clock = { 1_000L + testScheduler.currentTime })
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertBatteryStatesSent(ha, listOf("60"))

        val late = framesLateOnTheBus { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(it)) }
        assertEquals("frames still off the bus 100 ms after they arrived", emptyList<Int>(), late)
        assertFalse("journal=$journal", journalHas("stream silent"))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(200))
        assertTrue(pumpUntil(timeoutMs = 100) { RadarStateBus.state.value.vehicles.any { it.distanceM == 200 } })
        release.complete(Unit)
        controller.forceReconnect()
    }

    @Test fun aHungBatterySendDoesNotHoldTheLegacyFrames() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangBatterySend(ha, "testradar", release)
        val link = Link()
        val controller = controller(
            link,
            prefs = prefs(paused = false),
            ha = ha,
            setUp = ::setUpLegacyOnlyRadarWithBattery,
            clock = { 1_000L + testScheduler.currentTime },
        )
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertBatteryStatesSent(ha, listOf("60"))

        val late = framesLateOnTheBus { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "0281%02x00".format(it)) }
        assertEquals("frames still off the bus 100 ms after they arrived", emptyList<Int>(), late)
        assertFalse("journal=$journal", journalHas("stream silent"))
        release.complete(Unit)
        controller.forceReconnect()
    }

    @Test fun aLinkEndsWhileABatterySendHangsDeafToCancellation() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangBatterySend(ha, "testradar", release, ignoringCancel = true)
        val (link, controller) = streamingLink(ha, prefs(paused = false))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertBatteryStatesSent(ha, listOf("60"))

        val moved = withTimeoutOrNull(5_000L) { controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac)) }
        assertTrue("the old loop must end with the send still hung", moved != null)
        assertTrue(pumpUntil { link.openCount == 2 })
        release.complete(Unit)
        controller.forceReconnect()
    }

    @Test fun theHandshakesBatteryReadMapsTheRadarToItsSlug() = runTest {
        // A picked radar finds its battery row through this entry.
        val link = Link()
        val slugs = ConcurrentHashMap<String, String>()
        val controller = controller(link, macToSlug = slugs)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertEquals(mapOf(mac to "testradar"), slugs.toMap())
        controller.forceReconnect()
    }

    @Test fun theRadarGoingAwayTakesTheGrantedAppsReachWithIt() = runTest {
        // The handler captures this GATT, so one left installed after teardown
        // either writes to a dead link or holds it from being collected. The
        // honest answer once the radar has gone is that there is nothing to
        // talk to.
        val link = Link()
        val controller = controller(link, prefs = prefs(), gateway = FakeGateway())
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("handshake must complete; journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertTrue(RadarControlBridge.available)

        // Cancels the connection coroutine, whose `finally` runs the same
        // teardown a service stop does.
        controller.forceReconnect()

        assertTrue("teardown must take the handler with it", pumpUntil { !RadarControlBridge.available })
    }

    // ── a pin moved while a link runs ───────────────────────────────────────────

    private val pinnedMac = "11:22:33:44:55:66"

    /** Stores the pin, then has the link follow it, as the service does. */
    private suspend fun RadarLinkController.pinAndFollow(pinName: String, pinMac: String, bondedMacs: Set<String>) {
        Prefs(app).radarMac = pinMac
        followPin(pinName, pinMac, bondedMacs)
    }

    @Test fun aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val root = Files.createTempDirectory("radar-capture-pin").toFile()
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, gateway = gateway, captureLog = capture)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { gateway.connects == 1 })
        val oldGatt = requireNotNull(link.gatt)
        val oldCb = requireNotNull(link.cb)

        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))

        // Joined: the old link's teardown is done before the pinned one opens,
        // so it cannot mark the new radar down or take its tail-light handler.
        assertEquals(listOf("open", "connected", "disconnected"), gateway.events.toList())
        assertEquals(1, link.openCount)
        assertFalse(RadarControlBridge.available)
        assertTrue(journalHas("radar link moving to the pinned radar"))

        assertTrue(pumpUntil { link.openCount == 2 })
        assertEquals(pinnedMac, requireNotNull(link.gatt).device.address)
        assertTrue(journalHas("radar link start Pinned"))
        // A frame still arriving on the old link reaches nobody, the pinned
        // radar's capture included.
        oldCb.onCharacteristicChanged(oldGatt, oldGatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2), v2FrameAt(42).hexToBytes())
        pumpUntil(timeoutMs = 300) { false }
        assertTrue(RadarStateBus.state.value.vehicles.isEmpty())

        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("events=${gateway.events}", pumpUntil { gateway.connects == 2 })
        capture.flushNow()
        val pinned = File(root, CaptureLogManager.CAPTURE_DIR).listFiles { f -> f.name.endsWith(".log") }!!.single().readLines()
        val pinnedFrames = pinned.map { it.split(" ") }.filter { it.size == 3 && it[1] == "3204" }.map { it[2] }
        assertEquals("lines=$pinned", listOf(v2TargetFrame), pinnedFrames)
        assertEquals("the pinned radar's first frame is the last edge", "connected", gateway.events.last())
        // Each open names its own radar, so the pinned one starts its own
        // connecting stretch rather than inheriting the old one's.
        assertEquals(listOf(mac, pinnedMac), gateway.openMacs.toList())
        // The old link's disconnect, called back late, does not mark the
        // pinned radar down.
        oldCb.onConnectionStateChange(oldGatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertEquals("events=${gateway.events}", "connected", gateway.events.last())
        controller.forceReconnect()
    }

    @Test fun aSightingDuringTheCutStartsNothingBesideTheOldTeardown() = runTest {
        // The pinned radar's own sighting can land while the old loop is still
        // tearing down; a second loop then would race that teardown.
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        var startsDuringTeardown = -1
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            controller.start("Pinned", pinnedMac)
            startsDuringTeardown = journal.count { it == "radar link start Pinned" }
        }

        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))

        assertEquals("a start inside the old loop's teardown must wait", 0, startsDuringTeardown)
        assertEquals(1, journal.count { it == "radar link start Pinned" })
        controller.forceReconnect()
    }

    // ── a start while a cancelled loop still tears down ─────────────────────────

    /** Polls in real time, for the tests whose loops run on [realPool]. */
    private fun waitReal(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    /** Runs [body] with a controller on a real pool, as production's IO
     *  dispatcher is, and the old loop's teardown held at its first
     *  disconnect edge until [body] releases it. */
    private fun TestScope.withHeldTeardown(body: (RadarLinkController, Link, release: () -> Unit) -> Unit) {
        val pool = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
        val realPool = CoroutineScope(SupervisorJob() + pool)
        val release = CountDownLatch(1)
        try {
            val link = Link()
            val gateway = FakeGateway()
            // Discovery never completes, so the first loop parks until cancelled.
            val controller = controller(link, gateway = gateway, setUp = ::setUpNoDiscover, scope = realPool)
            controller.start("TestRadar", mac)
            assertTrue(waitReal(5_000) { link.cb != null })
            val held = CountDownLatch(1)
            gateway.onDisconnect = {
                gateway.onDisconnect = {}
                held.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "the held teardown was never released" }
            }
            controller.forceReconnect()
            assertTrue("the old loop's teardown must reach its disconnect edge", held.await(5, TimeUnit.SECONDS))
            body(controller, link) { release.countDown() }
        } finally {
            release.countDown()
            // Joined, so no loop's cleanup lands in the next test.
            runBlocking { withTimeout(10_000) { realPool.coroutineContext.job.cancelAndJoin() } }
            pool.close()
        }
    }

    @Test fun aStartDuringTheTeardownWaitsForIt() = runTest {
        withHeldTeardown { controller, link, release ->
            controller.start("TestRadar", mac)
            val openedBeside = waitReal(1_000) { link.openCount >= 2 }
            release()
            assertFalse("a second loop opened while the first was tearing down", openedBeside)
            assertTrue("the start is not dropped", waitReal(5_000) { link.openCount == 2 })
            waitReal(200) { false }
            assertEquals("the old teardown must not unname the new link", mac, controller.currentRadarMac)
        }
    }

    @Test fun aStartCancelledWhileItWaitsOpensNothing() = runTest {
        withHeldTeardown { controller, link, release ->
            controller.start("TestRadar", mac)
            // Long enough for it to be waiting on the lock, not cancelled
            // before it ever ran.
            waitReal(300) { false }
            controller.forceReconnect()
            controller.start("Pinned", pinnedMac)
            val openedBeside = waitReal(1_000) { link.openCount >= 2 }
            release()
            assertFalse("nothing may open while the first loop tears down", openedBeside)
            // The lock orders the opens, so the last start's open comes last.
            assertTrue(waitReal(5_000) { pinnedMac in link.openedMacs })
            assertEquals("the cancelled start must never open a link", listOf(mac, pinnedMac), link.openedMacs.toList())
        }
    }

    @Test fun theNewRadarsLightIsNotHeldByAnOverrideOfTheOldOne() = runTest {
        // A manual press on the old radar's light is about that unit; carried
        // over, it would hold the pinned radar's auto-mode off for the deadband.
        ShadowLog.clear()
        fun lightSets() = ShadowLog.getLogsForTag("BikeRadar.Radar").count { it.msg.startsWith("radar light ") && it.msg.contains(" applied=") }
        val link = Link()
        val controller = controller(link, prefs = prefs(radarLightAutoMode = true))
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("the first radar's light is set", pumpUntil { lightSets() == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff01") // baseline: slot 0
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff01") // the rider's press
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertTrue(pumpUntil { link.openCount == 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        assertTrue("the pinned radar's light must be set too", pumpUntil { lightSets() == 2 })
        controller.forceReconnect()
    }

    @Test fun aStartForAPairedRadarEndsALinkToAnUnpairedOne() = runTest {
        // An address the paired list no longer holds never ends its own loop.
        // A press on its light is about that unit, so it does not carry over.
        ShadowLog.clear()
        fun lightSets() = ShadowLog.getLogsForTag("BikeRadar.Radar").count { it.msg.startsWith("radar light ") && it.msg.contains(" applied=") }
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, prefs = prefs(radarLightAutoMode = true), gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("the first radar's light is set", pumpUntil { lightSets() == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff01") // baseline: slot 0
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff01") // the rider's press
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        // Still listed, so it keeps its link.
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(1, link.openCount)
        assertFalse(journalHas("is not paired"))

        controller.start("Other", pinnedMac, setOf(pinnedMac))
        assertTrue(journalHas("radar link moving: the linked radar is not paired"))
        assertTrue("the old loop must end and the new one open", pumpUntil { link.openCount == 2 })
        assertEquals(pinnedMac, requireNotNull(link.gatt).device.address)
        assertEquals("the old teardown comes first", listOf("open", "connected", "disconnected"), gateway.events.toList().take(3))
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        assertTrue("the new radar's light must be set too", pumpUntil { lightSets() == 2 })
        controller.forceReconnect()
    }

    /** Whether another paired radar's start takes the link after [starts], each
     *  for [mac] with its guess. */
    private suspend fun TestScope.anotherTakesTheLinkAfter(vararg starts: Boolean): Boolean {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        starts.forEach { controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = it) }
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        pumpUntil(timeoutMs = 300) { false }
        controller.forceReconnect()
        assertEquals(mac, link.openedMacs.first())
        return pinnedMac in link.openedMacs
    }

    @Test fun aGuessGivesWayUntilItsRadarIsNamed() = runTest {
        assertTrue("nothing has seen it", anotherTakesTheLinkAfter(true))
        // The service's start with no sighting and its cache replay race.
        assertFalse("named after the guess", anotherTakesTheLinkAfter(true, false))
        assertFalse("named before it", anotherTakesTheLinkAfter(false, true))
        assertFalse("never a guess", anotherTakesTheLinkAfter(false))
    }

    @Test fun aGuessNeverTakesAnotherLink() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = true)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac), guess = true)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf(mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    @Test fun aGuessOnAStalePairedListLeavesARunningLoopAlone() = runTest {
        // Its list was read before the running loop's radar was paired.
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), justPaired = true)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.start("Other", pinnedMac, setOf(pinnedMac), guess = true)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf(mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    /** A guess past its handshake, with a first frame in if [streaming]. */
    private suspend fun TestScope.aGuessPastItsHandshake(streaming: Boolean): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = true)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        if (streaming) {
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            assertTrue("journal=$journal", pumpUntil { journalHas("radar V2 stream live") })
        }
        return link to controller
    }

    @Test fun aGuessThatNeverStreamedGivesWayToASighting() = runTest {
        val (link, controller) = aGuessPastItsHandshake(streaming = false)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        assertTrue("journal=$journal", pumpUntil { pinnedMac in link.openedMacs })
        controller.forceReconnect()
    }

    @Test fun aGuessThatStreamedKeepsItsLinkFromASightingAfterADropToo() = runTest {
        val (link, controller) = aGuessPastItsHandshake(streaming = true)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals(setOf(mac), link.openedMacs.toSet())
        controller.forceReconnect()
    }

    @Test fun aGuessThatStreamedGivesWayToAPairing() = runTest {
        // A spare left switched on at home, while the bike's radar is paired again.
        val (link, controller) = aGuessPastItsHandshake(streaming = true)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac), justPaired = true)
        assertTrue("journal=$journal", pumpUntil { pinnedMac in link.openedMacs })
        controller.forceReconnect()
    }

    @Test fun aPinTheLinkAlreadyHasOrCannotSeeLeavesTheLinkAlone() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })

        // The linked radar in another case, and a pin a failed bonded read
        // cannot confirm: neither may cut a radar that is covering the rider.
        controller.pinAndFollow("TestRadar", mac.lowercase(), setOf(mac))
        controller.pinAndFollow("Pinned", pinnedMac, emptySet())

        assertTrue(controller.isActive())
        assertEquals(1, link.openCount)
        assertFalse(gateway.events.contains("disconnected"))
        assertFalse(journalHas("moving to the pinned radar"))

        // A link that has ended is not moved: the service starts the pinned one
        // (`BikeRadarServiceSmokeTest.aPinSetWhileNoLinkRunsStartsALinkToIt`).
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertFalse(controller.isActive())
        assertFalse(journalHas("radar link start Pinned"))
    }

    /** A follow carrying [pinnedMac] arrives with the link on [mac], both
     *  paired, and [storedPin] the rider's pin by then. */
    private suspend fun TestScope.aLateFollowLeavesTheLinkAlone(storedPin: String?) {
        val link = Link()
        val gateway = FakeGateway()
        val p = prefs().apply { radarMac = storedPin }
        val controller = controller(link, prefs = p, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })

        controller.followPin("Pinned", pinnedMac, setOf(mac, pinnedMac))
        pumpUntil(timeoutMs = 300) { false }

        assertTrue(controller.isActive())
        assertEquals("journal=$journal", listOf(mac), link.openedMacs.toList())
        assertFalse("events=${gateway.events}", gateway.events.contains("disconnected"))
        assertFalse("journal=$journal", journalHas("moving to the pinned radar"))
        controller.forceReconnect()
    }

    @Test fun aFollowOfAPinTheRiderHasSinceChangedLeavesTheLinkAlone() = runTest {
        aLateFollowLeavesTheLinkAlone(storedPin = mac)
    }

    @Test fun aFollowOfAPinSinceClearedLeavesTheLinkAlone() = runTest {
        aLateFollowLeavesTheLinkAlone(storedPin = null)
    }

    @Test fun aPinStoredAgainInAnotherCaseIsStillFollowed() = runTest {
        val link = Link()
        val p = prefs().apply { radarMac = mac.lowercase() }
        val controller = controller(link, prefs = p)
        startDriver(link)
        controller.start("Other", pinnedMac)
        assertTrue(pumpUntil { link.cb != null })

        controller.followPin("TestRadar", mac, setOf(mac, pinnedMac))

        assertTrue(pumpUntil { link.openCount == 2 })
        assertEquals(listOf(pinnedMac, mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    // ── radar-light auto-mode set + 2f14 override branch ────────────────────────

    @Test fun radarLightAutoModeRunsAndProcessesStateNotify() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, prefs = prefs(radarLightAutoMode = true), gateway = gateway)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })

        // 2f14 mode-state frames: first sets the override baseline, the slot change
        // trips the override branch. A V2 frame landing after them proves the loop
        // processed both and kept decoding.
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff01") // baseline: slot 0
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff01") // slot 1: override
        // Neither these nor a battery notify is radar data, so none marks the
        // radar up; a radar that sends them and no 3204 frame covers nothing.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 80 })
        assertEquals(0, gateway.connects)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)

        assertTrue(
            "the loop must keep decoding V2 after the 2f14 frames",
            pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() },
        )
        assertEquals(1, gateway.connects)
        controller.forceReconnect()
    }

    // ── the connection log says what the tail light was told ────────────────────

    /** Each auto-mode set away from its default and from the other: the phase
     *  depends on the real clock, so a line must name the mode of its phase.
     *  Not paused, since a pause holds the failure tone back. */
    private fun autoLightPrefs() = prefs(radarLightAutoMode = true, paused = false).apply {
        radarLightDayMode = RadarLightMode.SOLID
        radarLightNightMode = RadarLightMode.PELOTON
    }

    private fun autoLightLine(applied: Boolean) = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) applied=$applied""")

    private fun autoLightLines() = journal.toList().filter { it.startsWith("radar light ") && " applied=" in it && "another app" !in it }

    /** The journal's record of each failure report that alerted in full. */
    private fun alertedLines() = journal.toList().filter { it.startsWith("radar light ") && it.endsWith(" alerted") }

    private val alertedLine = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) alerted""")

    private val heldLine = "radar light left alone: a slot change holds it"

    @Test fun anAutoModeWriteIsJournalledWithItsModeAndResult() = runTest {
        val link = Link()
        val controller = controller(link, prefs = autoLightPrefs())
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().isNotEmpty() })
        assertTrue("journal=$journal", autoLightLine(applied = true).matches(autoLightLines().single()))
        assertFalse("nothing is holding the light; journal=$journal", journalHas(heldLine))
        controller.forceReconnect()
    }

    /** The full radar table, with a control characteristic that refuses writes. */
    private fun setUpRadarRefusingLightWrites(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
        )
        addService(
            gatt,
            Uuids.SVC_CONTROL,
            char(Uuids.SETTINGS_ACK, propIndicate, cccd = true),
            char(Uuids.SETTINGS_14, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V2, propNotify, cccd = true))
        addService(
            gatt,
            Uuids.SVC_DIS,
            char(Uuids.DIS_MODEL_NUMBER, propRead),
            char(Uuids.DIS_FIRMWARE_REV, propRead),
            char(Uuids.DIS_SERIAL_NUMBER, propRead),
        )
        gatt.discoverServices()
    }

    @Test fun anAutoModeWriteTheRadarRefusesIsJournalledAsRefused() = runTest {
        ShadowLog.clear()
        val link = Link()
        val controller = controller(link, prefs = autoLightPrefs(), setUp = ::setUpRadarRefusingLightWrites)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { lightSetLogged(applied = false) })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals("nothing before the radar streams again; journal=$journal", emptyList<String>(), autoLightLines())
        assertFalse(radarLightFailNotified())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().isNotEmpty() })
        assertTrue("journal=$journal", autoLightLine(applied = false).matches(autoLightLines().single()))
        // The rider hears and sees it, on a link that is still up.
        assertTrue(pumpUntil { radarLightFailNotified() })
        assertTrue(pumpUntil { nackTones() == 1 })
        controller.forceReconnect()
    }

    /** The controller's logcat line for a finished auto-mode set, written
     *  whatever the journal then says about it. */
    private fun lightSetLogged(applied: Boolean) = ShadowLog.getLogsForTag("BikeRadar.Radar").any {
        it.msg.startsWith("radar light ") && it.msg.endsWith(" applied=$applied")
    }

    private fun endedLines() = journal.toList().filter { it.startsWith("radar light ") && it.endsWith(" ended with the link") }

    /** A set whose tries all failed on a link that then ended before the
     *  radar streamed again. */
    private fun failedThenEndedLines() = journal.toList().filter { it.startsWith("radar light ") && it.endsWith(" failed before the link ended") }

    private val failedThenEndedLine = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) failed before the link ended""")

    @Test fun aFrameAfterTheAppEndedTheLinkReportsNoFailure() = runTest {
        // The watchdog ends the link and the stack does not call the disconnect
        // back, so the loop runs on until the app ends the link itself, and
        // reads a late frame first.
        ShadowLog.clear()
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, prefs = autoLightPrefs(), setUp = ::setUpRadarRefusingLightWrites, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { lightSetLogged(applied = false) })
        runCurrent()
        clockMs.set(8_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("V2 stream silent") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("journal=$journal", pumpUntil { failedThenEndedLines().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertTrue("journal=$journal", failedThenEndedLine.matches(failedThenEndedLines().single()))
        assertEquals("journal=$journal", emptyList<String>(), endedLines())
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    // ── the failure tone waits for the audio to be free ─────────────────────────

    /** A link whose light refused all three tries, waiting for the frame that
     *  shows the radar still streaming. A connection for which [refusesOn]
     *  (counted from 1) returns false accepts every light write. */
    private suspend fun TestScope.aRefusedSet(
        prefs: Prefs = autoLightPrefs(),
        wallClock: () -> Long = { System.currentTimeMillis() },
        gateway: RadarLinkStateGateway = FakeGateway(),
        clock: () -> Long = { 0L },
        refusesOn: (connection: Int) -> Boolean = { true },
    ): Pair<Link, RadarLinkController> {
        ShadowLog.clear()
        val link = Link()
        val setUp: (BluetoothGatt) -> Unit = { g -> if (refusesOn(link.openCount)) setUpRadarRefusingLightWrites(g) else setUpRadarServices(g) }
        val controller = controller(link, prefs = prefs, gateway = gateway, setUp = setUp, wallClock = wallClock, clock = clock)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { lightSetLogged(applied = false) })
        return link to controller
    }

    /** A status frame: the radar streaming, with no car for a cue to sound for. */
    private fun streams(link: Link) = notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, "0100")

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

    /** Records each post of the tail-light failure notification, as silent or
     *  alerting, with how many failure tones had played before it. The shadow
     *  keeps only the latest post per id, so this is what shows how many posts
     *  a report made and whether its alerting post came before its tone. */
    @Implements(android.app.NotificationManager::class)
    class RecordingNotifications : ShadowNotificationManager() {
        @Implementation
        override fun notify(tag: String?, id: Int, notification: android.app.Notification) {
            if (notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Tail light") {
                val kind = if (notification.group == "silent") "silent" else "alerting"
                val tones = ShadowToneGenerator.getPlayedTones().count { it.type() == ToneGenerator.TONE_PROP_NACK }
                posts += "$kind after $tones tones"
            }
            super.notify(tag, id, notification)
        }

        companion object {
            val posts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        }
    }

    private fun posts() = RecordingNotifications.posts.toList()

    private val silentOnly = listOf("silent after 0 tones")

    private val silentThenAlerting = listOf("silent after 0 tones", "alerting after 0 tones")

    /** The tail-light failure notification as last posted. */
    private fun radarLightFail(): android.app.Notification {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        return shadowOf(nm).allNotifications.single {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Tail light"
        }
    }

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

    /** Tail-light sets that failed, the connect-time ones and the switches, as
     *  logcat records them whether or not a report follows. */
    private fun failedSetsLogged() = ShadowLog.getLogsForTag("BikeRadar.Radar").count {
        it.msg.startsWith("radar light ") && it.msg.endsWith(" applied=false")
    }

    /** The radar drops the link; the next connection runs to its handshake,
     *  with [beforeHandshake] run once the old link has torn down. */
    private suspend fun TestScope.reconnect(link: Link, beforeHandshake: () -> Unit = {}) {
        val opened = link.openCount
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount > opened })
        beforeHandshake()
        bootstrap(link)
        feedHandshakeReplies(link)
    }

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
        // Back past the press's deadband, so the next connection sets the light again.
        reconnect(link) { clockMs.set(201_000L) }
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
        // Off for exactly the default 30 min new-ride gap.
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
    fun theNewRideGapIsTheRidersOwn() = runTest {
        // A 7 min gap set by the rider: off 6 min is the same ride, off 7 min
        // a new one.
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val p = autoLightPrefs().apply { radarLongOfflineThresholdMinutes = 7 }
        val gateway = rideGateway(p, clockMs)
        val (link, controller) = anAlertedFailureOnARide(p, gateway)
        offFor(link, clockMs, offMs = 360_000L, failures = 2)
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        offFor(link, clockMs, offMs = 420_000L, failures = 3)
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

    @Test fun aFrameConsumedDuringTheDropReportsNoFailure() = runTest {
        // The frame reaches the loop inside the disconnect callback: the link
        // already reads down, and the teardown has not yet cancelled the wait.
        val gateway = FakeGateway()
        val (link, controller) = aRefusedSet(gateway = gateway)
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            streams(link)
            testScheduler.runCurrent()
        }
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertTrue("journal=$journal", failedThenEndedLine.matches(failedThenEndedLines().single()))
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test fun aPressAfterAFailedSetReportsNothing() = runTest {
        // The press lands after the last try failed and before the frame that
        // would report the failure.
        val (link, controller) = aRefusedSet()
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        streams(link)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertEquals("journal=$journal", emptyList<String>(), endedLines() + failedThenEndedLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsRequestAfterAFailedSetReportsNothing() = runTest {
        val (link, controller) = aRefusedSet()
        val binder = Thread { RadarControlBridge.set(RadarLightMode.DAY_FLASH) }
        binder.start()
        val end = System.nanoTime() + 10_000_000_000L
        while (binder.isAlive && System.nanoTime() < end) {
            testScheduler.advanceTimeBy(10)
            runCurrent()
            Thread.sleep(1)
        }
        assertFalse("the app's request never returned", binder.isAlive)
        streams(link)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    private fun radarLightFailNotified(): Boolean {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        return shadowOf(nm).allNotifications.any {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Tail light"
        }
    }

    private fun nackTones() = ShadowToneGenerator.getPlayedTones().count { it.type() == ToneGenerator.TONE_PROP_NACK }

    @Test fun aLinkLostDuringTheLightSetSoundsNoLightFailure() = runTest {
        // Its last write is failed by the disconnect, not by the light, so the
        // set ended with the link rather than failing before it.
        val link = Link()
        val controller = controller(
            link,
            prefs = autoLightPrefs(),
            setUp = slowLightRadar(swallowedWrites = Int.MAX_VALUE),
            clock = { 1_000L + testScheduler.currentTime },
        )
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        feeder.cancel()
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertTrue("journal=$journal", endedLine.matches(endedLines().single()))
        assertEquals("journal=$journal", emptyList<String>(), failedThenEndedLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test fun aLastTryTheDropFailsEndsWithTheLink() = runTest {
        // The drop fails the third try's write, and the set reads the failure
        // before the teardown cancels it: the link's end failed that try, not
        // the light.
        val gateway = FakeGateway()
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE, gateway = gateway)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            val gatt = requireNotNull(link.gatt)
            val ack = gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_ACK)
            requireNotNull(link.cb).onCharacteristicWrite(gatt, ack, BluetoothGatt.GATT_FAILURE)
            testScheduler.runCurrent()
        }
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertTrue("journal=$journal", endedLine.matches(endedLines().single()))
        assertEquals("journal=$journal", emptyList<String>(), failedThenEndedLines())
        controller.forceReconnect()
    }

    private val endedLine = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) ended with the link""")

    @Test fun autoModeOffJournalsNoLightLine() = runTest {
        val link = Link()
        val controller = controller(link, prefs = prefs(radarLightAutoMode = false))
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        assertFalse("journal=$journal", journalHas("radar light "))
        controller.forceReconnect()
    }

    @Test fun aButtonPressAndTheReconnectItHoldsAreJournalled() = runTest {
        val link = Link()
        val controller = controller(link, prefs = autoLightPrefs())
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { autoLightLines().size == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        // First in, first out: the battery reading is the witness that the
        // loop has read the baseline.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        assertFalse("a baseline is not a press; journal=$journal", journalHas("radar light slot changed"))
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        assertFalse("journal=$journal", journalHas(heldLine))

        // Back inside the deadband, so the press still holds and nothing is set.
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journal.count { it == heldLine } == 1 })
        assertEquals("journal=$journal", 1, autoLightLines().size)
        controller.forceReconnect()
    }

    @Test fun aPressHoldsAcrossARestartOfTheSameLink() = runTest {
        // Only a start that replaced another radar's link clears the override;
        // a fresh loop for the same radar keeps the press inside the deadband.
        val link = Link()
        val controller = controller(link, prefs = autoLightPrefs())
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { autoLightLines().size == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil { journalHas("radar light slot changed on the radar") })

        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.openCount == 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journal.count { it == heldLine } == 1 })
        assertEquals("journal=$journal", 1, autoLightLines().size)
        controller.forceReconnect()
    }

    /** A press and a drop at 1 s on the clock, then an attempt at [backAtMs]
     *  that fails its handshake, then one that completes it. */
    private suspend fun TestScope.aPressThenAFailedAttemptAt(backAtMs: Long): RadarLinkController {
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val setUp: (BluetoothGatt) -> Unit = { g ->
            if (link.openCount == 2) {
                clockMs.set(backAtMs)
                setUpServicesMissingTx(g)
            } else {
                setUpRadarServices(g)
            }
        }
        val controller = controller(link, prefs = autoLightPrefs(), setUp = setUp, clock = { clockMs.get() }, wallClock = { midday })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { autoLightLines().size == 1 })
        aPressIsSeen(link)

        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue("journal=$journal", pumpUntil { link.openCount == 3 })
        assertEquals("journal=$journal", 1, journal.count { it.startsWith("radar handshake aborted at tx-char-missing") })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journal.count { it == "radar handshake complete" } == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        return controller
    }

    @Test fun aFailedAttemptDoesNotRestartThePressesTimeLimit() = runTest {
        val controller = aPressThenAFailedAttemptAt(121_000L)
        assertFalse("journal=$journal", journalHas(heldLine))
        assertEquals("journal=$journal", 2, autoLightLines().size)
        assertTrue("journal=$journal", autoLightLine(applied = true).matches(autoLightLines().last()))
        controller.forceReconnect()
    }

    @Test fun aPressHoldsAcrossAFailedAttemptInsideItsTimeLimit() = runTest {
        val controller = aPressThenAFailedAttemptAt(120_999L)
        assertEquals("journal=$journal", 1, journal.count { it == heldLine })
        assertEquals("journal=$journal", 1, autoLightLines().size)
        controller.forceReconnect()
    }

    @Test fun aPressAfterAnEarlierLongDropHoldsAcrossAShortOne() = runTest {
        // Down 200 s before the press and 1 s after it.
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, prefs = autoLightPrefs(), clock = { clockMs.get() }, wallClock = { midday })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { autoLightLines().size == 1 })

        reconnect(link) { clockMs.set(201_000L) }
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 2 })
        aPressIsSeen(link)

        reconnect(link) { clockMs.set(202_000L) }
        assertTrue("journal=$journal", pumpUntil { journal.count { it == "radar handshake complete" } == 3 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("journal=$journal", 1, journal.count { it == heldLine })
        assertEquals("journal=$journal", 2, autoLightLines().size)
        controller.forceReconnect()
    }

    @Test fun aLightStateWaitingAtTheLoopsStartIsTheNewLinksBaseline() = runTest {
        // The slot moved while the link was down. The loop reads that state
        // before the setup job runs, so the old link's baseline must be gone.
        val link = Link()
        val controller = controller(link, prefs = autoLightPrefs())
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { autoLightLines().size == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline: slot 0
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })

        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount == 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        // Behind the handshake's last reply, so it is the loop's first frame.
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // slot 1
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 59 })
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 2 })
        assertFalse("journal=$journal", journalHas("radar light slot changed"))
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsWriteIsJournalledAsTheirs() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        // Blocks its caller as the binder thread is blocked, and the write
        // needs this thread to pump the queue. Real time, because the caller
        // runs on the real clock and pumpUntil's budget is virtual.
        fun write(mode: RadarLightMode) {
            val binder = Thread { RadarControlBridge.set(mode) }
            binder.start()
            val end = System.nanoTime() + 10_000_000_000L
            while (binder.isAlive && System.nanoTime() < end) {
                runCurrent()
                Thread.sleep(1)
            }
            assertFalse("the write never returned", binder.isAlive)
        }
        fun lines() = journal.toList().filter { "another app" in it }
        val peloton = "radar light set for another app mode=PELOTON applied=true"
        val solid = "radar light set for another app mode=SOLID applied=true"
        write(RadarLightMode.PELOTON)
        write(RadarLightMode.PELOTON)
        assertEquals(listOf(peloton), lines())
        write(RadarLightMode.SOLID)
        write(RadarLightMode.PELOTON)
        assertEquals("a changed mode is logged, and so is a return to the earlier one", listOf(peloton, solid, peloton), lines())
        // The same mode with a different answer is a change too.
        requireNotNull(link.gatt).getService(Uuids.SVC_CONTROL).characteristics.removeAll { it.uuid == Uuids.SETTINGS_ACK }
        write(RadarLightMode.PELOTON)
        assertEquals("radar light set for another app mode=PELOTON applied=false", lines().last())
        assertEquals(4, lines().size)
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsChoiceStandsOverTheConnectTimeSet() = runTest {
        // The app sets the light while the set's first try goes unanswered. Its
        // write waits behind that try in the queue; the set must not try again
        // after it.
        val (link, controller) = slowLightLink(swallowedWrites = 1)
        // Streaming, so the watchdog leaves this link up.
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        val answer = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        val binder = Thread { answer.set(RadarControlBridge.set(RadarLightMode.DAY_FLASH)) }
        binder.start()
        // Virtual time for the queue's 5 s op timeout, real time for the binder
        // thread's own 6 s wait.
        val end = System.nanoTime() + 10_000_000_000L
        while (binder.isAlive && System.nanoTime() < end) {
            testScheduler.advanceTimeBy(10)
            runCurrent()
            Thread.sleep(1)
        }
        assertEquals(true, answer.get())
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", 2, lightWrites().size)
        assertEquals("the app's mode is the last written", "light 06090113", lightWrites()[1])
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertFalse(radarLightFailNotified())
        feeder.cancel()

        // On the next connection the set runs again.
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount == 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        assertTrue("journal=$journal", autoLightLine(applied = true).matches(autoLightLines().single()))
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsUnansweredWriteStillStopsTheConnectTimeSet() = runTest {
        // Every light write goes unanswered, the app's included. The app's
        // request alone stops the set, with nothing reported.
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        // Streaming, so a failure the set reported would be posted.
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        val answer = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        val binder = Thread { answer.set(RadarControlBridge.set(RadarLightMode.DAY_FLASH)) }
        binder.start()
        val end = System.nanoTime() + 10_000_000_000L
        while (binder.isAlive && System.nanoTime() < end) {
            testScheduler.advanceTimeBy(10)
            runCurrent()
            Thread.sleep(1)
        }
        assertEquals(false, answer.get())
        pumpUntil(timeoutMs = 20_000) { false }
        assertFalse("journal=$journal", radarLightFailNotified())
        assertEquals("ops=$gattOps", 2, lightWrites().size)
        assertEquals("the app's mode is the last written", "light 06090113", lightWrites()[1])
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        feeder.cancel()
        controller.forceReconnect()
    }

    @Test fun aPressBeforeTheFirstTryStopsTheSet() = runTest {
        // The press lands while the light-state subscribe goes unanswered, so
        // after the connect-time plan and before the first light write.
        val (link, controller) = slowLightLink(swallowedWrites = 0, answer2f14 = false)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 10_000) { false }
        assertEquals("ops=$gattOps", emptyList<String>(), lightWrites())
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        controller.forceReconnect()
    }

    // ── data-flow watchdog tears down a silent V2 stream ────────────────────────

    @Test fun watchdogTearsDownSilentV2Stream() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        // The watchdog stamps lastV2FrameMs = clock() (1 s) once the setup job,
        // which has nothing to write here, has ended; feed no V2 frame.
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        runCurrent()

        // Jump the clock past the stall window so the next watchdog tick fires.
        clockMs.set(1_000L + RadarLinkController.V2_FRAME_STALL_MS + 2_000L)
        assertTrue(
            "a silent V2 stream must be torn down by the watchdog",
            pumpUntil { journalHas("V2 stream silent") },
        )
        assertWatchdogLine("radar V2 stream silent 7000ms, last received never, loop=waiting; tearing down")
        // This harness never answers the disconnect, so the app ends the link
        // itself one tick later; the next link gets no handshake replies and
        // never reaches a watchdog of its own.
        val torn = requireNotNull(link.gatt)
        val edgesBefore = gateway.events.size
        pumpUntil(timeoutMs = 5_000) { false }
        assertWatchdogLine("radar V2 stream silent 7000ms, last received never, loop=waiting; tearing down")
        assertEquals("journal=$journal", 1, journal.count { it == notAnsweredLine })
        assertTrue("events=${gateway.events}", gateway.events.drop(edgesBefore).contains("disconnected"))
        assertTrue("the GATT must be closed", shadowOf(torn).isClosed)
        // A radar that completes the handshake and never streams cycles this
        // way, and covers nothing.
        assertEquals(0, gateway.connects)
        controller.forceReconnect()
    }

    private val notAnsweredLine = "radar disconnect not answered in 2000ms; link closed"

    @Test fun anAnswerAsTheWaitEndsLeavesNoNotAnsweredLine() = runTest {
        // The disconnect's answer lands as the watchdog's 2 s wait ends, just
        // before the watchdog runs again: the answer ended the link.
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        runCurrent()
        clockMs.set(8_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("V2 stream silent") })
        val silentAt = silentLines().single().second
        testScheduler.advanceTimeBy(silentAt + 2_000L - testScheduler.currentTime)
        assertFalse("the wait must still be running; journal=$journal", journalHas(notAnsweredLine))
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals("journal=$journal", 0, journal.count { it == notAnsweredLine })
        controller.forceReconnect()
    }

    private val threwLine = "radar disconnect threw SecurityException; link closed"

    /** A link whose watchdog finds it silent and whose `disconnect()` throws. */
    private class ThrownTeardown(val link: Link, val controller: RadarLinkController, val torn: BluetoothGatt, val opened: Int)

    /** Runs a V2 link, or with [legacy] a legacy one, until its watchdog's
     *  `disconnect()` and closeOnce's throw [thrown] and the link-closed line
     *  is written. [ThrownTeardown.torn] is the GATT it tore down and
     *  [ThrownTeardown.opened] how many links had opened by then. */
    private suspend fun TestScope.aWatchdogDisconnectThatThrows(thrown: Throwable, legacy: Boolean = false): ThrownTeardown {
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = if (legacy) {
            controller(link, setUp = ::setUpLegacyOnlyRadar, clock = { clockMs.get() })
        } else {
            controller(link, clock = { clockMs.get() })
        }
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        if (legacy) {
            assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        } else {
            feedHandshakeReplies(link)
            assertTrue(pumpUntil { journalHas("radar handshake complete") })
            runCurrent()
        }
        val torn = requireNotNull(link.gatt)
        val opened = link.openCount
        var throws = 0
        ScriptedDisconnect.onDisconnect = {
            throws++
            throw thrown
        }
        clockMs.set(8_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas(" stream silent ") })
        assertTrue("journal=$journal", pumpUntil { journalHas("link closed") })
        ScriptedDisconnect.onDisconnect = {}
        assertEquals("the watchdog's disconnect and closeOnce's", 2, throws)
        return ThrownTeardown(link, controller, torn, opened)
    }

    /** A disconnect call that throws is taken as not sent, so no answer is
     *  awaited: the link ends at once, torn down, and the loop opens the
     *  next one. */
    private suspend fun TestScope.assertEndedAtOnceAsThrown(t: ThrownTeardown) {
        assertEquals("journal=$journal", listOf(threwLine), journal.toList().filter { it.endsWith("link closed") })
        assertEquals("ended at once", 0L, writtenAt { it == threwLine } - silentLines().single().second)
        assertTrue("the GATT must be closed", shadowOf(t.torn).isClosed)
        assertTrue("the loop must open the next link", pumpUntil { t.link.openCount > t.opened })
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun aV2WatchdogDisconnectThatThrowsIsJournalledAsThrown() = runTest {
        val t = aWatchdogDisconnectThatThrows(SecurityException("needs BLUETOOTH_CONNECT"))
        assertEndedAtOnceAsThrown(t)
        assertEquals(threwLine, LogRedaction.shareable(threwLine))
        t.controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun aDisconnectThrowingAnAnonymousClassIsJournalledByItsFullName() = runTest {
        // An anonymous class has an empty simple name, which would leave the
        // line not saying what threw. Not a SecurityException, so a catch
        // narrowed to that type fails here.
        val thrown = object : IllegalStateException("x") {}
        val t = aWatchdogDisconnectThatThrows(thrown)
        val line = "radar disconnect threw ${thrown.javaClass.name}; link closed"
        assertEquals(
            "journal=$journal",
            listOf(line),
            journal.toList().filter { it.endsWith("link closed") },
        )
        assertEquals(line, LogRedaction.shareable(line))
        t.controller.forceReconnect()
    }

    // ── a GATT call that throws on the link's own threads ───────────────────────

    private val refused = SecurityException("needs BLUETOOTH_CONNECT")

    /** Starts a link on [setUp] whose every `disconnect()` throws, and waits
     *  for [line]; the loop must close that GATT and open the next. */
    private suspend fun TestScope.anEndWhoseDisconnectThrows(setUp: (BluetoothGatt) -> Unit, line: String) {
        ScriptedDisconnect.onDisconnect = { throw refused }
        val link = Link()
        val controller = controller(link, setUp = setUp)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        val first = requireNotNull(link.gatt)
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas(line) })
        assertTrue("the loop must open the next link; journal=$journal", pumpUntil { link.openCount >= 2 })
        assertTrue("the GATT must be closed", shadowOf(first).isClosed)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun anAbortedHandshakeWhoseDisconnectThrowsStillReconnects() = runTest {
        anEndWhoseDisconnectThrows(::setUpServicesMissingTx, "radar handshake aborted at tx-char-missing (quick reconnect)")
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun aLegacyCandidateWhoseDisconnectThrowsStillReconnects() = runTest {
        anEndWhoseDisconnectThrows(::setUpLegacyOnlyRadar, "radar legacy candidate; cache refresh=true")
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun aRefusedLegacySubscribeWhoseDisconnectThrowsStillReconnects() = runTest {
        // No CCCD on the legacy characteristic, so its subscribe fails on the
        // connection after the cache clear.
        val link = Link()
        val setUp: (BluetoothGatt) -> Unit = { g ->
            addService(g, Uuids.SVC_RADAR, char(Uuids.RADAR_V1, propNotify))
            g.discoverServices()
        }
        ScriptedDisconnect.onDisconnect = { throw refused }
        val controller = controller(link, setUp = setUp)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=false") })
        val refusedOn = requireNotNull(link.gatt)
        assertTrue("journal=$journal", pumpUntil { link.openCount >= 3 })
        assertTrue("the GATT must be closed", shadowOf(refusedOn).isClosed)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedClose::class])
    fun aCloseThatThrowsIsJournalledByItsClass() = runTest {
        // The client registration may then outlive the link, and the line is
        // the only trace of it.
        var throws = 1
        ScriptedClose.onClose = { if (throws-- > 0) throw refused }
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpServicesMissingTx)
            startDriver(link)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertTrue("journal=$journal", pumpUntil { link.openCount >= 2 })
            val line = "radar GATT close threw SecurityException"
            assertEquals("journal=$journal", listOf(line), journal.toList().filter { "close threw" in it })
            assertEquals(line, LogRedaction.shareable(line))
            controller.forceReconnect()
        } finally {
            ScriptedClose.onClose = {}
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aSubscribeThatThrowsLeavesTheRadarStreaming() = runTest {
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.NOTIFY)
        ThrowingGatt.on = setOf(Uuids.SETTINGS_14)
        try {
            val (link, controller) = streamingLink(RecordingHaClient(), prefs(radarLightAutoMode = true))
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
            RadarStateBus.clear()
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            assertTrue("frames must still reach the bus", pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
            val line = "radar GATT notify enable threw SecurityException; op failed"
            assertEquals("journal=$journal", listOf(line), journal.toList().filter { " threw " in it })
            assertEquals(line, LogRedaction.shareable(line))
            controller.forceReconnect()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aHandshakeWhoseGattCallThrowsBacksOff() = runTest {
        // A call that threw can throw again on the next connection, so a
        // quick reconnect could retry every 1.5 s for as long as it does.
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
        ThrowingGatt.on = setOf(Uuids.HANDSHAKE_TX)
        try {
            val link = Link()
            val controller = controller(link)
            startDriver(link)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertBacksOff()
            val line = "radar handshake aborted at amv-open after a GATT call threw (backoff)"
            assertEquals("journal=$journal", listOf(line), journal.toList().filter { it.startsWith("radar handshake aborted") }.distinct())
            assertEquals(line, LogRedaction.shareable(line))
            controller.forceReconnect()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ConnectRefused::class])
    fun aConnectThatThrowsIsJournalledByItsClass() = runTest {
        val link = Link()
        val p = prefs()
        p.radarLinkProbe = null
        val controller = controller(link, prefs = p, openGatt = ::connectGattLe)
        controller.start("TestRadar", mac)
        val line = "radar connectGatt threw SecurityException"
        assertTrue("journal=$journal", pumpUntil { journalHas(line) })
        assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=no-gatt") == true })
        assertEquals("journal=$journal", listOf(line), journal.toList().filter { "connectGatt" in it }.distinct())
        assertEquals(line, LogRedaction.shareable(line))
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun theDisconnectCallbackClosesTheGattBeforeTheLoopEnds() = runTest {
        // Anything waiting runs inside closeOnce's own disconnect call, the
        // first after the callback, so a loop the callback had already
        // released would end there, before the GATT is closed: the closed
        // assertion pins the order in linkEnded. The handler read at that call
        // pins the order inside closeOnce: the reset comes before it.
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { gateway.connects == 1 && RadarControlBridge.available })
        val gatt = requireNotNull(link.gatt)
        // The callback's edge is the first; the loop's teardown marks the second.
        var edges = 0
        var closedAtTheLoopsEdge: Boolean? = null
        gateway.onDisconnect = {
            if (++edges == 2) closedAtTheLoopsEdge = shadowOf(gatt).isClosed
        }
        var handlerAtTheDisconnect: Boolean? = null
        ScriptedDisconnect.onDisconnect = {
            if (handlerAtTheDisconnect == null) handlerAtTheDisconnect = RadarControlBridge.available
            testScheduler.runCurrent()
        }
        requireNotNull(link.cb).onConnectionStateChange(gatt, 147, BluetoothProfile.STATE_DISCONNECTED)
        ScriptedDisconnect.onDisconnect = {}
        assertTrue("events=${gateway.events}", pumpUntil { closedAtTheLoopsEdge != null })
        assertEquals("the GATT must be closed before the loop ends", true, closedAtTheLoopsEdge)
        assertEquals("the handler must be reset before closeOnce's disconnect", false, handlerAtTheDisconnect)
        controller.forceReconnect()
    }

    /** The watchdog's one line is [expected], which the journal's masking
     *  leaves as it is. */
    private fun assertWatchdogLine(expected: String) {
        assertEquals("journal=$journal", listOf(expected), journal.toList().filter { " stream silent " in it })
        assertEquals(expected, LogRedaction.shareable(expected))
    }

    @Test fun aWatchdogTeardownNamesTheLoopWaiting() = runTest {
        // A light-state frame, then a battery notify the loop skips with a
        // `continue`: the loop is back at its receive after each.
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        clockMs.set(2_000L)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff01")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "")
        pumpUntil(timeoutMs = 300) { false }
        clockMs.set(9_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("stream silent") })
        assertWatchdogLine("radar V2 stream silent 7000ms, last received 8000ms ago, loop=waiting; tearing down")
        controller.forceReconnect()
    }

    @Test fun aWatchdogTeardownNamesTheStepTheLoopIsHeldIn() = runTest {
        // The loop is held inside the first frame's step, so the watchdog has
        // to run beside it: real threads, as in production.
        val pool = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
        val realPool = CoroutineScope(SupervisorJob() + pool)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val link = Link()
            val gateway = FakeGateway()
            gateway.onConnected = {
                held.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
            val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
            val controller = controller(link, scope = realPool, gateway = gateway, clock = { clockMs.get() })
            startDriver(link, realPool)
            controller.start("TestRadar", mac)
            // The GATT, which openGatt sets after the callback.
            assertTrue(waitReal(5_000) { link.gatt != null })
            bootstrap(link)
            feedHandshakeReplies(link)
            assertTrue("journal=$journal", waitReal(10_000) { journalHas("radar handshake complete") })
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            assertTrue("the first frame must reach the gateway", held.await(5, TimeUnit.SECONDS))
            clockMs.set(8_000L)
            assertTrue("journal=$journal", waitReal(10_000) { journalHas("stream silent") })
            assertWatchdogLine("radar V2 stream silent 7000ms, last received 7000ms ago, loop=decoding; tearing down")
        } finally {
            release.countDown()
            // The overlay pipeline runs on the main looper, which only this
            // thread turns, so the pool cannot finish until it is idled.
            val job = realPool.coroutineContext.job
            job.cancel()
            val mainLooper = shadowOf(android.os.Looper.getMainLooper())
            assertTrue("the pool must wind down", waitReal(10_000) { mainLooper.idle().let { job.isCompleted } })
            pool.close()
        }
    }

    // ── the watchdog's teardown ends the link ───────────────────────────────────
    // The shadow calls a disconnect back only on a link notifyConnection opened.
    // The callback's own close then disconnects again from inside it, so these
    // look for an edge, never a count of them.

    @Test fun theWatchdogsDisconnectEndsAV2LinkAndTheLoopReconnects() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        shadowOf(requireNotNull(link.gatt)).notifyConnection(mac)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        // So the watchdog's stamp, taken as the setup job ends, reads 1 s.
        runCurrent()
        assertFalse(gateway.events.contains("disconnected"))
        clockMs.set(8_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("V2 stream silent") })
        assertTrue("the teardown must end the link; journal=$journal", pumpUntil { link.openCount >= 2 })
        assertTrue(journalHas("radar conn state status=0 newState=0"))
        assertTrue(gateway.events.contains("disconnected"))
        controller.forceReconnect()
    }

    @Test fun theWatchdogsDisconnectEndsALegacyLinkAndTheLoopReconnects() = runTest {
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadar, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        val opened = link.openCount
        shadowOf(requireNotNull(link.gatt)).notifyConnection(mac)
        assertFalse(journalHas("radar conn state status=0 newState=0"))
        clockMs.set(8_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream silent") })
        assertTrue("the teardown must end the link; journal=$journal", pumpUntil { link.openCount > opened })
        assertTrue(journalHas("radar conn state status=0 newState=0"))
        controller.forceReconnect()
    }

    // ── what counts as a radar frame ────────────────────────────────────────────

    /** One parked target, which the decoder keeps for seconds, not 800 ms. */
    private val v2ParkedTargetFrame = "0000011700900110080080"

    @Test fun aPureStatusV2FrameLeavesThePublishedStateAsItWas() = runTest {
        // A new state on the bus is what the alert path reads as a new radar
        // frame, so a status frame that changes nothing must publish nothing.
        val (link, controller) = streamingLink(RecordingHaClient(), prefs())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2ParkedTargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
        val before = RadarStateBus.state.value
        // The decoder stamps on the wall clock, so a state republished from the
        // status frame then carries a new stamp the bus cannot drop as equal.
        Thread.sleep(5)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, "0100")
        // First in, first out: the battery reading is the witness that the
        // loop has read the status frame.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        assertSame(before, RadarStateBus.state.value)
        controller.forceReconnect()
    }

    // ── the watchdog counts from the end of the setup job ───────────────────────

    /** Forwards every callback the controller handles, except the [swallow]
     *  write answers on the tail-light characteristic that follow its first
     *  [answerFirst], so each of those writes runs to the queue's op timeout,
     *  and with [swallow2f14] the light-state subscribe's answer. The shadow
     *  answers a write inside the call that submits it, so [ops] lists the
     *  descriptor and tail-light writes in the order they went out, and
     *  [lightAt] when each tail-light write did by [now]. */
    private class SwallowingLightWrites(
        private val inner: BluetoothGattCallback,
        private var swallow: Int,
        private val ops: MutableList<String>,
        private val swallow2f14: Boolean,
        private val lightAt: MutableList<Long>,
        private var answerFirst: Int,
        private val now: () -> Long,
    ) : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = inner.onConnectionStateChange(g, status, newState)
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = inner.onServicesDiscovered(g, status)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ops += "cccd " + d.characteristic.uuid.toString().substring(4, 8)
            if (swallow2f14 && d.characteristic.uuid == Uuids.SETTINGS_14) return
            inner.onDescriptorWrite(g, d, status)
        }

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = inner.onCharacteristicRead(g, ch, status)
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = inner.onCharacteristicRead(g, ch, value, status)
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            if (ch.uuid == Uuids.SETTINGS_ACK) {
                ops += "light " + ch.value.toHex()
                lightAt += now()
                if (answerFirst > 0) {
                    answerFirst--
                    inner.onCharacteristicWrite(g, ch, status)
                    return
                }
            }
            if (ch.uuid == Uuids.SETTINGS_ACK && swallow > 0) {
                swallow--
                return
            }
            inner.onCharacteristicWrite(g, ch, status)
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = inner.onMtuChanged(g, mtu, status)

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) = inner.onCharacteristicChanged(g, ch)
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) = inner.onCharacteristicChanged(g, ch, value)
    }

    /** The full radar table on every connection, each of which answers its
     *  first [answeredFirst] tail-light writes, leaves the next
     *  [swallowedWrites] unanswered, and with [swallow2f14] its light-state
     *  subscribe too. */
    private fun TestScope.slowLightRadar(
        swallowedWrites: Int,
        swallow2f14: Boolean = false,
        with2f12: Boolean = false,
        answeredFirst: Int = 0,
    ): (BluetoothGatt) -> Unit = { g ->
        shadowOf(g).setGattCallback(
            SwallowingLightWrites(shadowOf(g).gattCallback, swallowedWrites, gattOps, swallow2f14, lightWriteAt, answeredFirst) { testScheduler.currentTime },
        )
        setUpRadarServices(g, with2f12)
    }

    /** What every [slowLightRadar] connection wrote, in order. */
    private val gattOps: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The virtual time of each tail-light write, in order. */
    private val lightWriteAt: MutableList<Long> = Collections.synchronizedList(mutableListOf())

    private fun lightWrites() = gattOps.toList().filter { it.startsWith("light ") }

    private fun subscribes() = gattOps.toList().filter { it == "cccd 2f14" || it == "cccd 2f12" }

    /** A V2 target frame every 100 ms until cancelled. */
    private fun TestScope.feedV2(link: Link) = backgroundScope.launch {
        while (isActive) {
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            delay(100)
        }
    }

    private fun silentLines() = journalAt.toList().filter { " stream silent " in it.first }

    private fun writtenAt(line: (String) -> Boolean): Long = journalAt.toList().first { line(it.first) }.second

    /** A radar past its handshake whose auto-mode light set, by default,
     *  takes two op timeouts, and whose light-state subscribe, with
     *  [answer2f14] false, one. */
    private suspend fun TestScope.slowLightLink(
        swallowedWrites: Int = 2,
        gateway: FakeGateway = FakeGateway(),
        prefs: Prefs = autoLightPrefs(),
        wallClock: () -> Long = { System.currentTimeMillis() },
        answer2f14: Boolean = true,
        with2f12: Boolean = false,
        answeredFirst: Int = 0,
    ): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(
            link,
            prefs = prefs,
            gateway = gateway,
            setUp = slowLightRadar(swallowedWrites, swallow2f14 = !answer2f14, with2f12 = with2f12, answeredFirst = answeredFirst),
            clock = { 1_000L + testScheduler.currentTime },
            wallClock = wallClock,
        )
        startDriver(link, answer2f14 = answer2f14)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        return link to controller
    }

    @Test fun aSlowTailLightSetDoesNotEndAStreamingRadar() = runTest {
        val (link, controller) = slowLightLink()
        val feeder = feedV2(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        assertTrue("journal=$journal", autoLightLine(applied = true).matches(autoLightLines().single()))
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
        pumpUntil(timeoutMs = 8_000) { false }
        assertEquals("journal=$journal", emptyList<Pair<String, Long>>(), silentLines())
        feeder.cancel()
        controller.forceReconnect()
    }

    @Test fun aStreamThatStopsAfterASlowSetupIsStillTornDown() = runTest {
        val (link, controller) = slowLightLink()
        val feeder = feedV2(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
        pumpUntil(timeoutMs = 1_000) { false }
        feeder.cancel()
        val stoppedAt = testScheduler.currentTime
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 8_000) { silentLines().isNotEmpty() })
        val (line, at) = silentLines().single()
        val age = Regex("""radar V2 stream silent (\d+)ms, last received \d+ms ago, loop=waiting; tearing down""")
            .matchEntire(line)?.groupValues?.get(1)?.toLong()
        assertTrue("line=$line", age != null && age in 5_001L..7_000L)
        assertTrue("torn down ${at - stoppedAt} ms after the stream stopped", at - stoppedAt in 4_900L..7_100L)
        controller.forceReconnect()
    }

    // ── the connect-time setup runs beside the decode loop ──────────────────────

    @Test fun aSlowTailLightSetDoesNotHoldTheRadarFrames() = runTest {
        val (link, controller) = slowLightLink()
        val late = framesLateOnTheBus { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(it)) }
        assertEquals("frames still off the bus 100 ms after they arrived", emptyList<Int>(), late)
        assertEquals("the set must still be running; journal=$journal", emptyList<String>(), autoLightLines())
        controller.forceReconnect()
    }

    @Test fun theFirstFrameMarksTheRadarUpDuringASlowLightSet() = runTest {
        val gateway = FakeGateway()
        val (link, controller) = slowLightLink(gateway = gateway)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("events=${gateway.events}", pumpUntil(timeoutMs = 1_000) { gateway.connects == 1 })
        val feeder = feedV2(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        val live = writtenAt { it == "radar V2 stream live" }
        val light = writtenAt { autoLightLine(applied = true).matches(it) }
        assertTrue("stream live at $live, light line at $light", live < light)
        feeder.cancel()
        controller.forceReconnect()
    }

    @Test fun aSilentRadarIsTornDownAStallWindowAfterTheSetupEnds() = runTest {
        // The set's three tries each run to the queue's 5 s op timeout, with
        // 400 to 600 ms then 1200 to 1800 ms between them, so the setup job
        // ends 16.6 to 17.4 s after the handshake. The watchdog counts from
        // there and tears down on its first 2 s tick past the 5 s stall: 6 s.
        val link = Link()
        val controller = controller(
            link,
            prefs = autoLightPrefs(),
            setUp = slowLightRadar(swallowedWrites = Int.MAX_VALUE),
            clock = { 1_000L + testScheduler.currentTime },
        )
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        // So the watchdog's disconnect is called back.
        shadowOf(requireNotNull(link.gatt)).notifyConnection(mac)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 30_000) { silentLines().isNotEmpty() })
        val afterHandshake = silentLines().single().second - writtenAt { it == "radar handshake complete" }
        assertTrue("torn down $afterHandshake ms after the handshake", afterHandshake in 22_600L..23_400L)
        assertWatchdogLine("radar V2 stream silent 6000ms, last received never, loop=waiting; tearing down")
        assertEquals("ops=$gattOps", 3, lightWrites().size)
        // No frame came after the last try failed, so the light is not blamed,
        // and the three unanswered tries have their own line.
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertTrue("journal=$journal", failedThenEndedLine.matches(failedThenEndedLines().single()))
        assertEquals("journal=$journal", emptyList<String>(), endedLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test fun framesBeforeTheFailureDoNotReportIt() = runTest {
        // The radar streams for the set's first 2 s and then falls silent, and
        // the stack does not call the watchdog's disconnect back, so the app
        // ends the link itself one tick later.
        val (link, controller) = slowLightLink(swallowedWrites = 3)
        val feeder = feedV2(link)
        pumpUntil(timeoutMs = 2_000) { false }
        feeder.cancel()
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 30_000) { silentLines().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("ops=$gattOps", 3, lightWrites().size)
        assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
        assertFalse(radarLightFailNotified())
        assertTrue("journal=$journal", failedThenEndedLine.matches(failedThenEndedLines().single()))
        assertEquals("journal=$journal", emptyList<String>(), endedLines())
        controller.forceReconnect()
    }

    @Test fun aStreamThatStopsDuringASlowSetupIsTornDownAStallWindowAfterIt() = runTest {
        // The stream stops 1 s into a set of three unanswered tries, so the
        // setup ends 16.6 to 17.4 s after the handshake and the watchdog tears
        // down on its first 2 s tick past the 5 s stall: 6 s later.
        val (link, controller) = slowLightLink(swallowedWrites = 3)
        val feeder = feedV2(link)
        pumpUntil(timeoutMs = 1_000) { false }
        feeder.cancel()
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 30_000) { silentLines().isNotEmpty() })
        val (line, at) = silentLines().single()
        val afterHandshake = at - writtenAt { it == "radar handshake complete" }
        assertTrue("torn down $afterHandshake ms after the handshake", afterHandshake in 22_600L..23_400L)
        assertTrue("line=$line", Regex("""radar V2 stream silent 6000ms, last received \d+ms ago, loop=waiting; tearing down""").matches(line))
        controller.forceReconnect()
    }

    @Test fun threeUnansweredTriesOnAStreamingLinkReportTheFailure() = runTest {
        // Each try runs to the queue's 5 s op timeout, then waits 400 to
        // 600 ms, then 1200 to 1800 ms.
        val (link, controller) = slowLightLink(swallowedWrites = 3)
        val feeder = feedV2(link)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 20_000) { autoLightLines().isNotEmpty() })
        assertTrue("journal=$journal", autoLightLine(applied = false).matches(autoLightLines().single()))
        val at = lightWriteAt.toList()
        assertEquals(3, at.size)
        assertTrue("write times $at", at[1] - at[0] in 5_400L..5_600L && at[2] - at[1] in 6_200L..6_800L)
        assertTrue(pumpUntil { radarLightFailNotified() })
        assertTrue(pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(1, nackTones())
        assertEquals("ops=$gattOps", 3, lightWrites().size)
        feeder.cancel()
        controller.forceReconnect()
    }

    @Test fun anUnansweredLightStateSubscribeDoesNotHoldTheRadarFrames() = runTest {
        val gateway = FakeGateway()
        val (link, controller) = slowLightLink(swallowedWrites = 0, gateway = gateway, answer2f14 = false)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("events=${gateway.events}", pumpUntil(timeoutMs = 1_000) { gateway.connects == 1 })
        assertEquals("the subscribe must still be outstanding; ops=$gattOps", emptyList<String>(), lightWrites())
        val late = framesLateOnTheBus { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(it)) }
        assertEquals("frames still off the bus 100 ms after they arrived", emptyList<Int>(), late)
        controller.forceReconnect()
    }

    @Test fun nothingIsWrittenToTheRadarBeforeItsSubscribesGoOut() = runTest {
        // Neither a granted app nor the debug probe: the light-state subscribe
        // goes unanswered for the queue's 5 s op timeout, the probe's after it.
        val p = autoLightPrefs().apply { radarSettingsProbeEnabled = true }
        val (_, controller) = slowLightLink(swallowedWrites = 0, prefs = p, answer2f14 = false, with2f12 = true)
        pumpUntil(timeoutMs = 1_000) { false }
        assertFalse("a granted app can reach the radar before its subscribes", RadarControlBridge.available)
        controller.probeWriteRadarRaw("070001")
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 8_000) { RadarControlBridge.available })
        controller.probeWriteRadarRaw("070001")
        assertTrue("ops=$gattOps", pumpUntil { "light 070001" in lightWrites() })
        pumpUntil(timeoutMs = 300) { false }
        val ops = gattOps.toList()
        assertEquals("ops=$ops", 1, ops.count { it == "light 070001" })
        assertTrue("ops=$ops", ops.indexOf("cccd 2f12") in 0 until ops.indexOf("light 070001"))
        controller.forceReconnect()
    }

    @Test fun aLinkLostDuringTheSubscribesLeavesNoHandlerForAGrantedApp() = runTest {
        // The drop resets the handler while the setup job still waits on the
        // light-state subscribe; the job must not install one after it.
        val (link, controller) = slowLightLink(swallowedWrites = 0, answer2f14 = false)
        pumpUntil(timeoutMs = 1_000) { false }
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertFalse("a granted app can reach a link that has ended", RadarControlBridge.available)
        assertEquals("ops=$gattOps", emptyList<String>(), lightWrites())
        controller.forceReconnect()
    }

    @Test fun theDebugProbeSubscribesBothSettingsCharacteristicsBeforeTheLightSet() = runTest {
        val p = autoLightPrefs().apply { radarSettingsProbeEnabled = true }
        val (_, controller) = slowLightLink(swallowedWrites = 0, prefs = p, with2f12 = true)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        val ops = gattOps.toList().filter { it == "cccd 2f14" || it == "cccd 2f12" || it.startsWith("light ") }
        assertEquals(listOf("cccd 2f14", "cccd 2f12"), ops.take(2))
        assertTrue("ops=$ops", ops[2].startsWith("light "))
        controller.forceReconnect()
    }

    @Test fun theDebugProbeAloneSubscribesBothSettingsCharacteristics() = runTest {
        val p = prefs().apply { radarSettingsProbeEnabled = true }
        val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = p, with2f12 = true)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals("ops=$gattOps", listOf("cccd 2f14", "cccd 2f12"), subscribes())
        assertEquals("ops=$gattOps", emptyList<String>(), lightWrites())
        controller.forceReconnect()
    }

    @Test fun withNeitherTheAutoModeNorTheProbeNothingIsSubscribed() = runTest {
        val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = prefs(), with2f12 = true)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals("ops=$gattOps", emptyList<String>(), subscribes())
        controller.forceReconnect()
    }

    @Test fun theLightStateSubscribeGoesOutBeforeTheFirstLightWrite() = runTest {
        // The override baseline is the first light state after the subscribe.
        val (_, controller) = slowLightLink(swallowedWrites = 0)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        val ops = gattOps.toList()
        assertTrue("ops=$ops", ops.indexOf("cccd 2f14") in 0 until ops.indexOfFirst { it.startsWith("light ") })
        controller.forceReconnect()
    }

    @Test fun aPressDuringTheLightRetriesEndsThem() = runTest {
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", 1, lightWrites().size)
        assertEquals("journal=$journal", listOf("radar light slot changed on the radar: auto-mode holds off"), lightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        feeder.cancel()
        controller.forceReconnect()
    }

    /** Presses the radar's light button once [writes] tail-light writes have
     *  gone out unanswered, with the radar streaming throughout. */
    private suspend fun TestScope.pressAfterLightWrites(writes: Int): RadarLinkController {
        ShadowLog.clear()
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == writes })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 20_000) { false }
        return controller
    }

    @Test fun aPressDuringTheSecondTryEndsTheRetries() = runTest {
        val controller = pressAfterLightWrites(2)
        assertEquals("ops=$gattOps", 2, lightWrites().size)
        assertEquals("journal=$journal", listOf("radar light slot changed on the radar: auto-mode holds off"), lightLines())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test fun aPressDuringTheLastTryReportsNoFailure() = runTest {
        val controller = pressAfterLightWrites(3)
        assertEquals("ops=$gattOps", 3, lightWrites().size)
        assertEquals("journal=$journal", listOf("radar light slot changed on the radar: auto-mode holds off"), lightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        // Logcat calls it stopped, not failed.
        assertFalse(lightSetLogged(applied = false))
        val stopped = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) stopped""")
        assertTrue(ShadowLog.getLogsForTag("BikeRadar.Radar").any { stopped.matches(it.msg) })
        controller.forceReconnect()
    }

    /** The tail-light writes of a link whose sunset flip falls due 9 s in, a
     *  few seconds into an initial set that takes about 12 s, with the radio
     *  link read as [radarGattActive]. */
    private suspend fun TestScope.writesWithAFlipDueDuringTheSet(radarGattActive: Boolean): List<String> {
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(51.5074, -0.1278) }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = radarGattActive) }
            val (link, controller) = slowLightLink(
                prefs = p,
                gateway = gateway,
                wallClock = { sunset - 9_000L + testScheduler.currentTime },
            )
            val feeder = feedV2(link)
            val set = pumpUntil { autoLightLines().isNotEmpty() }
            assertTrue("ops=$gattOps journal=$journalAt", set)
            pumpUntil(timeoutMs = 3_000) { false }
            feeder.cancel()
            controller.forceReconnect()
            return lightWrites()
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test fun aFlipDueDuringTheInitialSetComesAfterIt() = runTest {
        assertEquals(
            listOf("light 06090111", "light 06090111", "light 06090111", "light 06090112"),
            writesWithAFlipDueDuringTheSet(radarGattActive = true),
        )
    }

    @Test fun aFlipDueWhileTheLinkReadsClosedWritesNothing() = runTest {
        assertEquals(
            listOf("light 06090111", "light 06090111", "light 06090111"),
            writesWithAFlipDueDuringTheSet(radarGattActive = false),
        )
    }

    @Test fun theDuskSwitchWritesNothingOnceTheAutoSwitchIsOff() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 5_000) { autoLightLines() == listOf("radar light DAY mode=SOLID applied=true") })
            p.radarLightAutoModeEnabled = false
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
            assertEquals("the link stays up", listOf("open", "connected"), gateway.events.toList())
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFlipTheRadarRefusesIsReportedToo() = runTest {
        // Every light write is refused, so the connect-time set and the sunset
        // flip 9 s in both fail, on a link that streams throughout. The flip's
        // failure is a repeat, so it only updates the entry.
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(51.5074, -0.1278) }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = { sunset - 9_000L + testScheduler.currentTime },
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            val feeder = feedV2(link)
            pumpUntil { autoLightLines().size == 2 }
            assertEquals(
                "journal=$journal",
                listOf("radar light DAY mode=SOLID applied=false", "radar light NIGHT mode=PELOTON applied=false"),
                autoLightLines(),
            )
            assertTrue(pumpUntil { posts().size == 2 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
            assertEquals(1, nackTones())
            assertEquals(
                "the entry names the switch's mode",
                "Couldn't switch the tail light to Peloton. Check it while you're stopped.",
                radarLightFail().extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            )
            feeder.cancel()
            controller.forceReconnect()
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    /** Runs [block] in London on midsummer's day, with manual coordinates and
     *  a wall clock reading 9 s before sunset, so the sunset switch falls due
     *  9 s into the link. */
    private suspend fun TestScope.nineSecondsBeforeSunset(block: suspend (prefs: Prefs, wallClock: () -> Long) -> Unit) {
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(51.5074, -0.1278) }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            block(p) { sunset - 9_000L + testScheduler.currentTime }
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test fun aPressAfterAFailedDuskSwitchReportsNothing() = runTest {
        // Every write is refused and the radar sends nothing until the press,
        // which lands after the sunset switch's last try failed.
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = wall,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            val switchFailed = { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg == "radar light NIGHT mode=PELOTON applied=false" } }
            assertTrue(pumpUntil { switchFailed() })
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
            streams(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
            assertFalse(radarLightFailNotified())
            controller.forceReconnect()
        }
    }

    /** A granted app asks for Day Flash and the call returns, with virtual
     *  time advancing for the queue while the binder thread waits. */
    private fun TestScope.aGrantedAppSetsTheLight() {
        val binder = Thread { RadarControlBridge.set(RadarLightMode.DAY_FLASH) }
        binder.start()
        val end = System.nanoTime() + 10_000_000_000L
        while (binder.isAlive && System.nanoTime() < end) {
            testScheduler.advanceTimeBy(10)
            runCurrent()
            Thread.sleep(1)
        }
        assertFalse("the app's request never returned", binder.isAlive)
    }

    /** Every write refused, with a granted app's request [beforeTheSwitch]
     *  falls due or after its last try failed; then the radar streams. The
     *  app's request stops the connect-time set's report, never the switch's. */
    private suspend fun TestScope.anAppsRequestLeavesTheSwitchReported(beforeTheSwitch: Boolean) {
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = wall,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            if (beforeTheSwitch) aGrantedAppSetsTheLight()
            val switchFailed = { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg == "radar light NIGHT mode=PELOTON applied=false" } }
            assertTrue(pumpUntil { switchFailed() })
            if (!beforeTheSwitch) aGrantedAppSetsTheLight()
            streams(link)
            pumpUntil { autoLightLines().isNotEmpty() }
            assertEquals("journal=$journal", listOf("radar light NIGHT mode=PELOTON applied=false"), autoLightLines())
            assertTrue(pumpUntil { radarLightFailNotified() })
            assertTrue(pumpUntil { nackTones() == 1 })
            controller.forceReconnect()
        }
    }

    @Test fun aGrantedAppsRequestBeforeADuskSwitchLeavesItsFailureReported() = runTest {
        anAppsRequestLeavesTheSwitchReported(beforeTheSwitch = true)
    }

    @Test fun aGrantedAppsRequestAfterAFailedDuskSwitchLeavesItReported() = runTest {
        anAppsRequestLeavesTheSwitchReported(beforeTheSwitch = false)
    }

    @Test fun aPressDuringADuskSwitchLeavesNoLightLine() = runTest {
        // The connect-time set lands, the sunset switch goes unanswered, and
        // the rider presses the light button during its retries.
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(
                swallowedWrites = Int.MAX_VALUE,
                answeredFirst = 1,
                prefs = p,
                gateway = gateway,
                wallClock = wall,
            )
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
            pumpUntil(timeoutMs = 20_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090112"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf(
                    "radar light DAY mode=SOLID applied=true",
                    "radar light slot changed on the radar: auto-mode holds off",
                ),
                lightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    // ── a press while a tail-light write awaits its answer ───────────────────────

    /** Answers the tail-light write in flight, as the radar's write response. */
    private fun answerTheLightWrite(link: Link) {
        val gatt = requireNotNull(link.gatt)
        val ack = gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_ACK)
        requireNotNull(link.cb).onCharacteristicWrite(gatt, ack, BluetoothGatt.GATT_SUCCESS)
    }

    /** 9 s before sunset, the connect-time set's first try (Solid) goes
     *  unanswered; [beforeTheAnswer] runs with it in flight, then the radar
     *  answers it and the test runs past the sunset switch. */
    private suspend fun TestScope.aSetAnsweredAfter(beforeTheAnswer: suspend (Link) -> Unit, after: suspend (Link) -> Unit) {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 1, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 1 })
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
            beforeTheAnswer(link)
            answerTheLightWrite(link)
            pumpUntil(timeoutMs = 20_000) { false }
            after(link)
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    /** The rider moves the light from slot 0 to slot 1, and the loop has read it. */
    private suspend fun TestScope.aPressIsSeen(link: Link) {
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff13") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
    }

    private fun lightLines() = journal.toList().filter { it.startsWith("radar light ") }

    @Test fun aSetAnsweredAfterAPressIsNotJournalledAsApplied() = runTest {
        aSetAnsweredAfter(beforeTheAnswer = { aPressIsSeen(it) }) {
            assertEquals(
                "journal=$journal",
                listOf(
                    "radar light slot changed on the radar: auto-mode holds off",
                    "radar light DAY mode=SOLID answered after the rider changed the light",
                ),
                lightLines(),
            )
        }
    }

    @Test fun aDuskSwitchAnsweredAfterAPressIsNotJournalledAsApplied() = runTest {
        // The connect-time set lands; the sunset switch's first try goes
        // unanswered until after the press.
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 1, answeredFirst = 1, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == 2 })
            aPressIsSeen(link)
            answerTheLightWrite(link)
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090112"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf(
                    "radar light DAY mode=SOLID applied=true",
                    "radar light slot changed on the radar: auto-mode holds off",
                    "radar light NIGHT mode=PELOTON answered after the rider changed the light",
                ),
                lightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent() = runTest {
        // The first connection's set is refused and alerts; the second's is
        // answered after a press; the third, past the press's deadband, is
        // refused again in the same ride.
        ShadowLog.clear()
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val slow = slowLightRadar(swallowedWrites = 1)
        val setUp: (BluetoothGatt) -> Unit = { g -> if (link.openCount == 2) slow(g) else setUpRadarRefusingLightWrites(g) }
        val controller = controller(link, prefs = autoLightPrefs(), setUp = setUp, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { lightSetLogged(applied = false) })
        streams(link)
        assertTrue(pumpUntil { nackTones() == 1 })

        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        aPressIsSeen(link)
        val lines = lightLines().size
        answerTheLightWrite(link)
        assertTrue("journal=$journal", pumpUntil { lightLines().size == lines + 1 })
        assertTrue("the failure entry must stay", radarLightFailNotified())

        reconnect(link) { clockMs.set(201_000L) }
        assertTrue("journal=$journal", pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        controller.forceReconnect()
    }

    @Test fun aPressWhileTheSetAwaitsItsAnswerHoldsAutoModeOff() = runTest {
        // No sunset switch, and a reconnect inside the deadband sets nothing.
        aSetAnsweredAfter(beforeTheAnswer = { aPressIsSeen(it) }) { link ->
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
            reconnect(link)
            assertTrue("journal=$journal", pumpUntil { journal.count { it == heldLine } == 1 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
        }
    }

    @Test fun theUnchangedLightStateDuringASetIsNotAPress() = runTest {
        // A type-set leaves the reported slot state as it was, so that state
        // arriving before the set's answer is not a press.
        aSetAnsweredAfter(beforeTheAnswer = { link ->
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // unchanged
            notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
            assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        }) {
            assertEquals("journal=$journal", listOf("radar light DAY mode=SOLID applied=true", "radar light NIGHT mode=PELOTON applied=true"), lightLines())
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090112"), lightWrites())
        }
    }

    @Test fun aDuskSwitchStillWritesAfterAGrantedAppSetTheLight() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = p, gateway = gateway, wallClock = wall)
            assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
            val binder = Thread { RadarControlBridge.set(RadarLightMode.DAY_FLASH) }
            binder.start()
            val end = System.nanoTime() + 10_000_000_000L
            while (binder.isAlive && System.nanoTime() < end) {
                runCurrent()
                Thread.sleep(1)
            }
            assertFalse("the app's request never returned", binder.isAlive)
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090113", "light 06090112"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf("radar light DAY mode=SOLID applied=true", "radar light NIGHT mode=PELOTON applied=true"),
                autoLightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test fun aPinMovedDuringTheLightSetLeavesNothingOfTheOldLinksSet() = runTest {
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        feeder.cancel()
        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertTrue(pumpUntil { journalHas("radar link start Pinned") })
        pumpUntil(timeoutMs = 20_000) { false }
        val lines = journal.toList()
        assertTrue("journal=$lines", endedLine.matches(lines.single { it.startsWith("radar light ") }))
        assertTrue("journal=$lines", lines.indexOfFirst { it.startsWith("radar light ") } < lines.indexOf("radar link start Pinned"))
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    // ── a radar that opens the link and never streams is never "up" ─────────────

    private suspend fun TestScope.neverMarkedUp(setUp: (BluetoothGatt) -> Unit) {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = setUp)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected several failing attempts", pumpUntil { link.openCount >= 3 })
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        assertTrue("each attempt opens the link; events=${gateway.events}", gateway.opens >= 2)
        assertEquals("events=${gateway.events}", 0, gateway.connects)
    }

    @Test fun aRadarMissingItsHandshakeCharIsNeverMarkedUp() = runTest {
        neverMarkedUp(::setUpServicesMissingTx)
    }

    @Test fun aRadarAbortingAfterItsBatteryStepIsNeverMarkedUp() = runTest {
        // Full table, no replies: it aborts at the open that follows the
        // battery read, which publishes a battery on every attempt.
        neverMarkedUp(::setUpRadarServices)
    }

    @Test fun aV2RadarFailingItsHandshakeIsNeverMarkedUp() = runTest {
        neverMarkedUp(::setUpV2RadarWithFailingHandshake)
    }

    @Test fun aFrameDrainedAfterTheDisconnectDoesNotMarkTheRadarUp() = runTest {
        // The frame is buffered, then the link drops before the loop reads it.
        // Later attempts get no replies and abort, so any "connected" is the
        // drained frame's.
        val link = Link()
        val gateway = FakeGateway()
        // Not zero, so a frame received here has a stamp unlike "never".
        val controller = controller(link, gateway = gateway, clock = { 5_000L })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        val gatt = requireNotNull(link.gatt)
        val cb = requireNotNull(link.cb)
        cb.onCharacteristicChanged(gatt, gatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2), v2TargetFrame.hexToBytes())
        cb.onCharacteristicChanged(gatt, gatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2), sparseStatusFrame.hexToBytes())
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        assertEquals("events=${gateway.events}", 0, gateway.connects)
        assertFalse("nor does the journal say it went live", journalHas("radar V2 stream live"))
        assertFalse("a frame never decoded is no stream to measure from", journalHas("radar link lost"))
        assertFalse("nor a stream that lacked a bike speed", journalHas(noBikeSpeedLine))
    }

    @Test fun aFrameReadWhileTheDropIsMarkedDoesNotMarkTheRadarUp() = runTest {
        // The loop reads a buffered frame inside the disconnect callback's
        // drop edge, before the link is closed. Later attempts get no replies,
        // so any "connected" is that frame's.
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, clock = { 5_000L })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        val gatt = requireNotNull(link.gatt)
        val cb = requireNotNull(link.cb)
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            testScheduler.runCurrent()
        }
        cb.onCharacteristicChanged(gatt, gatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2), v2TargetFrame.hexToBytes())
        cb.onConnectionStateChange(gatt, 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue("the loop must read the frame", RadarStateBus.state.value.vehicles.isNotEmpty())
        assertTrue(pumpUntil { link.openCount >= 2 })
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        assertEquals("events=${gateway.events}", 0, gateway.connects)
        assertFalse("journal=$journal", journalHas("radar V2 stream live"))
    }

    // ── how long before the disconnect the stream stopped ───────────────────────

    @Test fun aStreamingLinkLostJournalsHowLongAfterItsLastFrame() = runTest {
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
        val controller = controller(link, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        // Received at 10 s, decoded at 12 s: the gap counts from the first.
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        clockMs.set(12_000L)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        // None of these is the V2 stream, so none moves the stamp: a battery,
        // a light-state and a legacy heartbeat, which a V2 radar knocked into
        // its legacy stream sends.
        clockMs.set(13_000L)
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff01")
        val gatt = requireNotNull(link.gatt)
        val cb = requireNotNull(link.cb)
        cb.onCharacteristicChanged(gatt, char(Uuids.RADAR_V1, propNotify), "02".hexToBytes())
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        clockMs.set(13_990L)
        cb.onConnectionStateChange(gatt, 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue("journal=$journal", journalHas("radar link lost status=147 3990ms after its last frame"))
        // A repeated callback is the same loss, not a second one.
        cb.onConnectionStateChange(gatt, 147, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals(1, journal.count { it.startsWith("radar link lost") })
        controller.forceReconnect()
    }

    @Test fun theDisconnectCallbackHandsTheLossToTheGateway() = runTest {
        // The callback's edge carries the measurement; the loop's duplicate
        // edge and the teardown's carry none, so the coordinator sees it once.
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { gateway.connects == 1 })
        clockMs.set(13_500L)
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals(LinkLoss(3_500L, 147), gateway.losses.first())
        assertEquals("losses=${gateway.losses}", listOf(LinkLoss(3_500L, 147)), gateway.losses.filterNotNull())
        controller.forceReconnect()
    }

    @Test fun aWalkAwayGapOutlastsTheWatchdogsTicksBeforeTheTimeout() = runTest {
        // A radar walked away from goes silent 3 to 4 s before its link times
        // out. A watchdog stall shorter than that would end the link from the
        // app's side first, and the loss would never reach the alarm.
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { gateway.connects == 1 })
        clockMs.set(14_500L)
        pumpUntil(timeoutMs = 3_000) { false }
        assertFalse("journal=$journal", journalHas("V2 stream silent"))
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals("losses=${gateway.losses}", listOf(LinkLoss(4_500L, 147)), gateway.losses.filterNotNull())
        controller.forceReconnect()
    }

    @Test fun aWatchdogTeardownJournalsNoGap() = runTest {
        // The app chose when this link ended, so its gap says nothing about
        // the radar. The watchdog line carries both clocks instead.
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        clockMs.set(2_000L)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        clockMs.set(9_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("stream silent") })
        assertWatchdogLine("radar V2 stream silent 7000ms, last received 8000ms ago, loop=waiting; tearing down")
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertFalse("journal=$journal", journalHas("radar link lost"))
        assertEquals("losses=${gateway.losses}", emptyList<LinkLoss>(), gateway.losses.filterNotNull())
        controller.forceReconnect()
    }

    @Test fun aStreamingLinkCancelledByTheAppJournalsNoGap() = runTest {
        // A forced reconnect, a pin move or Bluetooth going off cancels the
        // loop; a disconnect callback arriving after that is the app's ending.
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        val gatt = requireNotNull(link.gatt)
        val cb = requireNotNull(link.cb)
        controller.forceReconnect()
        // The job reads inactive as soon as it is cancelled; its teardown runs
        // after, and that is what marks the link.
        assertTrue(pumpUntil { !controller.isActive() })
        pumpUntil(timeoutMs = 300) { false }
        clockMs.set(10_300L)
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertFalse("journal=$journal", journalHas("radar link lost"))
        assertEquals("losses=${gateway.losses}", emptyList<LinkLoss>(), gateway.losses.filterNotNull())
    }

    @Test fun aDisconnectCallbackDuringTheCancelTeardownJournalsNoGap() = runTest {
        // The callback lands while the cancelled loop's teardown is marking
        // the link down.
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
        val controller = controller(link, gateway = gateway, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        val gatt = requireNotNull(link.gatt)
        val cb = requireNotNull(link.cb)
        clockMs.set(10_300L)
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            cb.onConnectionStateChange(gatt, 147, BluetoothProfile.STATE_DISCONNECTED)
        }
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        assertTrue("journal=$journal", pumpUntil { journalHas("radar conn state status=147 newState=0") })
        assertFalse("journal=$journal", journalHas("radar link lost"))
        assertEquals("losses=${gateway.losses}", emptyList<LinkLoss>(), gateway.losses.filterNotNull())
    }

    @Test fun aLinkThatNeverStreamedJournalsNoGap() = runTest {
        // The handshake completes and no frame follows: nothing to measure from.
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertFalse("journal=$journal", journalHas("radar link lost"))
        controller.forceReconnect()
    }

    // ── a V2 link that never carried the bike speed says so ─────────────────────

    private val noBikeSpeedLine = "radar V2 stream ended with no bike speed"

    /** The 5-byte device-status frame, which has no speed byte. */
    private val sparseStatusFrame = "0400010000"

    /** The 6-byte device-status frame, carrying 5 m/s. */
    private val fullStatusFrame = "040005000014"

    /** A V2 link that receives [frames], then is dropped by the radar. */
    private suspend fun TestScope.aV2LinkThatDrops(vararg frames: String) {
        val (link, controller) = streamingLink(RecordingHaClient(), prefs())
        frames.forEach { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, it) }
        // First in, first out: the battery reading is the witness that the
        // loop has read the frames.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        assertFalse("written when the link ends; journal=$journal", journalHas(noBikeSpeedLine))
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
    }

    @Test fun aV2LinkWhoseStatusFramesAreAllSparseJournalsThatItHadNoBikeSpeed() = runTest {
        aV2LinkThatDrops(v2TargetFrame, sparseStatusFrame, v2TargetFrame, sparseStatusFrame)
        assertEquals("journal=$journal", 1, journal.count { it == noBikeSpeedLine })
        assertEquals(noBikeSpeedLine, LogRedaction.shareable(noBikeSpeedLine))
    }

    @Test fun aV2LinkThatSentAFullStatusFrameJournalsNoSuchLine() = runTest {
        aV2LinkThatDrops(v2TargetFrame, sparseStatusFrame, fullStatusFrame, v2TargetFrame, sparseStatusFrame)
        assertFalse("journal=$journal", journalHas(noBikeSpeedLine))
    }

    @Test fun aV2LinkThatSentNoStatusFrameJournalsNoSuchLine() = runTest {
        // A link that ends before the radar's first status frame says nothing
        // about whether the radar sends a speed.
        aV2LinkThatDrops(v2TargetFrame, v2TargetFrame)
        assertFalse("journal=$journal", journalHas(noBikeSpeedLine))
    }

    @Test fun aV2LinkThatNeverStreamedJournalsNoSuchLine() = runTest {
        aV2LinkThatDrops()
        assertFalse("journal=$journal", journalHas(noBikeSpeedLine))
    }

    @Test fun aV2LinkTheAppEndsJournalsThatItHadNoBikeSpeedToo() = runTest {
        val (link, controller) = streamingLink(RecordingHaClient(), prefs())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, sparseStatusFrame)
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        controller.forceReconnect()
        assertTrue("journal=$journal", pumpUntil { journalHas(noBikeSpeedLine) })
        assertEquals("journal=$journal", 1, journal.count { it == noBikeSpeedLine })
    }

    @Test fun aLegacyLinkJournalsNoBikeSpeedLine() = runTest {
        // Its stream has no bike speed at all, so the line would say nothing.
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val (link, controller) = legacyLinkWithOneHeartbeat(clockMs)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        val opened = link.openCount
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount > opened })
        assertTrue("journal=$journal", journalHas("radar legacy stream ended"))
        assertFalse("journal=$journal", journalHas(noBikeSpeedLine))
        controller.forceReconnect()
    }

    // ── a header bit the decoder was not measured against is journalled ─────────

    private fun unseenLines() = journal.toList().filter { "unknown header bits" in it }

    /** [v2TargetFrame]'s target under another header. */
    private fun targetUnder(header: String) = header + v2TargetFrame.drop(4)

    @Test fun aV2LinkWithAnUnseenHeaderBitJournalsIt() = runTest {
        // A known header, target frames with bit 3 under varying high bytes,
        // then heartbeats adding bit 4: a line each time the bits grow,
        // carrying all of them, never one per frame. The next link starts
        // with none, so a known header there writes nothing and the same bits
        // are journalled again.
        val (link, controller) = streamingLink(RecordingHaClient(), prefs())
        listOf(v2TargetFrame, targetUnder("0a10"), targetUnder("0a11"), "1201", "1202").forEach { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, it) }
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        val firstLink = listOf("radar V2 unknown header bits so far 0x08", "radar V2 unknown header bits so far 0x18")
        assertEquals("written as the bits grow", firstLink, unseenLines())
        reconnect(link)
        assertTrue("journal=$journal", pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3d")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 61 })
        val afterFirst = firstLink + "radar V2 stream ended with unknown header bits 0x18"
        assertEquals("journal=$journal", afterFirst, unseenLines())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, targetUnder("1a12"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 59 })
        controller.forceReconnect()
        assertTrue("journal=$journal", pumpUntil { unseenLines().size == 5 })
        val expected = afterFirst +
            "radar V2 unknown header bits so far 0x18" +
            "radar V2 stream ended with unknown header bits 0x18"
        assertEquals("journal=$journal", expected, unseenLines())
        // Guards a later change of format: a 0x word of two digits is kept.
        expected.forEach { assertEquals(it, LogRedaction.shareable(it)) }
    }

    @Test fun aV2LinkTheAppEndsJournalsTheHeaderBitsToo() = runTest {
        // Bits 5 and 7 in lowercase hex, then bit 4 on one lone ack, a frame
        // the decoder publishes nothing for. The target is parked, so it
        // cannot go stale between the two and make the ack publish.
        val (link, controller) = streamingLink(RecordingHaClient(), prefs())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, "a200" + v2ParkedTargetFrame.drop(4))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, "1301")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        val sighted = listOf("radar V2 unknown header bits so far 0xa0", "radar V2 unknown header bits so far 0xb0")
        assertEquals("journal=$journal", sighted, unseenLines())
        controller.forceReconnect()
        assertTrue("journal=$journal", pumpUntil { journalHas("stream ended with unknown header bits") })
        assertEquals("journal=$journal", sighted + "radar V2 stream ended with unknown header bits 0xb0", unseenLines())
    }

    @Test fun aV2LinkWithOnlyKnownHeadersJournalsNoSuchLine() = runTest {
        // The low bytes measured on the radar, under varying high bytes.
        aV2LinkThatDrops(v2TargetFrame, targetUnder("0210"), "0321", "061105000008")
        assertEquals("journal=$journal", emptyList<String>(), unseenLines())
    }

    // ── reconnect loop continues after a healthy session disconnects ────────────

    @Test fun reconnectsAfterHealthyDisconnect() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        // Reach the decode loop so the healthy-session backoff reset runs.
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        val cb = requireNotNull(link.cb)
        cb.onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)

        assertTrue("the reconnect loop must open a second connection", pumpUntil { link.openCount >= 2 })

        // The second connection's first frame marks the radar up again.
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("events=${gateway.events}", pumpUntil { gateway.connects == 2 })
        assertEquals("connected", gateway.events.last())
        controller.forceReconnect()
    }

    // ── services-discovery failure short-circuits the attempt ───────────────────

    @Test fun serviceDiscoveryFailureEndsAttempt() = runTest {
        val link = Link()
        val p = prefs()
        // Seeded with a previous attempt's answer, because that is the defect:
        // an exit that records nothing leaves the slot naming a stopping point
        // this attempt never reached, and a bundle then misdates the failure.
        p.radarLinkProbe = LinkProbe.render(1_000L, LinkProbe.format(emptyList(), "handshake-ok"))
        val controller = controller(link, prefs = p, setUp = ::setUpNoDiscover)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        // No connection-state drive (which would re-run discoverServices and
        // auto-succeed); inject a FAILURE discovery directly.
        requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_FAILURE)

        assertTrue(
            "a failed discovery must be journalled and end the attempt",
            pumpUntil { journalHas("radar services discovery failed") },
        )
        assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=discovery-failed") == true })
        val probe = requireNotNull(p.radarLinkProbe)
        assertFalse("the previous answer must not survive, got: $probe", probe.contains("handshake-ok"))
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryRequestTheStackRefusesEndsTheAttemptAtOnce() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.REFUSED
        try {
            val link = Link()
            val p = prefs()
            val controller = controller(link, prefs = p, setUp = ::setUpNoDiscover)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            val connectedAt = testScheduler.currentTime
            bootstrap(link)
            runCurrent()
            assertEquals("journal=$journalAt", listOf("radar services discovery failed" to connectedAt), journalAt.toList().filter { it.first == "radar services discovery failed" })
            assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=discovery-failed") == true })
            assertBacksOff()
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryRequestThatThrowsEndsTheAttemptAtOnce() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.THROWS
        ScriptedDiscovery.exception = { IllegalStateException("binder gone") }
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            val connectedAt = testScheduler.currentTime
            // Android drops a throw from a callback, which runCatching stands in for.
            runCatching { bootstrap(link) }
            runCurrent()
            assertEquals("journal=$journalAt", listOf("radar services discovery failed" to connectedAt), journalAt.toList().filter { it.first == "radar services discovery failed" })
            assertBacksOff()
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.reset()
        }
    }

    /** The attempt ended as an ordinary failed one: the backoff, not the quick reconnect. */
    private suspend fun TestScope.assertBacksOff() {
        assertTrue("journal=$journal", pumpUntil { journal.any { it.startsWith("radar reconnect in ") } })
        val line = journal.toList().single { it.startsWith("radar reconnect in ") }
        assertTrue(line, Regex("""radar reconnect in \d+ms \(backoff=1000ms\)""").matches(line))
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryAnsweredFiveSecondsAfterTheRequestStillLinks() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val gateway = FakeGateway()
            // The full table, with the answer to filling it dropped, so the
            // link's own request is answered only by the test.
            val setUp: (BluetoothGatt) -> Unit = { g ->
                val cb = shadowOf(g).gattCallback
                shadowOf(g).setGattCallback(object : BluetoothGattCallback() {})
                ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
                setUpRadarServices(g)
                ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
                shadowOf(g).setGattCallback(cb)
            }
            val controller = controller(link, gateway = gateway, setUp = setUp)
            startDriver(link)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            runCurrent()
            testScheduler.advanceTimeBy(5_000)
            runCurrent()
            assertEquals("events=${gateway.events}", 0, gateway.opens)
            requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS)
            feedHandshakeReplies(link)
            assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
            assertEquals("events=${gateway.events}", 1, gateway.opens)
            assertEquals(1, link.openCount)
            assertFalse("journal=$journal", journalHas("radar services discovery"))
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun theDiscoveryAfterACacheRefreshGetsABoundOfItsOwn() = runTest {
        // The first discovery is answered 50 s in with no radar service, so
        // the link clears the cache and asks again; that request goes
        // unanswered.
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            val connectedAt = testScheduler.currentTime
            bootstrap(link)
            runCurrent()
            testScheduler.advanceTimeBy(50_000)
            runCurrent()
            requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS)
            runCurrent()
            testScheduler.advanceTimeBy(59_999)
            runCurrent()
            assertFalse("journal=$journal", journalHas("radar services discovery not answered"))
            testScheduler.advanceTimeBy(1)
            runCurrent()
            assertEquals(
                "journal=$journalAt",
                listOf("radar services discovery not answered in 60000ms" to connectedAt + 110_000L),
                journalAt.toList().filter { it.first.startsWith("radar services discovery") },
            )
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test fun aLinkWaitingForItsConnectionHasNoDiscoveryBound() = runTest {
        // autoConnect: the radar may not come into range for a long time.
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        testScheduler.advanceTimeBy(600_000)
        runCurrent()
        assertEquals("journal=$journal", 1, link.openCount)
        assertFalse("journal=$journal", journalHas("radar services discovery"))
        assertTrue(controller.isActive())
        controller.forceReconnect()
    }

    @Test fun theReconnectLineIsWrittenOncePerLoopNotOncePerAttempt() = runTest {
        // Against a radar that is simply absent this loop turns over roughly
        // twice a minute forever. Unlatched it fills the journal's own trim in
        // a few hours and the diagnostic bundle's tail in about twenty minutes,
        // so the ride a report is about is gone by the time anyone reads it -
        // which costs far more than the repeated line is worth. The bond
        // refusal above is latched for the same reason.
        val link = Link()
        val controller = controller(link, setUp = ::setUpServicesMissingTx)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journal.any { it.startsWith("radar reconnect in") } })

        // Let the loop turn over several more times. The count must not move.
        val after = journal.count { it.startsWith("radar reconnect in") }
        pumpUntil { journal.count { it.startsWith("radar reconnect in") } > after }
        assertEquals(
            "one line per off-episode, however many attempts it makes; journal=$journal",
            1,
            journal.count { it.startsWith("radar reconnect in") },
        )

        // A SECOND loop must record its own first backoff. Clearing the latch
        // only on a successful decode looks equivalent and is not: a restart
        // against a radar that never decodes would then journal no backoff line
        // at all, which is the absent-radar case the journal is read for. The
        // single-loop assertion above cannot see this.
        controller.forceReconnect()
        // start() returns early while the previous job is still active, so
        // wait for the cancellation to land.
        assertTrue(pumpUntil { !controller.isActive() })
        controller.start("TestRadar", mac)
        assertTrue(
            "a restarted loop must record its own backoff; journal=$journal",
            pumpUntil { journal.count { it.startsWith("radar reconnect in") } >= 2 },
        )
        controller.forceReconnect()
    }

    // ── handshake abort takes the quick-reconnect branch ────────────────────────

    @Test fun handshakeAbortTakesQuickReconnect() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpServicesMissingTx)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)

        assertTrue(
            "a missing handshake TX char must abort into the quick-reconnect branch, naming the step",
            pumpUntil { journalHas("radar handshake aborted at tx-char-missing (quick reconnect)") },
        )
        controller.forceReconnect()
    }

    /**
     * A radar that never reaches the decode loop opens no capture log, so the
     * probe in prefs is the only place a rider's diagnostic bundle can carry
     * what the device exposed and where the handshake stopped.
     */
    @Test fun handshakeAbortRecordsTheDiscoveredTableAndTheStoppingPoint() = runTest {
        val link = Link()
        val p = prefs()
        p.radarLinkProbe = null
        // Wall clock under the test's control, so the anti-rewrite assertion
        // below fails on a real rewrite instead of depending on two attempts
        // landing in different milliseconds.
        var wall = 1_786_034_957_178L
        val controller = controller(
            link,
            prefs = p,
            wallClock = { wall },
            setUp = ::setUpServicesMissingTx,
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { p.radarLinkProbe != null })

        // The stamp is the wall clock, not a placeholder: the maintainer reads
        // it as "failing this way since".
        assertEquals(
            "since=1786034957178 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )

        // The abort loop retries with the same answer. Rewriting the pref each
        // time would churn SharedPreferences and fan out its change listener
        // for the whole ride, and would move the stamp so a bug report could
        // never show how long it has been failing. Moving the clock first means
        // a rewrite is visible rather than merely possible.
        wall += 60_000L
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })
        assertEquals(
            "the unchanged result must not be rewritten",
            "since=1786034957178 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )
        controller.forceReconnect()
    }

    // ── setup transcript: the capture log's reach ───────────────────────────────

    /** With the transcript off, a handshake-failing radar produces no capture
     *  file at all - the file opens only after a successful handshake. Pinned
     *  so the transcript path cannot quietly become the default. */
    @Test fun transcriptOffKeepsCaptureClosedThroughAnAbort() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-off").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar handshake aborted at tx-char-missing (quick reconnect)") })

        val dir = File(root, CaptureLogManager.CAPTURE_DIR)
        assertTrue(
            "no capture file for an aborting radar with the transcript off",
            !dir.exists() || dir.listFiles().isNullOrEmpty(),
        )
        controller.forceReconnect()
    }

    /** With the transcript on, the file opens before the connect and one file
     *  accumulates the retries: the abort reason and the discovered-service
     *  line - both dropped on the null writer otherwise - are in it. */
    @Test fun transcriptOnCapturesTheAbortingHandshakeAcrossRetries() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-on").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = capture,
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar handshake aborted at tx-char-missing (quick reconnect)") })
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        capture.flushNow()
        val files = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!
        assertEquals("retries accumulate into one file, not one per attempt", 1, files.size)
        val lines = files.single().readLines()
        assertTrue(
            "the abort reason must be in the transcript: $lines",
            lines.any { it.contains("# script: ABORT: handshake TX characteristic not found") },
        )
        assertTrue(
            "the discovered-service line must be in the transcript",
            lines.any { it.startsWith("# services discovered status=") },
        )

        // The file the retries accumulated into still closes when the loop
        // exits, or the transcript never gzips and never appears in the Debug
        // screen's shareable list.
        controller.forceReconnect()
        assertTrue(
            "the transcript must close and gzip when the reconnect loop exits",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
    }

    /**
     * Turning the transcript toggle off closes the accumulated file, WITHOUT
     * the loop being cancelled. This is the route the app itself tells riders
     * to use ("turn it off when you're done: the log appears in the list once
     * it closes"), and it works only because the pref is read per attempt: a
     * tidy-up hoisting that read out of the attempt would leave every rider
     * who follows the on-screen instruction with a file that never appears.
     */
    @Test fun turningTheTranscriptOffClosesTheAccumulatedFile() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-toggled-off").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        p.setupTranscriptEnabled = false

        assertTrue(
            "the transcript must close and gzip once the toggle goes off, with the loop still running",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
        controller.forceReconnect()
    }

    /**
     * Turning the capture-log MASTER switch off closes an open transcript at
     * the next attempt. The transcript spans the reconnect loop, so without
     * this the switch stops governing the file it opened, while its own
     * subtitle promises it takes effect on the next radar connection.
     */
    @Test fun turningCaptureLoggingOffClosesAnOpenTranscript() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-master-off").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        // Reads the live pref rather than a constant, which is what makes the
        // switch reachable from inside the manager at all.
        val controller = controller(
            link,
            prefs = p,
            setUp = ::setUpServicesMissingTx,
            captureLog = CaptureLogManager(
                externalFilesDir = { root },
                captureLoggingEnabled = { p.captureLoggingEnabled },
            ),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        p.captureLoggingEnabled = false

        assertTrue(
            "the master switch must close the open transcript at the next attempt",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
        // And nothing reopens behind it while the loop keeps retrying.
        val before = link.openCount
        assertTrue(pumpUntil { link.openCount >= before + 2 })
        assertTrue(
            "no new plain log may be opened once logging is off",
            File(root, CaptureLogManager.CAPTURE_DIR)
                .listFiles()?.none { it.name.endsWith(".log") } ?: true,
        )
        controller.forceReconnect()
    }

    /**
     * A link that stops at a different step on alternating attempts keeps each
     * answer's OWN first-seen stamp. A single last-answer slot differs from the
     * previous answer every time, so it would rewrite every attempt and restamp
     * on every flip - and a flapping link is exactly the case the stamp is for.
     */
    @Test fun anAlternatingAbortKeepsEachAnswersOwnFirstSeenStamp() = runTest {
        val link = Link()
        val p = prefs()
        p.radarLinkProbe = null
        var wall = 1_000L
        // Odd attempts miss the TX characteristic; even attempts present the
        // full radar table, so the two answers alternate.
        val controller = controller(
            link,
            prefs = p,
            wallClock = { wall },
            setUp = { g -> if (link.openCount % 2 == 1) setUpServicesMissingTx(g) else setUpRadarServices(g) },
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { p.radarLinkProbe != null })
        val firstAnswer = p.radarLinkProbe
        assertEquals("since=1000 svc=2800[2811] out=tx-char-missing", firstAnswer)

        // Second attempt: a different answer, so a new stamp is correct.
        wall = 2_000L
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertTrue(pumpUntil { p.radarLinkProbe != firstAnswer })
        val secondAnswer = p.radarLinkProbe
        assertTrue(
            "the second answer takes its own stamp: $secondAnswer",
            secondAnswer!!.startsWith("since=2000 "),
        )

        // Third attempt returns to the FIRST answer. Its stamp must be the
        // original one, not the clock as it now reads.
        wall = 9_000L
        assertTrue(pumpUntil { link.openCount >= 3 })
        assertTrue(pumpUntil { p.radarLinkProbe == firstAnswer })
        assertEquals(
            "returning to an answer must restore its first-seen stamp, not restamp it",
            "since=1000 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )
        controller.forceReconnect()
    }

    /**
     * A stored answer seeds the debounce, so a restart does not rewrite an
     * unchanged result with a fresh stamp. Without it the field means "first
     * seen since the last reboot", and a radar failing the same way for weeks
     * reports seconds.
     */
    @Test fun aStoredProbeSurvivesARestartWithItsOriginalStamp() = runTest {
        val link = Link()
        val p = prefs()
        // As a previous process left it.
        p.radarLinkProbe = "since=1000 svc=2800[2811] out=tx-char-missing"
        val controller = controller(
            link,
            prefs = p,
            wallClock = { 9_999_999L },
            setUp = ::setUpServicesMissingTx,
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        assertEquals(
            "a restart must not restamp an answer that has not changed",
            "since=1000 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )
        controller.forceReconnect()
    }

    /** Transcript off, working radar: the per-attempt lifecycle is untouched -
     *  the file opens after the handshake and closes (gzipped) on teardown. */
    @Test fun captureClosesPerAttemptWithTranscriptOff() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-transcript-off-ok").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        val controller = controller(
            link,
            prefs = p,
            captureLog = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true }),
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })

        // Radar drops; the reconnect loop stays alive. The attempt's file must
        // gzip NOW, not when the loop eventually exits.
        requireNotNull(link.cb).onConnectionStateChange(
            requireNotNull(link.gatt),
            BluetoothGatt.GATT_SUCCESS,
            BluetoothProfile.STATE_DISCONNECTED,
        )
        assertTrue(
            "the attempt's file must gzip on teardown while the loop is still running",
            pumpUntil {
                File(root, CaptureLogManager.CAPTURE_DIR)
                    .listFiles()?.any { it.name.endsWith(".log.gz") } ?: false
            },
        )
        controller.forceReconnect()
    }

    /** A capture log is shared as a file nothing masks, so it holds no device
     *  name, even with the transcript on. */
    @Test fun aCaptureLogNeverCarriesTheRadarsName() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-capture-name").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)

        // A serial longer than a millisecond stamp, so no stamp can hold it.
        controller.start("XYZ73521948260573", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })

        capture.flushNow()
        val text = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readText()
        assertTrue("the transcript must have reached the handshake: $text", text.contains("# script: handshake complete"))
        assertFalse(text, text.contains("XYZ"))
        assertFalse(text, text.contains("73521948260573"))
        controller.forceReconnect()
    }

    /** The radar sends a status frame, with the rider's speed, as its stream
     *  starts: after the stream's subscribe and before the file opens. The
     *  decoder reads it, so a replay needs it too, after the whole header,
     *  since a replay tool may stop reading the header at the first frame. */
    @Test fun aFrameSentWhileTheConnectionIsSetUpIsCapturedAfterTheHeader() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-capture-early").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        val v2Cccd = requireNotNull(link.gatt).getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2).getDescriptor(Uuids.CCCD)

        @Suppress("DEPRECATION")
        fun v2Subscribed() = v2Cccd.value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
        assertTrue(pumpUntil { v2Subscribed() })
        assertFalse("still inside the handshake; journal=$journal", journalHas("radar handshake complete"))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, fullStatusFrame)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
        assertEquals("the status frame's speed", 5f, RadarStateBus.state.value.bikeSpeedMs)

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        assertTrue(lines.first(), lines.first().startsWith("# bike-radar capture started"))
        val packets = lines.map { it.split(" ") }.filter { it.size == 3 && it[1] == "3204" }
        assertEquals("lines=$lines", listOf(fullStatusFrame, v2TargetFrame), packets.map { it[2] })
        assertTrue("stamps in file order: $packets", packets[0][0].toLong() <= packets[1][0].toLong())
        val firstFrame = lines.indexOfFirst { it.split(" ").let { p -> p.size == 3 && p[1] == "3204" } }
        listOf("# bike-radar capture started", "# format: ", "# app ", "# clock ", "# radar_fw ", "# settings ").forEach { header ->
            assertTrue("$header before the first frame; lines=$lines", lines.take(firstFrame).any { it.startsWith(header) })
        }
        // The handshake's replies, the device-ID frame among them, stay out,
        // and so does the serial read.
        assertFalse("lines=$lines", lines.any { " 2811 " in it })
        assertFalse("lines=$lines", lines.any { "2a25" in it })
        controller.forceReconnect()
    }

    /** With the setup transcript the file is already open when the stream
     *  starts, so the status frame goes in as it arrives, inside the
     *  transcript and ahead of the firmware line. */
    @Test fun aFrameSentWhileTheConnectionIsSetUpGoesInAsItArrivesWithTheTranscript() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-capture-transcript").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        p.setupTranscriptEnabled = true
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        val v2Cccd = requireNotNull(link.gatt).getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2).getDescriptor(Uuids.CCCD)

        @Suppress("DEPRECATION")
        fun v2Subscribed() = v2Cccd.value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
        assertTrue(pumpUntil { v2Subscribed() })
        assertFalse("still inside the handshake; journal=$journal", journalHas("radar handshake complete"))
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, fullStatusFrame)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        val status = lines.indexOfFirst { it.endsWith(" 3204 $fullStatusFrame") }
        val firmware = lines.indexOfFirst { it.startsWith("# radar_fw ") }
        val sequenceDone = lines.indexOfFirst { it.startsWith("# script: DIS-CCCD-DIS sequence complete") }
        assertTrue("lines=$lines", status in 0 until firmware)
        assertTrue("lines=$lines", status in 0 until sequenceDone)
        controller.forceReconnect()
    }

    /** Settings away from every default, so a header written from defaults,
     *  or from a different snapshot, cannot match. */
    private fun riderSettings(p: Prefs) {
        p.alertMaxDistanceM = 33
        p.closingSpeedCeilingMs = 40
    }

    /** The capture header carries the alert settings beside the firmware line,
     *  so a replay knows which settings the ride was decided with. */
    @Test fun theCaptureHeaderRecordsTheAlertSettings() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-alert-settings").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        riderSettings(p)
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        val fw = lines.indexOfFirst { it.startsWith("# radar_fw ") }
        assertTrue("no firmware line: $lines", fw >= 0)
        val settings = lines[fw + 1]
        assertTrue(settings, settings.startsWith("# settings alert_max_m=33 "))
        assertTrue(settings, settings.endsWith(" ceiling_mps=40"))
        controller.forceReconnect()
    }

    /** The legacy stream's capture carries the same header: a range-only
     *  radar's ride is replayed too, and its reports come from hardware
     *  nobody here owns. */
    @Test fun theLegacyCaptureHeaderRecordsTheAlertSettings() = runTest {
        val link = Link()
        val root = Files.createTempDirectory("radar-legacy-settings").toFile()
        val p = prefs()
        p.captureLoggingEnabled = true
        riderSettings(p)
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, prefs = p, captureLog = capture, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })

        capture.flushNow()
        val lines = File(root, CaptureLogManager.CAPTURE_DIR).listFiles()!!.single().readLines()
        assertTrue("no firmware line: $lines", lines.any { it.startsWith("# radar_fw rev=") })
        val settings = lines.single { it.startsWith("# settings ") }
        assertTrue(settings, settings.startsWith("# settings alert_max_m=33 "))
        assertTrue(settings, settings.endsWith(" ceiling_mps=40"))
        controller.forceReconnect()
    }

    /**
     * A radar whose handshake aborts AFTER the battery step still reports its
     * battery.
     *
     * This is the only battery such a radar can produce: the notify loop that
     * normally feeds the bus is past the abort, and `scheduleRead` stands the
     * one-shot reader down for as long as the link coroutine is alive, which
     * for a permanently-aborting radar is forever. Before this, a rider in
     * that state saw no battery at all and the card could not read Connected.
     */
    @Test fun anAbortingRadarStillReportsTheBatteryTheHandshakeRead() = runTest {
        val link = Link()
        // Full service map, so the sequence gets past the battery read, but no
        // handshake replies are fed, so it aborts at the AMV open that follows.
        val controller = controller(link, setUp = ::setUpRadarServices)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journal.any { it.startsWith("radar handshake aborted at") } })

        // 0x64 is what the harness driver answers the battery read with.
        assertTrue(
            "an aborting radar must still surface a battery reading",
            pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 100 },
        )
        controller.forceReconnect()
    }

    // ── legacy-stream fallback: the gate, pinned in both directions ────────────

    /**
     * A radar with no V2 characteristic falls back to the legacy stream after
     * the handshake aborts, and its targets reach the state bus.
     *
     * This is the whole point of the fallback: a device that cannot run the
     * handshake at all still produces a usable radar.
     */
    @Test fun aRadarWithNoV2CharFallsBackToTheLegacyStream() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        // The cache clear comes FIRST and costs a whole reconnect cycle. Pin
        // the order and the cost, not just the destination: without this the
        // branch can be deleted outright and this test still passes, because
        // the subscribe simply arrives one attempt earlier. That is exactly
        // how a maintainer reads an unexplained extra reconnect and removes it.
        assertTrue(
            "the first legacy candidate must clear the cache, not subscribe",
            pumpUntil { journalHas("radar legacy candidate; cache refresh=true") },
        )
        assertFalse(
            "no subscribe may happen on the attempt that found the candidate",
            journalHas("radar legacy stream subscribe"),
        )
        assertTrue(
            "the fallback must run after the abort",
            pumpUntil { journalHas("radar legacy stream subscribe ok=true") },
        )
        assertTrue(
            "the subscribe must land on a LATER connection than the candidate",
            link.openCount >= 2,
        )

        // One threat packet: track 1 at 24 m, with the vehicle-present bit set.
        requireNotNull(link.cb).onCharacteristicChanged(
            requireNotNull(link.gatt),
            requireNotNull(link.gatt).getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V1),
            byteArrayOf(0x02, 0x81.toByte(), 24, 0x00),
        )
        assertTrue(
            "the decoded target must reach the state bus",
            pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } },
        )
        assertEquals(DataSource.V1, RadarStateBus.state.value.source)
        controller.forceReconnect()
    }

    /**
     * The legacy path reads the standard battery service, and follows its
     * notifications afterwards.
     *
     * This is the ONLY battery a radar on this path can report. It aborts
     * before the setup sequence reaches its own battery step, and the
     * one-shot reader stands down while a link is live, so without this read
     * the rider's battery chip stays empty for the whole ride.
     */
    @Test fun theLegacyPathReportsBatteryAndFollowsItsNotifications() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = ::setUpLegacyOnlyRadarWithBattery)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        // The driver answers the read with 0x64.
        assertTrue(
            "the one-shot read must reach the battery bus",
            pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 100 },
        )
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })

        // And the subscribe is live: a later notification moves the value,
        // which a read-once-and-forget path would leave stuck at 100 all ride.
        requireNotNull(link.cb).onCharacteristicChanged(
            requireNotNull(link.gatt),
            requireNotNull(link.gatt).getService(Uuids.SVC_BATTERY).getCharacteristic(Uuids.CHAR_BATTERY),
            byteArrayOf(0x2A),
        )
        assertTrue(
            "a battery notification on the legacy link must update the bus",
            pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 42 },
        )
        assertEquals("a battery read or notify is not the legacy stream", 0, gateway.connects)
        controller.forceReconnect()
    }

    @Test fun aLegacyRadarWhoseFirstBatteryReadingIsRefusedStillGetsBatteryNotifies() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadarWithBattery)
        startDriver(link, batteryByte = 0xFF.toByte())
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        val cccd = requireNotNull(link.gatt).getService(Uuids.SVC_BATTERY).getCharacteristic(Uuids.CHAR_BATTERY).getDescriptor(Uuids.CCCD)

        // The shadow keeps a written CCCD's bytes on the descriptor, readable
        // only through the deprecated getter.
        @Suppress("DEPRECATION")
        fun subscribed() = cccd.value?.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == true
        assertTrue(
            "the battery notifications must be enabled whatever the first reading was",
            pumpUntil(timeoutMs = 1_000) { subscribed() },
        )
        assertEquals("the refused reading itself goes nowhere", null, BatteryStateBus.entries.value["testradar"])
        controller.forceReconnect()
    }

    @Test fun aLegacyBatteryReadWithNoAnswerSubscribesNothing() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadarWithBattery)
        startDriver(link, batteryByte = null)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } })
        // Past the read's 5 s op timeout (`BleOpQueue.DEFAULT_TIMEOUT_MS`), when
        // a subscribe after it would go out.
        pumpUntil(timeoutMs = 6_000) { false }
        val cccd = requireNotNull(link.gatt).getService(Uuids.SVC_BATTERY).getCharacteristic(Uuids.CHAR_BATTERY).getDescriptor(Uuids.CCCD)

        @Suppress("DEPRECATION")
        val written = cccd.value
        assertEquals("no battery subscribe after a read with no answer", null, written)
        controller.forceReconnect()
    }

    @Test fun aLegacyBatteryReadWithNoAnswerDoesNotHoldTheLegacyFrames() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadarWithBattery)
        startDriver(link, batteryByte = null)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        val late = framesLateOnTheBus { notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "0281%02x00".format(it)) }
        assertEquals("frames still off the bus 100 ms after they arrived", emptyList<Int>(), late)
        assertEquals("the read was never answered", null, BatteryStateBus.entries.value["testradar"])
        controller.forceReconnect()
    }

    /** Forwards every callback the controller handles, recording each
     *  descriptor write and characteristic read the shadow answers, with
     *  whether the low-power connection priority had been asked for by then.
     *  The shadow answers both inside the call that submits them. */
    private class RecordingOps(
        private val inner: BluetoothGattCallback,
        private val ops: MutableList<String>,
    ) : BluetoothGattCallback() {
        private fun lowPower(g: BluetoothGatt) = shadowOf(g).connectionPriority == BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
        private fun tail(ch: BluetoothGattCharacteristic) = ch.uuid.toString().substring(4, 8)

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = inner.onConnectionStateChange(g, status, newState)
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = inner.onServicesDiscovered(g, status)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ops += "cccd ${tail(d.characteristic)} low_power=${lowPower(g)}"
            inner.onDescriptorWrite(g, d, status)
        }

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            ops += "read ${tail(ch)} low_power=${lowPower(g)}"
            inner.onCharacteristicRead(g, ch, status)
        }
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            ops += "read ${tail(ch)} low_power=${lowPower(g)}"
            inner.onCharacteristicRead(g, ch, value, status)
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = inner.onCharacteristicWrite(g, ch, status)
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = inner.onMtuChanged(g, mtu, status)

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) = inner.onCharacteristicChanged(g, ch)
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) = inner.onCharacteristicChanged(g, ch, value)
    }

    /** What every [setUpRecordedLegacyRadarWithBattery] connection did, in order. */
    private val recordedOps: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The legacy radar with a battery service, whose battery read the shadow
     *  answers with 80 %, recorded by [RecordingOps]. */
    private fun setUpRecordedLegacyRadarWithBattery(g: BluetoothGatt) {
        shadowOf(g).setGattCallback(RecordingOps(shadowOf(g).gattCallback, recordedOps))
        setUpLegacyOnlyRadarWithBattery(g)
        @Suppress("DEPRECATION")
        g.getService(Uuids.SVC_BATTERY).getCharacteristic(Uuids.CHAR_BATTERY).setValue(byteArrayOf(0x50))
    }

    @Test fun theLegacyBatteryOpsGoOutBeforeTheConnectionPriorityRequest() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpRecordedLegacyRadarWithBattery)
        startDriver(link, batteryByte = null)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertTrue(pumpUntil { shadowOf(requireNotNull(link.gatt)).connectionPriority == BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER })
        assertEquals(
            listOf("cccd 3203 low_power=false", "read 2a19 low_power=false", "cccd 2a19 low_power=false"),
            recordedOps.toList().dropWhile { !it.startsWith("cccd 3203") },
        )
        controller.forceReconnect()
    }

    /** A GATT whose connection-priority request throws, as Android's does
     *  once Bluetooth connect is revoked. */
    @Implements(BluetoothGatt::class)
    class PriorityRequestRefused : ShadowBluetoothGatt() {
        @Implementation
        override fun requestConnectionPriority(connectionPriority: Int): Boolean = throw SecurityException("needs BLUETOOTH_CONNECT")
    }

    @Test
    @Config(shadows = [PriorityRequestRefused::class])
    fun aRefusedPriorityRequestLeavesTheLegacyStreamRunning() = runTest {
        // The request runs in a job of its own on a scope with no exception
        // handler, so the throw must not escape that job.
        ShadowLog.clear()
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertTrue(pumpUntil { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg.startsWith("requestConnectionPriority threw") } })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } })
        controller.forceReconnect()
    }

    /**
     * A heartbeat that changes no track still publishes, so the link reads
     * live.
     *
     * On an empty road heartbeats are the only traffic this stream carries.
     * Publishing only on a changed track set would leave the last-published
     * timestamp frozen at the moment the road cleared, and every consumer
     * scoring liveness off it - the Settings card, the overlay, the drop cue -
     * would call a perfectly healthy radar stale within seconds.
     */
    @Test fun aLegacyHeartbeatKeepsThePublishedStateFresh() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertEquals("an acknowledged subscribe is not data", 0, gateway.connects)
        assertFalse("nor is it the stream going live in the journal", journalHas("radar legacy stream live"))

        // A bare heartbeat on an empty road: the decoder has no track to
        // prune, so it reports no change and returns nothing to publish.
        // Publishing only on a decoder result would leave the bus untouched,
        // which is the frozen-timestamp bug: nothing here would ever mark the
        // source as live.
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02")
        assertTrue(
            "a no-change heartbeat must still reach the state bus",
            pumpUntil { RadarStateBus.state.value.source == DataSource.V1 },
        )
        assertTrue(
            "and it carries no phantom target",
            RadarStateBus.state.value.vehicles.isEmpty(),
        )
        assertEquals("a heartbeat is the legacy radar streaming", 1, gateway.connects)
        // A threat packet after it is the witness that the loop read more.
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } })
        assertEquals("once per connection", 1, gateway.connects)
        assertEquals(1, journal.count { it == "radar legacy stream live" })
        controller.forceReconnect()
    }

    @Test fun aLegacyFrameDrainedAfterTheDisconnectDoesNotMarkTheRadarUp() = runTest {
        // The legacy twin of the V2 test above: the loop still drains a
        // heartbeat buffered before the disconnect, and later attempts send
        // nothing, so any "connected" is the drained frame's.
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        val gatt = requireNotNull(link.gatt)
        val cb = requireNotNull(link.cb)
        val opened = link.openCount
        cb.onCharacteristicChanged(gatt, gatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V1), "02".hexToBytes())
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount > opened })
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        assertEquals("events=${gateway.events}", 0, gateway.connects)
        assertFalse("nor does the journal say it went live", journalHas("radar legacy stream live"))
    }

    // ── the radar remembered as distance-only ───────────────────────────────────

    @Test fun aLegacyStreamThatDeliversIsRememberedAsDistanceOnly() = runTest {
        val link = Link()
        val p = prefs()
        val controller = controller(link, prefs = p, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertEquals("an acknowledged subscribe is not data", null, p.rangeOnlyRadarMac)

        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02")
        assertTrue(pumpUntil { journalHas("radar legacy stream live") })
        assertEquals("AA:BB:CC:DD:EE:FF", p.rangeOnlyRadarMac)
        controller.forceReconnect()
    }

    @Test fun aLegacyStreamThatNeverDeliversIsNotRemembered() = runTest {
        val link = Link()
        val p = prefs()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, prefs = p, setUp = ::setUpLegacyOnlyRadar, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        clockMs.set(8_000L)
        assertTrue(pumpUntil { journalHas("radar legacy stream silent") })
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        assertEquals(null, p.rangeOnlyRadarMac)
    }

    @Test fun aV2FrameForgetsTheRadarWasDistanceOnly() = runTest {
        val link = Link()
        val p = prefs()
        p.rangeOnlyRadarMac = "aa:bb:cc:dd:ee:ff"
        val controller = controller(link, prefs = p)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        assertEquals("a finished handshake is not a V2 frame", "aa:bb:cc:dd:ee:ff", p.rangeOnlyRadarMac)

        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        assertEquals(null, p.rangeOnlyRadarMac)
        controller.forceReconnect()
    }

    @Test fun aV2FrameFromAnotherRadarForgetsTheRememberedOne() = runTest {
        // The slot says the radar that streamed last was distance-only, so a
        // full radar streaming since makes that untrue.
        val link = Link()
        val p = prefs()
        p.rangeOnlyRadarMac = "11:22:33:44:55:66"
        val controller = controller(link, prefs = p)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { journalHas("radar V2 stream live") })
        assertEquals(null, p.rangeOnlyRadarMac)
        controller.forceReconnect()
    }

    // Once per connection, not per frame. The value set by hand between the
    // frames is what a second write would overwrite.

    @Test fun aSecondV2FrameLeavesTheRememberedRadarAlone() = runTest {
        val link = Link()
        val p = prefs()
        p.rangeOnlyRadarMac = "11:22:33:44:55:66"
        val controller = controller(link, prefs = p)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { p.rangeOnlyRadarMac == null })

        p.rangeOnlyRadarMac = "11:22:33:44:55:66"
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        // First in, first out: the battery reading is the witness that the
        // loop has read the second frame.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        assertEquals("11:22:33:44:55:66", p.rangeOnlyRadarMac)
        controller.forceReconnect()
    }

    @Test fun aSecondLegacyFrameLeavesTheRememberedRadarAlone() = runTest {
        val link = Link()
        val p = prefs()
        val controller = controller(link, prefs = p, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02")
        assertTrue(pumpUntil { p.rangeOnlyRadarMac == mac })

        p.rangeOnlyRadarMac = null
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } })
        assertEquals(null, p.rangeOnlyRadarMac)
        controller.forceReconnect()
    }

    /**
     * When the cache clear FAILS, the fallback is refused outright.
     *
     * `BluetoothGatt.refresh()` is a hidden method reached by reflection, and
     * a future Android could remove it. On that day no service table can be
     * verified, and the choice is between refusing the fallback and pinning
     * every V2 radar whose cached table happens to be missing 6a4e3204. The
     * rider whose radar is genuinely legacy loses a feature they did not have
     * before; the rider whose radar is healthy would lose V2 until they
     * power-cycled it. This test is the argument for that trade.
     *
     * It is reachable at all only because the refresh is an injected seam.
     * The real call returns false under Robolectric, so without the seam
     * every legacy test would pin this branch while appearing to test the
     * one that takes the fallback.
     */
    @Test fun aFailedCacheClearRefusesTheLegacyFallbackRatherThanRiskingThePin() = runTest {
        val link = Link()
        val controller = controller(
            link,
            setUp = ::setUpLegacyOnlyRadar,
            refreshGatt = { false },
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(
            "a failed cache clear must be journalled as the fallback being unavailable",
            pumpUntil { journalHas("radar legacy fallback unavailable (cache refresh failed)") },
        )
        // Several further attempts, so this is a refusal and not merely a
        // delay: the loop keeps retrying and must never reach the subscribe.
        assertTrue(pumpUntil { link.openCount >= 3 })
        assertFalse(
            "an unverifiable table must never reach the legacy subscribe",
            journalHas("radar legacy stream subscribe"),
        )
        controller.forceReconnect()
    }

    /** A legacy stream that goes silent is torn down by the same watchdog the
     *  V2 path uses. Without it a dead radar holds the link open and the
     *  reconnect loop never gets to try again. */
    @Test fun watchdogTearsDownSilentLegacyStream() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, gateway = gateway, setUp = ::setUpLegacyOnlyRadar, clock = { clockMs.get() })
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })

        clockMs.set(1_000L + RadarLinkController.V2_FRAME_STALL_MS + 2_000L)
        assertTrue(
            "a silent legacy stream must be torn down by the watchdog",
            pumpUntil { journalHas("radar legacy stream silent") },
        )
        assertWatchdogLine("radar legacy stream silent 7000ms, last received never, loop=waiting; tearing down")
        // As on the V2 stream, the unanswered disconnect leaves the app to end
        // the link a tick later. The next legacy link's watchdog counts on the
        // frozen clock, so it never tears down.
        val torn = requireNotNull(link.gatt)
        val opened = link.openCount
        val edgesBefore = gateway.events.size
        pumpUntil(timeoutMs = 5_000) { false }
        assertWatchdogLine("radar legacy stream silent 7000ms, last received never, loop=waiting; tearing down")
        assertEquals("journal=$journal", 1, journal.count { it == notAnsweredLine })
        assertEquals(2_000L, writtenAt { it == notAnsweredLine } - silentLines().single().second)
        assertTrue("events=${gateway.events}", gateway.events.drop(edgesBefore).contains("disconnected"))
        assertTrue("the GATT must be closed", shadowOf(torn).isClosed)
        assertTrue("the loop must open the next link", link.openCount > opened)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun aLegacyWatchdogDisconnectThatThrowsIsJournalledAsThrown() = runTest {
        val t = aWatchdogDisconnectThatThrows(SecurityException("needs BLUETOOTH_CONNECT"), legacy = true)
        assertEndedAtOnceAsThrown(t)
        t.controller.forceReconnect()
    }

    /** Starts a legacy link and receives one heartbeat at 1 s through the
     *  pre-Android-13 callback, which decodes at 2 s. */
    private suspend fun TestScope.legacyLinkWithOneHeartbeat(
        clockMs: java.util.concurrent.atomic.AtomicLong,
        gateway: FakeGateway = FakeGateway(),
    ): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(link, gateway = gateway, setUp = ::setUpLegacyOnlyRadar, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        val gatt = requireNotNull(link.gatt)
        val v1 = gatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V1)
        @Suppress("DEPRECATION")
        v1.setValue("02".hexToBytes())
        @Suppress("DEPRECATION")
        requireNotNull(link.cb).onCharacteristicChanged(gatt, v1)
        clockMs.set(2_000L)
        assertTrue(pumpUntil { journalHas("radar legacy stream live") })
        return link to controller
    }

    @Test fun aSilentLegacyStreamSaysWhenItLastReceived() = runTest {
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val (link, controller) = legacyLinkWithOneHeartbeat(clockMs)
        clockMs.set(9_000L)
        assertTrue("journal=$journal", pumpUntil { journalHas("stream silent") })
        assertWatchdogLine("radar legacy stream silent 7000ms, last received 8000ms ago, loop=waiting; tearing down")
        // The watchdog chose this ending, so it records no gap.
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertFalse("journal=$journal", journalHas("radar link lost"))
        controller.forceReconnect()
    }

    @Test fun aLegacyLinkThatEndedLeavesNoWatchdogBehind() = runTest {
        // The first connection finds the legacy candidate, the second streams
        // it, and the third parks at discovery, so no watchdog of its own runs.
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(
            link,
            setUp = { g -> if (link.openCount <= 2) setUpLegacyOnlyRadar(g) else setUpNoDiscover(g) },
            clock = { clockMs.get() },
        )
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 3 })
        clockMs.set(30_000L)
        pumpUntil(timeoutMs = 5_000) { false }
        assertEquals("journal=$journal", emptyList<Pair<String, Long>>(), silentLines())
        controller.forceReconnect()
    }

    @Test fun aLegacyLinkLostJournalsItsGapToo() = runTest {
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val gateway = FakeGateway()
        val (link, controller) = legacyLinkWithOneHeartbeat(clockMs, gateway)
        clockMs.set(4_500L)
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue("journal=$journal", journalHas("radar link lost status=147 3500ms after its last frame"))
        // Journalled, but never handed on: a range-only radar cannot show
        // the rider was not riding, so it never feeds the radar-left-on alarm.
        assertEquals("losses=${gateway.losses}", emptyList<LinkLoss>(), gateway.losses.filterNotNull())
        controller.forceReconnect()
    }

    /**
     * A radar that HAS the V2 characteristic must never reach the legacy
     * subscribe, whatever the handshake does.
     *
     * Subscribing the legacy CCCD pins such a radar out of V2, and the pin
     * survives every later reconnect until the unit is power-cycled. So this
     * is not a preference about which stream is nicer: it is the guard that
     * stops a transient handshake failure costing a healthy radar its modern
     * stream. Do not relax the gate to a retry count.
     */
    @Test fun aV2CapableRadarNeverFallsBackHoweverTheHandshakeEnds() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpV2RadarWithFailingHandshake)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        // The handshake aborts, exactly as for the legacy radar above.
        assertTrue(pumpUntil { journal.any { it.startsWith("radar handshake aborted at") } })
        // Give the loop several further attempts to be sure the fallback is
        // not merely late.
        assertTrue(pumpUntil { link.openCount >= 3 })

        assertFalse(
            "a radar with a V2 characteristic must never subscribe the legacy stream",
            journal.any { it.contains("legacy stream") },
        )
        controller.forceReconnect()
    }

    @Test fun aDisconnectBeforeTheOpenerReturnsStillClosesTheGatt() = runTest {
        // The callback can run on a binder thread before connectGatt has
        // returned the client.
        val link = Link()
        val opened = mutableListOf<BluetoothGatt>()
        val setUp: (BluetoothGatt) -> Unit = { g ->
            opened += g
            if (opened.size == 1) requireNotNull(link.cb).onConnectionStateChange(g, 133, BluetoothProfile.STATE_DISCONNECTED)
        }
        val controller = controller(link, setUp = setUp)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { link.openCount >= 2 })
        assertTrue("the first GATT must be closed", shadowOf(opened.first()).isClosed)
        controller.forceReconnect()
    }

    // ── connectGatt returning null is journalled and ends the attempt ───────────

    @Test fun nullGattIsHandled() = runTest {
        val link = Link()
        val p = prefs()
        p.radarLinkProbe = LinkProbe.render(1_000L, LinkProbe.format(emptyList(), "handshake-ok"))
        val controller = controller(link, prefs = p, returnNull = true)

        controller.start("TestRadar", mac)
        assertTrue(
            "a null GATT must be journalled",
            pumpUntil { journalHas("radar connectGatt returned null") },
        )
        assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=no-gatt") == true })
        val probe = requireNotNull(p.radarLinkProbe)
        assertFalse("the previous answer must not survive, got: $probe", probe.contains("handshake-ok"))
        controller.forceReconnect()
    }

    /**
     * Losing the bond and re-pairing must leave the link startable again.
     *
     * The deadlock this pins: bond loss cleared the MAC the receiver matches
     * on, so the BOND_BONDED branch that lifts the bond-lost flag could never
     * run, and start() refuses while that flag is set. The rider re-paired,
     * which is what the app's own notification tells them to do, and the link
     * stayed dead until the service was destroyed - no radar, no alerts.
     */
    @Test
    fun rePairingAfterBondLossIsRecognised() = runTest {
        val controller = controller(Link())
        controller.registerBondReceiver()
        // Arms the bond watch. The connection attempt itself is irrelevant.
        controller.start("TestRadar", mac)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        assertTrue(
            "bond loss should stop the reconnect loop",
            journal.any { it.contains("bond removed") },
        )

        sendBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        assertTrue(
            "re-pairing must lift the bond-lost gate",
            journal.any { it.contains("re-paired") },
        )
    }

    /**
     * A re-pair the BOND_BONDED broadcast cannot report must still lift the
     * gate, because the adapter is asked directly.
     *
     * Two ordinary situations produce no usable broadcast: the rider owns a
     * second radar whose sighting moves the bond watch on, and a re-pair that
     * lands on a different address. Both leave the watch pointing somewhere
     * other than the radar being re-paired, so the receiver's match fails and
     * the flag stays set for the life of the process. This drives the first:
     * a second radar takes the watch, then the original is re-paired with no
     * broadcast that can match it.
     */
    @Test
    fun aRePairNoBroadcastCanReportStillLiftsTheGate() = runTest {
        val otherRadar = "11:22:33:44:55:66"
        val controller = controller(Link())
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        assertTrue(
            "bond loss should stop the reconnect loop",
            journal.any { it.contains("bond removed") },
        )

        // A sighting of the rider's other radar takes the bond watch. It is
        // unbonded, so the gate holds and nothing is now watching `mac`.
        controller.start("TestRadar", otherRadar)
        assertFalse(
            "an unbonded radar must not lift the gate",
            controller.isActive(),
        )
        assertTrue(
            "the refusal must say it was the bond gate, not merely fail to start",
            journal.any { it.contains("start refused: bond lost") },
        )

        // The rider re-pairs the original radar in system Bluetooth settings.
        setBonded(mac)
        controller.start("TestRadar", mac)
        assertTrue(
            "a radar the adapter reports as bonded must be startable again",
            controller.isActive(),
        )
        assertTrue(
            "the journal must distinguish the adapter lift from a broadcast one",
            journal.any { it.contains("radar re-paired (adapter)") },
        )
        controller.forceReconnect()
    }

    /**
     * Recovering the link must also retract the notification that told the
     * rider to re-pair.
     *
     * Before the gate could actually lift this rarely happened, so the
     * notification outliving it went unnoticed. Now that a re-pair recovers,
     * a stale high-priority "re-pair your radar" would sit in the shade for
     * the rest of the process while the link runs and alerts fire.
     */
    @Test
    fun recoveringTheLinkRetractsTheRePairNotification() = runTest {
        val controller = controller(Link())
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(
            "bond loss should post the re-pair notification",
            shadowOf(nm).allNotifications.isNotEmpty(),
        )

        sendBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        assertTrue(
            "re-pairing must clear the re-pair notification",
            shadowOf(nm).allNotifications.isEmpty(),
        )
    }

    private fun notificationsShown() = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size

    /** The linked radar unpaired, then another one started, as a [guess] or
     *  from its sighting, on [setUp]'s service table. */
    private suspend fun TestScope.aStartAfterABondLoss(setUp: (BluetoothGatt) -> Unit, guess: Boolean = true): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(link, setUp = setUp)
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)
        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        assertEquals("bond loss should post the re-pair notification", 1, notificationsShown())
        setBonded(pinnedMac)
        controller.start("Other", pinnedMac, setOf(pinnedMac), guess = guess)
        startDriver(link)
        assertTrue(pumpUntil { pinnedMac in link.openedMacs })
        assertEquals("only awaited, so the notice stays", 1, notificationsShown())
        bootstrap(link)
        return link to controller
    }

    private suspend fun TestScope.theRePairNoticeStaysUntilTheHandshake(guess: Boolean) {
        val (link, controller) = aStartAfterABondLoss(::setUpRadarServices, guess)
        assertEquals(1, notificationsShown())
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertEquals("a finished handshake must take it down", 0, notificationsShown())
        controller.forceReconnect()
    }

    @Test
    fun theRePairNoticeOutlivesAGuess() = runTest { theRePairNoticeStaysUntilTheHandshake(guess = true) }

    @Test
    fun theRePairNoticeOutlivesASighting() = runTest { theRePairNoticeStaysUntilTheHandshake(guess = false) }

    @Test
    fun theRePairNoticeGoesOnceALegacyRadarStreams() = runTest {
        val (link, controller) = aStartAfterABondLoss(::setUpLegacyOnlyRadar)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertEquals("an acknowledged subscribe is not data", 1, notificationsShown())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02")
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream live") })
        assertEquals(0, notificationsShown())
        controller.forceReconnect()
    }

    /**
     * The Bluetooth app, not the system uid, sends BOND_STATE_CHANGED, and a
     * NOT_EXPORTED receiver never receives it. Robolectric delivers whatever
     * the flag, so every bond test above passes either way; only the flag
     * itself can be pinned.
     */
    @Test
    fun theBondReceiverIsExportedSoTheBluetoothAppCanReachIt() = runTest {
        controller(Link()).registerBondReceiver()
        val bond = shadowOf(app).registeredReceivers.single {
            it.intentFilter.hasAction(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        assertEquals(android.content.Context.RECEIVER_EXPORTED, bond.flags and android.content.Context.RECEIVER_EXPORTED)
        assertEquals(0, bond.flags and android.content.Context.RECEIVER_NOT_EXPORTED)
    }

    private fun setBonded(address: String) {
        val device = (
            app.getSystemService(android.content.Context.BLUETOOTH_SERVICE)
                as android.bluetooth.BluetoothManager
            ).adapter.getRemoteDevice(address)
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
    }

    private fun sendBondState(state: Int) {
        val device = (
            app.getSystemService(android.content.Context.BLUETOOTH_SERVICE)
                as android.bluetooth.BluetoothManager
            ).adapter.getRemoteDevice(mac)
        val intent = android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, state)
        app.sendBroadcast(intent)
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    /** Test double that owns view-creation + tracks attach/detach calls. */
    private class FakeOverlayHost(private val ctx: android.content.Context) : OverlayHost {
        override fun createView(): RadarOverlayView = RadarOverlayView(ctx)
        override fun canDrawOverlays(): Boolean = true
        override fun setRangeOnly(rangeOnly: Boolean) {}
        override fun attach(view: RadarOverlayView): Throwable? = null
        override fun detach(view: RadarOverlayView) {}
        override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = 130 to 0.8f
        override fun onConfigurationChanged() {}
    }
}
