// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarSelection.BondedRadar
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.nodeInfo
import es.jjrh.bikeradar.testutil.spokenParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What TalkBack is told on setup's steps: each title is a heading and each page
 * names its pane, the step comes before Skip setup, the radar position slider is
 * named and says its value once, and every tappable control is announced as a
 * button. Goldens cannot see any of it.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class OnboardingAccessibilityTest {

    @get:Rule val composeRule = createComposeRule()

    private fun SemanticsNodeInteraction.assertIsButton() = assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

    @Test
    fun aStepTitleIsAHeadingAndNamesItsPane() {
        val title = "Where's your radar mounted?"
        composeRule.setContent {
            UiTheme { RadarPositionStepContent(offsetCm = 0, onOffsetChange = {}, onOffsetCommit = {}, onContinue = {}) }
        }
        composeRule.onNodeWithText(title).assert(isHeading())
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)).assertExists()
    }

    @Test
    fun everyStepNamesItsPaneOnThePageRatherThanOnItsScrollingTitle() {
        // A pane named inside the scroll goes when its title scrolls off
        // screen, and TalkBack then speaks the window's name; scrolled back,
        // the title again.
        val app = ApplicationProvider.getApplicationContext<Application>()
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        try {
            val pages = listOf<Pair<String, @Composable () -> Unit>>(
                "What you'll hear" to {
                    SoundDemoStepContent(tMs = 0, lastCue = null, playing = false, played = false, canPlay = true, onPlay = {}, onContinue = {})
                },
                "Set the alert volume" to {
                    AlertVolumeStepContent(volume = 50, canPlay = true, mark = R.string.sound_demo_mark, onVolumeChange = {}, onPlay = {}, onContinue = {})
                },
                "Grant permissions" to {
                    PermissionsStepContent(states = emptyList(), requiredGranted = true, onContinue = {}, onPermissionChanged = {})
                },
                "Pair your devices" to { pairingStep(DashcamOwnership.UNANSWERED) },
                "Where's your radar mounted?" to {
                    RadarPositionStepContent(offsetCm = 0, onOffsetChange = {}, onOffsetCommit = {}, onContinue = {})
                },
                "Connect to Home Assistant" to { HaStep(onNext = {}, prefs = Prefs(app)) },
                "Your eBike status" to { eBikeStep(EBikeOwnership.UNANSWERED, receiving = false) },
                "Almost there" to { eBikeStep(EBikeOwnership.YES, receiving = false) },
                "You're all set" to { eBikeStep(EBikeOwnership.YES, receiving = true) },
            )
            var page by mutableIntStateOf(0)
            composeRule.setContent { UiTheme { pages[page].second() } }
            for ((i, step) in pages.withIndex()) {
                page = i
                composeRule.waitForIdle()
                val title = step.first
                val pane = composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title), useUnmergedTree = true)
                    .fetchSemanticsNode()
                assertTrue("$title's pane does not hold its scrolling content", pane.hasBelow { it.config.contains(SemanticsProperties.VerticalScrollAxisRange) })
                generateSequence(pane.parent) { it.parent }.forEach {
                    assertFalse("$title names its pane inside a scroll", it.config.contains(SemanticsProperties.VerticalScrollAxisRange))
                }
            }
        } finally {
            HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        }
    }

    private fun SemanticsNode.hasBelow(predicate: (SemanticsNode) -> Boolean): Boolean = children.any { predicate(it) || it.hasBelow(predicate) }

    @Test
    fun theMountOffsetSliderIsNamed() {
        // On the slider's own node info: as a content description the name
        // sits on a child instead (`AccessibilityNodesTest`), and TalkBack 16
        // on the emulator then reads the slider as "Centred, Slider".
        composeRule.setContent {
            UiTheme { RadarPositionStepContent(offsetCm = 0, onOffsetChange = {}, onOffsetCommit = {}, onContinue = {}) }
        }
        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress), useUnmergedTree = true)
            .fetchSemanticsNode()
        val info = nodeInfo(slider)
        assertEquals("Mount offset", info.text?.toString())
        assertEquals("Centred", info.stateDescription?.toString())
    }

    @Test
    fun aSliderRowSaysItsValueOnlyAsTheSlidersState() {
        // The value printed beside the title would otherwise be a stop of its
        // own, read again by the slider straight after.
        composeRule.setContent {
            UiTheme {
                Column(Modifier.testTag("row")) {
                    SettingsSliderRow(
                        title = "Overlay height",
                        valueDisplay = "42%",
                        helper = "How much of the screen the strip takes",
                        value = 42f,
                        valueRange = 0f..100f,
                        onValueChange = {},
                    )
                }
            }
        }
        val row = composeRule.onNodeWithTag("row", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(listOf("How much of the screen the strip takes", "Overlay height"), spokenParts(row))
        val slider = composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).fetchSemanticsNode()
        assertEquals("42%", slider.config[SemanticsProperties.StateDescription])
    }

    @Test
    fun skipSetupIsTraversedAfterTheStep() {
        // TalkBack lands on the first node after a page changes, so a Skip
        // ahead of the step ends setup for a rider who double-taps straight
        // after hearing the title. This pins the index that orders it, not the
        // order itself: Robolectric's node infos carry no traversal order.
        val app = ApplicationProvider.getApplicationContext<Application>()
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        try {
            composeRule.setContent {
                OnboardingScreen(navController = rememberNavController(), prefs = Prefs(app), onFinished = {})
            }
            // A rider's pause before each: setup ignores a tap as it appears
            // or straight after another.
            repeat(2) {
                composeRule.mainClock.advanceTimeBy(1_000L)
                composeRule.onNodeWithText("Continue").performClick()
                composeRule.waitForIdle()
            }
            val skip = composeRule.onNodeWithText("Skip setup").fetchSemanticsNode()
            val title = composeRule.onNodeWithText("Grant permissions").fetchSemanticsNode()
            val index = { n: SemanticsNode -> n.config.getOrElse(SemanticsProperties.TraversalIndex) { 0f } }
            assertTrue("Skip setup is not ordered after the step", index(skip) > index(title))
        } finally {
            HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
        }
    }

    private var opened = 0
    private var wentBack = 0

    @Composable
    private fun eBikeStep(ownership: EBikeOwnership, receiving: Boolean, flowInstalled: Boolean = true) {
        EBikeStepContent(
            ownership = ownership,
            receiving = receiving,
            flowInstalled = flowInstalled,
            onChooseHave = {},
            onChooseDontHave = {},
            onOpenFlow = { opened += 1 },
            onBack = { wentBack += 1 },
            onFinish = {},
        )
    }

    private fun showEBikeYes(flowInstalled: Boolean) {
        composeRule.setContent { UiTheme { eBikeStep(EBikeOwnership.YES, receiving = false, flowInstalled = flowInstalled) } }
    }

    @Test
    fun openBoschFlowIsAButton() {
        showEBikeYes(flowInstalled = true)
        composeRule.onNodeWithText("Open Bosch Flow").assertIsButton().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun installBoschFlowIsAButton() {
        showEBikeYes(flowInstalled = false)
        composeRule.onNodeWithText("Install Bosch Flow").assertIsButton().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun goBackIsAFullHeightButton() {
        showEBikeYes(flowInstalled = true)
        val goBack = composeRule.onNodeWithText("Don't have a Bosch eBike? Go back")
        goBack.assertIsButton()
        goBack.assertHeightIsAtLeast(48.dp)
        goBack.performClick()
        assertEquals(1, wentBack)
    }

    @Composable
    private fun pairingStep(dashcam: DashcamOwnership, pickDevices: List<BondedRadar> = emptyList()) {
        PairingStepContent(
            radarBonded = false,
            radarLocalName = null,
            radarMac = null,
            pickDevices = pickDevices,
            dashcamOwnership = dashcam,
            dashcamMac = null,
            dashcamDisplayName = null,
            onOpenBluetoothSettings = {},
            onPickDashcam = {},
            onDashcamSkip = {},
            onDashcamReclaim = {},
            onFinish = {},
        )
    }

    private fun showPairing(dashcam: DashcamOwnership, pickDevices: List<BondedRadar> = emptyList()) {
        composeRule.setContent { UiTheme { pairingStep(dashcam, pickDevices) } }
    }

    @Test
    fun theDashcamQuestionsAnswersAreButtons() {
        showPairing(DashcamOwnership.UNANSWERED)
        composeRule.onNodeWithText("Pick device").assertIsButton()
        composeRule.onNodeWithText("I don't have one").assertIsButton()
    }

    @Test
    fun aDeviceCardsMainActionIsAButton() {
        showPairing(DashcamOwnership.UNANSWERED)
        composeRule.onNodeWithText("Open Bluetooth settings").assertIsButton()
    }

    @Test
    fun aDeviceCardsSecondActionIsAButton() {
        showPairing(DashcamOwnership.YES)
        composeRule.onNodeWithText("I don't have one").assertIsButton()
    }

    @Test
    fun theAlreadyPairedRowAndTheDevicesItListsAreButtons() {
        showPairing(DashcamOwnership.UNANSWERED, pickDevices = listOf(BondedRadar("AA:BB:CC:DD:EE:03", "Watch 7")))
        composeRule.onNodeWithText("Already paired your radar?").performScrollTo().assertIsButton().performClick()
        composeRule.onNodeWithText("Watch 7").assertIsButton()
    }

    @Test
    fun theDashcamPickersCancelAndSaveAreButtons() {
        var saveEnabled by mutableStateOf(false)
        var cancelled = 0
        var saved = 0
        composeRule.setContent {
            UiTheme {
                DashcamPickerContent(
                    devices = emptyList(),
                    selectedMac = null,
                    saveEnabled = saveEnabled,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    onCancel = { cancelled += 1 },
                    onSave = { saved += 1 },
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("Cancel").assertIsButton().performClick()
        assertEquals(1, cancelled)
        composeRule.onNodeWithText("Save").assertIsButton().assertIsNotEnabled()
        saveEnabled = true
        composeRule.onNodeWithText("Save").assertIsButton().assertIsEnabled().performClick()
        assertEquals(1, saved)
    }
}
