// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.ClosePassStateBus
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarOverlayView
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.ReconnectBanner
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.shadows.ShadowSettings

/** The live demo on the shipped Overlay screen: when it runs, where its strip
 *  sits, what the strip is given and what it never touches. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w393dp-h873dp-440dpi")
class SettingsOverlayDemoTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stored get() = app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        stored.edit().clear().apply()
        prefs = Prefs(app)
        RadarStateBus.clear()
        ReconnectBanner.clear()
        ShadowSettings.setCanDrawOverlays(true)
    }

    @After
    fun tearDown() = RadarStateBus.clear()

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsOverlayBody(rememberNavController(), prefs) }
        }
        composeRule.waitForIdle()
    }

    private fun pill() = composeRule.onNodeWithContentDescription("Live demo with example traffic")

    private fun tapPill() {
        pill().performClick()
        composeRule.waitForIdle()
    }

    private fun assertNoPill() = assertEquals(
        0,
        composeRule.onAllNodes(hasContentDescription("Live demo with example traffic")).fetchSemanticsNodes().size,
    )

    private fun strips(view: View = composeRule.activity.window.decorView): List<RadarOverlayView> = when (view) {
        is RadarOverlayView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { strips(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun strip() = strips().single()

    private fun leftOf(view: View): Int = IntArray(2).also { view.getLocationInWindow(it) }[0]

    private fun pass(ms: Long) {
        composeRule.mainClock.advanceTimeBy(ms)
        composeRule.waitForIdle()
    }

    private fun publish(source: DataSource) {
        composeRule.runOnIdle { RadarStateBus.publish(RadarState(source = source, timestamp = 100L)) }
        composeRule.waitForIdle()
    }

    private fun clearBus() {
        composeRule.runOnIdle { RadarStateBus.clear() }
        composeRule.waitForIdle()
    }

    private fun tap(label: String) {
        composeRule.onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()
    }

    private fun move(title: String, to: Float) {
        composeRule.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(to) }
        composeRule.waitForIdle()
    }

    @Test
    fun itStartsOnAsASwitchWithItsStripUp() {
        showScreen()
        pill().assertIsOn()
        assertEquals(Role.Switch, pill().fetchSemanticsNode().config[SemanticsProperties.Role])
        assertEquals(1, strips().size)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, strip().importantForAccessibility)
    }

    @Test
    fun tappingThePillTakesTheStripAwayAndBringsItBackStoringNothing() {
        showScreen()
        val before = stored.all.toMap()
        tapPill()
        pill().assertIsOff()
        assertEquals(0, strips().size)
        tapPill()
        pill().assertIsOn()
        assertEquals(1, strips().size)
        assertEquals(before, stored.all.toMap())
    }

    @Test
    fun itStaysOffWhenThePageIsRecreated() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { UiTheme { SettingsOverlayBody(rememberNavController(), prefs) } }
        tapPill()
        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        pill().assertIsOff()
    }

    @Test
    fun theExampleNeverLeavesThePage() {
        var written = 0
        val listener = ShadowAudioTrack.OnAudioDataWrittenListener { _, _, _ -> written++ }
        ShadowAudioTrack.addAudioDataListener(listener)
        val bus = RadarStateBus.state.value
        val closePasses = ClosePassStateBus.sessionCount.value
        showScreen()
        val seen = mutableSetOf<RadarState>()
        repeat(100) {
            pass(200L)
            seen += strip().shownState
            assertSame(bus, RadarStateBus.state.value)
        }
        assertTrue("the example moved", seen.size > 20)
        assertEquals(closePasses, ClosePassStateBus.sessionCount.value)
        assertEquals(0, written)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun aStreamingRadarHidesThePillAndTheExample() {
        showScreen()
        publish(DataSource.V2)
        assertNoPill()
        assertEquals(0, strips().size)
    }

    @Test
    fun afterTheRadarGoesTheExampleStaysOffUntilTapped() {
        publishBeforeShowing(DataSource.V2)
        showScreen()
        assertNoPill()
        clearBus()
        pill().assertIsOff()
        assertEquals(0, strips().size)
        tapPill()
        assertEquals(1, strips().size)
    }

    private fun publishBeforeShowing(source: DataSource) {
        RadarStateBus.publish(RadarState(source = source, timestamp = 100L))
    }

    @Test
    fun aRadarThatCameAndWentWhileThePageWasHiddenStillLeavesItOff() {
        showScreen()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = 100L))
        shadowOf(android.os.Looper.getMainLooper()).idle()
        composeRule.mainClock.advanceTimeBy(500L)
        RadarStateBus.clear()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        pill().assertIsOff()
    }

    @Test
    fun itMovesOnlyWhileThePageIsOnScreen() {
        showScreen()
        val view = strip()
        val first = view.shownState
        pass(1_000L)
        assertNotEquals(first, view.shownState)

        // A hidden page redraws nothing, so the example's time is read once
        // the page is back.
        val left = view.shownState
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeRule.mainClock.advanceTimeBy(3_000L)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertEquals(left, view.shownState)
    }

    @Test
    fun withAndroidsAnimationsOffItIsAStillPicture() {
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        showScreen()
        val first = strip().shownState
        assertFalse(first.isClear)
        pass(3_000L)
        assertEquals(first, strip().shownState)
    }

    @Test
    fun theStripSitsAtTheRidersSideAtTheRidesWidth() {
        showScreen()
        val screen = composeRule.activity.window.decorView.width
        // 130, 80 and 48 dp at 2.75.
        assertEquals(357, strip().width)
        assertEquals(screen - 357f, leftOf(strip()).toFloat(), 1f)
        tap("Left")
        assertEquals(0, leftOf(strip()))
        tap("Narrow")
        assertEquals(220, strip().width)
        tap("Right")
        assertEquals(screen - 220f, leftOf(strip()).toFloat(), 1f)
    }

    @Test
    fun aDistanceOnlyRadarGetsItsOwnTrafficAndWidth() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        prefs.overlayNarrow = true
        showScreen()
        assertEquals(DataSource.V1, strip().shownState.source)
        assertEquals(132, strip().width)
    }

    @Test
    fun theStripTakesEachSettingAsItChanges() {
        showScreen()
        // The window a ride draws in is capped at 0.8 under Robolectric.
        assertEquals(0.8f, strip().alpha, 0.001f)
        move("Overlay dimmer", 0.5f)
        assertEquals(0.4f, strip().alpha, 0.001f)
        move("Overlay height", 80f)
        assertEquals(80, strip().heightPercentSetting)
        assertEquals(true, strip().fadeChoiceSetting)
        tap("Solid")
        assertEquals(false, strip().fadeChoiceSetting)
    }

    private fun drawn(): Bitmap {
        val view = strip()
        val picture = createBitmap(view.width, view.height)
        composeRule.runOnUiThread { view.draw(Canvas(picture)) }
        return picture
    }

    /** The example as a still picture, so that only a setting can change it. */
    private fun holdStill() = Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)

    @Test
    fun theStripRedrawsForTheVisualDistance() {
        holdStill()
        showScreen()
        val before = drawn()
        move("Visual distance", 30f)
        assertFalse(before.sameAs(drawn()))
    }

    @Test
    fun theStripRedrawsForAdaptiveColours() {
        holdStill()
        showScreen()
        val before = drawn()
        composeRule.onNode(hasText("Adaptive alert colours") and isToggleable()).performScrollTo().performClick()
        composeRule.waitForIdle()
        assertFalse(before.sameAs(drawn()))
    }

    /** The page opened, then opened afresh after [change] to what is stored. */
    private fun assertANewVisitDrawsItDifferently(change: () -> Unit) {
        holdStill()
        var visit by mutableIntStateOf(0)
        composeRule.setContent {
            key(visit) { UiTheme { SettingsOverlayBody(rememberNavController(), prefs) } }
        }
        composeRule.waitForIdle()
        val first = drawn()
        composeRule.runOnIdle { visit++ }
        composeRule.waitForIdle()
        assertTrue("a second visit alone changes nothing", first.sameAs(drawn()))
        change()
        composeRule.runOnIdle { visit++ }
        composeRule.waitForIdle()
        assertFalse(first.sameAs(drawn()))
    }

    @Test
    fun theStripTakesTheRidersAlertDistance() = assertANewVisitDrawsItDifferently { prefs.alertMaxDistanceM = 35 }

    @Test
    fun theStripTakesPredictedPaths() = assertANewVisitDrawsItDifferently { prefs.precogEnabled = true }

    @Test
    fun theBatteryMarkShowsOnceTheRiderTapsACard() {
        showScreen()
        assertEquals(emptySet<String>(), strip().markedBatterySlugs)
        tap("Dot")
        assertEquals(1, strip().markedBatterySlugs.size)
    }

    /** Every node with words or an action, checked against the strip's columns. */
    private fun assertNothingUnderTheStrip() {
        val from = leftOf(strip()).toFloat()
        val to = from + strip().width
        val nodes = composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) or
                SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick) or
                SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress),
        ).fetchSemanticsNodes()
        assertTrue(nodes.size > 10)
        nodes.forEach {
            // Unclipped: a node scrolled out of view has empty bounds.
            val left = it.positionInRoot.x
            val right = left + it.size.width
            assertTrue("under the strip: ${it.config}", right <= from + 0.5f || left >= to - 0.5f)
        }
    }

    @Test
    fun noTextOrControlIsUnderTheStripOnEitherSide() {
        showScreen()
        assertNothingUnderTheStrip()
        tap("Letter")
        assertNothingUnderTheStrip()
        tap("Left")
        assertNothingUnderTheStrip()
    }

    @Test
    fun thePillStaysInViewAsThePageScrolls() {
        showScreen()
        val before = pill().fetchSemanticsNode().positionInRoot
        composeRule.onNodeWithText("Low-battery mark").performScrollTo()
        composeRule.waitForIdle()
        assertEquals(before, pill().fetchSemanticsNode().positionInRoot)
    }

    private fun titleBottom() = composeRule.onNodeWithText("Overlay").fetchSemanticsNode().boundsInRoot.bottom

    @Test
    fun thePillSitsBesideTheTitleWhereBothFit() {
        showScreen()
        assertTrue(pill().fetchSemanticsNode().boundsInRoot.top < titleBottom())
    }

    @Test
    @Config(qualifiers = "w330dp-h873dp-440dpi")
    fun thePillGoesUnderTheTitleWhereTheyDoNot() {
        showScreen()
        assertTrue(pill().fetchSemanticsNode().boundsInRoot.top >= titleBottom())
    }

    @Test
    @Config(qualifiers = "w330dp-h873dp-440dpi")
    fun itStartsOnWith200DpLeftBesideTheStrip() {
        showScreen()
        pill().assertIsOn()
    }

    @Test
    @Config(qualifiers = "w329dp-h873dp-440dpi")
    fun theExamplesClockDoesNotRunWhileNoStripIsShown() {
        showScreen()
        pass(3_000L)
        tapPill()
        assertEquals(overlayDemoState(0L, false), strip().shownState)
    }

    @Test
    @Config(qualifiers = "es-w448dp-h873dp-xxhdpi")
    fun besideTheTitleThePillKeeps8DpClearOfIt() {
        showScreen()
        val title = composeRule.onNodeWithText("Barra lateral").fetchSemanticsNode().boundsInRoot
        val pill = composeRule.onNodeWithContentDescription("Demo animada con tráfico de ejemplo")
            .fetchSemanticsNode().boundsInRoot
        // 8 dp at 3 pixels each.
        assertTrue("title to ${title.right}, pill from ${pill.left}", pill.top >= title.bottom || pill.left - title.right >= 24f)
    }

    @Test
    @Config(qualifiers = "w329dp-h873dp-440dpi")
    fun itStartsOffWithLessLeft() {
        showScreen()
        pill().assertIsOff()
        assertEquals(0, strips().size)
        tapPill()
        assertEquals(1, strips().size)
    }

    /** Every line of every text on the page ends between words. */
    private fun assertNoWordIsBroken() {
        val nodes = composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
            useUnmergedTree = true,
        ).fetchSemanticsNodes()
        assertTrue(nodes.size > 10)
        nodes.forEach { node ->
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
            val layout = layouts.first()
            val text = layout.layoutInput.text.text
            (0 until layout.lineCount - 1).forEach { line ->
                val end = layout.getLineEnd(line)
                assertTrue("broken in \"$text\"", text[end - 1].isWhitespace() || text[end - 1] in "-/")
            }
        }
    }

    private fun turnOnAtTheLargestText() {
        RuntimeEnvironment.setFontScale(2f)
        composeRule.setContent { UiTheme { SettingsOverlayBody(rememberNavController(), prefs) } }
        composeRule.waitForIdle()
        composeRule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))[0].performClick()
        composeRule.waitForIdle()
        assertEquals(1, strips().size)
    }

    @Test
    @Config(qualifiers = "es-w393dp-h873dp-440dpi")
    fun besideTheStripAtTheLargestTextNoSpanishWordIsBroken() {
        turnOnAtTheLargestText()
        assertNoWordIsBroken()
    }

    @Test
    @Config(qualifiers = "pl-w393dp-h873dp-440dpi")
    fun besideTheStripAtTheLargestTextNoPolishWordIsBroken() {
        turnOnAtTheLargestText()
        assertNoWordIsBroken()
    }

    @Test
    fun itStartsOffWhereLargeTextLeavesTooLittleRoom() {
        // 263 dp left, under 200 once divided by 1.5.
        RuntimeEnvironment.setFontScale(1.5f)
        showScreen()
        pill().assertIsOff()
    }
}
