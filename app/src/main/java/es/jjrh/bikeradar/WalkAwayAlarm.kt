// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.util.Log
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The looping alarm sound, abstracted behind an interface so the [WalkAwayAlarm]
 * orchestration (focus, alarm-volume save/force/restore, play-failure rollback,
 * the self-capping job) can be unit-tested without a real [Ringtone] - Robolectric
 * ships no Ringtone shadow, so `isPlaying` never flips and `play()` can't be made
 * to fail under test. Production uses [systemAlarmTone]; tests inject a fake.
 */
internal interface AlarmTone {
    val isPlaying: Boolean

    fun play()

    fun stop()

    /** For a [stop] that threw. */
    fun silence()
}

/**
 * The walk-away alarm tone: a looping alarm-stream ringtone plus an explicit
 * vibration pattern, raised when the rider walks off with a device still on:
 * a dashcam the phone still hears ([WalkAwayDecider]), or a radar that went
 * out of range still on ([RadarLeftOnDecider]).
 *
 * Off the radar-decode hot path, but it IS the safety dismount alarm, so it
 * deliberately overrides the rider's quiet-hours posture:
 *  - it plays under `USAGE_ALARM` so it routes through the alarm stream and
 *    follows the alarm-volume policy regardless of DND, rather than the
 *    notification channel (which modern Pixel/Android normalises to
 *    `USAGE_NOTIFICATION` and DND silences even with `bypassDnd = true`);
 *  - it holds `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` with an empty focus-change
 *    listener, so it never ducks or pauses for transient focus loss - the whole
 *    point is to keep alerting until the rider acts;
 *  - it forces `STREAM_ALARM` to max for the duration and restores the saved
 *    level in [stop], so a low bedside-alarm slider can't swallow the
 *    alert; the saved level is also persisted
 *    ([Prefs.walkAwaySavedAlarmVolume]) before the force, so a process death
 *    mid-alarm leaves a record to repair from ([repairLeakedOverride]);
 *  - it vibrates explicitly via the `Vibrator` service, because channel-level
 *    vibration is DND-suppressed when the channel doesn't bypass DND.
 *
 * [start], [stop] and [shutdown] are `@Synchronized` on this instance so the
 * FIRE path, the dismiss / snooze / auto-dismiss handlers, the radar-reconnect
 * stop, the self-capping job, and onDestroy teardown can't interleave the
 * ringtone / focus / saved-volume state. The tone self-caps after
 * [WALKAWAY_RINGTONE_CAP_MS]. The dashcam alarm's rate limit then re-fires it
 * while the camera is still heard; the radar-left-on alarm sounds once per
 * off-episode, and again after each Snooze (`RadarLeftOnAlarmTest`), whose
 * end can come late on a sleeping phone in deep Doze, or on Android 12 and 13
 * without the exact-alarm permission ([WakeTimer]).
 *
 * The orchestration - focus request, alarm-volume save / force-max / restore,
 * the play-failure rollback, and the self-capping job - is unit-tested by
 * injecting a fake [AlarmTone] (see WalkAwayAlarmTest). The real [Ringtone]
 * playback and the actual audibility are exercised on-bike, as with
 * [AlertBeeper].
 */
