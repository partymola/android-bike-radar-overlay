// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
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
import org.robolectric.shadows.ShadowLog

/** A press or a granted app's write while a tail-light set is running, and the
 *  dawn and dusk switch. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RadarLinkTailLightSwitchTest : RadarLinkTailLightHarness() {

    @Test fun aPressDuringTheLightRetriesEndsThem() = runTest {
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 20_000) { false }
        assertEquals("ops=$gattOps", 1, lightWrites().size)
        assertEquals("journal=$journal", listOf("radar light slot changed on the radar: auto-mode holds off"), lightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        feeder.cancel()
        controller.forceReconnect()
    }

    /** Presses the radar's light button once [writes] tail-light writes have
     *  gone out unanswered, with the radar streaming throughout. */
    private suspend fun TestScope.pressAfterLightWrites(writes: Int): RadarLinkController {
        ShadowLog.clear()
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == writes })
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
        pumpUntil(timeoutMs = 20_000) { false }
        return controller
    }

    @Test fun aPressDuringTheSecondTryEndsTheRetries() = runTest {
        val controller = pressAfterLightWrites(2)
        assertEquals("ops=$gattOps", 2, lightWrites().size)
        assertEquals("journal=$journal", listOf("radar light slot changed on the radar: auto-mode holds off"), lightLines())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }

    @Test fun aPressDuringTheLastTryReportsNoFailure() = runTest {
        val controller = pressAfterLightWrites(3)
        assertEquals("ops=$gattOps", 3, lightWrites().size)
        assertEquals("journal=$journal", listOf("radar light slot changed on the radar: auto-mode holds off"), lightLines())
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        // Logcat calls it stopped, not failed.
        assertFalse(lightSetLogged(applied = false))
        val stopped = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) stopped""")
        assertTrue(ShadowLog.getLogsForTag("BikeRadar.Radar").any { stopped.matches(it.msg) })
        controller.forceReconnect()
    }

    /** The tail-light writes of a link whose sunset flip falls due 9 s in, a
     *  few seconds into an initial set that takes about 12 s, with the radio
     *  link read as [radarGattActive]. */
    private suspend fun TestScope.writesWithAFlipDueDuringTheSet(radarGattActive: Boolean): List<String> {
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(51.5074, -0.1278) }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = radarGattActive) }
            val (link, controller) = slowLightLink(
                prefs = p,
                gateway = gateway,
                wallClock = { sunset - 9_000L + testScheduler.currentTime },
            )
            val feeder = feedV2(link)
            val set = pumpUntil { autoLightLines().isNotEmpty() }
            assertTrue("ops=$gattOps journal=$journalAt", set)
            pumpUntil(timeoutMs = 3_000) { false }
            feeder.cancel()
            controller.forceReconnect()
            return lightWrites()
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test fun aFlipDueDuringTheInitialSetComesAfterIt() = runTest {
        assertEquals(
            listOf("light 06090111", "light 06090111", "light 06090111", "light 06090112"),
            writesWithAFlipDueDuringTheSet(radarGattActive = true),
        )
    }

    @Test fun aFlipDueWhileTheLinkReadsClosedWritesNothing() = runTest {
        assertEquals(
            listOf("light 06090111", "light 06090111", "light 06090111"),
            writesWithAFlipDueDuringTheSet(radarGattActive = false),
        )
    }

    @Test fun theDuskSwitchWritesNothingOnceTheAutoSwitchIsOff() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 5_000) { autoLightLines() == listOf("radar light DAY mode=SOLID applied=true") })
            p.radarLightAutoModeEnabled = false
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
            assertEquals("the link stays up", listOf("open", "connected"), gateway.events.toList())
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test fun theDuskSwitchSetsTheNightModeAsItIsThen() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 5_000) { autoLightLines() == listOf("radar light DAY mode=SOLID applied=true") })
            p.radarLightNightMode = RadarLightMode.DAY_FLASH
            pumpUntil(timeoutMs = 15_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090113"), lightWrites())
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test fun aConnectBeforeSunriseSetsTheNightModeThenTheDayModeAtThatPlacesSunrise() = runTest {
        // Madrid, far enough from London that its sunrise is a different one.
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Madrid"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(40.4168, -3.7038) }
            val sunrise = requireNotNull(SunsetCalculator.sunriseEpochMs(java.time.LocalDate.of(2026, 6, 21), 40.4168, -3.7038))
            val (link, controller) = slowLightLink(
                swallowedWrites = 0,
                prefs = p,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
                wallClock = { sunrise - 9_000L + testScheduler.currentTime },
            )
            val feeder = feedV2(link)
            pumpUntil(timeoutMs = 20_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090112", "light 06090111"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf("radar light NIGHT mode=PELOTON applied=true", "radar light DAY mode=SOLID applied=true"),
                autoLightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aFlipTheRadarRefusesIsReportedToo() = runTest {
        // Every light write is refused, so the connect-time set and the sunset
        // flip 9 s in both fail, on a link that streams throughout. The flip's
        // failure is a repeat, so it only updates the entry.
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(51.5074, -0.1278) }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = { sunset - 9_000L + testScheduler.currentTime },
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            val feeder = feedV2(link)
            pumpUntil { autoLightLines().size == 2 }
            assertEquals(
                "journal=$journal",
                listOf("radar light DAY mode=SOLID applied=false", "radar light NIGHT mode=PELOTON applied=false"),
                autoLightLines(),
            )
            assertTrue(pumpUntil { posts().size == 2 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
            assertEquals(1, nackTones())
            assertEquals(
                "the entry names the switch's mode",
                "Couldn't switch the tail light to Peloton. Check it while you're stopped.",
                radarLightFail().extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString(),
            )
            feeder.cancel()
            controller.forceReconnect()
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test fun aPressAfterAFailedDuskSwitchReportsNothing() = runTest {
        // Every write is refused and the radar sends nothing until the press,
        // which lands after the sunset switch's last try failed.
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = wall,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            val switchFailed = { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg == "radar light NIGHT mode=PELOTON applied=false" } }
            assertTrue(pumpUntil { switchFailed() })
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
            streams(link)
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("journal=$journal", emptyList<String>(), autoLightLines())
            assertFalse(radarLightFailNotified())
            controller.forceReconnect()
        }
    }

    /** Every write refused, with a granted app's request [beforeTheSwitch]
     *  falls due or after its last try failed; then the radar streams. The
     *  app's request stops the connect-time set's report, never the switch's. */
    private suspend fun TestScope.anAppsRequestLeavesTheSwitchReported(beforeTheSwitch: Boolean) {
        nineSecondsBeforeSunset { p, wall ->
            val (link, controller) = aRefusedSet(
                prefs = p,
                wallClock = wall,
                gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) },
            )
            if (beforeTheSwitch) aGrantedAppSetsTheLight()
            val switchFailed = { ShadowLog.getLogsForTag("BikeRadar.Radar").any { it.msg == "radar light NIGHT mode=PELOTON applied=false" } }
            assertTrue(pumpUntil { switchFailed() })
            if (!beforeTheSwitch) aGrantedAppSetsTheLight()
            streams(link)
            pumpUntil { autoLightLines().isNotEmpty() }
            assertEquals("journal=$journal", listOf("radar light NIGHT mode=PELOTON applied=false"), autoLightLines())
            assertTrue(pumpUntil { radarLightFailNotified() })
            assertTrue(pumpUntil { nackTones() == 1 })
            controller.forceReconnect()
        }
    }

    @Test fun aGrantedAppsRequestBeforeADuskSwitchLeavesItsFailureReported() = runTest {
        anAppsRequestLeavesTheSwitchReported(beforeTheSwitch = true)
    }

    @Test fun aGrantedAppsRequestAfterAFailedDuskSwitchLeavesItReported() = runTest {
        anAppsRequestLeavesTheSwitchReported(beforeTheSwitch = false)
    }

    @Test fun aPressDuringADuskSwitchLeavesNoLightLine() = runTest {
        // The connect-time set lands, the sunset switch goes unanswered, and
        // the rider presses the light button during its retries.
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(
                swallowedWrites = Int.MAX_VALUE,
                answeredFirst = 1,
                prefs = p,
                gateway = gateway,
                wallClock = wall,
            )
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 2 })
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff11") // the press
            assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
            pumpUntil(timeoutMs = 20_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090112"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf(
                    "radar light DAY mode=SOLID applied=true",
                    "radar light slot changed on the radar: auto-mode holds off",
                ),
                lightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    // ── a press while a tail-light write awaits its answer ───────────────────────

    /** 9 s before sunset, the connect-time set's first try (Solid) goes
     *  unanswered; [beforeTheAnswer] runs with it in flight, then the radar
     *  answers it and the test runs past the sunset switch. */
    private suspend fun TestScope.aSetAnsweredAfter(beforeTheAnswer: suspend (Link) -> Unit, after: suspend (Link) -> Unit) {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 1, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 1_000) { lightWrites().size == 1 })
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
            beforeTheAnswer(link)
            answerTheLightWrite(link)
            pumpUntil(timeoutMs = 20_000) { false }
            after(link)
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    private fun lightLines() = journal.toList().filter { it.startsWith("radar light ") }

    @Test fun aSetAnsweredAfterAPressIsNotJournalledAsApplied() = runTest {
        aSetAnsweredAfter(beforeTheAnswer = { aPressIsSeen(it) }) {
            assertEquals(
                "journal=$journal",
                listOf(
                    "radar light slot changed on the radar: auto-mode holds off",
                    "radar light DAY mode=SOLID answered after the rider changed the light",
                ),
                lightLines(),
            )
        }
    }

    @Test fun aDuskSwitchAnsweredAfterAPressIsNotJournalledAsApplied() = runTest {
        // The connect-time set lands; the sunset switch's first try goes
        // unanswered until after the press.
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 1, answeredFirst = 1, prefs = p, gateway = gateway, wallClock = wall)
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil(timeoutMs = 20_000) { lightWrites().size == 2 })
            aPressIsSeen(link)
            answerTheLightWrite(link)
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090112"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf(
                    "radar light DAY mode=SOLID applied=true",
                    "radar light slot changed on the radar: auto-mode holds off",
                    "radar light NIGHT mode=PELOTON answered after the rider changed the light",
                ),
                lightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test
    @Config(shadows = [RecordingNotifications::class])
    fun aSetAnsweredAfterAPressLeavesTheFailureInTheShadeAndItsAlertSpent() = runTest {
        // The first connection's set is refused and alerts; the second's is
        // answered after a press; the third, past the hold's time limit, is
        // refused again in the same ride.
        ShadowLog.clear()
        val link = Link()
        val clockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val slow = slowLightRadar(swallowedWrites = 1)
        val setUp: (BluetoothGatt) -> Unit = { g -> if (link.openCount == 2) slow(g) else setUpRadarRefusingLightWrites(g) }
        val controller = controller(link, prefs = autoLightPrefs(), setUp = setUp, clock = { clockMs.get() })
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { lightSetLogged(applied = false) })
        streams(link)
        assertTrue(pumpUntil { nackTones() == 1 })

        reconnect(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        aPressIsSeen(link)
        val lines = lightLines().size
        answerTheLightWrite(link)
        assertTrue("journal=$journal", pumpUntil { lightLines().size == lines + 1 })
        assertTrue("the failure entry must stay", radarLightFailNotified())

        reconnect(link) { clockMs.set(201_000L) }
        assertTrue("journal=$journal", pumpUntil { failedSetsLogged() == 2 })
        streams(link)
        assertTrue(pumpUntil { posts().size == 2 })
        pumpUntil(timeoutMs = 3_000) { false }
        assertEquals(listOf("alerting after 0 tones", "silent after 1 tones"), posts())
        assertEquals(1, nackTones())
        controller.forceReconnect()
    }

    @Test fun aPressWhileTheSetAwaitsItsAnswerHoldsAutoModeOff() = runTest {
        // No sunset switch, and a reconnect inside the hold's time limit sets
        // the pressed mode, not the night one.
        aSetAnsweredAfter(beforeTheAnswer = { aPressIsSeen(it) }) { link ->
            assertEquals("ops=$gattOps", listOf("light 06090111"), lightWrites())
            reconnect(link)
            assertTrue("journal=$journal", pumpUntil { journalHas(heldSetLine("DAY_FLASH")) })
            pumpUntil(timeoutMs = 3_000) { false }
            // Every connection leaves its first write unanswered, so the held
            // set takes two.
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090113", "light 06090113"), lightWrites())
        }
    }

    @Test fun theUnchangedLightStateDuringASetIsNotAPress() = runTest {
        // A type-set leaves the reported slot state as it was, so that state
        // arriving before the set's answer is not a press.
        aSetAnsweredAfter(beforeTheAnswer = { link ->
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
            notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // unchanged
            notify(link, Uuids.SVC_BATTERY, Uuids.CHAR_BATTERY, "3c")
            assertTrue(pumpUntil { BatteryStateBus.entries.value["testradar"]?.pct == 60 })
        }) {
            assertEquals("journal=$journal", listOf("radar light DAY mode=SOLID applied=true", "radar light NIGHT mode=PELOTON applied=true"), lightLines())
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090112"), lightWrites())
        }
    }

    @Test fun aDuskSwitchStillWritesAfterAGrantedAppSetTheLight() = runTest {
        nineSecondsBeforeSunset { p, wall ->
            val gateway = FakeGateway().apply { state = RadarLinkState(radarGattActive = true) }
            val (link, controller) = slowLightLink(swallowedWrites = 0, prefs = p, gateway = gateway, wallClock = wall)
            assertTrue("journal=$journal", pumpUntil { autoLightLines().size == 1 })
            val binder = Thread { RadarControlBridge.set(RadarLightMode.DAY_FLASH) }
            binder.start()
            val end = System.nanoTime() + 10_000_000_000L
            while (binder.isAlive && System.nanoTime() < end) {
                runCurrent()
                Thread.sleep(1)
            }
            assertFalse("the app's request never returned", binder.isAlive)
            val feeder = feedV2(link)
            assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 3 })
            pumpUntil(timeoutMs = 3_000) { false }
            assertEquals("ops=$gattOps", listOf("light 06090111", "light 06090113", "light 06090112"), lightWrites())
            assertEquals(
                "journal=$journal",
                listOf("radar light DAY mode=SOLID applied=true", "radar light NIGHT mode=PELOTON applied=true"),
                autoLightLines(),
            )
            feeder.cancel()
            controller.forceReconnect()
        }
    }

    @Test fun aPinMovedDuringTheLightSetLeavesNothingOfTheOldLinksSet() = runTest {
        val (link, controller) = slowLightLink(swallowedWrites = Int.MAX_VALUE)
        val feeder = feedV2(link)
        assertTrue("ops=$gattOps", pumpUntil { lightWrites().size == 1 })
        feeder.cancel()
        controller.pinAndFollow("Pinned", pinnedMac, setOf(mac, pinnedMac))
        assertTrue(pumpUntil { journalHas("radar link start Pinned") })
        pumpUntil(timeoutMs = 20_000) { false }
        val lines = journal.toList()
        assertTrue("journal=$lines", endedLine.matches(lines.single { it.startsWith("radar light ") }))
        assertTrue("journal=$lines", lines.indexOfFirst { it.startsWith("radar light ") } < lines.indexOf("radar link start Pinned"))
        assertFalse(radarLightFailNotified())
        assertEquals(0, nackTones())
        controller.forceReconnect()
    }
}
