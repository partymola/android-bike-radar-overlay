// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.OverlayHost
import es.jjrh.bikeradar.RadarLinkVisualDecider.LinkVisual
import es.jjrh.bikeradar.RadarOverlayView
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.ReconnectBanner
import es.jjrh.bikeradar.StripDrift
import es.jjrh.bikeradar.data.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSettings

/**
 * The room the Overlay screen keeps for the windows a ride draws over it, the
 * strip and the dead-radar banner, and the card that asks for the permission
 * they need. At 440 dpi a 130 dp window is 357 px wide.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w393dp-h873dp-440dpi")
class SettingsOverlayRoomTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    /** The service's banner over a window that always takes it, so the page
     *  is told it is up whatever Android would draw. */
    private val serviceBanner = ReconnectBanner(
        object : OverlayHost {
            override fun createView() = RadarOverlayView(app)
            override fun canDrawOverlays() = true
            override fun setRangeOnly(rangeOnly: Boolean) = Unit
            override fun attach(view: RadarOverlayView): Throwable? = null
            override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
            override fun detach(view: RadarOverlayView) = Unit
            override fun onConfigurationChanged() = Unit
        },
        radarStreaming = { false },
        clog = {},
        journal = {},
        drift = { StripDrift.NONE },
    )

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
        RadarStateBus.clear()
        serviceBanner.remove()
        ShadowSettings.setCanDrawOverlays(true)
    }

    @After
    fun tearDown() {
        RadarStateBus.clear()
        serviceBanner.remove()
    }

    private fun showScreen() {
        composeRule.setContent {
            UiTheme { SettingsOverlayBody(rememberNavController(), prefs) }
        }
        composeRule.waitForIdle()
    }

    private fun connect() {
        composeRule.runOnIdle { RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = 100L)) }
        composeRule.waitForIdle()
    }

    private fun banner(up: Boolean) {
        composeRule.runOnIdle {
            if (up) serviceBanner.show(LinkVisual.RECONNECTING_PLAIN) else serviceBanner.remove()
        }
        composeRule.waitForIdle()
    }

    private fun strips(view: View = composeRule.activity.window.decorView): List<RadarOverlayView> = when (view) {
        is RadarOverlayView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { strips(view.getChildAt(it)) }
        else -> emptyList()
    }

    private val screenWidth get() = composeRule.activity.window.decorView.width.toFloat()

    /** The columns the page's words and controls span. */
    private fun used(): Pair<Float, Float> {
        val bounds = composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) or
                SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick),
        ).fetchSemanticsNodes()
        // Unclipped: a node scrolled out of view has empty bounds.
        return bounds.minOf { it.positionInRoot.x } to bounds.maxOf { it.positionInRoot.x + it.size.width }
    }

    private fun assertFreeOnTheRight(px: Float) {
        val right = used().second
        assertTrue("used to $right", right <= screenWidth - px + 0.5f)
        // And no more than the page's own margin beyond it.
        assertTrue("used to $right", right > screenWidth - px - 60f)
    }

    private fun assertFreeOnTheLeft(px: Float) {
        val left = used().first
        assertTrue("used from $left", left >= px - 0.5f)
        assertTrue("used from $left", left < px + 60f)
    }

    private fun assertNothingKept() = assertTrue("used to ${used().second}", used().second > screenWidth - 60f)

    private fun assertNoPill() = assertEquals(
        0,
        composeRule.onAllNodes(hasContentDescription("Live demo with example traffic")).fetchSemanticsNodes().size,
    )

    @Test
    fun aConnectedRadarsStripHasItsRoomKept() {
        showScreen()
        connect()
        assertEquals(0, strips().size)
        assertFreeOnTheRight(357f)
    }

    @Test
    fun theRoomIsOnTheStripsSide() {
        prefs.overlayOnLeft = true
        showScreen()
        connect()
        assertFreeOnTheLeft(357f)
    }

    @Test
    fun noRoomIsKeptForAStripThatCannotShow() {
        ShadowSettings.setCanDrawOverlays(false)
        showScreen()
        connect()
        assertNothingKept()
    }

    @Test
    fun aBannerAndroidHidKeepsNeitherItsRoomNorTheExamplesPlace() {
        ShadowSettings.setCanDrawOverlays(false)
        showScreen()
        banner(true)
        assertEquals(1, strips().size)
        composeRule.onNode(hasContentDescription("Live demo with example traffic")).assertExists()
    }

    private fun firstCardTop() = composeRule.onNodeWithText("Screen side").fetchSemanticsNode().positionInRoot.y

    private fun assertNothingMovesUpAsARadarConnects() {
        showScreen()
        val before = firstCardTop()
        connect()
        assertNoPill()
        assertEquals(before, firstCardTop(), 0.5f)
    }

    @Test
    fun theTitleRowKeepsItsHeightWhenThePillGoes() = assertNothingMovesUpAsARadarConnects()

    @Test
    @Config(qualifiers = "w330dp-h873dp-440dpi")
    fun theTitleRowKeepsItsHeightWhenThePillBelowItGoes() = assertNothingMovesUpAsARadarConnects()

    @Test
    @Config(qualifiers = "w329dp-h873dp-440dpi")
    fun noRoomIsKeptOnAPageTooNarrowForIt() {
        showScreen()
        connect()
        assertNothingKept()
    }

    @Test
    fun theDroppedRadarBannerTakesTheExamplesPlaceAndKeeps130Dp() {
        prefs.overlayNarrow = true
        showScreen()
        banner(true)
        assertEquals(0, strips().size)
        assertNoPill()
        assertFreeOnTheRight(357f)

        banner(false)
        assertEquals(1, strips().size)
    }

    /** A cutout [leftPx] wide at the screen's left, [rightPx] at its right. */
    private fun cutout(leftPx: Int = 0, rightPx: Int = 0) {
        composeRule.runOnUiThread {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(leftPx, 0, rightPx, 0))
                .build()
            ViewCompat.dispatchApplyWindowInsets(composeView(composeRule.activity.window.decorView)!!.getChildAt(0), insets)
        }
        composeRule.waitForIdle()
    }

    private fun exampleLeft() = IntArray(2).also { strips().single().getLocationInWindow(it) }[0]

    @Test
    fun theDisplayCutoutOnTheStripsSideIsAddedToTheRoom() {
        showScreen()
        connect()
        cutout(rightPx = 100)
        assertFreeOnTheRight(457f)
    }

    @Test
    fun aCutoutOnTheLeftIsAddedToTheRoomOfAStripOnTheLeft() {
        prefs.overlayOnLeft = true
        showScreen()
        connect()
        cutout(leftPx = 100)
        assertFreeOnTheLeft(457f)
    }

    @Test
    fun theExampleSitsClearOfACutoutOnTheRight() {
        showScreen()
        cutout(rightPx = 100)
        assertEquals(screenWidth - 457f, exampleLeft().toFloat(), 1f)
        assertFreeOnTheRight(457f)
    }

    @Test
    fun theExampleSitsClearOfACutoutOnTheLeft() {
        prefs.overlayOnLeft = true
        showScreen()
        cutout(leftPx = 100)
        assertEquals(100, exampleLeft())
        assertFreeOnTheLeft(457f)
    }

    @Test
    fun theDroppedRadarBannersRoomTakesTheCutoutToo() {
        showScreen()
        banner(true)
        cutout(rightPx = 100)
        assertFreeOnTheRight(457f)
    }

    private fun composeView(view: View): ComposeView? = view as? ComposeView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { composeView(group.getChildAt(it)) } }

    private val cardTitle = "The overlay can't show yet"

    private fun cardCount() = composeRule.onAllNodes(hasText(cardTitle)).fetchSemanticsNodes().size

    @Test
    fun withoutThePermissionACardAsksForItAndTheExampleStillRuns() {
        ShadowSettings.setCanDrawOverlays(false)
        showScreen()
        composeRule.onNodeWithText("Allow Bike Radar to display over other apps. Alerts still sound without it.")
            .assertExists()
        assertEquals(1, strips().size)
        assertNull(shadowOf(app).nextStartedActivity)

        composeRule.onNodeWithText(cardTitle).performClick()
        composeRule.waitForIdle()
        val started = shadowOf(app).nextStartedActivity
        assertEquals("android.settings.action.MANAGE_OVERLAY_PERMISSION", started.action)
        assertEquals("package:es.jjrh.bikeradar", started.dataString)
    }

    @Test
    fun thePermissionIsReadAgainOnResume() {
        ShadowSettings.setCanDrawOverlays(false)
        showScreen()
        assertEquals(1, cardCount())
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ShadowSettings.setCanDrawOverlays(true)
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertEquals(0, cardCount())
    }

    @Test
    fun withThePermissionThereIsNoCard() {
        showScreen()
        assertEquals(0, cardCount())
    }
}
