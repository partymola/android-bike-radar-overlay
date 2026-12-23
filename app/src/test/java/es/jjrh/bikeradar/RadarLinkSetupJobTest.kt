// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothProfile
import es.jjrh.bikeradar.ipc.RadarControlBridge
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The connect-time setup job: it runs beside the decode loop, the watchdog
 *  counts from its end, and what it subscribes and writes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkSetupJobTest : RadarLinkTailLightHarness() {

    private fun subscribes() = gattOps.toList().filter { it == "cccd 2f14" || it == "cccd 2f12" }

    // ── the watchdog counts from the end of the setup job ───────────────────────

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
}
