// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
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
import org.robolectric.shadows.ShadowLog

/** The tail light's auto-mode: what is journalled, the rider's button press,
 *  a granted app's writes, and a set the link's end cuts short. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkTailLightAutoModeTest : RadarLinkTailLightHarness() {

    /** Noon UTC on midsummer's day: a wall clock hours from the London
     *  fallback's sunrise and sunset, so no light switch falls inside a test. */
    private val midday = 1_782_043_200_000L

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
        assertFalse("journal=$journal", journalHas("radar light HELD"))

        // Back inside the hold's time limit, so the press still holds and its
        // mode is set.
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        assertTrue(pumpUntil { link.openCount >= 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 2 })
        assertEquals("journal=$journal", heldSetLine("SOLID"), autoLightLines().last())
        assertFalse("journal=$journal", journalHas(heldLine))
        controller.forceReconnect()
    }

    @Test fun aPressHoldsAcrossARestartOfTheSameLink() = runTest {
        // A fresh loop for the same radar keeps the press inside the hold's
        // time limit.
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
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 2 })
        assertEquals("journal=$journal", heldSetLine("SOLID"), autoLightLines().last())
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
        val controller = aPressThenAFailedAttemptAt(301_000L)
        assertEquals("journal=$journal", 2, autoLightLines().size)
        assertTrue("journal=$journal", autoLightLine(applied = true).matches(autoLightLines().last()))
        controller.forceReconnect()
    }

    @Test fun aPressHoldsAcrossAFailedAttemptInsideItsTimeLimit() = runTest {
        val controller = aPressThenAFailedAttemptAt(300_999L)
        assertEquals("journal=$journal", 2, autoLightLines().size)
        assertEquals("journal=$journal", heldSetLine("DAY_FLASH"), autoLightLines().last())
        controller.forceReconnect()
    }

    @Test fun aPressAfterAnEarlierLongDropHoldsAcrossAShortOne() = runTest {
        // Down 400 s before the press and 1 s after it.
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val controller = controller(link, prefs = autoLightPrefs(), clock = { clockMs.get() }, wallClock = { midday })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { autoLightLines().size == 1 })

        reconnect(link) { clockMs.set(401_000L) }
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 2 })
        aPressIsSeen(link)

        reconnect(link) { clockMs.set(402_000L) }
        assertTrue("journal=$journal", pumpUntil { journal.count { it == "radar handshake complete" } == 3 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("journal=$journal", 3, autoLightLines().size)
        assertEquals("journal=$journal", heldSetLine("DAY_FLASH"), autoLightLines().last())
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
}
