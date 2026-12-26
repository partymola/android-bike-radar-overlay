// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.ConcurrentHashMap

/**
 * Each ride the history holds is sent to Home Assistant as a `ride_final`
 * event until it lands: the history file is the queue, a delivered start is remembered, and
 * an event goes only once its radar's event discovery has landed and Home
 * Assistant has answered for 60 s. Against a [RecordingHaClient] and a real
 * [RideHistoryStore] in a temporary folder; the clock is the test's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HaPublisherRideFinalTest {

    @get:Rule val tmp = TemporaryFolder()

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        HaHealthBus.reset()
    }

    @After fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        HaHealthBus.reset()
    }

    private val store by lazy { RideHistoryStore({ tmp.root }) }

    /** A memory past its first run, so every ride written in a test is new. */
    private fun pastFirstRun() = RideFinalMemory().apply { baseline = 0L }

    private fun TestScope.publisher(
        client: () -> HaClient,
        memory: RideFinalMemory = pastFirstRun(),
        known: List<Pair<String, String>> = emptyList(),
        rideStats: () -> RideStatsAccumulator = { RideStatsAccumulator() },
        radarMac: String? = null,
        history: () -> List<RideHistoryRecord> = { store.readAll() },
        clock: () -> Long = { testScheduler.currentTime },
        wallClock: () -> Long = { System.currentTimeMillis() },
    ) = HaPublisher(
        scope = backgroundScope,
        creds = HaCredentials(app),
        rideStats = rideStats,
        currentRadarMac = { radarMac },
        macToSlug = { ConcurrentHashMap<String, String>().apply { put("AA:BB:CC:DD:EE:FF", "radar") } },
        loadKnownDevices = { known },
        slug = { it.lowercase(java.util.Locale.ROOT) },
        newClient = { _, _ -> client() },
        wallClock = wallClock,
        rideHistory = history,
        rideFinalMemory = memory,
        monoClock = clock,
    )

    private fun ride(start: Long, partial: Boolean = false, slug: String? = "radar", endedAt: Long = start + 1_800_000L) = RideHistoryRecord(
        startedAtMs = start,
        endedAtMs = endedAt,
        overtakes = 4,
        closePasses = 1,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = 30,
        closingSpeedP90Kmh = 25,
        distanceKm = 5f,
        exposureSeconds = 120L,
        alertsPerKm = 0.4f,
        tightestPassClearanceM = 1.2f,
        tightestPassClosingKmh = 30,
        partial = partial,
        closePassesCounted = true,
        vehiclesPassed = 3,
        radarSlug = slug,
    )

    /** Writes [record] to the history and kicks the publisher, as the summary path does. */
    private fun TestScope.write(p: HaPublisher, record: RideHistoryRecord) {
        store.append(record)
        p.offerRideFinal()
        runCurrent()
    }

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE_MS)
        runCurrent()
    }

    private fun RecordingHaClient.starts(slug: String = "radar") = rideFinalEvents(slug).map { it.getString("ride_started_at") }

    // ── one send per ride ─────────────────────────────────────────────────────

    @Test fun eachRideWrittenIsSentOnceWhenEverySendSucceeds() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        write(p, ride(RIDE_2))
        p.offerRideFinal()
        runCurrent()
        settle()
        p.offerRideFinal()
        runCurrent()
        assertEquals(listOf(RIDE_1_ISO, RIDE_2_ISO), ha.starts())
    }

    @Test fun aRebuiltPublisherSendsNothingForARideAlreadyDelivered() = runTest {
        val ha = RecordingHaClient()
        val memory = pastFirstRun()
        val first = publisher({ ha }, memory)
        first.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(first, ride(RIDE_1))
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
        val again = publisher({ ha }, memory)
        again.offerRideFinalDiscovery("Radar")
        again.offerRideFinal()
        runCurrent()
        settle()
        assertEquals("delivered once, never again", listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aRideTheHistoryHoldsTwiceIsSentOnce() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        // A death between the summary's append and the checkpoint clear writes it again.
        store.append(ride(RIDE_1))
        write(p, ride(RIDE_1))
        settle()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aRecoveredRideIsSentAsPartialAndAFinishedOneIsNot() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1, partial = true))
        write(p, ride(RIDE_2))
        assertEquals(listOf(true, false), ha.rideFinalEvents("radar").map { it.getBoolean("partial") })
    }

    @Test fun twoRidesWrittenWhileASendHangsBothGoOutInOrder() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, payload ->
            if (topic == EVENT_TOPIC && JSONObject(payload).getString("ride_started_at") == RIDE_1_ISO) release.await()
            true
        }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        write(p, ride(RIDE_2))
        write(p, ride(RIDE_3))
        assertEquals("one send at a time", listOf(RIDE_1_ISO), ha.starts())
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(RIDE_1_ISO, RIDE_2_ISO, RIDE_3_ISO), ha.starts())
    }

    @Test fun atMostTheNewestTwentyAreSentOldestFirst() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        for (i in 1..25) store.append(ride(RIDE_1 + i * HOUR_MS))
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        val sent = ha.rideFinalEvents("radar").map { java.time.Instant.parse(it.getString("ride_started_at")).toEpochMilli() }
        assertEquals((6..25).map { RIDE_1 + it * HOUR_MS }, sent)
        p.offerRideFinal()
        runCurrent()
        settle()
        assertEquals("the older ones stay out of every later pass too", 20, ha.rideFinalEvents("radar").size)
    }

    @Test fun aDeliveredRideIsNotSentAgainWhenANewerOneLeavesTheHistory() = runTest {
        val ha = RecordingHaClient()
        val memory = pastFirstRun()
        var rows = listOf<RideHistoryRecord>()
        val p = publisher({ ha }, memory, history = { rows })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        for (i in 1..21) {
            rows = rows + ride(RIDE_1 + i * HOUR_MS)
            p.offerRideFinal()
            runCurrent()
        }
        assertEquals(21, ha.rideFinalEvents("radar").size)
        // The first ride is the 21st newest until the newest row goes.
        rows = rows.dropLast(1)
        p.offerRideFinal()
        runCurrent()
        settle()
        assertEquals(21, ha.rideFinalEvents("radar").size)
    }

    @Test fun aRideTheHistoryNoLongerHoldsIsForgotten() = runTest {
        val memory = pastFirstRun()
        var rows = listOf(ride(RIDE_1))
        val p = publisher({ RecordingHaClient() }, memory, history = { rows })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        assertEquals(setOf(RIDE_1), memory.delivered)
        rows = listOf(ride(RIDE_2))
        p.offerRideFinal()
        runCurrent()
        settle()
        assertEquals("the remembered set cannot grow past the history", setOf(RIDE_2), memory.delivered)
    }

    // ── what is never sent ────────────────────────────────────────────────────

    @Test fun nothingIsSentWithHomeAssistantNotSetUpAndNoRideFromThenAfterItIs() = runTest {
        val ha = RecordingHaClient()
        val unset = RecordingHaClient(baseUrl = "")
        var setUp = false
        val p = publisher({ if (setUp) ha else unset }, memory = RideFinalMemory(), known = listOf("Radar" to "AA:BB:CC:DD:EE:FF"))
        p.offerRideFinal()
        runCurrent()
        p.offerRideFinalDiscovery("Radar")
        write(p, ride(RIDE_1))
        write(p, ride(RIDE_2))
        settle()
        assertEquals("nothing is sent with Home Assistant not set up", emptyList<Pair<String, String>>(), unset.sends.toList() + ha.sends.toList())
        setUp = true
        p.onHaCredentialsChanged()
        runCurrent()
        settle()
        assertEquals("no ride from before the set-up", emptyList<String>(), ha.starts())
        write(p, ride(RIDE_3))
        settle()
        assertEquals(listOf(RIDE_3_ISO), ha.starts())
    }

    @Test fun theFirstRunSendsNoRideTheHistoryAlreadyHeld() = runTest {
        val ha = RecordingHaClient()
        store.append(ride(RIDE_1))
        store.append(ride(RIDE_2))
        val p = publisher({ ha }, memory = RideFinalMemory())
        p.offerRideFinal()
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        assertEquals(emptyList<String>(), ha.starts())
        write(p, ride(RIDE_3))
        assertEquals(listOf(RIDE_3_ISO), ha.starts())
    }

    @Test fun aRideWrittenAsHomeAssistantIsSetUpIsNotSent() = runTest {
        val ha = RecordingHaClient()
        val unset = RecordingHaClient(baseUrl = "")
        var setUp = false
        val p = publisher({ if (setUp) ha else unset }, memory = RideFinalMemory(), known = listOf("Radar" to "AA:BB:CC:DD:EE:FF"))
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        // Its own pass has not run when the credentials are saved.
        store.append(ride(RIDE_1))
        setUp = true
        p.onHaCredentialsChanged()
        runCurrent()
        repeat(3) { settle() }
        assertEquals(emptyList<String>(), ha.starts())
        write(p, ride(RIDE_2))
        settle()
        assertEquals(listOf(RIDE_2_ISO), ha.starts())
    }

    @Test fun aRideUnderWayAsHomeAssistantIsSetUpIsSent() = runTest {
        val ha = RecordingHaClient()
        val unset = RecordingHaClient(baseUrl = "")
        var setUp = false
        // Set up ten minutes into the second ride.
        val p = publisher(
            { if (setUp) ha else unset },
            memory = RideFinalMemory(),
            known = listOf("Radar" to "AA:BB:CC:DD:EE:FF"),
            wallClock = { RIDE_2 + 600_000L },
        )
        p.offerRideFinalDiscovery("Radar")
        write(p, ride(RIDE_1))
        setUp = true
        p.onHaCredentialsChanged()
        runCurrent()
        settle()
        assertEquals(emptyList<String>(), ha.starts())
        write(p, ride(RIDE_2))
        settle()
        assertEquals("the ride under way, and not the one before it", listOf(RIDE_2_ISO), ha.starts())
    }

    @Test fun aRideStoredWithNoRadarIsNeverSent() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1, slug = null))
        write(p, ride(RIDE_2))
        settle()
        assertEquals(listOf(RIDE_2_ISO), ha.starts())
    }

    @Test fun aRadarWithNoNameDoesNotHoldBackAnotherRadarsRide() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1, slug = "other"))
        write(p, ride(RIDE_2))
        settle()
        assertEquals(listOf(RIDE_2_ISO), ha.starts())
        assertEquals("the unnamed radar's ride waits for its connect", 0, ha.rideFinalDiscoveries("other"))
        assertEquals(emptyList<JSONObject>(), ha.rideFinalEvents("other"))
    }

    @Test fun eachWaitingRadarsRideGoesAtItsOwnTime() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Other")
        runCurrent()
        advanceTimeBy(30_000L)
        runCurrent()
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        store.append(ride(RIDE_1, slug = "other"))
        store.append(ride(RIDE_2))
        p.offerRideFinal()
        runCurrent()
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals("a minute from the other radar's discovery", listOf(RIDE_1_ISO), ha.starts("other"))
        assertEquals(emptyList<String>(), ha.starts())
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(listOf(RIDE_2_ISO), ha.starts())
    }

    @Test fun aRadarsRidesKeepTheirOrderWhileAnotherRadarsGo() = runTest {
        val ha = RecordingHaClient()
        var late = 0L
        // The other radar's event takes a minute to answer.
        ha.answer = { topic, _ ->
            if (topic == "bikeradar/other/ride_final") late += SETTLE_MS
            true
        }
        val p = publisher({ ha }, clock = { testScheduler.currentTime + late })
        p.offerRideFinalDiscovery("Other")
        runCurrent()
        settle()
        // This radar's discovery lands later, so its rides wait while the other's go.
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        store.append(ride(RIDE_1))
        store.append(ride(RIDE_2, slug = "other"))
        store.append(ride(RIDE_3))
        p.offerRideFinal()
        runCurrent()
        settle()
        val sent = ha.sends.toList().filter { it.first.endsWith("/ride_final") }.map { JSONObject(it.second).getString("ride_started_at") }
        assertEquals("the other radar's first, then this one's oldest first", listOf(RIDE_2_ISO, RIDE_1_ISO, RIDE_3_ISO), sent)
    }

    // ── when an event may go ──────────────────────────────────────────────────

    @Test fun aRadarConnectSendsItsEventDiscoveryOnceWithNothingToSend() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        assertEquals(1, ha.rideFinalDiscoveries("radar"))
        assertEquals(listOf(DISCOVERY_TOPIC), ha.retained.toList())
    }

    @Test fun noEventGoesUntilHomeAssistantHasAnsweredForSixtySeconds() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        store.append(ride(RIDE_1))
        p.offerRideFinal()
        runCurrent()
        advanceTimeBy(SETTLE_MS - 1)
        runCurrent()
        assertEquals("the discovery landed under a minute ago", emptyList<String>(), ha.starts())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun noEventGoesWhileItsRadarsDiscoveryFails() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != DISCOVERY_TOPIC }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        write(p, ride(RIDE_1))
        repeat(10) { settle() }
        assertEquals("tried on the backoff: at 0, 5, 20, 80 and 380 s", 5, ha.rideFinalDiscoveries("radar"))
        assertEquals(emptyList<String>(), ha.starts())
        val health = HaHealthBus.families.value[HaFamily.RIDE_FINAL]
        assertTrue("a due ride's failed discovery reaches the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.SERVER_ERROR, (health as HaHealth.Error).cause)
    }

    @Test fun aRideWhoseRadarIsKnownByNameIsSentWithNoConnect() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha }, known = listOf("Radar" to "AA:BB:CC:DD:EE:FF"))
        write(p, ride(RIDE_1))
        settle()
        assertEquals(1, ha.rideFinalDiscoveries("radar"))
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aRideWhoseRadarHasNoNameYetWaitsForItsConnect() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        write(p, ride(RIDE_1))
        settle()
        assertEquals("no discovery under a made-up name", emptyList<Pair<String, String>>(), ha.sends.toList())
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aRideSummaryFailureRestartsTheWait() = runTest {
        val ha = RecordingHaClient()
        var summaryFails = false
        ha.answer = { topic, _ -> !(summaryFails && topic.endsWith("/ride_summary/state")) }
        val p = publisher({ ha }, radarMac = "AA:BB:CC:DD:EE:FF")
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        // Its discovery lands, so the next call fails on the state alone.
        p.publishRideSummaryIfChanged()
        advanceTimeBy(30_000L)
        summaryFails = true
        p.publishRideSummaryIfChanged()
        summaryFails = false
        // Thirty seconds after the failure: the minute counts from here, not from the discovery.
        write(p, ride(RIDE_1))
        advanceTimeBy(SETTLE_MS - 1)
        runCurrent()
        assertEquals("the failure restarted the minute", emptyList<String>(), ha.starts())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aRideWhoseRadarNoLongerHasANameGoesUnderTheNameItsDiscoveryLandedWith() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> !topic.contains("ride_summary") }
        val known = mutableListOf("Radar" to "AA:BB:CC:DD:EE:FF")
        var passes = 0
        val p = publisher(
            { ha },
            known = known,
            radarMac = "AA:BB:CC:DD:EE:FF",
            history = {
                // Ends a spinning pass loop, which would otherwise hold runCurrent forever.
                check(++passes < 50) { "spinning" }
                store.readAll()
            },
        )
        write(p, ride(RIDE_1))
        assertEquals("its discovery went under the known name", 1, ha.rideFinalDiscoveries("radar"))
        // A ride-summary failure ends the answer streak; then the name is gone.
        p.publishRideSummaryIfChanged()
        known.clear()
        p.offerRideFinal()
        runCurrent()
        assertEquals("sent again under the name it landed with", 2, ha.rideFinalDiscoveries("radar"))
        assertEquals("Bike Radar Radar", JSONObject(ha.sends.toList().last { it.first == DISCOVERY_TOPIC }.second).getJSONObject("device").getString("name"))
        advanceTimeBy(SETTLE_MS)
        runCurrent()
        assertTrue("passes while nothing can change: $passes", passes < 10)
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aRideSummaryFailureAsThePassReadsTheClockStillLeavesTheRideATimer() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> !topic.contains("ride_summary") }
        var failNextClockRead = false
        lateinit var p: HaPublisher
        p = publisher(
            { ha },
            radarMac = "AA:BB:CC:DD:EE:FF",
            clock = {
                if (failNextClockRead) {
                    failNextClockRead = false
                    // Runs here and now, as the summary loop on another thread could.
                    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { p.publishRideSummaryIfChanged() }
                }
                testScheduler.currentTime
            },
        )
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        failNextClockRead = true
        write(p, ride(RIDE_1))
        assertTrue("the failure landed inside the pass", !failNextClockRead)
        repeat(3) { settle() }
        assertEquals("sent with no new kick", listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aQuietGapLongerThanTheWaitRestartsIt() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha }, radarMac = "AA:BB:CC:DD:EE:FF")
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        // The ride's summaries answer each minute.
        repeat(3) {
            p.publishRideSummaryIfChanged()
            advanceTimeBy(60_000L)
        }
        // The radar powers down. Just over 65 s with nothing sent, and Home
        // Assistant may have restarted unseen.
        advanceTimeBy(5_001L)
        val before = ha.rideFinalDiscoveries("radar")
        write(p, ride(RIDE_1))
        assertEquals("not at once", emptyList<String>(), ha.starts())
        assertEquals("the discovery goes again", before + 1, ha.rideFinalDiscoveries("radar"))
        advanceTimeBy(SETTLE_MS - 1)
        runCurrent()
        assertEquals(emptyList<String>(), ha.starts())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun aWaitThatEndsLateStillSendsTheRide() = runTest {
        val ha = RecordingHaClient()
        var late = 0L
        val p = publisher({ ha }, clock = { testScheduler.currentTime + late })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        advanceTimeBy(180_000L)
        write(p, ride(RIDE_1))
        assertEquals(emptyList<String>(), ha.starts())
        // A real timer wakes a little after the time it was set for: 65 s
        // after the last answer still counts as answering.
        late = 5_000L
        advanceTimeBy(SETTLE_MS)
        runCurrent()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
        assertEquals("one discovery at the connect, one at the write", 2, ha.rideFinalDiscoveries("radar"))
    }

    @Test fun aConnectedRadarsFailedDiscoveryWithNothingDueTimesNoRetry() = runTest {
        val ha = RecordingHaClient()
        var up = false
        ha.answer = { topic, _ -> up || topic != DISCOVERY_TOPIC }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("one attempt in an hour", 1, ha.rideFinalDiscoveries("radar"))
        // Nothing retries it, so a failure reported here would stand for the whole ride.
        assertEquals(null, HaHealthBus.families.value[HaFamily.RIDE_FINAL])
        up = true
        // Its next connect tries again.
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        assertEquals(2, ha.rideFinalDiscoveries("radar"))
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.RIDE_FINAL])
    }

    @Test fun aFailedEventIsRetriedOnTheBackoffAfterAnotherMinuteOfAnswers() = runTest {
        val ha = RecordingHaClient()
        var down = true
        ha.answer = { topic, _ -> !(down && topic == EVENT_TOPIC) }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        assertEquals("one attempt", 1, ha.rideFinalEvents("radar").size)
        down = false
        // The first retry, 5 s on, finds no answer streak and starts one.
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, ha.rideFinalEvents("radar").size)
        advanceTimeBy(SETTLE_MS - 1)
        runCurrent()
        assertEquals(1, ha.rideFinalEvents("radar").size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("sent again with no new ride", listOf(RIDE_1_ISO, RIDE_1_ISO), ha.starts())
        settle()
        assertEquals(2, ha.rideFinalEvents("radar").size)
    }

    @Test fun anEventThatKeepsFailingBacksOffToFiveMinutes() = runTest {
        val ha = RecordingHaClient()
        val tries = mutableListOf<Long>()
        ha.answer = { topic, _ ->
            if (topic == EVENT_TOPIC) tries += testScheduler.currentTime
            topic != EVENT_TOPIC
        }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        advanceTimeBy(1_500_000L)
        runCurrent()
        // Each retry lands its discovery and waits a minute of answers first.
        assertEquals(listOf(65_000L, 75_000L, 120_000L, 360_000L, 360_000L), tries.zipWithNext { a, b -> b - a }.take(5))
    }

    @Test fun aDeliveryStartsTheBackoffAgainForTheRideAfterIt() = runTest {
        val ha = RecordingHaClient()
        val tries = mutableListOf<Pair<String, Long>>()
        var firstGoes = false
        ha.answer = { topic, payload ->
            if (topic == EVENT_TOPIC) {
                val start = JSONObject(payload).getString("ride_started_at")
                tries += start to testScheduler.currentTime
                firstGoes && start == RIDE_1_ISO
            } else {
                true
            }
        }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        store.append(ride(RIDE_1))
        write(p, ride(RIDE_2))
        // The oldest fails at 0, 65, 140 and 260 s, so its next wait is five minutes.
        advanceTimeBy(260_000L)
        runCurrent()
        assertEquals(List(4) { RIDE_1_ISO }, tries.map { it.first })
        // At 620 s it lands, and the next ride fails in the same pass.
        firstGoes = true
        advanceTimeBy(1_500_000L)
        runCurrent()
        assertEquals(List(5) { RIDE_1_ISO }, tries.map { it.first }.take(5))
        val second = tries.filter { it.first == RIDE_2_ISO }.map { it.second }
        assertEquals("the backoff starts again: 5 s, then a minute of answers", 65_000L, second[1] - second[0])
    }

    @Test fun theBaselineIsWrittenOnlyWhenItMoves() = runTest {
        val written = mutableListOf<Long?>()
        val memory = object : RideFinalMemory() {
            override var baseline: Long? = null
                set(v) {
                    field = v
                    written += v
                }
        }
        val p = publisher({ RecordingHaClient(baseUrl = "") }, memory = memory)
        p.offerRideFinal()
        runCurrent()
        write(p, ride(RIDE_1))
        repeat(3) {
            p.offerRideFinal()
            runCurrent()
        }
        assertEquals(listOf(Long.MIN_VALUE, RIDE_1), written)
    }

    @Test fun aFailedEventReportsItsCause() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.HOST_UNREACHABLE
        ha.answer = { topic, _ -> topic != EVENT_TOPIC }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        val health = HaHealthBus.families.value[HaFamily.RIDE_FINAL]
        assertTrue("a failed send reaches the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.HOST_UNREACHABLE, (health as HaHealth.Error).cause)
    }

    @Test fun aFailedEventStaysReportedUntilTheRideLands() = runTest {
        val ha = RecordingHaClient()
        var down = true
        ha.answer = { topic, _ -> !(down && topic == EVENT_TOPIC) }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        // The retry lands its discovery and waits a minute of answers.
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, ha.rideFinalDiscoveries("radar"))
        val health = HaHealthBus.families.value[HaFamily.RIDE_FINAL]
        assertTrue("no ride has landed, got $health", health is HaHealth.Error)
        down = false
        settle()
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.RIDE_FINAL])
    }

    @Test fun newCredentialsClearAFailedEventOnceTheirDiscoveryLands() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != EVENT_TOPIC }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.RIDE_FINAL])
    }

    @Test fun aDiscoveryLandingOnTheOldCredentialsAsNewOnesAreSavedGoesToTheNewOnesToo() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == DISCOVERY_TOPIC) release.await()
            true
        }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals("once to each server", 2, ha.rideFinalDiscoveries("radar"))
    }

    @Test fun aDiscoveryLandingOnReplacedCredentialsIsNotLoggedAsARadarWithNoName() = runTest {
        fun waitsForAName() = ShadowLog.getLogsForTag("BikeRadar").count { it.msg.endsWith("wait for the radar's name") }
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == DISCOVERY_TOPIC) release.await()
            true
        }
        val p = publisher({ ha }, known = listOf("Radar" to "AA:BB:CC:DD:EE:FF"))
        write(p, ride(RIDE_1))
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals("once to each server", 2, ha.rideFinalDiscoveries("radar"))
        assertEquals(0, waitsForAName())
        write(p, ride(RIDE_2, slug = "other"))
        assertEquals("a radar with no name is", 1, waitsForAName())
    }

    @Test fun aRefusedTokenWaitsForNewCredentialsWhichSendTheRide() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.AUTH
        var refused = true
        ha.answer = { _, _ -> !refused }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        write(p, ride(RIDE_1))
        repeat(10) { settle() }
        assertEquals("one attempt, no retry", 1, ha.sends.toList().count { it.first == DISCOVERY_TOPIC })
        refused = false
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals("the discovery lands on the new credentials first", 2, ha.rideFinalDiscoveries("radar"))
        assertEquals(emptyList<String>(), ha.starts())
        settle()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    @Test fun newCredentialsWithNoRideDueStillGetTheConnectedRadarsDiscovery() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals("the entity is on the new server before a ride ends", 2, ha.rideFinalDiscoveries("radar"))
    }

    @Test fun aRideLandingOnTheOldCredentialsAsNewOnesAreSavedGoesToTheNewOnesToo() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == EVENT_TOPIC && !release.isCompleted) release.await()
            true
        }
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        write(p, ride(RIDE_1))
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        settle()
        assertEquals("once to each server", listOf(RIDE_1_ISO, RIDE_1_ISO), ha.starts())
    }

    /** With no ride due the new server's refusal is not reported, so nothing
     *  would replace the old server's answer. */
    @Test fun theOldServersAnswerIsNotReportedOnNewCredentialsWithNoRideDue() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        after.answer = { _, _ -> false }
        val release = CompletableDeferred<Unit>()
        before.answer = { _, _ ->
            release.await()
            true
        }
        var current = before
        val p = publisher({ current })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        HaHealthBus.reset()
        release.complete(Unit)
        runCurrent()
        assertEquals("refused by the new server", 1, after.rideFinalDiscoveries("radar"))
        assertEquals(null, HaHealthBus.families.value[HaFamily.RIDE_FINAL])
    }

    /** Whatever the old server answers a due ride's discovery or event, while
     *  the new one has yet to answer anything. */
    @Test fun noAnswerFromTheOldServerIsReportedOnNewCredentials() = runTest {
        store.append(ride(RIDE_1))
        for (held in listOf(DISCOVERY_TOPIC, EVENT_TOPIC)) {
            for (outcome in listOf("lands", "fails", "throws")) {
                val before = RecordingHaClient()
                val after = RecordingHaClient()
                after.answer = { _, _ -> awaitCancellation() }
                val release = CompletableDeferred<Unit>()
                before.answer = { topic, _ ->
                    if (topic == held) {
                        release.await()
                        check(outcome != "throws")
                    }
                    topic != held || outcome == "lands"
                }
                var current = before
                val p = publisher({ current })
                p.offerRideFinalDiscovery("Radar")
                runCurrent()
                settle()
                assertEquals("held at $held", held, before.sends.last().first)
                current = after
                p.onHaCredentialsChanged()
                HaHealthBus.reset()
                release.complete(Unit)
                runCurrent()
                assertEquals("$held $outcome", emptyMap<HaFamily, HaHealth>(), HaHealthBus.families.value)
            }
        }
    }

    @Test fun newCredentialsSendTheEventDiscoveryAgainBeforeAnyRide() = runTest {
        val ha = RecordingHaClient()
        val p = publisher({ ha })
        p.offerRideFinalDiscovery("Radar")
        runCurrent()
        settle()
        p.onHaCredentialsChanged()
        write(p, ride(RIDE_1))
        assertEquals(2, ha.rideFinalDiscoveries("radar"))
        assertEquals("a minute from the new discovery", emptyList<String>(), ha.starts())
        settle()
        assertEquals(listOf(RIDE_1_ISO), ha.starts())
    }

    private companion object {
        const val SETTLE_MS = 60_000L
        const val HOUR_MS = 3_600_000L
        const val RIDE_1 = 700_000_000_000L
        const val RIDE_2 = 700_003_600_000L
        const val RIDE_3 = 700_007_200_000L
        const val RIDE_1_ISO = "1992-03-07T20:26:40Z"
        const val RIDE_2_ISO = "1992-03-07T21:26:40Z"
        const val RIDE_3_ISO = "1992-03-07T22:26:40Z"
        const val EVENT_TOPIC = "bikeradar/radar/ride_final"
        const val DISCOVERY_TOPIC = "homeassistant/event/bikeradar_radar_ride_final/config"
    }
}
