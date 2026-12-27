// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.AlarmManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs one block at a set time, on a sleeping phone too: a coroutine `delay`,
 * whose clock stops while the phone sleeps, beside an alarm that wakes it. The
 * first to come runs the block and cancels the other
 * (`WakeTimerTest.theAlarmRunsItOnceAndStopsTheDelay`,
 * `theDelayRunsItOnceAndTakesTheAlarmAway`). Deep Doze holds the alarm back,
 * and with an alarm Android refused a sleeping phone runs it late.
 *
 * Set and cancelled from any thread. The block runs on the main thread, so
 * once [cancel] has returned there, it does not run
 * (`cancelledAsTheDelayEndsItDoesNotRun`). When the alarm runs it, Android
 * holds the phone awake only until the block returns: work it starts elsewhere
 * is queued, with nothing to keep the phone awake for it.
 */
internal class WakeTimer(
    private val alarms: AlarmManager,
    private val scope: CoroutineScope,
    /** Names the alarm in `dumpsys alarm`. */
    private val tag: String,
) {
    private var timer: Job? = null
    private var alarm: AlarmManager.OnAlarmListener? = null

    /** Whether an alarm set now is exact. One with a listener needs no
     *  permission from Android 14. Before it, it needs SCHEDULE_EXACT_ALARM,
     *  and as the rider takes that away Android stops the app and cancels its
     *  exact alarms, so a pause, which is stored, is set again when the app
     *  next starts, and a ride waiting to be saved is recovered then
     *  ([RideCheckpointCoordinator.recoverOnStart]), while a "Remind in 2 min"
     *  or a forgot-to-lock wait, held in memory, is lost. */
    val exact: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE || alarms.canScheduleExactAlarms()

    /** Runs [block] at a time of day, in place of any block set before. */
    fun setAt(epochMs: Long, block: () -> Unit) = set(AlarmManager.RTC_WAKEUP, epochMs, epochMs - System.currentTimeMillis(), block)

    /** Runs [block] after a length of time, sleep included, in place of any
     *  block set before. */
    fun setAfter(delayMs: Long, block: () -> Unit) = set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, delayMs, block)

    @Synchronized
    fun cancel() {
        timer?.cancel()
        timer = null
        alarm?.let { alarms.cancel(it) }
        alarm = null
    }

    @Synchronized
    private fun set(type: Int, atMs: Long, remainingMs: Long, block: () -> Unit) {
        cancel()
        val listener = object : AlarmManager.OnAlarmListener {
            override fun onAlarm() = fire(this, block)
        }
        alarm = listener
        // Where not [exact], the shortest window Android does not stretch; a
        // window's alarm wakes a sleeping phone only as the window ends. Never
        // 0, which is an exact alarm and throws without the permission
        // (`beforeAndroid14AnEndAlmostHereStillGetsAWindow`).
        try {
            if (exact) {
                alarms.setExact(type, atMs, tag, listener, null)
            } else {
                alarms.setWindow(type, atMs, (remainingMs * 3 / 4).coerceIn(1L, MAX_WINDOW_MS), tag, listener, null)
            }
        } catch (t: RuntimeException) {
            // The radar's disconnect sets a timer partway through, so a
            // refusal must not throw out of here
            // (`withTheAlarmRefusedOnlyTheDelayRunsIt`).
            Log.w(TAG, "alarm $tag refused; its delay runs without it", t)
        }
        timer = scope.launch {
            delay(remainingMs)
            withContext(Dispatchers.Main) { fire(listener, block) }
        }
    }

    /** The guard refuses an alarm or a delay already on its way when the other
     *  ran, or when the timer was set again or cancelled. */
    private fun fire(from: AlarmManager.OnAlarmListener, block: () -> Unit) {
        synchronized(this) {
            if (alarm !== from) return
            cancel()
        }
        block()
    }

    private companion object {
        const val TAG = "BikeRadar.WakeTimer"
        const val MAX_WINDOW_MS = 600_000L
    }
}
