// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import es.jjrh.bikeradar.data.DashcamOwnership
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays a scripted sequence of synthetic RadarStates for validating
 * DebugOverlayService's alert rules against known inputs. Publishes at 10 Hz
 * on RadarStateBus so the overlay draws and AlertBeeper fires as if
 * the bike was on the road.
 *
 * Timeline (10 Hz sampling, total 60 s):
 *  - Car 1 [t=2..15.5]  single overtake from d=80 at v=6. Urg 1->2->3 escalation.
 *  - Car 2 [t=10..25]   first queued pair, d=75 at v=5.
 *  - Car 3 [t=10..28]   second queued, d=90 at v=5. Closest-threat tracking.
 *  - Car 4 [t=22..39]   fast approach (v=10), brake/match (v=0, d=5), then overtake.
 *  - Car 5 TRUCK [t=36..42]  v=14 m/s (50.4 km/h), triggers red danger border.
 *  - Dense traffic [t=42..54] 3 cars with lateral positions.
 *  - Phantom blip [t=56.0..56.05] single frame; AlertDecider sustain=2 must suppress it.
 *  - Silence [t=56.1..60] all-clear window.
 *
 * Dashcam status sequence (with dashcamWarnWhenOff on, which the run sets
 * when no camera is picked):
 *  - t=0..10       Searching  (cold-start grace; no battery advert yet)
 *  - t=10..20      Missing    (amber, never-seen this session)
 *  - t=20          simulated dashcam advert pushed to BatteryStateBus
 *  - t=20..50      Ok         (within 30s freshness window)
 *  - t=50..60      Dropped    (red, seen-then-lost)
 *
 * Foreground type: shortService (well under the 3-minute limit).
 */
