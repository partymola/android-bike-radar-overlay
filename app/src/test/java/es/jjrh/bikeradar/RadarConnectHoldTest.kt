// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [RadarConnectHold]'s ration: how long each take may last, and when it
 *  takes nothing. Its place in a connection is [RadarLinkAwakeTest]'s. */
class RadarConnectHoldTest {

    private val t0 = 5_000L
    private var now = t0
    private val calls = mutableListOf<String>()
    private var spent = 0

    /** Each hold as Android would end it: at the drop, or at its cap. */
    private val held = mutableListOf<Pair<Long, Long>>()
    private var takenAt = 0L
    private var cap: Long? = null

    private val hold = RadarConnectHold(
        acquire = {
            calls += "take $it"
            takenAt = now
            cap = it
        },
        release = {
            calls += "drop"
            held += takenAt to minOf(now, takenAt + checkNotNull(cap))
            cap = null
        },
        onSpent = { spent++ },
        clock = { now },
    )

    private fun holdFor(ms: Long) {
        hold.take()
        now += ms
        hold.drop()
    }

    @Test
    fun aSecondTakeAndASecondDropDoNothing() {
        hold.take()
        hold.take()
        hold.drop()
        hold.drop()
        assertEquals(listOf("take 240000", "drop"), calls)
    }

    @Test
    fun eachTakeGetsWhatTheHourHasLeft() {
        holdFor(100_000L)
        now += 60_000L // not held, so not counted
        holdFor(100_000L)
        holdFor(40_000L)
        holdFor(1_000L)
        assertEquals(listOf("take 240000", "drop", "take 140000", "drop", "take 40000", "drop"), calls)
    }

    @Test
    fun aHoldComesBackAsTheHourLeavesItBehind() {
        holdFor(100_000L)
        now = t0 + 3_600_000L + 40_000L
        holdFor(1_000L)
        assertEquals(listOf("take 240000", "drop", "take 180000", "drop"), calls)
    }

    @Test
    fun aHoldThatOutlivesItsCapCountsOnlyToTheCap() {
        holdFor(500_000L)
        now = t0 + 3_600_000L + 240_000L
        holdFor(1_000L)
        assertEquals(listOf("take 240000", "drop", "take 240000", "drop"), calls)
    }

    @Test
    fun spentLateInOneHourItIsNotWholeAtTheStartOfTheNext() {
        holdFor(1_000L)
        now = t0 + 3_300_000L
        holdFor(239_000L)
        now = t0 + 3_600_500L
        holdFor(1_000L)
        assertEquals(listOf("take 240000", "drop", "take 239000", "drop", "take 500", "drop"), calls)
    }

    @Test
    fun noHourHoldsMoreThanFourMinutesHoweverOftenTheRadarFails() {
        // A handshake that fails 10 s in, and the 1.5 s quick reconnect, for
        // 10 hours.
        val end = now + 36_000_000L
        while (now < end) {
            holdFor(10_000L)
            now += 1_500L
        }
        assertTrue("it must be taken again as the hours go by", held.sumOf { it.second - it.first } > 2_000_000L)
        for ((_, until) in held) {
            val from = until - 3_600_000L
            val inTheHour = held.sumOf { (s, e) -> maxOf(0L, minOf(e, until) - maxOf(s, from)) }
            assertTrue("held $inTheHour ms in the hour to $until", inTheHour <= 240_000L)
        }
    }

    @Test
    fun runningOutIsSaidOnceUntilAnHourHasPassedWithNoHold() {
        holdFor(200_000L)
        assertEquals(0, spent)
        holdFor(50_000L)
        assertEquals("said as the cap ends it", 1, spent)
        hold.take()
        now = t0 + 3_650_000L // some of it back
        holdFor(50_000L)
        hold.take()
        assertEquals(1, spent)

        now += 3_700_000L
        holdFor(300_000L)
        assertEquals(2, spent)
    }
}
