// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The service's own wiring of the eBike lock state and drive battery: a frame
 * handed to [BikeRadarService.onEBikeFrame] reaches Home Assistant and is
 * remembered, a start with eBike data on sends what was remembered, new
 * credentials get the lock again, a paused rider's level waits for the pause
 * to end, and switching eBike data off retires both. Against a loopback
 * server, as [HaPublisherHttpTest] does; the publisher's own rules are
 * [HaPublisherTest]'s.
 */
@RunWith(RobolectricTestRunner::class)
class EBikeLockServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService

    /** Every publish the server received, as (topic, payload, retain). */
    private val published = CopyOnWriteArrayList<Triple<String, String, Boolean>>()

    private val url get() = "http://127.0.0.1:${server.address.port}"

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        HaHealthBus.reset()
        EBikeStateBus.reset()
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        app.getSharedPreferences(Prefs.LEARNED_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        executor = Executors.newFixedThreadPool(4)
        server.executor = executor
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            if (body.isNotEmpty()) {
                val json = JSONObject(body)
                published += Triple(json.optString("topic"), json.optString("payload"), json.optBoolean("retain"))
            }
            val out = "{}".toByteArray()
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
        HaCredentials(app).save(url, "tok")
    }

    @After fun tearDown() {
        server.stop(0)
        executor.shutdownNow()
        app.getSharedPreferences(Prefs.LEARNED_FILE, Context.MODE_PRIVATE).edit().clear().commit()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        HaHealthBus.reset()
        EBikeStateBus.reset()
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun waitFor(timeoutMs: Long = 5_000L, done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!done() && System.currentTimeMillis() < deadline) {
            shadowOf(app.mainLooper).idle()
            Thread.sleep(10)
        }
    }

    private fun eBikeDataOn(heard: EBikeLockReport? = null) = Prefs(app).apply {
        eBikeOwnership = EBikeOwnership.YES
        eBikeDataEnabled = true
        ebikeLockHeard = heard
    }

    private fun sent(topic: String) = published.filter { it.first == topic }

    @Test
    fun aLockFrameHandedToOnEBikeFrameReachesHomeAssistantAndIsRemembered() {
        // eBike data on, so the switch-off path never runs here.
        eBikeDataOn()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        shadowOf(app.mainLooper).idle()
        controller.get().onEBikeFrame(LiveDataSnapshot(systemLocked = true))
        waitFor { Prefs(app).ebikeLockDelivered }
        val state = sent(STATE).single()
        assertEquals("Locked or off", JSONObject(state.second).getString("state"))
        assertTrue("the state is retained", state.third)
        assertEquals(true, Prefs(app).ebikeLockHeard?.locked)
        assertEquals(JSONObject(state.second).getString("since"), Prefs(app).ebikeLockHeard?.sinceIso)
        assertTrue(Prefs(app).ebikeLockDelivered)
        controller.destroyAndWait()
    }

    @Test
    fun startingWithEBikeDataOnKeepsTheStoredLockAndSendsItWithItsTime() {
        eBikeDataOn(heard = EBikeLockReport(true, SINCE))
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        // The collector that would retire it on a switch-off has run, and sent it.
        waitFor { sent(STATE).isNotEmpty() }
        assertTrue(EBikeStateBus.stage.value != EBikeStage.NOT_STARTED)
        controller.get().onEBikeFrame(LiveDataSnapshot(systemLocked = true))
        waitFor { sent(STATE).size == 2 }
        val stored = """{"state":"Locked or off","since":"$SINCE"}"""
        assertEquals(listOf(stored, stored), sent(STATE).map { it.second })
        assertEquals("nothing was retired", emptyList<String>(), (sent(CONFIG) + sent(STATE)).map { it.second }.filter { it.isEmpty() })
        assertEquals(EBikeLockReport(true, SINCE), Prefs(app).ebikeLockHeard)
        controller.destroyAndWait()
    }

    /** A state that never reached Home Assistant before the restart is not
     *  left waiting for the bike to be heard again. */
    @Test
    fun aStartWithEBikeDataOnSendsTheStoredLockWithNoFrame() {
        eBikeDataOn(heard = EBikeLockReport(false, SINCE))
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { sent(STATE).isNotEmpty() }
        assertEquals(listOf("""{"state":"Unlocked","since":"$SINCE"}"""), sent(STATE).map { it.second })
        assertEquals(EBikeLockReport(false, SINCE), Prefs(app).ebikeLockHeard)
        controller.destroyAndWait()
    }

    @Test
    fun aStartWithEBikeDataOnSendsNothingForAStoredLockThatLanded() {
        eBikeDataOn(heard = EBikeLockReport(false, SINCE)).ebikeLockDelivered = true
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { EBikeStateBus.stage.value != EBikeStage.NOT_STARTED }
        // Time for a send the start should not have made.
        waitFor(timeoutMs = 500L) { false }
        controller.get().onEBikeFrame(LiveDataSnapshot(systemLocked = true))
        waitFor { sent(STATE).isNotEmpty() }
        assertEquals(listOf("Locked or off"), sent(STATE).map { JSONObject(it.second).getString("state") })
        controller.destroyAndWait()
    }

    @Test
    fun switchingEBikeDataOffRetiresTheLockAndForgetsIt() {
        eBikeDataOn()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        shadowOf(app.mainLooper).idle()
        service.onEBikeFrame(LiveDataSnapshot(systemLocked = true))
        waitFor { sent(STATE).isNotEmpty() && Prefs(app).ebikeLockHeard != null }
        // Robolectric has no bonded eBike, so stand in for a running reader;
        // with no GATT it only backs off.
        val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reader = EBikeStatusReader(app, readerScope, "AA:BB:CC:DD:EE:FF", onSnapshot = {}, openGatt = { _, _, _, _, _ -> null })
        service.ebikeStatusReader = reader
        reader.start()

        Prefs(app).eBikeDataEnabled = false
        assertEquals("deleted at the switch", null, Prefs(app).ebikeLockHeard)
        waitFor { !Prefs(app).ebikeLockRetirePending }
        assertEquals(
            listOf(Triple(CONFIG, "", true), Triple(STATE, "", true)),
            published.filter { (it.first == CONFIG || it.first == STATE) && it.second.isEmpty() },
        )
        assertEquals(null, Prefs(app).ebikeLockHeard)
        readerScope.cancel()
        controller.destroyAndWait()
    }

    @Test
    fun aRadarOnlyStartSendsNoLockAndStoresNone() {
        Prefs(app).eBikeDataEnabled = false
        // Cleared by the retirement every start with eBike data off asks for,
        // so it says the collector has run.
        HaHealthBus.reportError(HaFamily.EBIKE_LOCK, "left from before", HaFailure.AUTH)
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { !HaHealthBus.families.value.containsKey(HaFamily.EBIKE_LOCK) }
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_LOCK))
        assertEquals(emptyList<Triple<String, String, Boolean>>(), published.filter { it.first in setOf(CONFIG, STATE, BATTERY_CONFIG, BATTERY_STATE) })
        assertEquals(null, Prefs(app).ebikeLockHeard)
        assertFalse(Prefs(app).ebikeBatterySent)
        assertFalse(Prefs(app).ebikeLockRetirePending)
        controller.destroyAndWait()
    }

    /** With eBike data on but no bike paired, nothing is sent until a frame
     *  comes, and then the level goes on the eBike's own device. */
    @Test
    fun aDriveBatteryFrameReachesHomeAssistantOnTheEBikesDevice() {
        eBikeDataOn()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { EBikeStateBus.stage.value != EBikeStage.NOT_STARTED }
        waitFor(timeoutMs = 500L) { false }
        assertEquals(emptyList<Triple<String, String, Boolean>>(), published.filter { it.first == BATTERY_CONFIG || it.first == BATTERY_STATE })
        assertFalse(Prefs(app).ebikeBatterySent)
        controller.get().onEBikeFrame(LiveDataSnapshot(batterySoc = 72))
        waitFor { sent(BATTERY_STATE).isNotEmpty() }
        assertEquals(listOf(Triple(BATTERY_STATE, "72", true)), sent(BATTERY_STATE))
        val config = JSONObject(sent(BATTERY_CONFIG).single().second)
        assertEquals("bikeradar_ebike_soc", config.getString("unique_id"))
        assertEquals("Bike Radar eBike", config.getJSONObject("device").getString("name"))
        assertTrue(Prefs(app).ebikeBatterySent)
        controller.destroyAndWait()
    }

    @Test
    fun aDriveBatteryIsNotSentWhileAlertsArePausedAndGoesWhenThePauseEnds() {
        eBikeDataOn().pausedUntilEpochMs = System.currentTimeMillis() + 3_600_000L
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        shadowOf(app.mainLooper).idle()
        controller.get().onEBikeFrame(LiveDataSnapshot(batterySoc = 72))
        waitFor(timeoutMs = 500L) { false }
        assertEquals(emptyList<Triple<String, String, Boolean>>(), sent(BATTERY_STATE))
        Prefs(app).pausedUntilEpochMs = 0L
        // A level the paused frame did not carry, so a paused offer would show as a second send.
        controller.get().onEBikeFrame(LiveDataSnapshot(batterySoc = 71))
        waitFor { sent(BATTERY_STATE).any { it.second == "71" } }
        assertEquals(listOf("71"), sent(BATTERY_STATE).map { it.second })
        controller.destroyAndWait()
    }

    /** The bike sent a level and never a lock: the switch-off still removes
     *  the battery's entity, with the lock's. */
    @Test
    fun switchingEBikeDataOffRetiresADriveBatterySentWithNoLock() {
        eBikeDataOn()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        shadowOf(app.mainLooper).idle()
        controller.get().onEBikeFrame(LiveDataSnapshot(batterySoc = 72))
        // Until the level's send has returned, so the switch-off does not overlap it.
        waitFor { HaHealthBus.families.value[HaFamily.EBIKE_BATTERY] == HaHealth.Ok }
        assertTrue(Prefs(app).ebikeBatterySent)
        Prefs(app).eBikeDataEnabled = false
        assertTrue("marked at the switch", Prefs(app).ebikeLockRetirePending)
        waitFor { !Prefs(app).ebikeLockRetirePending }
        assertEquals(
            listOf(Triple(CONFIG, "", true), Triple(STATE, "", true), Triple(BATTERY_CONFIG, "", true), Triple(BATTERY_STATE, "", true)),
            published.filter { it.second.isEmpty() && it.first in setOf(CONFIG, STATE, BATTERY_CONFIG, BATTERY_STATE) },
        )
        assertFalse(Prefs(app).ebikeBatterySent)
        controller.destroyAndWait()
    }

    @Test
    fun newCredentialsGetTheLockAgain() {
        eBikeDataOn()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        shadowOf(app.mainLooper).idle()
        controller.get().onEBikeFrame(LiveDataSnapshot(systemLocked = true))
        waitFor { sent(STATE).isNotEmpty() }
        HaCredentials(app).save(url, "tok2")
        waitFor { sent(STATE).size == 2 }
        assertEquals(2, sent(CONFIG).size)
        assertEquals(sent(STATE)[0].second, sent(STATE)[1].second)
        controller.destroyAndWait()
    }

    /** With scanning stopped nobody hears the save, so the next start sends it. */
    @Test
    fun credentialsSavedWithNoServiceRunningGetTheLockAtTheNextStart() {
        eBikeDataOn(heard = EBikeLockReport(false, SINCE))
        val first = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { Prefs(app).ebikeLockDelivered }
        first.destroyAndWait()

        HaCredentials(app).save(url, "tok")
        assertTrue("the same values again change nothing", Prefs(app).ebikeLockDelivered)
        HaCredentials(app).save(url, "tok2")
        val next = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { sent(STATE).size == 2 }
        val stored = """{"state":"Unlocked","since":"$SINCE"}"""
        assertEquals(listOf(stored, stored), sent(STATE).map { it.second })
        assertEquals("after its discovery", 2, sent(CONFIG).size)
        next.destroyAndWait()
    }

    /** Switched off while no service ran: the state is gone at once, and the
     *  next start retires what Home Assistant holds. */
    @Test
    fun startingWithEBikeDataOffRetiresWhatTheSwitchOffLeftPending() {
        Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
            ebikeLockHeard = EBikeLockReport(true, SINCE)
            eBikeDataEnabled = false
        }
        assertEquals(null, Prefs(app).ebikeLockHeard)
        assertTrue(Prefs(app).ebikeLockRetirePending)
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { !Prefs(app).ebikeLockRetirePending }
        assertEquals(
            listOf(Triple(CONFIG, "", true), Triple(STATE, "", true)),
            published.filter { it.first == CONFIG || it.first == STATE },
        )
        controller.destroyAndWait()
    }

    /** A retirement still pending at a start with eBike data on waits for
     *  the next switch-off, which runs it. */
    @Test
    fun aStartWithEBikeDataOnKeepsAPendingRetirementForTheNextSwitchOff() {
        Prefs(app).apply {
            eBikeOwnership = EBikeOwnership.YES
            eBikeDataEnabled = true
            ebikeLockHeard = EBikeLockReport(true, SINCE)
            eBikeDataEnabled = false
            eBikeDataEnabled = true
        }
        assertTrue(Prefs(app).ebikeLockRetirePending)
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        waitFor { EBikeStateBus.stage.value != EBikeStage.NOT_STARTED }
        // Time for a send the start should not have made.
        waitFor(timeoutMs = 500L) { false }
        assertTrue("kept at the start", Prefs(app).ebikeLockRetirePending)
        assertEquals(emptyList<Triple<String, String, Boolean>>(), published.filter { it.first == CONFIG || it.first == STATE })
        Prefs(app).eBikeDataEnabled = false
        waitFor { !Prefs(app).ebikeLockRetirePending }
        assertEquals(
            listOf(Triple(CONFIG, "", true), Triple(STATE, "", true)),
            published.filter { it.first == CONFIG || it.first == STATE },
        )
        controller.destroyAndWait()
    }

    private companion object {
        const val STATE = "bikeradar/ebike/lock"
        const val CONFIG = "homeassistant/sensor/bikeradar_ebike_lock_state/config"
        const val BATTERY_STATE = "bikeradar/ebike/drive_battery"
        const val BATTERY_CONFIG = "homeassistant/sensor/bikeradar_ebike_soc/config"
        const val SINCE = "1970-01-01T10:00:00Z"
    }
}
