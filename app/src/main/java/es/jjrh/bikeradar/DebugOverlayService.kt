// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Overlay service for debug paths (Replay, Synthetic scenario) only.
 * The live radar path draws the overlay inline inside BikeRadarService.
 */
class DebugOverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var overlayHost: AndroidOverlayHost? = null
    private var overlayView: RadarOverlayView? = null
    private var collectJob: Job? = null
    private var beeper: AlertBeeper? = null

    /** Plays the cues in place of [beeper] when set, for tests. */
    @androidx.annotation.VisibleForTesting
    internal var cuePlayerOverride: CuePlayer? = null

    private var alerts = AlertDecider()

    private var volumePct = AlertBeeper.DEFAULT_VOLUME_PCT
    private var maxDistanceM = Prefs.DEFAULT_ALERT_MAX_DISTANCE_M
    private var passClearanceM = AlertDecider.DEFAULT_PASS_CLEARANCE_M
    private var closingCeilingMs: Float? = null
    private var visualMaxM = RadarOverlayView.DEFAULT_VISUAL_MAX_M

    override fun onBind(intent: Intent?): IBinder? = null

    /** Runs at each start command (normally a scenario's start, the first
     *  included), so a new scenario is sounded afresh rather than against the
     *  last one's latches (`DebugOverlayServiceScenarioCueTest`). */
    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        alerts = AlertDecider()
        return START_NOT_STICKY
    }

    /** Switching scenarios keeps this service up, so it can outlive the short
     *  service's time; one left running gets the app an ANR (`ShortServiceTimeoutTest`). */
    override fun onTimeout(startId: Int) {
        stopSelf()
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
            )
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "no SYSTEM_ALERT_WINDOW; stopping")
            stopSelf()
            return
        }

        val prefs = Prefs(this)
        volumePct = prefs.alertVolume
        maxDistanceM = prefs.alertMaxDistanceM
        passClearanceM = prefs.urgentPassClearanceM
        closingCeilingMs = prefs.closingSpeedCeilingMs?.toFloat()
        visualMaxM = prefs.visualMaxDistanceM
            .coerceIn(RadarOverlayView.MIN_VISUAL_MAX_M, RadarOverlayView.MAX_VISUAL_MAX_M)

        beeper = try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            AlertBeeper(audioManager = audioManager).also { it.setVolumePct(volumePct) }
        } catch (e: Exception) {
            Log.w(TAG, "AlertBeeper init failed: ${e.message}")
            null
        }

        val host = AndroidOverlayHost(this, OverlayGeometry.stripLayout(prefs.overlayOnLeft, prefs.overlayNarrow))
        overlayHost = host
        followSource(host, RadarStateBus.state.value)
        val view = host.createView().apply {
            setVisualMaxM(visualMaxM)
            setAlertMaxM(maxDistanceM)
            setHeightPercent(prefs.overlayHeightPercent)
            setFadeChoice(prefs.overlayFadeDistant)
            alpha = prefs.overlayOpacity
        }
        if (host.attach(view) != null) {
            stopSelf()
            return
        }
        overlayView = view

        scope.launch {
            prefs.flow.collect { snap ->
                beeper?.setVolumePct(snap.alertVolume)
                maxDistanceM = snap.alertMaxDistanceM
                passClearanceM = snap.urgentPassClearanceM
                closingCeilingMs = snap.closingSpeedCeilingMs?.toFloat()
                visualMaxM = snap.visualMaxDistanceM
                    .coerceIn(RadarOverlayView.MIN_VISUAL_MAX_M, RadarOverlayView.MAX_VISUAL_MAX_M)
                view.setVisualMaxM(visualMaxM)
                view.setAlertMaxM(maxDistanceM)
                view.setHeightPercent(snap.overlayHeightPercent)
                view.setFadeChoice(snap.overlayFadeDistant)
                view.alpha = snap.overlayOpacity
                host.setLayout(OverlayGeometry.stripLayout(snap.overlayOnLeft, snap.overlayNarrow))
            }
        }

        collectJob = scope.launch {
            RadarStateBus.state.collect { state ->
                followSource(host, state)
                view.setState(state)
                handleAlerts(state)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        collectJob?.cancel()
        overlayView?.let { overlayHost?.detach(it) }
        overlayView = null
        beeper?.release()
        beeper = null
        scope.cancel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayHost?.onConfigurationChanged()
    }

    /** A replay already running opens the window at its width, seeded in
     *  onCreate; otherwise the window is up before the first frame, so a
     *  range-only replay narrows it once that frame arrives. A cleared bus
     *  keeps the last source's width. */
    private fun followSource(host: AndroidOverlayHost, state: RadarState) {
        if (state.source != DataSource.NONE) host.setRangeOnly(!state.source.hasLateral)
    }

    /** A scenario's frames only: a radar's are the ride's to sound, and it
     *  can publish between them (`DebugOverlayServiceScenarioCueTest`). */
    private fun handleAlerts(state: RadarState) {
        if (state.scenarioTimeMs == null) return
        val b: CuePlayer = cuePlayerOverride ?: beeper ?: return
        val ev = alerts.decide(
            state.vehicles,
            maxDistanceM,
            System.currentTimeMillis(),
            passClearanceM = passClearanceM,
            closingCeilingMs = closingCeilingMs,
        )
        b.playCue(AlertCue.forEvent(ev))
    }

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.svc_debugoverlay_channel_name), NotificationManager.IMPORTANCE_MIN),
            )
        }
    }

    private fun buildNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.svc_debugoverlay_notif_title))
        .setContentText(getString(R.string.svc_debugoverlay_notif_text))
        .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
        .setOngoing(true).setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .build()

    companion object {
        private const val TAG = "BikeRadar"
        const val CHANNEL_ID = "bike_radar_debug_overlay"
        const val NOTIF_ID = 3
    }
}
