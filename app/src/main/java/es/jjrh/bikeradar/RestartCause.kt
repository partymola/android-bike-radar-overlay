// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.ApplicationExitInfo

/**
 * Why the process that was running a ride ended, as one of the causes the
 * "restarted mid-ride" item can name, or null when Android gave none of them.
 * The codes are stored in the attention item, so they are this app's own and
 * never change (`RestartCauseTest`); they are not Android's reason numbers.
 */
internal object RestartCause {
    const val LOW_MEMORY = 1
    const val CRASHED = 2
    const val NOT_RESPONDING = 3

    /**
     * [reason] and [timestampMs] are the exit Android recorded for the ride's
     * process id, null when it recorded none. An exit before [rideLastSeenMs],
     * the ride's last checkpoint, belongs to an earlier process that had the
     * same id (`anExitBeforeTheRideWasLastSeenIsAnotherProcess`).
     */
    fun of(reason: Int?, timestampMs: Long?, rideLastSeenMs: Long): Int? {
        if (reason == null || timestampMs == null || timestampMs < rideLastSeenMs) return null
        return when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> LOW_MEMORY
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> CRASHED
            ApplicationExitInfo.REASON_ANR -> NOT_RESPONDING
            else -> null
        }
    }

    /** When the ride's process died, on the wall clock: its recorded exit,
     *  ignored as in [of], else the ride's last checkpoint. */
    fun diedAtWallMs(exitAtWallMs: Long?, rideLastSeenMs: Long): Long = exitAtWallMs?.takeIf { it >= rideLastSeenMs } ?: rideLastSeenMs

    /**
     * [diedAtWallMs] on the monotonic clock, converted with the two clocks read
     * at the start. A death before this boot comes out below zero, the right
     * distance back (`aDeathBeforeThisBootIsKeptBeforeIt`); a wall clock set
     * back since by more than the time since the death puts it after the
     * start, where it is held (`aDeathAfterTheStartIsHeldAtTheStart`).
     */
    fun diedAtMonoMs(diedAtWallMs: Long, nowMonoMs: Long, nowWallMs: Long): Long = nowMonoMs - (nowWallMs - diedAtWallMs).coerceAtLeast(0L)
}
