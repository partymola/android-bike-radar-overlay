// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Robolectric harness for [EBikeStatusReader.runLoop] / connectAndRun - the
 * read-only Bosch status loop: reconnect -> service discovery -> CCCD subscribe
 * -> notify-decode. No handshake, so it is the simplest of the three BLE-loop
 * harnesses; the driving model is shared with
 * [CameraLightLinkControllerHarnessTest].
 *
 * The reader is strictly read-only (the only GATT write is the CCCD enable);
 * the source-scan contract is pinned separately by [EBikeStatusReaderReadOnlyTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class EBikeStatusReaderLoopTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val mac = "AA:BB:CC:DD:EE:FF"
    private val log = Collections.synchronizedList(mutableListOf<String>())
    private val snapshots = Collections.synchronizedList(mutableListOf<LiveDataSnapshot>())

    private class Link {
        @Volatile var cb: BluetoothGattCallback? = null

        @Volatile var gatt: BluetoothGatt? = null
        var openCount = 0
    }

    private fun TestScope.reader(
        link: Link,
        readerMac: String = mac,
        returnNull: Boolean = false,
        setUp: (BluetoothGatt) -> Unit = ::setUpStatusService,
        onSnapshot: (LiveDataSnapshot) -> Unit = { snapshots += it },
        // The real opener, for a test of a connect that throws.
        openGatt: ((Context, android.bluetooth.BluetoothDevice, Boolean, BluetoothGattCallback, (Throwable) -> Unit) -> BluetoothGatt?)? = null,
    ): EBikeStatusReader = EBikeStatusReader(
        context = app,
        scope = backgroundScope,
        mac = readerMac,
        onSnapshot = onSnapshot,
        log = { log += it },
        openGatt = openGatt ?: { ctx, dev, _, cb, _ ->
            link.openCount++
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

    private fun statusChar(): BluetoothGattCharacteristic {
        val ch = BluetoothGattCharacteristic(
            Uuids.CHAR_EBIKE_STATUS,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        ch.addDescriptor(
            BluetoothGattDescriptor(
                Uuids.CCCD,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        return ch
    }

    private fun addService(gatt: BluetoothGatt, svc: UUID, vararg chars: BluetoothGattCharacteristic) {
        val s = BluetoothGattService(svc, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        chars.forEach { s.addCharacteristic(it) }
        shadowOf(gatt).addDiscoverableService(s)
    }

    private fun setUpStatusService(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_EBIKE_STATUS, statusChar())
        gatt.discoverServices()
    }

    /** Status service present but WITHOUT the status characteristic. */
    private fun setUpServiceMissingChar(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_EBIKE_STATUS)
        gatt.discoverServices()
    }

    /** No `discoverServices()` call, so the SUCCESS `onServicesDiscovered` is not
     *  auto-fired and the test can inject a FAILURE status. */
    private fun setUpNoDiscover(gatt: BluetoothGatt) {
        addService(gatt, Uuids.SVC_EBIKE_STATUS, statusChar())
    }

    // ── driving helpers ────────────────────────────────────────────────────────

    private fun bootstrap(link: Link) {
        val cb = requireNotNull(link.cb) { "openGatt was not called - reader never connected" }
        cb.onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
    }

    /** Answers the status CCCD again and again; the shadow already answers it
     *  inside the submit call, and the queue takes only the first answer. */
    private fun TestScope.startDriver(link: Link) {
        backgroundScope.launch {
            while (isActive) {
                val cb = link.cb
                val gatt = link.gatt
                if (cb != null && gatt != null) {
                    gatt.getService(Uuids.SVC_EBIKE_STATUS)?.getCharacteristic(Uuids.CHAR_EBIKE_STATUS)
                        ?.getDescriptor(Uuids.CCCD)
                        ?.let { cb.onDescriptorWrite(gatt, it, BluetoothGatt.GATT_SUCCESS) }
                }
                delay(10)
            }
        }
    }

    private fun notify(link: Link, hex: String) {
        val cb = requireNotNull(link.cb)
        val gatt = requireNotNull(link.gatt)
        cb.onCharacteristicChanged(
            gatt,
            gatt.getService(Uuids.SVC_EBIKE_STATUS).getCharacteristic(Uuids.CHAR_EBIKE_STATUS),
            hex.hexToBytes(),
        )
    }

    private suspend fun TestScope.pumpUntil(timeoutMs: Long = 20_000, cond: () -> Boolean): Boolean = withTimeoutOrNull(timeoutMs) {
        while (!cond()) {
            runCurrent()
            delay(10)
        }
        true
    } ?: false

    private fun logHas(needle: String) = log.toList().any { it.contains(needle) }

    // ── happy path: subscribe -> decode a status frame ──────────────────────────

    @Test fun subscribesAndDecodesStatusFrame() = runTest {
        val link = Link()
        val reader = reader(link)
        startDriver(link)

        reader.start()
        assertTrue("openGatt must be called and the callback captured", pumpUntil { link.cb != null })
        bootstrap(link)

        assertTrue("the reader must subscribe; log=$log", pumpUntil { logHas("subscribed; streaming") })

        // Battery SoC record 0x8088 = 72 %.
        notify(link, "300480880848")
        assertTrue("a status frame must decode to a snapshot", pumpUntil { snapshots.isNotEmpty() })
        assertEquals(72, snapshots.last().batterySoc)

        reader.shutdown()
    }

    @Test fun aHungLockSendDoesNotHoldTheEBikeFrames() = runTest {
        // The lock is offered from inside the read loop, through a coordinator
        // and a publisher wired here the way the service wires them, without
        // the stored lock.
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        try {
            val ha = RecordingHaClient()
            val release = CompletableDeferred<Unit>()
            ha.answer = { topic, _ ->
                if (topic == RecordingHaClient.LOCK_STATE_TOPIC) release.await()
                true
            }
            val publisher = HaPublisher(
                scope = backgroundScope,
                creds = HaCredentials(app),
                rideStats = { RideStatsAccumulator() },
                currentRadarMac = { null },
                macToSlug = { ConcurrentHashMap() },
                loadKnownDevices = { emptyList() },
                slug = { it },
                newClient = { _, _ -> ha },
            )
            val coord = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "1970-01-01T10:00:00Z" }, reportLock = publisher::offerEBikeLock)
            val link = Link()
            val reader = reader(link, onSnapshot = {
                coord.onSnapshot(it)
                snapshots += it
            })
            startDriver(link)
            reader.start()
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil { logHas("subscribed; streaming") })

            // Locked, then battery 72 % while that send hangs.
            notify(link, "3004808e0802")
            assertTrue("the lock send must be in flight", pumpUntil { ha.lockStates().isNotEmpty() })
            notify(link, "300480880848")
            assertTrue("a frame behind the hung send must still arrive", pumpUntil { snapshots.any { it.batterySoc == 72 } })
            release.complete(Unit)
            reader.shutdown()
        } finally {
            HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        }
    }

    @Test fun aHungDriveBatterySendDoesNotHoldTheEBikeFrames() = runTest {
        // As above, for the drive battery level the coordinator offers.
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        try {
            val ha = RecordingHaClient()
            val release = CompletableDeferred<Unit>()
            ha.answer = { topic, _ ->
                if (topic == RecordingHaClient.BATTERY_STATE_TOPIC) release.await()
                true
            }
            val publisher = HaPublisher(
                scope = backgroundScope,
                creds = HaCredentials(app),
                rideStats = { RideStatsAccumulator() },
                currentRadarMac = { null },
                macToSlug = { ConcurrentHashMap() },
                loadKnownDevices = { emptyList() },
                slug = { it },
                newClient = { _, _ -> ha },
            )
            val coord = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "1970-01-01T10:00:00Z" }, reportBattery = publisher::offerEBikeBattery)
            val link = Link()
            val reader = reader(link, onSnapshot = {
                coord.onSnapshot(it)
                snapshots += it
            })
            startDriver(link)
            reader.start()
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil { logHas("subscribed; streaming") })

            // Battery 72 %, then locked while that send hangs.
            notify(link, "300480880848")
            assertTrue("the battery send must be in flight", pumpUntil { ha.driveBatteryStates().isNotEmpty() })
            notify(link, "3004808e0802")
            assertTrue("a frame behind the hung send must still arrive", pumpUntil { snapshots.any { it.systemLocked == true } })
            release.complete(Unit)
            reader.shutdown()
        } finally {
            HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        }
    }

    // ── services-discovery failure short-circuits the attempt ───────────────────

    @Test fun serviceDiscoveryFailureEndsAttempt() = runTest {
        val link = Link()
        val reader = reader(link, setUp = ::setUpNoDiscover)

        reader.start()
        assertTrue(pumpUntil { link.cb != null })
        // No connection-state drive (which would re-run discoverServices and
        // auto-succeed); inject a FAILURE discovery directly.
        requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_FAILURE)

        assertTrue(pumpUntil { logHas("service discovery failed") })
        reader.shutdown()
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun twoUnansweredDiscoveriesInARowLogOneLineAndAnAnsweredOneStartsANewEpisode() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val line = "eBike status: service discovery not answered in 60000ms"
            val link = Link()
            val reader = reader(link, setUp = ::setUpNoDiscover)
            reader.start()
            for (n in 1..2) {
                assertTrue(pumpUntil { link.openCount == n })
                bootstrap(link)
                assertTrue("log=$log", pumpUntil(timeoutMs = 70_000) { link.openCount == n + 1 })
            }
            assertEquals("log=$log", 1, log.count { it == line })
            // Answered by hand: the empty table then has no status characteristic.
            bootstrap(link)
            requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS)
            assertTrue("log=$log", pumpUntil(timeoutMs = 70_000) { link.openCount == 4 })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil(timeoutMs = 70_000) { log.count { it == line } == 2 })
            reader.shutdown()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aRestartedReaderLogsItsFirstUnansweredDiscoveryAgain() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val line = "eBike status: service discovery not answered in 60000ms"
            val link = Link()
            val reader = reader(link, setUp = ::setUpNoDiscover)
            reader.start()
            assertTrue(pumpUntil { link.openCount == 1 })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil(timeoutMs = 70_000) { log.count { it == line } == 1 })
            reader.shutdown()
            val opened = link.openCount
            reader.start()
            assertTrue(pumpUntil { link.openCount == opened + 1 })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil(timeoutMs = 70_000) { log.count { it == line } == 2 })
            reader.shutdown()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryThatNeverAnswersEndsTheAttemptAMinuteAfterTheConnect() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val reader = reader(link, setUp = ::setUpNoDiscover)
            reader.start()
            assertTrue(pumpUntil { link.cb != null })
            val first = requireNotNull(link.gatt)
            bootstrap(link)
            runCurrent()
            advanceTimeBy(59_999)
            runCurrent()
            assertFalse("log=$log", logHas("discovery"))
            advanceTimeBy(1)
            runCurrent()
            assertEquals("log=$log", listOf("eBike status: service discovery not answered in 60000ms"), log.toList().filter { "discovery" in it })
            assertTrue("the GATT must be closed", shadowOf(first).isClosed)
            assertTrue("the next attempt must open", pumpUntil { link.openCount == 2 })
            reader.shutdown()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test fun aThrowInTheReadLoopIsLoggedByItsClassAndTheLinkReopens() = runTest {
        val link = Link()
        val reader = reader(link, onSnapshot = { throw IllegalStateException("not a device detail") })
        startDriver(link)
        reader.start()
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("log=$log", pumpUntil { logHas("subscribed; streaming") })
        notify(link, "300480880848")
        assertTrue("log=$log", pumpUntil { logHas("eBike status: read loop threw IllegalStateException") })
        assertFalse("log=$log", logHas("not a device detail"))
        assertTrue(pumpUntil { link.openCount == 2 })
        reader.shutdown()
    }

    @Test fun aReadLoopThatThrowsOnEveryLinkIsLoggedOncePerRun() = runTest {
        val line = "eBike status: read loop threw IllegalStateException"
        val link = Link()
        val reader = reader(link, onSnapshot = { throw IllegalStateException("not a device detail") })
        startDriver(link)
        var links = 0
        for (run in 1..2) {
            reader.start()
            repeat(2) {
                links++
                // The status table answers discovery as it opens, so a link
                // subscribes with no bootstrap.
                assertTrue("log=$log", pumpUntil { log.count { it == "eBike status: subscribed; streaming" } == links })
                val gatt = requireNotNull(link.gatt)
                notify(link, "300480880848")
                assertTrue("log=$log", pumpUntil { shadowOf(gatt).isClosed })
            }
            assertEquals("log=$log", run, log.count { it == line })
            reader.shutdown()
            runCurrent()
        }
    }

    @Test
    @Config(shadows = [ScriptedClose::class])
    fun aCloseThatThrowsIsLoggedByItsClass() = runTest {
        // Not a SecurityException, the one the other links' tests throw, and
        // anonymous, so it is named in full.
        val thrown = object : IllegalStateException("not a device detail") {}
        var throws = 1
        ScriptedClose.onClose = { if (throws-- > 0) throw thrown }
        try {
            val link = Link()
            val reader = reader(link, setUp = ::setUpServiceMissingChar)
            reader.start()
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil { link.openCount >= 2 })
            assertTrue(thrown.javaClass.name, thrown.javaClass.name.startsWith("es.jjrh.bikeradar.EBikeStatusReaderLoopTest$"))
            assertEquals("log=$log", listOf("eBike status: GATT close threw ${thrown.javaClass.name}"), log.toList().filter { "close threw" in it })
            reader.shutdown()
        } finally {
            ScriptedClose.onClose = {}
        }
    }

    @Test
    @Config(shadows = [ConnectRefused::class])
    fun aConnectThatThrowsIsLoggedByItsClass() = runTest {
        val link = Link()
        val reader = reader(link, openGatt = ::connectGattLe)
        reader.start()
        val line = "eBike status: connectGatt threw SecurityException"
        assertTrue("log=$log", pumpUntil { logHas(line) })
        assertEquals("log=$log", listOf(line), log.toList().filter { "connectGatt" in it }.distinct())
        assertEquals(emptyList<String>(), nullConnectLogs())
        reader.shutdown()
    }

    private fun nullConnectLogs() = ShadowLog.getLogsForTag("BikeRadar.EBikeStatus").map { it.msg }.filter { it == "connectGatt returned null" }

    @Test
    @Config(shadows = [ThrowingGatt::class])
    fun aSubscribeThatThrowsIsLoggedByItsClass() = runTest {
        ThrowingGatt.calls = setOf(ThrowingGatt.Call.NOTIFY)
        try {
            val link = Link()
            val reader = reader(link)
            reader.start()
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            assertTrue("log=$log", pumpUntil { logHas("CCCD subscribe failed") })
            assertEquals("log=$log", listOf("eBike status: GATT notify enable threw SecurityException; op failed"), log.toList().filter { "threw" in it })
            reader.shutdown()
        } finally {
            ThrowingGatt.reset()
        }
    }

    // ── status characteristic absent short-circuits the attempt ─────────────────

    @Test fun missingStatusCharEndsAttempt() = runTest {
        val link = Link()
        val reader = reader(link, setUp = ::setUpServiceMissingChar)

        reader.start()
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)

        assertTrue(pumpUntil { logHas("status characteristic not found") })
        reader.shutdown()
    }

    @Test fun aDisconnectBeforeTheOpenerReturnsStillClosesTheGatt() = runTest {
        val link = Link()
        val opened = mutableListOf<BluetoothGatt>()
        val reader = reader(link, setUp = { g ->
            opened += g
            if (opened.size == 1) requireNotNull(link.cb).onConnectionStateChange(g, 133, BluetoothProfile.STATE_DISCONNECTED)
        })
        reader.start()
        assertTrue("log=$log", pumpUntil { link.openCount >= 2 })
        assertTrue("the first GATT must be closed", shadowOf(opened.first()).isClosed)
        reader.shutdown()
    }

    // ── a null GATT is retried by the reconnect loop ────────────────────────────

    @Test fun nullGattIsRetried() = runTest {
        val link = Link()
        val reader = reader(link, returnNull = true)

        reader.start()
        assertTrue("a null GATT must drive a reconnect attempt", pumpUntil { link.openCount >= 2 })
        assertTrue(nullConnectLogs().isNotEmpty())
        reader.shutdown()
    }

    // ── start() is idempotent while a loop is already running ────────────────────

    @Test fun startIsIdempotentWhileRunning() = runTest {
        // setUpNoDiscover answers no discovery and nothing drives STATE_CONNECTED,
        // so no request goes out and the first connectAndRun parks in
        // `discovery.await()`, which has no bound before a request
        // (`ServiceDiscoveryTest.aWaitBeforeAnyRequestHasNoBound`). openCount
        // therefore moves only when a start() call actually launches a loop,
        // which is exactly what the loopJob-guard controls. (Do NOT add a driver
        // or a bootstrap here: the point is a connection that stays parked so a
        // second openGatt can only come from a second loop.)
        val link = Link()
        val reader = reader(link, setUp = ::setUpNoDiscover)

        reader.start()
        runCurrent()
        assertEquals("the first start() opens exactly one connection", 1, link.openCount)

        reader.start() // guarded by loopJob != null
        runCurrent()
        assertEquals("a second start() while running must not open a second connection", 1, link.openCount)

        reader.shutdown()
    }

    // ── start() bails out on an unresolvable address without launching ──────────

    @Test fun startBailsOnBadAddress() = runTest {
        val link = Link()
        val reader = reader(link, readerMac = "not-a-valid-mac")

        reader.start()
        runCurrent()
        assertEquals("a bad address must not open any connection", 0, link.openCount)
        reader.shutdown()
    }

    // ── findBondedEBikeMac name matching ────────────────────────────────────────

    private fun bondedDevice(addr: String, name: String?): android.bluetooth.BluetoothDevice {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val dev = adapter.getRemoteDevice(addr)
        if (name != null) shadowOf(dev).setName(name)
        return dev
    }

    private fun setBonded(vararg devices: android.bluetooth.BluetoothDevice) {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(devices.toSet())
    }

    @Test fun findBondedEBikeMacMatchesSmartSystemAmongOthers() {
        val bike = bondedDevice("11:22:33:44:55:66", "smart system eBike")
        setBonded(bondedDevice("AA:00:00:00:00:01", "Pixel Buds"), bike)
        assertEquals("11:22:33:44:55:66", EBikeStatusReader.findBondedEBikeMac(app))
    }

    @Test fun findBondedEBikeMacMatchesEbikeSubstring() {
        setBonded(bondedDevice("11:22:33:44:55:77", "My eBike X"))
        assertEquals("11:22:33:44:55:77", EBikeStatusReader.findBondedEBikeMac(app))
    }

    @Test fun findBondedEBikeMacReturnsNullWhenNoMatchOrName() {
        // A non-matching device plus an unnamed one, whose null name never matches.
        setBonded(bondedDevice("AA:00:00:00:00:02", "Headphones"), bondedDevice("AA:00:00:00:00:03", null))
        assertNull(EBikeStatusReader.findBondedEBikeMac(app))
    }

    @Test fun findBondedEBikeMacReturnsNullWhenNoneBonded() {
        setBonded()
        assertNull(EBikeStatusReader.findBondedEBikeMac(app))
    }
}
