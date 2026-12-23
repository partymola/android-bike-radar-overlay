// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/** Service discovery, the handshake that follows it, and the probe recorded of
 *  where a link stopped. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkDiscoveryHandshakeTest : RadarLinkHarness() {

    // ── services-discovery failure short-circuits the attempt ───────────────────

    @Test fun serviceDiscoveryFailureEndsAttempt() = runTest {
        val link = Link()
        val p = prefs()
        // Seeded with a previous attempt's answer, because that is the defect:
        // an exit that records nothing leaves the slot naming a stopping point
        // this attempt never reached, and a bundle then misdates the failure.
        p.radarLinkProbe = LinkProbe.render(1_000L, LinkProbe.format(emptyList(), "handshake-ok"))
        val controller = controller(link, prefs = p, setUp = ::setUpNoDiscover)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        // No connection-state drive (which would re-run discoverServices and
        // auto-succeed); inject a FAILURE discovery directly.
        requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_FAILURE)

        assertTrue(
            "a failed discovery must be journalled and end the attempt",
            pumpUntil { journalHas("radar services discovery failed") },
        )
        assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=discovery-failed") == true })
        val probe = requireNotNull(p.radarLinkProbe)
        assertFalse("the previous answer must not survive, got: $probe", probe.contains("handshake-ok"))
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryRequestTheStackRefusesEndsTheAttemptAtOnce() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.REFUSED
        try {
            val link = Link()
            val p = prefs()
            val controller = controller(link, prefs = p, setUp = ::setUpNoDiscover)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            val connectedAt = testScheduler.currentTime
            bootstrap(link)
            runCurrent()
            assertEquals("journal=$journalAt", listOf("radar services discovery failed" to connectedAt), journalAt.toList().filter { it.first == "radar services discovery failed" })
            assertTrue(pumpUntil { p.radarLinkProbe?.endsWith(" out=discovery-failed") == true })
            assertBacksOff()
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryRequestThatThrowsEndsTheAttemptAtOnce() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.THROWS
        ScriptedDiscovery.exception = { IllegalStateException("binder gone") }
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            val connectedAt = testScheduler.currentTime
            // Android drops a throw from a callback, which runCatching stands in for.
            runCatching { bootstrap(link) }
            runCurrent()
            assertEquals("journal=$journalAt", listOf("radar services discovery failed" to connectedAt), journalAt.toList().filter { it.first == "radar services discovery failed" })
            assertBacksOff()
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.reset()
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun aDiscoveryAnsweredFiveSecondsAfterTheRequestStillLinks() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val gateway = FakeGateway()
            // The full table, with the answer to filling it dropped, so the
            // link's own request is answered only by the test.
            val setUp: (BluetoothGatt) -> Unit = { g ->
                val cb = shadowOf(g).gattCallback
                shadowOf(g).setGattCallback(object : BluetoothGattCallback() {})
                ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
                setUpRadarServices(g)
                ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
                shadowOf(g).setGattCallback(cb)
            }
            val controller = controller(link, gateway = gateway, setUp = setUp)
            startDriver(link)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            bootstrap(link)
            runCurrent()
            testScheduler.advanceTimeBy(5_000)
            runCurrent()
            assertEquals("events=${gateway.events}", 0, gateway.opens)
            requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS)
            feedHandshakeReplies(link)
            assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
            assertEquals("events=${gateway.events}", 1, gateway.opens)
            assertEquals(1, link.openCount)
            assertFalse("journal=$journal", journalHas("radar services discovery"))
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test
    @Config(shadows = [ScriptedDiscovery::class])
    fun theDiscoveryAfterACacheRefreshGetsABoundOfItsOwn() = runTest {
        // The first discovery is answered 50 s in with no radar service, so
        // the link clears the cache and asks again; that request goes
        // unanswered.
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        try {
            val link = Link()
            val controller = controller(link, setUp = ::setUpNoDiscover)
            controller.start("TestRadar", mac)
            assertTrue(pumpUntil { link.cb != null })
            val connectedAt = testScheduler.currentTime
            bootstrap(link)
            runCurrent()
            testScheduler.advanceTimeBy(50_000)
            runCurrent()
            requireNotNull(link.cb).onServicesDiscovered(requireNotNull(link.gatt), BluetoothGatt.GATT_SUCCESS)
            runCurrent()
            testScheduler.advanceTimeBy(59_999)
            runCurrent()
            assertFalse("journal=$journal", journalHas("radar services discovery not answered"))
            testScheduler.advanceTimeBy(1)
            runCurrent()
            assertEquals(
                "journal=$journalAt",
                listOf("radar services discovery not answered in 60000ms" to connectedAt + 110_000L),
                journalAt.toList().filter { it.first.startsWith("radar services discovery") },
            )
            controller.forceReconnect()
        } finally {
            ScriptedDiscovery.mode = ScriptedDiscovery.Mode.ANSWERED
        }
    }

    @Test fun aLinkWaitingForItsConnectionHasNoDiscoveryBound() = runTest {
        // autoConnect: the radar may not come into range for a long time.
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        testScheduler.advanceTimeBy(600_000)
        runCurrent()
        assertEquals("journal=$journal", 1, link.openCount)
        assertFalse("journal=$journal", journalHas("radar services discovery"))
        assertTrue(controller.isActive())
        controller.forceReconnect()
    }

    // ── handshake abort takes the quick-reconnect branch ────────────────────────

    @Test fun handshakeAbortTakesQuickReconnect() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpServicesMissingTx)
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)

        assertTrue(
            "a missing handshake TX char must abort into the quick-reconnect branch, naming the step",
            pumpUntil { journalHas("radar handshake aborted at tx-char-missing (quick reconnect)") },
        )
        controller.forceReconnect()
    }

    /**
     * A radar that never reaches the decode loop opens no capture log, so the
     * probe in prefs is the only place a rider's diagnostic bundle can carry
     * what the device exposed and where the handshake stopped.
     */
    @Test fun handshakeAbortRecordsTheDiscoveredTableAndTheStoppingPoint() = runTest {
        val link = Link()
        val p = prefs()
        p.radarLinkProbe = null
        // Wall clock under the test's control, so the anti-rewrite assertion
        // below fails on a real rewrite instead of depending on two attempts
        // landing in different milliseconds.
        var wall = 1_786_034_957_178L
        val controller = controller(
            link,
            prefs = p,
            wallClock = { wall },
            setUp = ::setUpServicesMissingTx,
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { p.radarLinkProbe != null })

        // The stamp is the wall clock, not a placeholder: the maintainer reads
        // it as "failing this way since".
        assertEquals(
            "since=1786034957178 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )

        // The abort loop retries with the same answer. Rewriting the pref each
        // time would churn SharedPreferences and fan out its change listener
        // for the whole ride, and would move the stamp so a bug report could
        // never show how long it has been failing. Moving the clock first means
        // a rewrite is visible rather than merely possible.
        wall += 60_000L
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })
        assertEquals(
            "the unchanged result must not be rewritten",
            "since=1786034957178 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )
        controller.forceReconnect()
    }

    /**
     * A link that stops at a different step on alternating attempts keeps each
     * answer's OWN first-seen stamp. A single last-answer slot differs from the
     * previous answer every time, so it would rewrite every attempt and restamp
     * on every flip - and a flapping link is exactly the case the stamp is for.
     */
    @Test fun anAlternatingAbortKeepsEachAnswersOwnFirstSeenStamp() = runTest {
        val link = Link()
        val p = prefs()
        p.radarLinkProbe = null
        var wall = 1_000L
        // Odd attempts miss the TX characteristic; even attempts present the
        // full radar table, so the two answers alternate.
        val controller = controller(
            link,
            prefs = p,
            wallClock = { wall },
            setUp = { g -> if (link.openCount % 2 == 1) setUpServicesMissingTx(g) else setUpRadarServices(g) },
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue(pumpUntil { p.radarLinkProbe != null })
        val firstAnswer = p.radarLinkProbe
        assertEquals("since=1000 svc=2800[2811] out=tx-char-missing", firstAnswer)

        // Second attempt: a different answer, so a new stamp is correct.
        wall = 2_000L
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertTrue(pumpUntil { p.radarLinkProbe != firstAnswer })
        val secondAnswer = p.radarLinkProbe
        assertTrue(
            "the second answer takes its own stamp: $secondAnswer",
            secondAnswer!!.startsWith("since=2000 "),
        )

        // Third attempt returns to the FIRST answer. Its stamp must be the
        // original one, not the clock as it now reads.
        wall = 9_000L
        assertTrue(pumpUntil { link.openCount >= 3 })
        assertTrue(pumpUntil { p.radarLinkProbe == firstAnswer })
        assertEquals(
            "returning to an answer must restore its first-seen stamp, not restamp it",
            "since=1000 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )
        controller.forceReconnect()
    }

    /**
     * A stored answer seeds the debounce, so a restart does not rewrite an
     * unchanged result with a fresh stamp. Without it the field means "first
     * seen since the last reboot", and a radar failing the same way for weeks
     * reports seconds.
     */
    @Test fun aStoredProbeSurvivesARestartWithItsOriginalStamp() = runTest {
        val link = Link()
        val p = prefs()
        // As a previous process left it.
        p.radarLinkProbe = "since=1000 svc=2800[2811] out=tx-char-missing"
        val controller = controller(
            link,
            prefs = p,
            wallClock = { 9_999_999L },
            setUp = ::setUpServicesMissingTx,
        )
        startDriver(link)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        assertTrue("expected a second attempt", pumpUntil { link.openCount >= 2 })

        assertEquals(
            "a restart must not restamp an answer that has not changed",
            "since=1000 svc=2800[2811] out=tx-char-missing",
            p.radarLinkProbe,
        )
        controller.forceReconnect()
    }
}
