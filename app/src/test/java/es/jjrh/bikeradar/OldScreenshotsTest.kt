// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** Whole-screen pictures saved by an older build go at app start, and the other folders stay. */
@RunWith(RobolectricTestRunner::class)
class OldScreenshotsTest {

    @Test
    fun appStartDeletesOldScreenshotsAndLeavesTheOtherFiles() {
        val app = ApplicationProvider.getApplicationContext<Context>() as BikeRadarApp
        val root = app.getExternalFilesDir(null)!!
        fun save(path: String) = File(root, path).apply {
            parentFile!!.mkdirs()
            writeText("x")
        }
        val kept = listOf("captures/bike-radar-capture-1.log", "crashes/crash-1.txt", "ride-history/rides.jsonl").map(::save)
        val picture = save("screenshots/bike-radar-overlay-1.png")

        app.onCreate()

        assertEquals(listOf(true, true, true), kept.map { it.exists() })
        assertEquals(false, picture.parentFile!!.exists())
    }
}
