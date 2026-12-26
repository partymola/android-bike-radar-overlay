// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattService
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
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** The mode the rider picked with the light's button, set again when the radar
 *  is back within the press's time limit. The radar here comes back in its
 *  first mode, Night flash. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkTailLightHoldTest : RadarLinkTailLightHarness() {

    /** Noon UTC on midsummer's day: day by the London fallback, with no switch
     *  inside a test. */
    private val midday = 1_782_043_200_000L

    private val nightFlash = "light 06090114"
    private val dayFlash = "light 06090113"
    private val peloton = "light 06090112"

    /** The day mode of [autoLightPrefs]. */
    private val automatic = "light 06090111"

    private val slotChanged = "radar light slot changed on the radar: auto-mode holds off"

    private val subscribeFailed = "radar light state subscribe failed"

    private fun forgotten(why: String) = "radar light press forgotten: $why"

    private fun lightLines() = journal.toList().filter { it.startsWith("radar light ") }

    /** A link past its first automatic set, with [setUp] answering for a
     *  connection, counted from 1, or null for the radar that takes every
     *  write. The light-state subscribe of connection [silentSubscribeOn] goes
     *  unanswered. */
    private suspend fun TestScope.aSetLight(
        prefs: Prefs = autoLightPrefs(),
        clockMs: AtomicLong = AtomicLong(1_000L),
        gateway: FakeGateway = FakeGateway(),
        wallClock: () -> Long = { midday },
        captureLog: CaptureLogManager = CaptureLogManager(externalFilesDir = { null }, captureLoggingEnabled = { false }),
        silentSubscribeOn: Int = 0,
        setUp: (connection: Int) -> ((BluetoothGatt) -> Unit)? = { null },
    ): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(
            link,
            prefs = prefs,
            gateway = gateway,
            setUp = { g ->
                (setUp(link.openCount) ?: slowLightRadar(swallowedWrites = 0, swallow2f14 = link.openCount == silentSubscribeOn))(g)
            },
            clock = { clockMs.get() },
            wallClock = wallClock,
            captureLog = captureLog,
        )
        startDriver(link, answer2f14 = { link.openCount != silentSubscribeOn })
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites() == listOf(automatic) })
        assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
        return link to controller
    }

    private var witness = 10

    /** The light states [hexes] arrive in order, and the loop has read them. */
    private suspend fun TestScope.lightStates(link: Link, vararg hexes: String) {
        hexes.forEach { notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, it) }
        val pct = ++witness
        notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "%02x".format(pct))
        assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == pct })
    }

    /** The radar goes off and on, its connect-time set runs, and it reports
     *  [firstState], its first slot unless given. */
    private suspend fun TestScope.offAndOn(link: Link, firstState: String = "0100ff14", beforeHandshake: () -> Unit = {}) {
        reconnect(link, beforeHandshake)
        pumpUntil(timeoutMs = 3_000) { false }
        lightStates(link, firstState)
    }

    @Test fun aPressedModeIsSetAgainOnceAfterAShortOffAndOn() = runTest {
        val (link, controller) = aSetLight()
        aPressIsSeen(link)
        offAndOn(link)
        assertEquals("journal=$journal", listOf(automatic, dayFlash), lightWrites())
        assertEquals(
            listOf("radar light DAY mode=SOLID applied=true", slotChanged, heldSetLine("DAY_FLASH")),
            lightLines(),
        )
        controller.forceReconnect()
    }

    @Test fun aSecondShortOffAndOnSetsThePressedModeAgainToo() = runTest {
        val (link, controller) = aSetLight()
        aPressIsSeen(link)
        offAndOn(link)
        offAndOn(link)
        assertEquals("journal=$journal", listOf(automatic, dayFlash, dayFlash), lightWrites())
        controller.forceReconnect()
    }

    @Test fun theSetsBeforeAndAfterWithNoPressAreTheAutomaticOnes() = runTest {
        val (link, controller) = aSetLight()
        lightStates(link, "0100ff14")
        offAndOn(link)
        assertEquals("journal=$journal", listOf(automatic, automatic), lightWrites())
        assertEquals(List(2) { "radar light DAY mode=SOLID applied=true" }, lightLines())
        controller.forceReconnect()
    }

    @Test fun pressesRoundToTheFirstModeSetThatOneAgain() = runTest {
        val (link, controller) = aSetLight()
        lightStates(link, "0100ff14", "0101ff13", "0102ff12", "0100ff14")
        offAndOn(link)
        assertEquals("journal=$journal", listOf(automatic, nightFlash), lightWrites())
        controller.forceReconnect()
    }

    @Test fun aPressDuringTheHeldSetStopsItAndIsTheOneSetNext() = runTest {
        val gateway = FakeGateway()
        val (link, controller) = aSetLight(gateway = gateway) { connection ->
            if (connection == 2) slowLightRadar(swallowedWrites = Int.MAX_VALUE) else null
        }
        aPressIsSeen(link)
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        streams(link)
        assertTrue("the unanswered write holds no frame", pumpUntil(timeoutMs = 1_000) { gateway.connects == 1 })
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
        lightStates(link, "0100ff14", "0101ff12")
        streams(link)
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, dayFlash), lightWrites())
        assertFalse("journal=$journal", radarLightFailNotified())
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, dayFlash, peloton), lightWrites())
        controller.forceReconnect()
    }

    /** A press to a mode of [type] writes nothing at two short off-and-ons, the
     *  automatic mode included. */
    private fun aPressThatIsNotSetAgain(type: String) = runTest {
        val (link, controller) = aSetLight()
        lightStates(link, "0100ff14", "0101ff$type")
        offAndOn(link)
        offAndOn(link)
        assertEquals("journal=$journal", listOf(automatic), lightWrites())
        assertEquals("journal=$journal", 2, lightLines().count { it == heldLine })
        controller.forceReconnect()
    }

    @Test fun aPressToOffIsNeverSetAgain() = aPressThatIsNotSetAgain("1f")

    /** 01 is a radar mode the app has no name for. */
    @Test fun aPressToAModeTheAppDoesNotKnowIsNeverSetAgain() = aPressThatIsNotSetAgain("01")

    /** A link held on Day flash that comes back with [state] as its first light
     *  state: Day flash is set once, and [state] is not a press. */
    private fun aHeldLinkOpeningOn(state: String) = runTest {
        val (link, controller) = aSetLight()
        aPressIsSeen(link)
        offAndOn(link, firstState = state)
        assertEquals("journal=$journal", listOf(automatic, dayFlash), lightWrites())
        assertEquals("journal=$journal", 1, lightLines().count { it == slotChanged })
        controller.forceReconnect()
    }

    @Test fun aHeldLinkOpeningOnThePressedSlotSetsItsModeOnce() = aHeldLinkOpeningOn("0101ff13")

    @Test fun aPressBeforeALinksFirstLightStateGoesUnseen() = aHeldLinkOpeningOn("0102ff12")

    @Test fun aLightStateWaitingAtAHeldLinksStartIsNotAPress() = runTest {
        val (link, controller) = aSetLight()
        aPressIsSeen(link)
        reconnect(link)
        // Behind the handshake's last reply, so it is the loop's first frame.
        lightStates(link, "0100ff14")
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash), lightWrites())
        assertEquals("journal=$journal", 1, lightLines().count { it == slotChanged })
        assertEquals("journal=$journal", heldSetLine("DAY_FLASH"), lightLines().last())
        controller.forceReconnect()
    }

    @Test fun theFirstLightStateDuringAnUnansweredHeldSetIsNotAPress() = runTest {
        val (link, controller) = aSetLight { connection ->
            if (connection == 2) slowLightRadar(swallowedWrites = 1) else null
        }
        aPressIsSeen(link)
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        lightStates(link, "0100ff14")
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, dayFlash), lightWrites())
        assertEquals("journal=$journal", 1, lightLines().count { it == slotChanged })
        assertEquals("journal=$journal", heldSetLine("DAY_FLASH"), lightLines().last())
        controller.forceReconnect()
    }

    @Test fun eachPressIsCapturedAndTheLinksFirstIsJournalled() = runTest {
        val root = Files.createTempDirectory("radar-capture-press").toFile()
        val capture = CaptureLogManager(externalFilesDir = { root }, captureLoggingEnabled = { true })
        val (link, controller) = aSetLight(captureLog = capture)
        lightStates(link, "0100ff14", "0101ff13", "0102ff12")
        assertEquals("journal=$journal", 1, lightLines().count { it == slotChanged })
        capture.flushNow()
        val captured = File(root, CaptureLogManager.CAPTURE_DIR).listFiles { f -> f.name.endsWith(".log") }!!.single().readLines()
        assertEquals(
            listOf(
                "# radar_light_override (2f14 slot change) slot=0x01 type=0x13",
                "# radar_light_override (2f14 slot change) slot=0x02 type=0x12",
            ),
            captured.filter { "radar_light_override" in it }.map { it.substring(it.indexOf("# radar_light")) },
        )

        offAndOn(link)
        lightStates(link, "0101ff13")
        assertEquals("a new link journals its own", 2, lightLines().count { it == slotChanged })
        controller.forceReconnect()
    }

    /** A press held 1 ms short of [minutes] off and forgotten at [minutes].
     *  With [whileOff], the rider picks [minutes] while the radar is off. */
    private fun aPressIsForgottenAfter(minutes: Int, whileOff: Boolean) = runTest {
        val p = autoLightPrefs()
        val clockMs = AtomicLong(1_000L)
        val (link, controller) = aSetLight(prefs = p, clockMs = clockMs)
        aPressIsSeen(link)
        offAndOn(link) {
            if (whileOff) p.radarLongOfflineThresholdMinutes = minutes
            clockMs.addAndGet(minutes * 60_000L - 1L)
        }
        assertEquals("journal=$journal", listOf(automatic, dayFlash), lightWrites())
        assertFalse("journal=$journal", journalHas(forgotten("")))
        offAndOn(link) { clockMs.addAndGet(minutes * 60_000L) }
        assertEquals("journal=$journal", listOf(automatic, dayFlash, automatic), lightWrites())
        offAndOn(link) { clockMs.addAndGet(minutes * 60_000L) }
        assertEquals("only a held press is forgotten", listOf(forgotten("off for $minutes min or more")), lightLines().filter { "forgotten" in it })
        controller.forceReconnect()
    }

    @Test fun theAutomaticModeReturnsOnceTheRadarHasBeenOffTheParkedTime() = aPressIsForgottenAfter(minutes = 5, whileOff = false)

    @Test fun aParkedTimePickedWhileTheRadarIsOffIsTheOneItsPressIsHeldFor() = aPressIsForgottenAfter(minutes = 45, whileOff = true)

    @Test fun aRadarStartedWithNoLoopRunningGetsNoModeHeldOnAnother() = runTest {
        val (link, controller) = aSetLight()
        aPressIsSeen(link)
        controller.forceReconnect()
        assertTrue(pumpUntil { !controller.isActive() })
        controller.start("Other", pinnedMac)
        assertTrue(pumpUntil { link.openCount == 2 })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 5_000) { lightWrites().size == 2 })
        assertEquals("ops=$gattOps", listOf(automatic, automatic), lightWrites())
        assertEquals("journal=$journal", 1, lightLines().count { it == forgotten("another radar") })
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsModeSetAfterAPressIsTheOneSetNext() = runTest {
        val (link, controller) = aSetLight()
        lightStates(link, "0100ff14", "0101ff12")
        aGrantedAppSetsTheLight()
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, dayFlash), lightWrites())
        assertEquals("journal=$journal", heldSetLine("DAY_FLASH"), lightLines().last())
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsOffAfterAPressIsNotSetAgain() = runTest {
        val (link, controller) = aSetLight()
        aPressIsSeen(link)
        aGrantedAppSetsTheLight(RadarLightMode.OFF)
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, "light 0609011f"), lightWrites())
        assertEquals("journal=$journal", heldLine, lightLines().last())
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsModeWithNoPressHoldsNothing() = runTest {
        val (link, controller) = aSetLight()
        aGrantedAppSetsTheLight()
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, automatic), lightWrites())
        aGrantedAppSetsTheLight()
        aGrantedAppSetsTheLight()
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, automatic, dayFlash, dayFlash), lightWrites())
        assertEquals("once per link", 2, lightLines().count { it == "radar light set for another app mode=DAY_FLASH applied=true" })
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsUnansweredModeLeavesThePressHeld() = runTest {
        val (link, controller) = aSetLight { connection ->
            if (connection == 1) slowLightRadar(swallowedWrites = Int.MAX_VALUE, answeredFirst = 1) else null
        }
        lightStates(link, "0100ff14", "0101ff12")
        aGrantedAppSetsTheLight()
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, peloton), lightWrites())
        controller.forceReconnect()
    }

    @Test fun aPressWhileAGrantedAppsWriteAwaitsItsAnswerWins() = runTest {
        val (link, controller) = aSetLight { connection ->
            if (connection == 1) slowLightRadar(swallowedWrites = 1, answeredFirst = 1) else null
        }
        aPressIsSeen(link)
        val answer = AtomicReference<Boolean?>()
        val binder = Thread { answer.set(RadarControlBridge.set(RadarLightMode.DAY_FLASH)) }
        binder.start()
        assertTrue(
            "ops=$gattOps",
            waitReal(5_000) {
                runCurrent()
                lightWrites().size == 2
            },
        )
        lightStates(link, "0102ff12")
        answerTheLightWrite(link)
        assertTrue(
            "the app's request never returned",
            waitReal(5_000) {
                runCurrent()
                !binder.isAlive
            },
        )
        assertEquals("the app's write landed", true, answer.get())
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, peloton), lightWrites())
        controller.forceReconnect()
    }

    @Test fun aGrantedAppsChoiceStandsOverTheHeldMode() = runTest {
        // The app asks for Day flash while the held set's first try goes
        // unanswered, and the set makes no other.
        val (link, controller) = aSetLight { connection ->
            if (connection == 2) slowLightRadar(swallowedWrites = 1) else null
        }
        lightStates(link, "0100ff14", "0101ff12")
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        aGrantedAppSetsTheLight()
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", listOf(automatic, peloton, dayFlash), lightWrites())
        // The press was on an earlier link, and the app's mode moved its hold.
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, peloton, dayFlash, dayFlash), lightWrites())
        controller.forceReconnect()
    }

    @Test fun aConnectWithTheAutoSwitchOffDropsThePressedMode() = runTest {
        // That link's presses go unseen, so the mode can be out of date.
        val p = autoLightPrefs()
        val (link, controller) = aSetLight(prefs = p)
        aPressIsSeen(link)
        p.radarLightAutoModeEnabled = false
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic), lightWrites())
        p.radarLightAutoModeEnabled = true
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, automatic), lightWrites())
        assertEquals("journal=$journal", listOf(forgotten("auto-switch off")), lightLines().filter { "forgotten" in it })
        controller.forceReconnect()
    }

    /** A pressed Day flash, then a connection whose light-state subscribe fails
     *  because [spoil] left the control service without it: that connection sets
     *  Day flash, and the next one the automatic mode. */
    private fun aFailedSubscribeEndsTheHold(spoil: (BluetoothGattService) -> Unit) = runTest {
        val (link, controller) = aSetLight { connection ->
            if (connection == 2) {
                { g ->
                    slowLightRadar(swallowedWrites = 0)(g)
                    spoil(g.getService(Uuids.SVC_CONTROL))
                }
            } else {
                null
            }
        }
        aPressIsSeen(link)
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash, automatic), lightWrites())
        assertEquals("journal=$journal", 1, lightLines().count { it == subscribeFailed })
        controller.forceReconnect()
    }

    @Test fun aRefusedLightStateSubscribeEndsTheHoldWithItsLink() = aFailedSubscribeEndsTheHold { it.getCharacteristic(Uuids.SETTINGS_14).descriptors.clear() }

    @Test fun aRadarWithNoLightStateEndsTheHoldWithItsLink() = aFailedSubscribeEndsTheHold { svc ->
        svc.characteristics.removeAll { it.uuid == Uuids.SETTINGS_14 }
    }

    @Test fun aPressThatArrivesThoughTheSubscribeFailedIsHeld() = runTest {
        val (link, controller) = aSetLight(silentSubscribeOn = 2)
        aPressIsSeen(link)
        reconnect(link)
        lightStates(link, "0100ff14", "0101ff12")
        assertFalse("still unanswered", journalHas(subscribeFailed))
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 10_000) { journalHas(subscribeFailed) })
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, peloton), lightWrites())
        controller.forceReconnect()
    }

    @Test fun aLinkLostDuringTheLightStateSubscribeKeepsTheHold() = runTest {
        val (link, controller) = aSetLight(silentSubscribeOn = 2)
        aPressIsSeen(link)
        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { gattOps.count { it == "cccd 2f14" } == 2 })
        offAndOn(link)
        assertFalse("journal=$journal", journalHas(subscribeFailed))
        assertEquals("ops=$gattOps", listOf(automatic, dayFlash), lightWrites())
        controller.forceReconnect()
    }

    @Test fun aPressWhileTheAutoSwitchIsOffForPartOfALinkCounts() = runTest {
        val p = autoLightPrefs()
        val (link, controller) = aSetLight(prefs = p)
        aPressIsSeen(link)
        p.radarLightAutoModeEnabled = false
        lightStates(link, "0102ff12")
        p.radarLightAutoModeEnabled = true
        offAndOn(link)
        assertEquals("ops=$gattOps", listOf(automatic, peloton), lightWrites())
        controller.forceReconnect()
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aHeldModeTheRadarRefusesIsReportedOnceByName() = runTest {
        val (link, controller) = aSetLight { connection ->
            if (connection == 2) ::setUpRadarRefusingLightWrites else null
        }
        aPressIsSeen(link)
        offAndOn(link)
        val feeder = feedV2(link)
        assertTrue("journal=$journal", pumpUntil { nackTones() == 1 })
        pumpUntil(timeoutMs = 3_000) { false }
        feeder.cancel()
        assertEquals(listOf("alerting after 0 tones"), posts())
        assertEquals(1, nackTones())
        assertEquals(
            "Couldn't switch the tail light to Day flash. Check it while you're stopped.",
            radarLightFail().extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
        )
        assertEquals(1, lightLines().count { it == "radar light HELD mode=DAY_FLASH applied=false" })
        offAndOn(link)
        assertEquals("the next connect tries again", listOf(automatic, dayFlash), lightWrites())
        controller.forceReconnect()
    }

    @Test fun theSunsetSwitchStaysHeldAfterThePressedModeIsSetAgain() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = aSetLight(prefs = p, gateway = gateway, wallClock = wall)
            aPressIsSeen(link)
            offAndOn(link)
            assertTrue("still before sunset", testScheduler.currentTime < 9_000L)
            pumpUntil(timeoutMs = 20_000) { false }
            assertEquals("ops=$gattOps", listOf(automatic, dayFlash), lightWrites())
            controller.forceReconnect()
        }
    }
}
