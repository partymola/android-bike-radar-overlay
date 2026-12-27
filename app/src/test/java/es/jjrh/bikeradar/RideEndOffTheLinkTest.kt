// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ContextWrapper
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
        return controller to fake
    }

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
    fun aPairingRemovedWritesNothingOnTheMainThread() {
        val (controller, _) = startStreaming()
        val service = controller.get()
        val onMain = CopyOnWriteArrayList<Boolean>()
        onEachWrite(service, "RideCheckpointStore") { onMain += Looper.myLooper() == Looper.getMainLooper() }
        unpair(RADAR_A)
        until { slot()?.partial == false }
        assertEquals("the ride as the radar went off", false, slot()?.partial)
        assertEquals(setOf(false), onMain.toSet())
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
        val pass = thread { service.maybePostRideSummary(SystemClock.elapsedRealtime()) }
        writing.await()
        controller.destroyAndWait()
        pass.join()
        assertEquals(true, slot()?.partial)
        assertEquals(emptyList<RideHistoryRecord>(), RideHistoryStore({ root }).readAll())
    }
}
