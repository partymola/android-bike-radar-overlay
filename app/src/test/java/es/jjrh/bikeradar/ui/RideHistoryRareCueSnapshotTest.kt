// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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
 * Goldens of a ride with urgent warnings and radar drops: closed and opened
 * in portrait, opened on the landscape strip a mounted phone shows, and
 * opened in Spanish at a large font on a narrow phone.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class RideHistoryRareCueSnapshotTest {

    @get:Rule val composeRule = createComposeRule()

    private fun show(open: Boolean) {
        composeRule.setContent { RideHistoryContent(records = records(), onBack = {}) }
        if (open) {
            composeRule.onNode(hasClickAction() and hasContentDescription("2", substring = true)).performClick()
            composeRule.waitForIdle()
        }
        composeRule.onRoot().captureRoboImage()
    }

    @Test
    fun closed() = show(open = false)

    @Test
    fun opened() = show(open = true)

    @Test
    @Config(qualifiers = "w915dp-h369dp-land-xxhdpi")
    fun openedLandscape() = show(open = true)

    @Test
    @Config(qualifiers = "es-w360dp-h800dp-xxhdpi")
    fun openedSpanishLargeFont() {
        RuntimeEnvironment.setFontScale(1.3f)
        show(open = true)
    }

    /** A ride with a stopped warning that repeated, a slow one on a call and
     *  two drops, above a ride with neither. The test JVM runs in UTC. */
    private fun records(): List<RideHistoryRecord> {
        val morning = 1_780_733_520_000L
        val base = RideHistoryRecord(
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
            vehiclesPassed = 23,
        )
        return listOf(
            base.copy(
                startedAtMs = morning + 86_400_000L,
                endedAtMs = morning + 86_400_000L + 38 * 60_000L,
                urgentWarnings = listOf(
                    UrgentWarningEntry(
                        atMs = morning + 86_400_000L + 2 * 60_000L,
                        slowPath = false,
                        distanceBehindM = 9,
                        closingKmh = 43,
                        riderKmh = 0,
                        onCall = false,
                        times = 3,
                    ),
                    UrgentWarningEntry(
                        atMs = morning + 86_400_000L + 19 * 60_000L,
                        slowPath = true,
                        distanceBehindM = 14,
                        closingKmh = 47,
                        riderKmh = 12,
                        onCall = true,
                    ),
                ),
                urgentWarningRuns = 2,
                radarDrops = 2,
                longestRadarDropMs = 16_000L,
            ),
            base,
        )
    }
}