class SyntheticScenarioService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        ensureChannel()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
        scope.launch { run() }
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
        scope.cancel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTimeout(startId: Int) {
        stopSelf()
    }

    private suspend fun run() {
        val prefs = es.jjrh.bikeradar.data.Prefs(this)
        // Publish the synthetic advert under the slug of the user-selected
        // dashcam so the MAC-based matching in the overlay composer fires.
        // Falls back to a well-known slug + temporarily pointing the pref at
        // a synthetic MAC if the user hasn't selected one.
        val savedMac = prefs.dashcamMac
        val savedName = prefs.dashcamDisplayName
        val savedWarn = prefs.dashcamWarnWhenOff
        val savedOwnership = prefs.dashcamOwnership
        // Borrow all of it or none of it, and only when there is no pick to
        // write over. A rider who picked a camera and then switched it off has
        // a null activeDashcamMac, so borrowing on THAT would force their
        // switch back on and leave the app linking to and probing the camera
        // they turned off, for the length of the run. The demo shows no camera
        // in that state instead, which is what their real ride looks like.
        val borrowing = savedMac == null
        val dashcamSlug = savedMac?.let { BikeRadarService.macToSlug[it] } ?: "vue_synth"
        if (borrowing) {
            BikeRadarService.macToSlug[SYNTHETIC_MAC] = dashcamSlug
            prefs.dashcamMac = SYNTHETIC_MAC
            prefs.dashcamDisplayName = "Vue Synthetic"
            prefs.dashcamWarnWhenOff = true
            // The switch too, or nothing resolves the synthetic camera:
            // every reader goes through Prefs.activeDashcamMac.
            prefs.dashcamOwnership = DashcamOwnership.YES
        }

        val start = SystemClock.elapsedRealtime()
        var dashcamPushed = false
        try {
            while (true) {
                val elapsed = SystemClock.elapsedRealtime() - start
                if (elapsed >= TOTAL_MS) break
                val vehicles = scriptAt(elapsed)
                val bikeMs = bikeSpeedAt(elapsed)
                RadarStateBus.publish(
                    RadarState(
                        vehicles = vehicles,
                        timestamp = System.currentTimeMillis(),
                        source = DataSource.V2,
                        scenarioTimeMs = elapsed,
                        bikeSpeedMs = bikeMs,
                    ),
                )
                if (!dashcamPushed && elapsed >= DASHCAM_PUSH_MS) {
                    BatteryStateBus.update(
                        BatteryEntry(
                            slug = dashcamSlug,
                            name = prefs.dashcamDisplayName ?: "Vue Synthetic",
                            pct = 80,
                        ),
                    )
                    dashcamPushed = true
                }
                delay(100)
            }
            delay(1000)
            // Only here: switching to Replay stops this run after starting the
            // overlay the replay plays in (`SyntheticScenarioServiceStopTest`).
            stopService(android.content.Intent(this, DebugOverlayService::class.java))
        } finally {
            if (borrowing) {
                prefs.dashcamMac = savedMac
                prefs.dashcamDisplayName = savedName
                prefs.dashcamWarnWhenOff = savedWarn
                prefs.dashcamOwnership = savedOwnership
                BikeRadarService.macToSlug.remove(SYNTHETIC_MAC)
            }
            RadarStateBus.clear()
            stopSelf()
        }
    }

    /**
     * One scripted vehicle, built as a MEASURED frame.
     *
     * Both lateral metres fields default to 0f, which every consumer reads as
     * "nothing measured": [ClosePassDetector] skips such a frame before it can
     * arm anything, and [AlertDecider]'s lateral gates fail open on it.
     * Constructing a scripted vehicle directly therefore yields a scenario that
     * demonstrates no close pass at all while looking exactly like one that
     * does. It is the same class of failure the speed-sign note below
     * describes, reached by a different field. Every vehicle in [scriptAt] goes
     * through here, and `SyntheticScenarioServiceClosePassTest` pins that the
     * scenario still produces a close pass.
     */
    private fun car(
        id: Int,
        distanceM: Int,
        speedMs: Float,
        size: VehicleSize = VehicleSize.CAR,
        lateralPos: Float = 0f,
        speedXMs: Int? = null,
        isAlongsideStationary: Boolean = false,
    ) = Vehicle(
        id = id,
        distanceM = distanceM,
        speedMs = speedMs,
        size = size,
        lateralPos = lateralPos,
        speedXMs = speedXMs,
        isAlongsideStationary = isAlongsideStationary,
        rangeXm = lateralPos * RadarV2Decoder.LATERAL_FULL_M,
        rangeXmRaw = lateralPos * RadarV2Decoder.LATERAL_FULL_M,
    )

    /**
     * The scripted traffic at [tMs]. Pure, and `internal` so
     * `SyntheticScenarioServiceScriptTest` can walk the timeline.
     *
     * **[Vehicle.speedMs] is negative for a vehicle that is approaching** -
     * the convention is stated on the field itself, and every gate in
     * [AlertDecider] reads it that way. Declaring a positive speed on a
     * vehicle whose `distanceM` is counting down describes a car that is
     * both closing and receding, and the closing gates all read the
     * receding half: no urgent cue, no close-pass arm, no danger band. The
     * scenario then demonstrates something other than what it says it does,
     * and nothing goes red. `AlertDeciderTest`'s `car()` helper encodes the
     * same convention.
     */
    internal fun scriptAt(tMs: Long): List<Vehicle> {
        val t = tMs / 1000.0
        val out = mutableListOf<Vehicle>()

        if (t in 2.0..15.5) {
            val d = 80.0 - 6.0 * (t - 2.0)
            if (d >= 0) out.add(car(id = 1, distanceM = d.toInt().coerceAtLeast(0), speedMs = -6f, lateralPos = 0f))
        }
        if (t in 10.0..25.0) {
            val d = 75.0 - 5.0 * (t - 10.0)
            if (d >= 0) out.add(car(id = 2, distanceM = d.toInt().coerceAtLeast(0), speedMs = -5f, lateralPos = -0.3f))
        }
        if (t in 10.0..28.0) {
            val d = 90.0 - 5.0 * (t - 10.0)
            if (d >= 0) out.add(car(id = 3, distanceM = d.toInt().coerceAtLeast(0), speedMs = -5f, lateralPos = 0.3f))
        }
        if (t in 22.0..30.5) {
            val d = 90.0 - 10.0 * (t - 22.0)
            out.add(car(id = 4, distanceM = d.toInt().coerceAtLeast(5), speedMs = -10f, lateralPos = 0f))
        } else if (t > 30.5 && t <= 37.5) {
            out.add(car(id = 4, distanceM = 5, speedMs = 0f, lateralPos = 0f))
        } else if (t > 37.5 && t <= 39.0) {
            val d = 5.0 - 4.0 * (t - 37.5)
            out.add(car(id = 4, distanceM = d.toInt().coerceAtLeast(0), speedMs = -4f, lateralPos = 0.4f))
        }
        if (t in 36.0..42.1) {
            val d = 85.0 - 14.0 * (t - 36.0)
            if (d >= 0) out.add(car(id = 5, distanceM = d.toInt().coerceAtLeast(0), speedMs = -14f, size = VehicleSize.TRUCK, lateralPos = 0.4f))
        }
        if (t in 42.0..54.0) {
            val d = 70.0 - 6.0 * (t - 42.0)
            if (d >= 0) out.add(car(id = 6, distanceM = d.toInt().coerceAtLeast(0), speedMs = -6f, size = VehicleSize.CAR, lateralPos = -0.7f))
        }
        if (t in 42.0..53.1) {
            val d = 55.0 - 5.0 * (t - 42.0)
            if (d >= 0) out.add(car(id = 7, distanceM = d.toInt().coerceAtLeast(0), speedMs = -5f, lateralPos = 0f))
        }
        if (t in 42.0..53.5) {
            val d = 80.0 - 7.0 * (t - 42.0)
            if (d >= 0) out.add(car(id = 8, distanceM = d.toInt().coerceAtLeast(0), speedMs = -7f, lateralPos = 0.6f))
        }
        if (t in 56.0..56.05) {
            out.add(car(id = 9, distanceM = 15, speedMs = -10f, lateralPos = 0f))
        }

        // Extra "rush hour" overlap density between t=10 and t=30 to
        // exercise the box-shrink and the renderer-side stationary
        // suppression. id=10 is a parked-in-next-lane case that docks at
        // t=15, three seconds after it appears - the dwell below.
        if (t in 12.0..28.0) {
            out.add(
                car(
                    id = 10,
                    distanceM = 4,
                    speedMs = 0f,
                    size = VehicleSize.CAR,
                    lateralPos = -0.65f,
                    speedXMs = 0,
                    // The decoder would dock this one after its dwell
                    // (the rider-slow, near-zero-relative-speed, close,
                    // off-to-one-side, held-3 s rule it applies to set
                    // Vehicle.isAlongsideStationary). The scenario builds
                    // Vehicles directly and so bypasses that, and an undocked
                    // parked car sits at 4 m for its whole sixteen-second
                    // life. Under the closest-only audio model it then
                    // correctly mutes every car behind it that is further
                    // away, which reads on the bench as the app having gone
                    // deaf. Dock it on the same dwell the decoder uses.
                    isAlongsideStationary = t >= 15.0,
                ),
            )
        }
        if (t in 8.0..22.0) {
            val d = 60.0 - 4.0 * (t - 8.0)
            if (d >= 0) {
                out.add(
                    car(
                        id = 11,
                        distanceM = d.toInt().coerceAtLeast(0),
                        speedMs = -4f,
                        lateralPos = 0.55f,
                        speedXMs = 0,
                    ),
                )
            }
        }
        if (t in 14.0..22.0) {
            val d = 50.0 - 6.0 * (t - 14.0)
            if (d >= 0) {
                out.add(
                    car(
                        id = 12,
                        distanceM = d.toInt().coerceAtLeast(0),
                        speedMs = -8f,
                        size = VehicleSize.CAR,
                        lateralPos = -0.4f,
                        speedXMs = 0,
                    ),
                )
            }
        }
        if (t in 18.0..28.0) {
            val d = 70.0 - 9.0 * (t - 18.0)
            if (d >= 0) {
                out.add(
                    car(
                        id = 13,
                        distanceM = d.toInt().coerceAtLeast(0),
                        speedMs = -12f,
                        size = VehicleSize.TRUCK,
                        lateralPos = 0.65f,
                        speedXMs = 0,
                    ),
                )
            }
        }
        // Second peak around t=46..54 — close-pass-grade encounter.
        if (t in 46.0..50.0) {
            val d = 30.0 - 7.0 * (t - 46.0)
            if (d >= 0) {
                out.add(
                    car(
                        id = 14,
                        distanceM = d.toInt().coerceAtLeast(0),
                        speedMs = -13f,
                        size = VehicleSize.CAR,
                        lateralPos = 0.15f,
                        speedXMs = 0,
                    ),
                )
            }
        }
        return out.map { it.copy(heardAtMs = tMs) }
    }

    /** Bike speed schedule for the demo (m/s): rider is crawling through
     *  the rush-hour window (t 10..30 s) so the renderer-side parked-car
     *  gate can fire on id=10, then accelerates back up to a normal
     *  cruise speed for the rest of the run. Null in the warm-up
     *  window mirrors a real device-status delay before the first
     *  speed frame arrives. The crawl segment uses 2 m/s (~7 km/h):
     *  comfortably <= ALONGSIDE_RIDER_SLOW_MS = 2.75 with margin. */
    internal fun bikeSpeedAt(tMs: Long): Float? {
        val t = tMs / 1000.0
        return when {
            t < 5.0 -> null
            t < 10.0 -> 5f // 18 km/h
            t < 30.0 -> 2f // 7 km/h - within alongside-slow gate
            t < 40.0 -> 3f // 11 km/h
            else -> 6f // 22 km/h
        }
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_menu_recent_history)
        .setContentTitle(getString(R.string.svc_synthetic_notif_title))
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .build()

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.svc_synthetic_channel_name), NotificationManager.IMPORTANCE_MIN),
        )
    }

    companion object {
        const val CHANNEL_ID = "bike_radar_synthetic_min"
        const val NOTIF_ID = 4243
        private const val TOTAL_MS = 60_000L
        private const val DASHCAM_PUSH_MS = 20_000L
        private const val SYNTHETIC_MAC = "AA:BB:CC:DD:EE:FF"

        @Volatile var isRunning = false
    }
}
