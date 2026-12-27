// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.RestartDebt
import es.jjrh.bikeradar.testutil.RecordedWrites
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.File
import kotlin.concurrent.thread

/** Where a mid-ride restart not yet reported is kept. */
@RunWith(RobolectricTestRunner::class)
class RestartDebtPrefsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    @After
    fun clear() {
        for (file in listOf("bike_radar_prefs", "bike_radar_learned")) {
            app.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun itIsKeptOutsideTheSettingsFileTheBackupCarries() {
        Prefs(app).restartReportOwed = RestartDebt(4242, 1_700_000_000_000L, 1_700_000_060_000L)
        assertEquals(
            setOf("restart_report_owed", "restart_owed_pid", "restart_owed_last_seen_ms", "restart_owed_died_at_ms"),
            app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all.keys,
        )
        assertTrue(app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).all.isEmpty())
        assertEquals(RestartDebt(4242, 1_700_000_000_000L, 1_700_000_060_000L), Prefs(app).restartReportOwed)
        assertEquals(emptyList<ShadowLog.LogItem>(), ShadowLog.getLogsForTag("BikeRadar.Prefs"))
    }

    /** One stored by a build that kept no death is timed from its checkpoint. */
    @Test
    fun oneStoredWithNoDeathIsTimedFromItsCheckpoint() {
        app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).edit()
            .putBoolean("restart_report_owed", true)
            .putInt("restart_owed_pid", 4242)
            .putLong("restart_owed_last_seen_ms", 1_700_000_000_000L)
            .commit()
        assertEquals(RestartDebt(4242, 1_700_000_000_000L, 1_700_000_000_000L), Prefs(app).restartReportOwed)
    }

    @Test
    fun aDeadProcessWithNoRecordedIdIsKeptAsNone() {
        Prefs(app).restartReportOwed = RestartDebt(4242, 5L, 6L)
        Prefs(app).restartReportOwed = RestartDebt(null, 7L, 8L)
        assertEquals(RestartDebt(null, 7L, 8L), Prefs(app).restartReportOwed)
    }

    @Test
    fun settlingItLeavesNothingBehind() {
        Prefs(app).restartReportOwed = RestartDebt(4242, 5L, 6L)
        Prefs(app).restartReportOwed = null
        assertNull(Prefs(app).restartReportOwed)
        assertTrue(app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE).all.isEmpty())
    }

    /** Android's main thread waits for an `apply()` still being written. */
    @Test
    fun onlyOneSettledOffTheMainThreadIsWrittenBeforeItReturns() {
        val stored = RecordedWrites(app.getSharedPreferences("bike_radar_learned", Context.MODE_PRIVATE))
        val prefs = Prefs(
            object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int) = if (name == "bike_radar_learned") stored else super.getSharedPreferences(name, mode)
            },
        )
        thread { prefs.restartReportOwed = null }.join()
        assertEquals(listOf("commit"), stored.writes)
        prefs.restartReportOwed = null
        assertEquals(listOf("commit", "apply"), stored.writes)
    }

    @Test
    fun nothingIsOwedOnAFreshInstall() {
        assertNull(Prefs(app).restartReportOwed)
    }

    /** A store that does not reach the disk, here into a folder that cannot
     *  be written, is logged: the next start may then not report the restart. */
    @Test
    fun aStoreThatDoesNotReachTheDiskIsLogged() {
        val dir = File(app.dataDir, "shared_prefs").apply { mkdirs() }
        assertTrue(dir.setWritable(false))
        try {
            Prefs(app).restartReportOwed = RestartDebt(4242, 5L, 6L)
        } finally {
            dir.setWritable(true)
        }
        assertEquals(listOf(Log.WARN), ShadowLog.getLogsForTag("BikeRadar.Prefs").map { it.type })
    }
}
