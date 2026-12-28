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
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarControlBridge
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToneGenerator
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Robolectric harness for [RadarLinkController.runRadarConnection] and its inner
 * connect-and-run loop - the rear-radar reconnect -> AMV handshake ->
 * service-discovery -> CCCD-subscribe -> V2-decode loop, the safety-critical
 * alert hot path. The heavier twin of [CameraLightLinkControllerHarnessTest]
 * (adds the V2 decode and the data-flow watchdog). The tests are in its
 * subclasses, by subject; the tail-light ones build on
 * [RadarLinkTailLightHarness].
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
abstract class RadarLinkHarness {

    internal val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    internal val mac = "AA:BB:CC:DD:EE:FF"
    internal val journal = Collections.synchronizedList(mutableListOf<String>())

    /** Each journal line with the virtual time it was written at. */
    internal val journalAt = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
    internal lateinit var beeper: AlertBeeper

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        ShadowToneGenerator.reset()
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
    internal fun prefs(radarLightAutoMode: Boolean = false, paused: Boolean = true) = Prefs(app).apply {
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

    /** A [RadarLinkStateGateway] double recording the link edges in order, and
     *  with [now] the time of each. */
    internal class FakeGateway(private val now: () -> Long = { 0L }) : RadarLinkStateGateway {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val eventsAt: MutableList<Pair<String, Long>> = Collections.synchronizedList(mutableListOf())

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
        private fun record(event: String) {
            events += event
            eventsAt += event to now()
        }
        override fun markLinkOpen(mac: String) {
            record("open")
            openMacs += mac
        }
        override fun markConnected(): Boolean {
            record("connected")
            onConnected()
            return false
        }
        override fun markDisconnected(loss: LinkLoss?) {
            record("disconnected")
            losses += loss
            onDisconnect()
        }

        /** What [snapshot] answers. */
        @Volatile var state = RadarLinkState()

        /** Runs inside every [snapshot] call: the reconnect loop's as a backoff
         *  wait ends, and the tail light's too. */
        @Volatile var onSnapshot: () -> Unit = {}
        override fun snapshot(): RadarLinkState {
            onSnapshot()
            return state
        }
    }

    /** Captured handle on the connection the controller opened. */
    internal class Link {
        @Volatile var cb: BluetoothGattCallback? = null

        @Volatile var gatt: BluetoothGatt? = null

        @Volatile var openCount = 0

        /** The address of each connection opened, in order. */
        val openedMacs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    }

    internal fun TestScope.controller(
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
        acquireConnectWakeLock: (Long) -> Unit = {},
        releaseConnectWakeLock: () -> Unit = {},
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
        acquireConnectWakeLock = acquireConnectWakeLock,
        releaseConnectWakeLock = releaseConnectWakeLock,
    )

    // ── service maps ─────────────────────────────────────────────────────────

    internal val propWrite = BluetoothGattCharacteristic.PROPERTY_WRITE
    internal val propWriteNoResp = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
    internal val propNotify = BluetoothGattCharacteristic.PROPERTY_NOTIFY
    internal val propIndicate = BluetoothGattCharacteristic.PROPERTY_INDICATE
    internal val propRead = BluetoothGattCharacteristic.PROPERTY_READ

    internal fun char(uuid: UUID, props: Int, cccd: Boolean = false): BluetoothGattCharacteristic {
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

    internal fun addService(gatt: BluetoothGatt, svc: UUID, vararg chars: BluetoothGattCharacteristic) {
        val s = BluetoothGattService(svc, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        chars.forEach { s.addCharacteristic(it) }
        shadowOf(gatt).addDiscoverableService(s)
    }

    /** Full rear-radar service map (config/control/battery/radar/DIS), plus the
     *  2f14 state-notify the radar-light auto-mode subscribes, and with
     *  [with2f12] the settings notify only the debug probe subscribes. */
    internal fun setUpRadarServices(gatt: BluetoothGatt) = setUpRadarServices(gatt, with2f12 = false)

    internal fun setUpRadarServices(gatt: BluetoothGatt, with2f12: Boolean) {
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
    internal fun setUpServicesMissingTx(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.HANDSHAKE_RX, propNotify, cccd = true))
        gatt.discoverServices()
    }

    /** A legacy radar: the radar service carries the V1 characteristic and NO
     *  V2 one, and there is no config service, so the handshake aborts at
     *  `tx-char-missing` and the legacy fallback is eligible. */
    internal fun setUpLegacyOnlyRadar(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V1, propNotify, cccd = true))
        gatt.discoverServices()
    }

