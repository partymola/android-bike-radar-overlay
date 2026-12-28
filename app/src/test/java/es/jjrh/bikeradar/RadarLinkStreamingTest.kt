// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import es.jjrh.bikeradar.ipc.RadarControlBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap

/** A link that is up: decoding, what it publishes, and when the radar counts
 *  as up. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkStreamingTest : RadarLinkHarness() {

    // ── happy path: connect -> handshake -> V2 decode + battery ─────────────────

    @Test fun connectsHandshakesAndDecodesV2() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val p = prefs()
        p.radarLinkProbe = null
        p.radarLateralOffsetCm = 15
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
        assertEquals("the car dead astern of a mount 15 cm right of centre", 0.15f, v.rangeXm, 0.001f)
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

    // ── what counts as a radar frame ────────────────────────────────────────────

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

    @Test fun aFrameReadLateMidStreamStillReachesTheBus() = runTest {
        // The 2 s limit on a waiting frame is for a radar not yet up.
        var heldMs = 0L
        val (link, controller) = streamingLink(RecordingHaClient(), prefs(), clock = { 1_000L + testScheduler.currentTime + heldMs })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(40))
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.any { it.distanceM == 40 } })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2FrameAt(30))
        heldMs = 60_000L
        assertTrue(pumpUntil(timeoutMs = 100) { RadarStateBus.state.value.vehicles.any { it.distanceM == 30 } })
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
}
