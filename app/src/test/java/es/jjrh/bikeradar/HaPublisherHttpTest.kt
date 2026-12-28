// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Configured-path coverage for [HaPublisher]: battery discovery+state and its
 * throttle/rollback, ride-edge, and the full ride-summary branch matrix
 * (no-mac, unknown-slug, uppercase-MAC fallback, discovery/state failure).
 * Drives a real loopback JDK [HttpServer] (the HaClientHttpTest pattern), so
 * these tests cover the real wire under the orchestration; HaPublisherTest
 * drives the same orchestration through a [RecordingHaClient] and holds the
 * HA-unconfigured no-op contract.
 */
@RunWith(RobolectricTestRunner::class)
class HaPublisherHttpTest {

    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService
    private val topics = CopyOnWriteArrayList<String>()

    /** Status to reply with, keyed by the request's MQTT topic. */
    @Volatile private var statusFor: (String) -> Int = { 200 }

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        HaHealthBus.reset()
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        executor = Executors.newFixedThreadPool(4)
        server.executor = executor
        server.createContext("/") { ex: HttpExchange ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val topic = if (body.isNotEmpty()) JSONObject(body).optString("topic") else ""
            if (topic.isNotEmpty()) topics.add(topic)
            val out = "{}".toByteArray()
            ex.sendResponseHeaders(statusFor(topic), out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
    }

    @After fun tearDown() {
        HaHealthBus.reset()
        server.stop(0)
        executor.shutdownNow()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun creds() = HaCredentials(app).apply {
        save("http://127.0.0.1:${server.address.port}", "tok")
    }

    private fun publisher(
        rideStats: () -> RideStatsAccumulator = { RideStatsAccumulator() },
        currentRadarMac: () -> String? = { null },
        macToSlug: () -> ConcurrentHashMap<String, String> = { ConcurrentHashMap() },
        loadKnownDevices: () -> List<Pair<String, String>> = { emptyList() },
        scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
    ) = HaPublisher(
        scope = scope,
        creds = creds(),
        rideStats = rideStats,
        currentRadarMac = currentRadarMac,
        macToSlug = macToSlug,
        loadKnownDevices = loadKnownDevices,
        slug = { it.lowercase(Locale.ROOT) },
    )

    private fun macMap(mac: String, slug: String) = ConcurrentHashMap<String, String>().apply { put(mac, slug) }

    /** Spin-wait for a published topic (ride-edge is fire-and-forget). */
    private fun awaitTopic(timeoutMs: Long = 2_000, predicate: (String) -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (topics.any(predicate)) return
            Thread.sleep(20)
        }
        throw AssertionError("expected topic not published within ${timeoutMs}ms; saw $topics")
    }

    // ── battery ──────────────────────────────────────────────────────────────

    @Test fun batteryPublishPostsDiscoveryThenStateAndReportsSuccess() = runBlocking {
        assertTrue(publisher().sendBattery("Radar", 80))
        assertEquals(
            "homeassistant/sensor/bikeradar_radar_battery/config",
            topics.first(),
        )
        // The send returns with the reading published. The retirement is a
        // couple of dozen round trips and must NOT be awaited, or it holds
        // this device's next battery send behind it. So the assertion is that
        // the send returned with the retirement still in flight, not merely
        // that it happened later.
        assertEquals(
            "a successful publish must reach the bus, or the row cannot go green",
            HaHealth.Ok,
            HaHealthBus.families.value[HaFamily.BATTERY],
        )
        val retire = "homeassistant/sensor/varia_radar_battery/config"
        assertTrue("the reading is published", topics.contains("bikeradar/radar/battery"))
        assertFalse("the retirement must not have been awaited", topics.contains(retire))
        awaitTopic { it == retire }
    }

    @Test fun batteryPublishReturnsFalseWhenDiscoveryFails() = runBlocking {
        statusFor = { 500 }
        assertFalse(publisher().sendBattery("Radar", 80))
        // Reported, with the cause: a failure only logged would leave the
        // diagnostic bundle saying "no result recorded" of a stream that fails
        // on every attempt - the wording for a quiet one.
        val health = HaHealthBus.families.value[HaFamily.BATTERY]
        assertTrue("a failed discovery must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.SERVER_ERROR, (health as HaHealth.Error).cause)
    }

    @Test fun batteryStateFailureAfterSuccessfulDiscoveryReportsFalse() = runBlocking {
        // Discovery (config) succeeds, the state write fails - exercises the
        // state-publish failure branch, distinct from a discovery failure.
        statusFor = { if (it.endsWith("/config")) 200 else 500 }
        assertFalse(publisher().sendBattery("Radar", 80))
        assertTrue("discovery still went out", topics.any { it.endsWith("/config") })
        assertTrue("state write was attempted", topics.contains("bikeradar/radar/battery"))
        val health = HaHealthBus.families.value[HaFamily.BATTERY]
        assertTrue("a failed state write must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.SERVER_ERROR, (health as HaHealth.Error).cause)
    }

    @Test fun discoveryFailureRollsBackSoTheNextCallRetriesDiscovery() = runBlocking {
        val p = publisher()
        statusFor = { 500 }
        assertFalse(p.sendBattery("Radar", 80))
        statusFor = { 200 }
        assertTrue(p.sendBattery("Radar", 80))
        // Count the NEW namespace's discovery only: the retirement path also
        // writes /config topics, under the old namespace.
        assertEquals(
            "discovery retried after rollback",
            2,
            topics.count { it == "homeassistant/sensor/bikeradar_radar_battery/config" },
        )
    }

    @Test fun batteryThrottleSkipsRepeatWithinHeartbeatAndRepublishesOnChange() = runBlocking {
        // Counts the state topic, never `topics.size`: the first publish leaves
        // the stale-discovery retirement in flight by design, so the total keeps
        // growing on another thread and a size comparison measures that race
        // rather than the throttle. Each send is awaited, so a count is taken
        // after the send it is about has run.
        val p = publisher()
        val state = "bikeradar/radar/battery"
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals("the first reading publishes", 1, topics.count { it == state })
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals("same pct within heartbeat is throttled", 1, topics.count { it == state })
        assertTrue(p.sendBattery("Radar", 81))
        assertEquals("a pct change re-publishes", 2, topics.count { it == state })
    }

    @Test fun aBatteryReadWithNothingNewSkipsThePublishAndArmsTheThrottle() = runBlocking {
        // The dashcam probe reads every few seconds while its alarm waits; the
        // reader arms its own throttle on true.
        val p = publisher()
        val state = "bikeradar/cam/battery"
        assertTrue(p.sendBattery("Cam", 70))
        assertTrue("nothing new: skipped, and still true", p.sendBattery("Cam", 70))
        assertEquals(1, topics.count { it == state })
        statusFor = { 500 }
        assertFalse("a change that fails to send says so", p.sendBattery("Cam", 69))
        statusFor = { 200 }
        assertTrue(p.sendBattery("Cam", 69))
        assertEquals("the failed value was not recorded, so it is sent again", 3, topics.count { it == state })
    }

    // ── ride edge ────────────────────────────────────────────────────────────

    @Test fun rideEdgePublishesToTheRideEdgeTopic() {
        // The timestamp is opaque to the publisher (forwarded into the payload);
        // the test only pins that the edge topic gets published.
        publisher().publishRideEdgeIfHa("started", "stamp")
        awaitTopic { it == "bikeradar/ride/edge" }
    }

    @Test fun rideEdgeReportsItsOutcomeToTheBus() {
        statusFor = { 401 }
        publisher().publishRideEdgeIfHa("started", "stamp")
        awaitTopic { it == "bikeradar/ride/edge" }
        // Fire-and-forget, so wait for the report rather than assuming it has
        // landed by the time the topic appears.
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline &&
            HaHealthBus.families.value[HaFamily.RIDE_EDGE] !is HaHealth.Error
        ) {
            Thread.sleep(10)
        }
        val health = HaHealthBus.families.value[HaFamily.RIDE_EDGE]
        assertTrue("a failed ride edge must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.AUTH, (health as HaHealth.Error).cause)
    }

    // ── ride summary ─────────────────────────────────────────────────────────

    private fun changedStats() = { RideStatsAccumulator().apply { observeAlertCue("beep") } }

    @Test fun rideSummaryPublishesWhenChangedThenIsIdempotent() = runBlocking {
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        val p = publisher(
            rideStats = { stats },
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { macMap("AA:BB:CC:DD:EE:FF", "radar") },
            loadKnownDevices = { listOf("Radar" to "AA:BB:CC:DD:EE:FF") },
        )
        p.publishRideSummaryIfChanged()
        val afterFirst = topics.size
        assertTrue("a changed ride summary publishes", afterFirst > 0)
        // This stream reported nothing at all before, so a failing ride
        // summary was invisible on every surface.
        assertEquals(
            HaHealth.Ok,
            HaHealthBus.families.value[HaFamily.RIDE_SUMMARY],
        )
        // The state sent with its discovery goes once more on the next call.
        p.publishRideSummaryIfChanged()
        val afterSecond = topics.size
        assertTrue(afterSecond > afterFirst)
        p.publishRideSummaryIfChanged()
        assertEquals("an unchanged summary does not re-publish", afterSecond, topics.size)
    }

    /** Home Assistant subscribes to a new config's state topic only after a
     *  short wait, so an unretained state sent straight after it can be lost. */
    @Test fun theStateSentWithItsDiscoveryIsSentAgainOnTheNextCall() = runBlocking {
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        val p = publisher(
            rideStats = { stats },
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { macMap("AA:BB:CC:DD:EE:FF", "radar") },
        )
        val state = "bikeradar/radar/ride_summary/state"
        p.publishRideSummaryIfChanged()
        assertEquals(1, topics.count { it == state })
        assertTrue("left to send again", stats.changedSinceLast())
        p.publishRideSummaryIfChanged()
        assertEquals(2, topics.count { it == state })
        assertEquals("the discovery is not sent again", 11, topics.count { it.endsWith("/config") })
        assertFalse(stats.changedSinceLast())
    }

    @Test fun rideSummaryIsNoOpWithoutARadarMac() = runBlocking {
        publisher(rideStats = changedStats(), currentRadarMac = { null }).publishRideSummaryIfChanged()
        assertTrue("nothing published without a radar mac", topics.isEmpty())
    }

    @Test fun rideSummaryIsNoOpWhenSlugUnknown() = runBlocking {
        publisher(
            rideStats = changedStats(),
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { ConcurrentHashMap() }, // no mapping
        ).publishRideSummaryIfChanged()
        assertTrue("nothing published when the slug is unknown", topics.isEmpty())
    }

    @Test fun rideSummaryResolvesSlugViaUppercaseFallbackAndDefaultsDeviceName() = runBlocking {
        // Lower-case live mac, map keyed upper-case -> uppercase fallback resolves;
        // empty known-devices -> deviceName defaults to "radar".
        publisher(
            rideStats = changedStats(),
            currentRadarMac = { "aa:bb:cc:dd:ee:ff" },
            macToSlug = { macMap("AA:BB:CC:DD:EE:FF", "radar") },
            loadKnownDevices = { emptyList() },
        ).publishRideSummaryIfChanged()
        assertTrue(
            "resolved to the radar slug via the uppercase fallback",
            topics.any { it.startsWith("homeassistant/sensor/bikeradar_radar_") },
        )
    }

    @Test fun rideSummaryDiscoveryFailureLeavesItUnpublished() = runBlocking {
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        statusFor = { if (it.endsWith("/config")) 500 else 200 }
        val p = publisher(
            rideStats = { stats },
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { macMap("AA:BB:CC:DD:EE:FF", "radar") },
        )
        p.publishRideSummaryIfChanged()
        assertTrue("discovery failure leaves the summary unpublished (still dirty)", stats.changedSinceLast())
        val state = "bikeradar/radar/ride_summary/state"
        assertFalse("no state before Home Assistant knows the sensors", topics.contains(state))
        assertRideSummaryReadsServerError()

        statusFor = { 200 }
        val refused = topics.count { it.endsWith("/config") }
        p.publishRideSummaryIfChanged()
        assertEquals("the next call sends the discovery again", refused + 11, topics.count { it.endsWith("/config") })
    }

    @Test fun rideSummaryStateFailureDoesNotMarkPublished() = runBlocking {
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        val p = publisher(
            rideStats = { stats },
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { macMap("AA:BB:CC:DD:EE:FF", "radar") },
        )
        p.publishRideSummaryIfChanged()
        // The call that would mark it published, the discovery being done.
        statusFor = { 500 }
        p.publishRideSummaryIfChanged()
        assertTrue("a failed state publish must not mark published", stats.changedSinceLast())
        assertEquals("the failed publish was attempted", 2, topics.count { it == "bikeradar/radar/ride_summary/state" })
        assertRideSummaryReadsServerError()
    }

    private fun assertRideSummaryReadsServerError() {
        val health = HaHealthBus.families.value[HaFamily.RIDE_SUMMARY]
        assertTrue("the failure must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.SERVER_ERROR, (health as HaHealth.Error).cause)
    }

    // ── new credentials while a send is out ──────────────────────────────────

    /** What [family] reads after [send] was answered [status] only once other
     *  credentials had been saved, the publisher told of them as the service
     *  tells it. With [stateOnly] a discovery is accepted at once, so the
     *  answer held is the state publish's. */
    private fun reportedAfterNewCredentials(family: HaFamily, status: Int, stateOnly: Boolean, send: suspend HaPublisher.() -> Unit): HaHealth? = runBlocking {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        statusFor = { topic ->
            if (stateOnly && topic.endsWith("/config")) {
                200
            } else {
                asked.countDown()
                answer.await(5, TimeUnit.SECONDS)
                status
            }
        }
        val job = SupervisorJob()
        val p = publisher(
            rideStats = changedStats(),
            currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
            macToSlug = { macMap("AA:BB:CC:DD:EE:FF", "radar") },
            scope = CoroutineScope(job + Dispatchers.IO),
        )
        val creds = HaCredentials(app)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> p.onHaCredentialsChanged() }
        creds.registerOnChangeListener(listener)
        try {
            val sending = launch(Dispatchers.IO) { p.send() }
            assertTrue(asked.await(5, TimeUnit.SECONDS))
            creds.save("http://127.0.0.1:${server.address.port}", "tok2")
            answer.countDown()
            sending.join()
            job.children.forEach { it.join() }
        } finally {
            creds.unregisterOnChangeListener(listener)
        }
        HaHealthBus.families.value[family]
    }

    @Test fun anAnswerToASendTheOldCredentialsMadeIsNotReportedOnTheNewOnes() {
        val sends = mapOf<HaFamily, suspend HaPublisher.() -> Unit>(
            HaFamily.BATTERY to { sendBattery("Radar", 80) },
            HaFamily.RIDE_EDGE to { publishRideEdgeIfHa("started", "stamp") },
            HaFamily.RIDE_SUMMARY to { publishRideSummaryIfChanged() },
        )
        for ((family, send) in sends) {
            for (status in listOf(500, 200)) {
                for (stateOnly in listOf(false, true)) {
                    assertEquals("$family answered $status, state only $stateOnly", null, reportedAfterNewCredentials(family, status, stateOnly, send))
                }
            }
        }
    }
}
