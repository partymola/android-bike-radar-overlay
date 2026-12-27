// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Pins [RideWakeLock]: a capped acquire holds the lock, release frees it, and
 * both are idempotent so the several release call sites (reconnect, walk-away
 * BLANK, onDestroy) can each fire safely.
 */
@RunWith(RobolectricTestRunner::class)
class RideWakeLockTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun acquireHoldsAndReleaseFrees() {
        val wl = RideWakeLock(app)
        assertFalse(wl.isHeld())
        wl.acquire(300_000L)
        assertTrue(wl.isHeld())
        wl.release()
        assertFalse(wl.isHeld())
    }

    @Test
    fun acquireIsIdempotentAndReleaseFreesOnce() {
        // Not reference-counted: a second acquire is a no-op, so a single release
        // frees the lock (a ref-counted lock would still be held here).
        val wl = RideWakeLock(app)
        wl.acquire(300_000L)
        wl.acquire(300_000L)
        assertTrue(wl.isHeld())
        wl.release()
        assertFalse(wl.isHeld())
    }

    @Test
    fun aHoldHandedToALaterDropIsNotTheEarlierOnesToRelease() {
        val wl = RideWakeLock(app)
        wl.acquire(300_000L, dropMs = 1_000L)
        wl.acquire(300_000L, dropMs = 2_000L)
        wl.releaseFor(1_000L)
        assertTrue(wl.isHeld())
        wl.releaseFor(2_000L)
        assertFalse(wl.isHeld())
    }

    /** Else the second drop's alert, or its repeat, comes after the lock has
     *  lapsed. The same drop's never lasts longer than its one cap. */
    @Test
    fun aLaterDropGetsAWholeCapOfItsOwnAndTheSameDropDoesNot() {
        fun heldAfter(secondDropMs: Long): List<Boolean> {
            val wl = RideWakeLock(app)
            wl.acquire(300_000L, dropMs = 1_000L)
            ShadowSystemClock.advanceBy(Duration.ofMillis(200_000L))
            wl.acquire(300_000L, dropMs = secondDropMs)
            return listOf(99_999L, 2L, 199_998L, 2L).map {
                ShadowSystemClock.advanceBy(Duration.ofMillis(it))
                wl.isHeld()
            }
        }
        assertEquals(listOf(true, true, true, false), heldAfter(secondDropMs = 201_000L))
        assertEquals(listOf(true, false, false, false), heldAfter(secondDropMs = 1_000L))
    }

    @Test
    fun releaseWhenNotHeldIsNoOp() {
        val wl = RideWakeLock(app)
        wl.release() // must not throw
        assertFalse(wl.isHeld())
    }
}
