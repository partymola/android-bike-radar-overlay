// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import es.jjrh.bikeradar.testutil.stopLoops
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** What the "restarted mid-ride" item says, from the service's start to the
 *  ride summary that reports it. */
@RunWith(RobolectricTestRunner::class)
class RestartCauseServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun checkpoint(partial: Boolean, lastSeenMs: Long) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = lastSeenMs,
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
        partial = partial,
    )

    private fun diedWith(partial: Boolean, pid: Int? = DEAD_PID, lastSeenMs: Long = RIDE_LAST_SEEN_MS) {
        Prefs(app).serviceRunningMarker = true
        Prefs(app).servicePid = pid
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(listOf(checkpoint(partial, lastSeenMs)))
    }

    private fun recordExit(pid: Int, reason: Int, timestampMs: Long) {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).addApplicationExitInfo(
            ApplicationExitInfoBuilder.newBuilder()
                .setPid(pid)
                .setReason(reason)
                .setTimestamp(timestampMs)
                .build(),
        )
    }

    /** Starts the service, rides one meaningful ride to its posted summary,
     *  and returns the attention items that summary stored. */
    private fun summaryItems(afterStart: () -> Unit = {}): List<AttentionItem> {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        afterStart()
        val service = controller.get()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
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
        service.maybePostRideSummary(
            android.os.SystemClock.elapsedRealtime() + 181_000L,
        )
        // A notice stores the same items; only a summary writes the ride.
        assertEquals("a summary, not a notice", 1, summaryRows())
        controller.destroyAndWait()
        return AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE)).load()
    }

    /** Ride history rows a summary wrote; the recovered checkpoint's is partial. */
    private fun summaryRows() = RideHistoryStore({ app.getExternalFilesDir(null) }).readAll().count { !it.partial }

    /** In the file kept out of backups: a pid means nothing on another phone.
     *  A pid of its own, since Robolectric's 0 is Android's "every process". */
    @Test
    fun theServiceRecordsTheProcessItRunsIn() {
        Prefs(app).servicePid = DEAD_PID
        ShadowProcess.setPid(RUNNING_PID)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertEquals(RUNNING_PID, Prefs(app).servicePid)
        assertEquals(RUNNING_PID, app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).getInt("service_pid", 0))
        controller.destroyAndWait()
    }

    /** An install upgrading from a build that never stored the pid. */
    @Test
    fun noRecordedPidGetsTheGeneralLine() {
        diedWith(partial = true, pid = null)
        recordExit(LATER_PID, ApplicationExitInfo.REASON_CRASH, RIDE_LAST_SEEN_MS + 60_000L)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), summaryItems())
    }

    /** Android reads pid 0 as "every process", so it would answer with another's exit. */
    @Test
    fun aStoredPidOfZeroGetsTheGeneralLine() {
        diedWith(partial = true, pid = 0)
        recordExit(LATER_PID, ApplicationExitInfo.REASON_CRASH, RIDE_LAST_SEEN_MS + 60_000L)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), summaryItems())
    }

    @Test
    fun anExitOfTheSamePidFromBeforeTheRideIsNotTheCause() {
        diedWith(partial = true)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_CRASH, RIDE_LAST_SEEN_MS - 60_000L)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), summaryItems())
    }

    /** Android may record the exit after the new process has started. */
    @Test
    fun anExitRecordedAfterTheRestartIsStillFound() {
        diedWith(partial = true)
        assertEquals(
            listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 3)),
            summaryItems { recordExit(DEAD_PID, ApplicationExitInfo.REASON_ANR, RIDE_LAST_SEEN_MS + 5_000L) },
        )
    }

    @Test
    fun aDeathAfterTheRadarWentOffRaisesNoFlag() {
        diedWith(partial = false)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertFalse(controller.get().startedFromDirtyRestart)
        controller.destroyAndWait()
    }

    @Test
    fun theDeadProcessesOwnExitNamesTheCause() {
        diedWith(partial = true)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, RIDE_LAST_SEEN_MS + 5_000L)
        // A later process that never ran the ride, ending differently.
        recordExit(LATER_PID, ApplicationExitInfo.REASON_CRASH, RIDE_LAST_SEEN_MS + 60_000L)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 1)), summaryItems())
    }

    @Test
    fun noExitRecordedForTheDeadProcessGetsTheGeneralLine() {
        diedWith(partial = true)
        recordExit(LATER_PID, ApplicationExitInfo.REASON_CRASH, RIDE_LAST_SEEN_MS + 60_000L)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), summaryItems())
    }

    /** Android's own reason beside the cause named from it, so a report of
     *  the wrong line can be checked against what Android said. */
    @Test
    fun theSummaryJournalsTheReasonAndTheNamedCause() {
        diedWith(partial = true)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, RIDE_LAST_SEEN_MS + 5_000L)
        summaryItems()
        assertEquals(listOf("service restart cause: reason=3 named=1"), restartCauseLines())
    }

    @Test
    fun aRestartWithNoExitJournalsNone() {
        diedWith(partial = true, pid = null)
        summaryItems()
        assertEquals(listOf("service restart cause: reason=none named=none"), restartCauseLines())
    }

    // ── where the restart is reported ────────────────────────────────────────

    private val nm get() = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun summarySlot() = nm.activeNotifications.filter { it.notification.channelId == ServiceNotifications.RIDE_SUMMARY_CHANNEL_ID }

    private fun storedItems() = AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE)).load()

    private fun closePass() = ClosePassDetector.Event(
        timestampMs = 1_000L,
        clearanceM = 0.8f,
        side = ClosePassDetector.Side.RIGHT,
        rangeYM = 2f,
        closingSpeedKmh = 30,
        riderSpeedKmh = 20,
        vehicleSize = VehicleSize.CAR,
        emitThresholdM = 1.0f,
        severity = ClosePassDetector.Severity.VERY_CLOSE,
    )

    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    private fun now() = SystemClock.elapsedRealtime()

    /** The leftover of the ride the dead process was running: the radar
     *  streams and drops with nothing worth a summary of its own. */
    private fun startWithATooShortLeftover(): ServiceController<BikeRadarService> {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        controller.get().radarLinkCoordinator.markConnected()
        controller.get().radarLinkCoordinator.markDisconnected()
        return controller
    }

    @Test
    fun theNextRideDoesNotReportARestartFromTheRideBefore() {
        diedWith(partial = true)
        val controller = startWithATooShortLeftover()
        val service = controller.get()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        // Parked past the new-ride gap; the next ride streams, then ends.
        advance(LONG_OFF_MS)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Ride summary"), summarySlot().map { it.notification.extras.getString(Notification.EXTRA_TITLE) })
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    /** The tick reads its clock before its other evaluations, so the radar can
     *  come back between that read and the ride summary's. */
    @Test
    fun aTickThatReadItsClockBeforeTheRadarCameBackStillStartsTheNextRide() {
        diedWith(partial = true)
        val controller = startWithATooShortLeftover()
        val service = controller.get()
        val off = service.radarLinkCoordinator.snapshot().radarOffSinceMs!!
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        advance(off + LONG_OFF_MS - 1L - now())
        val tickClock = now()
        advance(1L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(tickClock)
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    private fun shownInSlot() = summarySlot().map {
        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() to
            it.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
    }

    @Test
    fun aTooShortLeftoverGetsANoticeOfItsOwnBesideTheLastRidesItems() {
        diedWith(partial = true)
        val store = AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE))
        store.save(listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 12)))
        val controller = startWithATooShortLeftover()
        advance(DWELL_MS + 1_000L)
        controller.get().maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        assertEquals(
            listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 12), AttentionItem(AttentionKind.UNCLEAN_RESTART, null)),
            storedItems(),
        )
        controller.destroyAndWait()
    }

    @Test
    fun aRadarThatNeverStreamsAfterTheRestartGetsTheNoticeAtTheDwell() {
        diedWith(partial = true)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        advance(DWELL_MS - 1L)
        service.maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        advance(1L)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        controller.destroyAndWait()
    }

    @Test
    fun theNoticeWaitsForTheRidersRideEndTime() {
        Prefs(app).rideEndAfterMinutes = 10
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        advance(599_999L)
        service.maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        advance(1L)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        controller.destroyAndWait()
    }

    /** The history cannot take the ride [diedWith] left, so it is still in the
     *  checkpoint as the service that found it dies too. How many notices that
     *  service gave, and the service after it. */
    private fun dyingAgainWithTheRideUnsaved(): Pair<Int, ServiceController<BikeRadarService>> {
        // A folder where the history belongs.
        assertTrue(java.io.File(app.getExternalFilesDir(null), "ride-history/rides.jsonl").mkdirs())
        val first = startSilent()
        advance(DWELL_MS)
        first.get().maybePostRideSummary(now())
        val notices = shownInSlot().size
        nm.cancelAll()
        // As a death would: it neither stops the service nor clears its mark.
        first.get().scope.cancel()
        val second = startSilent()
        assertEquals("still in the checkpoint, or this shows nothing", 1, RideCheckpointStore({ app.getExternalFilesDir(null) }).read()?.size)
        advance(DWELL_MS)
        second.get().maybePostRideSummary(now())
        return notices to second
    }

    @Test
    fun aRideTheHistoryCannotTakeIsReportedAtOneStartOnly() {
        diedWith(partial = true)
        val (notices, second) = dyingAgainWithTheRideUnsaved()
        assertEquals(1, notices)
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        assertFalse(second.get().startedFromDirtyRestart)
        second.destroyAndWait()
    }

    @Test
    fun aRideLeftByACleanStopIsNotWhatTheNextDeathInterrupted() {
        diedWith(partial = true)
        Prefs(app).serviceRunningMarker = false
        val (notices, second) = dyingAgainWithTheRideUnsaved()
        assertEquals(0, notices)
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        second.destroyAndWait()
    }

    @Test
    fun ticksPastTheDwellReportTheRestartOnce() {
        diedWith(partial = true)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, RIDE_LAST_SEEN_MS + 5_000L)
        val controller = startWithATooShortLeftover()
        advance(DWELL_MS + 1_000L)
        controller.get().maybePostRideSummary(now())
        nm.cancelAll()
        advance(2_000L)
        controller.get().maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        assertEquals(listOf("service restart cause: reason=3 named=1"), restartCauseLines())
        controller.destroyAndWait()
    }

    /** A notice at the first stop, then the rider rides on after a 4-minute
     *  stop and ends the same ride with a summary of its own. */
    private fun noticeThenTheSameRidesSummary() {
        val controller = startWithATooShortLeftover()
        val service = controller.get()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        advance(240_000L - DWELL_MS - 1_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        assertEquals("the ride's own summary", 1, summaryRows())
        assertFalse(service.startedFromDirtyRestart)
        controller.destroyAndWait()
    }

    @Test
    fun theRidesOwnSummaryStillCarriesTheRestartAfterTheNotice() {
        diedWith(partial = true)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, RIDE_LAST_SEEN_MS + 5_000L)
        noticeThenTheSameRidesSummary()
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 1)), storedItems())
        assertEquals(listOf("service restart cause: reason=3 named=1"), restartCauseLines())
    }

    @Test
    fun aRestartWithNoCauseIsLookedUpOnceForTheNoticeAndTheSummary() {
        diedWith(partial = true)
        noticeThenTheSameRidesSummary()
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), storedItems())
        assertEquals(listOf("service restart cause: reason=none named=none"), restartCauseLines())
    }

    @Test
    fun stoppingInsideTheDwellPostsTheNotice() {
        diedWith(partial = true)
        val controller = startWithATooShortLeftover()
        advance(DWELL_MS - 1_000L)
        controller.get().maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        controller.destroyAndWait()
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), storedItems())
    }

    @Test
    fun stoppingAfterTheNoticeReportsNothingMore() {
        diedWith(partial = true)
        val controller = startWithATooShortLeftover()
        advance(DWELL_MS + 1_000L)
        controller.get().maybePostRideSummary(now())
        nm.cancelAll()
        controller.destroyAndWait()
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        assertEquals(1, restartCauseLines().size)
    }

    /** The stop's own report of the restart throws, here on an attention
     *  store it cannot read, and the rest of the stop still runs. */
    @Test
    fun aRestartReportThatThrowsAsTheServiceStopsLeavesTheRestOfTheStopToRun() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        service.lastRidingActivityMs = now()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(service.rideWakeLock.isHeld())
        app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE).edit().putInt("items", 1).commit()
        controller.destroyAndWait()
        assertFalse(service.rideWakeLock.isHeld())
        assertNull(BikeRadarService.radarLinkStateForUi)
        assertEquals(
            listOf("could not report the restart as the service stopped: ClassCastException"),
            ShadowLog.getLogsForTag("BikeRadar").filter { it.type == Log.WARN }.map { it.msg },
        )
    }

    /** A tick already running when the service stops reaches the tracker
     *  after the stop's own notice. */
    @Test
    fun aTickLandingAfterTheStopsNoticeDoesNotPostItAgain() {
        diedWith(partial = true)
        val controller = startWithATooShortLeftover()
        advance(DWELL_MS - 1_000L)
        controller.destroyAndWait()
        nm.cancelAll()
        advance(2_000L)
        controller.get().maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
    }

    /** A start that stops at once for want of Nearby devices runs no ride, so
     *  it reports nothing, even as it stops. */
    @Test
    fun aStartWithoutNearbyDevicesReportsNoRestart() {
        diedWith(partial = true)
        shadowOf(app).denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertFalse(controller.get().startedFromDirtyRestart)
        controller.destroyAndWait()
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        assertEquals(emptyList<AttentionItem>(), storedItems())
    }

    /** The start after the death ran no ride, so the next start that does,
     *  inside the new-ride gap, reports it, naming the cause from the process
     *  that died. */
    @Test
    fun aRestartTheStartWithoutNearbyDevicesCouldNotReportIsReportedByTheNext() {
        val lastSeen = System.currentTimeMillis() - 60_000L
        diedWith(partial = true, lastSeenMs = lastSeen)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, lastSeen + 5_000L)
        shadowOf(app).denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        val controller = startWithATooShortLeftover()
        assertTrue(controller.get().startedFromDirtyRestart)
        advance(DWELL_MS + 1_000L)
        controller.get().maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to LOW_MEMORY_LINE), shownInSlot())
        assertEquals(listOf("service restart cause: reason=3 named=1"), restartCauseLines())
        assertNull(Prefs(app).restartReportOwed)
        controller.destroyAndWait()
        val next = Robolectric.buildService(BikeRadarService::class.java).create()
        assertFalse("the notice settled it", next.get().startedFromDirtyRestart)
        next.destroyAndWait()
    }

    /** The process that came up after the death died too, before it reported
     *  the restart: the latest death names the cause. */
    @Test
    fun aSecondDeathBeforeTheRestartWasReportedNamesTheLatestCause() {
        val lastSeen = System.currentTimeMillis() - 120_000L
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, lastSeen + 5_000L)
        recordExit(LATER_PID, ApplicationExitInfo.REASON_CRASH, lastSeen + 60_000L)
        Prefs(app).restartReportOwed = RestartDebt(DEAD_PID, lastSeen, lastSeen + 5_000L)
        Prefs(app).serviceRunningMarker = true
        Prefs(app).servicePid = LATER_PID
        val controller = startWithATooShortLeftover()
        assertTrue(controller.get().startedFromDirtyRestart)
        assertEquals(listOf("true"), owesLines().map { checkNotNull(owesLine.matchEntire(it), { it }).groupValues[1] })
        advance(DWELL_MS + 1_000L)
        controller.get().maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to CRASHED_LINE), shownInSlot())
        controller.destroyAndWait()
    }

    /** The death 3 minutes before this start was carried by a start that ran
     *  no ride, and the process after that one died too, 2 minutes after the
     *  first death. The restart is still timed from the first death, so a
     *  radar first streaming the new-ride gap and a minute after it is a new
     *  ride, though only 29 minutes after the second death. */
    @Test
    fun aSecondDeathKeepsTheRestartTimedFromTheFirst() {
        advance(HOUR_MS)
        val firstDeath = wallNow() - 180_000L
        diedWith(partial = true, lastSeenMs = firstDeath - 30_000L)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, firstDeath)
        shadowOf(app).denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        Prefs(app).serviceRunningMarker = true
        Prefs(app).servicePid = LATER_PID
        recordExit(LATER_PID, ApplicationExitInfo.REASON_CRASH, firstDeath + 120_000L)
        val controller = startSilent()
        val service = controller.get()
        service.maybePostRideSummary(now())
        advance(LONG_OFF_MS + 60_000L - 180_000L - 1_000L)
        service.maybePostRideSummary(now())
        advance(1_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to CRASHED_LINE), shownInSlot())
        rideToItsSummary(service)
        assertEquals(listOf("Ride summary"), shownInSlot().map { it.first })
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    /** A restart carried from a start that ran no ride, to a start the
     *  new-ride gap or more after its death: that ride is over, so the first
     *  tick gives the notice and the next ride does not carry it. */
    @Test
    fun aRestartCarriedPastTheGapIsNoticedAtTheFirstTickNotOnTheNextRide() {
        val lastSeen = wallNow() - LONG_OFF_MS - 60_000L
        Prefs(app).restartReportOwed = RestartDebt(DEAD_PID, lastSeen, lastSeen)
        val controller = startSilent()
        val service = controller.get()
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        assertNull(Prefs(app).restartReportOwed)
        rideToItsSummary(service)
        assertEquals(listOf("Ride summary"), shownInSlot().map { it.first })
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    /** A carried restart whose ride was last checkpointed before a quiet
     *  stretch past the gap, and whose process died 2 minutes before this
     *  start: the death times it, so the radar back half a minute later is the
     *  same ride, whose summary carries it. */
    @Test
    fun aCarriedRestartWhoseProcessDiedTwoMinutesBeforeTheStartGoesOnItsRide() {
        advance(HOUR_MS)
        Prefs(app).restartReportOwed = RestartDebt(DEAD_PID, wallNow() - LONG_OFF_MS - 60_000L, wallNow() - 120_000L)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, wallNow() - 120_000L)
        val controller = startSilent()
        val service = controller.get()
        advance(29_000L)
        service.maybePostRideSummary(now())
        advance(1_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        rideToItsSummary(service)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 1)), storedItems())
        assertNull(Prefs(app).restartReportOwed)
        controller.destroyAndWait()
    }

    @Test
    fun aRestartCarriedInsideTheGapGoesOnTheFirstRidesSummary() {
        val lastSeen = wallNow() - LONG_OFF_MS + 60_000L
        Prefs(app).restartReportOwed = RestartDebt(DEAD_PID, lastSeen, lastSeen)
        val controller = startSilent()
        val service = controller.get()
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        assertTrue(service.startedFromDirtyRestart)
        rideToItsSummary(service)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), storedItems())
        controller.destroyAndWait()
    }

    @Test
    fun aSummaryThatReportsTheRestartSettlesIt() {
        diedWith(partial = true)
        summaryItems()
        assertNull(Prefs(app).restartReportOwed)
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertFalse(controller.get().startedFromDirtyRestart)
        controller.destroyAndWait()
    }

    // ── the history row ──────────────────────────────────────────────────────

    /** The row the summary wrote; the recovered checkpoint's is partial. */
    private fun summaryRow() = RideHistoryStore({ app.getExternalFilesDir(null) }).readAll().single { !it.partial }

    @Test
    fun theSummarysRowSaysTheAppRestartedDuringTheRide() {
        diedWith(partial = true)
        summaryItems()
        assertTrue(summaryRow().restarted)
    }

    @Test
    fun aCleanRidesRowSaysNothingOfARestart() {
        summaryItems()
        assertFalse(summaryRow().restarted)
    }

    @Test
    fun theRideAfterARestartsGapIsNotMarkedRestarted() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        advance(LONG_OFF_MS + 10_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        rideToItsSummary(service)
        assertFalse(summaryRow().restarted)
        controller.destroyAndWait()
    }

    /** The radar back past the new-ride gap before any tick posted the ride
     *  that went on after the restart. */
    @Test
    fun aRestartedRideSavedAsTheRadarComesBackSaysSo() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        service.stopLoops()
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        service.maybePostRideSummary(now())
        advance(LONG_OFF_MS + 10_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertTrue(summaryRow().restarted)
        controller.destroyAndWait()
    }

    @Test
    fun aRestartedRideSavedAsTheServiceStopsSaysSo() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        service.stopLoops()
        service.radarLinkCoordinator.markConnected()
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(60_000L)
        controller.destroyAndWait()
        assertTrue(summaryRow().restarted)
    }

    /** The mark only the history row holds must not make the next tick write
     *  the ride to the slot again. */
    @Test
    fun aPostedRestartedRideLeavesNoCheckpointBehind() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        rideToItsSummary(service)
        service.maybePostRideSummary(now())
        assertEquals(emptyList<RideHistoryRecord>(), RideCheckpointStore({ app.getExternalFilesDir(null) }).read())
        controller.destroyAndWait()
    }

    // ── the journal line a start owing a restart writes ─────────────────────
    // In shapes the journal's masking keeps, so a death an hour back reads
    // whole, and with no process id.

    private val owesLine = Regex("""service start owes a mid-ride restart \(carried=(true|false), died (\d+) s before the start, from (exit|checkpoint)\)""")

    private fun owesLines() = LinkEventJournal({ app.getExternalFilesDir(null) }).readTail()
        .map { it.substringAfter(' ').substringAfter(' ') }
        .filter { it.startsWith("service start owes") }

    @Test
    fun aStartOwingANewRestartJournalsHowLongAgoItsProcessDied() {
        advance(HOUR_MS)
        diedWith(partial = true, lastSeenMs = wallNow() - 7_200_000L)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, wallNow() - 3_600_000L)
        startSilent().destroyAndWait()
        val line = owesLines().single()
        val (carried, seconds, from) = checkNotNull(owesLine.matchEntire(line), { line }).destructured
        assertEquals(listOf("false", "exit"), listOf(carried, from))
        assertTrue(line, seconds.toLong() in 3_600L..3_660L)
    }

    @Test
    fun aStartOwingARestartAnEarlierStartCarriedJournalsItAsCarried() {
        diedWith(partial = true, lastSeenMs = wallNow() - 60_000L)
        shadowOf(app).denyPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        startSilent().destroyAndWait()
        val line = owesLines().single()
        val (carried, seconds, from) = checkNotNull(owesLine.matchEntire(line), { line }).destructured
        assertEquals(listOf("true", "checkpoint"), listOf(carried, from))
        assertTrue(line, seconds.toLong() in 60L..120L)
    }

    @Test
    fun aCleanStartJournalsNoRestartOwed() {
        startSilent().destroyAndWait()
        assertEquals(emptyList<String>(), owesLines())
    }

    @Test
    fun aCleanStartWithATooShortRidePostsNothing() {
        val controller = startWithATooShortLeftover()
        advance(DWELL_MS + 1_000L)
        controller.get().maybePostRideSummary(now())
        controller.destroyAndWait()
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        assertEquals(emptyList<AttentionItem>(), storedItems())
    }

    @Test
    fun aCleanSessionsSummaryJournalsNoRestartCause() {
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        service.radarLinkCoordinator.markConnected()
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        controller.destroyAndWait()
        assertEquals(1, summaryRows())
        assertEquals(emptyList<String>(), restartCauseLines())
    }

    /** A notice settles nothing about the ride, so the ride's wakelock stays
     *  held until its own summary or the radar's return. */
    @Test
    fun theNoticeLeavesTheRideWakeLockHeld() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        service.lastRidingActivityMs = now()
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        assertTrue(service.rideWakeLock.isHeld())
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        assertTrue(service.rideWakeLock.isHeld())
        controller.destroyAndWait()
    }

    // ── timed from the death ─────────────────────────────────────────────────
    // The service reads the real wall clock and Robolectric's monotonic one,
    // so a wall instant before `wallNow() - now()` is before this boot. Every
    // margin here is a minute or more, against the milliseconds the wall
    // clock moves between a fixture and the start.

    private fun wallNow() = System.currentTimeMillis()

    /** Started an hour after boot: a death the gap before the start, with the
     *  exit Android recorded. The ride it ended is over, so the radar's first
     *  stream is the next ride, which does not carry the restart. */
    @Test
    fun aDeathTheGapBeforeTheStartIsNoticedAndTheNextRideIsClean() {
        advance(HOUR_MS)
        diedWith(partial = true, lastSeenMs = wallNow() - LONG_OFF_MS - 120_000L)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, wallNow() - LONG_OFF_MS - 60_000L)
        val controller = startSilent()
        val service = controller.get()
        advance(60_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to LOW_MEMORY_LINE), shownInSlot())
        rideToItsSummary(service)
        assertEquals(listOf("Ride summary"), shownInSlot().map { it.first })
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    /** The ride was last checkpointed before a quiet stretch past the gap, and
     *  the process died 2 minutes before the start: the exit times it, so the
     *  radar back half a minute later is the same ride, whose summary carries
     *  it. */
    @Test
    fun aDeathTwoMinutesBeforeTheStartIsTheSameRide() {
        advance(HOUR_MS)
        diedWith(partial = true, lastSeenMs = wallNow() - LONG_OFF_MS - 60_000L)
        recordExit(DEAD_PID, ApplicationExitInfo.REASON_LOW_MEMORY, wallNow() - 120_000L)
        val controller = startSilent()
        val service = controller.get()
        advance(29_000L)
        service.maybePostRideSummary(now())
        advance(1_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        rideToItsSummary(service)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 1)), storedItems())
        controller.destroyAndWait()
    }

    /** The phone died with the app the gap before this boot, and the ride
     *  starts a minute after it: timed from the boot, it would be the same
     *  ride. */
    @Test
    fun aDeathBeforeThisBootIsTimedFromTheDeathNotTheBoot() {
        diedWith(partial = true, pid = null, lastSeenMs = wallNow() - now() - LONG_OFF_MS)
        val controller = startSilent()
        val service = controller.get()
        advance(60_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        rideToItsSummary(service)
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    // ── a radar silent after the restart ─────────────────────────────────────

    private fun startSilent(): ServiceController<BikeRadarService> = Robolectric.buildService(BikeRadarService::class.java).create()

    /** The rider's ride ends a dwell after the radar's drop, not after the
     *  restart, and its summary carries the restart. */
    @Test
    fun aRadarSilentAfterTheRestartThenRiddenGetsNoNoticeTimedFromTheRestart() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        advance(60_000L)
        service.maybePostRideSummary(now())
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        service.rideStats.observeClosePass(closePass())
        advance(60_000L)
        service.radarLinkCoordinator.markDisconnected()
        service.maybePostRideSummary(now())
        advance(DWELL_MS - 1_000L)
        service.maybePostRideSummary(now())
        assertEquals(emptyList<Pair<String, String>>(), shownInSlot())
        advance(1_000L)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        assertEquals(1, summaryRows())
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), storedItems())
        controller.destroyAndWait()
    }

    /** The restart gap is the ride's stop: a radar back inside the new-ride
     *  gap is the same ride, which carries the restart after the notice. */
    @Test
    fun aRadarSilentPastTheDwellThenBackInsideTheGapCarriesTheRestartOnItsSummary() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        advance(DWELL_MS)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        advance(240_000L - DWELL_MS)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        assertEquals(1, summaryRows())
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), storedItems())
        controller.destroyAndWait()
    }

    /** The radar's first stream after the restart, back a second inside the
     *  new-ride gap and gone again 1.5 s later, past it, between two ticks:
     *  still the restart's ride, judged on the time the radar was off, so the
     *  ride's later summary carries the restart. */
    @Test
    fun aFirstStreamBackInsideTheGapThatDropsPastItBeforeATickStaysTheRestartsRide() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        val start = now()
        advance(DWELL_MS)
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        advance(start + LONG_OFF_MS - 1_500L - now())
        service.maybePostRideSummary(now())
        advance(500L)
        service.radarLinkCoordinator.markConnected()
        advance(1_500L)
        service.radarLinkCoordinator.markDisconnected()
        service.maybePostRideSummary(now())
        rideToItsSummary(service)
        assertEquals(listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)), storedItems())
        controller.destroyAndWait()
    }

    /** A first stream past the new-ride gap that drops before any tick sees
     *  the radar on: a new ride, whose summary does not carry the restart. */
    @Test
    fun aRadarFirstStreamingPastTheGapAndDroppingBeforeATickIsANewRide() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        advance(DWELL_MS)
        service.maybePostRideSummary(now())
        advance(LONG_OFF_MS + 10_000L - DWELL_MS)
        service.radarLinkCoordinator.markConnected()
        advance(5_000L)
        service.radarLinkCoordinator.markDisconnected()
        advance(5_000L)
        service.maybePostRideSummary(now())
        rideToItsSummary(service)
        assertEquals(listOf("Ride summary"), shownInSlot().map { it.first })
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    /** No tick ran between the start and the radar's first stream, which
     *  comes past the new-ride gap: a notice, then a new ride. */
    @Test
    fun aRadarFirstStreamingPastTheGapWithNoTickBeforeIsANewRide() {
        diedWith(partial = true)
        val controller = startSilent()
        val service = controller.get()
        advance(LONG_OFF_MS + 10_000L)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        assertEquals(listOf("Needs attention" to GENERAL_LINE), shownInSlot())
        assertFalse(service.startedFromDirtyRestart)
        rideToItsSummary(service)
        assertEquals(listOf("Ride summary"), shownInSlot().map { it.first })
        assertEquals(emptyList<AttentionItem>(), storedItems())
        controller.destroyAndWait()
    }

    /** A short return, a close pass, and a stop past the dwell. */
    private fun rideToItsSummary(service: BikeRadarService) {
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(now())
        service.rideStats.observeClosePass(closePass())
        service.radarLinkCoordinator.markDisconnected()
        advance(DWELL_MS + 1_000L)
        service.maybePostRideSummary(now())
        assertEquals(1, summaryRows())
    }

    /** Each journal line without its "yyyy-MM-dd HH:mm:ss " stamp. */
    private fun restartCauseLines() = LinkEventJournal({ app.getExternalFilesDir(null) }).readTail()
        .map { it.substringAfter(' ').substringAfter(' ') }
        .filter { it.startsWith("service restart cause") }

    private companion object {
        const val DEAD_PID = 4242
        const val LATER_PID = 5151
        const val RUNNING_PID = 6060

        // Ahead of the real wall clock the service reads, so the death is held
        // at the start (`RestartCause.diedAtMonoMs`) and a test not about its
        // timing runs on the shadow clock alone.
        const val RIDE_LAST_SEEN_MS = 4_000_000_000_000L
        const val DWELL_MS = 180_000L
        const val LONG_OFF_MS = 1_800_000L
        const val HOUR_MS = 3_600_000L
        const val GENERAL_LINE = "App restarted mid-ride - no alerts while it was off"
        const val LOW_MEMORY_LINE = "Android closed the app mid-ride to free memory - no alerts while it was off"
        const val CRASHED_LINE = "App crashed mid-ride - no alerts while it was off"
    }
}
