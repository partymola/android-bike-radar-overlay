// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.os.Build
import es.jjrh.bikeradar.ipc.RadarControlBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Which radar the link is on: pins, guesses, pairings, and a lost bond. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkChoosingRadarTest : RadarLinkHarness() {

    // ── a pin moved while a link runs ───────────────────────────────────────────

    @Test fun aPinMovedWhileStreamingEndsTheOldLinkBeforeThePinnedOneOpens() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val root = Files.createTempDirectory("radar-capture-pin").toFile()
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val controller = controller(link, gateway = gateway, captureLog = capture)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journalHas("radar handshake complete") })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { gateway.connects == 1 })
        val oldGatt = requireNotNull(link.gatt)
        val oldCb = requireNotNull(link.cb)

        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))

        // Joined: the old link's teardown is done before the pinned one opens,
        // so it cannot mark the new radar down or take its tail-light handler.
        assertEquals(listOf("open", "connected", "disconnected"), gateway.events.toList())
        assertEquals(1, link.openCount)
        assertFalse(RadarControlBridge.available)
        assertTrue(journalHas("radar link moving to the pinned radar"))

        assertTrue(pumpUntil { link.openCount == 2 })
        assertEquals(pinnedMac, requireNotNull(link.gatt).device.address)
        assertTrue(journalHas("radar link start Pinned"))
        // A frame still arriving on the old link reaches nobody, the pinned
        // radar's capture included.
        oldCb.onCharacteristicChanged(oldGatt, oldGatt.getService(Uuids.SVC_RADAR).getCharacteristic(Uuids.RADAR_V2), v2FrameAt(42).hexToBytes())
        pumpUntil(timeoutMs = 300) { false }
        assertTrue(RadarStateBus.state.value.vehicles.isEmpty())

        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue("events=${gateway.events}", pumpUntil { gateway.connects == 2 })
        capture.flushNow()
        val pinned = File(root, CaptureLogManager.CAPTURE_DIR).listFiles { f -> f.name.endsWith(".log") }!!.single().readLines()
        val pinnedFrames = pinned.map { it.split(" ") }.filter { it.size == 3 && it[1] == "3204" }.map { it[2] }
        assertEquals("lines=$pinned", listOf(v2TargetFrame), pinnedFrames)
        assertEquals("the pinned radar's first frame is the last edge", "connected", gateway.events.last())
        // Each open names its own radar, so the pinned one starts its own
        // connecting stretch rather than inheriting the old one's.
        assertEquals(listOf(mac, pinnedMac), gateway.openMacs.toList())
        // The old link's disconnect, called back late, does not mark the
        // pinned radar down.
        oldCb.onConnectionStateChange(oldGatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        runCurrent()
        assertEquals("events=${gateway.events}", "connected", gateway.events.last())
        controller.forceReconnect()
    }

    @Test fun aSightingDuringTheCutStartsNothingBesideTheOldTeardown() = runTest {
        // The pinned radar's own sighting can land while the old loop is still
        // tearing down; a second loop then would race that teardown.
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        var startsDuringTeardown = -1
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            controller.start("Pinned", pinnedMac)
            startsDuringTeardown = journal.count { it == "radar link start Pinned" }
        }

        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))

        assertEquals("a start inside the old loop's teardown must wait", 0, startsDuringTeardown)
        assertEquals(1, journal.count { it == "radar link start Pinned" })
        controller.forceReconnect()
    }

    // ── a start while a cancelled loop still tears down ─────────────────────────

    /** Runs [body] with a controller on a real pool, as production's IO
     *  dispatcher is, and the old loop's teardown held at its first
     *  disconnect edge until [body] releases it. */
    private fun TestScope.withHeldTeardown(body: (RadarLinkController, Link, release: () -> Unit) -> Unit) {
        val pool = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
        val realPool = CoroutineScope(SupervisorJob() + pool)
        val release = CountDownLatch(1)
        try {
            val link = Link()
            val gateway = FakeGateway()
            // Discovery never completes, so the first loop parks until cancelled.
            val controller = controller(link, gateway = gateway, setUp = ::setUpNoDiscover, scope = realPool)
            controller.start("TestRadar", mac)
            assertTrue(waitReal(5_000) { link.cb != null })
            val held = CountDownLatch(1)
            gateway.onDisconnect = {
                gateway.onDisconnect = {}
                held.countDown()
                check(release.await(30, TimeUnit.SECONDS)) { "the held teardown was never released" }
            }
            controller.forceReconnect()
            assertTrue("the old loop's teardown must reach its disconnect edge", held.await(5, TimeUnit.SECONDS))
            body(controller, link) { release.countDown() }
        } finally {
            release.countDown()
            // Joined, so no loop's cleanup lands in the next test.
            runBlocking { withTimeout(10_000) { realPool.coroutineContext.job.cancelAndJoin() } }
            pool.close()
        }
    }

    @Test fun aStartDuringTheTeardownWaitsForIt() = runTest {
        withHeldTeardown { controller, link, release ->
            controller.start("TestRadar", mac)
            val openedBeside = waitReal(1_000) { link.openCount >= 2 }
            release()
            assertFalse("a second loop opened while the first was tearing down", openedBeside)
            assertTrue("the start is not dropped", waitReal(5_000) { link.openCount == 2 })
            waitReal(200) { false }
            assertEquals("the old teardown must not unname the new link", mac, controller.currentRadarMac)
        }
    }

    @Test fun aStartCancelledWhileItWaitsOpensNothing() = runTest {
        withHeldTeardown { controller, link, release ->
            controller.start("TestRadar", mac)
            // Long enough for it to be waiting on the lock, not cancelled
            // before it ever ran.
            waitReal(300) { false }
            controller.forceReconnect()
            controller.start("Pinned", pinnedMac)
            val openedBeside = waitReal(1_000) { link.openCount >= 2 }
            release()
            assertFalse("nothing may open while the first loop tears down", openedBeside)
            // The lock orders the opens, so the last start's open comes last.
            assertTrue(waitReal(5_000) { pinnedMac in link.openedMacs })
            assertEquals("the cancelled start must never open a link", listOf(mac, pinnedMac), link.openedMacs.toList())
        }
    }

    /** The second radar's light is set automatically, not to the mode pressed
     *  on the first. */
    private fun assertTheSecondSetIsAutomatic() {
        val sets = journal.toList().filter { Regex("radar light [A-Z]+ mode=.*").matches(it) }
        assertEquals("journal=$journal", 2, sets.size)
        assertTrue("journal=$journal", Regex("radar light (DAY|NIGHT) mode=(DAY|NIGHT)_FLASH applied=true").matches(sets.last()))
        assertEquals("journal=$journal", 1, journal.count { it == "radar light press forgotten: another radar" })
    }

    @Test fun theNewRadarsLightIsNotHeldByAPressOnTheOldOne() = runTest {
        // A press on the old radar's light is about that unit; carried over, it
        // would hold the pinned radar's auto-mode off.
        ShadowLog.clear()
        fun lightSets() = ShadowLog.getLogsForTag("BikeRadar.Radar").count { it.msg.startsWith("radar light ") && it.msg.contains(" applied=") }
        val link = Link()
        val controller = controller(link, prefs = prefs(radarLightAutoMode = true))
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("the first radar's light is set", pumpUntil { lightSets() == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline: slot 0
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff13") // the rider's press
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertTrue(pumpUntil { link.openCount == 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        assertTrue("the pinned radar's light must be set too", pumpUntil { lightSets() == 2 })
        assertTheSecondSetIsAutomatic()
        controller.forceReconnect()
    }

    @Test fun aStartForAPairedRadarEndsALinkToAnUnpairedOne() = runTest {
        // An address the paired list no longer holds never ends its own loop.
        // A press on its light is about that unit, so it does not carry over.
        ShadowLog.clear()
        fun lightSets() = ShadowLog.getLogsForTag("BikeRadar.Radar").count { it.msg.startsWith("radar light ") && it.msg.contains(" applied=") }
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, prefs = prefs(radarLightAutoMode = true), gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("the first radar's light is set", pumpUntil { lightSets() == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline: slot 0
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff13") // the rider's press
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
        assertTrue(pumpUntil { RadarStateBus.state.value.vehicles.isNotEmpty() })

        // Still listed, so it keeps its link.
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(1, link.openCount)
        assertFalse(journalHas("is not paired"))

        controller.start("Other", pinnedMac, setOf(pinnedMac))
        assertTrue(journalHas("radar link moving: the linked radar is not paired"))
        assertTrue("the old loop must end and the new one open", pumpUntil { link.openCount == 2 })
        assertEquals(pinnedMac, requireNotNull(link.gatt).device.address)
        assertEquals("the old teardown comes first", listOf("open", "connected", "disconnected"), gateway.events.toList().take(3))
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue(pumpUntil { journal.count { it == "radar handshake complete" } >= 2 })
        assertTrue("the new radar's light must be set too", pumpUntil { lightSets() == 2 })
        assertTheSecondSetIsAutomatic()
        controller.forceReconnect()
    }

    /** Whether another paired radar's start takes the link after [starts], each
     *  for [mac] with its guess. */
    private suspend fun TestScope.anotherTakesTheLinkAfter(vararg starts: Boolean): Boolean {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        starts.forEach { controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = it) }
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        pumpUntil(timeoutMs = 300) { false }
        controller.forceReconnect()
        assertEquals(mac, link.openedMacs.first())
        return pinnedMac in link.openedMacs
    }

    @Test fun aGuessGivesWayUntilItsRadarIsNamed() = runTest {
        assertTrue("nothing has seen it", anotherTakesTheLinkAfter(true))
        // The service's start with no sighting and its cache replay race.
        assertFalse("named after the guess", anotherTakesTheLinkAfter(true, false))
        assertFalse("named before it", anotherTakesTheLinkAfter(false, true))
        assertFalse("never a guess", anotherTakesTheLinkAfter(false))
    }

    @Test fun aGuessSightedDuringAPauseKeepsItsLinkFromALaterSighting() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = true)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.sightedWhilePaused(mac)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac), sighted = true)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf(mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    @Test fun aGuessNeverTakesAnotherLink() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = true)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac), guess = true)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf(mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    @Test fun aGuessOnAStalePairedListLeavesARunningLoopAlone() = runTest {
        // Its list was read before the running loop's radar was paired.
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), justPaired = true)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.start("Other", pinnedMac, setOf(pinnedMac), guess = true)
        pumpUntil(timeoutMs = 300) { false }
        assertEquals(listOf(mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    /** A guess past its handshake, with a first frame in if [streaming]. */
    private suspend fun TestScope.aGuessPastItsHandshake(streaming: Boolean): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(link)
        startDriver(link)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = true)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        if (streaming) {
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            assertTrue("journal=$journal", pumpUntil { journalHas("radar V2 stream live") })
        }
        return link to controller
    }

    @Test fun aGuessThatNeverStreamedGivesWayToASighting() = runTest {
        val (link, controller) = aGuessPastItsHandshake(streaming = false)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        assertTrue("journal=$journal", pumpUntil { pinnedMac in link.openedMacs })
        controller.forceReconnect()
    }

    @Test fun aGuessThatStreamedKeepsItsLinkFromASightingAfterADropToo() = runTest {
        val (link, controller) = aGuessPastItsHandshake(streaming = true)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        requireNotNull(link.cb).onConnectionStateChange(requireNotNull(link.gatt), 147, BluetoothProfile.STATE_DISCONNECTED)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac))
        assertTrue(pumpUntil { link.openCount >= 2 })
        assertEquals(setOf(mac), link.openedMacs.toSet())
        controller.forceReconnect()
    }

    @Test fun aGuessThatStreamedGivesWayToAPairing() = runTest {
        // A spare left switched on at home, while the bike's radar is paired again.
        val (link, controller) = aGuessPastItsHandshake(streaming = true)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac), justPaired = true)
        assertTrue("journal=$journal", pumpUntil { pinnedMac in link.openedMacs })
        controller.forceReconnect()
    }

    @Test fun aPinTheLinkAlreadyHasOrCannotSeeLeavesTheLinkAlone() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })

        // The linked radar in another case, and a pin a failed bonded read
        // cannot confirm: neither may cut a radar that is covering the rider.
        controller.pinAndFollow("TestRadar", mac.lowercase(), setOf(mac))
        controller.pinAndFollow("Pinned", pinnedMac, emptySet())

        assertTrue(controller.isActive())
        assertEquals(1, link.openCount)
        assertFalse(gateway.events.contains("disconnected"))
        assertFalse(journalHas("moving to the pinned radar"))

        // A link that has ended is not moved: the service starts the pinned one
        // (`BikeRadarServiceRadarPinTest.aPinSetWhileNoLinkRunsStartsALinkToIt`).
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertFalse(controller.isActive())
        assertFalse(journalHas("radar link start Pinned"))
    }

    /** A follow carrying [pinnedMac] arrives with the link on [mac], both
     *  paired, and [storedPin] the rider's pin by then. */
    private suspend fun TestScope.aLateFollowLeavesTheLinkAlone(storedPin: String?) {
        val link = Link()
        val gateway = FakeGateway()
        val p = prefs().apply { radarMac = storedPin }
        val controller = controller(link, prefs = p, gateway = gateway)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })

        controller.followPin("Pinned", pinnedMac, setOf(mac, pinnedMac))
        pumpUntil(timeoutMs = 300) { false }

        assertTrue(controller.isActive())
        assertEquals("journal=$journal", listOf(mac), link.openedMacs.toList())
        assertFalse("events=${gateway.events}", gateway.events.contains("disconnected"))
        assertFalse("journal=$journal", journalHas("moving to the pinned radar"))
        controller.forceReconnect()
    }

    @Test fun aFollowOfAPinTheRiderHasSinceChangedLeavesTheLinkAlone() = runTest {
        aLateFollowLeavesTheLinkAlone(storedPin = mac)
    }

    @Test fun aFollowOfAPinSinceClearedLeavesTheLinkAlone() = runTest {
        aLateFollowLeavesTheLinkAlone(storedPin = null)
    }

    @Test fun aPinStoredAgainInAnotherCaseIsStillFollowed() = runTest {
        val link = Link()
        val p = prefs().apply { radarMac = mac.lowercase() }
        val controller = controller(link, prefs = p)
        startDriver(link)
        controller.start("Other", pinnedMac)
        assertTrue(pumpUntil { link.cb != null })

        controller.followPin("TestRadar", mac, setOf(mac, pinnedMac))

        assertTrue(pumpUntil { link.openCount == 2 })
        assertEquals(listOf(pinnedMac, mac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    /**
     * Losing the bond and re-pairing must leave the link startable again.
     *
     * The deadlock this pins: bond loss cleared the MAC the receiver matches
     * on, so the BOND_BONDED branch that lifts the bond-lost flag could never
     * run, and start() refuses while that flag is set. The rider re-paired,
     * which is what the app's own notification tells them to do, and the link
     * stayed dead until the service was destroyed - no radar, no alerts.
     */
    @Test
    fun rePairingAfterBondLossIsRecognised() = runTest {
        val controller = controller(Link())
        controller.registerBondReceiver()
        // Arms the bond watch. The connection attempt itself is irrelevant.
        controller.start("TestRadar", mac)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        assertTrue(
            "bond loss should stop the reconnect loop",
            journal.any { it.contains("bond removed") },
        )

        sendBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        assertTrue(
            "re-pairing must lift the bond-lost gate",
            journal.any { it.contains("re-paired") },
        )
    }

    /**
     * A re-pair the BOND_BONDED broadcast cannot report must still lift the
     * gate, because the adapter is asked directly.
     *
     * Two ordinary situations produce no usable broadcast: the rider owns a
     * second radar whose sighting moves the bond watch on, and a re-pair that
     * lands on a different address. Both leave the watch pointing somewhere
     * other than the radar being re-paired, so the receiver's match fails and
     * the flag stays set for the life of the process. This drives the first:
     * a second radar takes the watch, then the original is re-paired with no
     * broadcast that can match it.
     */
    @Test
    fun aRePairNoBroadcastCanReportStillLiftsTheGate() = runTest {
        val otherRadar = "11:22:33:44:55:66"
        val controller = controller(Link())
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        assertTrue(
            "bond loss should stop the reconnect loop",
            journal.any { it.contains("bond removed") },
        )

        // A sighting of the rider's other radar takes the bond watch. It is
        // unbonded, so the gate holds and nothing is now watching `mac`.
        controller.start("TestRadar", otherRadar)
        assertFalse(
            "an unbonded radar must not lift the gate",
            controller.isActive(),
        )
        assertTrue(
            "the refusal must say it was the bond gate, not merely fail to start",
            journal.any { it.contains("start refused: bond lost") },
        )

        // The rider re-pairs the original radar in system Bluetooth settings.
        setBonded(mac)
        controller.start("TestRadar", mac)
        assertTrue(
            "a radar the adapter reports as bonded must be startable again",
            controller.isActive(),
        )
        assertTrue(
            "the journal must distinguish the adapter lift from a broadcast one",
            journal.any { it.contains("radar re-paired (adapter)") },
        )
        controller.forceReconnect()
    }

    /**
     * Recovering the link must also retract the notification that told the
     * rider to re-pair.
     *
     * Before the gate could actually lift this rarely happened, so the
     * notification outliving it went unnoticed. Now that a re-pair recovers,
     * a stale high-priority "re-pair your radar" would sit in the shade for
     * the rest of the process while the link runs and alerts fire.
     */
    @Test
    fun recoveringTheLinkRetractsTheRePairNotification() = runTest {
        val controller = controller(Link())
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        assertTrue(
            "bond loss should post the re-pair notification",
            shadowOf(nm).allNotifications.isNotEmpty(),
        )

        sendBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        assertTrue(
            "re-pairing must clear the re-pair notification",
            shadowOf(nm).allNotifications.isEmpty(),
        )
    }

    private fun notificationsShown() = shadowOf(app.getSystemService(android.app.NotificationManager::class.java)).allNotifications.size

    /** The linked radar unpaired, then another one started, as a [guess] or
     *  from its sighting, on [setUp]'s service table. */
    private suspend fun TestScope.aStartAfterABondLoss(setUp: (BluetoothGatt) -> Unit, guess: Boolean = true): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(link, setUp = setUp)
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)
        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        assertEquals("bond loss should post the re-pair notification", 1, notificationsShown())
        setBonded(pinnedMac)
        controller.start("Other", pinnedMac, setOf(pinnedMac), guess = guess)
        startDriver(link)
        assertTrue(pumpUntil { pinnedMac in link.openedMacs })
        assertEquals("only awaited, so the notice stays", 1, notificationsShown())
        bootstrap(link)
        return link to controller
    }

    private suspend fun TestScope.theRePairNoticeStaysUntilTheHandshake(guess: Boolean) {
        val (link, controller) = aStartAfterABondLoss(::setUpRadarServices, guess)
        assertEquals(1, notificationsShown())
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        assertEquals("a finished handshake must take it down", 0, notificationsShown())
        controller.forceReconnect()
    }

    @Test
    fun theRePairNoticeOutlivesAGuess() = runTest { theRePairNoticeStaysUntilTheHandshake(guess = true) }

    @Test
    fun theRePairNoticeOutlivesASighting() = runTest { theRePairNoticeStaysUntilTheHandshake(guess = false) }

    @Test
    fun theRePairNoticeGoesOnceALegacyRadarStreams() = runTest {
        val (link, controller) = aStartAfterABondLoss(::setUpLegacyOnlyRadar)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream subscribe ok=true") })
        assertEquals("an acknowledged subscribe is not data", 1, notificationsShown())
        notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V1, "02")
        assertTrue("journal=$journal", pumpUntil { journalHas("radar legacy stream live") })
        assertEquals(0, notificationsShown())
        controller.forceReconnect()
    }

    /**
     * The Bluetooth app, not the system uid, sends BOND_STATE_CHANGED, and a
     * NOT_EXPORTED receiver never receives it. Robolectric delivers whatever
     * the flag, so every bond test above passes either way; only the flag
     * itself can be pinned.
     */
    @Test
    fun theBondReceiverIsExportedSoTheBluetoothAppCanReachIt() = runTest {
        controller(Link()).registerBondReceiver()
        val bond = shadowOf(app).registeredReceivers.single {
            it.intentFilter.hasAction(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        assertEquals(android.content.Context.RECEIVER_EXPORTED, bond.flags and android.content.Context.RECEIVER_EXPORTED)
        assertEquals(0, bond.flags and android.content.Context.RECEIVER_NOT_EXPORTED)
    }

    // ── the pairing lost while the loop is running ──────────────────────────────

    @Test
    fun aPairingLostAsAnAttemptEndsStopsTheLoopAndARePairBringsTheLinkBack() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = ::setUpServicesMissingTx)
        controller.registerBondReceiver()
        startDriver(link)
        // The radar is unpaired during the first attempt's own teardown, so the
        // cancel lands before the loop reaches its next suspension, the
        // reconnect wait.
        gateway.onDisconnect = {
            gateway.onDisconnect = {}
            sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        }
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar bond removed") && !controller.isActive() })
        assertTrue("journal=$journal", journalHas("radar bond removed; reconnect loop stopped"))
        assertEquals(
            "no reconnect is announced; journal=$journal",
            emptyList<String>(),
            journal.toList().filter { it.startsWith("radar reconnect in ") },
        )
        pumpUntil(timeoutMs = 10_000) { false }
        assertEquals(1, link.openCount)

        sendBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { link.openCount == 2 })
        controller.forceReconnect()
    }

    @Test
    fun aPairingLostAsTheReconnectWaitEndsOpensNoFurtherConnection() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, returnNull = true)
        controller.registerBondReceiver()
        gateway.onSnapshot = {
            gateway.onSnapshot = {}
            sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)
        }
        controller.start("TestRadar", mac)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar bond removed") })
        pumpUntil(timeoutMs = 10_000) { false }
        // The wait is jittered, so its length is read from the line announcing it.
        val announced = journal.toList().single { it.startsWith("radar reconnect in ") }
        val delayMs = requireNotNull(Regex("""in (\d+)ms""").find(announced)).groupValues[1].toLong()
        val waitedMs = writtenAt { it.startsWith("radar bond removed") } - writtenAt { it == announced }
        assertTrue("the pairing is lost once the wait is over; journal=$journalAt", waitedMs >= delayMs)
        assertEquals("an unpaired radar is not tried again; journal=$journal", 1, link.openCount)
        assertFalse(controller.isActive())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.S_V2])
    fun onAndroid12UnpairingTheRadarStillStopsTheLink() = runTest {
        val link = Link()
        val gateway = FakeGateway()
        val controller = controller(link, gateway = gateway, setUp = ::setUpNoDiscover)
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.openCount == 1 })

        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)

        assertTrue("journal=$journal", journalHas("radar bond removed; reconnect loop stopped"))
        assertTrue("journal=$journal", pumpUntil { !controller.isActive() })
        // Within a second, well before discovery's own bound would close it.
        assertTrue("the link's GATT is closed", pumpUntil(timeoutMs = 1_000) { shadowOf(requireNotNull(link.gatt)).isClosed })
        assertEquals("disconnected", gateway.events.last())
        assertEquals("the re-pair notice", 1, notificationsShown())
    }

    // ── following a pin that does not complete ──────────────────────────────────

    @Test
    fun aFollowCancelledWhileTheOldLinkEndsDoesNotBlockLaterStarts() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.openCount == 1 })
        // Undispatched, so it is waiting for the old loop when it is cancelled.
        val follow = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        }
        follow.cancel()
        assertTrue(pumpUntil { follow.isCompleted && !controller.isActive() })
        assertFalse("journal=$journal", journalHas("radar link start Pinned"))

        controller.start("Pinned", pinnedMac)
        assertTrue("the next start must open; journal=$journal", pumpUntil { link.openCount == 2 })
        assertEquals(listOf(mac, pinnedMac), link.openedMacs.toList())
        controller.forceReconnect()
    }

    // ── a sighting of another radar during a pause ──────────────────────────────

    @Test
    fun anotherRadarSightedDuringAPauseDoesNotNameAGuess() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", mac, setOf(mac, pinnedMac), guess = true)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.sightedWhilePaused(pinnedMac)
        controller.start("Other", pinnedMac, setOf(mac, pinnedMac), sighted = true)
        assertTrue("the guess gives way; journal=$journal", pumpUntil { pinnedMac in link.openedMacs })
        controller.forceReconnect()
    }

    // ── an address the adapter cannot look up ───────────────────────────────────

    @Test
    fun anAddressTheAdapterCannotLookUpEndsTheLoopWithoutACrash() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.start("TestRadar", "not an address")
        assertTrue(pumpUntil { !controller.isActive() })
        assertEquals(0, link.openCount)
        assertEquals(null, controller.currentRadarMac)

        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.openCount == 1 })
        controller.forceReconnect()
    }

    @Test
    fun aStartAfterABondLossForAnAddressThatCannotBeLookedUpIsRefused() = runTest {
        val link = Link()
        val controller = controller(link, setUp = ::setUpNoDiscover)
        controller.registerBondReceiver()
        controller.start("TestRadar", mac)
        sendBondState(android.bluetooth.BluetoothDevice.BOND_NONE)

        controller.start("TestRadar", "not an address")

        assertTrue("journal=$journal", journalHas("radar link start refused: bond lost"))
        assertFalse(controller.isActive())
    }

    private fun setBonded(address: String) {
        val device = (
            app.getSystemService(android.content.Context.BLUETOOTH_SERVICE)
                as android.bluetooth.BluetoothManager
            ).adapter.getRemoteDevice(address)
        shadowOf(device).setBondState(android.bluetooth.BluetoothDevice.BOND_BONDED)
    }

    private fun sendBondState(state: Int) {
        val device = (
            app.getSystemService(android.content.Context.BLUETOOTH_SERVICE)
                as android.bluetooth.BluetoothManager
            ).adapter.getRemoteDevice(mac)
        val intent = android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(android.bluetooth.BluetoothDevice.EXTRA_BOND_STATE, state)
        app.sendBroadcast(intent)
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }
}
