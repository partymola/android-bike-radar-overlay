// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.access

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.testutil.RecordedWrites
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What survives a write, and what a damaged store does rather than lose grants. */
@RunWith(RobolectricTestRunner::class)
class PrefsRadarGrantStoreTest {

    private lateinit var prefs: SharedPreferences
    private lateinit var store: PrefsRadarGrantStore

    private fun grant(
        pkg: String = "com.example.trailbuddy",
        read: Boolean = true,
        control: Boolean = false,
        lastUsedAtMs: Long = 0L,
    ) = RadarGrant(pkg, "aa11", "Trail Buddy", 1_700L, lastUsedAtMs, read, control)

    @Before
    fun setUp() {
        prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("radar-access-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        store = PrefsRadarGrantStore(prefs)
    }

    @Test
    fun anEmptyStoreGrantsNothing() {
        assertEquals(emptyList<RadarGrant>(), store.all())
        assertNull(store.grantFor("com.example.trailbuddy"))
    }

    @Test
    fun narrowingAGrantInvalidatesHeldDecisions() {
        // A registration holds its answer rather than re-asking per frame, so
        // only this counter can retire it. Revoking is the obvious case and was
        // already covered; a rider re-running consent to turn CONTROL off is a
        // put, and without a bump here the overlay hold that narrowing is meant
        // to lift stays up for the rest of the ride.
        store.put(grant(read = true, control = true))
        val before = PrefsRadarGrantStore.writes.value

        val recorded = RecordedWrites(prefs)
        PrefsRadarGrantStore(recorded).put(grant(read = true, control = false))

        assertTrue("narrowing a grant has to reach a live consumer", PrefsRadarGrantStore.writes.value > before)
        // On disk before the call returns, so a killed process cannot undo it.
        assertEquals(listOf("commit"), recorded.writes.toList())
    }

    @Test
    fun markUsedDoesNotTriggerRevalidation() {
        // The exclusion is load-bearing, not an oversight. Revalidation asks
        // the gate, the gate stamps, and a stamp that bumped would schedule the
        // next revalidation - leaving the service revalidating every consumer
        // once a minute for the length of a ride. A use stamp cannot change who
        // is allowed what, so there is nothing to invalidate.
        store.put(grant(lastUsedAtMs = 0L))
        val before = PrefsRadarGrantStore.writes.value

        store.markUsed("com.example.trailbuddy", 9_000_000L)

        assertEquals(9_000_000L, store.grantFor("com.example.trailbuddy")!!.lastUsedAtMs)
        assertEquals("a use stamp must not invalidate anything", before, PrefsRadarGrantStore.writes.value)
    }

    @Test
    fun everyFieldSurvivesAWriteAndRead() {
        val g = RadarGrant("com.example.trailbuddy", "ff00", "Trail Buddy", 42L, 7L, read = true, control = true, refused = true)
        store.put(g)
        assertEquals(g, store.grantFor("com.example.trailbuddy"))
    }

    /** Grants stored before refusals were recorded, including ones restored from a backup. */
    @Test
    fun aGrantStoredWithoutTheFieldReadsAsNotRefused() {
        prefs.edit().putString(
            "radar_access_grants",
            """[{"pkg":"com.example.trailbuddy","cert":"aa11","read":true}]""",
        ).commit()
        assertFalse(store.grantFor("com.example.trailbuddy")!!.refused)
    }

    @Test
    fun aRefusalIsRecordedForThatAppOnly() {
        store.put(grant(pkg = "com.example.trailbuddy"))
        store.put(grant(pkg = "com.example.other"))
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = false)
        assertTrue(store.grantFor("com.example.trailbuddy")!!.refused)
        assertFalse(store.grantFor("com.example.other")!!.refused)
    }

