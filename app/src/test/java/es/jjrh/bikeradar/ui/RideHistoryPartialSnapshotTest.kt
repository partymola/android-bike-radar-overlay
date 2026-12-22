// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.UrgentWarningEntry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the note on a ride whose record may be incomplete: alone, above a
 * closed warnings line, above drops alone, and a complete ride without it; in
 * English, and in Spanish and Polish at double font size on a narrow phone.
 * The restart's note alone, in the same three.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class RideHistoryPartialSnapshotTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun partialAlone() = show(record(partial = true))

    @Test
    fun partialWithWarnings() = show(record(partial = true, warnings = true))

    @Test
    fun partialWithDrops() = show(record(partial = true, drops = true))

    @Test
    fun complete() = show(record(partial = false))

    @Test
    fun restartedAlone() = show(record(partial = false).copy(restarted = true))

    @Test
    @Config(qualifiers = ES)
    fun restartedAloneSpanishLargeFont() = showLarge(record(partial = false).copy(restarted = true))

    @Test
    @Config(qualifiers = PL)
    fun restartedAlonePolishLargeFont() = showLarge(record(partial = false).copy(restarted = true))

    @Test
    @Config(qualifiers = ES)
    fun partialAloneSpanishLargeFont() = showLarge(record(partial = true))

    @Test
    @Config(qualifiers = ES)
    fun partialWithWarningsSpanishLargeFont() = showLarge(record(partial = true, warnings = true))

    @Test
    @Config(qualifiers = ES)
    fun partialWithDropsSpanishLargeFont() = showLarge(record(partial = true, drops = true))

    @Test
    @Config(qualifiers = ES)
    fun completeSpanishLargeFont() = showLarge(record(partial = false))

    @Test
    @Config(qualifiers = PL)
    fun partialAlonePolishLargeFont() = showLarge(record(partial = true))

    @Test
    @Config(qualifiers = PL)
    fun partialWithWarningsPolishLargeFont() = showLarge(record(partial = true, warnings = true))

    @Test
    @Config(qualifiers = PL)
    fun partialWithDropsPolishLargeFont() = showLarge(record(partial = true, drops = true))

    @Test
    @Config(qualifiers = PL)
    fun completePolishLargeFont() = showLarge(record(partial = false))

    private fun showLarge(rec: RideHistoryRecord) {
        RuntimeEnvironment.setFontScale(2.0f)
        show(rec)
    }

    private fun show(rec: RideHistoryRecord) {
        composeRule.setContent { RideHistoryContent(records = listOf(rec), onBack = {}) }
        composeRule.onRoot().captureRoboImage()
    }

    /** The test JVM runs in UTC. */
    private fun record(partial: Boolean, warnings: Boolean = false, drops: Boolean = false): RideHistoryRecord {
        val morning = 1_780_733_520_000L
        return RideHistoryRecord(
            startedAtMs = morning,
            endedAtMs = morning + 42 * 60_000L,
            overtakes = 48,
            closePasses = 2,
            grazingPasses = 1,
            hgvClosePasses = 1,
            peakClosingKmh = 52,
            closingSpeedP90Kmh = 38,
            minLateralClearanceM = 0.8f,
            distanceKm = 12.4f,
            exposureSeconds = 950L,
            alertsPerKm = 1.4f,
            tightestPassClearanceM = 0.8f,
            tightestPassClosingKmh = 32,
            partial = partial,
            vehiclesPassed = 23,
            urgentWarnings = if (warnings) {
                listOf(
                    UrgentWarningEntry(
                        atMs = morning + 2 * 60_000L,
                        slowPath = false,
                        distanceBehindM = 9,
                        closingKmh = 43,
                        riderKmh = 0,
                        onCall = false,
                    ),
                )
            } else {
                emptyList()
            },
            urgentWarningRuns = if (warnings) 1 else 0,
            radarDrops = if (drops) 2 else 0,
            longestRadarDropMs = if (drops) 16_000L else 0L,
        )
    }

    private companion object {
        const val ES = "es-w360dp-h800dp-xxhdpi"
        const val PL = "pl-w360dp-h800dp-xxhdpi"
    }
}
