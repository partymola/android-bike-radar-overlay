// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Rations the wakelock that keeps the phone awake while the radar connects:
 * at most [RATION_MS] in any hour, whatever the number of attempts
 * (`RadarConnectHoldTest.noHourHoldsMoreThanFourMinutesHoweverOftenTheRadarFails`,
 * `spentLateInOneHourItIsNotWholeAtTheStartOfTheNext`). A radar that is on and
 * fails every handshake reconnects 1.5 s later each time, and would otherwise
 * keep the phone awake for as long as its battery lasts.
 *
 * With the ration spent the link goes on trying, on a phone free to sleep.
 * [onSpent] is told at the first [take] or [drop] after it runs out, and again
 * only after an hour with no hold. The ration is kept in memory, so a restarted
 * service starts with a whole one.
 */
internal class RadarConnectHold(
    private val acquire: (capMs: Long) -> Unit,
    private val release: () -> Unit,
    private val onSpent: () -> Unit,
    private val clock: () -> Long,
) {
    private class Hold(val fromMs: Long, val untilMs: Long)

    /** Those that ended within the last hour, oldest first. */
    private val ended = ArrayDeque<Hold>()

    /** The one held now, until its cap. */
    private var current: Hold? = null
    private var toldSpent = false

    /** No-op while held. */
    @Synchronized
    fun take() {
        val now = clock()
        current?.let {
            if (now < it.untilMs) return
            drop()
        }
        val left = RATION_MS - heldInTheHourTo(now)
        if (left == RATION_MS) toldSpent = false
        if (left <= 0L) return
        current = Hold(now, now + left)
        acquire(left)
    }

    /** No-op while not held. */
    @Synchronized
    fun drop() {
        val held = current ?: return
        val now = clock()
        ended.addLast(Hold(held.fromMs, minOf(now, held.untilMs)))
        current = null
        release()
        if (now >= held.untilMs && !toldSpent) {
            toldSpent = true
            onSpent()
        }
    }

    private fun heldInTheHourTo(now: Long): Long {
        val from = now - HOUR_MS
        while (ended.isNotEmpty() && ended.first().untilMs <= from) ended.removeFirst()
        return ended.sumOf { it.untilMs - maxOf(it.fromMs, from) }
    }

    private companion object {
        /** The slowest connection that can still stream, by the code's own
         *  limits, rounded up: 60 s for discovery, 128 s for the enabling
         *  sequence (24 GATT operations at 5 s, and its waits), 28 s for the
         *  connect-time writes and their retries, and the watchdog's 7 s
         *  (`RadarLinkAwakeTest.theLockOutlastsTheSlowestConnectionThatStillStreams`).
         *  Not counted: a second discovery after a cache refresh, and an
         *  older-stream radar's first connection, which only clears the cache.
         *  Two of its connections at those limits would not fit. */
        const val RATION_MS = 240_000L

        const val HOUR_MS = 60 * 60_000L
    }
}
