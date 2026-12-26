// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.os.Build
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarControlBridge
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.shadows.ShadowLog
import java.util.UUID

/** The reconnect loop: what ends an attempt, what a GATT call that throws
 *  leaves behind, and closing the client. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkConnectingTest : RadarLinkHarness() {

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

    /** The fifth wait of a loop that reaches nothing, the first that can pass
     *  8 s, with the radar off [offMs]. */
    private suspend fun TestScope.fifthWaitMs(p: Prefs, offMs: Long): Long {
        journalAt.clear()
        val gateway = FakeGateway().apply { state = RadarLinkState(radarOffSinceMs = 0L) }
        val controller = controller(Link(), prefs = p, gateway = gateway, returnNull = true, clock = { offMs })
        controller.start("TestRadar", mac)
        fun attempts() = journalAt.toList().filter { it.first == "radar connectGatt returned null" }.map { it.second }
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 60_000) { attempts().size == 6 })
        controller.forceReconnect()
        return attempts().let { it[5] - it[4] }
    }

    @Test fun theRetriesSlowOnceTheRadarHasBeenOffTheParkedTime() = runTest {
        val p = prefs()
        assertTrue("at 5 min", fifthWaitMs(p, 300_000L) in 6_400L..9_700L)
        assertTrue("past 5 min", fifthWaitMs(p, 300_001L) in 12_800L..19_300L)
        p.radarLongOfflineThresholdMinutes = 45
        assertTrue("at 45 min", fifthWaitMs(p, 2_700_000L) in 6_400L..9_700L)
        assertTrue("past 45 min", fifthWaitMs(p, 2_700_001L) in 12_800L..19_300L)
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

    // ── the low-power connection priority request ───────────────────────────────

    /** A GATT that answers no to every connection-priority request. */
    @Implements(BluetoothGatt::class)
    class PriorityRequestDeclined : ShadowBluetoothGatt() {
        @Implementation
        override fun requestConnectionPriority(connectionPriority: Int): Boolean = false
    }

    /** [logged] starts the line that shows the request ran. */
    private suspend fun TestScope.theV2LinkStaysUp(logged: String) {
        ShadowLog.clear()
        val gateway = FakeGateway()
        val link = Link()
        val controller = controller(link, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar V2 stream live") })
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })
        assertTrue(ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg.startsWith(logged) })
        assertEquals("connected", gateway.events.last())
        assertEquals(1, link.openCount)
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [PriorityRequestDeclined::class])
    fun aDeclinedPriorityRequestLeavesTheLinkUp() = runTest {
        theV2LinkStaysUp("requestConnectionPriority(LOW_POWER) returned false")
    }

    @Test
    @Config(shadows = [RadarLinkLegacyStreamTest.PriorityRequestRefused::class])
    fun aPriorityRequestThatThrowsLeavesTheLinkUp() = runTest {
        theV2LinkStaysUp("requestConnectionPriority threw")
    }

    // ── Android 12 and 12L ──────────────────────────────────────────────────────

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2])
    fun onAndroid12TheBatteryAndTheFramesArriveThroughTheOlderCallbacks() = runTest {
        val link = Link()
        val controller = controller(link)
        // The driver answers reads through the older callback here.
        startDriver(link, batteryByte = 0x50)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeRepliesTheOlderWay(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertEquals(80, BatteryStateBus.entries.value["testradar"]?.pct)

        notifyTheOlderWay(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(42))
        assertTrue("journal=$journal", pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 42 } })
        controller.forceReconnect()
    }

    /** A notification as Android 12 delivers it: the value on the
     *  characteristic, and the two-argument callback. */
    private fun notifyTheOlderWay(link: Link, svc: UUID, ch: UUID, hex: String) {
        val gatt = requireNotNull(link.gatt)
        val characteristic = gatt.getService(svc).getCharacteristic(ch)
        @Suppress("DEPRECATION")
        characteristic.setValue(hex.hexToBytes())
        @Suppress("DEPRECATION")
        requireNotNull(link.cb).onCharacteristicChanged(gatt, characteristic)
    }

    /** [feedHandshakeReplies], each through the two-argument callback. */
    private fun feedHandshakeRepliesTheOlderWay(link: Link) {
        listOf(
            "000600",
            "0001000000000000000004000040",
            "0001000000000000000016000000",
            "80000102030405060708090a0b0c0d0e0f1011121314",
        ).forEach { notifyTheOlderWay(link, Uuids.SVC_CONFIG, Uuids.HANDSHAKE_RX, it) }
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
}
