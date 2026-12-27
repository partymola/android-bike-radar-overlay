// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.activity.BackEventCompat
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.MainActivity
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real activity, its graph and its screens, with the graph's own fades:
 * the second tap of a double tap lands as one screen fades out and the next
 * fades in, and must act on neither. Each test reads where the rider landed and
 * every screen a system back passes through after it.
 */
abstract class LeaveOnceHarness(setUp: Prefs.() -> Unit, config: ComposeUiTestConfig? = null) {

    protected val app: Application = ApplicationProvider.getApplicationContext()

    // An init block, not @Before: the rule launches the activity before @Before runs.
    init {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        Prefs(app).setUp()
    }

    @After
    fun restore() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @get:Rule val compose = if (config == null) createAndroidComposeRule<MainActivity>() else createAndroidComposeRule<MainActivity>(config)

    protected fun control(text: String) = compose.onNode(hasText(text) and hasClickAction())

    /** A rider's pause, past any transition and the double-tap timeout. */
    @Before
    fun pause() {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    /** A tap on [text], then a pause. */
    protected fun tap(text: String, scroll: Boolean = true) {
        val node = control(text)
        if (scroll) node.performScrollTo()
        node.performClick()
        pause()
    }

    protected fun back() = compose.onNodeWithContentDescription("Back")

    /** Two taps on the middle of [target], the second [gapMs] after the first, on whatever is there then. */
    protected fun doubleTap(target: SemanticsNodeInteraction, gapMs: Long = 100) {
        val spot = target.fetchSemanticsNode().boundsInRoot.center
        compose.mainClock.autoAdvance = false
        repeat(2) {
            if (it == 1) compose.mainClock.advanceTimeBy(gapMs)
            compose.onRoot().performTouchInput {
                down(spot)
                up()
            }
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    private fun shown(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    protected val homesSettings = hasText("Settings") and hasClickAction()

    /** A tap on [text], then the most copies of [matcher] on screen at once, frame by frame, until it settles. */
    protected fun mostAtOnceAfterTapping(text: String, matcher: SemanticsMatcher): Int {
        compose.mainClock.autoAdvance = false
        control(text).performClick()
        var most = 0
        repeat(60) {
            compose.mainClock.advanceTimeByFrame()
            most = maxOf(most, compose.onAllNodes(matcher).fetchSemanticsNodes().size)
        }
        compose.mainClock.autoAdvance = true
        pause()
        return most
    }

    /** The screen on show: a Settings screen by its header title, the rest by a line only they carry. */
    protected fun screen(): String {
        val titles = compose.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().mapNotNull { arrow ->
            arrow.parent?.children?.firstNotNullOfOrNull { node ->
                val row = arrow.boundsInRoot
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString()
                    ?.takeIf { node.id != arrow.id && node.boundsInRoot.center.y in row.top..row.bottom }
            }
        }
        return when {
            shown(hasText("I understand")) -> "notice"
            shown(hasText("BEFORE YOUR FIRST RIDE")) -> "setup"
            shown(hasText("Play a test sound")) -> "alert volume"
            shown(hasText("What you'll hear")) -> "sound demo"
            titles.isNotEmpty() -> titles.joinToString(" + ")
            shown(homesSettings) -> "home"
            else -> "blank"
        }
    }

    /** Where the rider is, then each screen system back shows until nothing is left to go back to. */
    protected fun trail(): List<String> {
        val seen = mutableListOf(screen())
        val dispatcher = compose.activity.onBackPressedDispatcher
        repeat(6) {
            if (!compose.runOnUiThread { dispatcher.hasEnabledCallbacks() }) return seen
            compose.runOnUiThread { dispatcher.onBackPressed() }
            compose.waitForIdle()
            seen += screen()
        }
        return seen
    }
}

@RunWith(AndroidJUnit4::class)
class LeaveOnceDoubleTapTest :
    LeaveOnceHarness({
        safetyNoticeAcknowledged = true
        firstRunComplete = true
        serviceEnabled = false
        devModeUnlocked = true
        closePassLoggingEnabled = true
    }) {

    private fun openSettings() = tap("Settings", scroll = false)

    private fun fromSettings(vararg rows: String) {
        openSettings()
        rows.forEach { tap(it) }
    }

    @Test
    fun aDoubleTapOnSettingsBackReturnsToHome() {
        openSettings()
        doubleTap(back())
        assertEquals(listOf("home"), trail())
    }

    /** [title] is the header of the screen [row] opens. */
    private fun doubleTapBackFrom(row: String, gapMs: Long = 100, title: String = row) {
        fromSettings(row)
        assertEquals(title, screen())
        doubleTap(back(), gapMs)
        assertEquals(listOf("Settings", "home"), trail())
    }

    @Test fun aSecondTapInsideTheFadeIsDropped() = doubleTapBackFrom("Alerts", gapMs = 200)

    /** The fade is short, so the rider's next tap waits only about that long. */
    @Test
    fun aTapPastTheFadeLands() {
        fromSettings("Alerts")
        doubleTap(back(), gapMs = 450)
        assertEquals(listOf("home"), trail())
    }

    @Test fun aDoubleTapOnBackInAlertsReturnsToSettings() = doubleTapBackFrom("Alerts")

    @Test fun aDoubleTapOnBackInLightsReturnsToSettings() = doubleTapBackFrom("Light auto-mode")

    @Test fun aDoubleTapOnBackInOverlayReturnsToSettings() = doubleTapBackFrom("Overlay")

    @Test fun aDoubleTapOnBackInClosePassesReturnsToSettings() = doubleTapBackFrom("Close passes")

    @Test fun aDoubleTapOnBackInAdvancedReturnsToSettings() = doubleTapBackFrom("Advanced")

    /** The interval is set on one screen and the warning's seconds read on another. */
    @Test
    fun theNoRadarWarningsSecondsFollowTheIntervalSetOnAdvanced() {
        fromSettings("Advanced")
        compose.onNode(hasText("Parked reconnect interval") and SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
            .performSemanticsAction(SemanticsActions.SetProgress) { it(120f) }
        compose.waitForIdle()
        back().performClick()
        pause()
        tap("Alerts")
        compose.onNode(hasText("174\u00A0seconds into a ride", substring = true)).assertExists()
    }

    @Test fun aDoubleTapOnBackInRadarReturnsToSettings() = doubleTapBackFrom("Radar")

    @Test fun aDoubleTapOnBackInDashcamReturnsToSettings() = doubleTapBackFrom("Dashcam")

    @Test fun aDoubleTapOnBackInEBikeReturnsToSettings() = doubleTapBackFrom("eBike")

    @Test fun aDoubleTapOnBackInHomeAssistantReturnsToSettings() = doubleTapBackFrom("Home Assistant")

    @Test fun aDoubleTapOnBackInPermissionsReturnsToSettings() = doubleTapBackFrom("Permissions")

    @Test fun aDoubleTapOnBackInRadarAccessReturnsToSettings() = doubleTapBackFrom("Apps allowed to use your radar")

    @Test fun aDoubleTapOnBackInExperimentalReturnsToSettings() = doubleTapBackFrom("Experimental")

    @Test fun aDoubleTapOnBackInDebugReturnsToSettings() = doubleTapBackFrom("Debug")

    @Test fun aDoubleTapOnBackInAboutReturnsToSettings() = doubleTapBackFrom("About")

    @Test
    fun aDoubleTapOnBackInAboutsScreensReturnsToAbout() {
        fromSettings("About", "Open source licences")
        doubleTap(back())
        assertEquals(listOf("About", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnBackInPrivacyReturnsToAbout() {
        fromSettings("About", "Privacy")
        doubleTap(back())
        assertEquals(listOf("About", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnBackInAlertSoundsReturnsToAlerts() {
        fromSettings("Alerts", "Alert sounds")
        doubleTap(back())
        assertEquals(listOf("Alerts", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnTheSoundDemosDoneReturnsToAlertSounds() {
        fromSettings("Alerts", "Alert sounds", "Watch the example ride again")
        doubleTap(control("Done"))
        assertEquals(listOf("Alert sounds", "Alerts", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnTheVolumeScreensDoneReturnsToAlertSounds() {
        fromSettings("Alerts", "Alert sounds", "Set the alert volume")
        doubleTap(control("Done"))
        assertEquals(listOf("Alert sounds", "Alerts", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnTheNoticesButtonFromAboutReturnsToAbout() {
        fromSettings("About", "What the radar can and cannot do")
        doubleTap(control("I understand"))
        assertEquals(listOf("About", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnLockDeveloperModeReturnsToSettings() {
        fromSettings("Debug")
        val lock = control("Lock developer mode")
        lock.performScrollTo()
        doubleTap(lock)
        assertEquals(listOf("Settings", "home"), trail())
        assertFalse(Prefs(app).devModeUnlocked)
    }

    @Test
    fun aDoubleTapOnBackInRideHistoryReturnsToHome() {
        tap("History ›")
        doubleTap(back())
        assertEquals(listOf("home"), trail())
    }

    @Test
    fun aDoubleTapOnHomesSettingsButtonOpensSettingsOnce() {
        doubleTap(control("Settings"))
        assertEquals(listOf("Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnASettingsRowOpensItOnce() {
        openSettings()
        val about = control("About")
        about.performScrollTo()
        doubleTap(about)
        assertEquals(listOf("About", "Settings", "home"), trail())
    }

    @Test
    fun aDoubleTapOnAboutsNoticeRowOpensTheNoticeOnce() {
        fromSettings("About")
        val row = control("What the radar can and cannot do")
        row.performScrollTo()
        doubleTap(row)
        assertEquals(listOf("notice", "About", "Settings", "home"), trail())
    }

    /** Opens About from Settings and returns About's Back 100 ms into its fade-in. */
    private fun aboutsBackAsItFadesIn(): SemanticsNodeInteraction {
        openSettings()
        val settingsBack = back().fetchSemanticsNode().id
        val about = control("About")
        about.performScrollTo()
        compose.mainClock.autoAdvance = false
        about.performClick()
        compose.mainClock.advanceTimeBy(100)
        val aboutBack = compose.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().single { it.id != settingsBack }.id
        return compose.onNode(SemanticsMatcher("About's Back") { it.id == aboutBack })
    }

    /** The cost of the guard: Back waits for a screen to finish fading in. */
    @Test
    fun aBackTapWhileAScreenFadesInIsIgnoredAndOneAfterLands() {
        aboutsBackAsItFadesIn().performClick()
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("About", screen())
        back().performClick()
        compose.waitForIdle()
        assertEquals(listOf("Settings", "home"), trail())
    }

    /** A drag that starts as Alerts fades in is dropped whole, so its first slider stays put. */
    @Test
    fun aDragAsAScreenFadesInMovesNoSlider() {
        openSettings()
        val volume = Prefs(app).alertVolume
        compose.mainClock.autoAdvance = false
        control("Alerts").performClick()
        compose.mainClock.advanceTimeBy(100)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))[0].performTouchInput {
            down(center)
            moveBy(Offset(-100f, 0f))
            moveBy(Offset(-100f, 0f))
            up()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("Alerts", screen())
        assertEquals(volume, Prefs(app).alertVolume)
    }

    /** Paused and resumed, as by Bluetooth settings or a permission prompt, a screen takes taps again. */
    @Test
    fun aTapLandsAfterTheAppIsPausedAndResumed() {
        openSettings()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        pause()
        tap("Alerts")
        assertEquals("Alerts", screen())
    }

    @Test
    fun aTapLandsAfterTheActivityIsRecreated() {
        fromSettings("Alerts")
        compose.activityRule.scenario.recreate()
        pause()
        back().performClick()
        compose.waitForIdle()
        assertEquals(listOf("Settings", "home"), trail())
    }

    /** A back swipe let go of before it completes leaves the screen taking taps. */
    @Test
    fun aTapLandsAfterABackSwipeIsCancelled() {
        fromSettings("Alerts")
        val dispatcher = compose.activity.onBackPressedDispatcher
        compose.runOnUiThread {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 500f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(200f, 500f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals("the swipe must show Settings beneath, or this tests no swipe", "Settings + Alerts", screen())
        compose.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        pause()
        assertEquals("Alerts", screen())
        back().performClick()
        compose.waitForIdle()
        assertEquals(listOf("Settings", "home"), trail())
    }

    /** TalkBack acts through semantics, which the guard leaves alone. */
    @Test
    fun anAccessibilityClickWhileAScreenFadesInGoesThrough() {
        aboutsBackAsItFadesIn().performSemanticsAction(SemanticsActions.OnClick)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(listOf("Settings", "home"), trail())
    }
}

/** An upgrading rider meets the notice at launch, past setup. */
@RunWith(AndroidJUnit4::class)
class LeaveOnceNoticeUpgradeTest :
    LeaveOnceHarness({
        firstRunComplete = true
        serviceEnabled = false
    }) {

    @Test
    fun aDoubleTapOnTheNoticeLandsOnHomeOnce() {
        doubleTap(control("I understand"))
        assertTrue(Prefs(app).safetyNoticeAcknowledged)
        assertEquals(listOf("home"), trail())
    }

    /** The home screen the notice opens is the one that stays, and it takes the next tap. */
    @Test
    fun theHomeScreenTheNoticeOpensIsNotReplaced() {
        assertEquals(1, mostAtOnceAfterTapping("I understand", homesSettings))
        tap("Settings", scroll = false)
        assertEquals(listOf("Settings", "home"), trail())
    }
}

/** A fresh install meets the notice in front of setup. */
@RunWith(AndroidJUnit4::class)
class LeaveOnceNoticeFreshInstallTest : LeaveOnceHarness({ serviceEnabled = false }) {

    @Test
    fun aDoubleTapOnTheNoticeOpensSetupOnce() {
        doubleTap(control("I understand"))
        assertTrue(Prefs(app).safetyNoticeAcknowledged)
        assertEquals(listOf("setup"), trail())
    }

    /** Setup and the home screen it ends on are each the one that stays, and each takes the next tap. */
    @Test
    fun neitherSetupNorTheHomeScreenAfterItIsReplaced() {
        assertEquals(1, mostAtOnceAfterTapping("I understand", hasText("What you'll hear")))
        tap("Continue", scroll = false)
        tap("Continue", scroll = false)
        assertEquals(1, mostAtOnceAfterTapping("Skip setup", homesSettings))
        tap("Settings", scroll = false)
        assertEquals(listOf("Settings", "home"), trail())
    }
}

/** With the system's animations at half speed a fade outlasts the double-tap timeout. */
@RunWith(AndroidJUnit4::class)
class LeaveOnceSlowAnimationsTest :
    LeaveOnceHarness(
        {
            safetyNoticeAcknowledged = true
            firstRunComplete = true
            serviceEnabled = false
        },
        ComposeUiTestConfig(
            effectContext = object : MotionDurationScale {
                override val scaleFactor = 2f
            },
        ),
    ) {

    /** Past the double-tap timeout, but the screen is still fading. */
    @Test
    fun aSlowSecondTapStillInTheFadeIsDropped() {
        tap("Settings", scroll = false)
        tap("Alerts")
        doubleTap(back(), gapMs = 450)
        assertEquals(listOf("Settings", "home"), trail())
    }
}

/** With the system's animations off a pop finishes at once, and the next header's Back is under the finger. */
@RunWith(AndroidJUnit4::class)
class LeaveOnceNoAnimationsTest :
    LeaveOnceHarness(
        {
            safetyNoticeAcknowledged = true
            firstRunComplete = true
            serviceEnabled = false
        },
        ComposeUiTestConfig(
            effectContext = object : MotionDurationScale {
                override val scaleFactor = 0f
            },
        ),
    ) {

    private fun doubleTapBackInAlerts(gapMs: Long): List<String> {
        tap("Settings", scroll = false)
        tap("Alerts")
        doubleTap(back(), gapMs)
        return trail()
    }

    @Test
    fun aDoubleTapOnBackReturnsToSettings() {
        assertEquals(listOf("Settings", "home"), doubleTapBackInAlerts(gapMs = 100))
    }

    /** Inside the platform's double-tap timeout. */
    @Test
    fun aSecondTapInsideTheTimeoutIsDropped() {
        assertEquals(listOf("Settings", "home"), doubleTapBackInAlerts(gapMs = 200))
    }

    @Test
    fun aSecondTapPastTheTimeoutLands() {
        assertEquals(listOf("home"), doubleTapBackInAlerts(gapMs = 450))
    }
}
