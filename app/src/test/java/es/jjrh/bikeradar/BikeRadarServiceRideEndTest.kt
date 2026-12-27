// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Intent
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.destroyAndWait
import es.jjrh.bikeradar.testutil.stopLoops
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.time.Duration

/** A ride's signals and its end in the service: the riding stamps, the rider's
 *  answers, the history, the charge reminders and the restart flag. */
@RunWith(RobolectricTestRunner::class)
class BikeRadarServiceRideEndTest : BikeRadarServiceHarness() {

    @Test
    fun theEndRideActionReachesTheCoordinator() {
        // The service half of the End ride chain: the main screen's control
        // starts the service with exactly this intent (pinned on the other side
        // by MainScreenEndRideCtaTest.tappingTheControlAsksTheServiceToEndTheRide),
        // and this is what the dispatch arm does with it. Deleting the handler
        // body leaves a control that looks live and silences nothing.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(
            "a fresh service carries no rider declaration",
            !service.radarLinkCoordinator.radarLinkState.value.rideEndedByRider,
        )

        // Another action first. Without this the call could be hoisted out of
        // the when arm, and every start - the notification refresh included -
        // would silence the dead-radar cue with nothing here going red.
        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_UPDATE_NOTIF }, 0, 1)
        assertTrue(
            "only the END_RIDE action may end the ride",
            !service.radarLinkCoordinator.radarLinkState.value.rideEndedByRider,
        )

        service.onStartCommand(BikeRadarService.endRideIntent(app), 0, 2)
        assertTrue(
            "the END_RIDE action must mark the ride ended on the coordinator",
            service.radarLinkCoordinator.radarLinkState.value.rideEndedByRider,
        )
        // The declaration silences a safety cue, so it has to leave a trace a
        // report can read. The coordinator-side test asserts a test double, so
        // without this the production journal lambda could be empty and the
        // default install would be back to recording nothing.
        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue(
            "the rider's declaration must reach the always-on journal, got:\n$journal",
            journal.contains("ride ended by rider"),
        )
        controller.destroyAndWait()
    }

    @Test
    fun theSnoozeActionSaysItWasASnoozeAndTheDismissActionDoesNot() {
        // The coordinator tests call both branches directly, so they cannot see
        // which one each service action picks. Drop the argument at the snooze
        // dispatch and the default would apply, journalling a plain dismissal
        // for a rider who only asked for two minutes of quiet - the confusion
        // the two lines exist to remove, reinstated with every test green.
        val root = app.getExternalFilesDir(null) ?: error("Robolectric always provides an external files dir")
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()

        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_WALKAWAY_SNOOZE }, 0, 1)
        service.onStartCommand(Intent().apply { action = BikeRadarService.ACTION_WALKAWAY_DISMISS }, 0, 2)

        val journal = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue("the snooze must record itself as one, got:\n$journal", journal.contains("snoozed by rider"))
        assertTrue("the dismissal must record itself as one, got:\n$journal", journal.contains("dismissed by rider"))
        controller.destroyAndWait()
    }

    @Test
    fun onCreateFlushesALeftoverRideCheckpointIntoHistory() {
        // A checkpoint slot found at service start means the previous process
        // died before the post-ride summary could append the ride - onCreate
        // must flush it into history and clear the slot. Deleting the
        // recovery block ships as "every crash-recovered ride silently lost";
        // this is the wiring pin for that block.
        val root = app.getExternalFilesDir(null)!!
        File(root, RideHistoryStore.HISTORY_DIR).deleteRecursively()
        val leftover = RideHistoryRecord(
            startedAtMs = 1_000L,
            endedAtMs = 2_000L,
            overtakes = 4,
            closePasses = 1,
            grazingPasses = 0,
            hgvClosePasses = 0,
            peakClosingKmh = 38,
            closingSpeedP90Kmh = null,
            distanceKm = 5.5f,
            exposureSeconds = 900L,
            alertsPerKm = 0.4f,
            tightestPassClearanceM = 0.9f,
            tightestPassClosingKmh = 38,
            partial = true,
        )
        RideCheckpointStore({ root }).write(listOf(leftover))

        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()

        assertEquals(
            "the leftover checkpoint must land in ride history on start",
            listOf(leftover),
            RideHistoryStore({ root }).readAll(),
        )
        assertEquals(
            "the flushed slot must be cleared so it cannot double-append",
            emptyList<RideHistoryRecord>(),
            RideCheckpointStore({ root }).read(),
        )
    }

    @Test
    fun radarStateWithRidingSpeedStampsTheActivityInstant() {
        // Wiring pin for the RadarStateBus collector: a decoded frame with the
        // rider above walking pace must stamp lastRidingActivityMs, the signal
        // the coordinator samples at a disconnect to confirm a radar-only rider
        // was mid-ride (drop cue) and to hold the ride wakelock. Dropping the
        // stamp ships as "radar-only riders never get the dead-radar cue".
        // The collector runs on the service's IO scope, so poll with a deadline.
        RadarStateBus.clear()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertEquals(null, service.lastRidingActivityMs)

        RadarStateBus.publish(RadarState(bikeSpeedMs = 5f))
        val deadline = System.currentTimeMillis() + 5_000L
        while (service.lastRidingActivityMs == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(
            "a frame above walking pace must stamp the riding-activity instant",
            service.lastRidingActivityMs != null,
        )
        controller.destroyAndWait()
    }

    @Test
    fun onlyASpeedlessRadarsTracksStampTheFallbackInstant() {
        // Wiring pin for the second half of that collector. A range-only frame
        // showing traffic must stamp lastTrackActivityMs - it is the only riding
        // signal that cohort has - and a V2 frame must NOT, or the fallback
        // leaks into the cohort whose speed gate was actually measured.
        RadarStateBus.clear()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertEquals(null, service.lastTrackActivityMs)

        val traffic = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f))

        RadarStateBus.publish(RadarState(vehicles = traffic, source = DataSource.V1))
        val deadline = System.currentTimeMillis() + 5_000L
        while (service.lastTrackActivityMs == null && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(
            "a range-only frame showing traffic must stamp the fallback instant",
            service.lastTrackActivityMs != null,
        )

        // Both negatives are proved against a SENTINEL rather than by watching
        // the stamp fail to advance: the monotonic clock does not necessarily
        // move under Robolectric, so a re-stamp could write back the same value
        // and read as untouched. A stamp writes elapsedRealtime, which is not
        // going to be this number.
        val sentinel = 424_242L

        // A clear road is not riding activity. This is the case the whole
        // window measurement rests on: stamping on every V1 frame instead would
        // leave the latch fresh at every ride end.
        service.lastTrackActivityMs = sentinel
        RadarStateBus.publish(RadarState(vehicles = emptyList(), source = DataSource.V1))
        Thread.sleep(300)
        assertEquals(
            "an empty road must not stamp the fallback instant",
            sentinel,
            service.lastTrackActivityMs,
        )

        // A radar that reports rider speed keeps the measured speed gate.
        service.lastTrackActivityMs = sentinel
        RadarStateBus.publish(RadarState(vehicles = traffic, source = DataSource.V2))
        Thread.sleep(300)
        assertEquals(
            "a radar that reports rider speed must not stamp the fallback instant",
            sentinel,
            service.lastTrackActivityMs,
        )

        // The service's OWN clearTrackActivity lambda, driven through the real
        // coordinator across a new-ride gap. The coordinator-side test asserts
        // a test double, so without this the production wiring could be an
        // empty lambda and one ride's traffic would survive into the next with
        // nothing red.
        service.lastTrackActivityMs = sentinel
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(31))
        service.radarLinkCoordinator.markConnected()
        assertEquals(
            "a reconnect that starts a new ride must clear the sighting",
            null,
            service.lastTrackActivityMs,
        )

        controller.destroyAndWait()
    }

    // ── the end-of-ride charge reminders ────────────────────────────────────

    private fun service(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService> {
        app.getSharedPreferences(AttentionStore.PREFS_NAME, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        return controller to controller.get()
    }

    /** The radar back after [off], with the tick that starts the next segment. */
    private fun radarConnects(service: BikeRadarService, off: Duration = Duration.ZERO) {
        ShadowSystemClock.advanceBy(off)
        service.radarLinkCoordinator.markConnected()
        service.maybePostRideSummary(android.os.SystemClock.elapsedRealtime())
    }

    /** The eBike charge level [rideEnds] asks the rider to act on, or null for
     *  no such item. */
    private fun rideEndsAskingToCharge(service: BikeRadarService): Int? = rideEnds(service)[AttentionKind.EBIKE_BATTERY]

    /** An hour on the road, the radar off, and the summary; returns what it
     *  asks the rider to act on. */
    private fun rideEnds(service: BikeRadarService): Map<AttentionKind, Int?> {
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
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
        val store = AttentionStore(app.getSharedPreferences(AttentionStore.PREFS_NAME, android.content.Context.MODE_PRIVATE))
        store.save(emptyList())
        val history = RideHistoryStore({ app.getExternalFilesDir(null) })
        val ridesBefore = history.readAll().size
        service.maybePostRideSummary(android.os.SystemClock.elapsedRealtime() + 181_000L)
        // Without one, "no reminder" would say nothing.
        assertEquals("no summary was posted", ridesBefore + 1, history.readAll().size)
        return store.load().associate { it.kind to it.value }
    }

    /** [service] with a front camera picked and the radar link started on a
     *  radar that never answers. */
    private fun serviceWithRadar(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService> {
        BatteryStateBus.clearForTest()
        Prefs(app).apply {
            dashcamMac = CAMERA
            dashcamOwnership = DashcamOwnership.YES
            dashcamDisplayName = "Front Cam"
        }
        val (controller, service) = service()
        readDevice(service, "RearVue8", RADAR_A, 1)
        idleMainUntil { service.radarLink.currentRadarMac == RADAR_A }
        assertEquals(RADAR_A, service.radarLink.currentRadarMac)
        BikeRadarService.macToSlug[RADAR_A] = "rearvue8"
        return controller to service
    }

    private fun readRadar(pct: Int) = BatteryStateBus.update(BatteryEntry("rearvue8", "RearVue8", pct))

    private fun readCamera(pct: Int) = BatteryStateBus.update(BatteryEntry("front_cam", "Front Cam", pct))

    private fun stop(controller: org.robolectric.android.controller.ServiceController<BikeRadarService>) {
        controller.destroyAndWait()
        BatteryStateBus.clearForTest()
    }

    @Test
    fun theDashcamChargeReminderIsNotRaisedFromAnEarlierRidesLevel() {
        val (controller, service) = serviceWithRadar()
        radarConnects(service)
        readCamera(15)
        assertEquals(15, rideEnds(service)[AttentionKind.DASHCAM_BATTERY])

        // Charged overnight. The camera is heard on the next ride and not read.
        radarConnects(service, off = Duration.ofHours(8))
        BatteryStateBus.markSeen("front_cam")
        assertFalse(AttentionKind.DASHCAM_BATTERY in rideEnds(service))
        stop(controller)
    }

    @Test
    fun theRadarChargeReminderIsNotRaisedFromAnEarlierRidesLevel() {
        val (controller, service) = serviceWithRadar()
        radarConnects(service)
        readRadar(20)
        assertEquals(20, rideEnds(service)[AttentionKind.RADAR_BATTERY])

        radarConnects(service, off = Duration.ofHours(8))
        BatteryStateBus.markSeen("rearvue8")
        assertFalse(AttentionKind.RADAR_BATTERY in rideEnds(service))
        stop(controller)
    }

    @Test
    fun aLevelReadFiveMinutesBeforeTheRideStillRaisesItsReminder() {
        // Everything switched on, then a wait at the door for the radar.
        val (controller, service) = serviceWithRadar()
        readRadar(20)
        readCamera(15)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 10))
        radarConnects(service, off = Duration.ofSeconds(300))
        val asked = rideEnds(service)
        assertEquals(20, asked[AttentionKind.RADAR_BATTERY])
        assertEquals(15, asked[AttentionKind.DASHCAM_BATTERY])
        assertEquals(10, asked[AttentionKind.EBIKE_BATTERY])
        stop(controller)
    }

    @Test
    fun aLevelReadLongerThanFiveMinutesBeforeTheRideRaisesNoReminder() {
        val (controller, service) = serviceWithRadar()
        readRadar(20)
        readCamera(15)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 10))
        radarConnects(service, off = Duration.ofSeconds(301))
        assertEquals(emptyMap<AttentionKind, Int?>(), rideEnds(service))
        stop(controller)
    }

    @Test
    fun theEBikeChargeReminderIsNotRaisedFromAnEarlierRidesLevel() {
        val (controller, service) = service()
        radarConnects(service)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 15))
        assertEquals(15, rideEndsAskingToCharge(service))

        // Charged overnight, and the bike not heard on the next ride.
        radarConnects(service, off = Duration.ofHours(8))
        assertNull(rideEndsAskingToCharge(service))
        controller.destroyAndWait()
    }

    @Test
    fun aLevelReadBeforeTheRideAndNotDuringItRaisesNoReminder() {
        val (controller, service) = service()
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 15))
        radarConnects(service, off = Duration.ofHours(1))
        assertNull(rideEndsAskingToCharge(service))
        controller.destroyAndWait()
    }

    @Test
    fun aLevelFromEarlierInTheRideStillRaisesTheReminderAfterAStop() {
        // The second segment's summary replaces the first's items. The radar was
        // back inside the new-ride gap, so the instant a level is judged
        // from has not moved.
        val (controller, service) = service()
        radarConnects(service)
        service.onEBikeFrame(LiveDataSnapshot(batterySoc = 15))
        assertEquals(15, rideEndsAskingToCharge(service))

        radarConnects(service, off = Duration.ofMinutes(4))
        assertEquals(15, rideEndsAskingToCharge(service))
        controller.destroyAndWait()
    }

    @Test
    fun aRideWithNoEBikeRaisesNoEBikeReminder() {
        val (controller, service) = service()
        radarConnects(service)
        assertNull(rideEndsAskingToCharge(service))
        controller.destroyAndWait()
    }

    // ── a radar back before any tick posted the ride ─────────────────────────

    private fun freshHistoryService(): Pair<org.robolectric.android.controller.ServiceController<BikeRadarService>, BikeRadarService> {
        File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR).deleteRecursively()
        return service()
    }

    private fun history() = RideHistoryStore({ app.getExternalFilesDir(null) }).readAll()

    private fun historyLines() = File(File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR), RideHistoryStore.FILE_NAME)
        .let { if (it.exists()) it.readLines() else emptyList() }

    private fun tick(service: BikeRadarService) = service.maybePostRideSummary(android.os.SystemClock.elapsedRealtime())

    private fun closePass(service: BikeRadarService) = service.rideStats.observeClosePass(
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

    /** The radar off, seen by a tick, then the phone asleep for [off]: the
     *  next tick finds the radar back. Returns the checkpoint as the phone
     *  fell asleep. */
    private fun radarOffThenBackUnseen(service: BikeRadarService, off: Duration): RideHistoryRecord? {
        service.stopLoops()
        service.radarLinkCoordinator.markDisconnected()
        tick(service)
        val slot = File(File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR), RideCheckpointStore.FILE_NAME)
        val held = if (slot.exists()) RideHistoryRecord.fromJsonLine(slot.readText()) else null
        ShadowSystemClock.advanceBy(off)
        service.radarLinkCoordinator.markConnected()
        tick(service)
        return held
    }

    private fun summaryNotifications() = app.getSystemService(android.app.NotificationManager::class.java)
        .activeNotifications.filter { it.notification.channelId == ServiceNotifications.RIDE_SUMMARY_CHANNEL_ID }

    @Test
    fun aRideTheRadarComesBackOverBeforeItWasPostedIsStillSaved() {
        val (controller, service) = freshHistoryService()
        service.radarLinkCoordinator.markConnected()
        closePass(service)
        val held = radarOffThenBackUnseen(service, Duration.ofMinutes(31))

        val ride = history().single()
        assertEquals("the ride as the checkpoint held it, its end included", held, ride)
        assertEquals(1, ride.closePasses)
        assertFalse(ride.partial)
        assertFalse("no restart, so no mark of one", ride.restarted)
        assertEquals(0, summaryNotifications().size)

        tick(service)
        controller.destroyAndWait()
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        assertEquals(1, historyLines().size)
    }

    @Test
    fun aPostedRideIsNotSavedAgainWhenTheRadarReturns() {
        val (controller, service) = freshHistoryService()
        service.radarLinkCoordinator.markConnected()
        closePass(service)
        service.radarLinkCoordinator.markDisconnected()
        service.maybePostRideSummary(android.os.SystemClock.elapsedRealtime() + 181_000L)
        val posted = historyLines()
        assertEquals(1, posted.size)

        // Back and gone again with no tick between, then back for good.
        service.radarLinkCoordinator.markConnected()
        service.radarLinkCoordinator.markDisconnected()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(31))
        service.radarLinkCoordinator.markConnected()

        assertEquals(posted, historyLines())
        controller.destroyAndWait()
    }

    @Test
    fun aRideTooSmallToSummariseIsNotSavedWhenTheRadarReturns() {
        val (controller, service) = freshHistoryService()
        service.radarLinkCoordinator.markConnected()
        radarOffThenBackUnseen(service, Duration.ofMinutes(31))
        assertEquals(emptyList<String>(), historyLines())
        controller.destroyAndWait()
    }

    // ── the rider's ride end time ────────────────────────────────────────────

    /** A meaningful ride with the radar just gone off; returns when it went. */
    private fun rideWithTheRadarOff(service: BikeRadarService): Long {
        service.radarLinkCoordinator.markConnected()
        closePass(service)
        service.radarLinkCoordinator.markDisconnected()
        return service.radarLinkCoordinator.snapshot().radarOffSinceMs!!
    }

    @Test
    fun theRideIsSavedOnceTheRadarHasBeenOffForTheRidersTime() {
        Prefs(app).rideEndAfterMinutes = 10
        val (controller, service) = freshHistoryService()
        val off = rideWithTheRadarOff(service)

        service.maybePostRideSummary(off + 599_000L)
        assertEquals(0, historyLines().size)
        assertEquals(0, summaryNotifications().size)

        service.maybePostRideSummary(off + 600_000L)
        assertEquals(1, historyLines().size)
        assertEquals(1, summaryNotifications().size)
        controller.destroyAndWait()
    }

    @Test
    fun aRideEndTimeChangedWithTheRadarOffAppliesAtOnce() {
        Prefs(app).rideEndAfterMinutes = 15
        val (controller, service) = freshHistoryService()
        val off = rideWithTheRadarOff(service)
        service.maybePostRideSummary(off + 301_000L)
        assertEquals(0, historyLines().size)

        Prefs(app).rideEndAfterMinutes = 5
        service.maybePostRideSummary(off + 301_000L)
        assertEquals(1, historyLines().size)
        controller.destroyAndWait()
    }

    // ── "restarted mid-ride" attention flag ──────────────────────────────────

    // Ended ahead of the real wall clock, so the restart is timed from the
    // service's start and its first ride is the one the checkpoint ended.
    private fun midRideCheckpoint(): RideHistoryRecord = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 4_000_000_000_000L,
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
    )

    @Test
    fun dirtyMarkerAloneDoesNotRaiseTheRestartFlag() {
        // A reinstall / force-stop between rides skips onDestroy (marker still
        // set) but leaves no ride checkpoint. Flagging that as "restarted
        // mid-ride" was a false alarm: the rider got the attention item on
        // the first ride after every reinstall.
        Prefs(app).serviceRunningMarker = true
        File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR).deleteRecursively()

        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(
            "an unclean death with no ride in flight must not raise the restart flag",
            !controller.get().startedFromDirtyRestart,
        )
        controller.destroyAndWait()
    }

    @Test
    fun dirtyMarkerPlusCheckpointRaisesTheFlag_thenFirstSummaryClearsIt() {
        Prefs(app).serviceRunningMarker = true
        File(app.getExternalFilesDir(null), RideHistoryStore.HISTORY_DIR).deleteRecursively()
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(listOf(midRideCheckpoint()))

        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        val service = controller.get()
        assertTrue(
            "unclean death + recovered checkpoint = restarted mid-ride",
            service.startedFromDirtyRestart,
        )

        // Drive one ride to its posted summary (same recipe as the wakelock
        // test): a close pass makes it meaningful, the dwell declares it over.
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
        assertEquals(
            "a summary was posted",
            1,
            RideHistoryStore({ app.getExternalFilesDir(null) }).readAll().count { !it.partial },
        )
        assertTrue(
            "the first posted summary must clear the flag (report once)",
            !service.startedFromDirtyRestart,
        )
        controller.destroyAndWait()
    }

    @Test
    fun cleanShutdownWithLeftoverCheckpointDoesNotRaiseTheFlag() {
        // A clean stop mid-dwell can leave a checkpoint behind with the
        // marker properly cleared: the ride is recovered into history, but
        // nothing "restarted" - no attention item.
        Prefs(app).serviceRunningMarker = false
        RideCheckpointStore({ app.getExternalFilesDir(null) }).write(listOf(midRideCheckpoint()))

        val controller = Robolectric.buildService(BikeRadarService::class.java)
        controller.create()
        assertTrue(
            "a clean shutdown must not raise the restart flag even with a checkpoint",
            !controller.get().startedFromDirtyRestart,
        )
        controller.destroyAndWait()
    }
}
