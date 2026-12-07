// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RideHistoryRecord
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** TalkBack reads a ride row's stats as one line, not a node per segment. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryStatsRowA11yTest {

    @get:Rule val composeRule = createComposeRule()

    private val record = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 2_000L,
        overtakes = 37,
        closePasses = 1,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        minLateralClearanceM = null,
        distanceKm = 5f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = 0.8f,
        tightestPassClosingKmh = null,
        closePassesCounted = true,
        vehiclesPassed = 8,
    )

    @Test
    fun theStatsRowReadsAsOneLineWithoutItsBullets() {
        composeRule.setContent { UiTheme { RideHistoryContent(records = listOf(record), onBack = {}) } }
        // `_` stands for the no-break space the strings hold.
        composeRule.onNodeWithContentDescription("37_vehicles detected behind, about_8 passed you (1_close), tightest 0.8_m".replace('_', Char(0x00A0)))
            .assertExists()
        composeRule.onAllNodesWithText("detected behind", substring = true).assertCountEquals(0)
    }
}
