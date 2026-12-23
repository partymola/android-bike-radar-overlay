// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.job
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The data-flow watchdog: a silent stream, V2 or legacy, is torn down. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkWatchdogTest : RadarLinkHarness() {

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
}
