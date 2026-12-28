// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap

/**
 * The optional-HA contract (with HA unconfigured every publish path sends
 * nothing), the battery send's throttle and health reporting, the front-light
 * mode send and the eBike lock state and drive battery sends, against a
 * [RecordingHaClient].
 * Robolectric for HaCredentials' SharedPreferences + the in-memory cryptor.
 * The wire format is HaClient's own tests'.
 *
 * The configured publisher runs on `backgroundScope`, whose work
 * `advanceUntilIdle` skips, so these tests pump it with `runCurrent`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HaPublisherTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        HaHealthBus.reset()
    }

    @After fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        HaHealthBus.reset()
    }

    private fun publisher(
        creds: HaCredentials = HaCredentials(app),
        rideStats: () -> RideStatsAccumulator = { RideStatsAccumulator() },
    ) = HaPublisher(
        scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
        creds = creds,
        rideStats = rideStats,
        currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
        macToSlug = { ConcurrentHashMap<String, String>().apply { put("AA:BB:CC:DD:EE:FF", "radar") } },
        loadKnownDevices = { listOf("radar" to "AA:BB:CC:DD:EE:FF") },
        slug = { it.lowercase(java.util.Locale.ROOT) },
    )

    private fun configured(ha: RecordingHaClient, scope: CoroutineScope, wallClock: () -> Long = { 1_000_000L }) = HaPublisher(
        scope = scope,
        creds = HaCredentials(app),
        rideStats = { RideStatsAccumulator() },
        currentRadarMac = { null },
        macToSlug = { ConcurrentHashMap() },
        loadKnownDevices = { emptyList() },
        slug = { it.lowercase(java.util.Locale.ROOT) },
        newClient = { _, _ -> ha },
        wallClock = wallClock,
    )

    @Test fun publishBatteryReturnsTrueWhenHaNotConfigured() {
        // The deliberate no-op-success: an unconfigured HA must report success
        // so the caller arms its 5-min read throttle and the next sighting of
        // the device does not read it again.
        val ok = runBlocking { publisher().sendBattery("Radar", 80) }
        assertTrue("unconfigured battery publish must report success", ok)
    }

    @Test fun rideSummaryShortCircuitsBeforeTouchingStatsWhenHaNotConfigured() {
        // The HA-configured gate runs first, so an unconfigured rider never even
        // reads the ride-stats accumulator.
        var statsRead = false
        runBlocking {
            publisher(
                rideStats = {
                    statsRead = true
                    RideStatsAccumulator()
                },
            ).publishRideSummaryIfChanged()
        }
        assertFalse("ride-stats must not be consulted when HA is unconfigured", statsRead)
    }

    // ── the battery send ─────────────────────────────────────────────────────

    @Test fun aChangedBatteryLevelIsSent() = runTest {
        val ha = RecordingHaClient()
        val p = configured(ha, backgroundScope)
        assertTrue(p.sendBattery("Radar", 80))
        assertTrue(p.sendBattery("Radar", 79))
        assertEquals(listOf("80", "79"), ha.batteryStates("radar"))
        assertEquals(1, ha.batteryDiscoveries("radar"))
    }

    @Test fun anUnchangedLevelIsSentAgainOnlyAtTheFiveMinuteHeartbeat() = runTest {
        val ha = RecordingHaClient()
        var now = 1_000_000L
        val p = configured(ha, backgroundScope) { now }
        assertTrue(p.sendBattery("Radar", 80))
        now = 1_299_999L
        assertTrue("nothing new is still a success", p.sendBattery("Radar", 80))
        assertEquals(listOf("80"), ha.batteryStates("radar"))
        now = 1_300_000L
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals(listOf("80", "80"), ha.batteryStates("radar"))
    }

    @Test fun aFailedSendIsRetriedByTheNextReadingAndNotBeforeIt() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> !topic.endsWith("/battery") }
        val p = configured(ha, backgroundScope)
        assertFalse(p.sendBattery("Radar", 80))
        runCurrent()
        assertEquals("no send without a new reading", listOf("80"), ha.batteryStates("radar"))
        ha.answer = { _, _ -> true }
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals("the failure was not recorded as sent", listOf("80", "80"), ha.batteryStates("radar"))
    }

    @Test fun aFailedSendReportsItsCauseAndASuccessReportsOk() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.AUTH
        ha.answer = { topic, _ -> !topic.endsWith("/battery") }
        val p = configured(ha, backgroundScope)
        assertFalse(p.sendBattery("Radar", 80))
        val health = HaHealthBus.families.value[HaFamily.BATTERY]
        assertTrue("a failed send must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.AUTH, (health as HaHealth.Error).cause)
        ha.answer = { _, _ -> true }
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.BATTERY])
    }

    @Test fun aFailedOfferReportsItsCause() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.HOST_UNREACHABLE
        ha.answer = { topic, _ -> !topic.endsWith("/battery") }
        val p = configured(ha, backgroundScope)
        p.offerBattery("Radar", 80)
        runCurrent()
        val health = HaHealthBus.families.value[HaFamily.BATTERY]
        assertTrue("a failed send must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.HOST_UNREACHABLE, (health as HaHealth.Error).cause)
    }

    // ── one send in flight per device ────────────────────────────────────────

    /** Holds the state send of [payload] until [release] completes. */
    private fun hangState(ha: RecordingHaClient, payload: String, release: CompletableDeferred<Unit>) {
        ha.answer = { topic, sent ->
            if (topic == "bikeradar/radar/battery" && sent == payload) release.await()
            true
        }
    }

    @Test fun offersDuringAHungSendCollapseToTheNewest() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangState(ha, "80", release)
        val p = configured(ha, backgroundScope)
        p.offerBattery("Radar", 80)
        runCurrent()
        p.offerBattery("Radar", 79)
        p.offerBattery("Radar", 78)
        runCurrent()
        assertEquals("one send at a time", listOf("80"), ha.batteryStates("radar"))
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("80", "78"), ha.batteryStates("radar"))
        assertEquals(1, ha.batteryDiscoveries("radar"))
    }

    @Test fun aSupersededReadingGetsTheResultOfTheSendThatReplacedIt() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == "bikeradar/radar/battery" && sent == "80") release.await()
            !(topic == "bikeradar/radar/battery" && sent == "78")
        }
        val p = configured(ha, backgroundScope)
        val first = async { p.sendBattery("Radar", 80) }
        runCurrent()
        val superseded = async { p.sendBattery("Radar", 79) }
        val newest = async { p.sendBattery("Radar", 78) }
        runCurrent()
        release.complete(Unit)
        assertTrue(first.await())
        assertFalse(superseded.await())
        assertFalse(newest.await())
        assertEquals(listOf("80", "78"), ha.batteryStates("radar"))
    }

    @Test fun aRepeatOfTheReadingInFlightIsNotSentAgain() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangState(ha, "80", release)
        val p = configured(ha, backgroundScope)
        p.offerBattery("Radar", 80)
        runCurrent()
        p.offerBattery("Radar", 80)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("80"), ha.batteryStates("radar"))
    }

    @Test fun aHungSendForOneDeviceDoesNotHoldAnothers() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangState(ha, "80", release)
        val p = configured(ha, backgroundScope)
        p.offerBattery("Radar", 80)
        runCurrent()
        p.offerBattery("Cam", 70)
        runCurrent()
        assertEquals(listOf("70"), ha.batteryStates("cam"))
        release.complete(Unit)
    }

    @Test fun aCancelledSendCancelsItsWaitersAndALaterOfferStartsAgain() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        hangState(ha, "80", release)
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val p = configured(ha, scope)
        val inFlight = async { runCatching { p.sendBattery("Radar", 80) } }
        runCurrent()
        val waiting = async { runCatching { p.sendBattery("Radar", 79) } }
        runCurrent()
        requireNotNull(scope.coroutineContext[Job]).children.forEach { it.cancel() }
        runCurrent()
        assertTrue(inFlight.await().exceptionOrNull() is CancellationException)
        assertTrue(waiting.await().exceptionOrNull() is CancellationException)
        p.offerBattery("Radar", 78)
        runCurrent()
        assertEquals(listOf("80", "78"), ha.batteryStates("radar"))
    }

    @Test fun aSendThatThrowsDoesNotStopTheNext() = runTest {
        val ha = RecordingHaClient()
        var thrown = false
        ha.answer = { topic, _ ->
            if (topic == "bikeradar/radar/battery" && !thrown) {
                thrown = true
                throw IllegalStateException("thrown by the test")
            }
            true
        }
        val p = configured(ha, backgroundScope)
        assertFalse(p.sendBattery("Radar", 80))
        assertTrue(p.sendBattery("Radar", 79))
        assertEquals(listOf("80", "79"), ha.batteryStates("radar"))
    }

    // ── the front-light mode send ────────────────────────────────────────────

    @Test fun aFailedFrontModeDiscoveryIsSentAgainWithTheNextMode() = runTest {
        val ha = RecordingHaClient()
        var refuse = true
        ha.answer = { topic, _ -> !(refuse && topic == ha.frontModeDiscoveryTopic("cam")) }
        val p = configured(ha, backgroundScope)
        p.offerFrontMode({ ha }, "cam", "Cam", null)
        runCurrent()
        refuse = false
        p.offerFrontMode({ ha }, "cam", "Cam", "LOW")
        runCurrent()
        p.offerFrontMode({ ha }, "cam", "Cam", "OFF")
        runCurrent()
        assertEquals("sent again after the refusal, then never", 2, ha.frontModeDiscoveries("cam"))
        assertEquals(listOf("LOW", "OFF"), ha.frontModeStates("cam"))
    }

    @Test fun aDiscoveryOnlyOfferDoesNotReplaceAWaitingMode() = runTest {
        // A camera reconnecting while a send hangs offers its discovery alone.
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == "bikeradar/cam/front_mode") release.await()
            true
        }
        val p = configured(ha, backgroundScope)
        p.offerFrontMode({ ha }, "cam", "Cam", "LOW")
        runCurrent()
        p.offerFrontMode({ ha }, "cam", "Cam", "OFF")
        p.offerFrontMode({ ha }, "cam", "Cam", null)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("LOW", "OFF"), ha.frontModeStates("cam"))
    }

    @Test fun theFrontModeGoesToTheClientCurrentWhenItsSendRuns() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic == "bikeradar/cam/front_mode") release.await()
            true
        }
        var current: HaClient = before
        val p = configured(RecordingHaClient(), backgroundScope)
        p.offerFrontMode({ current }, "cam", "Cam", "LOW")
        runCurrent()
        p.offerFrontMode({ current }, "cam", "Cam", "OFF")
        current = after
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("LOW"), before.frontModeStates("cam"))
        assertEquals(listOf("OFF"), after.frontModeStates("cam"))
    }

    @Test fun aHungBatterySendDoesNotHoldTheSameDevicesFrontMode() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == "bikeradar/cam/battery") release.await()
            true
        }
        val p = configured(ha, backgroundScope)
        p.offerBattery("Cam", 80)
        runCurrent()
        p.offerFrontMode({ ha }, "cam", "Cam", "LOW")
        runCurrent()
        assertEquals(listOf("LOW"), ha.frontModeStates("cam"))
        release.complete(Unit)
        runCurrent()
    }

    @Test fun anUnconfiguredClientIsSentNoFrontMode() = runTest {
        val ha = RecordingHaClient(baseUrl = "")
        val p = configured(RecordingHaClient(), backgroundScope)
        p.offerFrontMode({ ha }, "cam", "Cam", "LOW")
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
    }

    // ── the eBike lock state ─────────────────────────────────────────────────

    private val memory = EBikeLockMemory()

    private var stored: EBikeLockReport?
        get() = memory.heard
        set(v) {
            memory.heard = v
        }

    /** How many clients the publisher built: one per eBike send that ran,
     *  retries included, whether or not it published anything. */
    private var clients = 0

    private var paused = false

    private fun lockPublisher(ha: RecordingHaClient, scope: CoroutineScope, client: () -> RecordingHaClient = { ha }) = HaPublisher(
        scope = scope,
        creds = HaCredentials(app),
        rideStats = { RideStatsAccumulator() },
        currentRadarMac = { null },
        macToSlug = { ConcurrentHashMap() },
        loadKnownDevices = { emptyList() },
        slug = { it.lowercase(java.util.Locale.ROOT) },
        newClient = { _, _ ->
            clients++
            client()
        },
        lockMemory = memory,
        isPaused = { paused },
    )

    private fun locked(t: String) = """{"state":"Locked or off","since":"$t"}"""

    private fun unlocked(t: String) = """{"state":"Unlocked","since":"$t"}"""

    private val t1 = "1970-01-01T10:00:01Z"
    private val t2 = "1970-01-01T10:00:02Z"
    private val t3 = "1970-01-01T10:00:03Z"

    private val config = RecordingHaClient.LOCK_CONFIG_TOPIC
    private val state = RecordingHaClient.LOCK_STATE_TOPIC
    private val batteryConfig = RecordingHaClient.BATTERY_CONFIG_TOPIC
    private val batteryState = RecordingHaClient.BATTERY_STATE_TOPIC

    /** What a retirement that lands sends: the lock's entity and state, then the drive battery's. */
    private val retired = listOf(config to "", state to "", batteryConfig to "", batteryState to "")

    @Test fun aLockIsSentAfterItsDiscoveryAndRemembered() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(listOf(config, state), ha.sends.map { it.first })
        assertEquals(listOf(locked(t1)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t1), stored)
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_LOCK])
    }

    @Test fun theLockDiscoveryGoesOncePerServiceLifetime() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(false, t2)
        runCurrent()
        assertEquals(1, ha.lockDiscoveries())
        assertEquals(listOf(locked(t1), unlocked(t2)), ha.lockStates())
    }

    @Test fun lockOffersDuringAHungSendCollapseToTheNewest() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent == locked(t1)) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(false, t2)
        p.offerEBikeLock(true, t3)
        runCurrent()
        assertEquals("one send at a time", listOf(locked(t1)), ha.lockStates())
        release.complete(Unit)
        runCurrent()
        // The bike was unlocked in between, so the newest time goes too.
        assertEquals(listOf(locked(t1), locked(t3)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t3), stored)
    }

    @Test fun aFailedLockSendIsRetriedOnABackoffWithNoNewOffer() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.SERVER_ERROR
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        val health = HaHealthBus.families.value[HaFamily.EBIKE_LOCK]
        assertTrue("a failed state publish must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.SERVER_ERROR, (health as HaHealth.Error).cause)
        // Attempts at 0 s, then 5 s, 15 s and 60 s after each failure, then every 5 min.
        for ((afterMs, attempts) in listOf(4_999L to 1, 1L to 2, 14_999L to 2, 1L to 3, 59_999L to 3, 1L to 4, 299_999L to 4, 1L to 5, 300_000L to 6)) {
            advanceTimeBy(afterMs)
            runCurrent()
            assertEquals("after $afterMs ms more", attempts, ha.lockStates().size)
        }
        ha.answer = { _, _ -> true }
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(7, ha.lockStates().size)
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_LOCK])
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("delivered, so no more retries", 7, ha.lockStates().size)
    }

    @Test fun aLockSendThatThrowsIsRetriedWithNoNewOffer() = runTest {
        val ha = RecordingHaClient()
        var thrown = false
        ha.answer = { topic, _ ->
            if (topic == state && !thrown) {
                thrown = true
                throw IllegalStateException("thrown by the test")
            }
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(listOf(locked(t1)), ha.lockStates())
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(listOf(locked(t1), locked(t1)), ha.lockStates())
    }

    @Test fun aLockSendThatThrowsIsReportedToTheBus() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ ->
            if (topic == state) throw IllegalStateException("thrown by the test")
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        val health = HaHealthBus.families.value[HaFamily.EBIKE_LOCK]
        assertTrue("a send that threw must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.UNKNOWN, (health as HaHealth.Error).cause)
        assertFalse("the exception's message stays out of it", health.message.contains("thrown by the test"))
    }

    /** One test per cause: dropping any one from the set fails its own. */
    private fun TestScope.assertAFailureNoRetryCanFixIsNotRetried(cause: HaFailure) {
        val ha = RecordingHaClient()
        ha.failure = cause
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("not retried after $cause", 1, ha.lockStates().size)
        assertEquals(cause, (HaHealthBus.families.value[HaFamily.EBIKE_LOCK] as HaHealth.Error).cause)
        assertEquals("kept for new credentials or the next start", EBikeLockReport(true, t1), stored)
    }

    @Test fun aRefusedTokenIsNotRetried() = runTest { assertAFailureNoRetryCanFixIsNotRetried(HaFailure.AUTH) }

    @Test fun aRefusedTokenOnTheDiscoveryIsNotRetried() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.AUTH
        ha.answer = { topic, _ -> topic != config }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("not retried", 1, ha.lockDiscoveries())
        assertEquals(emptyList<String>(), ha.lockStates())
    }

    /** Home Assistant answers before its MQTT integration has set up, so this can pass. */
    @Test fun aMissingMqttIntegrationIsRetried() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.MQTT_MISSING
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, ha.lockStates().size)
    }

    @Test fun anInvalidUrlIsNotRetried() = runTest { assertAFailureNoRetryCanFixIsNotRetried(HaFailure.URL_INVALID) }

    @Test fun aUrlRefusedAsInsecureIsNotRetried() = runTest { assertAFailureNoRetryCanFixIsNotRetried(HaFailure.INSECURE_REFUSED) }

    @Test fun newCredentialsSendAgainAfterAFailureNoRetryCanFix() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.AUTH
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        ha.answer = { _, _ -> true }
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(locked(t1), locked(t1)), ha.lockStates())
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_LOCK])
    }

    @Test fun aFailedSendWithAnotherWaitingBehindItLeavesOneRetry() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent == locked(t1)) release.await()
            topic != state
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(false, t2)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(locked(t1), unlocked(t2)), ha.lockStates())
        // One retry is due 15 s after the two failures, the next a minute after it.
        advanceTimeBy(59_999L)
        runCurrent()
        assertEquals("one retry, not one per failed send", 3, ha.lockStates().size)
    }

    @Test fun aRetirementThatRemovesTheEntityButFailsSendsTheDiscoveryAgain() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        // The config is emptied, then the state publish fails.
        ha.answer = { topic, sent -> !(topic == state && sent.isEmpty()) }
        p.retireEBikeLock()
        runCurrent()
        ha.answer = { _, _ -> true }
        p.offerEBikeLock(false, t2)
        runCurrent()
        assertEquals(2, ha.lockDiscoveries())
        assertEquals(listOf(locked(t1), "", unlocked(t2)), ha.lockStates())
    }

    @Test fun aNewOfferStartsTheBackoffAgain() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        advanceTimeBy(5_000L)
        runCurrent()
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals("three attempts; the next would wait a minute", 3, ha.lockStates().size)
        p.offerEBikeLock(false, t2)
        runCurrent()
        assertEquals(4, ha.lockStates().size)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("the new state's first retry comes 5 s after it fails", 5, ha.lockStates().size)
    }

    @Test fun aNewerOfferDuringTheBackoffIsWhatGetsSentAndNeverTheFailedOne() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, sent -> !(topic == state && sent == locked(t1)) }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(false, t2)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(listOf(locked(t1), unlocked(t2)), ha.lockStates())
        assertEquals(EBikeLockReport(false, t2), stored)
    }

    @Test fun aFailedLockDiscoveryHoldsTheStateBackAndIsRetried() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.HOST_UNREACHABLE
        var refuse = true
        ha.answer = { topic, _ -> !(refuse && topic == config) }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(emptyList<String>(), ha.lockStates())
        val health = HaHealthBus.families.value[HaFamily.EBIKE_LOCK]
        assertTrue("a failed discovery must reach the bus, got $health", health is HaHealth.Error)
        assertEquals(HaFailure.HOST_UNREACHABLE, (health as HaHealth.Error).cause)
        refuse = false
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, ha.lockDiscoveries())
        assertEquals(listOf(locked(t1)), ha.lockStates())
    }

    @Test fun aLockIsMarkedDeliveredOnlyOnceItsStateLands() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertFalse("its discovery landed, its state did not", memory.delivered)
        ha.answer = { _, _ -> true }
        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(memory.delivered)
    }

    @Test fun aStateLandingAfterANewerOneWasHeardLeavesTheNewerUndelivered() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent == locked(t1)) release.await()
            !(topic == state && sent == unlocked(t2))
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(false, t2)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(locked(t1), unlocked(t2)), ha.lockStates())
        assertFalse(memory.delivered)
    }

    @Test fun aNewStateHeardIsNotDeliveredUntilItLands() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertTrue(memory.delivered)
        ha.answer = { topic, _ -> topic != state }
        p.offerEBikeLock(false, t2)
        runCurrent()
        assertFalse(memory.delivered)
    }

    @Test fun theDeliveredStateHeardAgainAfterARestartStaysDelivered() = runTest {
        stored = EBikeLockReport(true, t1)
        memory.delivered = true
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t2)
        runCurrent()
        assertEquals("sent again, with its stored time", listOf(locked(t1)), ha.lockStates())
        assertTrue(memory.delivered)
    }

    @Test fun aHungLockSendDoesNotHoldABatterySend() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == state) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerBattery("Radar", 80)
        runCurrent()
        assertEquals(listOf(locked(t1)), ha.lockStates())
        assertEquals(listOf("80"), ha.batteryStates("radar"))
        release.complete(Unit)
        runCurrent()
    }

    // ── Home Assistant set up or changed ─────────────────────────────────────

    @Test fun anUnconfiguredHomeAssistantIsSentNoLockAndNoRetryIsTimed() = runTest {
        val ha = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        assertEquals("one send ran, and no retry after it", 1, clients)
        assertFalse(memory.delivered)
    }

    @Test fun aLockHeardBeforeHomeAssistantWasSetUpGoesOutOnceItIs() = runTest {
        val ha = RecordingHaClient()
        var current = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope) { current }
        p.offerEBikeLock(true, t1)
        runCurrent()
        current = ha
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(config, state), ha.sends.map { it.first })
        assertEquals(listOf(locked(t1)), ha.lockStates())
    }

    @Test fun newCredentialsGetTheLockAndItsDiscoveryAgain() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeLock(true, t1)
        runCurrent()
        current = after
        // Saving credentials writes two keys, and the listener hears each.
        p.onHaCredentialsChanged()
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(config, state), after.sends.map { it.first })
        assertEquals(listOf(locked(t1)), after.lockStates())
        assertEquals(listOf(config, state), before.sends.map { it.first })
    }

    @Test fun aDiscoveryInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic == config) release.await()
            true
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeLock(true, t1)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals(1, after.lockDiscoveries())
        assertEquals(listOf(locked(t1)), after.lockStates())
    }

    @Test fun newCredentialsSavedAsASendBuildsItsClientStillGetTheDiscovery() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        var first = true
        lateinit var p: HaPublisher
        p = lockPublisher(before, backgroundScope) {
            if (first) {
                // The save lands after this send has its client, on the old credentials.
                first = false
                current = after
                p.onHaCredentialsChanged()
                before
            } else {
                current
            }
        }
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(1, after.lockDiscoveries())
        assertEquals(listOf(locked(t1)), after.lockStates())
    }

    @Test fun newCredentialsDuringTheBackoffSendAtOnceAndStartItAgain() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(1, ha.lockStates().size)
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals("sent at once, not at the waiting retry", 2, ha.lockStates().size)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("the first retry comes 5 s after the new send fails", 3, ha.lockStates().size)
    }

    @Test fun newCredentialsDuringARetirementsBackoffRetireAtOnce() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        ha.answer = { _, _ -> false }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        ha.answer = { _, _ -> true }
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(config to "") + retired, ha.sends.toList())
        assertFalse(memory.retirePending)
    }

    @Test fun newCredentialsAfterARetirementWithHomeAssistantUnconfiguredSendNothing() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        var current = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope) { current }
        p.retireEBikeLock()
        runCurrent()
        current = ha
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
    }

    @Test fun newCredentialsWithNothingHeardSendNothing() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.onHaCredentialsChanged()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(0, clients)
    }

    @Test fun newCredentialsGetTheNextBatteryReadingAndItsDiscoveryThoughTheLevelIsTheSame() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        assertTrue(p.sendBattery("Radar", 80))
        current = after
        p.onHaCredentialsChanged()
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals(1, after.batteryDiscoveries("radar"))
        assertEquals(listOf("80"), after.batteryStates("radar"))
        assertTrue(p.sendBattery("Radar", 79))
        assertEquals("once, as on the old ones", 1, after.batteryDiscoveries("radar"))
    }

    @Test fun aBatterySendInFlightWhenTheCredentialsChangeDoesNotMarkItsDeviceSentOnTheNewOnes() = runTest {
        // Held at its discovery, then at its state: each marks something when it lands.
        for (held in listOf("homeassistant/sensor/bikeradar_radar_battery/config", "bikeradar/radar/battery")) {
            val before = RecordingHaClient()
            val after = RecordingHaClient()
            val release = CompletableDeferred<Unit>()
            before.answer = { topic, _ ->
                if (topic == held) release.await()
                true
            }
            var current = before
            val p = lockPublisher(before, backgroundScope) { current }
            p.offerBattery("Radar", 80)
            runCurrent()
            current = after
            p.onHaCredentialsChanged()
            release.complete(Unit)
            runCurrent()
            assertTrue(p.sendBattery("Radar", 80))
            assertEquals("held at $held", 1, after.batteryDiscoveries("radar"))
            assertEquals("held at $held", listOf("80"), after.batteryStates("radar"))
        }
    }

    @Test fun newCredentialsSavedAsABatterySendBuildsItsClientStillGetTheDiscovery() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var first = true
        lateinit var p: HaPublisher
        p = lockPublisher(before, backgroundScope) {
            if (first) {
                first = false
                p.onHaCredentialsChanged()
                before
            } else {
                after
            }
        }
        assertTrue(p.sendBattery("Radar", 80))
        assertTrue(p.sendBattery("Radar", 79))
        assertEquals(1, after.batteryDiscoveries("radar"))
    }

    @Test fun homeAssistantSetUpAsABatterySendBuildsItsClientStillGetsThatLevel() = runTest {
        // With none set up the send counts as done, which must not be taken
        // for a level the new Home Assistant holds.
        val none = RecordingHaClient(baseUrl = "")
        val after = RecordingHaClient()
        var first = true
        lateinit var p: HaPublisher
        p = lockPublisher(none, backgroundScope) {
            if (first) {
                first = false
                p.onHaCredentialsChanged()
                none
            } else {
                after
            }
        }
        assertTrue(p.sendBattery("Radar", 80))
        assertTrue(p.sendBattery("Radar", 80))
        assertEquals(1, after.batteryDiscoveries("radar"))
        assertEquals(listOf("80"), after.batteryStates("radar"))
    }

    @Test fun newCredentialsSavedAsAFrontModeSendGetsItsClientStillGetTheDiscovery() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val p = lockPublisher(before, backgroundScope)
        val savedMeanwhile = {
            p.onHaCredentialsChanged()
            before
        }
        p.offerFrontMode(savedMeanwhile, "cam", "Cam", "LOW")
        runCurrent()
        p.offerFrontMode({ after }, "cam", "Cam", "OFF")
        runCurrent()
        assertEquals(1, after.frontModeDiscoveries("cam"))
    }

    @Test fun newCredentialsGetTheFrontModeDiscoveryWithTheNextMode() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerFrontMode({ current }, "cam", "Cam", "LOW")
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        p.offerFrontMode({ current }, "cam", "Cam", "OFF")
        runCurrent()
        assertEquals(1, after.frontModeDiscoveries("cam"))
        assertEquals(listOf("OFF"), after.frontModeStates("cam"))
    }

    @Test fun aFrontModeDiscoveryInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic == before.frontModeDiscoveryTopic("cam")) release.await()
            true
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerFrontMode({ current }, "cam", "Cam", "LOW")
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        p.offerFrontMode({ current }, "cam", "Cam", "OFF")
        runCurrent()
        assertEquals(1, after.frontModeDiscoveries("cam"))
    }

    private fun RecordingHaClient.rideSummaryDiscoveries() = sends.toList().count { it.first.endsWith("/config") }

    private fun summaryPublisher(scope: CoroutineScope, stats: RideStatsAccumulator, client: () -> HaClient) = HaPublisher(
        scope = scope,
        creds = HaCredentials(app),
        rideStats = { stats },
        currentRadarMac = { "AA:BB:CC:DD:EE:FF" },
        macToSlug = { ConcurrentHashMap<String, String>().apply { put("AA:BB:CC:DD:EE:FF", "radar") } },
        loadKnownDevices = { emptyList() },
        slug = { it.lowercase(java.util.Locale.ROOT) },
        newClient = { _, _ -> client() },
    )

    @Test fun newCredentialsGetTheRideSummaryDiscoveryWithItsNextChange() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        val p = summaryPublisher(backgroundScope, stats) { current }
        p.publishRideSummaryIfChanged()
        assertEquals(11, before.rideSummaryDiscoveries())
        current = after
        p.onHaCredentialsChanged()
        stats.observeAlertCue("beep")
        p.publishRideSummaryIfChanged()
        assertEquals(11, after.rideSummaryDiscoveries())
    }

    @Test fun aRideSummaryDiscoveryInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic.endsWith("/config")) release.await()
            true
        }
        var current = before
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        val p = summaryPublisher(backgroundScope, stats) { current }
        val inFlight = async { p.publishRideSummaryIfChanged() }
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        inFlight.await()
        p.publishRideSummaryIfChanged()
        assertEquals(11, after.rideSummaryDiscoveries())
    }

    @Test fun newCredentialsSavedAsARideSummaryBuildsItsClientStillGetTheDiscovery() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var first = true
        lateinit var p: HaPublisher
        val stats = RideStatsAccumulator().apply { observeAlertCue("beep") }
        p = summaryPublisher(backgroundScope, stats) {
            if (first) {
                first = false
                p.onHaCredentialsChanged()
                before
            } else {
                after
            }
        }
        p.publishRideSummaryIfChanged()
        assertEquals(11, before.rideSummaryDiscoveries())
        p.publishRideSummaryIfChanged()
        assertEquals(11, after.rideSummaryDiscoveries())
    }

    // ── after a restart ──────────────────────────────────────────────────────

    @Test fun aRestartHearingTheStoredStateSendsItWithItsStoredTime() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t2)
        runCurrent()
        assertEquals(listOf(config, state), ha.sends.map { it.first })
        assertEquals(listOf(locked(t1)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t1), stored)
    }

    @Test fun aLaterMatchingOfferInTheSameLifetimeGetsItsOwnTime() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t2)
        runCurrent()
        // The same state again with nothing between. In the app that takes
        // eBike data switched off and on, which retires the lock in between
        // (`aMatchingLockAfterAFailedRetirementGetsItsOwnTime`).
        p.offerEBikeLock(true, t3)
        runCurrent()
        assertEquals(listOf(locked(t1), locked(t3)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t3), stored)
    }

    @Test fun aRestartHearingTheOtherStateSendsIt() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(false, t2)
        runCurrent()
        assertEquals(listOf(unlocked(t2)), ha.lockStates())
        assertEquals(EBikeLockReport(false, t2), stored)
    }

    @Test fun aChangeHeardButNeverDeliveredBeforeARestartIsSentAfterIt() = runTest {
        // Home Assistant holds the locked state; the unlock never reaches it.
        stored = EBikeLockReport(true, t1)
        val first = RecordingHaClient()
        first.answer = { topic, _ -> topic != state }
        lockPublisher(first, backgroundScope).offerEBikeLock(false, t2)
        runCurrent()
        assertEquals(EBikeLockReport(false, t2), stored)
        // The service restarts and hears the bike still unlocked.
        val second = RecordingHaClient()
        lockPublisher(second, backgroundScope).offerEBikeLock(false, t3)
        runCurrent()
        assertEquals(listOf(unlocked(t2)), second.lockStates())
    }

    @Test fun aStartSendsAStoredLockThatNeverLandedWithItsStoredTime() = runTest {
        // The bike may not be heard for days.
        stored = EBikeLockReport(false, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        runCurrent()
        assertEquals(listOf(config, state), ha.sends.map { it.first })
        assertEquals(listOf(unlocked(t1)), ha.lockStates())
        assertEquals(EBikeLockReport(false, t1), stored)
        assertTrue(memory.delivered)
    }

    @Test fun aStartSendsNothingForAStoredLockThatLanded() = runTest {
        stored = EBikeLockReport(false, t1)
        memory.delivered = true
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(0, clients)
    }

    @Test fun newCredentialsGetTheStoredLockThatLandedOnTheOldOnes() = runTest {
        stored = EBikeLockReport(false, t1)
        memory.delivered = true
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(unlocked(t1)), ha.lockStates())
    }

    @Test fun aStartWithNothingStoredSendsNothing() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(0, clients)
    }

    @Test fun aSecondResendSendsNothingMore() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        runCurrent()
        p.resendHeardLock()
        runCurrent()
        assertEquals(listOf(locked(t1)), ha.lockStates())
    }

    @Test fun theFirstMatchingOfferAfterAResendKeepsTheStoredTime() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        runCurrent()
        p.offerEBikeLock(true, t2)
        runCurrent()
        assertEquals(listOf(locked(t1), locked(t1)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t1), stored)
    }

    @Test fun aStoredLockThatNewCredentialsDidNotGetIsSentAtTheNextStart() = runTest {
        stored = EBikeLockReport(false, t1)
        memory.delivered = true
        val ha = RecordingHaClient()
        ha.answer = { _, _ -> false }
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        p.onHaCredentialsChanged()
        runCurrent()
        // The service restarts.
        val next = RecordingHaClient()
        lockPublisher(next, backgroundScope).resendHeardLock()
        runCurrent()
        assertEquals(listOf(unlocked(t1)), next.lockStates())
    }

    @Test fun aStartWithEBikeDataOnKeepsAPendingRetirement() = runTest {
        memory.retirePending = true
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertTrue(memory.retirePending)
        assertEquals(0, clients)
    }

    /** Switched off while the retirement cannot land, on at the next start,
     *  off again before any lock is heard: the retirement still runs. */
    @Test fun aRetirementLeftPendingAcrossAStartWithEBikeDataOnRunsAtTheNextSwitchOff() = runTest {
        stored = EBikeLockReport(true, t1)
        val down = RecordingHaClient()
        down.answer = { _, _ -> false }
        lockPublisher(down, backgroundScope).retireEBikeLock()
        runCurrent()
        // The service restarts with eBike data on.
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.resendHeardLock()
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList())
        assertFalse(memory.retirePending)
    }

    /** Back on: the retirement goes on until it lands, and the state it
     *  deleted is not sent, even to new credentials. */
    @Test fun eBikeDataBackOnLetsAFailingRetirementFinish() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        ha.answer = { _, _ -> false }
        p.retireEBikeLock()
        runCurrent()
        val sent = ha.sends.toList()
        assertEquals(config to "", sent.last())
        ha.answer = { _, _ -> true }
        p.resendHeardLock()
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(sent + retired, ha.sends.toList())
        assertFalse(memory.retirePending)
        p.onHaCredentialsChanged()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(sent + retired, ha.sends.toList())
        assertEquals(null, stored)
    }

    // ── retirement ───────────────────────────────────────────────────────────

    @Test fun retiringWithNothingStoredSendsNothingAndTimesNoRetry() = runTest {
        HaHealthBus.reportError(HaFamily.EBIKE_LOCK, "left from before", HaFailure.AUTH)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        assertEquals("one send ran, and no retry after it", 1, clients)
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_LOCK))
        assertEquals(HaHealth.Unknown, HaHealthBus.state.value)
        assertFalse(memory.retirePending)
    }

    @Test fun aStartWithARetirementPendingAndEBikeDataOffRetiresAgain() = runTest {
        memory.retirePending = true
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList())
        assertFalse(memory.retirePending)
    }

    @Test fun retiringAStoredLockEmptiesTheLockAndDriveBatteryTopicsAndForgetsIt() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList())
        assertEquals(listOf(config, state, batteryConfig, batteryState), ha.retained.toList())
        assertEquals(null, stored)
        assertFalse(memory.retirePending)
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_LOCK])
    }

    @Test fun aRetirementWithHomeAssistantUnconfiguredEndsAndSendsNothing() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(null, stored)
        assertFalse(memory.retirePending)
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        assertEquals("one send ran, and no retry after it", 1, clients)
    }

    @Test fun aMatchingLockAfterARetirementWithHomeAssistantUnconfiguredGetsItsOwnTime() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        var current = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope) { current }
        p.retireEBikeLock()
        runCurrent()
        current = ha
        p.offerEBikeLock(true, t2)
        runCurrent()
        assertEquals(listOf(locked(t2)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t2), stored)
    }

    @Test fun aSecondRetirementAfterOneThatSucceededSendsNothing() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList())
    }

    @Test fun aMatchingLockAfterAFailedRetirementGetsItsOwnTime() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        ha.answer = { topic, sent -> !(topic == state && sent.isEmpty()) }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        ha.answer = { _, _ -> true }
        p.offerEBikeLock(true, t2)
        runCurrent()
        assertEquals(listOf("", locked(t2)), ha.lockStates())
        assertEquals(EBikeLockReport(true, t2), stored)
        assertFalse(memory.retirePending)
    }

    @Test fun aRetirementAfterAFailedSendRetriesAtTheFirstWait() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        assertEquals(listOf(locked(t1), ""), ha.lockStates())
        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(2, ha.lockStates().size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals("the retirement's first retry comes 5 s after it fails", listOf(locked(t1), "", ""), ha.lockStates())
    }

    @Test fun aRetirementDeletesTheStoredLockAtOnceEvenIfItFails() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        ha.answer = { _, _ -> false }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        assertEquals("before any send runs", null, stored)
        assertTrue(memory.retirePending)
        runCurrent()
        assertTrue(HaHealthBus.families.value[HaFamily.EBIKE_LOCK] is HaHealth.Error)
        assertTrue("still to retire", memory.retirePending)
    }

    /** As with Home Assistant not set up. */
    @Test fun aRetirementRefusedForItsTokenEndsAndTimesNoRetry() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        ha.failure = HaFailure.AUTH
        ha.answer = { _, _ -> false }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        assertFalse(memory.retirePending)
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("one attempt, and no retry after it", listOf(config to ""), ha.sends.toList())
        assertEquals(HaFailure.AUTH, (HaHealthBus.families.value[HaFamily.EBIKE_LOCK] as HaHealth.Error).cause)
    }

    @Test fun aLockHeardWhileARefusedRetirementRunsIsKept() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        ha.failure = HaFailure.AUTH
        val release = CompletableDeferred<Unit>()
        // The retirement's config publish hangs, then is refused.
        ha.answer = { topic, sent ->
            if (topic == config && sent.isEmpty()) {
                release.await()
                false
            } else {
                true
            }
        }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeLock(false, t2)
        release.complete(Unit)
        runCurrent()
        assertEquals(EBikeLockReport(false, t2), stored)
        assertEquals(listOf(unlocked(t2)), ha.lockStates())
    }

    @Test fun aRetirementRefusedForAReplacedTokenStillRunsOnTheNewOne() = runTest {
        stored = EBikeLockReport(true, t1)
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        before.failure = HaFailure.AUTH
        val release = CompletableDeferred<Unit>()
        before.answer = { _, _ ->
            release.await()
            false
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.retireEBikeLock()
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals(retired, after.sends.toList())
        assertFalse(memory.retirePending)
    }

    @Test fun aRetirementLandingOnReplacedCredentialsStillRunsOnTheNewOnes() = runTest {
        stored = EBikeLockReport(true, t1)
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        // Held at the retirement's last publish.
        before.answer = { topic, _ ->
            if (topic == batteryState) release.await()
            true
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.retireEBikeLock()
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals(retired, after.sends.toList())
        assertFalse(memory.retirePending)
    }

    @Test fun aLockRetirementLandingOnReplacedCredentialsWithALevelWaitingStillRunsOnTheNewOnes() = runTest {
        stored = EBikeLockReport(true, t1)
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic == config) release.await()
            true
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeBattery(72)
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(config, state, batteryConfig, batteryState), after.sends.map { it.first })
        assertEquals(listOf("", ""), after.sends.take(2).map { it.second })
        assertEquals(listOf("72"), after.driveBatteryStates())
        assertFalse(memory.retirePending)
        assertTrue("the next switch-off has the battery entity to remove", memory.batterySent)
    }

    @Test fun homeAssistantSetUpAsARetirementBuildsItsClientStillGetsTheRetirement() = runTest {
        stored = EBikeLockReport(true, t1)
        val none = RecordingHaClient(baseUrl = "")
        val after = RecordingHaClient()
        var first = true
        lateinit var p: HaPublisher
        p = lockPublisher(none, backgroundScope) {
            if (first) {
                // The save lands after this send has its client, with none set up.
                first = false
                p.onHaCredentialsChanged()
                none
            } else {
                after
            }
        }
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, after.sends.toList())
        assertFalse(memory.retirePending)
    }

    @Test fun aFailedRetirementIsRetried() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        var refuse = true
        ha.answer = { topic, sent -> !(refuse && topic == state && sent.isEmpty()) }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        assertEquals(listOf(config to "", state to ""), ha.sends.toList())
        refuse = false
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(listOf(config to "", state to "") + retired, ha.sends.toList())
        assertFalse(memory.retirePending)
    }

    @Test fun aDiscoveryThatLandedWithNoStateIsRetired() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, _ -> topic != state }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(1, ha.lockDiscoveries())
        ha.answer = { _, _ -> true }
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList().takeLast(4))
        assertEquals(null, stored)
        assertFalse(memory.retirePending)
    }

    @Test fun aLockHeardWhileARetirementRunsIsKept() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent.isEmpty()) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeLock(false, t2)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("", unlocked(t2)), ha.lockStates())
        assertEquals(EBikeLockReport(false, t2), stored)
        assertFalse(memory.retirePending)
    }

    @Test fun aLockSentAfterARetirementSendsItsDiscoveryAgain() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeLock(false, t2)
        runCurrent()
        assertEquals(2, ha.lockDiscoveries())
        assertEquals(listOf(locked(t1), "", unlocked(t2)), ha.lockStates())
    }

    @Test fun aRetirementWaitingBehindAHungSendRemovesWhatThatSendDelivered() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent == locked(t1)) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.retireEBikeLock()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(locked(t1), ""), ha.lockStates())
        assertEquals(null, stored)
    }

    // ── the eBike drive battery ──────────────────────────────────────────────

    @Test fun aDriveBatteryLevelIsSentAfterItsDiscovery() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        assertEquals(listOf(batteryConfig, batteryState), ha.sends.map { it.first })
        assertEquals(listOf("72"), ha.driveBatteryStates())
        assertEquals(listOf(batteryConfig, batteryState), ha.retained.toList())
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
        assertTrue("a retirement now has the entity to remove", memory.batterySent)
    }

    @Test fun theDriveBatteryDiscoveryGoesOncePerLifetime() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.offerEBikeBattery(71)
        runCurrent()
        assertEquals(1, ha.driveBatteryDiscoveries())
        assertEquals(listOf("72", "71"), ha.driveBatteryStates())
    }

    @Test fun aDriveBatteryOfferDoesNotReplaceAWaitingLockSend() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent == locked(t1)) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(false, t2)
        p.offerEBikeBattery(70)
        runCurrent()
        assertEquals("behind the hung lock send", emptyList<String>(), ha.driveBatteryStates())
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(locked(t1), unlocked(t2)), ha.lockStates())
        assertEquals(listOf("70"), ha.driveBatteryStates())
    }

    @Test fun anEqualLockOfferedWhileItsSendIsOutIsSentAgain() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, _ ->
            if (topic == state) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeLock(true, t1)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(locked(t1), locked(t1)), ha.lockStates())
    }

    @Test fun aDriveBatteryLevelDoesNotSendTheLockAgain() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeBattery(72)
        runCurrent()
        p.offerEBikeBattery(71)
        runCurrent()
        assertEquals(listOf(locked(t1)), ha.lockStates())
        assertEquals(1, ha.lockDiscoveries())
        assertEquals(listOf("72", "71"), ha.driveBatteryStates())
    }

    @Test fun driveBatteryOffersDuringAHungSendCollapseToTheNewest() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryState && sent == "72") release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.offerEBikeBattery(71)
        p.offerEBikeBattery(70)
        runCurrent()
        assertEquals("one send at a time", listOf("72"), ha.driveBatteryStates())
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("72", "70"), ha.driveBatteryStates())
    }

    @Test fun aFailedDriveBatteryDiscoveryHoldsItsLevelBackAndIsRetriedOnTheBackoff() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.HOST_UNREACHABLE
        var refuse = true
        ha.answer = { topic, _ -> !(refuse && topic == batteryConfig) }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        assertEquals(emptyList<String>(), ha.driveBatteryStates())
        assertEquals(HaFailure.HOST_UNREACHABLE, (HaHealthBus.families.value[HaFamily.EBIKE_BATTERY] as HaHealth.Error).cause)
        refuse = false
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals("sent again with no new level", 2, ha.driveBatteryDiscoveries())
        assertEquals(listOf("72"), ha.driveBatteryStates())
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
    }

    /** Set before the attempt, so a discovery that lands but reports a failure is still retired. */
    @Test fun aDriveBatteryDiscoveryThatFailsIsStillRetiredAtTheSwitchOff() = runTest {
        val ha = RecordingHaClient()
        ha.answer = { topic, sent -> !(topic == batteryConfig && sent.isNotEmpty()) }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        assertEquals(listOf(batteryConfig), ha.sends.map { it.first })
        ha.answer = { _, _ -> true }
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList().drop(1))
        assertFalse(memory.retirePending)
    }

    @Test fun aLockHeardWhileThePauseHoldsALevelGoesAtOnce() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        paused = true
        runCurrent()
        assertFalse("the pause reports nothing", HaHealthBus.families.value.containsKey(HaFamily.EBIKE_BATTERY))
        p.offerEBikeLock(true, t1)
        runCurrent()
        assertEquals(listOf(locked(t1)), ha.lockStates())
        assertEquals(emptyList<String>(), ha.driveBatteryStates())
        assertFalse("nothing for a retirement to remove", memory.batterySent)
        paused = false
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(listOf("72"), ha.driveBatteryStates())
    }

    /** The bike may stream nothing more, so no new offer comes after the pause. */
    @Test fun aLevelWhoseRetryFallsInAPauseGoesAfterThePause() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.HOST_UNREACHABLE
        var down = true
        ha.answer = { topic, _ -> !(down && topic == batteryState) }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        val failed = HaHealthBus.families.value[HaFamily.EBIKE_BATTERY]
        assertEquals(HaFailure.HOST_UNREACHABLE, (failed as HaHealth.Error).cause)
        paused = true
        down = false
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("nothing sent while paused", listOf(batteryConfig, batteryState), ha.sends.map { it.first })
        assertSame("the pause reports nothing", failed, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_LOCK))
        paused = false
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(listOf("72", "72"), ha.driveBatteryStates())
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
    }

    /** The coordinator offers nothing while paused, so this is the order a pause meets a level in. */
    @Test fun aLevelOfferedBeforeAPauseWhosePassRunsInItGoesAfterThePause() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == state && sent == locked(t1)) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeLock(true, t1)
        runCurrent()
        p.offerEBikeBattery(72)
        paused = true
        release.complete(Unit)
        runCurrent()
        assertEquals("nothing sent while paused", listOf(config, state), ha.sends.map { it.first })
        assertFalse("nothing for a retirement to remove", memory.batterySent)
        paused = false
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(listOf("72"), ha.driveBatteryStates())
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("delivered, so no more", listOf("72"), ha.driveBatteryStates())
    }

    @Test fun aPauseStartingDuringTheDriveBatteryDiscoveryHoldsItsLevel() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryConfig && sent.isNotEmpty()) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        paused = true
        release.complete(Unit)
        runCurrent()
        assertEquals("nothing published while paused", emptyList<String>(), ha.driveBatteryStates())
        assertFalse("the pause reports nothing", HaHealthBus.families.value.containsKey(HaFamily.EBIKE_BATTERY))
        paused = false
        advanceTimeBy(300_000L)
        runCurrent()
        assertEquals(listOf("72"), ha.driveBatteryStates())
        assertEquals(1, ha.driveBatteryDiscoveries())
    }

    @Test fun aFailedDriveBatteryLevelIsReported() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.SERVER_ERROR
        ha.answer = { topic, _ -> topic != batteryState }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        assertEquals(HaFailure.SERVER_ERROR, (HaHealthBus.families.value[HaFamily.EBIKE_BATTERY] as HaHealth.Error).cause)
    }

    /** A lock failure the level's retry could never clear. */
    @Test fun aDriveBatterySendThatThrowsIsReportedAsTheBatterysNotTheLocks() = runTest {
        val ha = RecordingHaClient()
        var thrown = false
        ha.answer = { topic, _ ->
            if (topic == batteryState && !thrown) {
                thrown = true
                throw IllegalStateException("thrown by the test")
            }
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_LOCK))
        assertEquals(HaFailure.UNKNOWN, (HaHealthBus.families.value[HaFamily.EBIKE_BATTERY] as HaHealth.Error).cause)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(listOf("72", "72"), ha.driveBatteryStates())
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_LOCK))
    }

    @Test fun newCredentialsGetTheDriveBatteryDiscoveryAgain() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        p.offerEBikeBattery(72)
        runCurrent()
        assertEquals(listOf(batteryConfig, batteryState), after.sends.map { it.first })
        assertEquals(listOf("72"), after.driveBatteryStates())
    }

    @Test fun aDriveBatteryDiscoveryInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic == batteryConfig) release.await()
            true
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals(1, after.driveBatteryDiscoveries())
        assertEquals(listOf("72"), after.driveBatteryStates())
    }

    @Test fun aDriveBatteryStateInFlightWhenTheCredentialsChangeIsSentAgainToTheNewOnes() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { topic, _ ->
            if (topic == batteryState) release.await()
            true
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(batteryConfig, batteryState), after.sends.map { it.first })
        assertEquals(listOf("72"), after.driveBatteryStates())
    }

    @Test fun anUnconfiguredHomeAssistantIsSentNoDriveBattery() = runTest {
        val ha = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        assertFalse("nothing for a retirement to remove", memory.batterySent)
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_BATTERY))
    }

    @Test fun aDriveBatteryLevelOfferedBeforeHomeAssistantWasSetUpGoesOutOnceItIs() = runTest {
        val ha = RecordingHaClient()
        var current = RecordingHaClient(baseUrl = "")
        val p = lockPublisher(ha, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = ha
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(batteryConfig, batteryState), ha.sends.map { it.first })
        assertEquals(listOf("72"), ha.driveBatteryStates())
    }

    @Test fun aDriveBatterySentWithNoLockIsRetiredAtTheSwitchOff() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.retireEBikeLock()
        assertTrue("marked before any send runs", memory.retirePending)
        assertFalse(memory.batterySent)
        runCurrent()
        assertEquals(retired, ha.sends.toList().drop(2))
        assertFalse(memory.retirePending)
    }

    @Test fun aDriveBatteryLevelWaitingAtTheSwitchOffIsNotSent() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryState && sent == "72") release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.offerEBikeBattery(71)
        p.retireEBikeLock()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("72", ""), ha.driveBatteryStates())
    }

    @Test fun aDriveBatterySentAfterARetirementSendsItsDiscoveryAgain() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeBattery(71)
        runCurrent()
        assertEquals(2, ha.driveBatteryDiscoveries())
        assertEquals(listOf("72", "", "71"), ha.driveBatteryStates())
    }

    @Test fun theSwitchOffForgetsADriveBatteryFailure() = runTest {
        HaHealthBus.reportError(HaFamily.EBIKE_BATTERY, "left from before", HaFailure.AUTH)
        val p = lockPublisher(RecordingHaClient(), backgroundScope)
        p.retireEBikeLock()
        // At once: the queued pass may wait a long time behind a send.
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_BATTERY))
        runCurrent()
    }

    /** What Home Assistant ends up holding on each topic: the last payload sent to it. */
    private fun RecordingHaClient.lastOn(topic: String) = sends.toList().lastOrNull { it.first == topic }?.second

    @Test fun aDriveBatteryDiscoveryInFlightAtTheSwitchOffIsRetiredOnceItLands() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryConfig && sent.isNotEmpty()) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        assertTrue("the retirement waits for the discovery", memory.retirePending)
        release.complete(Unit)
        runCurrent()
        assertEquals(retired, ha.sends.toList().drop(1))
        assertFalse(memory.retirePending)
        p.offerEBikeBattery(71)
        runCurrent()
        assertEquals("the discovery the retirement removed goes again", 2, ha.driveBatteryDiscoveries())
        assertEquals("71", ha.lastOn(batteryState))
    }

    /** eBike data back on before the retirement ran: the lock's entity goes,
     *  the battery's is kept for the level. */
    @Test fun aDriveBatteryLevelOfferedBeforeTheRetirementRunsIsSentOnceTheLockIsRetired() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == config && sent.isEmpty()) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeBattery(72)
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(config, state, batteryConfig, batteryState), ha.sends.map { it.first })
        assertEquals("72", ha.lastOn(batteryState))
        assertFalse(memory.retirePending)
        assertTrue("the next switch-off has the battery entity to remove", memory.batterySent)
    }

    /** Off and back on while a discovery is out: the level offered since goes
     *  after the lock's retirement, and the battery entity is kept for it. */
    @Test fun aLevelOfferedWithEBikeDataBackOnWhileADiscoveryIsOutIsKept() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryConfig && sent.isNotEmpty()) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.retireEBikeLock()
        p.offerEBikeBattery(70)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(batteryConfig, config, state, batteryState), ha.sends.map { it.first })
        assertEquals(listOf("70"), ha.driveBatteryStates())
        assertFalse(memory.retirePending)
        assertTrue("the next switch-off has the battery entity to remove", memory.batterySent)
    }

    /** Back on during the retirement with alerts paused: the battery entity is
     *  kept for a level that waits on the pause, so the next switch-off removes it. */
    @Test fun aBatteryEntityKeptForALevelWaitingOnAPauseIsRetiredAtTheNextSwitchOff() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == config && sent.isEmpty()) release.await()
            true
        }
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeBattery(70)
        paused = true
        release.complete(Unit)
        runCurrent()
        assertEquals("72", ha.lastOn(batteryState))
        assertTrue(memory.batterySent)
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList().takeLast(4))
        assertFalse(memory.retirePending)
    }

    /** The switch-off lands as the first pass builds its client: no level is
     *  left to publish, and nothing was sent for a retirement to remove. */
    @Test fun aDriveBatterySendStartingAsEBikeDataIsSwitchedOffSendsNothing() = runTest {
        val ha = RecordingHaClient()
        var first = true
        lateinit var p: HaPublisher
        p = lockPublisher(ha, backgroundScope) {
            if (first) {
                first = false
                p.retireEBikeLock()
            }
            ha
        }
        p.offerEBikeBattery(72)
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), ha.sends.toList())
        assertFalse(memory.batterySent)
        assertFalse(memory.retirePending)
    }

    @Test fun aDriveBatteryLevelFailingAfterTheSwitchOffLeavesNoFailureBehind() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryState && sent == "71") {
                release.await()
                false
            } else {
                true
            }
        }
        p.offerEBikeBattery(71)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertFalse(HaHealthBus.families.value.containsKey(HaFamily.EBIKE_BATTERY))
        assertEquals("", ha.lastOn(batteryState))
    }

    /** eBike data back on, and a lock heard, before the discovery lands: no
     *  retirement now and no level, but the next switch-off removes the entity. */
    @Test fun aDriveBatteryDiscoveryLandingAfterEBikeDataCameBackOnIsRetiredAtTheNextSwitchOff() = runTest {
        val ha = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryConfig && sent.isNotEmpty()) release.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeLock(false, t2)
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(batteryConfig, config, state), ha.sends.map { it.first })
        assertEquals(listOf(unlocked(t2)), ha.lockStates())
        assertFalse(memory.retirePending)
        p.retireEBikeLock()
        runCurrent()
        assertEquals(retired, ha.sends.toList().takeLast(4))
        assertFalse(memory.retirePending)
    }

    @Test fun aFailedDriveBatteryRetirementIsRetried() = runTest {
        val ha = RecordingHaClient()
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        var refuse = true
        ha.answer = { topic, sent -> !(refuse && topic == batteryConfig && sent.isEmpty()) }
        p.retireEBikeLock()
        runCurrent()
        assertEquals(listOf(config to "", state to "", batteryConfig to ""), ha.sends.toList().drop(2))
        assertTrue(memory.retirePending)
        assertEquals("eBike retirement failed", (HaHealthBus.families.value[HaFamily.EBIKE_LOCK] as HaHealth.Error).message)
        refuse = false
        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(5, ha.sends.size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(config to "", state to "", batteryConfig to "") + retired, ha.sends.toList().drop(2))
        assertFalse(memory.retirePending)
    }

    @Test fun aRetirementWaitsForTheDriveBatterySendInFlightAndThenRemovesIt() = runTest {
        val ha = RecordingHaClient()
        val level = CompletableDeferred<Unit>()
        val retiring = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryState && sent == "72") level.await()
            if (topic == batteryState && sent.isEmpty()) retiring.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        assertFalse("nothing retired while the level is out", ha.sends.contains(config to ""))
        level.complete(Unit)
        runCurrent()
        retiring.complete(Unit)
        runCurrent()
        assertEquals(listOf(batteryConfig, batteryState), ha.sends.map { it.first }.take(2))
        assertEquals(retired, ha.sends.toList().drop(2))
        assertFalse(memory.retirePending)
    }

    @Test fun switchingEBikeDataOnAndOffAgainDuringARetirementLeavesNothingBehind() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val retiring = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == batteryState && sent.isEmpty()) retiring.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        // Back on: the bike streams a level. Off again.
        p.offerEBikeBattery(70)
        runCurrent()
        p.retireEBikeLock()
        runCurrent()
        retiring.complete(Unit)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("", ha.lastOn(batteryConfig))
        assertEquals("", ha.lastOn(batteryState))
        assertEquals("", ha.lastOn(config))
        assertEquals("", ha.lastOn(state))
    }

    /** Back on during a retirement, the bike heard, then off again while that
     *  lock is out: the second switch-off's retirement still runs. */
    @Test fun aSwitchOffWhileALockHeardDuringARetirementIsSentRetiresIt() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val retiring = CompletableDeferred<Unit>()
        val sending = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == config && sent.isEmpty()) retiring.await()
            if (topic == state && sent == unlocked(t2)) sending.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeLock(false, t2)
        retiring.complete(Unit)
        runCurrent()
        assertEquals(unlocked(t2), ha.lastOn(state))
        p.retireEBikeLock()
        sending.complete(Unit)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("", ha.lastOn(config))
        assertEquals("", ha.lastOn(state))
        assertEquals("", ha.lastOn(batteryConfig))
        assertEquals("", ha.lastOn(batteryState))
        assertFalse(memory.retirePending)
    }

    /** As above with a level heard: the retirement that kept the battery
     *  entity for it has ended before the level goes. */
    @Test fun aSwitchOffWhileALevelHeardDuringARetirementIsSentRetiresIt() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        val retiring = CompletableDeferred<Unit>()
        val sending = CompletableDeferred<Unit>()
        ha.answer = { topic, sent ->
            if (topic == config && sent.isEmpty()) retiring.await()
            if (topic == batteryState && sent == "70") sending.await()
            true
        }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        p.offerEBikeBattery(70)
        retiring.complete(Unit)
        runCurrent()
        assertEquals("70", ha.lastOn(batteryState))
        p.retireEBikeLock()
        sending.complete(Unit)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("", ha.lastOn(config))
        assertEquals("", ha.lastOn(state))
        assertEquals("", ha.lastOn(batteryConfig))
        assertEquals("", ha.lastOn(batteryState))
        assertFalse(memory.retirePending)
    }

    @Test fun aLevelSentWithEBikeDataBackOnSurvivesTheRetirementsBackoff() = runTest {
        stored = EBikeLockReport(true, t1)
        val ha = RecordingHaClient()
        var refuse = true
        ha.answer = { topic, sent -> !(refuse && topic == config && sent.isEmpty()) }
        val p = lockPublisher(ha, backgroundScope)
        p.retireEBikeLock()
        runCurrent()
        assertTrue("in its backoff", memory.retirePending)
        refuse = false
        // Back on, with no lock stored, and the bike streams a level.
        p.resendHeardLock()
        p.offerEBikeBattery(70)
        runCurrent()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("70", ha.lastOn(batteryState))
        assertEquals("the entity stays", 1, ha.driveBatteryDiscoveries())
        assertFalse("never removed", ha.sends.contains(batteryConfig to ""))
        assertTrue(ha.lastOn(batteryConfig)!!.isNotEmpty())
        assertEquals("", ha.lastOn(state))
        assertFalse(memory.retirePending)
    }

    /** The last level of a ride, offered once, reaches a Home Assistant that answers only later. */
    @Test fun aFailedDriveBatteryLevelIsRetriedOnTheBackoff() = runTest {
        val ha = RecordingHaClient()
        ha.failure = HaFailure.HOST_UNREACHABLE
        var down = true
        ha.answer = { topic, _ -> !(down && topic == batteryState) }
        val p = lockPublisher(ha, backgroundScope)
        p.offerEBikeBattery(72)
        runCurrent()
        down = false
        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(listOf("72"), ha.driveBatteryStates())
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf("72", "72"), ha.driveBatteryStates())
        assertEquals(HaHealth.Ok, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals("delivered, so no more", 2, ha.driveBatteryStates().size)
    }

    @Test fun newCredentialsSendADriveBatteryLevelStillPendingAtOnce() = runTest {
        val before = RecordingHaClient()
        before.answer = { topic, _ -> topic != batteryState }
        val after = RecordingHaClient()
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        runCurrent()
        assertEquals(listOf(batteryConfig, batteryState), after.sends.map { it.first })
        assertEquals(listOf("72"), after.driveBatteryStates())
    }

    /** The pause holds the level from the new server, so nothing would replace
     *  the old server's refusal until it ends. */
    @Test fun theOldServersRefusalIsNotReportedOnNewCredentialsDuringAPause() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        val release = CompletableDeferred<Unit>()
        before.answer = { _, _ ->
            release.await()
            false
        }
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        HaHealthBus.reset()
        paused = true
        release.complete(Unit)
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), after.sends.toList())
        assertEquals(null, HaHealthBus.families.value[HaFamily.EBIKE_BATTERY])
    }

    /** Whatever the old server answers any of the eBike's sends, while the new
     *  one has yet to answer anything. */
    @Test fun noAnswerFromTheOldServerToAnEBikeSendIsReportedOnNewCredentials() = runTest {
        val sends = listOf<Pair<String, HaPublisher.() -> Unit>>(
            config to { offerEBikeLock(true, t1) },
            state to { offerEBikeLock(true, t1) },
            batteryConfig to { offerEBikeBattery(72) },
            batteryState to { offerEBikeBattery(72) },
            // The retirements last: one that fails stays pending.
            batteryState to {
                stored = EBikeLockReport(true, t1)
                retireEBikeLock()
            },
            // With a level waiting, the lock's half alone.
            state to {
                stored = EBikeLockReport(true, t1)
                retireEBikeLock()
                offerEBikeBattery(72)
            },
        )
        for ((index, held) in sends.withIndex()) {
            for (outcome in listOf("lands", "fails", "throws")) {
                val before = RecordingHaClient()
                val after = RecordingHaClient()
                after.answer = { _, _ -> awaitCancellation() }
                val release = CompletableDeferred<Unit>()
                before.answer = { topic, _ ->
                    if (topic == held.first) {
                        release.await()
                        check(outcome != "throws")
                    }
                    topic != held.first || outcome == "lands"
                }
                var current = before
                val p = lockPublisher(before, backgroundScope) { current }
                held.second(p)
                runCurrent()
                assertEquals("send $index", held.first, before.sends.last().first)
                current = after
                p.onHaCredentialsChanged()
                HaHealthBus.reset()
                release.complete(Unit)
                runCurrent()
                assertEquals("send $index $outcome", emptyMap<HaFamily, HaHealth>(), HaHealthBus.families.value)
            }
        }
    }

    /** It waits for the next change or heartbeat, which the coordinator offers. */
    @Test fun newCredentialsDoNotSendTheDriveBatteryLevelAgainByThemselves() = runTest {
        val before = RecordingHaClient()
        val after = RecordingHaClient()
        var current = before
        val p = lockPublisher(before, backgroundScope) { current }
        p.offerEBikeBattery(72)
        runCurrent()
        current = after
        p.onHaCredentialsChanged()
        advanceTimeBy(3_600_000L)
        runCurrent()
        assertEquals(emptyList<Pair<String, String>>(), after.sends.toList())
    }
}