internal class WalkAwayAlarm(
    private val context: Context,
    private val scope: CoroutineScope,
    private val toneFactory: (AudioAttributes) -> AlarmTone = { attrs -> systemAlarmTone(context, attrs) },
    private val prefs: Prefs = Prefs(context),
    // AlertBeeper interlock: the rider's TRUE pre-lift alarm level while the
    // beeper's media-volume floor holds a lift on STREAM_ALARM, else null.
    // Both paths override the same stream; if this alarm starts while a cue
    // burst has it lifted, reading the CURRENT volume would capture the
    // lifted level as "the rider's original" and [stop] would strand the
    // slider there. [start] consults this first and saves the true baseline;
    // the beeper's side then skips its own restore while [overrideActive]
    // and hands ownership here. Wired to [AlertBeeper.alarmFloorBaseline] by
    // the service; defaults to "no lift" for tests and beeper-less hosts.
    private val beeperAlarmBaseline: () -> Int? = { null },
    private val journal: (String) -> Unit = {},
) {
    /** Looping alarm-stream tone played alongside the walk-away
     *  notification; null when not playing. The notification channel's
     *  audio attributes are normalised to USAGE_NOTIFICATION on modern
     *  Pixel/Android, which DND silences even with mBypassDnd=true.
     *  We play the alarm tone explicitly with USAGE_ALARM so it routes
     *  through the alarm stream and follows the user's alarm-volume
     *  policy regardless of DND state. */
    @Volatile private var tone: AlarmTone? = null

    /** Audio-focus token held while [tone] is playing. Released in [stop]. */
    @Volatile private var audioFocusRequest: AudioFocusRequest? = null

    /** Pre-alert STREAM_ALARM volume, captured before the walk-away tone
     *  forces the alarm stream to max so the rider can't sleep through the
     *  alert just because their alarm slider was low.
     *  Restored in [stop]. Null when no override is in effect. */
    @Volatile private var savedAlarmVolume: Int? = null

    /** True while this alarm's force-max override holds STREAM_ALARM. The
     *  beeper's side of the interlock reads this (via a service-wired lambda)
     *  to keep its media-volume floor off the stream during an episode. */
    internal val overrideActive: Boolean get() = savedAlarmVolume != null

    /** Single-slot job that stops the alarm tone after
     *  [WALKAWAY_RINGTONE_CAP_MS]. Without this cap a forgotten alert
     *  would loop forever. */
    private var ringtoneCapJob: Job? = null

    /** Set by [shutdown]; every later [start] does nothing. */
    private var shutDown = false

    init {
        // No alarm can be active at construction time (the tone dies with its
        // process), so the repair is safe here.
        repairLeakedOverride(context, prefs)
    }

    @Synchronized
    fun start() {
        if (shutDown) return
        vibrate()
        if (tone?.isPlaying == true) return

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            // Empty listener is intentional: a walk-away alarm should
            // not duck or pause for transient focus loss. The whole
            // point is to keep alerting until the rider acts.
            .setOnAudioFocusChangeListener { }
            .build()
        if (am.requestAudioFocus(focusReq) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "walk-away audio focus denied; playing without focus")
        }

        val newTone = try {
            toneFactory(attrs)
        } catch (t: Throwable) {
            Log.w(TAG, "ringtone setup failed: $t")
            try {
                am.abandonAudioFocusRequest(focusReq)
            } catch (_: Throwable) {}
            return
        }
        // Force the alarm stream to max for the duration of the alert.
        // Mirrors the alarm-clock pattern: a rider whose phone alarm
        // volume is set low for sleep shouldn't lose a device left on to
        // their bedside-tone preference. Saved level is restored in
        // stop(). Best-effort; some OEMs reject volume writes from
        // background services and that's fine.
        //
        // Capture the pre-alert level only when no override is already in
        // effect. A stale episode - the tone died without stop(), e.g. an
        // audioserver restart mid-alarm - leaves savedAlarmVolume non-null
        // and the stream still forced; capturing "current" then would save
        // the forced maximum as the rider's level and restore max forever.
        //
        // AlertBeeper interlock: if the beeper's media-volume floor holds a
        // lift right now, the CURRENT stream volume is the lifted level, not
        // the rider's - capturing it would restore the lift as "original" in
        // stop() and strand the slider high (the beeper's own restore skips
        // the stream while this override is active, handing ownership here).
        // [beeperAlarmBaseline] supplies the true pre-lift level instead, and
        // the shared slot covers a lift by the sound demo's own beeper. The
        // capture, the force and [overrideActive] happen under the beepers'
        // lock, so no cue lift or restore lands between them
        // (`WalkAwayAlarmBeeperInterlockTest`); the tone plays outside it.
        val saved = synchronized(AlertBeeper.alarmStreamLock) {
            val alreadyOverridden = savedAlarmVolume != null
            val level = if (alreadyOverridden) {
                null
            } else {
                beeperAlarmBaseline() ?: prefs.alertBeeperSavedAlarmVolume ?: try {
                    am.getStreamVolume(AudioManager.STREAM_ALARM)
                } catch (_: Throwable) {
                    null
                }
            }
            if (level != null) {
                // Persist BEFORE forcing: if the process dies between the two
                // writes, the repair-on-construction path restores a level equal
                // to the current one - harmless - whereas persisting after the
                // force would leave a death window with no record to repair from.
                prefs.walkAwaySavedAlarmVolume = level
            }
            if (level != null || alreadyOverridden) {
                try {
                    am.setStreamVolume(
                        AudioManager.STREAM_ALARM,
                        am.getStreamMaxVolume(AudioManager.STREAM_ALARM),
                        0,
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "alarm-stream max-out failed: $t")
                }
            }
            savedAlarmVolume = level ?: savedAlarmVolume
            level
        }

        try {
            newTone.play()
        } catch (t: Throwable) {
            Log.w(TAG, "ringtone play failed: $t")
            try {
                am.abandonAudioFocusRequest(focusReq)
            } catch (_: Throwable) {}
            // Roll back the alarm-stream override so a play() failure
            // doesn't leave the rider's morning alarm stuck at max. Under the
            // beepers' lock, so no cue finds the override still set after the
            // rider's level is back
            // (`aCueAsAFailedWalkAwayRollsBackIsLiftedOnceItsOverrideEnds`).
            if (saved != null) {
                synchronized(AlertBeeper.alarmStreamLock) {
                    try {
                        am.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0)
                    } catch (_: Throwable) {}
                    prefs.walkAwaySavedAlarmVolume = null
                    savedAlarmVolume = null
                }
            }
            return
        }

        // Only the focus token and the tone wait for play() to succeed, so a
        // partial setup never leaks either. The saved volume, and with it
        // [overrideActive], was committed with the force under the lock, and
        // the rollback above takes it back if play() throws; moved below
        // play(), a cue lifting while the tone starts would pull the alarm
        // off max (`aCueWhileTheWalkAwaysToneStartsLeavesItAtMax`). A stale
        // episode's focus token is abandoned before the new one replaces it,
        // and its saved volume is kept - it still holds the rider's true
        // pre-alert level.
        audioFocusRequest?.let { stale ->
            try {
                am.abandonAudioFocusRequest(stale)
            } catch (_: Throwable) {}
        }
        audioFocusRequest = focusReq
        tone = newTone
        ringtoneCapJob?.cancel()
        ringtoneCapJob = scope.launch {
            delay(WALKAWAY_RINGTONE_CAP_MS)
            stop()
        }
        Log.i(TAG, "walk-away alarm tone started (cap=${WALKAWAY_RINGTONE_CAP_MS / 1000}s)")
    }

    /**
     * Stop the alarm tone and the vibration, and release audio focus. Safe to
     * call unconditionally - all paths null-check. A tone that will not stop is
     * silenced instead and journalled, and the rest still happens
     * (`WalkAwayAlarmTest.stop_whenTheToneWillNotStop_silencesItAndRestoresTheRest`).
     */
    @Synchronized
    fun stop() {
        DndVibration.cancel(context)
        ringtoneCapJob?.cancel()
        ringtoneCapJob = null
        tone?.let {
            try {
                it.stop()
            } catch (e: Throwable) {
                Log.w(TAG, "alarm tone stop failed; silencing it: $e")
                try {
                    it.silence()
                } catch (t: Throwable) {
                    Log.w(TAG, "alarm tone not silenced: $t")
                }
                journal("walk-away alarm tone did not stop: ${e.className()}")
            }
        }
        tone = null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioFocusRequest?.let { req ->
            try {
                am.abandonAudioFocusRequest(req)
            } catch (_: Throwable) {}
        }
        audioFocusRequest = null
        // Under the beepers' lock, so no cue finds the override still set after
        // the rider's level is back (`aCueAsTheWalkAwayStopsIsLiftedOnceItsOverrideEnds`).
        synchronized(AlertBeeper.alarmStreamLock) {
            savedAlarmVolume?.let { saved ->
                try {
                    am.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0)
                } catch (t: Throwable) {
                    Log.w(TAG, "alarm-stream restore failed: $t")
                }
                prefs.walkAwaySavedAlarmVolume = null
            }
            savedAlarmVolume = null
        }
    }

    /**
     * [stop] for good, for the service's onDestroy. The service's tick runs
     * off the main thread and can decide to fire just before onDestroy, then
     * reach [start] after it; a tone started then would have no owner to stop
     * it, and its cap job would land on a cancelled scope. So every [start]
     * after this does nothing (`startAfterShutdown_doesNothing`,
     * `BikeRadarServiceSmokeTest.aWalkAwayAlarmStartedAfterTheServiceStopsDoesNothing`).
     */
    @Synchronized
    fun shutdown() {
        shutDown = true
        stop()
    }

    /**
     * Vibrate the walk-away pattern explicitly via the Vibrator service.
     * Channel-level vibration is suppressed by DND when the channel doesn't
     * bypass DND; the explicit `USAGE_ALARM` Vibrator call in [DndVibration] is
     * not.
     */
    private fun vibrate() = DndVibration.vibrate(context, ServiceNotifications.WALKAWAY_VIBRATE_PATTERN)

    companion object {
        private const val TAG = "BikeRadar"

        /** Hard cap on a single alarm-tone episode; see the class KDoc for
         *  what sounds it again. */
        const val WALKAWAY_RINGTONE_CAP_MS = 60_000L

        /**
         * Restore an alarm-stream override a process death left behind. The
         * persisted slot is written just before "force to max" and cleared by
         * the matching restore, so a value here means a process died mid-alarm
         * and the stream is likely still pinned at max. Callers must hold no
         * live alarm: the service's alarm at construction
         * (`WalkAwayAlarmTest.construction_restoresVolumeLeakedByProcessDeath`),
         * a service start that stops for want of Nearby devices before building
         * one (`BikeRadarServiceSmokeTest.aServiceStartedWithoutNearbyDevicesStopsBeforeTouchingTheRadar`),
         * and the notification receiver only when no service is running
         * (`InternalControlReceiverTest`). Best-effort, like every other
         * volume write in this class. True when a volume was restored.
         */
        fun repairLeakedOverride(context: Context, prefs: Prefs): Boolean {
            val leaked = prefs.walkAwaySavedAlarmVolume ?: return false
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val restored = try {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                am.setStreamVolume(AudioManager.STREAM_ALARM, leaked.coerceIn(0, max), 0)
                Log.i(TAG, "restored alarm volume leaked by a mid-alarm process death")
                true
            } catch (t: Throwable) {
                Log.w(TAG, "leaked alarm-volume restore failed: $t")
                false
            }
            prefs.walkAwaySavedAlarmVolume = null
            return restored
        }

        /**
         * The production [AlarmTone]: the system default alarm sound, looped
         * under the given [attrs]. A bundled sound asset was dropped because its
         * licence was not GPL-compatible; the device alarm keeps the app
         * asset-free. It does share the rider's wake-up tone, but the alarm
         * stream is forced to max while it plays and the cue loops under
         * USAGE_ALARM, so it still cuts through. Falls back through the
         * ringtone / notification default if no default alarm is set. A
         * null/failed lookup throws and is rolled back by [start]'s setup catch.
         */
        private fun systemAlarmTone(context: Context, attrs: AudioAttributes): AlarmTone {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(context, uri).apply {
                audioAttributes = attrs
                isLooping = true
            }
            return object : AlarmTone {
                override val isPlaying: Boolean get() = ringtone.isPlaying
                override fun play() = ringtone.play()
                override fun stop() = ringtone.stop()

                // Ringtone has no public release, so what is left is to let it
                // play on unheard to the end of the sound. No test drives
                // this: they hand the alarm a fake tone.
                override fun silence() {
                    ringtone.volume = 0f
                    ringtone.isLooping = false
                }
            }
        }
    }
}
