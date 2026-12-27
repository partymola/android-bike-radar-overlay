// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.SystemClock
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ConnectionLog
import es.jjrh.bikeradar.testutil.awaitCoroutines
import es.jjrh.bikeradar.testutil.destroyAndWait
import es.jjrh.bikeradar.testutil.stopLoops
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** When a ride is saved, and that it is saved once: on a phone asleep, as the
 *  radar comes back, and as the service stops. */
@RunWith(RobolectricTestRunner::class)
class RideSaveServiceTest : BikeRadarServiceHarness() {

    private val root: File get() = app.getExternalFilesDir(null)!!
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java))

    /** The service with none of its loops running, so only what a test calls,
     *  or an alarm it fires, runs the ride's end. */
    private fun asleep(minutes: Int = 3): ServiceController<BikeRadarService> {
        Prefs(app).rideEndAfterMinutes = minutes
        File(root, RideHistoryStore.HISTORY_DIR).deleteRecursively()
        File(root, LinkEventJournal.JOURNAL_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        service.stopLoops()
        saveLocks.clear()
        val made = service.newRideSaveWakeLock
        service.newRideSaveWakeLock = { made().also { saveLocks += it } }
        return controller
    }

    /** The save's wakelocks since the service started, one for each time the
     *  phone was kept awake. */
    private val saveLocks = CopyOnWriteArrayList<RideWakeLock>()

    private fun keptAwake() = saveLocks.any { it.isHeld() }

    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    private fun tick(service: BikeRadarService) = service.maybePostRideSummary(SystemClock.elapsedRealtime())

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

    private fun radarOn(service: BikeRadarService) {
        service.radarLinkCoordinator.markConnected()
        service.rideEnd.passEdges()
    }

    private fun radarOff(service: BikeRadarService) {
        service.radarLinkCoordinator.markDisconnected()
        service.rideEnd.passEdges()
    }

    /** A ride worth saving, the radar just gone off. */
    private fun rideThenRadarOff(service: BikeRadarService) {
        radarOn(service)
        closePass(service)
        radarOff(service)
    }

    /** From here nothing the service launches runs, so what a radar edge asks
     *  for waits for the next call a test makes. */
    private fun nothingLaunchedRuns(service: BikeRadarService) = service.scope.cancel()

    private fun rows() = RideHistoryStore({ root }).readAll()

    private fun lines(): List<String> = File(File(root, RideHistoryStore.HISTORY_DIR), RideHistoryStore.FILE_NAME)
        .let { if (it.isFile) it.readLines() else emptyList() }

    private fun slot(): RideHistoryRecord? = File(File(root, RideHistoryStore.HISTORY_DIR), RideCheckpointStore.FILE_NAME)
        .let { if (it.exists()) RideHistoryRecord.fromJsonLine(it.readText()) else null }

    private fun summaries() = app.getSystemService(NotificationManager::class.java)
        .activeNotifications.count { it.notification.channelId == ServiceNotifications.RIDE_SUMMARY_CHANNEL_ID }

    private fun alarmTimes() = alarms.scheduledAlarms.filter { it.getType() == AlarmManager.ELAPSED_REALTIME_WAKEUP }.map { it.triggerAtMs }

    private fun fireTheAlarm() {
        alarms.fireAlarm(alarms.scheduledAlarms.single { it.getType() == AlarmManager.ELAPSED_REALTIME_WAKEUP })
    }

    private fun saveLines() = LinkEventJournal({ root }).readTail()
        .map { it.substringAfter(' ').substringAfter(' ') }
        .filter { it.startsWith("ride saved") }

    // ── the radar back ───────────────────────────────────────────────────────

    @Test
    fun aRadarBackAtTheRidersTimeSavesTheRideAndStartsAnotherWithNoTick() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        val held = slot()
        assertNotNull(held)
        val first = service.rideStats

        advance(180_000L)
        // Nothing but the edge itself runs the ride's end.
        service.radarLinkCoordinator.markConnected()
        idleMainUntil { rows().isNotEmpty() && slot() == null }
        assertEquals("the ride as it stood when the radar went off", listOf(held), rows())
        assertFalse(rows().single().partial)
        assertFalse(rows().single().restarted)
        assertNull(slot())
        assertNotSame(first, service.rideStats)
        assertEquals("no summary for a ride saved as the next begins", 0, summaries())

        closePass(service)
        closePass(service)
        radarOff(service)
        advance(180_000L)
        tick(service)
        assertEquals(listOf(2, 1), rows().map { it.closePasses })
        assertEquals(2, lines().size)
        controller.destroyAndWait()
    }

    @Test
    fun aRadarBackSoonerThanTheRidersTimeCarriesTheRideOn() {
        val controller = asleep(minutes = 10)
        val service = controller.get()
        rideThenRadarOff(service)
        advance(540_000L)
        radarOn(service)
        assertEquals(0, lines().size)
        closePass(service)
        radarOff(service)
        advance(600_000L)
        tick(service)
        assertEquals("one row for the whole trip", 2, rows().single().closePasses)
        assertEquals(1, lines().size)
        controller.destroyAndWait()
    }

    @Test
    fun theRidersTimeIsJudgedToTheMillisecond() {
        for ((off, saved) in listOf(599_999L to 0, 600_000L to 1)) {
            val controller = asleep(minutes = 10)
            rideThenRadarOff(controller.get())
            advance(off)
            controller.get().radarLinkCoordinator.markConnected()
            // A tick that comes late does not make the stop longer.
            advance(5_000L)
            tick(controller.get())
            assertEquals("off for $off ms", saved, lines().size)
            controller.destroyAndWait()
        }
    }

    /** A stop of 10 s is 10 s long however late its edges are passed, and one
     *  of the rider's time ends the ride though the radar drops again. */
    @Test
    fun aRadarEdgePassedLateIsJudgedOnWhenItHappened() {
        for ((off, saved) in listOf(10_000L to 0, 180_000L to 1)) {
            val controller = asleep()
            val service = controller.get()
            radarOn(service)
            closePass(service)
            val ride = service.rideStats
            nothingLaunchedRuns(service)
            service.radarLinkCoordinator.markDisconnected()
            advance(off)
            service.radarLinkCoordinator.markConnected()
            advance(1_000L)
            service.radarLinkCoordinator.markDisconnected()
            assertEquals(0, lines().size)
            advance(170_000L)
            tick(service)
            assertEquals("off for $off ms", saved, lines().size)
            assertEquals("off for $off ms", saved == 0, ride === service.rideStats)
            assertEquals(0, summaries())
            controller.destroyAndWait()
        }
    }

    @Test
    fun aRideTooSmallToSaveCarriesOnForUpToHalfAnHour() {
        val controller = asleep()
        val service = controller.get()
        radarOn(service)
        val ride = service.rideStats
        radarOff(service)
        advance(1_799_999L)
        radarOn(service)
        assertSame(ride, service.rideStats)
        radarOff(service)
        advance(1_800_000L)
        radarOn(service)
        assertNotSame(ride, service.rideStats)
        assertEquals(0, lines().size)
        controller.destroyAndWait()
    }

    /** One that hangs keeps the passes behind it off every other thread. */
    @Test
    fun aHungSaveTakesOneThreadHoweverManyEdgesFollow() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        advance(180_000L)
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        onEachFileAccess(service) {
            hung.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        try {
            service.radarLinkCoordinator.markConnected()
            idleMainUntil { hung.count == 0L }
            assertEquals(0L, hung.count)
            repeat(100) {
                service.radarLinkCoordinator.markDisconnected()
                service.radarLinkCoordinator.markConnected()
            }
            val other = service.scope.launch { }
            idleMainUntil { other.isCompleted }
            assertTrue("nothing else the service runs has a thread left", other.isCompleted)
        } finally {
            release.countDown()
        }
        controller.destroyAndWait()
    }

    @Test
    fun aHungSaveLeavesOneOfTheTicksPassesWaiting() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        advance(180_000L)
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        onEachFileAccess(service) {
            hung.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        try {
            service.radarLinkCoordinator.markConnected()
            assertTrue(hung.await(10, TimeUnit.SECONDS))
            val passes = service.scope.coroutineContext.job.children.count { it.isActive }
            repeat(100) { service.rideEnd.onTick() }
            assertEquals(passes + 1, service.scope.coroutineContext.job.children.count { it.isActive })
        } finally {
            release.countDown()
        }
        idleMainUntil { service.scope.coroutineContext.job.children.none { it.isActive } }
        // And one that has run gives way to the next.
        closePass(service)
        service.rideEnd.onTick()
        idleMainUntil { slot() != null }
        assertEquals("the ride since the radar came back", 1, slot()?.closePasses)
        controller.destroyAndWait()
    }

    /** A ride under way has no radar edge to checkpoint it, so only the tick
     *  does. */
    @Test
    fun theServicesOwnTickCheckpointsTheRideUnderWay() {
        File(root, RideHistoryStore.HISTORY_DIR).deleteRecursively()
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        radarOn(service)
        closePass(service)
        assertNull(slot())
        // Wakes the tick, which would else come in 30 s.
        service.radarLinkCoordinator.markRideEndedByRider()
        idleMainUntil { slot() != null }
        assertEquals(true, slot()?.partial)
        controller.destroyAndWait()
    }

    /** Here on a stored time that cannot be read. */
    @Test
    fun aRideEndThatThrowsAsTheRadarComesBackLeavesTheLinkUp() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        val prefs = app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("ride_end_after_min", "3").commit()
        advance(60_000L)
        radarOn(service)
        assertTrue(service.radarLinkCoordinator.snapshot().radarStreaming)
        // Nor does it reach the tick, which goes on to the other alarms.
        tick(service)
        prefs.edit().remove("ride_end_after_min").commit()
        radarOff(service)
        advance(180_000L)
        tick(service)
        assertEquals(1, lines().size)
        controller.destroyAndWait()
    }

    // ── a phone asleep ───────────────────────────────────────────────────────

    @Test
    fun thePhoneIsKeptAwakeAsTheRadarGoesOffUntilTheAlarmIsSet() {
        val controller = asleep()
        val service = controller.get()
        radarOn(service)
        closePass(service)
        val awake = CopyOnWriteArrayList<Boolean>()
        onEachFileAccess(service) { if (alarmTimes().isEmpty()) awake += keptAwake() }
        assertEquals(0, saveLocks.size)
        service.radarLinkCoordinator.markDisconnected()
        idleMainUntil { alarmTimes().isNotEmpty() && !keptAwake() }
        assertEquals(1, alarmTimes().size)
        assertEquals("kept awake until the alarm is set", setOf(true), awake.toSet())
        assertFalse("and no longer", keptAwake())

        // Taken by the edge itself, not by what it launches.
        radarOn(service)
        assertEquals("a radar back takes none", 1, saveLocks.size)
        nothingLaunchedRuns(service)
        service.radarLinkCoordinator.markDisconnected()
        assertEquals(listOf(10_000L, 10_000L), saveLocks.map { it.lastCapMs })
        idleMainUntil { !keptAwake() }
        assertFalse("nor is it left held", keptAwake())
        service.radarLinkCoordinator.markDisconnected()
        assertEquals("a failed attempt to reconnect takes none", 2, saveLocks.size)
        controller.destroyAndWait()
    }

    /** One that waits behind a pass that hangs must not get what is left of
     *  that pass's 10 s. */
    @Test
    fun eachDropKeepsThePhoneAwakeForItsOwnTenSeconds() {
        val controller = asleep()
        val service = controller.get()
        radarOn(service)
        closePass(service)
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        onEachFileAccess(service) {
            hung.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        try {
            service.radarLinkCoordinator.markDisconnected()
            assertTrue(hung.await(10, TimeUnit.SECONDS))
            service.radarLinkCoordinator.markConnected()
            service.radarLinkCoordinator.markDisconnected()
            assertEquals(listOf(10_000L, 10_000L), saveLocks.map { it.lastCapMs })
            assertEquals(listOf(true, true), saveLocks.map { it.isHeld() })
            assertNotSame("one lock, whose cap runs from the first drop", saveLocks[0], saveLocks[1])
        } finally {
            release.countDown()
        }
        idleMainUntil { !keptAwake() }
        assertFalse(keptAwake())
        controller.destroyAndWait()
    }

    @Test
    fun anAlarmSavesTheRideAtTheRidersTimeOnAPhoneAsleep() {
        val controller = asleep(minutes = 10)
        val service = controller.get()
        rideThenRadarOff(service)
        val off = SystemClock.elapsedRealtime()
        assertEquals("one alarm that wakes the phone", listOf(off + 600_000L), alarmTimes())
        val alarm = alarms.scheduledAlarms.single()
        tick(service)
        assertSame("a tick does not set it again", alarm, alarms.scheduledAlarms.single())

        advance(600_000L)
        val link = service.radarLinkCoordinator.snapshot()
        val awake = CopyOnWriteArrayList<Boolean>()
        onEachFileAccess(service) { if (lines().isEmpty()) awake += keptAwake() }
        fireTheAlarm()
        idleMainUntil { saveLines().isNotEmpty() && !keptAwake() }
        assertEquals("kept awake until the ride is saved", setOf(true), awake.toSet())
        assertEquals("as the radar went off, and for the alarm", listOf(10_000L, 10_000L), saveLocks.map { it.lastCapMs })
        assertFalse("and no longer", keptAwake())
        assertEquals(1, lines().size)
        assertEquals(1, summaries())
        assertNull(slot())
        assertEquals("the link and its alarms are left as they were", link, service.radarLinkCoordinator.snapshot())
        assertEquals("nothing left to wake for", emptyList<Long>(), alarmTimes())

        tick(service)
        assertEquals(1, lines().size)
        assertEquals(emptyList<Long>(), alarmTimes())
        controller.destroyAndWait()
    }

    /** Once the alarm's callback has returned nothing else keeps the phone
     *  awake for the save it launched. */
    @Test
    fun theAlarmLeavesThePhoneAwakeBeforeTheSaveStarts() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        advance(180_000L)
        assertEquals("the drop's own", 1, saveLocks.size)
        nothingLaunchedRuns(service)
        fireTheAlarm()
        idleMainUntil { alarmTimes().isEmpty() && saveLocks.size > 1 }
        assertEquals(listOf(10_000L, 10_000L), saveLocks.map { it.lastCapMs })
        controller.destroyAndWait()
    }

    @Test
    fun theAlarmMovesWithTheRidersTime() {
        val controller = asleep(minutes = 5)
        val service = controller.get()
        rideThenRadarOff(service)
        val off = SystemClock.elapsedRealtime()
        advance(60_000L)
        Prefs(app).rideEndAfterMinutes = 15
        tick(service)
        assertEquals(listOf(off + 900_000L), alarmTimes())
        controller.destroyAndWait()
    }

    @Test
    fun anAlarmThatComesEarlyIsSetAgain() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        val off = SystemClock.elapsedRealtime()
        val first = alarms.scheduledAlarms.single()
        advance(179_999L)
        fireTheAlarm()
        idleMainUntil { alarms.scheduledAlarms.any { it !== first } }
        assertNotSame(first, alarms.scheduledAlarms.single())
        assertEquals(listOf(off + 180_000L), alarmTimes())
        assertEquals(0, lines().size)
        controller.destroyAndWait()
    }

    @Test
    fun theRadarBackOrAStopTakesTheAlarmAway() {
        val ends = listOf<(ServiceController<BikeRadarService>) -> Unit>(
            { radarOn(it.get()) },
            { it.destroyAndWait() },
        )
        for ((i, end) in ends.withIndex()) {
            val controller = asleep()
            rideThenRadarOff(controller.get())
            assertEquals(1, alarmTimes().size)
            end(controller)
            assertEquals("end $i", emptyList<Long>(), alarmTimes())
            if (i == 0) controller.destroyAndWait()
        }
    }

    @Test
    fun aRideTooSmallToSaveSetsNoAlarm() {
        val controller = asleep()
        val service = controller.get()
        radarOn(service)
        radarOff(service)
        tick(service)
        assertEquals(emptyList<Long>(), alarmTimes())
        controller.destroyAndWait()
    }

    /** With no eBike a distance-only radar gives no speed, so no distance and
     *  no close pass, and only the time in traffic makes the ride worth
     *  saving. */
    @Test
    fun aRideOnADistanceOnlyRadarIsSavedForItsTimeInTrafficAlone() {
        val controller = asleep()
        val service = controller.get()
        val car = Vehicle(id = 1, distanceM = 30, speedMs = 0f, lateralUnknown = true)
        radarOn(service)
        // The first frame begins the ride and adds no time.
        repeat(301) {
            service.rideStats.observeFrame(RadarState(vehicles = listOf(car), source = DataSource.V1), counting = false, turnState = TurnStateDecider.State.IDLE)
            advance(1_000L)
        }
        radarOff(service)
        advance(180_000L)
        tick(service)
        val ride = rows().single()
        assertEquals(300L, ride.exposureSeconds)
        assertEquals(0f, ride.distanceKm)
        assertEquals(0, ride.closePasses)
        assertEquals(1, summaries())
        controller.destroyAndWait()
    }

    /** The wall clock stands still while the test moves the other, so the three
     *  minutes the radar was off show in the end the summary works out. */
    @Test
    fun aRideSavedWithItsSummaryEndsWhenTheRadarWentOff() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        val before = System.currentTimeMillis()
        advance(180_000L)
        tick(service)
        val after = System.currentTimeMillis()
        assertEquals(1, summaries())
        val ended = rows().single().endedAtMs
        assertTrue("$ended", ended in before - 180_000L..after - 180_000L)
        controller.destroyAndWait()
    }

    /** The alert comes a minute after the drop and again at four, and the
     *  summary at three unless the rider changed it. */
    @Test
    fun theDeadRadarAlertsRepeatFindsTheRidesWakeLockHeldAfterTheSummary() {
        val controller = asleep()
        val service = controller.get()
        fun alerts() = LinkEventJournal({ root }).readTail().count { "dead-radar alert sounded" in it }
        fun alertTick() = service.radarLinkCoordinator.evaluateRadarDrop(SystemClock.elapsedRealtime())
        radarOn(service)
        closePass(service)
        advance(60_000L)
        service.lastRidingActivityMs = SystemClock.elapsedRealtime()
        radarOff(service)
        advance(60_000L)
        alertTick()
        assertEquals(1, alerts())
        advance(120_000L)
        tick(service)
        assertEquals(1, summaries())
        assertEquals(1, lines().size)
        advance(60_000L)
        assertTrue("the phone may sleep through the repeat", service.rideWakeLock.isHeld())
        alertTick()
        assertEquals(2, alerts())
        advance(61_000L)
        assertFalse("held past 300 s", service.rideWakeLock.isHeld())
        controller.destroyAndWait()
    }

    /** [ofTheLog]: only the connection log's, which has a thread of its own;
     *  else every other. */
    private fun onEachFileAccess(service: BikeRadarService, ofTheLog: Boolean = false, look: () -> Unit) {
        val base = object : ContextWrapper(service.baseContext) {
            override fun getExternalFilesDir(type: String?): File? {
                if (Throwable().stackTrace.any { "LinkEventJournal" in it.className } == ofTheLog) look()
                return super.getExternalFilesDir(type)
            }
        }
        ReflectionHelpers.setField(ContextWrapper::class.java, service, "mBase", base)
    }

    // ── the service stopping ─────────────────────────────────────────────────

    @Test
    fun aServiceStoppedWithTheRadarOffSavesACompleteRideAtOnce() {
        val controller = asleep()
        rideThenRadarOff(controller.get())
        val held = slot()
        advance(60_000L)
        controller.destroyAndWait()
        assertEquals(listOf(held), rows())
        assertFalse(rows().single().partial)
        assertNull(slot())
        assertEquals(0, summaries())
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        assertEquals(1, lines().size)
    }

    /** The stop comes before what the radar's end launched has run. */
    @Test
    fun aServiceStoppedAsTheRadarGoesOffSavesACompleteRide() {
        val controller = asleep()
        val service = controller.get()
        radarOn(service)
        closePass(service)
        tick(service)
        assertEquals(true, slot()?.partial)
        nothingLaunchedRuns(service)
        service.radarLinkCoordinator.markDisconnected()
        controller.destroyAndWait()
        assertFalse(rows().single().partial)
        assertNull(slot())
        assertEquals("the drop's alarm would wake the phone for nothing", emptyList<Long>(), alarmTimes())
    }

    /** What the pipeline's last frames add once the drop's own pass has run. */
    @Test
    fun aClosePassCountedAfterTheRadarWentOffIsInTheRideAStopSaves() {
        val controller = asleep()
        rideThenRadarOff(controller.get())
        closePass(controller.get())
        tick(controller.get())
        controller.destroyAndWait()
        assertEquals(2, rows().single().closePasses)
    }

    @Test
    fun aServiceStoppedAfterTheRideWasSavedSavesNothingMore() {
        val controller = asleep()
        rideThenRadarOff(controller.get())
        advance(180_000L)
        tick(controller.get())
        controller.destroyAndWait()
        assertEquals(1, lines().size)
    }

    /** The link reports its end after the stop, which is not the radar going
     *  off. */
    @Test
    fun aServiceStoppedWithTheRadarOnLeavesTheRideToTheNextStart() {
        val controller = asleep()
        val service = controller.get()
        service.radarLinkCoordinator.markConnected()
        closePass(service)
        tick(service)
        controller.destroyAndWait()
        radarOff(service)
        assertEquals(0, lines().size)
        assertEquals(true, slot()?.partial)
        assertEquals(emptyList<Long>(), alarmTimes())
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        assertTrue(rows().single().partial)
    }

    // ── a save that fails ────────────────────────────────────────────────────

    private val historyFile get() = File(File(root, RideHistoryStore.HISTORY_DIR), RideHistoryStore.FILE_NAME)

    /** A folder where the history belongs: no ride can be written to it. */
    private fun historyTakesNoRide() {
        historyFile.delete()
        assertTrue(historyFile.mkdirs())
    }

    private fun historyTakesRidesAgain() = assertTrue(historyFile.delete())

    /** With the end [held] has: a summary works its own out from the wall
     *  clock, which the test's does not move. */
    private fun List<RideHistoryRecord?>.ending(held: RideHistoryRecord) = map { it?.copy(endedAtMs = held.endedAtMs) }

    @Test
    fun aRideTheHistoryCannotTakeStaysInTheCheckpointUntilItCan() {
        val ends = listOf<(ServiceController<BikeRadarService>) -> Unit>({ tick(it.get()) }, { radarOn(it.get()) }, { it.destroyAndWait() })
        for ((i, end) in ends.withIndex()) {
            val controller = asleep()
            val service = controller.get()
            rideThenRadarOff(service)
            val held = slot()!!
            historyTakesNoRide()
            advance(185_900L)
            end(controller)
            assertEquals("end $i", 0, lines().size)
            assertEquals("end $i", listOf(held), listOf(slot()).ending(held))
            assertEquals("end $i: not logged as saved", emptyList<String>(), saveLines())
            // The summary does not wait for the file.
            assertEquals("end $i", if (i == 0) 1 else 0, summaries())
            app.getSystemService(NotificationManager::class.java).cancelAll()

            historyTakesRidesAgain()
            advance(10_000L)
            if (i == 2) {
                Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
            } else {
                tick(service)
                assertEquals("end $i", listOf("ride saved 195 s after the radar went off"), saveLines())
            }
            assertEquals("end $i", listOf(held), rows().ending(held))
            assertNull("end $i", slot())
            tick(service)
            assertEquals("end $i", 1, lines().size)
            assertEquals("end $i: nor is it posted again", 0, summaries())
            if (i < 2) controller.destroyAndWait()
        }
    }

    /** The app dies with one ride finished and unsaved and the next begun. */
    @Test
    fun aRideBegunOverAnUnsavedOneIsKeptBesideIt() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        historyTakesNoRide()
        advance(180_000L)
        radarOn(service)
        closePass(service)
        closePass(service)
        tick(service)
        nothingLaunchedRuns(service)
        historyTakesRidesAgain()
        Robolectric.buildService(BikeRadarService::class.java).create().destroyAndWait()
        assertEquals(listOf(2 to true, 1 to false), rows().map { it.closePasses to it.partial })
        assertNull(slot())
        controller.destroyAndWait()
    }

    @Test
    fun aRideRecoveredAtAStartWaitsForTheHistoryToo() {
        val before = asleep()
        rideThenRadarOff(before.get())
        val held = slot()
        before.destroyAndWait()
        File(root, RideHistoryStore.HISTORY_DIR).deleteRecursively()
        RideCheckpointStore({ root }).write(listOf(held!!))
        historyTakesNoRide()
        val service = Robolectric.buildService(BikeRadarService::class.java).create()
        service.get().stopLoops()
        assertEquals(held, slot())
        historyTakesRidesAgain()
        tick(service.get())
        assertEquals(listOf(held), rows())
        assertNull(slot())
        service.destroyAndWait()
    }

    /** What the pipeline's last frame adds after the summary. */
    @Test
    fun figuresThatComeAfterTheSummaryDoNotSaveTheRideAgain() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        advance(180_000L)
        tick(service)
        closePass(service)
        tick(service)
        assertNull(slot())
        radarOn(service)
        assertEquals(listOf(1), rows().map { it.closePasses })
        assertEquals(1, lines().size)
        controller.destroyAndWait()
    }

    @Test
    fun aSummaryThatCannotBePostedStillSavesTheRide() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        val held = slot()!!
        val base = object : ContextWrapper(service.baseContext) {
            override fun getPackageManager(): PackageManager = throw IllegalStateException("no notification")
        }
        ReflectionHelpers.setField(ContextWrapper::class.java, service, "mBase", base)
        advance(180_000L)
        tick(service)
        assertEquals(0, summaries())
        assertEquals(listOf(held), rows().ending(held))
        assertNull(slot())
        controller.destroyAndWait()
    }

    /** Here on an attention store that cannot be read. */
    @Test
    fun aRestartNoticeThatThrowsStillStartsTheNextRideAfresh() {
        Prefs(app).serviceRunningMarker = true
        val owed = RestartDebt(4242, 4_000_000_000_000L, 4_000_000_000_000L)
        Prefs(app).restartReportOwed = owed
        val controller = asleep()
        val service = controller.get()
        val before = service.rideStats
        app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE).edit().putInt("items", 1).commit()
        advance(1_800_000L)
        radarOn(service)
        assertNotSame(before, service.rideStats)
        assertEquals("still owed, so the next start reports it", owed, Prefs(app).restartReportOwed)
        app.getSharedPreferences(AttentionStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        controller.destroyAndWait()
    }

    // ── the connection log ───────────────────────────────────────────────────

    @Test
    fun eachSaveIsLoggedWithHowLongTheRadarHadBeenOff() {
        val ends = listOf<Pair<String, (ServiceController<BikeRadarService>) -> Unit>>(
            "ride saved 185 s after the radar went off" to { tick(it.get()) },
            "ride saved 185 s after the radar went off" to { radarOn(it.get()) },
            "ride saved 185 s after the radar went off" to { it.destroyAndWait() },
        )
        for ((i, end) in ends.withIndex()) {
            val controller = asleep()
            rideThenRadarOff(controller.get())
            advance(185_900L)
            end.second(controller)
            assertEquals("end $i", listOf(end.first), saveLines())
            if (i < 2) controller.destroyAndWait()
        }
    }

    private fun logged(start: String) = LinkEventJournal({ root }).readTail()
        .map { it.substringAfter(' ').substringAfter(' ') }
        .filter { it.startsWith(start) }

    @Test
    fun aRideTooSmallToSaveIsLoggedOnce() {
        val ends = listOf<(ServiceController<BikeRadarService>) -> Unit>(
            { c ->
                // Judged by every tick from here, and the same ride after a short stop.
                radarOff(c.get())
                advance(180_000L)
                repeat(3) { tick(c.get()) }
                radarOn(c.get())
                radarOff(c.get())
                advance(180_000L)
                tick(c.get())
                advance(1_800_000L)
                radarOn(c.get())
            },
            { c ->
                // A phone asleep until the next ride.
                radarOff(c.get())
                advance(1_800_000L)
                radarOn(c.get())
            },
            { c ->
                radarOff(c.get())
                c.destroyAndWait()
            },
            { it.destroyAndWait() },
        )
        for ((i, end) in ends.withIndex()) {
            val controller = asleep()
            radarOn(controller.get())
            tick(controller.get())
            assertEquals("end $i", emptyList<String>(), logged("ride not saved"))
            end(controller)
            assertEquals("end $i", listOf(tooSmall), logged("ride not saved"))
            if (i < 2) controller.destroyAndWait()
        }
    }

    /** The log is on the same storage, so it loses the line that said why. */
    @Test
    fun whyARideWaitedReachesTheLogOnceThereIsStorageAgain() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        ConnectionLog.writeQueued()
        val gone = AtomicBoolean(true)
        val base = object : ContextWrapper(service.baseContext) {
            override fun getExternalFilesDir(type: String?): File? = if (gone.get()) null else super.getExternalFilesDir(type)
        }
        ReflectionHelpers.setField(ContextWrapper::class.java, service, "mBase", base)
        advance(185_900L)
        repeat(3) { tick(service) }
        ConnectionLog.writeQueued()
        gone.set(false)
        advance(10_000L)
        tick(service)
        assertEquals("written to no file", emptyList<String>(), logged("ride not saved yet"))
        assertEquals(listOf("log lines lost while the file could not be written (lost=1)"), logged("log lines lost"))
        assertEquals(listOf("ride saved 195 s after the radar went off"), saveLines())
        assertEquals(listOf("ride waited to be saved: the history had not taken it (no-storage)"), logged("ride waited"))
        controller.destroyAndWait()
    }

    private val tooSmall = "ride not saved: too little traffic and distance, and no close pass counted"

    @Test
    fun eachRideTooSmallToSaveIsLogged() {
        val controller = asleep()
        val service = controller.get()
        for (ended in 0..2) {
            radarOn(service)
            assertEquals(List(ended) { tooSmall }, logged("ride not saved"))
            radarOff(service)
            advance(1_800_000L)
        }
        controller.destroyAndWait()
        assertEquals("the last as the service stops", List(3) { tooSmall }, logged("ride not saved"))
    }

    /** Here on figures that cannot be read as the service stops. */
    @Test
    fun aRideThatCannotBeJudgedAsTheServiceStopsLeavesTheRestOfTheStopToRun() {
        val controller = asleep()
        val service = controller.get()
        service.lastRidingActivityMs = SystemClock.elapsedRealtime()
        radarOn(service)
        radarOff(service)
        assertTrue(service.rideWakeLock.isHeld())
        var made = false
        service.rideStats = RideStatsAccumulator(monoMsProvider = {
            check(!made) { "no figures" }
            made = true
            0L
        })
        ShadowLog.clear()
        controller.destroyAndWait()
        assertEquals(1, ShadowLog.getLogsForTag("BikeRadar").count { it.msg == "could not log a ride too small to save: IllegalStateException" })
        assertFalse(service.rideWakeLock.isHeld())
        assertNull(BikeRadarService.radarLinkStateForUi)
    }

    @Test
    fun noRideAtAllAndARideSavedAreNotLoggedAsTooSmall() {
        val rides = listOf<(BikeRadarService) -> Unit>(
            // The radar never streamed: a first attempt that failed.
            {
                radarOff(it)
                advance(180_000L)
                tick(it)
            },
            {
                rideThenRadarOff(it)
                advance(180_000L)
                tick(it)
                advance(1_800_000L)
                tick(it)
            },
            { rideThenRadarOff(it) },
            {
                radarOn(it)
                closePass(it)
            },
            // Saved by its summary, then by the radar coming back.
            {
                rideThenRadarOff(it)
                advance(180_000L)
                tick(it)
                radarOn(it)
                closePass(it)
            },
            {
                rideThenRadarOff(it)
                advance(180_000L)
                radarOn(it)
                closePass(it)
            },
            // Too small at its first stop, but not once it is over.
            {
                radarOn(it)
                radarOff(it)
                advance(600_000L)
                tick(it)
                radarOn(it)
                closePass(it)
                radarOff(it)
            },
        )
        for ((i, ride) in rides.withIndex()) {
            val controller = asleep()
            ride(controller.get())
            controller.destroyAndWait()
            assertEquals("ride $i", emptyList<String>(), logged("ride not saved"))
        }
        // The ride before a restart is not this process's to judge.
        Prefs(app).restartReportOwed = RestartDebt(4242, 4_000_000_000_000L, 4_000_000_000_000L)
        val controller = asleep()
        advance(1_800_000L)
        radarOn(controller.get())
        assertEquals(emptyList<String>(), logged("ride not saved"))
        controller.destroyAndWait()
    }

    /** Here on a stored time that cannot be read. */
    @Test
    fun aRideEndThatKeepsThrowingIsLoggedOncePerDrop() {
        val controller = asleep()
        val service = controller.get()
        radarOn(service)
        closePass(service)
        val prefs = app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("ride_end_after_min", "3").commit()
        val line = "ride end pass threw ClassCastException"
        ShadowLog.clear()
        for (drop in 1..2) {
            radarOff(service)
            repeat(3) { tick(service) }
            radarOn(service)
            assertEquals(List(drop) { line }, logged("ride end pass"))
            assertEquals("in logcat too", drop, ShadowLog.getLogsForTag("BikeRadar").count { it.msg.startsWith("ride end skipped") })
        }
        prefs.edit().remove("ride_end_after_min").commit()
        controller.destroyAndWait()
    }

    /** The wait as the tick notices it, not its whole length, and once each
     *  time a pass is held up. A phone's sleep is no part of it. */
    @Test
    fun aRideEndHeldUpIsLoggedOnceWithItsWaitSoFar() {
        val controller = asleep()
        val service = controller.get()
        rideThenRadarOff(service)
        advance(180_000L)
        val line = "ride end held up: a pass asked for 10 s ago has not finished"
        for (hold in 1..2) {
            val hung = CountDownLatch(1)
            val release = CountDownLatch(1)
            onEachFileAccess(service) {
                hung.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
            try {
                service.rideEnd.onTick()
                assertTrue(hung.await(10, TimeUnit.SECONDS))
                ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(30))
                advance(9_999L)
                service.rideEnd.onTick()
                assertEquals(List(hold - 1) { line }, logged("ride end held up"))
                repeat(3) {
                    advance(1L)
                    service.rideEnd.onTick()
                }
                assertEquals(List(hold) { line }, logged("ride end held up"))
            } finally {
                release.countDown()
            }
            idleMainUntil { service.scope.coroutineContext.job.children.none { it.isActive } }
            // A new ride, for the next tick to write.
            radarOn(service)
            closePass(service)
        }
        controller.destroyAndWait()
    }

    /** No AudioTrack plays under Robolectric, so every cue fails, in turn on
     *  the beeper's one thread: only the alert's own failure is logged. */
    @Test
    fun aDeadRadarAlertThatCannotPlayIsLogged() {
        val controller = asleep()
        val service = controller.get()
        val beeper = service.alertBeeper!!
        radarOn(service)
        advance(60_000L)
        service.lastRidingActivityMs = SystemClock.elapsedRealtime()
        radarOff(service)
        advance(60_000L)
        beeper.playClear()
        service.radarLinkCoordinator.evaluateRadarDrop(SystemClock.elapsedRealtime())
        beeper.unrecorded.playRadarDropped()
        beeper.playClear()
        idleMainUntil { service.cueFailedThisRide == 3 }
        assertEquals("the preview is not the ride's", 3, service.cueFailedThisRide)
        assertEquals(setOf("dead-radar alert sounded (cue 1)", "dead-radar alert could not play (cue 1)"), logged("dead-radar alert").toSet())
        assertEquals(2, logged("dead-radar alert").size)
        controller.destroyAndWait()
    }

    /** The log's own thread is held until the stop waits for it. */
    @Test
    fun aStoppedServiceHasWrittenItsLogToItsLastLine() {
        val controller = asleep()
        rideThenRadarOff(controller.get())
        ConnectionLog.writeQueued()
        val main = Thread.currentThread()
        onEachFileAccess(controller.get(), ofTheLog = true) {
            val end = System.nanoTime() + 5_000_000_000L
            while (main.stackTrace.none { it.methodName == "awaitWritten" } && System.nanoTime() < end) Thread.sleep(1)
        }
        controller.destroy()
        val text = File(File(root, LinkEventJournal.JOURNAL_DIR), LinkEventJournal.FILE_NAME).readText()
        assertTrue("got:\n$text", text.endsWith(" ride saved 0 s after the radar went off\n"))
        controller.get().awaitCoroutines()
    }
}
