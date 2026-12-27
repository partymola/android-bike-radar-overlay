// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.UrgentWarningEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** The urgent-warning toggle: what a tap opens, what TalkBack hears, and that
 *  the card itself stays untappable. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryRareCueUiTest {

    @get:Rule val composeRule = createComposeRule()

    /** `_` stands for the no-break space the strings hold. */
    private fun nb(s: String) = s.replace('_', Char(0x00A0))

    private fun record(
        urgents: List<UrgentWarningEntry> = emptyList(),
        runs: Int = urgents.size,
        drops: Int = 0,
        startedAtMs: Long = 1_000L,
    ) = RideHistoryRecord(
        startedAtMs = startedAtMs,
        endedAtMs = startedAtMs + 1_800_000L,
        overtakes = 37,
        closePasses = 1,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        distanceKm = 5f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = 0.8f,
        tightestPassClosingKmh = null,
        closePassesCounted = true,
        vehiclesPassed = 8,
        urgentWarnings = urgents,
        urgentWarningRuns = runs,
        radarDrops = drops,
        longestRadarDropMs = if (drops > 0) 16_000L else 0L,
    )

    private val onACall = UrgentWarningEntry(
        atMs = 1_000L,
        slowPath = false,
        distanceBehindM = 9,
        closingKmh = 43,
        riderKmh = 0,
        onCall = true,
        times = 3,
    )

    private var alertSoundsOpened = 0

    private fun show(vararg recs: RideHistoryRecord) {
        composeRule.setContent { Rides(recs.toList()) }
    }

    @Composable
    private fun Rides(recs: List<RideHistoryRecord>) {
        UiTheme {
            RideHistoryContent(records = recs, onBack = {}, onOpenAlertSounds = { alertSoundsOpened++ }, onOpenAdvanced = {})
        }
    }

    private val reported = nb("You were stopped. The radar showed something 9_m behind, closing at 43_km/h.")

    private fun line(description: String) = composeRule.onNode(hasClickAction() and hasContentDescription(nb(description), substring = true))

    private fun state(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    private fun clickLabel(text: String) = SemanticsMatcher("click label $text") {
        it.config.getOrElseNullable(SemanticsActions.OnClick) { null }?.label == text
    }

    @Test
    fun theLineOpensAndClosesTheWarnings() {
        show(record(listOf(onACall), runs = 4, drops = 2))
        composeRule.onAllNodesWithText(reported).assertCountEquals(0)
        line("4_urgent warnings").performClick()
        composeRule.onNodeWithText(reported).assertExists()
        composeRule.onNodeWithText(nb("Urgent warning_(3_times)")).assertExists()
        composeRule.onNodeWithText("No sound: on a call.").assertExists()
        composeRule.onNodeWithText(nb("+3_more not listed")).assertExists()
        composeRule.onNodeWithText("What the radar showed as each warning started. Later readings are not kept.")
            .assertExists()
        line("4_urgent warnings").performClick()
        composeRule.onAllNodesWithText(reported).assertCountEquals(0)
    }

    @Test
    fun talkBackHearsTheStateAndWhatATapDoes() {
        show(record(listOf(onACall), runs = 4, drops = 2))
        val line = line("4_urgent warnings")
        // The parts joined by a comma: the bullet between them is drawn, not read.
        line.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ContentDescription,
                listOf(nb("4_urgent warnings, radar disconnected 2_times, longest 16_s")),
            ),
        )
        line.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        line.assert(state("Collapsed")).assert(clickLabel("show the urgent warnings"))
        line.performClick()
        line.assert(state("Expanded")).assert(clickLabel("hide the urgent warnings"))
    }

    @Test
    fun theHearTheWarningLinkOpensAlertSounds() {
        show(record(listOf(onACall)))
        line("1_urgent warning").performClick()
        val link = composeRule.onNode(hasClickAction() and hasContentDescription("Hear the urgent warning"))
        link.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Hear the urgent warning")))
        link.performClick()
        assertEquals(1, alertSoundsOpened)
    }

    @Test
    fun aRunCountsFromTwoFiresAndASilentLineOnlyForACall() {
        val twice = onACall.copy(onCall = false, times = 2)
        val once = onACall.copy(atMs = 9_000L, slowPath = true, riderKmh = 12, onCall = false, times = 1)
        show(record(listOf(twice, once)))
        line("2_urgent warnings").performClick()
        composeRule.onNodeWithText(nb("Urgent warning_(2_times)")).assertExists()
        composeRule.onAllNodesWithText("Urgent warning").assertCountEquals(1)
        composeRule.onNodeWithText(nb("You were riding at about 12_km/h."), substring = true).assertExists()
        composeRule.onAllNodesWithText("No sound: on a call.").assertCountEquals(0)
        composeRule.onAllNodesWithText("not listed", substring = true).assertCountEquals(0)
    }

    @Test
    fun openingOneRideLeavesTheOtherClosed() {
        val other = onACall.copy(distanceBehindM = 14, onCall = false, times = 1)
        show(record(listOf(onACall)), record(listOf(other), runs = 2, startedAtMs = 50_000L))
        line("1_urgent warning").performClick()
        composeRule.onNodeWithText(reported).assertExists()
        composeRule.onAllNodesWithText(nb("14_m behind"), substring = true).assertCountEquals(0)
        line("2_urgent warnings").assert(state("Collapsed"))
    }

    @Test
    fun anOpenRideStaysOpenAcrossARestore() {
        val restore = StateRestorationTester(composeRule)
        restore.setContent { Rides(listOf(record(listOf(onACall)))) }
        line("1_urgent warning").performClick()
        restore.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText(reported).assertExists()
        line("1_urgent warning").assert(state("Expanded"))
    }

    // Each count below includes the header's back button and the line above
    // the rides that opens Advanced.

    @Test
    fun onlyTheLineAndTheLinkAreTappable() {
        show(record(listOf(onACall)))
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(3)
        line("1_urgent warning").performClick()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(4)
    }

    @Test
    fun aRideWithDropsAloneHasALineAndNothingToOpen() {
        show(record(drops = 2))
        composeRule.onNode(hasContentDescription(nb("radar disconnected 2_times, longest 16_s"))).assertExists()
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(2)
    }

    @Test
    fun onlyTheLineThatOpensGetsTheTouchHeight() {
        show(record(listOf(onACall)), record(drops = 2, startedAtMs = 50_000L))
        val touchPx = with(composeRule.density) { 48.dp.roundToPx() }
        val tappable = line("1_urgent warning").fetchSemanticsNode().size.height
        val plainText = composeRule.onNode(hasContentDescription(nb("radar disconnected 2_times, longest 16_s"))).fetchSemanticsNode()
        val plainRow = plainText.layoutInfo.parentInfo!!.height
        assertTrue("tappable line $tappable px", tappable >= touchPx)
        assertTrue("plain line $plainRow px", plainRow < touchPx)
    }

    @Test
    fun aRideWithNeitherShowsNothingNew() {
        show(record())
        composeRule.onAllNodesWithText("urgent", substring = true).assertCountEquals(0)
        composeRule.onAllNodes(hasContentDescription("urgent", substring = true)).assertCountEquals(0)
        composeRule.onAllNodes(hasContentDescription("disconnected", substring = true)).assertCountEquals(0)
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(2)
    }
}