    /** The same legacy radar, plus the standard battery service. That service
     *  is the only battery reading such a radar can give: it aborts before the
     *  setup sequence reaches its own battery step. */
    internal fun setUpLegacyOnlyRadarWithBattery(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V1, propNotify, cccd = true))
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propNotify or propRead, cccd = true))
        gatt.discoverServices()
    }

    /** A V2-capable radar whose handshake still aborts: the radar service has
     *  BOTH characteristics, so the fallback must refuse it however the
     *  handshake ends. This is the shape that would be pinned into the legacy
     *  stream if the gate ever regressed. */
    internal fun setUpV2RadarWithFailingHandshake(gatt: BluetoothGatt) {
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
    internal fun setUpNoDiscover(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.HANDSHAKE_RX, propNotify, cccd = true))
    }

    // ── driving helpers ────────────────────────────────────────────────────────

    /** Bootstrap the connection: drive STATE_CONNECTED, which re-runs
     *  `discoverServices()`. The service-map setup already auto-fired the SUCCESS
     *  `onServicesDiscovered`, so this only covers the connection-state branch. */
    internal fun bootstrap(link: Link) {
        val cb = requireNotNull(link.cb) { "openGatt was not called - controller never connected" }
        cb.onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
    }

    /** Background loop answering the reads ShadowBluetoothGatt leaves
     *  unanswered, and every CCCD and the MTU besides, routed through the
     *  controller's own callback. A null [batteryByte] leaves the battery read
     *  unanswered. While [answer2f14] is false, once the handshake is complete
     *  it leaves the light-state subscribe unanswered, as the tail-light
     *  harness's `SwallowingLightWrites` leaves its in-call answer, and goes on
     *  answering every other CCCD: those answers must not complete the held
     *  subscribe. */
    internal fun TestScope.startDriver(
        link: Link,
        scope: CoroutineScope = backgroundScope,
        batteryByte: Byte? = 0x64,
        answer2f14: () -> Boolean = { true },
    ) {
        scope.launch {
            while (isActive) {
                val cb = link.cb
                val gatt = link.gatt
                if (cb != null && gatt != null) {
                    val hold2f14 = !answer2f14() && journalHas("radar handshake complete")
                    cb.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
                    completeCccd(cb, gatt, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX)
                    completeCccd(cb, gatt, Uuids.SVC_CONTROL, Uuids.SETTINGS_ACK)
                    if (!hold2f14) completeCccd(cb, gatt, Uuids.SVC_CONTROL, Uuids.SETTINGS_14)
                    completeCccd(cb, gatt, Uuids.SVC_RADAR, Uuids.RADAR_V2)
                    gatt.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY)?.let {
                        if (batteryByte != null) answerRead(cb, gatt, it, byteArrayOf(batteryByte))
                        cb.onDescriptorWrite(gatt, it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
                    }
                    gatt.getService(Uuids.SVC_DIS)?.let { dis ->
                        listOf(Uuids.DIS_MODEL_NUMBER, Uuids.DIS_FIRMWARE_REV, Uuids.DIS_SERIAL_NUMBER).forEach { u ->
                            dis.getCharacteristic(u)?.let { answerRead(cb, gatt, it, byteArrayOf(0x00)) }
                        }
                    }
                }
                delay(10)
            }
        }
    }

    /** A read's answer through the callback the running Android version has:
     *  before Android 13 the value rides on the characteristic. */
    private fun answerRead(cb: BluetoothGattCallback, gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            cb.onCharacteristicRead(gatt, ch, value, BluetoothGatt.GATT_SUCCESS)
        } else {
            @Suppress("DEPRECATION")
            ch.setValue(value)
            @Suppress("DEPRECATION")
            cb.onCharacteristicRead(gatt, ch, BluetoothGatt.GATT_SUCCESS)
        }
    }

    private fun completeCccd(cb: BluetoothGattCallback, gatt: BluetoothGatt, svc: UUID, ch: UUID) {
        gatt.getService(svc)?.getCharacteristic(ch)?.getDescriptor(Uuids.CCCD)
            ?.let { cb.onDescriptorWrite(gatt, it, BluetoothGatt.GATT_SUCCESS) }
    }

    /** Push a notify frame onto the controller's channel via its callback. */
    internal fun notify(link: Link, svc: UUID, ch: UUID, hex: String) {
        val cb = requireNotNull(link.cb)
        val gatt = requireNotNull(link.gatt)
        cb.onCharacteristicChanged(gatt, gatt.getService(svc).getCharacteristic(ch), hex.hexToBytes())
    }

    /** The four RADAR handshake replies on RX (2811), in await order. */
    internal fun feedHandshakeReplies(link: Link) {
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "000600") // AMV open
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "0001000000000000000004000040") // cmd-04
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "0001000000000000000016000000") // cmd-16
        notify(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, "80000102030405060708090a0b0c0d0e0f1011121314") // devId
    }

    // One 9-byte target struct behind a non-status header: tid 1, CLASS_MODERATE,
    // rangeX 0.0 m, rangeY 5.0 m, speedY -8.0 m/s, lateral-velocity sentinel.
    internal val v2TargetFrame = "000001170090011008f080"

    internal suspend fun TestScope.pumpUntil(timeoutMs: Long = 30_000, cond: () -> Boolean): Boolean = withTimeoutOrNull(timeoutMs) {
        while (!cond()) {
            runCurrent()
            delay(10)
        }
        true
    } ?: false

    internal fun journalHas(needle: String) = journal.toList().any { it.contains(needle) }

    /** A streaming V2 link with [ha] behind the publisher. */
    internal suspend fun TestScope.streamingLink(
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

    /** One V2 target, tid 1, [metres] behind and closing at 8 m/s. */
    internal fun v2FrameAt(metres: Int): String {
        val packed = (metres * 10) shl 11
        return "00000117" + "%02x%02x%02x".format(packed and 0xFF, (packed shr 8) and 0xFF, packed shr 16) + "1008f080"
    }

    /** Feeds one frame every 100 ms for 8 s, at 100 m, 101 m and on, and
     *  returns the distances not yet on RadarStateBus 100 ms after their frame. */
    internal suspend fun TestScope.framesLateOnTheBus(feed: (metres: Int) -> Unit): List<Int> {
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

    internal val pinnedMac = "11:22:33:44:55:66"

    /** Stores the pin, then has the link follow it, as the service does. */
    internal suspend fun RadarLinkController.pinAndFollow(pinName: String, pinMac: String, bondedMacs: Set<String>) {
        Prefs(app).radarMac = pinMac
        followPin(pinName, pinMac, bondedMacs)
    }

    /** Polls in real time, for the tests whose loops run on a real pool. */
    internal fun waitReal(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    /** The radar drops the link; the next connection runs to its handshake,
     *  with [beforeHandshake] run once the old link has torn down. */
    internal suspend fun TestScope.reconnect(link: Link, beforeHandshake: () -> Unit = {}) {
        val opened = link.openCount
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount > opened })
        beforeHandshake()
        bootstrap(link)
        feedHandshakeReplies(link)
    }

    internal fun silentLines() = journalAt.toList().filter { " stream silent " in it.first }

    internal fun writtenAt(line: (String) -> Boolean): Long = journalAt.toList().first { line(it.first) }.second

    /** The watchdog's one line is [expected], which the journal's masking
     *  leaves as it is. */
    internal fun assertWatchdogLine(expected: String) {
        assertEquals("journal=$journal", listOf(expected), journal.toList().filter { " stream silent " in it })
        assertEquals(expected, LogRedaction.shareable(expected))
    }

    /** The attempt ended as an ordinary failed one: the backoff, not the quick reconnect. */
    internal suspend fun TestScope.assertBacksOff() {
        assertTrue("journal=$journal", pumpUntil { journal.any { it.startsWith("radar reconnect in ") } })
        val line = journal.toList().single { it.startsWith("radar reconnect in ") }
        assertTrue(line, Regex("""radar reconnect in \d+ms \(backoff=1000ms\)""").matches(line))
    }

    /** One parked target, which the decoder keeps for seconds, not 800 ms. */
    internal val v2ParkedTargetFrame = "0000011700900110080080"

    internal val noBikeSpeedLine = "radar V2 stream ended with no bike speed"

    /** The 5-byte device-status frame, which has no speed byte. */
    internal val sparseStatusFrame = "0400010000"

    /** The 6-byte device-status frame, carrying 5 m/s. */
    internal val fullStatusFrame = "040005000014"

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
