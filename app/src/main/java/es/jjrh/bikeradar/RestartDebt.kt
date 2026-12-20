// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * A mid-ride restart no notice or summary has reported yet: the process that
 * died and when its ride was last checkpointed, for [RestartCause], and when
 * the ride's process died, [diedAtWallMs]. Stored across starts
 * (`Prefs.restartReportOwed`), so the restart is still reported when the
 * start after the death does not report it: one that stopped for want of
 * Nearby devices, or one that died too with no partial checkpoint of its own,
 * none or a complete one (`RestartDebtTest`). The process named is the latest to
 * die; the last-seen time and the death stay the ride's, so a carried restart
 * is timed from the first death, which errs toward a longer gap
 * (`RestartCauseServiceTest.aSecondDeathKeepsTheRestartTimedFromTheFirst`).
 */
data class RestartDebt(val pid: Int?, val rideLastSeenMs: Long, val diedAtWallMs: Long) {
    companion object {
        /** The recovered checkpoint when it shows a new mid-ride death: an
         *  unclean one with a partial checkpoint. */
        internal fun newDeath(diedUnclean: Boolean, recovered: RideHistoryRecord?): RideHistoryRecord? = recovered?.takeIf { diedUnclean && it.partial }

        /** The restart a start reports: a [newDeath], with its own process and
         *  checkpoint, timed by [RestartCause.diedAtWallMs] from [exitAtWallMs],
         *  that process's recorded exit; otherwise the one still [owed], if
         *  any, named after the latest process to die before reporting it. */
        internal fun atStart(diedUnclean: Boolean, recovered: RideHistoryRecord?, previousPid: Int?, owed: RestartDebt?, exitAtWallMs: () -> Long?): RestartDebt? {
            val death = newDeath(diedUnclean, recovered)
            return when {
                death != null -> RestartDebt(previousPid, death.endedAtMs, RestartCause.diedAtWallMs(exitAtWallMs(), death.endedAtMs))
                owed != null && diedUnclean && previousPid != null -> owed.copy(pid = previousPid)
                else -> owed
            }
        }
    }
}
