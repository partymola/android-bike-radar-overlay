// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.os.PowerManager

/**
 * A bounded, non-reference-counted PARTIAL_WAKE_LOCK. The service has five kinds:
 * the default-tag ride lock, held only during a LIVE-RIDE off-episode (the
 * window after the rear radar drops while the rider is still moving); the
 * [RADAR_LEFT_ON_TAG] lock, held through the radar-left-on check after a
 * qualifying drop, when the rider has walked away
 * (`BikeRadarServiceWakeLockTest.aRadarLeftOnDropHoldsItsOwnWakeLock`); the
 * [RADAR_CONNECT_TAG] lock, held while the radar connects and rationed by
 * [RadarConnectHold]
 * (`RadarConnectServiceTest.aRadarConnectingHoldsItsOwnWakeLockUntilTheServiceStops`);
 * a [RIDE_SAVE_TAG] lock, held for the moment an alarm takes to save the ride,
 * and as the radar goes off for the moment it takes to set that alarm, a new
 * one each time
 * (`RideSaveServiceTest.anAlarmSavesTheRideAtTheRidersTimeOnAPhoneAsleep`,
 * `thePhoneIsKeptAwakeAsTheRadarGoesOffUntilTheAlarmIsSet`,
 * `eachDropKeepsThePhoneAwakeForItsOwnTenSeconds`);
 * and the [WALK_AWAY_TAG] lock, taken with the dashcam walk-away alarm on and a dashcam
 * chosen, at a drop that alarm can still sound for, and held until it sounds,
 * the episode goes BLANK, the radar is back, the rider dismisses or snoozes
 * it, the radar-left-on alarm sounds or Bluetooth goes off, at most the
 * rider's threshold plus 15 s (`DashcamAlarmServiceTest`). As a snooze runs
 * out, the alarm it was for takes its lock again under the same rules
 * (`RadarLinkCoordinator.clearWalkAwayDismissalForReArm`). The rest of this
 * KDoc is about the ride lock; the service sizes and releases each.
 *
 * Why it exists: a radar-only rider (no bonded dashcam, no eBike) has zero BLE
 * wakeups once the radar drops, so in deep Doze the coroutine `delay()` timers
 * that drive the dead-radar cue and the walk-away alarm can both sleep past
 * their deadlines until the next maintenance window: the dead-radar warning
 * then lands minutes late. A foreground service holds no wakelock of its own.
 * It covers that warning and its first repeat, and the alarm; the ride's save
 * does not rest on it, whose cap can end before the rider's ride end time: a
 * [WakeTimer] brings it.
 *
 * BOUNDED, never an unbounded hold. The lock is acquired with a hard timeout
 * cap so PowerManager auto-releases it even if every explicit release path is
 * missed; the caller sizes the cap to cover the first cue plus its first repeat
 * (see `RadarLinkCoordinator.RIDE_WAKELOCK_CAP_MS`). The radar's return, the
 * walk-away going BLANK and the service's stop release it sooner. The ride's
 * summary deliberately does not, since it can post before the repeat
 * (`RideSaveServiceTest.theDeadRadarAlertsRepeatFindsTheRidesWakeLockHeldAfterTheSummary`):
 * with the walk-away alarm not armed, or armed for a dashcam that is still
 * heard, the phone is held for the whole cap after a ride's end too. This is
 * the escalation the manifest's old no-wakelock
 * note anticipated ("if this becomes user-visible"), scoped tightly to the
 * live-ride off-episode rather than held for the whole service lifetime.
 *
 * Not reference-counted: [acquire] and [release] are idempotent, so the several
 * release call sites can each fire without tracking who acquired. The ride
 * lock's, which can come after a later drop took it, name their drop
 * ([releaseFor]); only the service's stop does not. They are
 * `@Synchronized` because acquire runs on the BLE callback thread while the
 * releases fire from there AND the tick coroutine / onDestroy - the guarded
 * check-and-act must be atomic, since a non-reference-counted `release()` on an
 * already-released lock throws.
 */
internal class RideWakeLock(context: Context, tag: String = WAKE_LOCK_TAG) {

    private val wakeLock: PowerManager.WakeLock =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
            .apply { setReferenceCounted(false) }

    /** The cap the lock was last taken with, for a test to read: the platform
     *  lock does not report it. */
    @get:androidx.annotation.VisibleForTesting
    internal var lastCapMs: Long? = null
        private set

    // When the radar drop this was last taken for came, if one was named.
    private var heldForDropMs: Long? = null

    /** Acquire with a hard timeout cap (ms). Already held, it starts the cap
     *  again for a drop at another [dropMs] and does nothing for the same one,
     *  so no drop holds the phone for longer than its cap
     *  (`RideWakeLockTest.aLaterDropGetsAWholeCapOfItsOwnAndTheSameDropDoesNot`). */
    @Synchronized
    fun acquire(capMs: Long, dropMs: Long? = null) {
        if (wakeLock.isHeld && dropMs == heldForDropMs) return
        heldForDropMs = dropMs
        wakeLock.acquire(capMs)
        lastCapMs = capMs
    }

    /** Release now. No-op if not held (idempotent across the release sites). */
    @Synchronized
    fun release() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    /** Release what the drop at [dropMs] holds, for a caller that may be late:
     *  a later drop's hold stays
     *  (`RideWakeLockTest.aHoldHandedToALaterDropIsNotTheEarlierOnesToRelease`). */
    @Synchronized
    fun releaseFor(dropMs: Long?) {
        if (heldForDropMs == dropMs) release()
    }

    @Synchronized
    fun isHeld(): Boolean = wakeLock.isHeld

    companion object {
        private const val WAKE_LOCK_TAG = "es.jjrh.bikeradar:ride-off-episode"

        /** The radar-left-on check's own lock: a second instance, because
         *  this one is not reference-counted and the ride's is released at
         *  BLANK (20 s in for a camera not heard, at once for one reported
         *  switched off), which a drop while riding never reaches. */
        const val RADAR_LEFT_ON_TAG = "es.jjrh.bikeradar:radar-left-on"

        /** The dashcam walk-away alarm's armed window: its own instance, as it
         *  is taken whether or not the rider was moving and released at FIRE,
         *  which the ride's lock is not. */
        const val WALK_AWAY_TAG = "es.jjrh.bikeradar:walk-away"

        /** The radar's connection in progress ([RadarConnectHold]). */
        const val RADAR_CONNECT_TAG = "es.jjrh.bikeradar:radar-connect"

        /** An alarm's save of the ride, or the setting of that alarm. */
        const val RIDE_SAVE_TAG = "es.jjrh.bikeradar:ride-save"
    }
}
