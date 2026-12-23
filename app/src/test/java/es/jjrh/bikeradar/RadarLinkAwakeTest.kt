// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What keeps a sleeping phone from leaving a radar unconnected: the connect
 * wakelock, and a sighting ending the reconnect wait. A test's clock never
 * stops as a sleeping phone's does, so these pin when the lock is held and how
 * long the wait is, not a phone that sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkAwakeTest : RadarLinkHarness() {

    /** The connect wakelock, which Android lets go at the cap it was taken with. */
    private inner class Lock(private val scope: TestScope) {
        private val now get() = scope.testScheduler.currentTime
        private var until = 0L
        val held get() = now < until

        /** Each take, with its cap, and each release of a held lock, with its time. */
        val events = mutableListOf<Pair<String, Long>>()

        fun acquire(capMs: Long) {
            events += "taken for $capMs" to now
            until = now + capMs
        }

        fun release() {
            if (held) events += "released" to now
            until = 0L
        }
    }

    private fun TestScope.fakeRadar() = FakeRadar(backgroundScope, now = { testScheduler.currentTime })

    private fun TestScope.controller(fake: FakeRadar, lock: Lock, gateway: FakeGateway = FakeGateway(), prefs: Prefs = prefs()) = controller(
        Link(),
        prefs = prefs,
        gateway = gateway,
        clock = { 1_000L + testScheduler.currentTime },
        openGatt = { ctx, dev, _, cb, _ ->
            @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
            dev.connectGatt(ctx, false, cb).also { fake.attach(it) }
        },
        acquireConnectWakeLock = lock::acquire,
        releaseConnectWakeLock = lock::release,
    )

    private fun connectedAt() = writtenAt { it == "radar conn state status=0 newState=2" }

    /** A discovery that never answers holds the connection where it is. */
    private suspend fun TestScope.connecting(fake: FakeRadar, lock: Lock): RadarLinkController {
        fake.answersDiscovery = false
        val controller = controller(fake, lock)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("newState=2") })
        return controller
    }

    // ── the lock ────────────────────────────────────────────────────────────────

    @Test fun thePhoneIsKeptAwakeFromTheConnectionToTheFirstFrame() = runTest {
        val lock = Lock(this)
        val gateway = FakeGateway()
        val controller = controller(fakeRadar(), lock, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        pumpUntil(timeoutMs = 10_000) { false }
        val firstFrameAt = writtenAt { it == "radar V2 stream live" }
        assertTrue(firstFrameAt > connectedAt())
        assertEquals(listOf("taken for 240000" to connectedAt(), "released" to firstFrameAt), lock.events)
        controller.forceReconnect()
    }

    @Test fun aLegacyRadarsFirstFrameLetsThePhoneSleep() = runTest {
        val lock = Lock(this)
        val link = Link()
        val controller = controller(link, setUp = ::setUpLegacyOnlyRadar, acquireConnectWakeLock = lock::acquire, releaseConnectWakeLock = lock::release)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
        assertFalse("the first attempt has ended", lock.held)
        bootstrap(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertTrue(lock.held)
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02811800")
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream live") })
        assertFalse(lock.held)
        controller.forceReconnect()
    }

    @Test fun aHandshakeThatFailsKeepsThePhoneAwakeUntilTheQuickReconnect() = runTest {
        val fake = fakeRadar().apply { dropAfterReplies = 2 }
        val lock = Lock(this)
        val gateway = FakeGateway()
        val controller = controller(fake, lock, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        val connects = journalAt.toList().filter { it.first == "radar conn state status=0 newState=2" }.map { it.second }
        val reopenedAt = fake.connections.last().openedAt
        val heldMs = reopenedAt - connects.first()
        assertEquals(
            listOf(
                "taken for 240000" to connects[0],
                "released" to reopenedAt,
                "taken for ${240_000L - heldMs}" to connects[1],
                "released" to writtenAt { it == "radar V2 stream live" },
            ),
            lock.events,
        )
        controller.forceReconnect()
    }

    /** A radar that is on and whose every handshake the app gives up on. */
    private fun TestScope.neverSetUp(lock: Lock): RadarLinkController {
        val link = Link()
        val setUp: (BluetoothGatt) -> Unit = { g ->
            setUpServicesMissingTx(g)
            requireNotNull(link.cb).onConnectionStateChange(g, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        }
        return controller(
            link,
            setUp = setUp,
            clock = { 1_000L + testScheduler.currentTime },
            acquireConnectWakeLock = lock::acquire,
            releaseConnectWakeLock = lock::release,
        )
    }

    @Test fun aRadarThatFailsEveryHandshakeSpendsTheRationOnceAndIsStillTried() = runTest {
        val lock = Lock(this)
        val controller = neverSetUp(lock)
        val spent = "radar connect hold spent; the phone can sleep while the radar connects"
        controller.start("TestRadar", mac)
        pumpUntil(timeoutMs = 600_000) { false }
        assertFalse("events=${lock.events.takeLast(4)}", lock.held)
        assertEquals("one line for the spell", 1, journal.count { it == spent })
        // The holds run on from each other, so it runs out 4 minutes in.
        assertEquals(240_000L, writtenAt { it == spent })
        assertEquals(spent, LogRedaction.shareable(spent))
        val connects = journal.count { "newState=2" in it }
        assertTrue("$connects connections in 10 minutes", connects > 300)
        controller.forceReconnect()
    }

    @Test fun aConnectionReportedAgainWhileTheRadarStreamsTakesNothing() = runTest {
        val fake = fakeRadar()
        val lock = Lock(this)
        val gateway = FakeGateway()
        val controller = controller(fake, lock, gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        val conn = fake.connections.single()
        conn.app.onConnectionStateChange(conn.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertFalse("events=${lock.events}", lock.held)
        controller.forceReconnect()
    }

    @Test fun aConnectionReportedBeforeTheOpenerReturnsKeepsThePhoneAwake() = runTest {
        // As a binder thread can. No driver, so the setup's first read waits.
        val lock = Lock(this)
        val link = Link()
        val setUp: (BluetoothGatt) -> Unit = { g ->
            setUpRadarServices(g)
            requireNotNull(link.cb).onConnectionStateChange(g, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        }
        val controller = controller(link, setUp = setUp, acquireConnectWakeLock = lock::acquire, releaseConnectWakeLock = lock::release)
        controller.start("TestRadar", mac)
        delay(1_000)
        assertTrue("events=${lock.events}", lock.held)
        controller.forceReconnect()
        runCurrent()
        assertFalse(lock.held)
    }

    @Test fun aForcedReconnectBeforeTheQuickReconnectLetsThePhoneSleep() = runTest {
        val lock = Lock(this)
        val controller = neverSetUp(lock)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake aborted at tx-char-missing") })
        delay(1_000)
        assertTrue("events=${lock.events}", lock.held)
        controller.forceReconnect()
        runCurrent()
        assertFalse("events=${lock.events}", lock.held)
    }

    @Test fun aDiscoveryNeverAnsweredIsWaitedOutAwakeAndThenLetsThePhoneSleep() = runTest {
        val lock = Lock(this)
        val controller = connecting(fakeRadar(), lock)
        assertTrue(pumpUntil(timeoutMs = 90_000) { journalHas("radar services discovery not answered in 60000ms") })
        assertEquals(listOf("taken for 240000" to connectedAt(), "released" to connectedAt() + 60_000L), lock.events)
        controller.forceReconnect()
    }

    @Test fun aForcedReconnectWhileConnectingLetsThePhoneSleep() = runTest {
        // What Bluetooth going off calls. The old connection's callback can
        // still say connected after it.
        val fake = fakeRadar()
        val lock = Lock(this)
        val controller = connecting(fake, lock)
        assertTrue(lock.held)
        controller.forceReconnect()
        runCurrent()
        assertFalse("events=${lock.events}", lock.held)
        val old = fake.connections.single()
        old.app.onConnectionStateChange(old.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertFalse("a dead link took it, events=${lock.events}", lock.held)
    }

    @Test fun aPinMovedWhileConnectingLetsGoOfTheOldRadarsLock() = runTest {
        val fake = fakeRadar()
        val lock = Lock(this)
        val controller = connecting(fake, lock)
        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertFalse("events=${lock.events}", lock.held)
        assertTrue("journal=$journal", pumpUntil { journal.count { "newState=2" in it } == 2 })
        assertTrue("the pinned radar takes its own", lock.held)
        controller.forceReconnect()
        runCurrent()
        assertFalse(lock.held)
    }

    @Test fun theLockOutlastsTheSlowestConnectionThatStillStreams() = runTest {
        // Every step answered just inside its own limit, and the first frame
        // just before the watchdog would give up on it.
        val fake = fakeRadar().apply {
            discoveryAnswerDelayMs = 59_900L
            opAnswerDelayMs = 4_990L
            replyDelayMs = 790L
            silent = true
        }
        val lock = Lock(this)
        val gateway = FakeGateway()
        val controller = controller(fake, lock, gateway, prefs(radarLightAutoMode = true))
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 300_000) { journalHas("applied=true") })
        pumpUntil(timeoutMs = 4_500) { false }
        assertTrue("let go before the first frame, events=${lock.events}", lock.held)
        fake.silent = false
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        assertFalse(lock.held)
        // So that a step made shorter shows here, not only one made longer.
        val heldMs = lock.events.last().second - lock.events.first().second
        assertTrue("held $heldMs ms", heldMs in 190_000L..240_000L)
        controller.forceReconnect()
    }

    // ── a sighting during the reconnect wait ────────────────────────────────────

    /** Four failed connections in a row, so 100 ms into a wait of about 8 s. */
    private suspend fun TestScope.inALongWait(fake: FakeRadar, lock: Lock): RadarLinkController {
        fake.connectFailures = 1_000
        val controller = controller(fake, lock)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { fake.failedAt.size == 4 })
        delay(100)
        assertEquals(4, fake.connections.size)
        assertEquals("events=${lock.events}", 0, lock.events.size)
        return controller
    }

    private fun waitAfterFailure(fake: FakeRadar, n: Int) = fake.connections[n].openedAt - fake.failedAt[n - 1]

    @Test fun aSightingEndsTheWaitAtOnceAndLeavesTheBackoffAsItWas() = runTest {
        val fake = fakeRadar()
        val lock = Lock(this)
        val controller = inALongWait(fake, lock)
        val sightedAt = testScheduler.currentTime
        controller.start("TestRadar", mac, sighted = true)
        runCurrent()
        assertEquals("a connection must open at once", 5, fake.connections.size)
        assertEquals(sightedAt, fake.connections.last().openedAt)
        // Awake until the connection is asked for; waiting for the radar to
        // answer needs no lock.
        assertEquals(listOf("taken for 240000" to sightedAt, "released" to sightedAt), lock.events)

        assertTrue(pumpUntil { fake.connections.size == 6 })
        val wait = waitAfterFailure(fake, 5)
        assertTrue("the next wait was $wait ms", wait in 6_400L..9_600L)
        controller.forceReconnect()
    }

    @Test fun aPairingEndsTheWaitToo() = runTest {
        val fake = fakeRadar()
        val controller = inALongWait(fake, Lock(this))
        controller.start("TestRadar", mac, justPaired = true)
        runCurrent()
        assertEquals(5, fake.connections.size)
        controller.forceReconnect()
    }

    @Test fun aStartThatIsNeitherLeavesTheWaitAlone() = runTest {
        // The cache replay, which has heard nothing.
        val fake = fakeRadar()
        val lock = Lock(this)
        val controller = inALongWait(fake, lock)
        controller.start("TestRadar", mac)
        delay(1_000)
        assertEquals(4, fake.connections.size)
        assertFalse(lock.held)
        controller.forceReconnect()
    }

    @Test fun aRadarSightedAfterEveryFailureIsNotRetriedInATightLoop() = runTest {
        val fake = fakeRadar()
        val lock = Lock(this)
        val controller = inALongWait(fake, lock)
        val from = testScheduler.currentTime
        while (testScheduler.currentTime < from + 80_000L) {
            controller.start("TestRadar", mac, sighted = true)
            delay(10)
        }
        // At most one wait in 8 s is cut short: ten of them, beside the waits
        // of 6.4 s or more that run out, twelve at most, and the one under way.
        val opened = fake.connections.size - 4
        assertTrue("$opened connections in 80 s", opened in 2..23)
        controller.forceReconnect()
        runCurrent()
        assertFalse(lock.held)
    }

    @Test fun aSecondSightingEndsItsWaitEightSecondsAfterTheFirst() = runTest {
        val fake = fakeRadar().apply { answersDiscovery = false }
        val controller = inALongWait(fake, Lock(this))
        fake.connectFailures = 0
        val firstAt = testScheduler.currentTime
        controller.start("TestRadar", mac, sighted = true)
        // Down 3 s later, so its own wait, 6.4 s at the least, runs past the 8.
        delay(3_000)
        assertEquals(5, fake.connections.size)
        fake.drop(8)
        controller.start("TestRadar", mac, sighted = true)
        assertTrue(pumpUntil { fake.connections.size == 6 })
        assertEquals(8_000L, fake.connections.last().openedAt - firstAt)
        controller.forceReconnect()
    }

    @Test fun aForcedReconnectDuringASightedWaitLetsThePhoneSleep() = runTest {
        // The second sighting comes within 8 s of the first, so it is waited
        // out awake.
        val fake = fakeRadar()
        val lock = Lock(this)
        val controller = inALongWait(fake, lock)
        controller.start("TestRadar", mac, sighted = true)
        assertTrue(pumpUntil { fake.failedAt.size == 5 })
        controller.start("TestRadar", mac, sighted = true)
        delay(1_000)
        assertEquals("cut short twice in 8 s", 5, fake.connections.size)
        assertTrue("events=${lock.events}", lock.held)
        controller.forceReconnect()
        runCurrent()
        assertFalse("events=${lock.events}", lock.held)
    }

    @Test fun aSightingWhileTheConnectionIsAwaitedEndsTheWaitAfterItFails() = runTest {
        // The scan reports the radar once, so one heard too early to matter
        // must not be lost.
        val fake = fakeRadar().apply { connectFailures = 1 }
        val lock = Lock(this)
        val controller = controller(fake, lock)
        controller.start("TestRadar", mac)
        runCurrent()
        controller.start("TestRadar", mac, sighted = true)
        assertTrue(pumpUntil(timeoutMs = 700) { fake.connections.size == 2 })
        assertEquals(0L, waitAfterFailure(fake, 1))
        controller.forceReconnect()
    }

    @Test fun aSightingDuringTheStreamEndsTheWaitAfterIt() = runTest {
        // Switched off and on again before Android calls the old link dead.
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, Lock(this), gateway)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        delay(1_000)
        controller.start("TestRadar", mac, sighted = true)
        delay(1_000)
        fake.drop(8)
        runCurrent()
        assertEquals("a connection must open at once", 2, fake.connections.size)
        controller.forceReconnect()
    }

    @Test fun aSightingEndsTheWaitAfterARadarThatNeverStreamed() = runTest {
        val fake = fakeRadar().apply { silent = true }
        val controller = controller(fake, Lock(this))
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        controller.start("TestRadar", mac, sighted = true)
        delay(1_000)
        fake.drop(8)
        runCurrent()
        assertEquals("a connection must open at once", 2, fake.connections.size)
        controller.forceReconnect()
    }

    @Test fun aSightingFromBeforeTheRadarStreamedDoesNotShortenTheWaitAfterIt() = runTest {
        val fake = fakeRadar()
        val gateway = FakeGateway()
        val controller = controller(fake, Lock(this), gateway)
        controller.start("TestRadar", mac)
        runCurrent()
        controller.start("TestRadar", mac, sighted = true)
        assertTrue("journal=$journal", pumpUntil { gateway.connects == 1 })
        fake.drop(8)
        val droppedAt = requireNotNull(fake.connections.last().droppedAt)
        assertTrue(pumpUntil { fake.connections.size == 2 })
        val wait = fake.connections.last().openedAt - droppedAt
        assertTrue("the wait was $wait ms", wait in 800L..1_200L)
        controller.forceReconnect()
    }
}
