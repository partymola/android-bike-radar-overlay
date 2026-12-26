// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Robolectric coverage for [BatteryReader.doReadBattery] (the post-read state
 * machine) and [BatteryReader.launch] (the in-flight guard), driven through the
 * injected read/publish function seams so no live GATT is needed. The GATT read
 * itself ([BatteryReader.readBattery]) stays out of scope - it needs a fake-GATT
 * harness like [CameraLightControllerHarnessTest].
 *
 * Field names deliberately avoid `radarMac` / `dashcamMac`: those collide with
 * the same-named [Prefs] properties inside `Prefs(app).apply { ... }`, where the
 * receiver shadows a test field and a `prop = field` line self-assigns to null.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BatteryReaderTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    // doReadBattery never touches the reader's CoroutineScope (only launch does),
    // so a never-launched scope is fine for the direct-call tests.
    private val unusedScope = CoroutineScope(EmptyCoroutineContext)

    private val radarAddr = "AA:BB:CC:DD:EE:FF"
    private val camAddr = "11:22:33:44:55:66"

    /** Every address read below is paired, unless a test pairs its own, so a
     *  refusal is never for want of pairing. */
    @Before
    fun setUp() {
        BatteryStateBus.clearForTest()
        pair(
            radarAddr,
            camAddr,
            "AA:BB:CC:00:00:0F",
            "AA:AA:AA:00:00:01",
            "BB:BB:BB:00:00:01",
            "CC:CC:CC:00:00:01",
            "DD:DD:DD:00:00:01",
        )
    }

    @After
    fun resetBus() {
        BatteryStateBus.clearForTest()
    }

    private fun knownStore(name: String = "kd") = KnownDevices(app.getSharedPreferences(name, Context.MODE_PRIVATE))

    /** A Prefs whose dashcam is [camAddr] (the device under test in dashcam
     *  cases). The ownership switch is part of the fixture: a pick without it
     *  is a camera the app may not touch at all, which
     *  [aDisownedDashcamIsNeverConnectedTo] covers. */
    private fun prefsWithDashcam(
        displayName: String? = null,
        ownership: DashcamOwnership = DashcamOwnership.YES,
    ) = Prefs(app).apply {
        dashcamMac = camAddr
        dashcamDisplayName = displayName
        dashcamOwnership = ownership
    }

    private fun reader(
        scope: CoroutineScope = unusedScope,
        prefs: Prefs = prefsWithDashcam(),
        knownDevices: KnownDevices = knownStore(),
        dashcamProbeFailures: MutableMap<String, Int> = mutableMapOf(),
        dashcamAnsweredAtMs: MutableMap<String, Long> = mutableMapOf(),
        onDashcamAnswered: () -> Unit = {},
        macToSlug: MutableMap<String, String> = mutableMapOf(),
        publishBattery: suspend (String, Int) -> Boolean = { _, _ -> true },
        readBatteryFn: suspend (String) -> Int? = { 100 },
        monoClock: () -> Long = { 0L },
        wallClock: () -> Long = { System.currentTimeMillis() },
    ) = BatteryReader(
        context = app,
        scope = scope,
        prefs = prefs,
        knownDevices = knownDevices,
        publishBattery = publishBattery,
        macToSlug = macToSlug,
        slug = { it.lowercase() },
        dashcamProbeFailures = dashcamProbeFailures,
        dashcamAnsweredAtMs = dashcamAnsweredAtMs,
        onDashcamAnswered = onDashcamAnswered,
        readBatteryFn = readBatteryFn,
        monoClock = monoClock,
        wallClock = wallClock,
    )

    private fun throttleArmed(slug: String): Boolean = app.getSharedPreferences(PREFS_THROTTLE, Context.MODE_PRIVATE)
        .contains("${KEY_LAST_TS}_$slug")

    // ── success path ─────────────────────────────────────────────────────────

    @Test
    fun successOnNewDeviceCachesItPublishesAndArmsThrottle() = runTest {
        val prefs = prefsWithDashcam() // radar is not the dashcam
        val kd = knownStore()
        val macToSlug = mutableMapOf<String, String>()
        reader(prefs = prefs, knownDevices = kd, macToSlug = macToSlug, readBatteryFn = { 77 })
            .doReadBattery("RearVue8", radarAddr)

        assertEquals(setOf("RearVue8" to radarAddr), kd.load().toSet())
        assertEquals("rearvue8", macToSlug[radarAddr])
        assertEquals(77, BatteryStateBus.entries.value["rearvue8"]?.pct)
        assertNull("a non-dashcam read must not touch the dashcam display name", prefs.dashcamDisplayName)
        assertTrue("publish returned true, so the 5-min throttle must arm", throttleArmed("rearvue8"))
    }

    @Test
    fun successOnDashcamSyncsDisplayNameAndClearsBackoff() = runTest {
        val prefs = prefsWithDashcam(displayName = "Old Cam")
        val failures = mutableMapOf(camAddr to 3)
        reader(prefs = prefs, dashcamProbeFailures = failures, readBatteryFn = { 50 })
            .doReadBattery("New Cam", camAddr)

        assertEquals("New Cam", prefs.dashcamDisplayName)
        assertFalse("a successful read clears the dashcam probe backoff", failures.containsKey(camAddr))
        assertEquals(50, BatteryStateBus.entries.value["new cam"]?.pct)
    }

    @Test
    fun knownDeviceRemapsNameToTheNewMac() = runTest {
        val kd = knownStore()
        kd.save(listOf("RearVue8" to "99:99:99:99:99:99"))
        reader(knownDevices = kd, readBatteryFn = { 40 }).doReadBattery("RearVue8", radarAddr)

        // The stale name->mac pair is replaced, not duplicated.
        assertEquals(setOf("RearVue8" to radarAddr), kd.load().toSet())
    }

    // ── publish-gated throttle ───────────────────────────────────────────────

    @Test
    fun publishFailureUpdatesBusButLeavesThrottleUnarmed() = runTest {
        reader(readBatteryFn = { 60 }, publishBattery = { _, _ -> false })
            .doReadBattery("RearVue8", radarAddr)

        assertEquals("the read still publishes to the bus regardless of HA", 60, BatteryStateBus.entries.value["rearvue8"]?.pct)
        assertFalse("a failed HA publish must leave the throttle unarmed for retry", throttleArmed("rearvue8"))
    }

    // ── alerts paused ────────────────────────────────────────────────────────

    @Test
    fun aPausedRiderSendsNothingToHomeAssistantYetTheReadStillCounts() = runTest {
        val sent = mutableListOf<Int>()
        val answered = mutableMapOf<String, Long>()
        var callbacks = 0
        val prefs = prefsWithDashcam().apply { pausedUntilEpochMs = System.currentTimeMillis() + 3_600_000L }
        // Through launch, the entry the cache replay and the dashcam probe use.
        assertTrue(
            reader(
                scope = backgroundScope,
                prefs = prefs,
                dashcamAnsweredAtMs = answered,
                onDashcamAnswered = { callbacks++ },
                publishBattery = { _, pct ->
                    sent += pct
                    true
                },
                readBatteryFn = { 70 },
                monoClock = { 5_000L },
            ).launch("Cam", camAddr),
        )
        runCurrent()

        assertEquals(emptyList<Int>(), sent)
        assertEquals(70, BatteryStateBus.entries.value["cam"]?.pct)
        assertEquals("the walk-away alarm still hears the camera", mapOf(camAddr to 5_000L), answered)
        assertEquals(1, callbacks)
        assertFalse("nothing went out, so the first sighting after the pause reads and sends", throttleArmed("cam"))
    }

    @Test
    fun aPauseThatStartsDuringTheReadHoldsItsSend() = runTest {
        val sent = mutableListOf<Int>()
        val prefs = prefsWithDashcam()
        reader(
            prefs = prefs,
            publishBattery = { _, pct ->
                sent += pct
                true
            },
            readBatteryFn = {
                prefs.pausedUntilEpochMs = System.currentTimeMillis() + 3_600_000L
                70
            },
        ).doReadBattery("RearVue8", radarAddr)

        assertEquals(emptyList<Int>(), sent)
        assertFalse(throttleArmed("rearvue8"))
    }

    @Test
    fun aPauseThatHasEndedSendsAgain() = runTest {
        // An expiry the service was not running to clear leaves a past value.
        val sent = mutableListOf<Int>()
        val prefs = prefsWithDashcam().apply { pausedUntilEpochMs = System.currentTimeMillis() - 60_000L }
        reader(
            prefs = prefs,
            publishBattery = { _, pct ->
                sent += pct
                true
            },
            readBatteryFn = { 70 },
        ).doReadBattery("RearVue8", radarAddr)

        assertEquals(listOf(70), sent)
        assertTrue(throttleArmed("rearvue8"))
    }

    // ── a reading that is not a percentage ───────────────────────────────────

    @Test
    fun aReadByteThatIsNotAPercentageGoesNowhere() = runTest {
        val sent = mutableListOf<Int>()
        val answered = mutableMapOf<String, Long>()
        reader(
            dashcamAnsweredAtMs = answered,
            publishBattery = { _, pct ->
                sent += pct
                true
            },
            readBatteryFn = { 255 },
            monoClock = { 5_000L },
        ).doReadBattery("Cam", camAddr)

        assertNull(BatteryStateBus.entries.value["cam"])
        assertEquals(emptyList<Int>(), sent)
        assertTrue("the device answered, so a refusal is no failed send to retry", throttleArmed("cam"))
        assertEquals("the camera still answered the read", mapOf(camAddr to 5_000L), answered)
    }

    @Test
    fun aRefusedReadingAfterAValidOneKeepsTheDeviceSeen() = runTest {
        var wall = 1_000_000L
        var mono = 5_000L
        val bytes = ArrayDeque(listOf(80, 255))
        val r = reader(readBatteryFn = { bytes.removeFirst() }, monoClock = { mono }, wallClock = { wall })
        r.doReadBattery("Cam", camAddr)
        wall = 1_040_000L
        mono = 45_000L
        r.doReadBattery("Cam", camAddr)

        val entry = requireNotNull(BatteryStateBus.entries.value["cam"])
        assertEquals("the last percentage stays", 80, entry.pct)
        assertEquals(1_040_000L, entry.readAtMs)
        assertEquals(45_000L, entry.lastSeenElapsedMs)
    }

    @Test
    fun aCameraThatKeepsAnswering255StaysOkPastTheFreshWindow() = runTest {
        var wall = 1_000_000L
        val bytes = ArrayDeque(listOf(80, 255, 255))
        val r = reader(readBatteryFn = { bytes.removeFirst() }, wallClock = { wall })
        for (at in listOf(1_000_000L, 1_020_000L, 1_040_000L)) {
            wall = at
            r.doReadBattery("Cam", camAddr)
        }
        // The reads above straddle this window: 5 s fresh after the last
        // refusal, 45 s stale after the valid reading.
        assertEquals(37_000L, BikeRadarService.DASHCAM_FRESH_MS)

        fun statusAt(nowMs: Long, entries: Map<String, BatteryEntry>, seen: Boolean) = DashcamStatusDeriver.derive(
            config = DashcamStatusDeriver.Config(warnWhenOff = true, selectedSlug = "cam"),
            entries = entries,
            nowMs = nowMs,
            sessionStartMs = 0L,
            seenThisSession = seen,
            freshMs = BikeRadarService.DASHCAM_FRESH_MS,
            coldStartMs = BikeRadarService.DASHCAM_COLD_START_MS,
        )
        assertEquals(DashcamStatus.Ok, statusAt(1_045_000L, BatteryStateBus.entries.value, seen = true))

        // A camera with no earlier valid reading has no entry to keep fresh.
        BatteryStateBus.clearForTest()
        reader(readBatteryFn = { 255 }, wallClock = { 1_045_000L }).doReadBattery("Cam", camAddr)
        assertEquals(DashcamStatus.Missing, statusAt(1_045_000L, BatteryStateBus.entries.value, seen = false))
    }

    @Test
    fun aRefusalIsLoggedOnceUntilTheValueOrDeviceChanges() = runTest {
        org.robolectric.shadows.ShadowLog.clear()
        // 255, 80, 255 at the end: the valid reading resets it, so the second
        // 255 logs again.
        val bytes = ArrayDeque(listOf(255, 255, 255, 254, 255, 80, 255, 254))
        val r = reader(readBatteryFn = { bytes.removeFirst() })
        repeat(7) { r.doReadBattery("Cam", camAddr) }
        r.doReadBattery("RearVue8", radarAddr)

        val warnings = org.robolectric.shadows.ShadowLog.getLogsForTag("BikeRadar")
            .map { it.msg }
            .filter { it.contains("is not a percentage") }
        assertEquals(
            listOf(
                "battery Cam: 255 is not a percentage",
                "battery Cam: 254 is not a percentage",
                "battery Cam: 255 is not a percentage",
                "battery Cam: 255 is not a percentage",
                "battery RearVue8: 254 is not a percentage",
            ),
            warnings,
        )
    }

    @Test
    fun theEndsOfTheRangeAreReadingsAndOnePastIsNot() = runTest {
        for ((pct, kept) in listOf(0 to true, 100 to true, 101 to false)) {
            BatteryStateBus.clearForTest()
            val sent = mutableListOf<Int>()
            reader(
                publishBattery = { _, p ->
                    sent += p
                    true
                },
                readBatteryFn = { pct },
            ).doReadBattery("RearVue8", radarAddr)

            assertEquals("bus for $pct", if (kept) pct else null, BatteryStateBus.entries.value["rearvue8"]?.pct)
            assertEquals("sent for $pct", if (kept) listOf(pct) else emptyList(), sent)
        }
    }

    // ── read-failure path ────────────────────────────────────────────────────

    @Test
    fun readFailureOnDashcamIncrementsBackoffAndSkipsPublish() = runTest {
        val failures = mutableMapOf(camAddr to 2)
        reader(dashcamProbeFailures = failures, readBatteryFn = { null })
            .doReadBattery("Cam", camAddr)

        assertEquals("consecutive dashcam read failures must accumulate", 3, failures[camAddr])
        assertNull("a failed read must not push a bus entry", BatteryStateBus.entries.value["cam"])
        assertFalse("a failed read must not arm the throttle", throttleArmed("cam"))
    }

    @Test
    fun aDisownedDashcamIsNeverConnectedTo() = runTest {
        // The gap the ownership gate could not close on its own: a device
        // reaches this path by its advert name, so nothing upstream consulted
        // the rider's pick. The read itself has to decline, or "switched off"
        // means "hidden from every screen while the app keeps connecting".
        val prefs = prefsWithDashcam(displayName = "Old Cam", ownership = DashcamOwnership.NO)
        var reads = 0
        val countingRead: suspend (String) -> Int? = {
            reads++
            80
        }
        reader(prefs = prefs, readBatteryFn = countingRead).doReadBattery("Cam", camAddr)

        assertEquals("the app must not connect to a camera the rider switched off", 0, reads)
        assertNull("and must publish nothing about it", BatteryStateBus.entries.value["cam"])
    }

    @Test
    fun anOwnedDashcamIsStillRead() = runTest {
        // The bound: the camera in use must still be read.
        val prefs = prefsWithDashcam(displayName = "Cam")
        var reads = 0
        val countingRead: suspend (String) -> Int? = {
            reads++
            80
        }
        reader(prefs = prefs, readBatteryFn = countingRead).doReadBattery("Cam", camAddr)

        assertEquals(1, reads)
        assertEquals(80, BatteryStateBus.entries.value["cam"]?.pct)
    }

    // ── only a paired device is read ─────────────────────────────────────────

    private fun pair(vararg macs: String) {
        val adapter = requireNotNull(app.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter)
        org.robolectric.Shadows.shadowOf(adapter).setBondedDevices(macs.map { adapter.getRemoteDevice(it) }.toSet())
    }

    @Test
    fun aDeviceNotPairedGetsNoBatteryRead() {
        pair(radarAddr)
        val kd = knownStore("unpaired")
        val failures = mutableMapOf<String, Int>()

        assertEquals(0, readsOf(prefsWithDashcam(), "Cam", camAddr, kd))
        assertTrue("nothing to come back to", kd.load().isEmpty())
        runBlocking { reader(dashcamProbeFailures = failures, readBatteryFn = { null }).doReadBattery("Cam", camAddr) }
        assertTrue("no failure counted", failures.isEmpty())
    }

    @Test
    fun aPairedDeviceGetsItsBatteryRead() {
        pair(radarAddr, camAddr)

        assertEquals(1, readsOf(prefsWithDashcam(), "Cam", camAddr))
    }

    @Test
    fun withNothingPairedNothingIsRead() {
        pair()

        assertEquals(0, readsOf(prefsWithDashcam(), "Cam", camAddr))
        assertEquals(0, readsOf(prefsWithDashcam(), "RearVue8", radarAddr))
    }

    // ── which devices are read at all ────────────────────────────────────────
    // Radar names here have the shape real hardware advertises: a device
    // called "Radar" matches no radar predicate, so it could only be read as a
    // radar by a rule that read everything.

    private fun readsOf(prefs: Prefs, name: String, mac: String, kd: KnownDevices = knownStore()): Int {
        var reads = 0
        val countingRead: suspend (String) -> Int? = {
            reads++
            80
        }
        runBlocking {
            reader(prefs = prefs, knownDevices = kd, readBatteryFn = countingRead).doReadBattery(name, mac)
        }
        return reads
    }

    @Test
    fun aClearedCameraIsNotReadAgain() {
        // The rider switched the camera off and then cleared it. Nothing
        // remembers its address any more, so only its name can refuse it.
        val prefs = Prefs(app).apply { dashcamOwnership = DashcamOwnership.NO }
        val kd = knownStore("cleared")

        assertEquals(0, readsOf(prefs, "VUE-12345", camAddr, kd))
        assertNull(BatteryStateBus.entries.value["vue-12345"])
        assertTrue("and it must not be cached as a device to come back to", kd.load().isEmpty())
    }

    @Test
    fun aCameraTheRiderNeverChoseIsNotRead() {
        val prefs = Prefs(app) // ownership UNANSWERED, no pick

        assertEquals(0, readsOf(prefs, "VUE-12345", camAddr))
    }

    @Test
    fun aReplacedCameraIsNotRead() {
        // The rider picked a different camera. The old one is still paired.
        val prefs = prefsWithDashcam(displayName = "Front Cam 2")

        assertEquals(0, readsOf(prefs, "VUE-12345", "BB:BB:BB:00:00:01"))
        assertEquals("while the one in use still is", 1, readsOf(prefs, "Front Cam 2", camAddr))
    }

    @Test
    fun aRadarIsReadWhateverTheCameraAnswerIs() {
        val prefs = Prefs(app).apply { dashcamOwnership = DashcamOwnership.NO }

        assertEquals(1, readsOf(prefs, "RearVue8", radarAddr))
        assertEquals(1, readsOf(prefs, "RTL515", "CC:CC:CC:00:00:01"))
        assertEquals(1, readsOf(prefs, "Varia Radar", "DD:DD:DD:00:00:01"))
    }

    @Test
    fun aSwitchedOffCameraWithARadarLikeNameIsNotRead() {
        // The picker offers this device, because its name is not only a
        // radar's. So the radar test must not claim it either, or switching
        // it off would stop nothing.
        val prefs = prefsWithDashcam(displayName = "Garmin RearView Dash Cam", ownership = DashcamOwnership.NO)

        assertEquals(0, readsOf(prefs, "Garmin RearView Dash Cam", camAddr))
    }

    @Test
    fun aPinnedRadarIsReadEvenUnderANameNothingRecognises() {
        // "My radar isn't listed": the pin is the only thing identifying it.
        val prefs = Prefs(app).apply { radarMac = radarAddr }

        assertEquals(1, readsOf(prefs, "Bike Thing", radarAddr))
        assertEquals("the stored pin and the sighting need not agree in case", 1, readsOf(prefs, "Bike Thing", radarAddr.lowercase()))
        assertEquals("the pin names one device, not the name", 0, readsOf(prefs, "Bike Thing", "AA:AA:AA:00:00:01"))
    }

    @Test
    fun theCameraInUseIsReadUnderAnyName() {
        // The picker offers every paired device, so the pick need not look
        // like a camera.
        val prefs = prefsWithDashcam(displayName = "Some Cam").apply { dashcamMac = "AA:BB:CC:00:00:0F" }

        assertEquals(1, readsOf(prefs, "Some Cam", "AA:BB:CC:00:00:0F"))
        assertEquals("the stored pick and the sighting need not agree in case", 1, readsOf(prefs, "Some Cam", "aa:bb:cc:00:00:0f"))
    }

    @Test
    fun aDisownedDashcamLeavesEveryRecordOfItAlone() = runTest {
        // What the refusal above means downstream: no backoff bookkeeping, no
        // display-name resync, and the pick still there for when the switch
        // comes back. A CONSEQUENCE test, not a second pin: the refusal returns
        // before either of those sites, so no mutation of them can be told
        // apart from here.
        val prefs = prefsWithDashcam(displayName = "Old Cam", ownership = DashcamOwnership.NO)
        val failures = mutableMapOf<String, Int>()
        reader(prefs = prefs, dashcamProbeFailures = failures, readBatteryFn = { null })
            .doReadBattery("New Cam", camAddr)

        assertTrue("a camera the rider switched off must not drive the backoff", failures.isEmpty())
        assertEquals("nor have its name resynced", "Old Cam", prefs.dashcamDisplayName)
        assertEquals("and the remembered pick must survive the switch", camAddr, prefs.dashcamMac)
    }

    @Test
    fun aDeviceAnsweringAtTheDemoCamerasAddressLeavesNoStoredName() = runTest {
        // While the Debug scenario lends its demo camera, a device at that
        // address answers as the camera, and nothing about it may be stored.
        val prefs = Prefs(app)
        Prefs.demoDashcamLent = true
        try {
            reader(prefs = prefs, readBatteryFn = { 50 }).doReadBattery("Cam", "AA:BB:CC:DD:EE:FF")
        } finally {
            Prefs.demoDashcamLent = false
        }

        assertEquals("the read went ahead", 50, BatteryStateBus.entries.value["cam"]?.pct)
        assertNull(prefs.dashcamDisplayName)
    }

    @Test
    fun readFailureOnNonDashcamDoesNotTouchBackoff() = runTest {
        val failures = mutableMapOf<String, Int>()
        var reads = 0
        val failingRead: suspend (String) -> Int? = {
            reads++
            null
        }
        reader(dashcamProbeFailures = failures, readBatteryFn = failingRead)
            .doReadBattery("RearVue8", radarAddr)

        assertEquals("a refused device would leave the counter empty too", 1, reads)
        assertTrue("the backoff counter is dashcam-only", failures.isEmpty())
    }

    // ── in-flight guard (launch) ─────────────────────────────────────────────

    @Test
    fun inFlightGuardSkipsConcurrentLaunchThenAllowsNextAfterCompletion() = runTest {
        val release = CompletableDeferred<Int?>()
        var calls = 0
        val r = reader(
            scope = backgroundScope,
            readBatteryFn = {
                calls++
                release.await()
            },
        )

        assertTrue(r.launch("Cam", camAddr))
        runCurrent() // first read enters readBatteryFn and suspends at release
        assertEquals(1, calls)

        assertFalse("a skipped launch says so", r.launch("Cam", camAddr)) // a second read while the first is in flight
        runCurrent()
        assertEquals("a launch while a read is in flight must be skipped", 1, calls)

        release.complete(55)
        runCurrent() // first read finishes and clears the in-flight marker

        assertTrue(r.launch("Cam", camAddr)) // no longer in flight, so this proceeds
        runCurrent()
        assertEquals("a launch after the prior read completes must proceed", 2, calls)
    }

    @Test
    fun aSlowPublishDoesNotHoldTheNextRead() = runTest {
        // HA can take seconds to answer; the dashcam alarm's armed probe must
        // still start its next read as soon as this one has ended.
        var calls = 0
        val r = reader(
            scope = backgroundScope,
            readBatteryFn = {
                calls++
                55
            },
            publishBattery = { _, _ ->
                kotlinx.coroutines.delay(6_000L)
                true
            },
        )
        r.launch("Cam", camAddr)
        runCurrent()
        r.launch("Cam", camAddr)
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun aReadStillInFlightAfterAnEarlierOnesPublishIsStillGuarded() = runTest {
        // The first read's publish ends while the second read is in flight;
        // that must not clear the second read's guard.
        val release = CompletableDeferred<Int?>()
        var calls = 0
        val r = reader(
            scope = backgroundScope,
            readBatteryFn = {
                calls++
                if (calls == 1) 55 else release.await()
            },
            publishBattery = { _, _ ->
                kotlinx.coroutines.delay(1_000L)
                true
            },
            wallClock = { 1_000_000L + testScheduler.currentTime },
        )
        r.launch("Cam", camAddr)
        runCurrent()
        testScheduler.advanceTimeBy(100L)
        r.launch("Cam", camAddr)
        runCurrent()
        testScheduler.advanceTimeBy(1_900L)
        runCurrent()
        r.launch("Cam", camAddr)
        runCurrent()
        assertEquals(2, calls)
        release.complete(60)
    }

    @Test
    fun aLaunchInTheSameMillisecondIsGuardedToo() = runTest {
        // The same as above with a clock that does not move between the two
        // launches: the first's teardown must still leave the second's guard.
        val release = CompletableDeferred<Int?>()
        var calls = 0
        val r = reader(
            scope = backgroundScope,
            readBatteryFn = {
                calls++
                if (calls == 1) 55 else release.await()
            },
            publishBattery = { _, _ ->
                kotlinx.coroutines.delay(1_000L)
                true
            },
            wallClock = { 1_000_000L },
        )
        r.launch("Cam", camAddr)
        runCurrent()
        r.launch("Cam", camAddr)
        runCurrent()
        testScheduler.advanceTimeBy(1_000L)
        runCurrent()
        r.launch("Cam", camAddr)
        runCurrent()
        assertEquals(2, calls)
        release.complete(60)
    }

    // ── when the dashcam answered ────────────────────────────────────────────

    @Test
    fun theDashcamsAnswerIsStampedWhenItsReadEnds() = runTest {
        // An address with letters, read in another case: the answer is kept
        // under the upper-case one the alarm looks up.
        val answered = mutableMapOf<String, Long>()
        // What the answer's callback sees: the stamp already written.
        val seenByCallback = mutableListOf<Map<String, Long>>()
        reader(
            prefs = prefsWithDashcam().apply { dashcamMac = "AA:BB:CC:00:00:0F" },
            dashcamAnsweredAtMs = answered,
            onDashcamAnswered = { seenByCallback += answered.toMap() },
            readBatteryFn = {
                kotlinx.coroutines.delay(14_999L)
                50
            },
            monoClock = { 1_000_000L + testScheduler.currentTime },
        ).doReadBattery("Cam", "aa:bb:cc:00:00:0f")
        assertEquals(mapOf("AA:BB:CC:00:00:0F" to 1_014_999L), answered)
        assertEquals(listOf(mapOf("AA:BB:CC:00:00:0F" to 1_014_999L)), seenByCallback)
        assertEquals(1_014_999L, BatteryStateBus.entries.value["cam"]?.lastSeenElapsedMs)
    }

    @Test
    fun theAnswerIsStampedOnTheMonotonicClockByDefault() = runTest {
        // The alarm compares it with elapsedRealtime; a wall-clock stamp would
        // read as heard for ever.
        val answered = mutableMapOf<String, Long>()
        BatteryReader(
            context = app,
            scope = unusedScope,
            prefs = prefsWithDashcam(),
            knownDevices = knownStore(),
            publishBattery = { _, _ -> true },
            macToSlug = mutableMapOf(),
            slug = { it.lowercase() },
            dashcamProbeFailures = mutableMapOf(),
            dashcamAnsweredAtMs = answered,
            onDashcamAnswered = {},
            readBatteryFn = { 50 },
        ).doReadBattery("Cam", camAddr)
        assertEquals(mapOf(camAddr to android.os.SystemClock.elapsedRealtime()), answered)
    }

    @Test
    fun aFailedReadOrAnotherDeviceStampsNoAnswer() = runTest {
        val answered = mutableMapOf<String, Long>()
        var callbacks = 0
        reader(dashcamAnsweredAtMs = answered, onDashcamAnswered = { callbacks++ }, readBatteryFn = { null }).doReadBattery("Cam", camAddr)
        reader(dashcamAnsweredAtMs = answered, onDashcamAnswered = { callbacks++ }, readBatteryFn = { 77 }).doReadBattery("RearVue8", radarAddr)
        assertTrue(answered.isEmpty())
        assertEquals(0, callbacks)
    }
}
