// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RideHistoryRecord
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** A ride row stored with a distance of 0 shows no distance. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryDistanceTest {

    @get:Rule val composeRule = createComposeRule()

    private fun show(distanceKm: Float) {
        val record = RideHistoryRecord(
            startedAtMs = 1_000L,
            endedAtMs = 2_000L,
            overtakes = 9,
            closePasses = 0,
            grazingPasses = 0,
            hgvClosePasses = 0,
            peakClosingKmh = null,
            closingSpeedP90Kmh = null,
            minLateralClearanceM = null,
            distanceKm = distanceKm,
            exposureSeconds = 0L,
            alertsPerKm = null,
            tightestPassClearanceM = null,
            tightestPassClosingKmh = null,
            closePassesCounted = false,
        )
        composeRule.setContent { UiTheme { RideHistoryContent(records = listOf(record), onBack = {}) } }
    }

    @Test fun aRowWithNoDistanceShowsNone() {
        show(0f)
        composeRule.onAllNodesWithText("km", substring = true).assertCountEquals(0)
    }

    @Test fun aShortDistanceThatRoundsToZeroIsShown() {
        show(0.03f)
        // The string holds a no-break space.
        composeRule.onNodeWithText("0.0${Char(0x00A0)}km").assertExists()
    }
}
