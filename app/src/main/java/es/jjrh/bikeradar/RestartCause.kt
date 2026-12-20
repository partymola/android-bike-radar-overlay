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
}
