// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The switches and sliders of the Alerts, Dashcam, eBike, Overlay, Close passes
 * and Advanced screens, and setup's mount offset: what each stores and, for
 * most, the value it opens on and its range.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsMovedControlsTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    private fun show(screen: @Composable () -> Unit) {
        composeRule.setContent { UiTheme { screen() } }
        composeRule.waitForIdle()
    }

    private fun overlay() = show { SettingsOverlayBody(rememberNavController(), prefs) }

    private fun closePass() = show { SettingsClosePassBody(rememberNavController(), prefs) }

    private fun advanced() = show { SettingsAdvancedBody(rememberNavController(), prefs) }

    private fun slider(title: String) = composeRule.onNode(
        hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress),
    ).performScrollTo()

    private fun assertSlider(title: String, current: Float, start: Float, end: Float, steps: Int) {
        val info: ProgressBarRangeInfo = slider(title).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(current, info.current, 0.001f)
        assertEquals(start, info.range.start, 0.001f)
        assertEquals(end, info.range.endInclusive, 0.001f)
        assertEquals(steps, info.steps)
    }

    private fun move(title: String, to: Float) {
        slider(title).performSemanticsAction(SemanticsActions.SetProgress) { it(to) }
        composeRule.waitForIdle()
    }

    private fun toggle(title: String) = composeRule.onNodeWithText(title).performScrollTo()

    private fun tap(title: String) {
        toggle(title).performClick()
        composeRule.waitForIdle()
    }

    private fun alerts() = show { SettingsRadarBody(rememberNavController(), prefs) }

    private fun lowSpeedAndCorners() = Prefs(app).let { listOf(it.urgentLowSpeedEnabled, it.turnAwareAlertsEnabled) }

    @Test
    fun theLowSpeedUrgentSwitchReachesItsOwnSettingAlone() {
        prefs.urgentLowSpeedEnabled = false
        prefs.turnAwareAlertsEnabled = true
        alerts()
        toggle("Urgent warning at low speed").assertIsOff()
        toggle("Hold the all-clear in corners").assertIsOn()
        tap("Urgent warning at low speed")
        assertEquals(listOf(true, true), lowSpeedAndCorners())
        tap("Urgent warning at low speed")
        assertEquals(listOf(false, true), lowSpeedAndCorners())
    }

    @Test
    fun theCornerSwitchReachesItsOwnSettingAlone() {
        prefs.urgentLowSpeedEnabled = true
        prefs.turnAwareAlertsEnabled = false
        alerts()
        toggle("Hold the all-clear in corners").assertIsOff()
        toggle("Urgent warning at low speed").assertIsOn()
        tap("Hold the all-clear in corners")
        assertEquals(listOf(true, true), lowSpeedAndCorners())
        tap("Hold the all-clear in corners")
        assertEquals(listOf(true, false), lowSpeedAndCorners())
    }

    @Test
    fun theUrgentClearanceOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.urgentPassClearanceM = 2.5f
        alerts()
        assertSlider("Urgent warning clearance", 2.5f, 0.5f, 3.0f, 4)
        move("Urgent warning clearance", 1.0f)
        assertEquals(1.0f, Prefs(app).urgentPassClearanceM, 0.001f)
    }

    @Test
    fun theAlertVolumeOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.alertVolume = 35
        alerts()
        assertSlider("Alert volume", 35f, 0f, 100f, 0)
        move("Alert volume", 80f)
        assertEquals(80, Prefs(app).alertVolume)
    }

    @Test
    fun theDashcamScreensSwitchAndDelayReachPrefs() {
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.dashcamMac = "AA:BB:CC:DD:EE:02"
        prefs.walkAwayAlarmThresholdSec = 45
        show { SettingsDashcam(rememberNavController(), prefs) }
        toggle("Warn on overlay when dashcam is off").assertIsOff()
        tap("Warn on overlay when dashcam is off")
        assertTrue(Prefs(app).dashcamWarnWhenOff)
        assertSlider("Radar off for", 45f, 15f, 120f, 6)
        move("Radar off for", 90f)
        assertEquals(90, Prefs(app).walkAwayAlarmThresholdSec)
    }

    private fun stored() = Prefs(app).let { listOf(it.eBikeDataEnabled, it.forgotToLockAlertEnabled) }

    @Test
    fun theEBikeDataSwitchLeavesAReminderThatIsOnAlone() {
        prefs.eBikeOwnership = EBikeOwnership.YES
        prefs.eBikeDataEnabled = true
        prefs.forgotToLockAlertEnabled = true
        show { SettingsEBike(rememberNavController(), prefs) }
        toggle("Forgot-to-lock reminder").assertIsOn()
        tap("Use eBike data")
        assertEquals(listOf(false, true), stored())
    }

    @Test
    fun theEBikeScreensSwitchesReachTheirOwnSettings() {
        prefs.eBikeOwnership = EBikeOwnership.YES
        prefs.eBikeDataEnabled = true
        prefs.forgotToLockAlertEnabled = false
        show { SettingsEBike(rememberNavController(), prefs) }
        toggle("Forgot-to-lock reminder").assertIsOff()
        tap("Forgot-to-lock reminder")
        assertEquals(listOf(true, true), stored())
        tap("Forgot-to-lock reminder")
        assertEquals(listOf(true, false), stored())
        tap("Use eBike data")
        assertEquals(listOf(false, false), stored())
    }

    @Test
    fun setupsMountOffsetIsStored() {
        prefs.radarLateralOffsetCm = -10
        show { RadarPositionStep(prefs) {} }
        // This slider answers a request with one notch towards it.
        move("Mount offset", 15f)
        assertEquals(-9, Prefs(app).radarLateralOffsetCm)
    }

    @Test
    fun visualDistanceOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.visualMaxDistanceM = 33
        overlay()
        assertSlider("Visual distance", 33f, 10f, 80f, 69)
        move("Visual distance", 61f)
        assertEquals(61, Prefs(app).visualMaxDistanceM)
    }

    @Test
    fun theDimmerOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.overlayOpacity = 0.5f
        overlay()
        assertSlider("Overlay dimmer", 0.5f, 0.5f, 1.0f, 2)
        move("Overlay dimmer", 1.0f)
        assertEquals(1.0f, Prefs(app).overlayOpacity, 0.001f)
    }

    @Test
    fun adaptiveColoursOpenOnTheStoredChoiceAndReachPrefs() {
        prefs.adaptiveAlertsEnabled = false
        overlay()
        toggle("Adaptive alert colours").assertIsOff()
        tap("Adaptive alert colours")
        assertTrue(Prefs(app).adaptiveAlertsEnabled)
    }

    @Test
    fun keepingTheDropWarningOpensOnTheStoredChoiceAndReachesPrefs() {
        prefs.reconnectBannerPersistent = true
        overlay()
        toggle("Keep the drop warning on screen").assertIsOn()
        tap("Keep the drop warning on screen")
        assertFalse(Prefs(app).reconnectBannerPersistent)
    }

    @Test
    fun theBatteryThresholdOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.batteryLowThresholdPct = 35
        overlay()
        assertSlider("Low-battery threshold", 35f, 10f, 50f, 39)
        move("Low-battery threshold", 15f)
        assertEquals(15, Prefs(app).batteryLowThresholdPct)
    }

    private val bothLetters = "On the overlay: radar on the right (letter R), dashcam on the left (letter D)."

    @Test
    fun withoutADashcamTheMarkNamesTheRadarsLetterAlone() {
        overlay()
        composeRule.onNodeWithText("The letter R marks a low radar battery.").assertExists()
        composeRule.onNodeWithText(bothLetters).assertDoesNotExist()
    }

    @Test
    fun withADashcamTheMarkNamesBothLetters() {
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.dashcamMac = "AA:BB:CC:DD:EE:02"
        overlay()
        composeRule.onNodeWithText(bothLetters).assertExists()
    }

    private fun assertRadarBatteryAlone() {
        overlay()
        composeRule.onNodeWithText("The letter R marks a low radar battery.").assertExists()
        composeRule.onNodeWithText(bothLetters).assertDoesNotExist()
        composeRule.onNodeWithText(radarThreshold).assertExists()
        composeRule.onNodeWithText("dashcam", substring = true).assertDoesNotExist()
    }

    private val radarThreshold = "Show an amber warning at the bottom of the overlay when the radar battery is at this level or lower."

    @Test
    fun aPickLeftFromADashcamGivenUpNamesTheRadarAlone() {
        prefs.dashcamOwnership = DashcamOwnership.NO
        prefs.dashcamMac = "AA:BB:CC:DD:EE:02"
        assertRadarBatteryAlone()
    }

    @Test
    fun aDashcamOwnedButNotPickedNamesTheRadarAlone() {
        prefs.dashcamOwnership = DashcamOwnership.YES
        assertRadarBatteryAlone()
    }

    @Test
    fun withADashcamTheThresholdNamesBothBatteries() {
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.dashcamMac = "AA:BB:CC:DD:EE:02"
        overlay()
        composeRule.onNodeWithText(
            "Show an amber warning at the bottom of the overlay when the radar or dashcam battery is at this level or lower.",
        ).assertExists()
    }

    /** A screen reader meets each pair's title once, as text before its first
     *  card. */
    @Test
    fun eachPairOfCardsHasItsTitleSpokenOnce() {
        overlay()
        val hidden = SemanticsMatcher.keyIsDefined(SemanticsProperties.HideFromAccessibility)
        for (title in listOf("Screen side", "Width", "Distant vehicles", "Low-battery mark")) {
            composeRule.onNode(hasText(title) and !hidden, useUnmergedTree = true).assertExists()
            composeRule.onAllNodes(hasContentDescription(title), useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test
    fun countingClosePassesReachesPrefsAndShowsItsSliders() {
        prefs.closePassLoggingEnabled = false
        closePass()
        toggle("Count close passes").assertIsOff()
        composeRule.onNodeWithText("Lateral clearance threshold").assertDoesNotExist()
        composeRule.onNodeWithText("Minimum rider speed").assertDoesNotExist()
        composeRule.onNodeWithText("Minimum closing speed").assertDoesNotExist()

        tap("Count close passes")

        assertTrue(Prefs(app).closePassLoggingEnabled)
        slider("Lateral clearance threshold").assertExists()
        slider("Minimum rider speed").assertExists()
        slider("Minimum closing speed").assertExists()
    }

    @Test
    fun theClearanceOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.closePassLoggingEnabled = true
        prefs.closePassEmitMinRangeXM = 1.3f
        closePass()
        assertSlider("Lateral clearance threshold", 1.3f, 0.5f, 2.0f, 14)
        move("Lateral clearance threshold", 0.7f)
        assertEquals(0.7f, Prefs(app).closePassEmitMinRangeXM, 0.001f)
    }

    @Test
    fun theRiderSpeedFloorOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.closePassLoggingEnabled = true
        prefs.closePassRiderSpeedFloorKmh = 20
        closePass()
        assertSlider("Minimum rider speed", 20f, 5f, 30f, 4)
        move("Minimum rider speed", 25f)
        assertEquals(25, Prefs(app).closePassRiderSpeedFloorKmh)
    }

    @Test
    fun theClosingSpeedFloorOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.closePassLoggingEnabled = true
        prefs.closePassClosingSpeedFloorMs = 8
        closePass()
        assertSlider("Minimum closing speed", 8f, 3f, 15f, 11)
        move("Minimum closing speed", 12f)
        assertEquals(12, Prefs(app).closePassClosingSpeedFloorMs)
    }

    @Test
    fun aDistanceOnlyRadarIsSaidAtTheTopOfClosePasses() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:01"
        closePass()
        composeRule.onNodeWithText("This radar reports distance only, so it can't count close passes.").assertExists()
        toggle("Count close passes").assertExists()
    }

    @Test
    fun aRadarNotKnownAsDistanceOnlyCarriesNoSuchLine() {
        closePass()
        composeRule.onNodeWithText("distance only", substring = true).assertDoesNotExist()
    }

    @Test
    fun countAsParkedAfterOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.radarLongOfflineThresholdMinutes = 45
        advanced()
        assertSlider("Count as parked after", 45f, 5f, 120f, 0)
        move("Count as parked after", 90f)
        assertEquals(90, Prefs(app).radarLongOfflineThresholdMinutes)
    }

    @Test
    fun theReconnectIntervalOpensOnTheStoredValueAndStoresTheNewOne() {
        prefs.radarLongOfflineCapSec = 40
        advanced()
        assertSlider("Parked reconnect interval", 40f, 5f, 120f, 0)
        move("Parked reconnect interval", 100f)
        assertEquals(100, Prefs(app).radarLongOfflineCapSec)
    }

    @Test
    fun theReconnectIntervalSaysTheNoRadarWarningComesLaterAbove50Seconds() {
        advanced()
        composeRule.onNodeWithText(
            "With eBike data on, above 50\u00A0s the warning for riding without the radar also comes later.",
            substring = true,
            useUnmergedTree = true,
        ).assertExists()
    }
}
