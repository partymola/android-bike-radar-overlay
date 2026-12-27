// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.UrgentWarningEntry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The note under a ride whose record may be incomplete, or that the app
 *  restarted during. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryPartialUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val note = "May be incomplete: the app stopped with the radar still connected."

    private val restartNote = "The app restarted during this ride: the part before is not counted here."

    private fun record(partial: Boolean, runs: Int = 0, restarted: Boolean = false) = RideHistoryRecord(
        startedAtMs = 1_000L,
        endedAtMs = 1_801_000L,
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
        partial = partial,
        closePassesCounted = true,
        vehiclesPassed = 8,
        urgentWarnings = List(runs) {
            UrgentWarningEntry(atMs = 1_000L, slowPath = false, distanceBehindM = 9, closingKmh = 43, riderKmh = 0, onCall = false)
        },
        urgentWarningRuns = runs,
        restarted = restarted,
    )

    private fun show(rec: RideHistoryRecord) {
        composeRule.setContent { UiTheme { RideHistoryContent(records = listOf(rec), onBack = {}, onOpenAdvanced = {}) } }
    }

    @Test
    fun aPartialRideSaysItMayBeIncomplete() {
        show(record(partial = true))
        composeRule.onNodeWithText(note).assertExists()
    }

    @Test
    @Config(qualifiers = "es")
    fun aPartialRideSaysSoInSpanish() {
        show(record(partial = true))
        composeRule.onNodeWithText("Puede estar incompleta: la app se detuvo con el radar aún conectado.").assertExists()
    }

    @Test
    @Config(qualifiers = "pl")
    fun aPartialRideSaysSoInPolish() {
        show(record(partial = true))
        composeRule.onNodeWithText("Dane mogą być niepełne: aplikacja zatrzymała się, gdy radar był nadal połączony.").assertExists()
    }

    @Test
    fun aCompleteRideHasNoNote() {
        show(record(partial = false))
        composeRule.onAllNodesWithText("incomplete", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText(restartNote).assertCountEquals(0)
    }

    @Test
    fun aRestartedRideSaysThePartBeforeIsNotCounted() {
        show(record(partial = false, restarted = true))
        composeRule.onNodeWithText(restartNote).assert(!hasClickAction())
        composeRule.onAllNodesWithText(note).assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = "es")
    fun aRestartedRideSaysSoInSpanish() {
        show(record(partial = false, restarted = true))
        composeRule.onNodeWithText("La app se reinició durante esta ruta: la parte anterior no se cuenta aquí.").assertExists()
    }

    @Test
    @Config(qualifiers = "pl")
    fun aRestartedRideSaysSoInPolish() {
        show(record(partial = false, restarted = true))
        composeRule.onNodeWithText("Aplikacja uruchomiła się ponownie w trakcie tego przejazdu: wcześniejsza część nie jest tu liczona.")
            .assertExists()
    }

    @Test
    fun aRideWithNoRestartSaysNothingOfOne() {
        show(record(partial = true))
        composeRule.onAllNodesWithText("restarted", substring = true).assertCountEquals(0)
    }

    @Test
    fun theNoteIsPlainTextAndTheCardStaysUntappable() {
        show(record(partial = true))
        composeRule.onNodeWithText(note)
            .assert(!hasClickAction())
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        // The header's back button and the line above the rides that opens
        // Advanced.
        composeRule.onAllNodes(hasClickAction()).assertCountEquals(2)
    }

    @Test
    fun theNoteIsItsOwnNodeAndTheWarningsLineSaysWhatItDid() {
        show(record(partial = true, runs = 1))
        composeRule.onNodeWithText(note)
            .assert(!hasClickAction())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(androidx.compose.ui.text.AnnotatedString(note))))
        composeRule.onNode(hasClickAction() and hasContentDescription("warning", substring = true))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf("1${Char(0x00A0)}urgent warning"),
                ),
            )
    }

    @Test
    fun theNoteSitsUnderTheStatsAndAboveTheWarningsLine() {
        show(record(partial = true, runs = 1))
        val stats = composeRule.onNode(hasContentDescription("detected", substring = true)).fetchSemanticsNode()
        val text = composeRule.onNodeWithText(note).fetchSemanticsNode()
        val toggle = composeRule.onNode(hasClickAction() and hasContentDescription("warning", substring = true)).fetchSemanticsNode()
        val statsBottom = stats.positionInRoot.y + stats.size.height
        val noteBottom = text.positionInRoot.y + text.size.height
        assertTrue("stats end $statsBottom, note at ${text.positionInRoot.y}", text.positionInRoot.y >= statsBottom)
        assertTrue("note ends $noteBottom, line at ${toggle.positionInRoot.y}", toggle.positionInRoot.y >= noteBottom)
    }
}
