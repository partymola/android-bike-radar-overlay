// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowToneGenerator
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Robolectric harness for [CameraLightLinkController.runCameraLightConnection]
 * and its inner connect-and-run loop - the front camera/light reconnect ->
 * AMV (FRONT_CAMERA) handshake -> mode-state-notify path. The simpler twin of
 * the radar harness (no V2 decode, no data-flow watchdog), built first to
 * establish the fake-GATT driving pattern.
 *
 * Driving model (mirrors [EnablingSequenceHarnessTest]):
 *  - The controller's own [BluetoothGattCallback] is captured through the
 *    injected [openGatt] seam, so the test drives connect/discover/notify by
 *    hand. ShadowBluetoothGatt answers writes, CCCD writes and the MTU request
 *    inside the submit call, through that callback; a background driver
 *    answers the reads it leaves unanswered.
 *  - Handshake reply frames are pushed onto the controller's notify channel
 *    through `onCharacteristicChanged`, in `awaitNotify` order.
 *  - The loop is torn down with [CameraLightLinkController.stop]; the
 *    background driver rides `backgroundScope` and is cancelled at test end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CameraLightLinkControllerHarnessTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val mac = "AA:BB:CC:DD:EE:FF"

    /** The wall clock a test reads unless it sets its own: noon UTC on
     *  midsummer's day, hours from the London fallback's sunrise and sunset, so
     *  no switch falls inside a pumped window. */
    private val midday = 1_782_043_200_000L
    private val journal = Collections.synchronizedList(mutableListOf<String>())

    /** What the controller told the walk-away alarm, in order. */
    private val reports = Collections.synchronizedList(mutableListOf<String>())

    /** Run as the handshake is reported, inside the controller's coroutine. */
    private var onHeard: () -> Unit = {}

    /** Run inside the disconnect callback that reports a switch-off. */
    private var onSwitchedOff: () -> Unit = {}

    /** Every report including each connection's end, which [reports] leaves out. */
    private val edges = Collections.synchronizedList(mutableListOf<String>())

    /** Run inside each connection's end report, from its teardown. */
    private var onDown: () -> Unit = {}

    /** Run when a loop ends by itself. */
    private var onLoopExit: () -> Unit = {}
    private val gateway = object : DashcamLinkGateway {
        override fun markDashcamHeard(mac: String) {
            reports += "heard"
            edges += "heard $mac"
            onHeard()
        }

        override fun markDashcamSwitchedOff(mac: String) {
            reports += "off $mac"
            edges += "off"
            onSwitchedOff()
        }

        override fun markDashcamLinkDown() {
            edges += "down"
            onDown()
        }

        override fun markDashcamLinkGone() {
            reports += "gone"
            edges += "gone"
        }
    }

    private val adapter get() = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)

    private lateinit var beeper: AlertBeeper

    @Before fun setUp() {
        // The dusk or dawn switch comes through the main thread; runTest then
        // shares this dispatcher's virtual time.
        Dispatchers.setMain(StandardTestDispatcher())
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        BatteryStateBus.clearForTest()
        ShadowToneGenerator.reset()
        RecordingDashcamNotifications.posts.clear()
        // Inline, and every play reported as sounding, so a test can hold a cue
        // until it idles the main looper past the cue's end.
        beeper = AlertBeeper(
            audioManager = app.getSystemService(AudioManager::class.java),
            executor = { it.run() },
            playTrackOverride = { true },
            onCue = {},
        )
        shadowOf(adapter).setState(android.bluetooth.BluetoothAdapter.STATE_ON)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        beeper.release()
        BatteryStateBus.clearForTest()
    }

    // ── construction ───────────────────────────────────────────────────────────

    /** Paused by default, which skips the notify loop's Home Assistant battery
     *  send, so a test sees only the BatteryStateBus update. */
    private fun prefs(paused: Boolean = true) = Prefs(app).apply {
        autoLightModeEnabled = true
        // The camera under test has to BE the rider's. The loop reads
        // activeDashcamMac on every attempt, so a fixture that leaves the
        // ownership switch unanswered describes a camera the app must not link
        // to at all, and every test below would be asserting against a loop
        // that exited immediately.
        dashcamOwnership = DashcamOwnership.YES
        dashcamMac = this@CameraLightLinkControllerHarnessTest.mac
        pausedUntilEpochMs = if (paused) Long.MAX_VALUE else 0L
    }

    private fun haPublisher(scope: kotlinx.coroutines.CoroutineScope, ha: RecordingHaClient) = HaPublisher(
        scope = scope,
        creds = HaCredentials(app),
        rideStats = { RideStatsAccumulator() },
        currentRadarMac = { null },
        macToSlug = { ConcurrentHashMap() },
        loadKnownDevices = { emptyList() },
        slug = { it.lowercase() },
        newClient = { _, _ -> ha },
    )

    /** Captured handle on the connection the controller opened. */
    private class Link {
        @Volatile var cb: BluetoothGattCallback? = null

        @Volatile var gatt: BluetoothGatt? = null
        var openCount = 0

        /** The virtual time of each open, in order. */
        val openedAt = mutableListOf<Long>()
    }

    /** Each journal line with the virtual time it was written at. */
    private val journalAt = Collections.synchronizedList(mutableListOf<Pair<String, Long>>())

    private fun TestScope.controller(
        link: Link,
        returnNull: Boolean = false,
        setUp: (BluetoothGatt) -> Unit = ::setUpFrontCameraServices,
        prefs: Prefs = prefs(),
        scope: kotlinx.coroutines.CoroutineScope = backgroundScope,
        ha: RecordingHaClient = RecordingHaClient(),
        // Unconfigured unless a test is about the front-light mode send.
        frontModeHa: HaClient = HaClient("", ""),
        clock: () -> Long = { 0L },
        wallClock: () -> Long = { midday },
        cueSounding: Flow<Boolean> = beeper.cueSounding,
        radarOffSinceMs: Long? = null,
        // The real opener, for a test of a connect that throws.
        openGatt: ((android.content.Context, android.bluetooth.BluetoothDevice, Boolean, BluetoothGattCallback, (Throwable) -> Unit) -> BluetoothGatt?)? = null,
    ): CameraLightLinkController = CameraLightLinkController(
        context = app,
        scope = scope,
        prefs = prefs,
        ha = { frontModeHa },
        haPublisher = haPublisher(backgroundScope, ha),
        notifications = ServiceNotifications(app) { Prefs(app) },
        macToSlug = ConcurrentHashMap(),
        slug = { it.lowercase() },
        radarOffSinceMs = { radarOffSinceMs },
        journal = {
            journal += it
            journalAt += it to testScheduler.currentTime
        },
        dashcamLink = gateway,
        cueSounding = cueSounding,
        onLoopExit = { onLoopExit() },
        clock = clock,
        wallClock = wallClock,
        openGatt = openGatt ?: { ctx, dev, _, cb, _ ->
            link.openCount++
            link.openedAt += testScheduler.currentTime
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

    /** Full front-camera service map: config (TX=2820, RX=2810), control with the
     *  mode-set ACK + the 2f14 state-notify, and battery. */
    private fun setUpFrontCameraServices(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.CHAR_2820, propWriteNoResp or propWrite),
            char(Uuids.CHAR_2810, propNotify, cccd = true),
        )
        addService(
            gatt,
            Uuids.SVC_CONTROL,
            char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true),
            char(Uuids.SETTINGS_14, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        gatt.discoverServices()
    }

    /** Config service WITHOUT the 2820 handshake-TX char: the AMV handshake aborts
     *  at its TX-present check, exercising the quick-reconnect branch. */
    private fun setUpServicesMissingTx(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.CHAR_2810, propNotify, cccd = true))
        addService(gatt, Uuids.SVC_CONTROL, char(Uuids.SETTINGS_ACK, propIndicate or propWrite, cccd = true))
        gatt.discoverServices()
    }

    /** No `discoverServices()` call, so Robolectric never auto-fires the SUCCESS
     *  `onServicesDiscovered`; the test then injects a FAILURE status by hand. */
    private fun setUpNoDiscover(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_CONFIG, char(Uuids.CHAR_2810, propNotify, cccd = true))
    }

    // ── driving helpers ────────────────────────────────────────────────────────

    /** Bootstrap the connection: drive STATE_CONNECTED, which re-runs
     *  `discoverServices()`. The service-map setup already auto-fired the SUCCESS
     *  `onServicesDiscovered`, so this only covers the connection-state branch. */
    private fun bootstrap(link: Link) {
        val cb = requireNotNull(link.cb) { "openGatt was not called - controller never connected" }
        val gatt = requireNotNull(link.gatt)
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
    }

    /** Whether the driver answers the camera's battery read. A test turns it
     *  off after the handshake, which needs the answer, to leave a read
     *  unanswered. */
    @Volatile private var batteryReadsAnswered = true

    /** The byte the driver answers a battery read with. */
    @Volatile private var batteryReadByte = 0x64

    /** Background loop answering the reads ShadowBluetoothGatt leaves
     *  unanswered, and every CCCD and the MTU besides, routed through the
     *  controller's own callback. Completers no-op unless their op is pending,
     *  and a CCCD answer is matched on the characteristic it belongs to, so
     *  blanket-calling is safe. */
    private fun TestScope.startDriver(link: Link) {
        backgroundScope.launch {
            while (isActive) {
                val cb = link.cb
                val gatt = link.gatt
                if (cb != null && gatt != null) {
                    cb.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
                    complete(cb, gatt, Uuids.SVC_CONFIG, Uuids.CHAR_2810)
                    complete(cb, gatt, Uuids.SVC_CONTROL, Uuids.SETTINGS_ACK)
                    complete(cb, gatt, Uuids.SVC_CONTROL, Uuids.SETTINGS_14)
                    gatt.getService(Uuids.SVC_BATTERY)?.getCharacteristic(Uuids.CHAR_BATTERY)?.let {
                        if (batteryReadsAnswered) answerRead(cb, gatt, it, byteArrayOf(batteryReadByte.toByte()))
                        cb.onDescriptorWrite(gatt, it.getDescriptor(Uuids.CCCD), BluetoothGatt.GATT_SUCCESS)
                    }
                }
                delay(10)
            }
        }
    }

    private fun answerRead(cb: BluetoothGattCallback, gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (olderCallbacks) {
            @Suppress("DEPRECATION")
            ch.setValue(value)
            @Suppress("DEPRECATION")
            cb.onCharacteristicRead(gatt, ch, BluetoothGatt.GATT_SUCCESS)
        } else {
            cb.onCharacteristicRead(gatt, ch, value, BluetoothGatt.GATT_SUCCESS)
        }
    }

    private fun complete(cb: BluetoothGattCallback, gatt: BluetoothGatt, svc: UUID, ch: UUID) {
        gatt.getService(svc)?.getCharacteristic(ch)?.getDescriptor(Uuids.CCCD)
            ?.let { cb.onDescriptorWrite(gatt, it, BluetoothGatt.GATT_SUCCESS) }
    }

    /** Android 12 and 12L deliver a value on the characteristic, through the
     *  callback without one. */
    private val olderCallbacks = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU

    /** Push a notify frame onto the controller's channel via its callback. */
    private fun notify(link: Link, svc: UUID, ch: UUID, hex: String) {
        val cb = requireNotNull(link.cb)
        val gatt = requireNotNull(link.gatt)
        val char = gatt.getService(svc).getCharacteristic(ch)
        if (olderCallbacks) {
            @Suppress("DEPRECATION")
            char.setValue(hex.hexToBytes())
            @Suppress("DEPRECATION")
            cb.onCharacteristicChanged(gatt, char)
        } else {
            cb.onCharacteristicChanged(gatt, char, hex.hexToBytes())
        }
    }

    /** The report a camera sends because it is subscribed to: its own mode,
     *  here MEDIUM, in which a real one came back on after the app had set
     *  NIGHT_FLASH. */
    private fun ownReport(link: Link) = notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010111")

    /** The five FRONT_CAMERA handshake replies on RX (2810), in await order. */
    private fun feedHandshakeReplies(link: Link) {
        notify(link, Uuids.SVC_CONFIG, Uuids.CHAR_2810, "000600") // AMV open
        notify(link, Uuids.SVC_CONFIG, Uuids.CHAR_2810, "0001000000000000000004000040") // cmd-04
        notify(link, Uuids.SVC_CONFIG, Uuids.CHAR_2810, "0000000000000000414d561800") // 0x18 toggle 1
        notify(link, Uuids.SVC_CONFIG, Uuids.CHAR_2810, "0000000000000000414d561882") // 0x18 toggle 2
        notify(link, Uuids.SVC_CONFIG, Uuids.CHAR_2810, "0000000000000000414d561800") // 0x18 toggle 3
    }

    private suspend fun TestScope.pumpUntil(timeoutMs: Long = 20_000, cond: () -> Boolean): Boolean = withTimeoutOrNull(timeoutMs) {
        while (!cond()) {
            runCurrent()
            delay(10)
        }
        true
    } ?: false

    private fun journalHas(needle: String) = journal.toList().any { it.contains(needle) }

    // ── happy path: connect -> handshake -> mode-state notify loop ──────────────

    @Test fun connectsHandshakesAndProcessesNotifyLoop() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue("openGatt must be called and the callback captured", pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)

        assertTrue("handshake must complete; journal=$journal", pumpUntil { journalHas("camera handshake complete") })
        assertTrue("link should report a live GATT once handshook", controller.isGattActive())

        // Mode-state frames first, then battery: a battery entry landing proves the
        // loop consumed the earlier 2f14 frames (the parse-null skip and the
        // override-detection branch) and kept running.
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0102") // 2-byte: parseModeStateNotify -> null -> continue
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500") // mode OFF: a press, so the override branch
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50") // 0x50 = 80%

        assertTrue(
            "battery notify must reach BatteryStateBus after the 2f14 frames",
            pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 },
        )
        assertEquals("the press must be read", 1, pressesLogged().size)

        controller.stop()
    }

    /** A camera link through its handshake, with [ha] behind the publisher. */
    private suspend fun TestScope.handshookLink(
        ha: RecordingHaClient,
        prefs: Prefs,
        frontModeHa: HaClient = HaClient("", ""),
    ): Pair<Link, CameraLightLinkController> {
        val link = Link()
        val controller = controller(link, prefs = prefs, ha = ha, frontModeHa = frontModeHa)
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("camera handshake complete") })
        return link to controller
    }

    private suspend fun TestScope.assertBatteryStatesSent(ha: RecordingHaClient, expected: List<String>) {
        val sent = pumpUntil { ha.batteryStates("cam") == expected }
        assertTrue("sends=${ha.sends}", sent)
    }

    @Test fun theHandshakesBatteryReadIsSentWithNoNotify() = runTest {
        // The camera notifies its level only when it changes, which can be
        // many minutes after it is switched on.
        batteryReadByte = 0x5e
        val ha = RecordingHaClient()
        val (_, controller) = handshookLink(ha, prefs(paused = false))
        assertEquals(94, BatteryStateBus.entries.value["cam"]?.pct)
        assertBatteryStatesSent(ha, listOf("94"))
        controller.stop()
    }

    @Test fun aHandshakeThatAbortsAfterItsBatteryReadStillReportsTheBattery() = runTest {
        batteryReadByte = 0x5e
        val ha = RecordingHaClient()
        val link = Link()
        val controller = controller(link, prefs = prefs(paused = false), ha = ha)
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("camera handshake failed at amv-open (quick reconnect)") })
        assertEquals(94, BatteryStateBus.entries.value["cam"]?.pct)
        assertBatteryStatesSent(ha, listOf("94"))
        controller.stop()
    }

    @Test fun aHandshakeBatteryByteThatIsNotAPercentageGoesNowhere() = runTest {
        batteryReadByte = 0xff
        val ha = RecordingHaClient()
        val (_, controller) = handshookLink(ha, prefs(paused = false))
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(null, BatteryStateBus.entries.value["cam"])
        assertEquals(emptyList<String>(), ha.batteryStates("cam"))
        controller.stop()
    }

    /** A link through its handshake to a camera set up by [setUp] reports no
     *  battery, though the camera's light entity goes out. */
    private suspend fun TestScope.assertNoBatteryReported(setUp: (BluetoothGatt) -> Unit) {
        val ha = RecordingHaClient()
        val (_, controller) = lightLink(setUp, ha = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeDiscoveries("cam") == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(null, BatteryStateBus.entries.value["cam"])
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList().filter { "battery" in it.first })
        controller.stop()
    }

    @Test fun aCameraWithNoBatteryServiceReportsNoBattery() = runTest {
        assertNoBatteryReported(::setUpCameraRefusingLightWritesWithNoBattery)
    }

    @Test fun aCameraWhoseBatteryServiceHasNoLevelReportsNoBattery() = runTest {
        assertNoBatteryReported { g ->
            addService(g, Uuids.SVC_BATTERY)
            setUpCameraRefusingLightWritesWithNoBattery(g)
        }
    }

    @Test fun aBatteryNotifyIsSentToHomeAssistant() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = handshookLink(ha, prefs(paused = false))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertBatteryStatesSent(ha, listOf("100", "60"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertBatteryStatesSent(ha, listOf("100", "60", "59"))
        controller.stop()
    }

    @Test fun aPausedRiderSendsNoBatteryToHomeAssistant() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = handshookLink(ha, prefs(paused = true))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 59 })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        controller.stop()
    }

    @Test fun aBatteryByteThatIsNotAPercentageGoesNowhere() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = handshookLink(ha, prefs(paused = false))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertBatteryStatesSent(ha, listOf("100", "60"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "ff")
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(60, BatteryStateBus.entries.value["cam"]?.pct)
        assertEquals(listOf("100", "60"), ha.batteryStates("cam"))
        controller.stop()
    }

    @Test fun aRefusedBatteryByteStillMarksTheCameraSeen() = runTest {
        val (link, controller) = handshookLink(RecordingHaClient(), prefs(paused = false))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 60 })
        BatteryStateBus.update(BatteryEntry("cam", "Cam", 60, readAtMs = 1L, lastSeenElapsedMs = 1L))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "ff")
        assertTrue(
            "entry=${BatteryStateBus.entries.value["cam"]}",
            pumpUntil(timeoutMs = 1_000) { (BatteryStateBus.entries.value["cam"]?.readAtMs ?: 0L) > 1L },
        )
        val entry = requireNotNull(BatteryStateBus.entries.value["cam"])
        assertTrue("the probe's monotonic stamp moves too; entry=$entry", entry.lastSeenElapsedMs > 1L)
        assertEquals(60, entry.pct)
        controller.stop()
    }

    @Test fun theEndsOfTheRangeArePercentagesAndOnePastIsNot() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = handshookLink(ha, prefs(paused = false))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "00")
        assertBatteryStatesSent(ha, listOf("100", "0"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "64")
        assertBatteryStatesSent(ha, listOf("100", "0", "100"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "65")
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(100, BatteryStateBus.entries.value["cam"]?.pct)
        assertEquals(listOf("100", "0", "100"), ha.batteryStates("cam"))
        controller.stop()
    }

    @Test fun aHungBatterySendDoesNotHoldTheNextBatteryReading() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == "bikeradar/cam/battery") release.await()
            true
        }
        // The send that hangs is the handshake reading's, so the handshake
        // completing shows that it is not held either.
        val (link, controller) = handshookLink(ha, prefs(paused = false))
        assertBatteryStatesSent(ha, listOf("100"))
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
        assertTrue(
            "the next reading must reach the bus while the send hangs",
            pumpUntil(timeoutMs = 100) { BatteryStateBus.entries.value["cam"]?.pct == 60 },
        )
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3b")
        assertTrue(
            "the loop must read on past that reading while the send hangs",
            pumpUntil(timeoutMs = 100) { BatteryStateBus.entries.value["cam"]?.pct == 59 },
        )
        release.complete(Unit)
        controller.stop()
    }

    // ── the front-light mode send ──────────────────────────────────────────────

    /** Both auto-mode phases set the same mode, so the first send's value does
     *  not depend on the time of day. */
    private fun frontModePrefs() = prefs(paused = false).apply {
        cameraLightDayMode = CameraLightMode.LOW
        cameraLightNightMode = CameraLightMode.LOW
    }

    /** Holds every send to [topic] until [release] completes, deaf to
     *  cancellation when [ignoringCancel]. */
    private fun hang(ha: RecordingHaClient, topic: String, release: CompletableDeferred<Unit>, ignoringCancel: Boolean = false) {
        ha.answer = { t, _ ->
            if (t == topic) {
                if (ignoringCancel) withContext(NonCancellable) { release.await() } else release.await()
            }
            true
        }
    }

    private fun inFlight(ha: RecordingHaClient, topic: String) = ha.sends.toList().any { it.first == topic }

    @Test fun aHungFrontModeSendDoesNotHoldTheCameraLoop() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hang(ha, "bikeradar/cam/front_mode", release)
        val (link, controller) = handshookLink(ha, frontModePrefs(), frontModeHa = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { inFlight(ha, "bikeradar/cam/front_mode") })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010000")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(
            "the loop must read on past the light-state frames while the send hangs",
            pumpUntil(timeoutMs = 100) { BatteryStateBus.entries.value["cam"]?.pct == 80 },
        )
        assertBatteryStatesSent(ha, listOf("100", "80"))
        release.complete(Unit)
        controller.stop()
    }

    @Test fun aHungFrontModeDiscoveryDoesNotHoldTheCameraLoop() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hang(ha, ha.frontModeDiscoveryTopic("cam"), release)
        val (link, controller) = handshookLink(ha, frontModePrefs(), frontModeHa = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { inFlight(ha, ha.frontModeDiscoveryTopic("cam")) })
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(
            "the loop must run while the discovery hangs",
            pumpUntil(timeoutMs = 100) { BatteryStateBus.entries.value["cam"]?.pct == 80 },
        )
        // Discovery goes first, so the mode waits behind it rather than racing it.
        assertEquals(emptyList<String>(), ha.frontModeStates("cam"))
        release.complete(Unit)
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW") })
        controller.stop()
    }

    @Test fun theNewestFrontModeGoesNextWhenSeveralWaitBehindAHungSend() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hang(ha, "bikeradar/cam/front_mode", release)
        val (link, controller) = handshookLink(ha, frontModePrefs(), frontModeHa = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { inFlight(ha, "bikeradar/cam/front_mode") })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010000")
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010100")
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        pumpUntil(timeoutMs = 300) { false }
        release.complete(Unit)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf("LOW", "OFF"), ha.frontModeStates("cam"))
        controller.stop()
    }

    @Test fun aLinkEndsWhileAFrontModeSendHangsDeafToCancellation() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hang(ha, "bikeradar/cam/front_mode", release, ignoringCancel = true)
        val (_, controller) = handshookLink(ha, frontModePrefs(), frontModeHa = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { inFlight(ha, "bikeradar/cam/front_mode") })
        controller.stop()
        assertTrue("the loop must end with the send still hung; reports=$reports", pumpUntil(timeoutMs = 1_000) { reports.lastOrNull() == "gone" })
        release.complete(Unit)
    }

    @Test fun theFrontModeReachesHomeAssistant() = runTest {
        val ha = RecordingHaClient()
        val (link, controller) = handshookLink(ha, frontModePrefs(), frontModeHa = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW") })
        ownReport(link)
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW", "MEDIUM") })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW", "MEDIUM", "OFF") })
        // Discovery once per device, not per connection. The OFF read as a
        // press, so the next connection sets no mode of its own.
        disconnect(link, 147)
        handshake(link, 2)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010200")
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW", "MEDIUM", "OFF", "LOW") })
        assertEquals(1, ha.frontModeDiscoveries("cam"))
        controller.stop()
    }

    /** The full front-camera table, with a mode-set characteristic that refuses writes. */
    private fun setUpCameraRefusingLightWrites(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.CHAR_2820, propWriteNoResp or propWrite),
            char(Uuids.CHAR_2810, propNotify, cccd = true),
        )
        addService(
            gatt,
            Uuids.SVC_CONTROL,
            char(Uuids.SETTINGS_ACK, propIndicate, cccd = true),
            char(Uuids.SETTINGS_14, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        gatt.discoverServices()
    }

    /** The full front-camera table but for the battery service, with a mode-set
     *  characteristic that refuses writes. */
    private fun setUpCameraRefusingLightWritesWithNoBattery(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.CHAR_2820, propWriteNoResp or propWrite),
            char(Uuids.CHAR_2810, propNotify, cccd = true),
        )
        addService(
            gatt,
            Uuids.SVC_CONTROL,
            char(Uuids.SETTINGS_ACK, propIndicate, cccd = true),
            char(Uuids.SETTINGS_14, propNotify, cccd = true),
        )
        gatt.discoverServices()
    }

    @Test fun aCameraWhoseLightIsNeverSetStillGetsItsEntity() = runTest {
        val ha = RecordingHaClient()
        val link = Link()
        val controller = controller(link, prefs = frontModePrefs(), ha = ha, frontModeHa = ha, setUp = ::setUpCameraRefusingLightWrites)
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("camera handshake complete") })
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeDiscoveries("cam") == 1 })
        pumpUntil(timeoutMs = 5_000) { false }
        assertEquals(emptyList<String>(), ha.frontModeStates("cam"))
        controller.stop()
    }

    // ── reconnect loop continues after a normal disconnect ──────────────────────

    @Test fun reconnectsAfterDisconnect() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("camera handshake complete") })

        // Disconnect ends the notify loop; the outer loop grows backoff, waits, and
        // opens a second connection (openGatt called again).
        val cb = requireNotNull(link.cb)
        val gatt = requireNotNull(link.gatt)
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)

        assertTrue("the reconnect loop must open a second connection", pumpUntil { link.openCount >= 2 })
        controller.stop()
    }

    /** How long the loop waited after connection [n] (from 1) ended at [endedAt]. */
    private fun waitAfter(link: Link, n: Int, endedAt: Long) = link.openedAt[n] - endedAt

    @Test fun aGoodConnectionStartsTheWaitOver() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        for (n in 1..3) {
            handshake(link, n)
            val endedAt = testScheduler.currentTime
            disconnect(link, 147)
            assertTrue(pumpUntil { link.openCount == n + 1 })
            val wait = waitAfter(link, n, endedAt)
            assertTrue("reopened $wait ms after connection $n", wait in 800L..1_250L)
        }
        controller.stop()
    }

    @Test fun anAttemptThatFailsAfterAGoodConnectionStillBacksOff() = runTest {
        val link = Link()
        val controller = controller(link, setUp = { g -> if (link.openCount == 1) setUpFrontCameraServices(g) else setUpNoDiscover(g) })
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount == 2 })
        val endedAt = testScheduler.currentTime
        disconnect(link, 133)
        assertTrue(pumpUntil { link.openCount == 3 })
        val wait = waitAfter(link, 2, endedAt)
        assertTrue("reopened $wait ms after the failed attempt", wait in 1_500L..2_500L)
        controller.stop()
    }

    /** The fifth wait of a loop that reaches nothing, the first that can pass
     *  8 s, with the radar off [offMs]. */
    private suspend fun TestScope.fifthWaitMs(p: Prefs, offMs: Long): Long {
        val link = Link()
        val controller = controller(link, prefs = p, returnNull = true, clock = { offMs }, radarOffSinceMs = 0L)
        controller.start("Cam", mac)
        assertTrue(pumpUntil(timeoutMs = 60_000) { link.openCount == 6 })
        controller.stop()
        return link.openedAt[5] - link.openedAt[4]
    }

    @Test fun theRetriesSlowOnceTheRadarHasBeenOffTheParkedTime() = runTest {
        val p = prefs()
        assertTrue("at 5 min", fifthWaitMs(p, 300_000L) in 6_400L..9_700L)
        assertTrue("past 5 min", fifthWaitMs(p, 300_001L) in 12_800L..19_300L)
        p.radarLongOfflineThresholdMinutes = 45
        assertTrue("at 45 min", fifthWaitMs(p, 2_700_000L) in 6_400L..9_700L)
        assertTrue("past 45 min", fifthWaitMs(p, 2_700_001L) in 12_800L..19_300L)
    }

    // ── a sighting during the reconnect wait ────────────────────────────────────

    /** Four failed attempts in a row with the radar off past the parked time,
     *  so 100 ms into a wait of about 8 s, with one of about 16 s to follow. */
    private suspend fun TestScope.inALongWait(link: Link, p: Prefs = prefs()): CameraLightLinkController {
        val controller = controller(link, prefs = p, returnNull = true, clock = { testScheduler.currentTime }, radarOffSinceMs = -300_001L)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.openCount == 4 })
        delay(100)
        assertEquals(4, link.openCount)
        return controller
    }

    @Test fun aSightingEndsTheWaitAtOnceAndLeavesTheBackoffAsItWas() = runTest {
        val link = Link()
        val controller = inALongWait(link)
        val sightedAt = testScheduler.currentTime
        controller.start("Cam", "aa:bb:cc:dd:ee:ff", heard = true) // the same address, in another case
        runCurrent()
        assertEquals("a connection must open at once", 5, link.openCount)
        assertEquals(sightedAt, link.openedAt.last())

        assertTrue(pumpUntil { link.openCount == 6 })
        val wait = waitAfter(link, 5, sightedAt)
        assertTrue("the next wait was $wait ms", wait in 12_800L..19_300L)
        controller.stop()
    }

    @Test fun aSecondSightingEndsItsWaitEightSecondsAfterTheFirst() = runTest {
        val link = Link()
        val controller = inALongWait(link)
        val firstAt = testScheduler.currentTime
        controller.start("Cam", mac, heard = true)
        delay(1_000)
        assertEquals(5, link.openCount)
        controller.start("Cam", mac, heard = true)
        delay(1_000)
        assertEquals("cut short twice in 8 s", 5, link.openCount)
        assertTrue(pumpUntil { link.openCount == 6 })
        assertEquals(8_000L, link.openedAt.last() - firstAt)
        controller.stop()
    }

    @Test fun aCameraSightedAfterEveryFailureIsNotRetriedInATightLoop() = runTest {
        val link = Link()
        val controller = inALongWait(link)
        val from = testScheduler.currentTime
        while (testScheduler.currentTime < from + 79_000L) {
            controller.start("Cam", mac, heard = true)
            delay(10)
        }
        // Every wait is longer than 8 s, so each is cut short 8 s after the last.
        assertEquals("connections in 79 s", 10, link.openCount - 4)
        controller.stop()
    }

    @Test fun aSightingOfAnotherCameraLeavesTheWaitAlone() = runTest {
        val link = Link()
        val controller = inALongWait(link)
        controller.start("Other", otherMac, heard = true)
        delay(1_000)
        assertEquals(4, link.openCount)
        controller.stop()
    }

    @Test fun aStartThatIsNoSightingLeavesTheWaitAlone() = runTest {
        // The cache replay, which has heard nothing.
        val link = Link()
        val controller = inALongWait(link)
        controller.start("Cam", mac)
        delay(1_000)
        assertEquals(4, link.openCount)
        controller.stop()
    }

    @Test fun aSightingOfACameraNoLongerWantedConnectsToNothing() = runTest {
        val link = Link()
        val p = prefs()
        val controller = inALongWait(link, p)
        p.dashcamOwnership = DashcamOwnership.NO
        controller.start("Cam", mac, heard = true)
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals(4, link.openCount)
        assertFalse(controller.isActive())
    }

    @Test fun aSightingWhileTheConnectionIsAwaitedEndsTheWaitAfterItFails() = runTest {
        // The scan reports the camera once, so one heard too early to matter
        // must not be lost.
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        controller.start("Cam", mac, heard = true)
        disconnect(link, 133)
        runCurrent()
        assertEquals("a connection must open at once", 2, link.openCount)
        controller.stop()
    }

    @Test fun aSightingDuringTheSessionEndsTheWaitAfterIt() = runTest {
        // Switched off and on again before Android calls the old link dead.
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        controller.start("Cam", mac, heard = true)
        pumpUntil(timeoutMs = 1_000) { false }
        disconnect(link, 147)
        runCurrent()
        assertEquals("a connection must open at once", 2, link.openCount)
        controller.stop()
    }

    @Test fun aSightingFromBeforeTheHandshakeDoesNotShortenTheWaitAfterTheSession() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        controller.start("Cam", mac, heard = true)
        handshake(link, 1)
        val endedAt = testScheduler.currentTime
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount == 2 })
        val wait = waitAfter(link, 1, endedAt)
        assertTrue("the wait was $wait ms", wait in 800L..1_250L)
        controller.stop()
    }

    @Test fun aSightingInTheLastLoopDoesNotShortenTheNextOnesWait() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        controller.start("Cam", mac, heard = true)
        controller.stop()
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.openCount == 2 })
        val endedAt = testScheduler.currentTime
        disconnect(link, 133)
        assertTrue(pumpUntil { link.openCount == 3 })
        val wait = waitAfter(link, 2, endedAt)
        assertTrue("the wait was $wait ms", wait in 800L..1_250L)
        controller.stop()
    }

    @Test fun aSightingCutsNoWaitOfARestartedLoopWithinEightSecondsOfTheLast() = runTest {
        val link = Link()
        val controller = inALongWait(link)
        controller.start("Cam", mac, heard = true)
        runCurrent()
        assertEquals(5, link.openCount)
        controller.stop()
        controller.start("Cam", mac)
        runCurrent()
        assertEquals(6, link.openCount)
        val endedAt = testScheduler.currentTime
        controller.start("Cam", mac, heard = true)
        assertTrue(pumpUntil { link.openCount == 7 })
        val wait = waitAfter(link, 6, endedAt)
        assertTrue("the wait was $wait ms", wait in 800L..1_250L)
        controller.stop()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aThrowAfterEveryHandshakeKeepsBackingOff() = runTest {
        // The handshake does not make such a connection a good one: starting
        // over would retry the throw every second for as long as it lasts.
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
        ThrowingGatt.on = setOf(Uuids.SETTINGS_ACK)
        try {
            val (link, controller) = lightLink(::setUpFrontCameraServices)
            assertTrue(pumpUntil { link.openCount == 2 })
            handshake(link, 2)
            val heardAt = testScheduler.currentTime
            assertTrue(pumpUntil { link.openCount == 3 })
            val wait = waitAfter(link, 2, heardAt)
            assertTrue("reopened $wait ms after the second handshake", wait in 1_500L..2_500L)
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    // ── services-discovery failure short-circuits the attempt ───────────────────

    @Test fun serviceDiscoveryFailureEndsAttempt() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        // No connection-state drive (which would re-run discoverServices and
        // auto-succeed); inject a FAILURE discovery directly.
        requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_FAILURE)

        assertTrue(
            "a failed discovery must be journalled and end the attempt",
            pumpUntil { journalHas("camera services discovery failed") },
        )
        controller.stop()
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val p = prefs()
            val controller = controller(link, setUp = ::setUpNoDiscover, prefs = p)
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.cb != null })
            val first = requireNotNull(link.gatt)
            bootstrap(link)
            runCurrent()
            testScheduler.advanceTimeBy(59_999)
            runCurrent()
            assertFalse("journal=$journal", journalHas("camera services discovery"))
            testScheduler.advanceTimeBy(1)
            runCurrent()
            assertEquals("journal=$journal", listOf("camera services discovery not answered in 60000ms"), journal.toList().filter { it.startsWith("camera services discovery") })
            assertTrue("probe=${p.cameraLinkProbe}", pumpUntil { p.cameraLinkProbe?.endsWith(" out=discovery-unanswered") == true })
            assertTrue("the GATT must be closed", shadowOf(first).isClosed)
            assertTrue("the next attempt must open", pumpUntil { link.openCount == 2 })
            controller.stop()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun twoUnansweredDiscoveriesInARowJournalOneLineAndAnAnsweredOneStartsANewEpisode() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val line = "camera services discovery not answered in 60000ms"
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("Cam", mac)
            for (n in 1..2) {
                assertTrue(pumpUntil { link.openCount == n })
                bootstrap(link)
                assertTrue("journal=$journal", pumpUntil(timeoutMs = 70_000) { link.openCount == n + 1 })
            }
            assertEquals("journal=$journal", 1, journal.count { it == line })
            // Answered by hand: the empty table then fails the handshake.
            bootstrap(link)
            requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS)
            assertTrue("journal=$journal", pumpUntil { link.openCount == 4 })
            bootstrap(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 70_000) { journal.count { it == line } == 2 })
            controller.stop()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aRestartedLinkJournalsItsFirstUnansweredDiscoveryAgain() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val line = "camera services discovery not answered in 60000ms"
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.openCount == 1 })
            bootstrap(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 70_000) { journal.count { it == line } == 1 })
            controller.stop()
            val opened = link.openCount
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.openCount == opened + 1 })
            bootstrap(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 70_000) { journal.count { it == line } == 2 })
            controller.stop()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    // ── handshake abort takes the quick-reconnect branch ────────────────────────

    @Test fun handshakeAbortTakesQuickReconnect() = runTest {
        val link = Link()
        val p = prefs()
        p.cameraLinkProbe = null
        val controller = controller(link, setUp = ::setUpServicesMissingTx, prefs = p)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)

        assertTrue(
            "a missing handshake TX char must abort into the quick-reconnect branch, naming the step",
            pumpUntil { journalHas("camera handshake failed at tx-char-missing (quick reconnect)") },
        )
        // The slot the diagnostic bundle prints. Without this the probe call
        // can be deleted and nothing here fails, which is what shipped: the
        // journal line above proves the branch ran, not that it was recorded.
        assertTrue(pumpUntil { p.cameraLinkProbe != null })
        val probe = requireNotNull(p.cameraLinkProbe)
        assertTrue("expected the stopping point, got: $probe", probe.endsWith(" out=tx-char-missing"))
        controller.stop()
    }

    @Test
    @Config(shadows = [ScriptedDisconnect::class])
    fun anAbortedHandshakeWhoseDisconnectThrowsStillReconnects() = runTest {
        ScriptedDisconnect.onDisconnect = { throw SecurityException("needs BLUETOOTH_CONNECT") }
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpServicesMissingTx)
            startDriver(link)
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.cb != null })
            val first = requireNotNull(link.gatt)
            bootstrap(link)
            assertTrue("journal=$journal", pumpUntil { journalHas("camera handshake failed at tx-char-missing (quick reconnect)") })
            assertTrue("the loop must open the next link", pumpUntil { link.openCount >= 2 })
            assertTrue("the GATT must be closed", shadowOf(first).isClosed)
            controller.stop()
        } finally {
            ScriptedDisconnect.onDisconnect = {}
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aHandshakeWhoseGattCallThrowsBacksOff() = runTest {
        // A call that threw can throw again on the next connection, so a
        // quick reconnect could retry every 1.5 s for as long as it does.
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
        ThrowingGatt.on = setOf(Uuids.CHAR_2820)
        try {
            val link = Link()
            val controller = controller(link)
            startDriver(link)
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            val line = "camera handshake failed at amv-open after a GATT call threw (backoff)"
            assertTrue("journal=$journal", pumpUntil { journalHas(line) })
            assertTrue(pumpUntil { link.openCount == 2 })
            val wait = link.openedAt[1] - journalAt.toList().first { it.first == line }.second
            assertTrue("reopened $wait ms after the abort", wait in 800L..1_200L)
            assertEquals(line, LogRedaction.shareable(line))
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aGattCallThatThrowsOnEveryConnectionIsJournalledOncePerEpisode() = runTest {
        // Every connection but the third throws at the handshake's first write;
        // the third fails its handshake without a throw.
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
        ThrowingGatt.on = setOf(Uuids.CHAR_2820)
        try {
            val threw = "camera GATT write threw SecurityException; op failed"
            val backoff = "camera handshake failed at amv-open after a GATT call threw (backoff)"
            fun lines() = journal.toList().let { j -> j.count { it == threw } to j.count { it == backoff } }
            val link = Link()
            val controller = controller(link, setUp = { g -> if (link.openCount == 3) setUpServicesMissingTx(g) else setUpFrontCameraServices(g) })
            startDriver(link)
            controller.start("Cam", mac)
            assertTrue("journal=$journal", pumpUntil { link.openCount == 3 })
            assertEquals("two throwing connections in a row; journal=$journal", 1 to 1, lines())
            assertTrue("a connection with no throw starts a new episode; journal=$journal", pumpUntil { lines() == 2 to 2 })
            controller.stop()
            assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
            controller.start("Cam", mac)
            assertTrue("a restarted loop starts a new episode; journal=$journal", pumpUntil { lines() == 3 to 3 })
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ScriptedClose::class])
    fun aCloseThatThrowsIsJournalledByItsClass() = runTest {
        // The client registration may then outlive the link.
        var throws = 1
        ScriptedClose.onClose = { if (throws-- > 0) throw SecurityException("needs BLUETOOTH_CONNECT") }
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpServicesMissingTx)
            startDriver(link)
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertTrue("journal=$journal", pumpUntil { link.openCount >= 2 })
            val line = "camera GATT close threw SecurityException"
            assertEquals("journal=$journal", listOf(line), journal.toList().filter { "close threw" in it })
            assertEquals(line, LogRedaction.shareable(line))
            controller.stop()
        } finally {
            ScriptedClose.onClose = {}
        }
    }

    @Test
    @Config(shadows = [ConnectRefused::class])
    fun aConnectThatThrowsIsJournalledByItsClass() = runTest {
        val link = Link()
        val p = prefs()
        p.cameraLinkProbe = null
        val controller = controller(link, prefs = p, openGatt = ::connectGattLe)
        controller.start("Cam", mac)
        val line = "camera connectGatt threw SecurityException"
        assertTrue("journal=$journal", pumpUntil { journalHas(line) })
        assertTrue(pumpUntil { p.cameraLinkProbe?.endsWith(" out=no-gatt") == true })
        assertEquals("journal=$journal", listOf(line), journal.toList().filter { "connectGatt" in it }.distinct())
        controller.stop()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aLightWriteThatThrowsEndsTheLinkAndTheNextOneBacksOff() = runTest {
        // As on Android, the client stays busy after the throw, so every later
        // op on that connection would fail; the next connection's client is
        // fresh. Only the first connection throws.
        ThrowingGatt.on = setOf(Uuids.SETTINGS_ACK)
        try {
            ShadowLog.clear()
            var connections = 0
            val (link, controller) = lightLink({ g ->
                connections++
                ThrowingGatt.calls = if (connections == 1) setOf(ThrowingGatt.Call.WRITE) else emptySet()
                setUpFrontCameraServices(g)
            })
            val first = requireNotNull(link.gatt)
            val line = "camera GATT write threw SecurityException; op failed"
            assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
            assertTrue("the first client must be closed", shadowOf(first).isClosed)
            val wait = link.openedAt[1] - journalAt.toList().first { it.first == line }.second
            assertTrue("reopened $wait ms after the throw", wait in 800L..1_200L)
            handshake(link, 2)
            assertTrue("the next connection sets the light", pumpUntil { setsLogged(applied = true) == 1 })
            assertEquals("journal=$journal", listOf(line), journal.toList().filter { " threw " in it })
            assertEquals(line, LogRedaction.shareable(line))
            assertEquals("both handshakes heard, loop still running; reports=$reports", listOf("heard", "heard"), reports.toList())
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aThrowAfterOneTheHandshakeToleratedStillEndsTheLink() = runTest {
        // The first connection's MTU request throws, which its handshake
        // survives, then its light write throws. Only the first throw on a
        // connection is journalled.
        try {
            ShadowLog.clear()
            var connections = 0
            onHeard = {
                if (connections == 1) {
                    ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
                    ThrowingGatt.on = setOf(Uuids.SETTINGS_ACK)
                }
            }
            val (link, controller) = lightLink({ g ->
                connections++
                ThrowingGatt.calls = if (connections == 1) setOf(ThrowingGatt.Call.MTU) else emptySet()
                ThrowingGatt.on = emptySet()
                setUpFrontCameraServices(g)
            })
            val first = requireNotNull(link.gatt)
            assertTrue("journal=$journal", journalHas("camera GATT MTU threw SecurityException; op failed"))
            val heardAt = journalAt.toList().first { it.first == "camera handshake complete" }.second
            assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
            assertTrue("the first client must be closed", shadowOf(first).isClosed)
            val wait = link.openedAt[1] - heardAt
            assertTrue("reopened $wait ms after the handshake", wait in 800L..1_300L)
            handshake(link, 2)
            assertTrue("the next connection sets the light", pumpUntil { setsLogged(applied = true) == 1 })
            assertEquals("journal=$journal", listOf("camera GATT MTU threw SecurityException; op failed"), journal.toList().filter { " threw " in it })
            assertEquals("both handshakes heard, loop still running; reports=$reports", listOf("heard", "heard"), reports.toList())
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aSwitchOffStatusAfterAThrowEndedTheLinkIsNoSwitchOff() = runTest {
        // The camera's 257 arrives after the light write's throw has ended the
        // link and before the connection's teardown runs.
        ThrowingGatt.on = setOf(Uuids.SETTINGS_ACK)
        try {
            var connections = 0
            var edgesAt257: List<String>? = null
            val (link, controller) = lightLink({ g ->
                connections++
                if (connections == 1) {
                    ThrowingGatt.calls = setOf(ThrowingGatt.Call.WRITE)
                    ThrowingGatt.exception = {
                        ThrowingGatt.exception = { SecurityException("needs BLUETOOTH_CONNECT") }
                        val cb = shadowOf(g).gattCallback
                        backgroundScope.launch {
                            edgesAt257 = edges.toList()
                            cb.onConnectionStateChange(g, 257, BluetoothProfile.STATE_DISCONNECTED)
                        }
                        SecurityException("needs BLUETOOTH_CONNECT")
                    }
                } else {
                    ThrowingGatt.calls = emptySet()
                }
                setUpFrontCameraServices(g)
            })
            assertTrue("journal=$journal", pumpUntil { journal.contains("camera conn state status=257 newState=0") })
            assertEquals("the 257 must land before the teardown", listOf("heard $mac"), edgesAt257)
            assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
            handshake(link, 2)
            assertEquals("no switch-off; reports=$reports", listOf("heard", "heard"), reports.toList())
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aThrowTheHandshakeToleratesLeavesTheLinkUp() = runTest {
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.MTU)
        try {
            ShadowLog.clear()
            val (link, controller) = lightLink(::setUpFrontCameraServices)
            assertTrue("journal=$journal", journalHas("camera GATT MTU threw SecurityException; op failed"))
            assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(1, link.openCount)
            assertTrue(controller.isGattActive())
            // The tolerated throw does not mark the link app-ended, so the
            // camera ending it is a switch-off.
            disconnect(link, 257)
            assertTrue("reports=$reports", pumpUntil { reports.size >= 2 })
            assertEquals(listOf("heard", "off $mac"), reports.toList())
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    @Test fun aDisconnectBeforeTheOpenerReturnsStillClosesTheGatt() = runTest {
        val link = Link()
        val opened = mutableListOf<BluetoothGatt>()
        val setUp: (BluetoothGatt) -> Unit = { g ->
            opened += g
            if (opened.size == 1) requireNotNull(link.cb).onConnectionStateChange(g, 133, BluetoothProfile.STATE_DISCONNECTED)
        }
        val controller = controller(link, setUp = setUp)
        controller.start("Cam", mac)
        assertTrue("journal=$journal", pumpUntil { link.openCount >= 2 })
        assertTrue("the first GATT must be closed", shadowOf(opened.first()).isClosed)
        controller.stop()
    }

    // ── connectGatt returning null is journalled and ends the attempt ───────────

    @Test fun nullGattIsHandled() = runTest {
        val link = Link()
        val p = prefs()
        // A previous attempt's answer, so this pins the actual defect: the
        // slot must not go on reporting a stopping point that a later attempt
        // never reached.
        p.cameraLinkProbe = LinkProbe.render(1_000L, LinkProbe.format(emptyList(), "handshake-ok"))
        val controller = controller(link, returnNull = true, prefs = p)

        controller.start("Cam", mac)
        assertTrue(
            "a null GATT must be journalled",
            pumpUntil { journalHas("camera connectGatt returned null") },
        )
        assertTrue(pumpUntil { p.cameraLinkProbe?.endsWith(" out=no-gatt") == true })
        val probe = requireNotNull(p.cameraLinkProbe)
        assertFalse("the previous answer must not survive, got: $probe", probe.contains("handshake-ok"))
        controller.stop()
    }

    // ── the rider's ownership switch ───────────────────────────────────────────

    @Test fun aCameraTheRiderSwitchedOffIsNeverConnectedTo() = runTest {
        // The pick survives the switch, so the mac alone no longer says the app
        // may use it. Without the loop's own check this connects and goes on
        // writing light modes to a camera the rider said they do not have.
        val link = Link()
        val p = prefs().apply { dashcamOwnership = DashcamOwnership.NO }
        val controller = controller(link, prefs = p)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(
            "the loop must say why it stopped; journal=$journal",
            pumpUntil { journalHas("camera link exit: no longer the selected camera") },
        )
        assertEquals("and must never have opened a connection", 0, link.openCount)
        controller.stop()
    }

    @Test fun aLiveLinkDropsWhenItIsNoLongerTheSelectedCamera() = runTest {
        // Mid-session, so the captured mac is what matters: a non-null check
        // would keep this link alive against the camera it was started for.
        val link = Link()
        val p = prefs()
        val controller = controller(link, prefs = p)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("camera handshake complete") })

        p.dashcamMac = "bb:bb:bb:11:22:33"
        val cb = requireNotNull(link.cb)
        val gatt = requireNotNull(link.gatt)
        cb.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)

        assertTrue(
            "the reconnect loop must not come back for the old camera",
            pumpUntil { journalHas("camera link exit: no longer the selected camera") },
        )
        assertEquals("and must not have reconnected to it", 1, link.openCount)
        controller.stop()
    }

    private val otherMac = "AA:BB:CC:DD:EE:01"

    /** A loop waiting for a camera that is off, after [change] and the drop
     *  the service asks for on it: its client is closed and the loop is over. */
    private suspend fun TestScope.aWaitingLinkAfter(change: (Prefs) -> Unit): Pair<Link, CameraLightLinkController> {
        val link = Link()
        val p = prefs()
        val controller = controller(link, setUp = ::setUpNoDiscover, prefs = p)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        change(p)
        controller.dropUnlessWanted()
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        assertTrue("the client must be closed", shadowOf(requireNotNull(link.gatt)).isClosed)
        assertFalse(controller.isActive())
        assertEquals(1, link.openCount)
        return link to controller
    }

    @Test fun aWaitingLinkIsDroppedWhenTheRiderSwitchesItsCameraOff() = runTest {
        aWaitingLinkAfter { it.dashcamOwnership = DashcamOwnership.NO }
    }

    @Test fun aWaitingLinkIsDroppedWhenTheAutoSwitchGoesOff() = runTest {
        aWaitingLinkAfter { it.autoLightModeEnabled = false }
        assertEquals(listOf("camera link exit: auto-switch off"), journal.toList().filter { "exit" in it })
    }

    @Test fun aLinkStartedWithTheAutoSwitchOffSaysWhyItStopped() = runTest {
        val link = Link()
        val controller = controller(link, prefs = prefs().apply { autoLightModeEnabled = false })
        controller.start("Cam", mac)
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        assertEquals(listOf("camera link exit: auto-switch off"), journal.toList().filter { "exit" in it })
        assertEquals(0, link.openCount)
    }

    @Test fun aWaitingLinkToTheOldCameraDoesNotHoldUpTheNewOne() = runTest {
        val (link, controller) = aWaitingLinkAfter { it.dashcamMac = otherMac }
        assertTrue("journal=$journal", journalHas("camera link exit: no longer the selected camera"))
        controller.start("Other", otherMac)
        assertTrue(pumpUntil { link.openCount == 2 })
        assertEquals(otherMac, link.gatt?.device?.address)
        controller.stop()
    }

    @Test fun theCameraPickedDuringASessionCanStartAsTheOldLoopEnds() = runTest {
        val p = prefs()
        val link = Link()
        val controller = controller(link, prefs = p)
        startDriver(link)
        onLoopExit = { controller.start("Other", otherMac) }
        controller.start("Cam", mac)
        handshake(link, 1)
        p.dashcamMac = otherMac
        controller.start("Other", otherMac) // too early: the old session runs on
        disconnect(link, 147)
        assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
        assertEquals(otherMac, link.gatt?.device?.address)
        controller.stop()
    }

    @Test fun aLoopTheAppStopsAsksForNoOther() = runTest {
        var asked = 0
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        onLoopExit = { asked++ }
        controller.start("Cam", mac)
        handshake(link, 1)
        controller.stop()
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        runCurrent()
        assertEquals(0, asked)
    }

    @Test fun aLinkBetweenAttemptsIsDroppedAtOnce() = runTest {
        // The connection before it was good, which must not keep it now.
        val p = prefs()
        val link = Link()
        val controller = controller(link, prefs = p)
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 147)
        runCurrent()
        p.dashcamOwnership = DashcamOwnership.NO
        controller.dropUnlessWanted()
        assertFalse(controller.isActive())
        assertEquals(1, link.openCount)
    }

    @Test fun aWaitingLinkToTheCameraInUseIsKept() = runTest {
        val link = Link()
        val p = prefs().apply { dashcamMac = "aa:bb:cc:dd:ee:ff" } // the same address, in another case
        val controller = controller(link, setUp = ::setUpNoDiscover, prefs = p)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        controller.dropUnlessWanted()
        pumpUntil(timeoutMs = 3_000) { false }
        assertTrue(controller.isActive())
        assertFalse(shadowOf(requireNotNull(link.gatt)).isClosed)
        controller.stop()
    }

    // ── the camera paired again ────────────────────────────────────────────────

    @Test fun aCameraPairedAgainWhileItsLinkWaitsIsConnectedAfresh() = runTest {
        val link = Link()
        val controller = controller(link, setUp = { g -> if (link.openCount == 1) setUpNoDiscover(g) else setUpFrontCameraServices(g) })
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        val stale = requireNotNull(link.gatt)
        controller.restartIfNotConnected("aa:bb:cc:dd:ee:ff") // the same address, in another case
        assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
        assertTrue("the stale client must be closed", shadowOf(stale).isClosed)
        assertEquals("the old loop ends first", listOf("down", "gone"), edges.toList())
        handshake(link, 1)
        assertTrue(controller.isGattActive())
        controller.stop()
    }

    @Test fun aCameraPairedAgainBetweenAttemptsIsConnectedAtOnce() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 147)
        runCurrent()
        val pairedAt = testScheduler.currentTime
        controller.restartIfNotConnected(mac)
        assertTrue(pumpUntil { link.openCount == 2 })
        assertTrue("opened at ${link.openedAt[1]}, paired at $pairedAt", link.openedAt[1] - pairedAt < 100L)
        controller.stop()
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aPairingLeavesACameraThatIsStillConnectingAlone() = runTest {
        // Connected, and its handshake not yet begun.
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("Cam", mac)
            assertTrue(pumpUntil { link.gatt != null })
            bootstrap(link)
            controller.restartIfNotConnected(mac)
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(1, link.openCount)
            assertFalse(shadowOf(requireNotNull(link.gatt)).isClosed)
            controller.stop()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test fun aPairingLeavesAConnectedCamerasSessionAlone() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        controller.restartIfNotConnected(mac)
        pumpUntil(timeoutMs = 3_000) { false }
        assertTrue(controller.isGattActive())
        assertEquals(1, link.openCount)
        controller.stop()
    }

    @Test fun aPairingRestartsNoLoopButItsOwnCamerasWhileItIsWanted() = runTest {
        val link = Link()
        val p = prefs()
        val controller = controller(link, setUp = ::setUpNoDiscover, prefs = p)
        controller.restartIfNotConnected(mac)
        pumpUntil(timeoutMs = 300) { false }
        assertFalse("none running, none started", controller.isActive())
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        controller.restartIfNotConnected(otherMac)
        p.dashcamOwnership = DashcamOwnership.NO
        controller.restartIfNotConnected(mac)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(1, link.openCount)
        assertEquals(1, journal.count { it == "camera link start Cam" })
        controller.stop()
    }

    @Test fun aConnectedCameraUnpairedHasItsSessionEnded() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        controller.dropIfUnpaired("aa:bb:cc:dd:ee:ff") // the same address, in another case
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        assertFalse(controller.isActive())
        assertTrue("the client must be closed", shadowOf(requireNotNull(link.gatt)).isClosed)
        assertEquals(1, link.openCount)
        assertEquals(listOf("camera link exit: no longer paired"), journal.toList().filter { "exit" in it })
    }

    @Test fun aCameraUnpairedBetweenAttemptsIsNotConnectedAgain() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 147)
        runCurrent()
        controller.dropIfUnpaired(mac)
        pumpUntil(timeoutMs = 5_000) { false }
        assertEquals(1, link.openCount)
        assertFalse(controller.isActive())
        assertEquals(listOf("camera link exit: no longer paired"), journal.toList().filter { "exit" in it })
    }

    @Test fun anUnpairingAfterTheLoopEndedJournalsNoExit() = runTest {
        val (_, controller) = lightLink(slowLightCamera { 0 })
        controller.stop()
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        controller.dropIfUnpaired(mac)
        assertEquals(emptyList<String>(), journal.toList().filter { "exit" in it })
    }

    @Test fun aConnectedCameraKeepsItsSessionWhenItIsSwitchedOff() = runTest {
        val p = frontModePrefs()
        val (link, controller) = lightLink(slowLightCamera { 0 }, prefs = p)
        p.dashcamOwnership = DashcamOwnership.NO
        controller.dropUnlessWanted()
        pumpUntil(timeoutMs = 3_000) { false }
        assertTrue(controller.isGattActive())
        assertEquals(1, link.openCount)
        controller.stop()
    }

    @Test fun aCameraSwitchedOffDuringItsHandshakeGetsNoLight() = runTest {
        val link = Link()
        val p = frontModePrefs()
        val controller = controller(link, prefs = p, setUp = slowLightCamera { 0 })
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.gatt != null })
        bootstrap(link)
        p.dashcamOwnership = DashcamOwnership.NO
        feedHandshakeReplies(link)
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        assertEquals("ops=$gattOps", emptyList<String>(), lightWrites())
        assertEquals("never heard; reports=$reports", listOf("gone"), reports.toList())
        assertEquals(1, link.openCount)
    }

    @Test fun aPressOnOneCameraDoesNotHoldTheNextOnesLight() = runTest {
        val p = frontModePrefs()
        val (link, controller) = lightLink(slowLightCamera { 0 }, prefs = p)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        pumpUntil(timeoutMs = 300) { false }
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500") // the press
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        theRiderMovesToTheOtherCamera(p, link, controller)
        assertTrue("the new camera's light must be set; ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        controller.stop()
    }

    /** Picks [otherMac] while the first camera is connected, drops that one,
     *  and connects the other as connection 2. */
    private suspend fun TestScope.theRiderMovesToTheOtherCamera(p: Prefs, link: Link, controller: CameraLightLinkController) {
        p.dashcamMac = otherMac
        disconnect(link, 147)
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        controller.start("Other", otherMac)
        handshake(link, 2)
    }

    @Test fun theNextCamerasFirstModeIsNotReadAgainstTheLastOnes() = runTest {
        // The first camera lands LOW. The second reports its own mode and then
        // OFF while its set is unanswered. Nothing has landed on it yet, so OFF
        // is not a press and connection 3 sets its light.
        val p = frontModePrefs()
        val (link, controller) = lightLink(slowLightCamera { if (it == 2) 1 else 0 }, prefs = p)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        pumpUntil(timeoutMs = 300) { false }
        theRiderMovesToTheOtherCamera(p, link, controller)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == 3 })
        disconnect(link, 147)
        handshake(link, 3)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 4 })
        controller.stop()
    }

    @Test fun aCameraBackAfterTheParkedTimeIsNotReadAgainstItsLastSession() = runTest {
        // Connection 1 lands LOW. Off for 301 s, the camera reports its own mode
        // and then OFF while connection 2's set is unanswered. Nothing has
        // landed since it was off, so OFF is not a press and connection 3, 1 s
        // later, sets its light.
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val camera = slowLightCamera { if (it == 2) 1 else 0 }
        var connections = 0
        val (link, controller) = lightLink(
            { g ->
                connections++
                if (connections == 2) clockMs.addAndGet(301_000L)
                if (connections == 3) clockMs.addAndGet(1_000L)
                camera(g)
            },
            clock = { clockMs.get() },
        )
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        pumpUntil(timeoutMs = 300) { false }
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == 3 })
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 4 })
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun theNextCamerasFailureAlertsInFull() = runTest {
        val p = frontModePrefs()
        val (link, controller) = aRefusedSet(prefs = p)
        assertTrue(pumpUntil { nackTones() == 1 })
        theRiderMovesToTheOtherCamera(p, link, controller)
        assertTrue("posts=${posts()}", pumpUntil { nackTones() == 2 })
        controller.stop()
    }

    @Test fun aPressHoldsAcrossARestartOfTheSameCamerasLink() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        pumpUntil(timeoutMs = 300) { false }
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500") // the press
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        controller.stop()
        controller.start("Cam", mac)
        handshake(link, 2)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("ops=$gattOps", 1, lightWrites().size)
        controller.stop()
    }

    /** The light's button pressed on the connected camera, and read. */
    private suspend fun TestScope.press(link: Link, batteryHex: String = "50") {
        pumpUntil(timeoutMs = 300) { false } // the set's own answer first
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        // The loop has read it once the battery reading behind it has.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, batteryHex)
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == batteryHex.toInt(16) })
    }

    /** Pressed, then off from 1 s. The attempt at 60 s fails its handshake and
     *  the one at [backAtMs] completes. The rider picks [parkedMinutes], if
     *  given, while the camera is off. The light writes made by 3 s later. */
    private suspend fun TestScope.lightWritesAfterAPressAndAFailedHandshake(backAtMs: Long, parkedMinutes: Int? = null): Int {
        val p = frontModePrefs()
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val camera = slowLightCamera { 0 }
        var connections = 0
        val (link, controller) = lightLink(
            { g ->
                connections++
                if (connections == 2) clockMs.set(60_000L)
                if (connections == 3) clockMs.set(backAtMs)
                if (connections == 2) setUpServicesMissingTx(g) else camera(g)
            },
            prefs = p,
            clock = { clockMs.get() },
        )
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        clockMs.set(1_000L)
        disconnect(link, 147)
        if (parkedMinutes != null) p.radarLongOfflineThresholdMinutes = parkedMinutes
        assertTrue("journal=$journal", pumpUntil { link.openCount == 3 })
        assertTrue("journal=$journal", journalHas("camera handshake failed at tx-char-missing (quick reconnect)"))
        handshake(link, 2)
        pumpUntil(timeoutMs = 3_000) { false }
        controller.stop()
        return lightWrites().size
    }

    @Test fun aFailedHandshakeDoesNotRestartThePressesTimeLimit() = runTest {
        // Off for the full 5 min, so the light is set again.
        assertEquals("ops=$gattOps", 2, lightWritesAfterAPressAndAFailedHandshake(backAtMs = 301_000L))
    }

    @Test fun aPressHoldsAcrossAFailedHandshakeInsideItsTimeLimit() = runTest {
        assertEquals("ops=$gattOps", 1, lightWritesAfterAPressAndAFailedHandshake(backAtMs = 300_999L))
    }

    @Test fun aPressIsForgottenAtTheParkedTimePickedWhileTheCameraIsOff() = runTest {
        assertEquals("ops=$gattOps", 2, lightWritesAfterAPressAndAFailedHandshake(backAtMs = 2_701_000L, parkedMinutes = 45))
    }

    @Test fun aPressHoldsJustInsideTheParkedTimePickedWhileTheCameraIsOff() = runTest {
        assertEquals("ops=$gattOps", 1, lightWritesAfterAPressAndAFailedHandshake(backAtMs = 2_700_999L, parkedMinutes = 45))
    }

    @Test fun aPressAfterAnEarlierLongDropHoldsAcrossAShortOne() = runTest {
        // Off 400 s, back and set, pressed, then off 1 s: only the last drop
        // counts against the press.
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val camera = slowLightCamera { 0 }
        var connections = 0
        val (link, controller) = lightLink(
            { g ->
                connections++
                if (connections == 2) clockMs.addAndGet(400_000L)
                if (connections == 3) clockMs.addAndGet(1_000L)
                camera(g)
            },
            clock = { clockMs.get() },
        )
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        press(link)
        reconnect(link)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("ops=$gattOps", 2, lightWrites().size)
        controller.stop()
    }

    @Test fun aPressBeforeSunsetHoldsTheSunsetSwitchOff() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = lightLink(slowLightCamera { 0 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
            press(link)
            assertTrue("pressed before sunset", testScheduler.currentTime < 8_000)
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals(listOf("light 070001"), lightWrites())
            assertTrue(controller.isGattActive())
            controller.stop()
        }
    }

    @Test fun handshakeCompletionRecordsTheCameraProbe() = runTest {
        // The camera's own slot, separate from the radar's: a bundle from a
        // rider with one working device and one broken one has to name which.
        val link = Link()
        val p = prefs()
        p.cameraLinkProbe = null
        val controller = controller(link, prefs = p)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("camera handshake complete") })

        assertTrue(pumpUntil { p.cameraLinkProbe != null })
        val probe = requireNotNull(p.cameraLinkProbe)
        assertTrue("a completed handshake records its table too, got: $probe", probe.endsWith(" out=handshake-ok"))
        assertTrue("the discovered table must be there, got: $probe", probe.contains("2800["))
        controller.stop()
    }

    // ── what the walk-away alarm is told ───────────────────────────────────────

    private fun handshakesCompleted() = journal.toList().count { it == "camera handshake complete" }

    /** Drive the current connection through a completed handshake, the [n]th. */
    private suspend fun TestScope.handshake(link: Link, n: Int) {
        assertTrue(pumpUntil { link.openCount >= n && link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("handshake $n must complete; journal=$journal", pumpUntil { handshakesCompleted() >= n })
    }

    private fun disconnect(link: Link, status: Int) {
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), status, BluetoothProfile.STATE_DISCONNECTED)
    }

    @Test fun aCameraEndingAnEstablishedLinkIsReportedSwitchedOff() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 257)
        assertTrue(pumpUntil { link.openCount >= 2 })
        handshake(link, 2)
        disconnect(link, 19)
        assertTrue("reports=$reports", pumpUntil { reports.size >= 4 })
        assertEquals(listOf("heard", "off $mac", "heard", "off $mac"), reports.toList())
        controller.stop()
    }

    @Test fun aLinkStillInSetupThatEndsIsNotASwitchOff() = runTest {
        // The camera can end a link it is still setting up and be back in
        // seconds, still on.
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        disconnect(link, 257)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals(emptyList<String>(), reports.toList())
        controller.stop()
    }

    @Test fun aTimeoutOnAnEstablishedLinkIsNotASwitchOff() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals(listOf("heard"), reports.toList())
        controller.stop()
    }

    @Test fun onlyTheCamerasOwnEndingCountsAsASwitchOff() {
        for (status in listOf(0, 8, 22, 34, 133, 147)) {
            assertFalse("status $status", CameraLightLinkController.isSwitchOff(status, adapterOn = true, handshakeDone = true, endedByApp = false))
        }
        assertTrue(CameraLightLinkController.isSwitchOff(19, adapterOn = true, handshakeDone = true, endedByApp = false))
        assertTrue(CameraLightLinkController.isSwitchOff(257, adapterOn = true, handshakeDone = true, endedByApp = false))
        assertFalse(CameraLightLinkController.isSwitchOff(257, adapterOn = false, handshakeDone = true, endedByApp = false))
        assertFalse(CameraLightLinkController.isSwitchOff(257, adapterOn = true, handshakeDone = false, endedByApp = false))
        assertFalse(CameraLightLinkController.isSwitchOff(257, adapterOn = true, handshakeDone = true, endedByApp = true))
    }

    @Test fun aReopenThatFailsItsHandshakeReportsNothing() = runTest {
        // A camera powering down can open one more link, which then fails.
        val link = Link()
        val controller = controller(
            link,
            setUp = { g -> if (link.openCount >= 2) setUpServicesMissingTx(g) else setUpFrontCameraServices(g) },
        )
        startDriver(link)

        controller.start("Cam", mac)
        handshake(link, 1)
        disconnect(link, 257)
        assertTrue(pumpUntil { link.openCount >= 2 })
        bootstrap(link)
        assertTrue(pumpUntil { journalHas("camera handshake failed at tx-char-missing (quick reconnect)") })
        assertEquals(listOf("heard", "off $mac"), reports.toList())
        controller.stop()
    }

    @Test fun aLinkEndedAsBluetoothTurnsOffIsNotASwitchOff() = runTest {
        // Assumed from AOSP's order: the adapter leaves STATE_ON before the stack ends its links.
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        handshake(link, 1)
        shadowOf(adapter).setState(android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF)
        disconnect(link, 257)
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals(listOf("heard"), reports.toList())
        controller.stop()
    }

    @Test fun aSwitchOffJustAfterTheHandshakeIsReported() = runTest {
        // The camera ends the link at the controller's first suspension after
        // the handshake, the mode-state subscribe, before anything after it
        // has run.
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        onHeard = { backgroundScope.launch { disconnect(link, 257) } }

        controller.start("Cam", mac)
        handshake(link, 1)
        assertTrue("reports=$reports", pumpUntil { reports.size >= 2 })
        assertEquals(listOf("heard", "off $mac"), reports.toList())
        controller.stop()
    }

    @Test fun aLinkEndedByItsScopeIsNoSwitchOff() = runTest {
        // The connection's own teardown marks the link the app's, whatever
        // ended it, so a callback after it is not the camera.
        val link = Link()
        val linkScope = kotlinx.coroutines.CoroutineScope(backgroundScope.coroutineContext + kotlinx.coroutines.Job(backgroundScope.coroutineContext[kotlinx.coroutines.Job]))
        val controller = controller(link, scope = linkScope)
        startDriver(link)

        controller.start("Cam", mac)
        handshake(link, 1)
        linkScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        disconnect(link, 257)
        runCurrent()
        assertEquals(listOf("heard", "gone"), reports.toList())
    }

    @Test fun everyEndOfAConnectionIsReportedAfterTheHandshakeNamedTheCamera() = runTest {
        // What keeps the camera heard while its link is up, and only then.
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 2 })
        handshake(link, 1)
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 3 })
        handshake(link, 2)
        disconnect(link, 257)
        assertTrue("edges=$edges", pumpUntil { link.openCount >= 4 })
        controller.stop()
        assertTrue(pumpUntil { edges.lastOrNull() == "gone" })
        assertEquals(
            listOf("down", "heard $mac", "down", "heard $mac", "off", "down", "down", "gone"),
            edges.toList(),
        )
    }

    @Test fun aLateDisconnectFromTheOldConnectionLeavesTheNewLinkActive() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        val oldCb = requireNotNull(link.cb)
        val oldGatt = requireNotNull(link.gatt)
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 2 })
        handshake(link, 2)
        assertTrue(controller.isGattActive())
        // Android delivers no callback once a client is closed; this stands in
        // for one already under way on the binder thread when the close came.
        oldCb.onConnectionStateChange(oldGatt, 147, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertTrue("the old connection's end must not mark the new link down", controller.isGattActive())
        controller.stop()
        assertTrue(pumpUntil { !controller.isGattActive() })
    }

    @Test fun anOldLoopsTeardownEndsBeforeANewLoopStarts() = runTest {
        // A stop and a start inside the old loop's teardown. A new link that
        // opened and finished its handshake there would be heard before the
        // old loop reported its end, and the walk-away alarm would then count
        // a live camera's link as ended.
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        onDown = {
            onDown = {}
            controller.start("Cam", mac)
            testScheduler.runCurrent()
            // Only a new loop that did not wait for this teardown has opened
            // its link by now; its handshake then completes inside it.
            if (link.openCount == 2) {
                bootstrap(link)
                feedHandshakeReplies(link)
                testScheduler.advanceTimeBy(5_000)
                testScheduler.runCurrent()
            }
        }
        controller.stop()
        assertTrue(pumpUntil { link.openCount == 2 && edges.contains("gone") })
        if (handshakesCompleted() < 2) handshake(link, 2)
        assertEquals(listOf("heard $mac", "down", "gone", "heard $mac"), edges.toList())
        runCurrent()
        assertTrue(controller.isGattActive())
        controller.stop()
    }

    @Test fun theLoopEndingReportsTheLinkGoneAndALinkTheAppEndedIsNoSwitchOff() = runTest {
        val link = Link()
        val controller = controller(link)
        startDriver(link)

        controller.start("Cam", mac)
        handshake(link, 1)
        controller.stop()
        // The stack's own callback, landing before the cancel has reached
        // the connection's teardown.
        disconnect(link, 257)
        assertTrue("reports=$reports", pumpUntil { reports.lastOrNull() == "gone" })
        assertEquals(listOf("heard", "gone"), reports.toList())
    }

    // ── the light set runs beside the notify loop ──────────────────────────────

    /** Forwards every callback the controller handles, except that the first
     *  [swallow] answers to a mode-set write are dropped, so each of those
     *  writes runs to the queue's op timeout. [ops] lists the mode-set writes
     *  in the order they went out. */
    private open class SwallowingLightWrites(
        private val inner: BluetoothGattCallback,
        private var swallow: Int,
        private val ops: MutableList<String>,
    ) : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = inner.onConnectionStateChange(g, status, newState)
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = inner.onServicesDiscovered(g, status)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = inner.onDescriptorWrite(g, d, status)

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = inner.onCharacteristicRead(g, ch, status)
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = inner.onCharacteristicRead(g, ch, value, status)
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (ch.uuid == Uuids.SETTINGS_ACK) {
                @Suppress("DEPRECATION")
                ops += "light " + ch.value.joinToString("") { "%02x".format(it) }
                if (swallow > 0) {
                    swallow--
                    return
                }
            }
            inner.onCharacteristicWrite(g, ch, status)
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = inner.onMtuChanged(g, mtu, status)

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) = inner.onCharacteristicChanged(g, ch)
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) = inner.onCharacteristicChanged(g, ch, value)
    }

    /** Every connection's mode-set writes, in order. */
    private val gattOps: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun lightWrites() = gattOps.toList().filter { it.startsWith("light ") }

    private var lightConnections = 0

    /** The full front-camera table on every connection, each of which leaves
     *  its first [swallowedWrites] (given the connection's number, from 1)
     *  mode-set writes unanswered, except a connection [refusesOn] says
     *  refuses its writes outright. */
    private fun slowLightCamera(
        refusesOn: (connection: Int) -> Boolean = { false },
        swallowedWrites: (connection: Int) -> Int,
    ): (BluetoothGatt) -> Unit = { g ->
        lightConnections++
        if (refusesOn(lightConnections)) {
            setUpCameraRefusingLightWrites(g)
        } else {
            shadowOf(g).setGattCallback(SwallowingLightWrites(shadowOf(g).gattCallback, swallowedWrites(lightConnections), gattOps))
            setUpFrontCameraServices(g)
        }
    }

    /** A camera link through its handshake, whose mode-set writes are
     *  [setUp]'s. */
    private suspend fun TestScope.lightLink(
        setUp: (BluetoothGatt) -> Unit,
        prefs: Prefs = frontModePrefs(),
        ha: RecordingHaClient = RecordingHaClient(),
        clock: () -> Long = { 0L },
        wallClock: () -> Long = { midday },
        cueSounding: Flow<Boolean> = beeper.cueSounding,
    ): Pair<Link, CameraLightLinkController> {
        val link = Link()
        val controller = controller(
            link,
            setUp = setUp,
            prefs = prefs,
            ha = ha,
            frontModeHa = ha,
            clock = clock,
            wallClock = wallClock,
            cueSounding = cueSounding,
        )
        startDriver(link)
        controller.start("Cam", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("camera handshake complete") })
        return link to controller
    }

    private fun lightFailNotified(): Boolean {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        return shadowOf(nm).allNotifications.any {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Dashcam light"
        }
    }

    private fun nackTones() = ShadowToneGenerator.getPlayedTones().count { it.type() == ToneGenerator.TONE_PROP_NACK }

    @Test fun anUnansweredLightSetDoesNotHoldTheCamerasNotifications() = runTest {
        // Three unanswered tries take about 17 s; neither a battery reading nor
        // a mode-state notify waits for them.
        val ha = RecordingHaClient()
        val (link, controller) = lightLink(slowLightCamera { 3 }, ha = ha)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(
            "the battery reading must reach the bus while the set is unanswered",
            pumpUntil(timeoutMs = 100) { BatteryStateBus.entries.value["cam"]?.pct == 80 },
        )
        assertTrue("sends=${ha.sends}", pumpUntil(timeoutMs = 100) { ha.frontModeStates("cam") == listOf("OFF") })
        assertEquals("ops=$gattOps", 1, lightWrites().size)
        controller.stop()
    }

    /** Runs [block] in London on midsummer's day, with manual coordinates and
     *  a wall clock reading 9 s before sunset at virtual time 0, so the sunset
     *  switch falls due at virtual 9 s, whenever the link came up. Day mode is
     *  High and night mode Low. */
    private suspend fun TestScope.nineSecondsBeforeSunset(block: suspend (prefs: Prefs, wallClock: () -> Long) -> Unit) {
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = frontModePrefs().apply {
                cameraLightDayMode = CameraLightMode.HIGH
                cameraLightNightMode = CameraLightMode.LOW
                setManualLocation(51.5074, -0.1278)
            }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            block(p) { sunset - 9_000L + testScheduler.currentTime }
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test fun aFlipDueDuringTheInitialSetComesAfterIt() = runTest {
        // Three unanswered tries take about 17 s, past the switch's 9 s.
        nineSecondsBeforeSunset { p, wall ->
            val (_, controller) = lightLink(slowLightCamera { 3 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 30_000) { lightWrites().size == 4 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(listOf("light 070001", "light 070001", "light 070001", "light 070003"), lightWrites())
            controller.stop()
        }
    }

    private val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))

    @Test fun theSunsetSwitchsAlarmSwitchesTheLightWithItsDelayStillToRun() = runTest {
        // Asleep with no radar streaming, the phone holds the delay back.
        nineSecondsBeforeSunset { p, wall ->
            val (_, controller) = lightLink(slowLightCamera { 0 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
            assertEquals("one alarm that wakes the phone", listOf(AlarmManager.ELAPSED_REALTIME_WAKEUP), alarms.scheduledAlarms.map { it.getType() })
            val dueInMs = alarms.scheduledAlarms.single().triggerAtMs - SystemClock.elapsedRealtime()
            // Set in the last few ms, with sunset at virtual 9 s.
            assertTrue("due in $dueInMs ms at ${testScheduler.currentTime}", dueInMs - (9_000L - testScheduler.currentTime) in 0L..100L)
            alarms.fireAlarm(alarms.scheduledAlarms.single())
            main.idle()
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 2 })
            assertTrue("before the delay's end; at ${testScheduler.currentTime}", testScheduler.currentTime < 8_000)
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals("once", listOf("light 070001", "light 070003"), lightWrites())
            controller.stop()
        }
    }

    @Test fun aLinksEndTakesItsSwitchsAlarmAway() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = lightLink(slowLightCamera { 0 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
            assertEquals(1, alarms.scheduledAlarms.size)
            disconnect(link, 147)
            // The next link sets its own only after its handshake.
            assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
            assertEquals(0, alarms.scheduledAlarms.size)
            controller.stop()
        }
    }

    @Test fun theSunsetSwitchWritesNothingOnceTheAutoSwitchIsOff() = theSunsetSwitchWritesNothingAfter { autoLightModeEnabled = false }

    @Test fun theSunsetSwitchWritesNothingToACameraTheRiderSwitchedOff() = theSunsetSwitchWritesNothingAfter { dashcamOwnership = DashcamOwnership.NO }

    @Test fun theSunsetSwitchWritesNothingToACameraTheRiderReplaced() = theSunsetSwitchWritesNothingAfter { dashcamMac = otherMac }

    private fun theSunsetSwitchWritesNothingAfter(change: Prefs.() -> Unit) = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val (_, controller) = lightLink(slowLightCamera { 0 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
            p.change()
            controller.dropUnlessWanted()
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals(listOf("light 070001"), lightWrites())
            assertTrue("the session itself stays", controller.isGattActive())
            controller.stop()
        }
    }

    @Test fun aLinkLostDuringTheLightSetSoundsNoLightFailure() = runTest {
        // The last try is failed by the disconnect, not by the light.
        val (link, controller) = lightLink(slowLightCamera { Int.MAX_VALUE })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertFalse(lightFailNotified())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test fun aSetTheAppEndsReportsNothing() = runTest {
        val (_, controller) = lightLink(slowLightCamera { Int.MAX_VALUE })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        controller.stop()
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", 2, lightWrites().size)
        assertFalse(lightFailNotified())
        assertEquals(0, nackTones())
    }

    @Test fun aRefusedSetOnALiveLinkIsReported() = runTest {
        val (_, controller) = lightLink(::setUpCameraRefusingLightWrites)
        assertTrue(pumpUntil { lightFailNotified() })
        assertTrue(pumpUntil { nackTones() == 1 })
        controller.stop()
    }

    @Test fun anEchoOfTheSetBeforeItsAnswerIsNotAPress() = runTest {
        // Connection 1 lands LOW. Connection 2 sets HIGH, and the camera's
        // mode-state echo of it arrives while the write is still unanswered.
        // Read as a press it would hold auto-mode off, and connection 3 would
        // set nothing.
        val ha = RecordingHaClient()
        val p = frontModePrefs()
        val (link, controller) = lightLink(slowLightCamera { if (it == 2) 1 else 0 }, prefs = p, ha = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW") })
        p.cameraLightDayMode = CameraLightMode.HIGH
        p.cameraLightNightMode = CameraLightMode.HIGH
        disconnect(link, 147)
        handshake(link, 2)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010000")
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == 3 })
        disconnect(link, 147)
        handshake(link, 3)
        assertTrue("connection 3 must set the light again; ops=$gattOps", pumpUntil { lightWrites().size == 4 })
        controller.stop()
    }

    /** Connection 1 lands LOW. Connection 2 is set to HIGH: its first try goes
     *  unanswered, the camera reports its own mode and then OFF, which is
     *  neither the landed LOW nor the HIGH being set, while that try is
     *  outstanding, and its second try lands. Returns once the second try has. */
    private suspend fun TestScope.aPressWhileTheSecondConnectionsSetIsInFlight(ha: RecordingHaClient): Pair<Link, CameraLightLinkController> {
        val p = frontModePrefs()
        val (link, controller) = lightLink(slowLightCamera { if (it == 2) 1 else 0 }, prefs = p, ha = ha)
        assertTrue("sends=${ha.sends}", pumpUntil { ha.frontModeStates("cam") == listOf("LOW") })
        p.cameraLightDayMode = CameraLightMode.HIGH
        p.cameraLightNightMode = CameraLightMode.HIGH
        disconnect(link, 147)
        handshake(link, 2)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == 3 })
        pumpUntil(timeoutMs = 1_000) { false }
        return link to controller
    }

    @Test fun aPressDuringATryDoesNotStopTheRemainingTries() = runTest {
        // Deliberate: a press leaves the set's remaining tries to run, and the
        // set lands over the rider's choice. The app cannot tell a press from
        // any other change of mode the camera makes, and stopping on one would
        // leave the light in that mode. A press still holds auto-mode off from
        // the next connection (`aPressDuringASetIsStillAPress`).
        val ha = RecordingHaClient()
        val (_, controller) = aPressWhileTheSecondConnectionsSetIsInFlight(ha)
        assertEquals("sends=${ha.sends}", "HIGH", ha.frontModeStates("cam").last())
        controller.stop()
    }

    @Test fun aPressDuringASetIsStillAPress() = runTest {
        // A mode other than the one being written, arriving while the set is in
        // flight, holds auto-mode off: connection 3 sets nothing. Dropping every
        // frame during a set would miss it.
        val (link, controller) = aPressWhileTheSecondConnectionsSetIsInFlight(RecordingHaClient())
        disconnect(link, 147)
        handshake(link, 3)
        pumpUntil(timeoutMs = 5_000) { false }
        assertEquals("connection 3 must set nothing; ops=$gattOps", 3, lightWrites().size)
        controller.stop()
    }

    // ── the camera's own reports, and a press ──────────────────────────────────

    /** A GATT that runs [onSubscribed] as the mode-state subscribe has been
     *  answered, before the controller goes on, and [onLightWrite] as a light
     *  write is about to go out. Each runs once. */
    @Implements(BluetoothGatt::class)
    class LightOpsHeard : ShadowBluetoothGatt() {
        @Implementation
        override fun writeDescriptor(descriptor: BluetoothGattDescriptor, value: ByteArray): Int {
            val result = super.writeDescriptor(descriptor, value)
            if (descriptor.characteristic?.uuid == Uuids.SETTINGS_14) onSubscribed.also { onSubscribed = {} }()
            return result
        }

        @Implementation
        override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Int {
            if (characteristic.uuid == Uuids.SETTINGS_ACK) onLightWrite.also { onLightWrite = {} }()
            return super.writeCharacteristic(characteristic, value, writeType)
        }

        companion object {
            @Volatile var onSubscribed: () -> Unit = {}

            @Volatile var onLightWrite: () -> Unit = {}
        }
    }

    private fun nightFlashReport(link: Link) = notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010300")

    /** The camera's answer to a light write [slowLightCamera] left unanswered. */
    private fun answerLightWrite(link: Link) {
        val gatt = requireNotNull(link.gatt)
        requireNotNull(link.cb).onCharacteristicWrite(gatt, gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_ACK), BluetoothGatt.GATT_SUCCESS)
    }

    private fun pressesLogged() = ShadowLog.getLogsForTag("BikeRadar.Light").map { it.msg }.filter { it.startsWith("override detected") }

    /** A real camera's first connection, in the order it was measured: after the
     *  plan it reports its own mode, MEDIUM, answers the write of NIGHT_FLASH
     *  and reports that. The set must land with no press read. The first write
     *  of connection 2 goes unanswered too, for the test to answer. */
    private suspend fun TestScope.theMeasuredFirstConnection(clockMs: java.util.concurrent.atomic.AtomicLong): Pair<Link, CameraLightLinkController> {
        ShadowLog.clear()
        val p = frontModePrefs().apply {
            cameraLightDayMode = CameraLightMode.NIGHT_FLASH
            cameraLightNightMode = CameraLightMode.NIGHT_FLASH
        }
        val (link, controller) = lightLink(slowLightCamera { if (it <= 2) 1 else 0 }, prefs = p, clock = { clockMs.get() })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites() == listOf("light 070004") })
        ownReport(link)
        answerLightWrite(link)
        nightFlashReport(link)
        assertTrue(pumpUntil(timeoutMs = 300) { setsLogged(applied = true) == 1 })
        assertEquals(emptyList<String>(), pressesLogged())
        return link to controller
    }

    /** Switched off by the camera itself and back 14 s later. */
    private suspend fun TestScope.offFor14s(link: Link, clockMs: java.util.concurrent.atomic.AtomicLong) {
        val next = handshakesCompleted() + 1
        disconnect(link, 257)
        clockMs.addAndGet(14_000L)
        handshake(link, next)
    }

    private enum class OwnReportAt { SUBSCRIBED, WRITING, WRITTEN, ANSWERED }

    /** The same camera's second connection, [offFor14s] after the first, with
     *  its own report of MEDIUM at [at]; as measured, with none, it answers the
     *  write and reports NIGHT_FLASH twice. The light must be set, no press
     *  read, and a third connection must set it again. */
    private fun theSecondConnection(at: OwnReportAt?) = runTest {
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val (link, controller) = theMeasuredFirstConnection(clockMs)
        if (at == OwnReportAt.SUBSCRIBED) LightOpsHeard.onSubscribed = { ownReport(link) }
        if (at == OwnReportAt.WRITING) LightOpsHeard.onLightWrite = { ownReport(link) }
        offFor14s(link, clockMs)
        assertTrue("connection 2 must set the light; ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 2 })
        if (at == OwnReportAt.WRITTEN) ownReport(link)
        answerLightWrite(link)
        if (at == OwnReportAt.ANSWERED) {
            assertTrue(pumpUntil(timeoutMs = 300) { setsLogged(applied = true) == 2 })
            ownReport(link)
        }
        nightFlashReport(link)
        if (at == null) nightFlashReport(link)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals("on its first try", 2, lightWrites().size)
        assertEquals(2, setsLogged(applied = true))
        assertEquals(emptyList<String>(), pressesLogged())
        offFor14s(link, clockMs)
        assertTrue("connection 3 must set the light again; ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 3 })
        controller.stop()
    }

    @Test fun theMeasuredFirstConnectionSetsTheLightAndReadsNoPress() = runTest {
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val (link, controller) = theMeasuredFirstConnection(clockMs)
        offFor14s(link, clockMs)
        assertTrue("connection 2 must set the light again; ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 2 })
        controller.stop()
    }

    @Test fun theMeasuredReconnectSetsTheLightAndReadsNoPress() = theSecondConnection(at = null)

    @Test
    @Config(shadows = [LightOpsHeard::class])
    fun theCamerasOwnReportBeforeThePlanIsNotAPress() = theSecondConnection(OwnReportAt.SUBSCRIBED)

    @Test
    @Config(shadows = [LightOpsHeard::class])
    fun theCamerasOwnReportBeforeTheWriteIsNotAPress() = theSecondConnection(OwnReportAt.WRITING)

    @Test fun theCamerasOwnReportBeforeTheWritesAnswerIsNotAPress() = theSecondConnection(OwnReportAt.WRITTEN)

    @Test fun theCamerasOwnReportAfterTheWritesAnswerIsNotAPress() = theSecondConnection(OwnReportAt.ANSWERED)

    @Test fun theCamerasOwnReportReadAfterTheSetLandedIsNotAPress() = runTest {
        // Connection 1's answer and report both arrive before the set or the
        // notify loop runs again, the answer first, so the set has landed by the
        // time the loop reads the report.
        ShadowLog.clear()
        val (link, controller) = lightLink(slowLightCamera { if (it == 1) 1 else 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        answerLightWrite(link)
        ownReport(link)
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        assertEquals("landed on its first try; ops=$gattOps", 1, lightWrites().size)
        reconnect(link)
        assertTrue("connection 2 must set the light; ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        controller.stop()
    }

    @Test fun theCamerasOwnReportRepeatedIsNotAPress() = runTest {
        val (link, controller) = lightLink(slowLightCamera { if (it == 2) 1 else 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        ownReport(link)
        ownReport(link)
        answerLightWrite(link)
        pumpUntil(timeoutMs = 300) { false }
        reconnect(link)
        assertTrue("connection 3 must set the light; ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 3 })
        controller.stop()
    }

    @Test fun theCamerasOwnReportDoesNotHoldTheSunsetSwitchOff() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = lightLink(slowLightCamera { 0 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
            pumpUntil(timeoutMs = 300) { false }
            ownReport(link)
            assertTrue("reported before sunset", testScheduler.currentTime < 8_000)
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals(listOf("light 070001", "light 070003"), lightWrites())
            controller.stop()
        }
    }

    @Test fun theFirstReportIsNotAPressHoweverLateItComes() = runTest {
        // Deliberate: a camera that sends no report of its own has its first
        // press missed.
        val (link, controller) = lightLink(slowLightCamera { 0 }, clock = { testScheduler.currentTime })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        pumpUntil(timeoutMs = 60_000) { false }
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        reconnect(link)
        assertTrue("connection 2 must set the light; ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 2 })
        controller.stop()
    }

    @Test fun aPressBackToTheModeTheCameraCameUpInIsAPress() = runTest {
        // It comes up in MEDIUM and the app's LOW lands. The press is read
        // against LOW, the last report, not against the first.
        val (link, controller) = lightLink(slowLightCamera { if (it == 1) 1 else 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        ownReport(link)
        answerLightWrite(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010200")
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010100") // the press
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        reconnect(link)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("connection 2 must set nothing; ops=$gattOps", 1, lightWrites().size)
        controller.stop()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2])
    fun onAndroid12APressArrivesThroughTheOlderCallback() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        reconnect(link)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("connection 2 must set nothing; ops=$gattOps", 1, lightWrites().size)
        controller.stop()
    }

    // ── the light-state subscribe's outcome ────────────────────────────────────

    private val subscribeFailed = "camera light state subscribe failed"

    /** [refuse] acts on the control service of connection 1 only, whose light
     *  is still set, and connection 2's subscribe is answered. */
    private fun aFailedSubscribeIsJournalled(refuse: (BluetoothGattService) -> Unit) = runTest {
        var connections = 0
        val camera = slowLightCamera { 0 }
        val (link, controller) = lightLink({ g ->
            camera(g)
            if (++connections == 1) refuse(g.getService(Uuids.SVC_CONTROL))
        })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        assertEquals("journal=$journal", 1, journal.count { it == subscribeFailed })
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        assertEquals("journal=$journal", 1, journal.count { it == subscribeFailed })
        assertEquals(subscribeFailed, LogRedaction.shareable(subscribeFailed))
        controller.stop()
    }

    @Test fun aRefusedLightStateSubscribeIsJournalled() = aFailedSubscribeIsJournalled { it.getCharacteristic(Uuids.SETTINGS_14).descriptors.clear() }

    @Test fun aCameraWithNoLightStateIsJournalled() = aFailedSubscribeIsJournalled { svc ->
        svc.characteristics.removeAll { it.uuid == Uuids.SETTINGS_14 }
    }

    @Test fun aLinkLostDuringTheLightStateSubscribeJournalsNoFailure() = runTest {
        // The link ends instead of an answer to the subscribe.
        val link = Link()
        val controller = controller(link, setUp = { g ->
            val endsTheLink = object : SwallowingLightWrites(shadowOf(g).gattCallback, 0, gattOps) {
                override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                    if (d.characteristic.uuid == Uuids.SETTINGS_14) disconnect(link, 147) else super.onDescriptorWrite(g, d, status)
                }
            }
            shadowOf(g).setGattCallback(endsTheLink)
            setUpFrontCameraServices(g)
        })
        startDriver(link)
        controller.start("Cam", mac)
        handshake(link, 1)
        assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
        assertFalse("journal=$journal", journalHas(subscribeFailed))
        controller.stop()
    }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aLightStateSubscribeThatThrowsIsJournalledAsTheThrowOnly() = runTest {
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.DESCRIPTOR)
        ThrowingGatt.on = setOf(Uuids.SETTINGS_14)
        try {
            val (link, controller) = lightLink(::setUpFrontCameraServices)
            assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
            assertTrue("journal=$journal", journalHas("camera GATT descriptor write threw SecurityException; op failed"))
            assertFalse("journal=$journal", journalHas(subscribeFailed))
            controller.stop()
        } finally {
            ThrowingGatt.reset()
        }
    }

    // ── the light's lines in the journal ───────────────────────────────────────

    private fun lightLines() = journal.toList().filter { it.startsWith("camera light ") }

    private val changedOnTheCamera = "camera light changed on the camera: auto-mode holds off"

    private val leftAlone = "camera light left alone: auto-mode is held off"

    private val lowApplied = "camera light DAY mode=LOW applied=true"

    private fun forgotten(why: String) = "camera light press forgotten: $why"

    @Test fun aPressedModeIsNotSetAgainAtAReconnect() = runTest {
        // Deliberate, unlike the tail light.
        val (link, controller) = lightLink(slowLightCamera { 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        reconnect(link)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("ops=$gattOps", 1, lightWrites().size)
        assertEquals(listOf(lowApplied, changedOnTheCamera, leftAlone), lightLines())
        controller.stop()
    }

    @Test fun eachLinksFirstChangeOnTheCameraIsJournalled() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        press(link, batteryHex = "4f")
        reconnect(link)
        press(link, batteryHex = "4e")
        assertEquals(listOf(lowApplied, changedOnTheCamera, leftAlone, changedOnTheCamera), lightLines())
        controller.stop()
    }

    @Test fun aHeldPressForgottenAtTheParkedTimeIsJournalledOnce() = runTest {
        // Off 1 ms short of 5 min, then 5 min twice.
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val offMs = listOf(0L, 299_999L, 300_000L, 300_000L)
        val camera = slowLightCamera { 0 }
        var connections = 0
        val (link, controller) = lightLink(
            { g ->
                clockMs.addAndGet(offMs[connections++])
                camera(g)
            },
            clock = { clockMs.get() },
        )
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        reconnect(link)
        pumpUntil(timeoutMs = 1_000) { false }
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        pumpUntil(timeoutMs = 300) { false }
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(
            listOf(lowApplied, changedOnTheCamera, leftAlone, forgotten("off past the parked time"), lowApplied, lowApplied),
            lightLines(),
        )
        controller.stop()
    }

    @Test fun aHeldPressForgottenForAnotherCameraIsJournalledOnce() = runTest {
        val p = frontModePrefs()
        val (link, controller) = lightLink(slowLightCamera { 0 }, prefs = p)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        theRiderMovesToTheOtherCamera(p, link, controller)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        pumpUntil(timeoutMs = 300) { false }
        // Back to the first, with no press held.
        p.dashcamMac = mac
        disconnect(link, 147)
        assertTrue("journal=$journal", pumpUntil { !controller.isActive() })
        controller.start("Cam", mac)
        handshake(link, 3)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf(lowApplied, changedOnTheCamera, forgotten("another camera"), lowApplied, lowApplied), lightLines())
        controller.stop()
    }

    @Test fun aHeldPressForgottenForAnUnpairingIsJournalledOnce() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        for (n in 2..3) {
            controller.forgetLight(mac)
            controller.stop()
            controller.start("Cam", mac)
            handshake(link, n)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == n })
            pumpUntil(timeoutMs = 300) { false }
        }
        assertEquals(listOf(lowApplied, changedOnTheCamera, forgotten("unpaired"), lowApplied, lowApplied), lightLines())
        controller.stop()
    }

    @Test fun anotherCamerasUnpairingLeavesThisOnesPressHeld() = runTest {
        val (link, controller) = lightLink(slowLightCamera { 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        press(link)
        controller.forgetLight(otherMac)
        controller.stop()
        controller.start("Cam", mac)
        handshake(link, 2)
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("ops=$gattOps", 1, lightWrites().size)
        assertEquals(listOf(lowApplied, changedOnTheCamera, leftAlone), lightLines())
        controller.stop()
    }

    @Test fun eachPhasesSetIsJournalledWithItsMode() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val (_, controller) = lightLink(slowLightCamera { 0 }, prefs = p, wallClock = wall)
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals(listOf("camera light DAY mode=HIGH applied=true", "camera light NIGHT mode=LOW applied=true"), lightLines())
            controller.stop()
        }
    }

    @Test fun aSetTheCameraRefusesIsJournalledOnce() = runTest {
        val (_, controller) = aRefusedSet()
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("camera light DAY mode=LOW applied=false"), lightLines())
        controller.stop()
    }

    /** A set whose [tries] tries all went unanswered when [end] ended its link. */
    private fun aSetEndedWithItsLink(tries: Int, end: (Link, CameraLightLinkController) -> Unit) = runTest {
        val (link, controller) = lightLink(slowLightCamera { if (it == 1) Int.MAX_VALUE else 0 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == tries })
        end(link, controller)
        pumpUntil(timeoutMs = 500) { false }
        assertEquals("journal=$journal", listOf("camera light DAY mode=LOW ended with the link"), lightLines())
        controller.stop()
    }

    @Test fun aSetCutShortByADisconnectIsJournalledAsEnded() = aSetEndedWithItsLink(tries = 1) { link, _ -> disconnect(link, 147) }

    @Test fun aSetWhoseLastTryADisconnectFailsIsJournalledAsEnded() = aSetEndedWithItsLink(tries = 3) { link, _ -> disconnect(link, 147) }

    @Test fun aSetTheAppCutsShortIsJournalledAsEnded() = aSetEndedWithItsLink(tries = 1) { _, controller -> controller.stop() }

    // ── the failure alert waits for the audio to be free ───────────────────────

    /** Records each post of the dashcam light failure notification, as silent
     *  or alerting, with how many failure tones had played before it. The
     *  shadow keeps only the latest post per id, so this is what shows how
     *  many posts a report made and whether its alerting post came before its
     *  tone. */
    @Implements(android.app.NotificationManager::class)
    class RecordingDashcamNotifications : ShadowNotificationManager() {
        @Implementation
        override fun notify(tag: String?, id: Int, notification: android.app.Notification) {
            if (notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Dashcam light") {
                val kind = if (notification.group == "silent") "silent" else "alerting"
                posts += "$kind after ${ShadowToneGenerator.getPlayedTones().count { it.type() == ToneGenerator.TONE_PROP_NACK }} tones"
            }
            super.notify(tag, id, notification)
        }

        companion object {
            val posts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        }
    }

    private fun posts() = RecordingDashcamNotifications.posts.toList()

    private val silentOnly = listOf("silent after 0 tones")

    private val silentThenAlerting = listOf("silent after 0 tones", "alerting after 0 tones")

    private val main get() = shadowOf(android.os.Looper.getMainLooper())

    /** The notification as last posted. */
    private fun lightFail(): android.app.Notification {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        return shadowOf(nm).allNotifications.single {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Dashcam light"
        }
    }

    /** Sets that finished, as logcat records them whether or not a report follows. */
    private fun setsLogged(applied: Boolean) = ShadowLog.getLogsForTag("BikeRadar.Light").count {
        it.msg.endsWith(" applied=$applied")
    }

    /** The full front-camera table on every connection, with a mode-set
     *  characteristic that refuses writes where [refusesOn] says so for the
     *  connection (from 1). [beforeConnection] runs first. */
    private fun lightCamera(
        refusesOn: (connection: Int) -> Boolean = { true },
        beforeConnection: (connection: Int) -> Unit = {},
    ): (BluetoothGatt) -> Unit = { g ->
        lightConnections++
        beforeConnection(lightConnections)
        if (refusesOn(lightConnections)) setUpCameraRefusingLightWrites(g) else setUpFrontCameraServices(g)
    }

    /** A link whose light refused all three tries of its first set. */
    private suspend fun TestScope.aRefusedSet(
        prefs: Prefs = frontModePrefs(),
        clock: () -> Long = { 0L },
        wallClock: () -> Long = { midday },
        setUp: (BluetoothGatt) -> Unit = lightCamera(),
    ): Pair<Link, CameraLightLinkController> {
        ShadowLog.clear()
        val pair = lightLink(setUp, prefs = prefs, clock = clock, wallClock = wallClock)
        assertTrue("journal=$journal", pumpUntil { setsLogged(applied = false) == 1 })
        return pair
    }

    /** The camera drops the link and the next connection runs to its handshake. */
    private suspend fun TestScope.reconnect(link: Link) {
        val next = handshakesCompleted() + 1
        disconnect(link, 147)
        handshake(link, next)
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aFailureWithNothingInTheWayIsPostedOnceAndSoundsOnce() = runTest {
        val (_, controller) = aRefusedSet()
        assertTrue(pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aHeldFailureIsPostedSilentlyThenAgainWithItsTone() = runTest {
        beeper.play(1)
        val (_, controller) = aRefusedSet()
        assertTrue(pumpUntil { posts().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("held while the cue sounds", silentOnly, posts())
        assertEquals(0, nackTones())
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("once", 1, nackTones())
        assertEquals(silentThenAlerting, posts())
        val alerting = lightFail()
        assertEquals(null, alerting.group)
        assertEquals(android.app.Notification.GROUP_ALERT_ALL, alerting.groupAlertBehavior)
        assertEquals(0, alerting.flags and android.app.Notification.FLAG_ONLY_ALERT_ONCE)
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun theFailToneWaitsForAResume() = runTest {
        val p = frontModePrefs().apply { pausedUntilEpochMs = Long.MAX_VALUE }
        val (_, controller) = aRefusedSet(prefs = p)
        assertTrue(pumpUntil { posts().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("held while paused", silentOnly, posts())
        assertEquals(0, nackTones())
        p.pausedUntilEpochMs = 0L
        main.idle()
        assertTrue(pumpUntil { nackTones() == 1 })
        assertEquals(silentThenAlerting, posts())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun theFailToneWaitsForAPauseToRunOut() = runTest {
        // The pause ends 8 s in, after the set's three tries have failed.
        val base = 1_790_000_000_000L
        val p = frontModePrefs().apply { pausedUntilEpochMs = base + 8_000L }
        val (_, controller) = aRefusedSet(prefs = p, wallClock = { base + testScheduler.currentTime })
        assertTrue(pumpUntil { posts().isNotEmpty() })
        assertEquals("held while the pause lasts", silentOnly, posts())
        assertEquals(0, nackTones())
        assertTrue("the check below needs the clock before 7.9 s; at ${testScheduler.currentTime}", testScheduler.currentTime < 7_900L)
        pumpUntil(timeoutMs = 7_900L - testScheduler.currentTime) { false }
        assertEquals("nothing 100 ms before the pause ends", 0, nackTones())
        assertTrue(pumpUntil(timeoutMs = 10_000) { nackTones() == 1 })
        assertEquals(silentThenAlerting, posts())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun theFailToneWaitsForACallToEnd() = runTest {
        val audio = app.getSystemService(AudioManager::class.java)
        try {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            main.idle()
            val (_, controller) = aRefusedSet()
            assertTrue(pumpUntil { posts().isNotEmpty() })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("held during the call", silentOnly, posts())
            assertEquals(0, nackTones())
            audio.mode = AudioManager.MODE_NORMAL
            main.idle()
            assertTrue(pumpUntil { nackTones() == 1 })
            assertEquals(silentThenAlerting, posts())
            controller.stop()
        } finally {
            audio.mode = AudioManager.MODE_NORMAL
        }
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aHeldFailToneNeverSoundsOnceTheLinkEnds() = runTest {
        beeper.play(1)
        val (link, controller) = aRefusedSet()
        assertTrue(pumpUntil { posts().isNotEmpty() })
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 2 })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aHoldEndingAsTheCameraDisconnectsPostsNothingMore() = runTest {
        // The cue ends inside the disconnect callback: the link already reads
        // down, and the teardown has not yet cancelled the wait.
        beeper.play(1)
        val (link, controller) = aRefusedSet()
        assertTrue(pumpUntil { posts().isNotEmpty() })
        onSwitchedOff = {
            onSwitchedOff = {}
            main.idleFor(java.time.Duration.ofSeconds(1))
            testScheduler.runCurrent()
        }
        disconnect(link, 257)
        assertTrue(pumpUntil { link.openCount >= 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aPressDuringTheHoldLeavesTheSilentPostOnly() = runTest {
        // Connection 1 lands LOW, so a mode other than LOW is a press.
        ShadowLog.clear()
        val (link, controller) = lightLink(lightCamera(refusesOn = { it == 2 }))
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        beeper.play(1)
        reconnect(link)
        assertTrue(pumpUntil { setsLogged(applied = false) == 1 })
        assertTrue(pumpUntil { posts().isNotEmpty() })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        // The loop has read it once the battery reading behind it has.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aLinkLostDuringARepeatSetLeavesTheAlertedEntryAsItWas() = runTest {
        // Connection 1 alerts. Connection 2's tries go unanswered and its link
        // ends on the last, so its failure, which would only update the entry,
        // posts nothing.
        val (link, controller) = aRefusedSet(setUp = slowLightCamera(refusesOn = { it == 1 }) { Int.MAX_VALUE })
        assertTrue(pumpUntil { nackTones() == 1 })
        disconnect(link, 147)
        handshake(link, 2)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        disconnect(link, 147)
        assertTrue(pumpUntil { link.openCount >= 3 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aPressDuringTheSetLeavesTheAlertedEntryAsItWas() = runTest {
        // Connection 1 lands LOW and connection 2 alerts. The rider presses
        // the button while connection 3's tries run, so its failure, which
        // would only update the entry, posts nothing.
        ShadowLog.clear()
        val (link, controller) = lightLink(lightCamera(refusesOn = { it >= 2 }))
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        reconnect(link)
        assertTrue(pumpUntil { nackTones() == 1 })
        reconnect(link)
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        assertTrue(pumpUntil { setsLogged(applied = false) == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aHeldFailToneNeverSoundsOnceTheBeeperIsReleased() = runTest {
        // The service releases the beeper before it cancels the scope the
        // report waits in.
        beeper.play(1)
        val (_, controller) = aRefusedSet()
        assertTrue(pumpUntil { posts().isNotEmpty() })
        beeper.release()
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aFailureReportedAfterTheBeeperIsReleasedSoundsNothing() = runTest {
        beeper.release()
        val (_, controller) = aRefusedSet()
        assertTrue(pumpUntil { posts().isNotEmpty() })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(silentOnly, posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    // ── a failure is reported only once the camera has answered a read ─────────

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun unansweredWritesAreReportedOnceTheCameraAnswersARead() = runTest {
        val (_, controller) = lightLink(slowLightCamera { 3 })
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 30_000) { posts().isNotEmpty() })
        assertTrue(pumpUntil { nackTones() == 1 })
        assertEquals(listOf("alerting after 0 tones"), posts())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun unansweredWritesAndAnUnansweredReadReportNothing() = runTest {
        // A camera out of range but not yet reported disconnected answers
        // neither the writes nor the read that follows them.
        val (_, controller) = lightLink(slowLightCamera { 3 })
        batteryReadsAnswered = false
        pumpUntil(timeoutMs = 40_000) { false }
        assertEquals("ops=$gattOps", 3, lightWrites().size)
        assertEquals(emptyList<String>(), posts())
        assertFalse(lightFailNotified())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aRefusedSetWhoseFollowingReadGoesUnansweredReportsNothing() = runTest {
        // The queue cannot tell a write the camera refused from one it never
        // answered, so every failure waits on the read.
        ShadowLog.clear()
        val (_, controller) = lightLink(::setUpCameraRefusingLightWrites)
        batteryReadsAnswered = false
        assertTrue(pumpUntil { setsLogged(applied = false) == 1 })
        pumpUntil(timeoutMs = 10_000) { false }
        assertEquals(emptyList<String>(), posts())
        assertFalse(lightFailNotified())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aCameraWithNoBatteryToReadNeverProvesItAnswers() = runTest {
        ShadowLog.clear()
        val (_, controller) = lightLink(::setUpCameraRefusingLightWritesWithNoBattery)
        assertTrue(pumpUntil { setsLogged(applied = false) == 1 })
        pumpUntil(timeoutMs = 10_000) { false }
        assertEquals(emptyList<String>(), posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aPressWhileTheProofReadIsPendingReportsNothing() = runTest {
        // Connection 1 lands LOW, so OFF is a press. Connection 2's write is
        // refused and its read waits; the press arrives, then the read is
        // answered.
        ShadowLog.clear()
        val (link, controller) = lightLink(lightCamera(refusesOn = { it == 2 }))
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        reconnect(link)
        batteryReadsAnswered = false
        assertTrue(pumpUntil { setsLogged(applied = false) == 1 })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010500")
        // The loop has read it once the battery reading behind it has.
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        batteryReadsAnswered = true
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(emptyList<String>(), posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aReportWakingAsTheAppEndsTheLinkPostsNothing() = runTest {
        // Connection 1 alerts. Connection 2's set is refused and its read goes
        // unanswered. The read is then answered by hand and the app ends the
        // link in the same step, before the report runs, so only the ended-by-app
        // flag says the link is gone: the repeat failure, which would update the
        // entry, posts nothing.
        ShadowLog.clear()
        val (link, controller) = aRefusedSet()
        assertTrue(pumpUntil { nackTones() == 1 })
        reconnect(link)
        batteryReadsAnswered = false
        assertTrue(pumpUntil { setsLogged(applied = false) == 2 })
        pumpUntil(timeoutMs = 100) { false }
        assertEquals(listOf("alerting after 0 tones"), posts())
        val gatt = requireNotNull(link.gatt)
        val battery = gatt.getService(Uuids.SVC_BATTERY).getCharacteristic(Uuids.CHAR_BATTERY)
        requireNotNull(link.cb).onCharacteristicRead(gatt, battery, byteArrayOf(0x64), BluetoothGatt.GATT_SUCCESS)
        controller.stop()
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aSetTheLinksEndFailedReportsNothingBeforeTheTeardownReachesIt() = runTest {
        // The disconnect callback flags the link down and, before it fails the
        // queue and ends the loop, the last unanswered try times out. The
        // report starts on a flagged-down link that is still running, with a
        // cue holding any post.
        beeper.play(1)
        ShadowLog.clear()
        val (link, controller) = lightLink(slowLightCamera { Int.MAX_VALUE })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        onSwitchedOff = {
            onSwitchedOff = {}
            testScheduler.advanceTimeBy(6_000)
            testScheduler.runCurrent()
            assertEquals("the set must have failed inside the callback", 1, setsLogged(applied = false))
        }
        disconnect(link, 257)
        assertTrue("the switch-off hook must have run; reports=$reports", reports.contains("off $mac"))
        assertTrue(pumpUntil { link.openCount >= 2 })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(emptyList<String>(), posts())
        assertEquals(0, nackTones())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aWriteThatLandsWhileTheCueFlowIsStartingLeavesNoPost() = runTest {
        // The initial set's three tries go unanswered, as does the sunset
        // switch's first; its second lands while the report is still waiting
        // for the cue flow's first value, which then says a cue sounds.
        nineSecondsBeforeSunset { p, wall ->
            val gate = CompletableDeferred<Unit>()
            val cue = flow {
                gate.await()
                emit(true)
            }
            ShadowLog.clear()
            val (_, controller) = lightLink(slowLightCamera { 4 }, prefs = p, wallClock = wall, cueSounding = cue)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 40_000) { setsLogged(applied = true) == 1 })
            assertEquals("the initial set must have failed", 1, setsLogged(applied = false))
            gate.complete(Unit)
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(emptyList<String>(), posts())
            assertEquals(0, nackTones())
            assertFalse(lightFailNotified())
            controller.stop()
        }
    }

    // ── one alert per fault, across reconnects ─────────────────────────────────

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aRepeatFailureOnALaterConnectionOnlyUpdatesTheEntry() = runTest {
        val (link, controller) = aRefusedSet()
        assertTrue(pumpUntil { nackTones() == 1 })
        reconnect(link)
        assertTrue(pumpUntil { setsLogged(applied = false) == 2 })
        assertTrue(pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        assertTrue(lightFailNotified())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aRepeatFailureWhileACueSoundsIsPostedAtOnceAndNeverAgain() = runTest {
        val (link, controller) = aRefusedSet()
        assertTrue(pumpUntil { nackTones() == 1 })
        beeper.play(1)
        reconnect(link)
        assertTrue(pumpUntil { posts().size == 2 })
        main.idleFor(java.time.Duration.ofSeconds(1))
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        controller.stop()
    }

    @Test fun aLandedSetTakesTheFailureOffTheShade() = runTest {
        val (link, controller) = aRefusedSet(setUp = lightCamera(refusesOn = { it != 2 }))
        assertTrue(pumpUntil { nackTones() == 1 })
        assertTrue(lightFailNotified())
        reconnect(link)
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        assertFalse(lightFailNotified())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aFailureAfterALandedSetAlertsAgain() = runTest {
        val (link, controller) = aRefusedSet(setUp = lightCamera(refusesOn = { it != 2 }))
        assertTrue(pumpUntil { nackTones() == 1 })
        reconnect(link)
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        reconnect(link)
        assertTrue(pumpUntil { setsLogged(applied = false) == 2 })
        assertTrue(pumpUntil { nackTones() == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "alerting after 1 tones"), posts())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aSwitchThatLandsDuringTheHoldStandsTheHeldReportDown() = runTest {
        // The initial set's three tries go unanswered, as does the sunset
        // switch's first; its second lands while a cue holds the report.
        nineSecondsBeforeSunset { p, wall ->
            beeper.play(1)
            ShadowLog.clear()
            val (_, controller) = lightLink(slowLightCamera { 4 }, prefs = p, wallClock = wall)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 30_000) { posts().isNotEmpty() })
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 10_000) { setsLogged(applied = true) == 1 })
            assertFalse(lightFailNotified())
            main.idleFor(java.time.Duration.ofSeconds(1))
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(silentOnly, posts())
            assertEquals(0, nackTones())
            assertFalse(lightFailNotified())
            controller.stop()
        }
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aSwitchTheCameraRefusesOnlyUpdatesTheEntry() = runTest {
        // Every write refused: the initial set and the sunset switch at virtual 9 s
        // both fail, and the switch's failure is a repeat.
        nineSecondsBeforeSunset { p, wall ->
            val (_, controller) = aRefusedSet(prefs = p, wallClock = wall)
            assertTrue(pumpUntil(timeoutMs = 30_000) { posts().size == 2 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
            assertEquals(1, nackTones())
            assertEquals(
                "the entry names the switch's mode",
                "Couldn't switch the dashcam light to Low. Have a look at it.",
                lightFail().extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            )
            controller.stop()
        }
    }

    @Test fun aSwitchOfALinkThatEndedNeverFires() = runTest {
        // Connection 1 ends before its switch is due at virtual 9 s, and connection 2's
        // own switch is due soon after. The old link's switch would be a
        // second one, on a dead queue.
        nineSecondsBeforeSunset { p, wall ->
            ShadowLog.clear()
            val (link, controller) = lightLink(lightCamera(refusesOn = { false }), prefs = p, wallClock = wall)
            assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
            reconnect(link)
            assertTrue("connection 2 must start before sunset", testScheduler.currentTime < 8_000)
            pumpUntil(timeoutMs = 20_000) { false }
            val switches = ShadowLog.getLogsForTag("BikeRadar.Light").count { it.msg.startsWith("sunset mode=") }
            assertEquals("one switch, the new link's", 1, switches)
            controller.stop()
        }
    }

    @Test fun aFrameAfterAFailedSetIsReadAgainstTheLastLandedMode() = runTest {
        // Connection 1 lands LOW; connection 2 is refused HIGH. The camera
        // reports its own mode and then HIGH, which is not what landed, so it is
        // a press and connection 3 sets nothing.
        ShadowLog.clear()
        val p = frontModePrefs()
        val (link, controller) = lightLink(lightCamera(refusesOn = { it == 2 }), prefs = p)
        assertTrue(pumpUntil { setsLogged(applied = true) == 1 })
        p.cameraLightDayMode = CameraLightMode.HIGH
        p.cameraLightNightMode = CameraLightMode.HIGH
        reconnect(link)
        assertTrue(pumpUntil { setsLogged(applied = false) == 1 })
        ownReport(link)
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "010000")
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "50")
        assertTrue(pumpUntil { BatteryStateBus.entries.value["cam"]?.pct == 80 })
        reconnect(link)
        pumpUntil(timeoutMs = 5_000) { false }
        assertEquals("connection 3 must set nothing", 1, setsLogged(applied = true))
        controller.stop()
    }

    // ── one alert per fault per ride ───────────────────────────────────────────

    /** A refused set alerted in full on connection 1; each later connection
     *  refuses too, and [offMs] says how long the camera was off before it, on
     *  the clock the controller reads. */
    private suspend fun TestScope.failuresAfterBeingOff(p: Prefs, offMs: List<Long>): List<String> {
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val (link, controller) = aRefusedSet(
            prefs = p,
            clock = { clockMs.get() },
            setUp = lightCamera(beforeConnection = { if (it >= 2) clockMs.addAndGet(offMs[it - 2]) }),
        )
        assertTrue(pumpUntil { nackTones() == 1 })
        offMs.indices.forEach { i ->
            reconnect(link)
            assertTrue(pumpUntil { setsLogged(applied = false) == i + 2 })
            assertTrue(pumpUntil { posts().size == i + 2 })
        }
        pumpUntil(timeoutMs = 3_000) { false }
        controller.stop()
        return posts()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aFailureOnANewRideAlertsInFullAgain() = runTest {
        // Off for exactly the 30 min new-ride gap.
        assertEquals(
            listOf("alerting after 0 tones", "alerting after 1 tones"),
            failuresAfterBeingOff(frontModePrefs(), listOf(1_800_000L)),
        )
        assertEquals(2, nackTones())
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aFailureAMinuteShortOfTheNewRideGapOnlyUpdatesTheEntry() = runTest {
        assertEquals(
            listOf("alerting after 0 tones", "silent after 1 tones"),
            failuresAfterBeingOff(frontModePrefs(), listOf(1_740_000L)),
        )
        assertEquals(1, nackTones())
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun aFailedHandshakeInsideTheNewRideGapDoesNotRestartIt() = runTest {
        // Off for 40 min, with an attempt that failed its handshake at 20.
        val clockMs = java.util.concurrent.atomic.AtomicLong(0L)
        val (link, controller) = aRefusedSet(clock = { clockMs.get() }) { g ->
            lightConnections++
            if (lightConnections > 1) clockMs.addAndGet(1_200_000L)
            if (lightConnections == 2) setUpServicesMissingTx(g) else setUpCameraRefusingLightWrites(g)
        }
        assertTrue(pumpUntil { nackTones() == 1 })
        disconnect(link, 147)
        assertTrue("journal=$journal", pumpUntil { link.openCount == 3 })
        handshake(link, 2)
        assertTrue("posts=${posts()}", pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "alerting after 1 tones"), posts())
        controller.stop()
    }

    @Test
    @Config(shadows = [RecordingDashcamNotifications::class])
    fun theNewRideGapIsNotTheRidersParkedTime() = runTest {
        // Parked after 7 min: off 10 min is still the same ride, off 30 min a
        // new one.
        val p = frontModePrefs().apply { radarLongOfflineThresholdMinutes = 7 }
        assertEquals(
            listOf("alerting after 0 tones", "silent after 1 tones", "alerting after 1 tones"),
            failuresAfterBeingOff(p, listOf(600_000L, 1_800_000L)),
        )
        assertEquals(2, nackTones())
    }
}