    @Test
    fun aProvenKeyClearsARefusal() {
        store.put(grant())
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = false)
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = true)
        assertFalse(store.grantFor("com.example.trailbuddy")!!.refused)
    }

    /** The app used the radar, then could not prove its key: the row keeps when it last did. */
    @Test
    fun aRefusalKeepsTheLastRealUse() {
        store.put(grant(lastUsedAtMs = 500_000L))
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = false)
        assertEquals(500_000L, store.grantFor("com.example.trailbuddy")!!.lastUsedAtMs)
    }

    /** A check read the old grant, then the rider answered again under the app's new key. */
    @Test
    fun aCheckOfAReplacedGrantChangesNothing() {
        store.put(grant())
        store.put(RadarGrant("com.example.trailbuddy", "bb22", "Trail Buddy", 1_800L, 0L, read = true, control = false))
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = false)
        assertFalse(store.grantFor("com.example.trailbuddy")!!.refused)

        store.recordKeyCheck("com.example.trailbuddy", "bb22", proven = false)
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = true)
        assertTrue(store.grantFor("com.example.trailbuddy")!!.refused)
    }

    @Test
    fun aKeyCheckOnAnUnknownAppCreatesNothing() {
        store.recordKeyCheck("com.example.ghost", "aa11", proven = false)
        assertEquals(emptyList<RadarGrant>(), store.all())
    }

    /** It changes what Settings says, not who is allowed what, so nothing held needs revisiting. */
    @Test
    fun aKeyCheckDoesNotTriggerRevalidation() {
        store.put(grant())
        val before = PrefsRadarGrantStore.writes.value
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = false)
        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = true)
        assertEquals(before, PrefsRadarGrantStore.writes.value)
    }

    @Test
    fun bothFlagsSurviveInBothStates() {
        store.put(grant(read = true, control = false))
        assertTrue(store.grantFor("com.example.trailbuddy")!!.read)
        assertEquals(false, store.grantFor("com.example.trailbuddy")!!.control)
        store.put(grant(read = false, control = true))
        assertEquals(false, store.grantFor("com.example.trailbuddy")!!.read)
        assertTrue(store.grantFor("com.example.trailbuddy")!!.control)
    }

    @Test
    fun puttingTheSamePackageTwiceReplacesRatherThanDuplicates() {
        store.put(grant(control = false))
        store.put(grant(control = true))
        assertEquals(1, store.all().size)
        assertTrue(store.grantFor("com.example.trailbuddy")!!.control)
    }

    @Test
    fun severalAppsAreHeldIndependently() {
        store.put(grant(pkg = "com.example.trailbuddy"))
        store.put(grant(pkg = "com.example.other", read = false, control = true))
        assertEquals(2, store.all().size)
        assertTrue(store.grantFor("com.example.trailbuddy")!!.read)
        assertTrue(store.grantFor("com.example.other")!!.control)
    }

    @Test
    fun revokingRemovesOnlyThatApp() {
        store.put(grant(pkg = "com.example.trailbuddy"))
        store.put(grant(pkg = "com.example.other"))
        val recorded = RecordedWrites(prefs)
        PrefsRadarGrantStore(recorded).revoke("com.example.trailbuddy")
        assertNull(store.grantFor("com.example.trailbuddy"))
        assertEquals(1, store.all().size)
        // On disk before the call returns, so a killed process cannot undo it.
        assertEquals(listOf("commit"), recorded.writes.toList())
    }

    @Test
    fun markUsedStampsOnlyThatApp() {
        store.put(grant(pkg = "com.example.trailbuddy"))
        store.put(grant(pkg = "com.example.other"))
        store.recordKeyCheck("com.example.other", "aa11", proven = false)
        store.markUsed("com.example.trailbuddy", 500_000L)
        assertEquals(500_000L, store.grantFor("com.example.trailbuddy")!!.lastUsedAtMs)
        assertEquals(0L, store.grantFor("com.example.other")!!.lastUsedAtMs)
        assertTrue("another app's use says nothing about this one's key", store.grantFor("com.example.other")!!.refused)
    }

    @Test
    fun markUsedOnAnUnknownAppCreatesNothing() {
        store.markUsed("com.example.ghost", 500_000L)
        assertEquals(emptyList<RadarGrant>(), store.all())
    }

    @Test
    fun aStampWithinTheResolutionWindowIsNotWritten() {
        // Otherwise this is a whole-file rewrite per allowed call, and an
        // allowed call is a radar frame.
        store.put(grant(lastUsedAtMs = 500_000L))
        store.markUsed("com.example.trailbuddy", 500_100L)
        assertEquals(500_000L, store.grantFor("com.example.trailbuddy")!!.lastUsedAtMs)
        store.markUsed("com.example.trailbuddy", 561_000L)
        assertEquals(561_000L, store.grantFor("com.example.trailbuddy")!!.lastUsedAtMs)
    }

    @Test
    fun aDamagedStoreReadsAsNothingGrantedRatherThanThrowing() {
        prefs.edit().putString("radar_access_grants", "{not json at all").commit()
        assertEquals("a parse failure must deny, not crash a binder call", emptyList<RadarGrant>(), store.all())
        assertNull(store.grantFor("com.example.trailbuddy"))
    }

    @Test
    fun oneBrokenEntryDeniesTheEntriesBeforeItToo() {
        // A partial read would hand back the first grant out of a store known
        // to be corrupt. Fail closed on the whole set instead.
        prefs.edit().putString(
            "radar_access_grants",
            """[{"pkg":"com.example.trailbuddy","cert":"aa11","read":true},{"pkg":"com.example.broken"}]""",
        ).commit()
        assertEquals(emptyList<RadarGrant>(), store.all())
        assertNull(store.grantFor("com.example.trailbuddy"))
    }

    @Test
    fun aWriteAgainstADamagedStoreRefusesRatherThanDiscardingWhatItCannotRead() {
        // Every write rewrites the whole array, so proceeding from an empty
        // read would silently destroy every grant the rider still holds.
        val damaged = """[{"pkg":"com.example.trailbuddy","cert":"aa11"},{"pkg":"com.example.broken"}]"""
        prefs.edit().putString("radar_access_grants", damaged).commit()

        store.put(grant(pkg = "com.example.new"))
        assertEquals("the damaged value must survive a refused write", damaged, prefs.getString("radar_access_grants", null))

        store.revoke("com.example.trailbuddy")
        assertEquals(damaged, prefs.getString("radar_access_grants", null))

        store.markUsed("com.example.trailbuddy", 900_000L)
        assertEquals(damaged, prefs.getString("radar_access_grants", null))

        store.recordKeyCheck("com.example.trailbuddy", "aa11", proven = false)
        assertEquals(damaged, prefs.getString("radar_access_grants", null))
    }

    @Test
    fun aRevokeIsNotUndoneByAConcurrentStamp() {
        // The binder thread stamps while the settings screen revokes. Both read
        // the whole array and write it back, so a stamp that read before the
        // revoke would write the revoked app back.
        //
        // Forced rather than raced: a plain two-thread version never lost, so it
        // would have passed with no lock at all. The stamping thread is held
        // between its read and its write until the revoke has either finished
        // or stopped at the lock.
        store.put(grant(pkg = "com.example.trailbuddy", lastUsedAtMs = 0L))
        store.put(grant(pkg = "com.example.other"))

        val hasRead = CountDownLatch(1)
        val mayWrite = CountDownLatch(1)
        val held = PrefsRadarGrantStore(
            HoldsTheFirstRead(prefs, hasRead, mayWrite),
        )

        val stamping = Thread { held.markUsed("com.example.trailbuddy", 900_000L) }
        stamping.start()
        assertTrue("the stamping thread never reached its read", hasRead.await(5, TimeUnit.SECONDS))

        val revoking = Thread { store.revoke("com.example.trailbuddy") }
        revoking.start()
        val deadline = System.currentTimeMillis() + 2_000
        while (revoking.state != Thread.State.BLOCKED && revoking.state != Thread.State.TERMINATED) {
            assertTrue("the revoke is ${revoking.state}", System.currentTimeMillis() < deadline)
            Thread.sleep(5)
        }
        mayWrite.countDown()
        stamping.join(5_000)
        revoking.join(5_000)

        assertNull("a revoked grant must not be resurrected", store.grantFor("com.example.trailbuddy"))
        assertNotNull(store.grantFor("com.example.other"))
    }

    /** Pauses the first read so a second writer can be run inside that window. */
    private class HoldsTheFirstRead(
        private val delegate: SharedPreferences,
        private val hasRead: CountDownLatch,
        private val mayWrite: CountDownLatch,
    ) : SharedPreferences by delegate {
        private var paused = false

        override fun getString(key: String?, defValue: String?): String? {
            val value = delegate.getString(key, defValue)
            if (!paused) {
                paused = true
                hasRead.countDown()
                mayWrite.await(5, TimeUnit.SECONDS)
            }
            return value
        }
    }
}
