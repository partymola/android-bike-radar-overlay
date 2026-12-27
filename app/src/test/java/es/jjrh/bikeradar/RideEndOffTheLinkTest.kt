// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The ride's end against a real link: a [FakeRadar] streaming to the
 *  [RadarLinkController] of a running service. */
@RunWith(RobolectricTestRunner::class)
class RideEndOffTheLinkTest : BikeRadarServiceHarness() {

    private val root: File get() = app.getExternalFilesDir(null)!!
    private val radarScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val radar: BluetoothDevice = (app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.getRemoteDevice(RADAR_A)

    /** A car 30 m behind and closing, 1 m nearer at each frame. */
    private val approach = (30 downTo 10).map { FakeRadar.target(id = 1, behindM = it.toDouble(), closingMs = 8.0) }

    @After
    fun stopTheRadar() = radarScope.cancel()

    private fun connections() = shadowOf(radar).bluetoothGatts.toList()

    /** A setup takes seconds on the service's own clock. */
    private fun until(done: () -> Boolean) = idleMainUntil(20_000L, done)

    /** The [n]th connection the service opens, answered by a radar. */
    private fun answer(n: Int): FakeRadar {
        until { connections().size == n }
        assertEquals(n, connections().size)
        val fake = FakeRadar(radarScope, now = System::currentTimeMillis, v2Frames = approach)
        fake.attach(connections().last())
        return fake
    }

    private fun streaming(service: BikeRadarService) = service.radarLinkCoordinator.snapshot().radarStreaming

    private fun startStreaming(): Pair<ServiceController<BikeRadarService>, FakeRadar> {
        Prefs(app).captureLoggingEnabled = true
        for (dir in listOf(RideHistoryStore.HISTORY_DIR, "captures")) File(root, dir).deleteRecursively()
        val (controller, service, _) = twoRadarService(listOf(RADAR_A))
        val fake = answer(1)
        until { streaming(service) }
        assertTrue(streaming(service))
        closePass(service)
        return controller to fake
    }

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

    private fun slot(): RideHistoryRecord? = File(File(root, RideHistoryStore.HISTORY_DIR), RideCheckpointStore.FILE_NAME)
        .let { if (it.exists()) RideHistoryRecord.fromJsonLine(it.readText()) else null }

    /** Whether an alert decision of the connection in progress led to a cue.
     *  Only the open log is read: a closed one is compressed and removed at a
     *  moment of its own. */
    private fun cueDecided(): Boolean {
        BikeRadarService.flushCaptureLogForUi?.invoke()
        val open = BikeRadarService.activeCaptureLogName ?: return false
        return File(File(root, "captures"), open).readLines().any { "# alert ts=" in it }
    }

    /** Runs [look] on each file the [writer] opens for a write. */
    private fun onEachWrite(service: BikeRadarService, writer: String, look: () -> Unit) {
        val base = object : ContextWrapper(service.baseContext) {
            override fun getExternalFilesDir(type: String?): File? {
                val stack = Throwable().stackTrace
                if (stack.any { it.className.startsWith("es.jjrh.bikeradar.$writer") } && stack.none { it.methodName == "readAll" }) look()
                return super.getExternalFilesDir(type)
            }
        }
        ReflectionHelpers.setField(ContextWrapper::class.java, service, "mBase", base)
    }

    /** The radar back after the rider's time, with every write [writer] makes
     *  hanging from the drop on. */
    private fun assertAReconnectIsNotHeldBy(writer: String) {
        val (controller, first) = startStreaming()
        val service = controller.get()
        first.drop(8)
        until { slot()?.partial == false && BikeRadarService.activeCaptureLogName == null }
        assertEquals("the ride waits to be saved", false, slot()?.partial)
        assertEquals("the first connection's log is closed", null, BikeRadarService.activeCaptureLogName)

        val release = CountDownLatch(1)
        val begun = CountDownLatch(1)
        onEachWrite(service, writer) {
            begun.countDown()
            release.await(90, TimeUnit.SECONDS)
        }
        try {
            ShadowSystemClock.advanceBy(Duration.ofMillis(180_000L))
            readDevice(service, "RearVue8", RADAR_A, 2)
            answer(2)
            until { cueDecided() }
            assertTrue("no frame of the reconnect reached the alerts", cueDecided())
            val at = RadarStateBus.state.value.timestamp
            until { RadarStateBus.state.value.timestamp > at }
            assertTrue("the frames after it were held", RadarStateBus.state.value.timestamp > at)
            until { begun.count == 0L }
            assertEquals("the write must have begun, and still hang", 0L, begun.count)
        } finally {
            release.countDown()
        }
        controller.destroyAndWait()
    }

    @Test
    fun aHungSaveHoldsNoFrameOfAReconnect() = assertAReconnectIsNotHeldBy("RideHistoryStore")

    @Test
    fun aHungCheckpointHoldsNoFrameOfAReconnect() = assertAReconnectIsNotHeldBy("RideCheckpointStore")

    @Test
    fun aHungConnectionLogHoldsNoFrameOfAReconnect() = assertAReconnectIsNotHeldBy("LinkEventJournal")

    /** By the capture log, which "Record connection setup" keeps open. */
    private fun alerted(cue: Int): Boolean {
        BikeRadarService.flushCaptureLogForUi?.invoke()
        val open = BikeRadarService.activeCaptureLogName ?: return false
        return File(File(root, "captures"), open).readLines().any { "# radar_drop_cue " in it && it.endsWith(" cue_count=$cue") }
    }

    @Test
    fun aHungCheckpointHoldsNeitherTheDeadRadarAlertNorItsRepeat() = assertNeitherTheAlertNorItsRepeatIsHeldBy("RideCheckpointStore")

    /** The tick writes its own line to that log at the alert. */
    @Test
    fun aHungConnectionLogHoldsNeitherTheDeadRadarAlertNorItsRepeat() = assertNeitherTheAlertNorItsRepeatIsHeldBy("LinkEventJournal")

    private fun assertNeitherTheAlertNorItsRepeatIsHeldBy(writer: String) {
        Prefs(app).setupTranscriptEnabled = true
        val (controller, radar) = startStreaming()
        val service = controller.get()
        ShadowSystemClock.advanceBy(Duration.ofMillis(1_000L))
        service.lastRidingActivityMs = SystemClock.elapsedRealtime()
        val release = CountDownLatch(1)
        val begun = CountDownLatch(1)
        onEachWrite(service, writer) {
            // A line written by the link's thread would hang that thread first.
            if (Throwable().stackTrace.none { "RadarLinkController" in it.className }) {
                begun.countDown()
                release.await(90, TimeUnit.SECONDS)
            }
        }
        try {
            radar.drop(8)
            until { !streaming(service) }
            ShadowSystemClock.advanceBy(Duration.ofMillis(60_000L))
            until { alerted(1) }
            assertTrue("the alert", alerted(1))
            until { begun.count == 0L }
            assertEquals("the write must have begun, and still hang", 0L, begun.count)
            ShadowSystemClock.advanceBy(Duration.ofMillis(180_000L))
            until { alerted(2) }
            assertTrue("its repeat", alerted(2))
        } finally {
            release.countDown()
        }
        controller.destroyAndWait()
    }

    /** [part] of the ride's end has run, on the thread it is called from. */
    private fun ran(part: String) {
        ranOnMain += part to (Looper.myLooper() == Looper.getMainLooper())
    }

    @Implements(AlarmManager::class)
    class WatchedAlarms : ShadowAlarmManager() {
        @Implementation
        public override fun setExact(type: Int, at: Long, tag: String?, listener: AlarmManager.OnAlarmListener?, handler: Handler?) {
            if (tag == "BikeRadar:ride-save") ranOnMain += "alarm" to (Looper.myLooper() == Looper.getMainLooper())
            super.setExact(type, at, tag, listener, handler)
        }
    }

    @Implements(NotificationManager::class)
    class WatchedNotifications : ShadowNotificationManager() {
        @Implementation
        public override fun notify(tag: String?, id: Int, notification: Notification) {
            if (notification.channelId == ServiceNotifications.RIDE_SUMMARY_CHANNEL_ID) ranOnMain += "summary" to (Looper.myLooper() == Looper.getMainLooper())
            super.notify(tag, id, notification)
        }
    }

    /** From the drop, which comes on the main thread, to the summary. */
    @Test
    @Config(shadows = [WatchedAlarms::class, WatchedNotifications::class])
    fun aPairingRemovedWritesNothingOnTheMainThread() {
        ranOnMain.clear()
        val (controller, _) = startStreaming()
        val service = controller.get()
        for (writer in listOf("RideCheckpointStore", "RideHistoryStore", "LinkEventJournal")) onEachWrite(service, writer) { ran(writer) }
        unpair(RADAR_A)
        until { "alarm" in ranOnMain.map { it.first } }
        assertEquals("the ride as the radar went off", false, slot()?.partial)
        ShadowSystemClock.advanceBy(Duration.ofMillis(180_000L))
        until { slot() == null }
        assertEquals(
            setOf("RideCheckpointStore" to false, "RideHistoryStore" to false, "LinkEventJournal" to false, "alarm" to false, "summary" to false),
            ranOnMain.toSet(),
        )
        controller.destroyAndWait()
    }

    /** The service takes the radar's link down as it stops, which is not the
     *  radar going off. Another pass holds the stop's own until the main
     *  thread waits for it, and past the link's end if that has begun. */
    @Test
    fun aServiceStoppedWithTheRadarStreamingNeverFilesTheRideAsComplete() {
        val (controller, _) = startStreaming()
        val service = controller.get()
        val main = Looper.getMainLooper().thread
        fun stopping() = main.stackTrace.any { it.className.endsWith("RideEndReporter") && it.methodName == "onStop" }
        val writing = CountDownLatch(1)
        onEachWrite(service, "RideCheckpointStore") {
            writing.countDown()
            while (!stopping() || (!service.scope.isActive && streaming(service))) Thread.sleep(1)
        }
        // The connect's own pass may have written the first one already.
        closePass(service)
        val pass = thread { service.maybePostRideSummary(SystemClock.elapsedRealtime()) }
        assertTrue(writing.await(20, TimeUnit.SECONDS))
        controller.destroyAndWait()
        pass.join()
        assertEquals(true, slot()?.partial)
        assertEquals(emptyList<RideHistoryRecord>(), RideHistoryStore({ root }).readAll())
    }

    private companion object {
        /** Each part of the ride's end that ran, and whether on the main thread. */
        val ranOnMain = CopyOnWriteArrayList<Pair<String, Boolean>>()
    }
}
