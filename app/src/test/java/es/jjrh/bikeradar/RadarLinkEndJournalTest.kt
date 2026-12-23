// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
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

/** What the journal and the gateway are told about a V2 stream: the gap before
 *  a link was lost, a missing bike speed, and unknown header bits. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkEndJournalTest : RadarLinkHarness() {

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
}
