// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import es.jjrh.bikeradar.data.DashcamOwnership
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The walk-away alarms' switch rows carry one sentence; the rest of each text
 *  is a list under it that a tap does not switch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h2000dp-xxhdpi")
class SettingsWalkAwayDetailsTest {

    @get:Rule val compose = createComposeRule()

    private val dashcamTitle = "Alert if the dashcam is still on"
    private val dashcamSentence =
        "Sounds when the radar has been off for a time you set (30\u00A0s by default) and your phone still picks up the dashcam."
    private val dashcamFirst = "Plays your phone's alarm sound at full volume and vibrates"
    private val dashcamLast =
        "If the radar's own walk-away alarm sounds (Settings → Radar), this one stays quiet, " +
            "and the radar's alarm names the dashcam if your phone was picking it up"

    private val radarTitle = "Alert if the radar is still on"
    private val radarSentence = "Sounds once if you walk away with the radar still on."
    private val radarFirst = "Plays your phone's alarm sound at full volume and vibrates"
    private val radarLast = "Not available on radars that report distance only"

    private var switched = 0

    private fun showDashcam(enabled: Boolean) {
        compose.setContent {
            UiTheme {
                SettingsDashcamContent(
                    scanning = true,
                    navController = rememberNavController(),
                    ownership = DashcamOwnership.YES,
                    dashcamMac = "AA:BB:CC:DD:EE:FF",
                    dashcamDisplayName = "Front Cam 2",
                    dashcamWarnWhenOff = true,
                    dashcamConnected = true,
                    bluetoothOn = true,
                    missing = null,
                    onGrantPermissions = {},
                    onOpenBluetoothSettings = {},
                    dashcamBatteryPct = 64,
                    walkAwayAlarmEnabled = enabled,
                    walkAwayThreshold = 30,
                    canBypassDnd = false,
                    onOwnershipChange = {},
                    onClearSavedClick = {},
                    onPickDeviceClick = {},
                    onWarnWhenOffChange = {},
                    onWalkAwayEnabledChange = { switched++ },
                    onWalkAwayThresholdChange = {},
                    onWalkAwayThresholdFinished = {},
                    onOverrideDndClick = {},
                )
            }
        }
    }

    private fun showRadar(enabled: Boolean, distanceOnly: Boolean = false) {
        compose.setContent {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = emptyList(),
                    chosenMac = null,
                    activeName = null,
                    link = DeviceLinkState.NO_SIGNAL,
                    distanceOnly = distanceOnly,
                    batteryPct = null,
                    offerChooser = false,
                    radarLeftOnAlarm = enabled,
                    onRadarLeftOnAlarmChange = { switched++ },
                )
            }
        }
    }

    private fun switchRow(title: String) = compose.onNode(hasText(title) and isToggleable())

    private fun SemanticsNodeInteraction.texts(): List<String> = fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun bounds(text: String): Rect = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot

    private fun assertBulletIsItsOwnStopAndNoSwitch(bullet: String) {
        val node = compose.onNodeWithText(bullet)
        assertEquals(listOf(bullet), node.texts())
        node.assertHasNoClickAction()
        node.performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(0, switched)
    }

    @Test
    fun theDashcamSwitchSpeaksItsTitleAndOneSentence() {
        showDashcam(enabled = true)
        assertEquals(listOf(dashcamTitle, dashcamSentence), switchRow(dashcamTitle).texts())
    }

    @Test
    fun theRadarSwitchSpeaksItsTitleAndOneSentence() {
        showRadar(enabled = true)
        assertEquals(listOf(radarTitle, radarSentence), switchRow(radarTitle).texts())
    }

    @Test
    fun onDashcamTheSliderComesStraightUnderTheSwitchThenTheDetailsThenDoNotDisturb() {
        showDashcam(enabled = true)
        val switch = switchRow(dashcamTitle).fetchSemanticsNode().boundsInRoot
        val slider = bounds("How long the radar must be off before this alarm sounds.")
        val first = bounds(dashcamFirst)
        val last = bounds(dashcamLast)
        val dnd = bounds("Show during Do Not Disturb")
        assertTrue(switch.bottom <= slider.top)
        assertTrue(slider.bottom <= first.top)
        assertTrue(first.bottom <= last.top)
        assertTrue(last.bottom <= dnd.top)
    }

    @Test
    fun onRadarTheDetailsComeBetweenTheSwitchAndDoNotDisturb() {
        showRadar(enabled = true)
        val switch = switchRow(radarTitle).fetchSemanticsNode().boundsInRoot
        assertTrue(switch.bottom <= bounds(radarFirst).top)
        assertTrue(bounds(radarFirst).bottom <= bounds(radarLast).top)
        assertTrue(bounds(radarLast).bottom <= bounds("Show during Do Not Disturb").top)
    }

    @Test
    fun aDashcamDetailIsItsOwnStopAndTappingItSwitchesNothing() {
        showDashcam(enabled = true)
        assertBulletIsItsOwnStopAndNoSwitch(dashcamFirst)
    }

    @Test
    fun aRadarDetailIsItsOwnStopAndTappingItSwitchesNothing() {
        showRadar(enabled = true)
        assertBulletIsItsOwnStopAndNoSwitch(radarFirst)
    }

    @Test
    fun theDashcamDetailsStayWithTheAlarmOff() {
        showDashcam(enabled = false)
        compose.onNodeWithText(dashcamFirst).assertExists()
        compose.onNodeWithText(dashcamLast).assertExists()
    }

    @Test
    fun theRadarDetailsStayWithTheAlarmOff() {
        showRadar(enabled = false)
        compose.onNodeWithText(radarFirst).assertExists()
        compose.onNodeWithText(radarLast).assertExists()
    }

    @Test
    fun aDistanceOnlyRadarKeepsItsOwnTextAndNoDetails() {
        showRadar(enabled = true, distanceOnly = true)
        assertEquals(
            listOf(radarTitle, "No effect on this radar: it reports distance only."),
            switchRow(radarTitle).texts(),
        )
        compose.onNodeWithText(radarFirst).assertDoesNotExist()
    }
}
