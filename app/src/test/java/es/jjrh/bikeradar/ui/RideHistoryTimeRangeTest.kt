// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RideHistoryRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.TimeZone

/**
 * A ride row's time range at the largest font: it sits beside the day or moves
 * whole to the line under it, and on a row too narrow for it, breaks only after
 * the dash. Each test runs in UTC, so the fixed ride times read the same on
 * every machine.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryTimeRangeTest {

    @get:Rule val composeRule = createComposeRule()

    private val zone = TimeZone.getDefault()

    @Before fun inUtc() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    @After fun restoreZone() = TimeZone.setDefault(zone)

    private val morning = 1_780_733_520_000L

    private fun ride(dayOffset: Long, minutes: Long) = RideHistoryRecord(
        startedAtMs = morning + dayOffset * 86_400_000L,
        endedAtMs = morning + dayOffset * 86_400_000L + minutes * 60_000L,
        overtakes = 48,
        closePasses = 2,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        minLateralClearanceM = null,
        distanceKm = 12.4f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = 0.8f,
        tightestPassClosingKmh = null,
        vehiclesPassed = 23,
    )

    /** Each time range's lines, as laid out, without any zero-width break mark. */
    private fun timeRangeLines(): List<List<String>> {
        RuntimeEnvironment.setFontScale(2.0f)
        composeRule.setContent { RideHistoryContent(records = listOf(ride(4, 42), ride(1, 38)), onBack = {}) }
        return composeRule.onAllNodes(hasText("08:12", substring = true)).fetchSemanticsNodes().map { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()
            val text = layout.layoutInput.text.text
            (0 until layout.lineCount).map {
                text.substring(layout.getLineStart(it), layout.getLineEnd(it)).replace(Char(0x200B).toString(), "").trimEnd()
            }
        }
    }

    @Test
    @Config(qualifiers = "es-w360dp-h800dp-xxhdpi")
    fun inSpanishEachRangeStaysOnOneLine() {
        assertEquals(listOf(listOf("08:12-08:54"), listOf("08:12-08:50")), timeRangeLines())
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h800dp-xxhdpi")
    fun inPolishEachRangeStaysOnOneLine() {
        assertEquals(listOf(listOf("08:12-08:54"), listOf("08:12-08:50")), timeRangeLines())
    }

    @Test
    @Config(qualifiers = "pl-w280dp-h800dp-xxhdpi")
    fun aRangeWiderThanTheRowBreaksOnlyAfterTheDash() {
        assertEquals(listOf(listOf("08:12-", "08:54"), listOf("08:12-", "08:50")), timeRangeLines())
    }
}
