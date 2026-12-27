// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import es.jjrh.bikeradar.testutil.stopLoops
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The service's wiring of the `ride_final` event: a posted summary's history
 * row reaches Home Assistant on its radar's topic, a ride recovered at a start
 * goes too, marked partial, and with Home Assistant not set up a ride is kept
 * and the baseline moves to it, so setting it up later sends no earlier ride.
 * Against a loopback server, as [EBikeLockServiceTest] does; the publisher's
 * own rules are [HaPublisherRideFinalTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
class RideFinalServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService

    /** Every publish the server received, as (topic, payload). */
    private val published = CopyOnWriteArrayList<Pair<String, String>>()

    private val learned get() = app.getSharedPreferences(Prefs.LEARNED_FILE, Context.MODE_PRIVATE)

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        HaHealthBus.reset()
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        learned.edit().clear().commit()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        executor = Executors.newFixedThreadPool(4)
        server.executor = executor
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            if (body.isNotEmpty()) {
                val json = JSONObject(body)
                published += json.optString("topic") to json.optString("payload")
            }
            val out = "{}".toByteArray()
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
    }

    @After fun tearDown() {
        server.stop(0)
        executor.shutdownNow()
        learned.edit().clear().commit()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        HaHealthBus.reset()
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun haSetUp() = HaCredentials(app).save("http://127.0.0.1:${server.address.port}", "tok")

    private fun waitFor(timeoutMs: Long = 5_000L, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
    }

    private fun events() = published.filter { it.first == EVENT_TOPIC }.map { JSONObject(it.second) }

    private fun discoveries() = published.count { it.first == DISCOVERY_TOPIC }

    /** The server records a publish before it answers, so the publisher has
     *  noted the discovery landing only once it reports so. */
    private fun discoveryLanded() {
        waitFor { HaHealthBus.families.value[HaFamily.RIDE_FINAL] == HaHealth.Ok }
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.RIDE_FINAL])
    }

    private fun rows() = RideHistoryStore({ app.getExternalFilesDir(null) }).readAll()

    /** One meaningful ride on the radar named "Tail Unit 8", to its posted summary. */
    private fun rideToItsSummary(service: BikeRadarService) {
        rideThenRadarOff(service)
        service.maybePostRideSummary(SystemClock.elapsedRealtime() + 181_000L)
    }

    private fun rideThenRadarOff(service: BikeRadarService) {
        service.radarLinkCoordinator.markConnected()
        service.rideStats.observeFrame(
            RadarState(source = DataSource.V2, timestamp = 1L, vehicles = emptyList(), bikeSpeedMs = 5f),
            false,
            TurnStateDecider.State.IDLE,
            radarSlug = "tail_unit_8",
        )
        service.rideStats.observeClosePass(
            ClosePassDetector.Event(
                timestampMs = 1_000L,
                clearanceM = 0.8f,
                side = ClosePassDetector.Side.RIGHT,
                rangeYM = 2f,
                closingSpeedKmh = 30,
                riderSpeedKmh = 20,
                vehicleSize = VehicleSize.CAR,
                emitThresholdM = 1.0f,
                severity = ClosePassDetector.Severity.VERY_CLOSE,
            ),
        )
        service.radarLinkCoordinator.markDisconnected()
    }

    @Test
    fun aPostedSummaryIsSentAsTheRideFinalOfItsRadar() {
        haSetUp()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        // The radar's connection: its attach sends the event discovery.
        val link = service.overlayPipeline.attach(CoroutineScope(Dispatchers.Main), "Tail Unit 8")
        waitFor { discoveries() == 1 }
        link.cancel()
        shadowOf(app.mainLooper).idle()
        assertEquals(1, discoveries())
        discoveryLanded()
        // The summary posts minutes after the radar powers down, with nothing sent meanwhile.
        ShadowSystemClock.advanceBy(Duration.ofMillis(180_000L))
        HaHealthBus.reset()
        rideToItsSummary(service)
        // So the discovery goes again and the event waits a minute from it.
        waitFor { discoveries() == 2 }
        assertEquals(published.map { it.first }.toString(), 2, discoveries())
        discoveryLanded()
        assertEquals(0, events().size)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        service.haPublisher.offerRideFinal()
        waitFor { events().isNotEmpty() }
        val row = rows().single()
        assertEquals("tail_unit_8", row.radarSlug)
        assertEquals(published.map { it.first }.toString(), 1, events().size)
        val event = events().single()
        assertEquals(java.time.Instant.ofEpochMilli(row.startedAtMs).toString(), event.getString("ride_started_at"))
        assertEquals(false, event.getBoolean("partial"))
        assertEquals(1, event.getInt("close_pass_count"))
        controller.destroyAndWait()
    }

    @Test
    fun aRideRecoveredAtAStartGoesToItsRadarMarkedPartial() {
        haSetUp()
        // A start before the ride, as on any install past its first.
        Robolectric.buildService(BikeRadarService::class.java).create().also {
            waitFor { learned.contains("ride_final_baseline") }
        }.destroyAndWait()
        assertTrue(learned.contains("ride_final_baseline"))
        val recovered = RideHistoryRecord(
            startedAtMs = System.currentTimeMillis(),
            endedAtMs = System.currentTimeMillis() + 600_000L,
            overtakes = 5,
            closePasses = 1,
            grazingPasses = 0,
            hgvClosePasses = 0,
            peakClosingKmh = 30,
            closingSpeedP90Kmh = 25,
            distanceKm = 3f,
            exposureSeconds = 600L,
            alertsPerKm = 0.5f,
            tightestPassClearanceM = 1.2f,
            tightestPassClosingKmh = 30,
            partial = true,
            closePassesCounted = true,
            radarSlug = "tail_unit_8",
        )
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(listOf(recovered))
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)).save(listOf("Tail Unit 8" to "AA:BB:CC:00:00:08"))
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        // The start's own pass sends the discovery, under the name the radar was last seen with.
        waitFor { discoveries() == 1 }
        assertEquals(1, discoveries())
        assertEquals(
            "Bike Radar Tail Unit 8",
            JSONObject(published.first { it.first == DISCOVERY_TOPIC }.second).getJSONObject("device").getString("name"),
        )
        discoveryLanded()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        controller.get().haPublisher.offerRideFinal()
        waitFor { events().isNotEmpty() }
        assertEquals(published.map { it.first }.toString(), 1, events().size)
        val event = events().single()
        assertEquals(java.time.Instant.ofEpochMilli(recovered.startedAtMs).toString(), event.getString("ride_started_at"))
        assertEquals(true, event.getBoolean("partial"))
        controller.destroyAndWait()
    }

    /** The app died with the ride in the history and its checkpoint not yet
     *  cleared, before and after Home Assistant had the ride. */
    @Test
    fun aRideAlreadySavedAsTheAppDiedIsReadAndSentOnce() {
        haSetUp()
        Robolectric.buildService(BikeRadarService::class.java).create().also {
            waitFor { learned.contains("ride_final_baseline") }
        }.destroyAndWait()
        val saved = RideHistoryRecord(
            startedAtMs = System.currentTimeMillis(),
            endedAtMs = System.currentTimeMillis() + 600_000L,
            overtakes = 5,
            closePasses = 1,
            grazingPasses = 0,
            hgvClosePasses = 0,
            peakClosingKmh = 30,
            closingSpeedP90Kmh = 25,
            distanceKm = 3f,
            exposureSeconds = 600L,
            alertsPerKm = 0.5f,
            tightestPassClearanceM = 1.2f,
            tightestPassClosingKmh = 30,
            closePassesCounted = true,
            radarSlug = "tail_unit_8",
        )
        KnownDevices(app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)).save(listOf("Tail Unit 8" to "AA:BB:CC:00:00:08"))
        RideHistoryStore({ app.getExternalFilesDir(null) }).append(saved)
        for (start in 1..2) {
            RideCheckpointStore({ app.getExternalFilesDir(null) }).write(listOf(saved))
            HaHealthBus.reset()
            val controller = Robolectric.buildService(BikeRadarService::class.java).create()
            if (start == 1) {
                discoveryLanded()
                ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
                controller.get().haPublisher.offerRideFinal()
                waitFor { events().isNotEmpty() }
            }
            assertEquals("start $start", listOf(saved), rows())
            controller.destroyAndWait()
            assertEquals("start $start", 1, events().size)
        }
    }

    /** Stop scanning with the radar still on leaves the checkpoint as a crash
     *  would. */
    @Test
    fun aServiceStoppedWithTheRadarStillOnFilesTheRideAsPartialAtTheNextStart() {
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        service.radarLinkCoordinator.markConnected()
        service.rideStats.observeClosePass(
            ClosePassDetector.Event(
                timestampMs = 1_000L,
                clearanceM = 0.8f,
                side = ClosePassDetector.Side.RIGHT,
                rangeYM = 2f,
                closingSpeedKmh = 30,
                riderSpeedKmh = 20,
                vehicleSize = VehicleSize.CAR,
                emitThresholdM = 1.0f,
                severity = ClosePassDetector.Severity.VERY_CLOSE,
            ),
        )
        service.maybePostRideSummary(SystemClock.elapsedRealtime())
        controller.destroyAndWait()
        assertEquals("nothing filed by the stop itself", emptyList<RideHistoryRecord>(), rows())
        val next = Robolectric.buildService(BikeRadarService::class.java).create()
        assertEquals(true, rows().single().partial)
        next.destroyAndWait()
    }

    @Test
    fun withNoHomeAssistantARideIsKeptAndTheBaselineMoves() {
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        rideToItsSummary(service)
        val row = rows().single()
        // The check: with no server set up nothing can be published here, so
        // what shows nothing will be sent is the baseline moving to this ride.
        waitFor { learned.getLong("ride_final_baseline", 0L) == row.startedAtMs }
        assertEquals("setting Home Assistant up later sends no earlier ride", row.startedAtMs, learned.getLong("ride_final_baseline", 0L))
        controller.destroyAndWait()
    }

    @Test
    fun aRideSavedAsTheRadarComesBackIsSentOnce() {
        haSetUp()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        val link = service.overlayPipeline.attach(CoroutineScope(Dispatchers.Main), "Tail Unit 8")
        discoveryLanded()
        link.cancel()
        // The send queued at the start has begun, so stopping it leaves the
        // queue free.
        service.stopLoops()
        rideThenRadarOff(service)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        HaHealthBus.reset()
        // The offer made here is what sends the discovery again after the quiet.
        service.radarLinkCoordinator.markConnected()
        discoveryLanded()
        assertEquals(published.map { it.first }.toString(), 2, discoveries())
        assertEquals(0, events().size)
        for (offer in 1..2) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
            service.haPublisher.offerRideFinal()
            waitFor { events().isNotEmpty() }
            assertEquals("offer $offer", 1, events().size)
        }
        val row = rows().single()
        assertEquals(java.time.Instant.ofEpochMilli(row.startedAtMs).toString(), events().single().getString("ride_started_at"))
        assertEquals(false, events().single().getBoolean("partial"))
        controller.destroyAndWait()
        assertEquals(1, events().size)
    }

    /** The history could not be written as the summary posted. */
    @Test
    fun aRideSavedAfterAFailedWriteIsSentOnce() {
        haSetUp()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        val link = service.overlayPipeline.attach(CoroutineScope(Dispatchers.Main), "Tail Unit 8")
        discoveryLanded()
        link.cancel()
        service.stopLoops()
        rideThenRadarOff(service)
        // A folder where the history belongs.
        val history = File(File(app.getExternalFilesDir(null), "ride-history"), "rides.jsonl")
        assertTrue(history.mkdirs())
        ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        service.maybePostRideSummary(SystemClock.elapsedRealtime())
        assertEquals(0, rows().size)
        assertTrue(history.delete())
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        HaHealthBus.reset()
        service.maybePostRideSummary(SystemClock.elapsedRealtime())
        // As above, the offer made here is what sends the discovery again.
        discoveryLanded()
        assertEquals(published.map { it.first }.toString(), 2, discoveries())
        for (offer in 1..2) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
            service.haPublisher.offerRideFinal()
            waitFor { events().isNotEmpty() }
            assertEquals("offer $offer", 1, events().size)
        }
        assertEquals(java.time.Instant.ofEpochMilli(rows().single().startedAtMs).toString(), events().single().getString("ride_started_at"))
        controller.destroyAndWait()
        assertEquals(1, events().size)
    }

    private companion object {
        const val EVENT_TOPIC = "bikeradar/tail_unit_8/ride_final"
        const val DISCOVERY_TOPIC = "homeassistant/event/bikeradar_tail_unit_8_ride_final/config"
    }
}
