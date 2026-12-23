// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins [ForgotToLockDecider]: fire once when the rider has walked off (radar down
 * past the threshold + eBike snapshot stale = out of range) while the bike's last
 * reading was unlocked. eBike-only; gated by an enable flag and a once-per-episode
 * latch.
 */
class ForgotToLockDeciderTest {

    private val fresh = 30_000L
    private val downThreshold = 30_000L

    private fun fire(
        enabled: Boolean = true,
        everLive: Boolean = true,
        downForMs: Long? = 35_000L,
        systemLocked: Boolean? = false,
        ageMs: Long = 35_000L,
        alreadyFired: Boolean = false,
    ) = wait(enabled, everLive, downForMs, systemLocked, ageMs, alreadyFired) == 0L

    private fun wait(
        enabled: Boolean = true,
        everLive: Boolean = true,
        downForMs: Long? = 35_000L,
        systemLocked: Boolean? = false,
        ageMs: Long = 35_000L,
        alreadyFired: Boolean = false,
    ) = ForgotToLockDecider.waitMs(
        enabled = enabled,
        radarEverLive = everLive,
        radarDownForMs = downForMs,
        systemLocked = systemLocked,
        snapshotAgeMs = ageMs,
        freshMs = fresh,
        downThresholdMs = downThreshold,
        alreadyFired = alreadyFired,
    )

    @Test fun firesWhenLeftUnlocked() = assertTrue(fire())

    @Test fun disabledNeverFires() = assertFalse(fire(enabled = false))

    @Test fun latchSuppressesRepeatFire() = assertFalse(fire(alreadyFired = true))

    @Test fun coldStartDoesNotFire() = assertFalse(fire(everLive = false))

    @Test fun radarUpDoesNotFire() = assertFalse(fire(downForMs = null))

    @Test fun belowDownThresholdDoesNotFire() = assertFalse(fire(downForMs = downThreshold - 1))

    @Test
    fun freshSnapshotDoesNotFire() {
        // Still in range (snapshot fresh) = still riding/at the bike, not "walked
        // off" - the down threshold may be met but the staleness gate is not.
        assertFalse(fire(ageMs = fresh - 1))
    }

    @Test fun lockedBikeDoesNotFire() = assertFalse(fire(systemLocked = true))

    @Test
    fun noEBikeDoesNotFire() {
        // Radar-only rider: no lock state -> never fires.
        assertFalse(fire(systemLocked = null))
    }

    @Test fun atDownThresholdFires() = assertTrue(fire(downForMs = downThreshold))

    @Test fun atStalenessBoundaryFires() = assertTrue(fire(ageMs = fresh))

    @Test
    fun theWaitIsForTheLaterOfTheTwo() {
        assertEquals(20_000L, wait(downForMs = 10_000L, ageMs = 25_000L))
        assertEquals(25_000L, wait(downForMs = 10_000L, ageMs = 5_000L))
    }

    @Test
    fun aReminderThatCannotComeHasNoWait() {
        assertNull(wait(enabled = false))
        assertNull(wait(everLive = false))
        assertNull(wait(downForMs = null))
        assertNull(wait(systemLocked = true))
        assertNull(wait(systemLocked = null))
        assertNull(wait(alreadyFired = true))
    }
}
