// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.accessibilityProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Alert distance, Visual distance and the low-battery threshold as TalkBack and
 * arrow keys move them: one step is one whole unit either way, so a step up and
 * a step down return to where they started.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class SettingsUnitSliderStepTest {

    @get:Rule val composeRule = createComposeRule()

    private val prefs = Prefs(ApplicationProvider.getApplicationContext<Application>())

    @Test
    fun alertDistanceStepsOneMetreBothWays() {
        prefs.alertMaxDistanceM = 20
        stepsBothWays("Alert distance", { prefs.alertMaxDistanceM }, 20) {
            SettingsRadarBody(rememberNavController(), prefs)
        }
    }

    /** Voice access and switch users set a value outright rather than stepping. */
    @Test
    fun alertDistanceTakesTheValueAScreenReaderSets() {
        prefs.alertMaxDistanceM = 20
        composeRule.setContent { UiTheme { SettingsRadarBody(rememberNavController(), prefs) } }
        val node = slider("Alert distance").fetchSemanticsNode()
        val provider = accessibilityProvider(node)
        val to = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 33f) }
        composeRule.runOnUiThread {
            provider.performAction(node.id, AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, to)
        }
        composeRule.waitForIdle()
        assertEquals(33, prefs.alertMaxDistanceM)
    }

    @Test
    fun visualDistanceStepsOneMetreBothWays() {
        prefs.visualMaxDistanceM = 50
        stepsBothWays("Visual distance", { prefs.visualMaxDistanceM }, 50) {
            SettingsOverlayBody(rememberNavController(), prefs)
        }
    }

    @Test
    fun theLowBatteryThresholdStepsOnePercentBothWays() {
        prefs.batteryLowThresholdPct = 20
        stepsBothWays("Low-battery threshold", { prefs.batteryLowThresholdPct }, 20) {
            SettingsOverlayBody(rememberNavController(), prefs)
        }
    }

    private fun stepsBothWays(title: String, stored: () -> Int, start: Int, screen: @Composable () -> Unit) {
        composeRule.setContent { UiTheme { screen() } }
        val seen = mutableListOf<Int>()
        fun note() {
            composeRule.waitForIdle()
            seen += stored()
        }
        talkBack(title, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        note()
        talkBack(title, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        note()
        press(title, Key.DirectionRight)
        note()
        press(title, Key.DirectionLeft)
        note()
        assertEquals(listOf(start + 1, start, start + 1, start), seen)
    }

    private fun slider(title: String) = composeRule
        .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and hasText(title))
        .performScrollTo()

    private fun talkBack(title: String, action: Int) {
        val node = slider(title).fetchSemanticsNode()
        val provider = accessibilityProvider(node)
        composeRule.runOnUiThread { provider.performAction(node.id, action, null) }
    }

    private fun press(title: String, key: Key) {
        slider(title).performSemanticsAction(SemanticsActions.RequestFocus)
        slider(title).performKeyInput { pressKey(key) }
    }
}
