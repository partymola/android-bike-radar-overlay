// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Which radar a ride came from: named by its link at the ride's first frame,
 * carried through the snapshot into the history row and the checkpoint, so a
 * ride recovered at a start still knows the Home Assistant device its
 * `ride_final` event goes to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RideRadarSlugTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun frame(t: Long) = RadarState(source = DataSource.V2, timestamp = t, vehicles = emptyList(), bikeSpeedMs = 5f)

    private fun RideStatsAccumulator.see(t: Long, slug: String?) = observeFrame(frame(t), 3f, false, TurnStateDecider.State.IDLE, radarSlug = slug)

    private fun record(slug: String?) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 2_000L,
        overtakes = 1,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        minLateralClearanceM = null,
        distanceKm = 1f,
        exposureSeconds = 10L,
        alertsPerKm = null,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
        radarSlug = slug,
    )

    @Test fun theRideIsTheRadarItsFirstFrameCameFrom() {
        val stats = RideStatsAccumulator()
        assertNull("no frame, no radar", stats.snapshot().radarSlug)
        stats.see(1L, "tail_unit_8")
        stats.see(2L, "tail_unit_9")
        assertEquals("tail_unit_8", stats.snapshot().radarSlug)
    }

    @Test fun theRowAndTheCheckpointCarryTheRadar() {
        val stats = RideStatsAccumulator()
        stats.see(1L, "tail_unit_8")
        assertEquals("tail_unit_8", RideHistoryRecord.fromSnapshot(stats.snapshot(), endedAtMs = 5_000L).radarSlug)
        val store = RideCheckpointStore({ tmp.root })
        store.write(record("tail_unit_8"))
        assertEquals("tail_unit_8", store.take()?.radarSlug)
    }

    @Test fun theHistoryLineKeepsTheRadarUnderItsOwnKey() {
        val line = record("tail_unit_8").toJsonLine()
        assertEquals("tail_unit_8", JSONObject(line).getString("radar"))
        assertEquals("tail_unit_8", RideHistoryRecord.fromJsonLine(line)?.radarSlug)
    }

    @Test fun aLineWithNoRadarReadsAsNone() {
        val line = record(null).toJsonLine()
        assertEquals(false, JSONObject(line).has("radar"))
        assertNull(RideHistoryRecord.fromJsonLine(line)?.radarSlug)
    }

    @Test fun aStoredRadarThatCouldNotBeASlugReadsAsNoneAndKeepsTheRide() {
        // It names an MQTT topic, so nothing but a slug's characters may reach one.
        for (bad in listOf("a/b", "radar/#", "", "Radar", "a b")) {
            val line = JSONObject(record(null).toJsonLine()).put("radar", bad).toString()
            val read = RideHistoryRecord.fromJsonLine(line)
            assertEquals(bad, 1_000L, read?.startedAtMs)
            assertNull(bad, read?.radarSlug)
        }
    }

    /** Attaches a pipeline for the radar "Tail Unit 8" on [scope], runs [body]
     *  and ends the connection, whose ticker never ends by itself. */
    private fun TestScope.attached(
        stats: RideStatsAccumulator,
        onRadarAttached: (String) -> Unit,
        scope: CoroutineScope = this,
        body: () -> Unit,
    ) {
        val context: Context = ApplicationProvider.getApplicationContext()
        val prefs = Prefs(context)
        val beeper = AlertBeeper(audioManager = context.getSystemService(AudioManager::class.java), onCue = {})
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        RadarStateBus.clear()
        try {
            val pipeline = OverlayPipeline(
                prefs = prefs,
                ha = { RecordingHaClient(baseUrl = "") },
                beeper = beeper,
                overlayHost = object : OverlayHost {
                    override fun createView() = RadarOverlayView(context)
                    override fun canDrawOverlays() = false
                    override fun setRangeOnly(rangeOnly: Boolean) {}
                    override fun attach(view: RadarOverlayView): Throwable? = null
                    override fun detach(view: RadarOverlayView) {}
                    override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
                    override fun onConfigurationChanged() {}
                },
                phoneBattery = object : PhoneBatterySource {
                    override fun readSnapshot(): PhoneBatteryReading? = null
                },
                rideStats = { stats },
                overlayPrefsSnapshot = { prefs.snapshot() },
                ebike = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
                currentRadarMac = { null },
                macToSlug = { emptyMap() },
                clog = {},
                ioDispatcher = Dispatchers.Unconfined,
                onRadarAttached = onRadarAttached,
            )
            val job = pipeline.attach(scope, "Tail Unit 8")
            try {
                runCurrent()
                body()
            } finally {
                job.cancel()
                runCurrent()
            }
        } finally {
            RadarStateBus.clear()
            beeper.release()
            Dispatchers.resetMain()
        }
    }

    @Test fun eachAttachNamesItsRadarAndItsFramesAreTheRides() = runTest {
        val stats = RideStatsAccumulator()
        val attached = mutableListOf<String>()
        attached(stats, onRadarAttached = { attached += it }) {
            assertEquals(listOf("Tail Unit 8"), attached)
            RadarStateBus.publish(frame(System.currentTimeMillis()))
            runCurrent()
            assertEquals("the slug the radar's other entities use", "tail_unit_8", stats.radarSlug)
        }
    }

    @Test fun anAttachCallbackThatThrowsDoesNotEndTheConnection() = runTest {
        val stats = RideStatsAccumulator()
        val escaped = mutableListOf<Throwable>()
        // The service's scope: a failed connection does not cancel the others.
        val service = CoroutineScope(coroutineContext + SupervisorJob() + CoroutineExceptionHandler { _, t -> escaped += t })
        attached(stats, onRadarAttached = { throw IllegalStateException("Home Assistant code") }, scope = service) {
            RadarStateBus.publish(frame(System.currentTimeMillis()))
            runCurrent()
            assertEquals("the connection still takes frames", "tail_unit_8", stats.radarSlug)
            assertEquals(emptyList<Throwable>(), escaped)
        }
    }
}
