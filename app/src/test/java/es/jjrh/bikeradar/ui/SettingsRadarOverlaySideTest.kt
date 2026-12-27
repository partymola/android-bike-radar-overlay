// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The pairs of cards on the shipped Overlay screen: screen side, width and the
 * low-battery mark, and the order everything comes in. The goldens render the
 * content leaf with empty lambdas, so none of the wiring shows there.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w393dp-h873dp-440dpi")
class SettingsRadarOverlaySideTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stored get() = app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)
    private lateinit var prefs: Prefs

    private val isRadio = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    private val isGroup = SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)

    @Before
    fun setUp() {
        stored.edit().clear().apply()
        prefs = Prefs(app)
        RadarStateBus.clear()
    }

    @After
    fun tearDown() = RadarStateBus.clear()

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsOverlayBody(rememberNavController(), prefs) }
        }
    }

    private fun card(label: String) = composeRule.onNode(isRadio and hasText(label)).performScrollTo()

    private fun tap(label: String) {
        card(label).performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun aTapOnTheCardAlreadyChosenStoresNothing() {
        showScreen()
        composeRule.waitForIdle()
        val before = stored.all.toMap()
        listOf("Right", "Wide", "Faded", "Dot").forEach { tap(it) }
        assertEquals(before, stored.all.toMap())
    }

    @Test
    fun theSideCardsReachPrefsBothWays() {
        showScreen()
        card("Right").assertIsSelected()
        tap("Left")
        assertTrue(Prefs(app).overlayOnLeft)
        card("Left").assertIsSelected()
        card("Right").assertIsNotSelected()
        tap("Right")
        assertFalse(Prefs(app).overlayOnLeft)
    }

    @Test
    fun theWidthCardsReachPrefsBothWays() {
        showScreen()
        card("Wide").assertIsSelected()
        tap("Narrow")
        assertTrue(Prefs(app).overlayNarrow)
        card("Narrow").assertIsSelected()
        tap("Wide")
        assertFalse(Prefs(app).overlayNarrow)
    }

    @Test
    fun theBatteryMarkCardsReachPrefsBothWays() {
        showScreen()
        card("Dot").assertIsSelected()
        tap("Letter")
        assertTrue(Prefs(app).batteryShowLabels)
        card("Letter").assertIsSelected()
        tap("Dot")
        assertFalse(Prefs(app).batteryShowLabels)
    }

    @Test
    fun theCardsOpenOnTheStoredChoices() {
        prefs.overlayOnLeft = true
        prefs.overlayNarrow = true
        prefs.batteryShowLabels = true
        showScreen()
        card("Left").assertIsSelected()
        card("Narrow").assertIsSelected()
        card("Letter").assertIsSelected()
    }

    @Test
    fun eachPairIsAGroupOfTwoRadiosAtLeast48DpTall() {
        showScreen()
        val radios = composeRule.onAllNodes(isRadio).fetchSemanticsNodes()
        val byGroup = radios.groupBy { it.parent?.id }.values.map { pair ->
            pair.map { node -> node.config.getOrNull(SemanticsProperties.Text)!!.joinToString { it.text } }
        }
        assertEquals(
            listOf(listOf("Left", "Right"), listOf("Wide", "Narrow"), listOf("Faded", "Solid"), listOf("Dot", "Letter")),
            byGroup,
        )
        assertEquals(4, composeRule.onAllNodes(isGroup).fetchSemanticsNodes().size)
        listOf("Left", "Right", "Wide", "Narrow", "Faded", "Solid", "Dot", "Letter").forEach {
            card(it).assertHeightIsAtLeast(48.dp)
        }
    }

    private fun pair(width: Dp) {
        composeRule.setContent {
            UiTheme {
                Box(Modifier.width(width)) {
                    SettingsChoicePair("Lado", "Izquierda", "Derecha", firstChosen = true, onChoose = {})
                }
            }
        }
    }

    private fun bounds(label: String) = composeRule.onNode(isRadio and hasText(label)).fetchSemanticsNode().boundsInRoot

    @Test
    fun cardsWithRoomStandSideBySide() {
        pair(360.dp)
        assertEquals(bounds("Izquierda").top, bounds("Derecha").top, 0.5f)
    }

    @Test
    fun cardsStandOneAboveTheOtherWhereALabelDoesNotFit() {
        pair(200.dp)
        assertTrue(bounds("Derecha").top > bounds("Izquierda").bottom)
    }

    @Test
    fun theSettingsComeInTheAgreedOrder() {
        showScreen()
        val titles = listOf(
            "Screen side",
            "Width",
            "Distant vehicles",
            "Visual distance",
            "Overlay height",
            "Overlay dimmer",
            "Adaptive alert colours",
            "Keep the drop warning on screen",
            "Low-battery threshold",
            "Low-battery mark",
        )
        val tops = titles.map { composeRule.onNodeWithText(it).fetchSemanticsNode().positionInRoot.y }
        assertEquals(tops.sorted(), tops)
    }

    @Test
    fun theWidthLineSaysWhatNarrowCostsOnThisRadar() {
        showScreen()
        composeRule.onNodeWithText("With Narrow it is harder to see how far to your side a vehicle is.").assertExists()
        composeRule.runOnIdle { RadarStateBus.publish(RadarState(source = DataSource.V1, timestamp = 100L)) }
        composeRule.onNodeWithText(
            "Your radar doesn't report which side a vehicle is on. " +
                "Narrow drops the alert distance figure and can draw vehicles slimmer.",
        ).assertExists()
    }
}
