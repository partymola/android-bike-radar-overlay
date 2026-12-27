// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.accessibilityProvider
import es.jjrh.bikeradar.testutil.nodeInfo
import es.jjrh.bikeradar.testutil.spokenParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val TITLE = "End a ride after the radar has been off for"

/** The ride-end slider on the shipped Advanced screen. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class SettingsRideEndSliderTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    private fun show() {
        composeRule.setContent { UiTheme { SettingsAdvancedBody(rememberNavController(), prefs) } }
        composeRule.waitForIdle()
    }

    private fun matcher(title: String = TITLE) = hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)

    private fun slider() = composeRule.onNode(matcher())

    private fun value(): String = slider().fetchSemanticsNode().config[SemanticsProperties.StateDescription]

    private fun moveTo(position: Float) {
        slider().performSemanticsAction(SemanticsActions.SetProgress) { it(position) }
        composeRule.waitForIdle()
    }

    private fun dragToTheFarEndAndHold() {
        slider().performTouchInput { down(Offset(width * 0.1f, centerY)) }
        composeRule.waitForIdle()
        for (fraction in listOf(0.5f, 0.95f)) {
            slider().performTouchInput { moveTo(Offset(width * fraction, centerY)) }
            composeRule.waitForIdle()
        }
    }

    @Test
    fun itOpensOnTheStoredValue() {
        prefs.rideEndAfterMinutes = 10
        show()
        assertEquals("10\u00A0min", value())
        val info = slider().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(2f, info.current, 0.001f)
    }

    @Test
    fun itHasFourEvenlySpacedStops() {
        show()
        val info = slider().fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f, info.range.start, 0.001f)
        assertEquals(3f, info.range.endInclusive, 0.001f)
        assertEquals(2, info.steps)
    }

    @Test
    fun eachStopStoresItsOwnValue() {
        show()
        listOf(1f to 5, 2f to 10, 3f to 15, 0f to 3).forEach { (position, minutes) ->
            moveTo(position)
            assertEquals(minutes, Prefs(app).rideEndAfterMinutes)
            assertEquals("$minutes\u00A0min", value())
        }
    }

    @Test
    fun aPositionBetweenStopsLandsOnOne() {
        show()
        moveTo(1.4f)
        assertEquals("5\u00A0min", value())
        assertEquals(5, Prefs(app).rideEndAfterMinutes)
        moveTo(1.6f)
        assertEquals("10\u00A0min", value())
        assertEquals(10, Prefs(app).rideEndAfterMinutes)
    }

    @Test
    fun itStoresOnlyWhenTheDragEnds() {
        prefs.rideEndAfterMinutes = 5
        show()
        dragToTheFarEndAndHold()
        assertEquals("15\u00A0min", value())
        assertEquals(5, Prefs(app).rideEndAfterMinutes)
        slider().performTouchInput { up() }
        composeRule.waitForIdle()
        assertEquals(15, Prefs(app).rideEndAfterMinutes)
    }

    @Test
    fun aScreenReaderHearsTitleAndValueAndStepsFromFiveToTen() {
        prefs.rideEndAfterMinutes = 5
        show()
        val node = composeRule.onNode(matcher(), useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(listOf(TITLE), spokenParts(node))
        assertEquals("5\u00A0min", nodeInfo(node).stateDescription.toString())

        val provider = accessibilityProvider(node)
        var handled = false
        composeRule.runOnUiThread { handled = provider.performAction(node.id, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) }
        composeRule.waitForIdle()

        assertTrue(handled)
        assertEquals("10\u00A0min", nodeInfo(node).stateDescription.toString())
        assertEquals(10, Prefs(app).rideEndAfterMinutes)
    }

    @Test
    fun itIsTheFirstControlOnTheScreen() {
        show()
        val titles = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            .fetchSemanticsNodes()
            .sortedBy { it.positionInRoot.y }
            .map { node -> node.config[SemanticsProperties.Text].joinToString { it.text } }
        assertEquals(listOf(TITLE, "Count as parked after", "Parked reconnect interval"), titles)
    }

    @Test
    fun itsTextsInEnglish() {
        assertTexts(
            TITLE,
            "When the radar has been off or out of reach this long, the ride is saved, and what you ride next is a new one. " +
                "Choose longer if you want a ride with stops to stay one ride. " +
                "The ride summary, and the ride sent to Home Assistant if you use it, wait this long too.",
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun itsTextsInSpanish() {
        assertTexts(
            "Terminar la ruta cuando el radar lleve apagado",
            "Cuando el radar lleva este tiempo apagado o fuera de alcance, la ruta se guarda, y lo que recorras después es una ruta nueva. " +
                "Elige más tiempo si quieres que una ruta con paradas siga siendo una sola. " +
                "El resumen, y la ruta que se envía a Home Assistant si lo usas, esperan también este tiempo.",
        )
    }

    @Test
    @Config(qualifiers = "+pl")
    fun itsTextsInPolish() {
        assertTexts(
            "Zakończ przejazd, gdy radar jest wyłączony przez",
            "Gdy radar jest wyłączony lub poza zasięgiem przez tyle czasu, przejazd zostaje zapisany, a dalsza jazda to nowy przejazd. " +
                "Wybierz dłuższy czas, jeśli przejazd z postojami ma pozostać jednym przejazdem. " +
                "Podsumowanie oraz przejazd wysyłany do Home Assistant, jeśli z niego korzystasz, też czekają tyle samo.",
        )
    }

    private fun assertTexts(title: String, helper: String) {
        show()
        composeRule.onNode(matcher(title)).assertExists()
        composeRule.onNodeWithText(helper).assertExists()
    }
}
