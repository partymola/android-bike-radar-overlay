// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The caller owns the slider's value: the thumb shows what the caller holds. */
@RunWith(AndroidJUnit4::class)
class BrSliderTest {

    @get:Rule val compose = createComposeRule()

    private fun slider() = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))

    private fun rangeInfo() = slider().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]

    private fun thumb() = rangeInfo().current

    @Test
    fun theThumbFollowsAValueChangedFromOutside() {
        var value by mutableStateOf(2f)
        compose.setContent { UiTheme { BrSlider(value = value, valueRange = 0f..10f, onValueChange = { value = it }) } }
        assertEquals(2f, thumb(), 0.001f)
        value = 7f
        compose.waitForIdle()
        assertEquals(7f, thumb(), 0.001f)
    }

    @Test
    fun theThumbShowsTheValueTheCallerKept() {
        var value by mutableStateOf(2f)
        compose.setContent {
            UiTheme { BrSlider(value = value, valueRange = 0f..10f, onValueChange = { value = it.coerceAtMost(5f) }) }
        }
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(8f) }
        compose.waitForIdle()
        assertEquals(5f, thumb(), 0.001f)
    }

    @Test
    fun aMoveTheCallerRefusesLeavesTheThumbWhereItWas() {
        val asked = mutableListOf<Float>()
        compose.setContent { UiTheme { BrSlider(value = 2f, valueRange = 0f..10f, onValueChange = { asked += it }) } }
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(8f) }
        compose.waitForIdle()
        assertEquals(listOf(8f), asked)
        assertEquals(2f, thumb(), 0.001f)
    }

    /** Some callers store what they are handed unrounded, so the steps are the only snapping. */
    @Test
    fun aMoveIsSnappedToTheNearestStep() {
        val asked = mutableListOf<Float>()
        compose.setContent {
            UiTheme { BrSlider(value = 0f, valueRange = 0f..5f, steps = 4, onValueChange = { asked += it }) }
        }
        assertEquals(4, rangeInfo().steps)
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(2.4f) }
        compose.waitForIdle()
        assertEquals(2f, asked.single(), 0.001f)
    }

    @Test
    fun aRangeOrStepsChangedFromOutsideIsWhatTheSliderUses() {
        var range by mutableStateOf(0f..10f)
        var steps by mutableStateOf(0)
        compose.setContent { UiTheme { BrSlider(value = 5f, valueRange = range, steps = steps, onValueChange = {}) } }
        range = 0f..20f
        compose.waitForIdle()
        assertEquals(0f..20f, rangeInfo().range)
        steps = 3
        compose.waitForIdle()
        assertEquals(3, rangeInfo().steps)
        assertEquals(5f, thumb(), 0.001f)
    }

    @Test
    fun aDragCarriesTheThumbWithTheCallersValueAndFinishesOnce() {
        var value by mutableStateOf(0f)
        var finished = 0
        compose.setContent {
            UiTheme {
                BrSlider(
                    value = value,
                    valueRange = 0f..100f,
                    onValueChange = { value = it },
                    onValueChangeFinished = { finished++ },
                    modifier = Modifier.width(300.dp),
                )
            }
        }
        slider().performTouchInput { down(Offset(width * 0.1f, centerY)) }
        compose.waitForIdle()
        var last = value
        for (fraction in listOf(0.4f, 0.7f, 0.95f)) {
            slider().performTouchInput { moveTo(Offset(width * fraction, centerY)) }
            compose.waitForIdle()
            assertTrue("$value did not pass $last", value > last)
            assertEquals(value, thumb(), 0.001f)
            last = value
        }
        assertEquals(0, finished)
        slider().performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(1, finished)
    }
}
