// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder
import org.robolectric.shadows.ShadowProcess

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

    private fun checkpoint(partial: Boolean) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = RIDE_LAST_SEEN_MS,
        overtakes = 5,
        closePasses = 1,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = 30,
        closingSpeedP90Kmh = 25,
        minLateralClearanceM = 1.2f,
        distanceKm = 3f,
        exposureSeconds = 600L,
        alertsPerKm = 0.5f,
        tightestPassClearanceM = 1.2f,
        tightestPassClosingKmh = 30,
        partial = partial,
    )

    private fun diedWith(partial: Boolean, pid: Int? = DEAD_PID) {
        Prefs(app).serviceRunningMarker = true
        Prefs(app).servicePid = pid
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(checkpoint(partial))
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
            android.os.SystemClock.elapsedRealtime() + RideSummaryNotificationDecider.POST_DWELL_MS + 1_000L,
        )
        controller.destroy()
        return AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE)).load()
    }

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
        controller.destroy()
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
        controller.destroy()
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

    /** Each journal line without its "yyyy-MM-dd HH:mm:ss " stamp. */
    private fun restartCauseLines() = LinkEventJournal({ app.getExternalFilesDir(null) }).readTail()
        .map { it.substringAfter(' ').substringAfter(' ') }
        .filter { it.startsWith("service restart cause") }

    private companion object {
        const val DEAD_PID = 4242
        const val LATER_PID = 5151
        const val RUNNING_PID = 6060
        const val RIDE_LAST_SEEN_MS = 1_700_000_000_000L
    }
}
