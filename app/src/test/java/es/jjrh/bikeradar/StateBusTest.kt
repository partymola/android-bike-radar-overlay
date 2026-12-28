// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [ClosePassStateBus], the close-pass count the home screen shows. It is a
 * process-wide singleton, so the count is reset in tearDown to avoid leaking
 * into a later test.
 */
class StateBusTest {

    @After
    fun tearDown() {
        ClosePassStateBus.reset()
    }

    @Test
    fun closePassBusIncrementsByOneByDefault() {
        ClosePassStateBus.reset()
        ClosePassStateBus.increment()
        ClosePassStateBus.increment()
        assertEquals(2, ClosePassStateBus.sessionCount.value)
    }

    @Test
    fun closePassBusIncrementsByAnExplicitAmount() {
        ClosePassStateBus.reset()
        ClosePassStateBus.increment(3)
        assertEquals(3, ClosePassStateBus.sessionCount.value)
    }

    @Test
    fun closePassBusResetZeroesTheSessionCount() {
        ClosePassStateBus.increment(5)
        ClosePassStateBus.reset()
        assertEquals(0, ClosePassStateBus.sessionCount.value)
    }

    @Test
    fun closePassBusIncrementIsAtomicUnderConcurrency() {
        // Pins the read-modify-write race: with `value += n` (the old impl)
        // parallel callers drop each other's writes and the final value falls
        // short. With `update { }` (CAS) the final value converges to N. Real
        // parallelism via Dispatchers.Default; 10k iterations to make the race
        // surface reliably on a multi-core test host.
        ClosePassStateBus.reset()
        val n = 10_000
        runBlocking(Dispatchers.Default) {
            repeat(n) { launch { ClosePassStateBus.increment() } }
        }
        assertEquals(n, ClosePassStateBus.sessionCount.value)
    }
}
