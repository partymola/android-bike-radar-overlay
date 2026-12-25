// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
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
import java.util.Collections

/** The legacy, range-only stream: when a radar may fall back to it, what it
 *  delivers, and remembering the radar as distance-only. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkLegacyStreamTest : RadarLinkHarness() {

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

    // ── the battery read failing to be recorded, or cut short ───────────────────

    /** Fails where the legacy battery reading is put against the radar's address. */
    private class UnwritableSlugs : java.util.concurrent.ConcurrentHashMap<String, String>() {
        override fun put(key: String, value: String): String? = throw IllegalStateException("refused")
    }

    @Test fun aFailureRecordingTheLegacyBatteryReadingLeavesTheStreamRunning() = runTest {
        ShadowLog.clear()
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadarWithBattery, macToSlug = UnwritableSlugs())
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertTrue(pumpUntil { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg.startsWith("legacy battery read failed") } })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } })
        // The job goes on to the request that follows the read.
        assertTrue(pumpUntil { shadowOf(requireNotNull(link.gatt)).connectionPriority == BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER })
        controller.forceReconnect()
    }

    @Test fun aForcedReconnectDuringTheLegacyBatteryReadAsksNothingMoreOfTheRadio() = runTest {
        ShadowLog.clear()
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadarWithBattery)
        startDriver(link, batteryByte = null)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        pumpUntil(timeoutMs = 100) { false }
        val gatt = requireNotNull(link.gatt)

        controller.forceReconnect()
        assertTrue(pumpUntil { shadowOf(gatt).isClosed })
        pumpUntil(timeoutMs = 100) { false }

        assertEquals(BluetoothGatt.CONNECTION_PRIORITY_BALANCED, shadowOf(gatt).connectionPriority)
        assertFalse(ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg.startsWith("legacy battery read failed") })
    }

    @Test fun anotherCharacteristicsNotificationIsNotReadAsALegacyFrame() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = ::setUpLegacyOnlyRadar)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })

        // Bytes that would decode as a target at 24 m on the legacy stream.
        requireNotNull(link.cb).onCharacteristicChanged(
            requireNotNull(link.gatt),
            char(Uuids.HANDSHAKE_RX, propNotify),
            "02811800".hexToBytes(),
        )
        pumpUntil(timeoutMs = 300) { false }
        assertTrue(RadarStateBus.state.value.vehicles.isEmpty())
        assertEquals(0, gateway.connects)
        assertFalse("journal=$journal", journalHas("radar legacy stream live"))

        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 24 } })
        controller.forceReconnect()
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
}
