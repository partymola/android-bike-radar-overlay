// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.RadarLinkState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.WalkAwayAlarmKind
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.destroyAndWait
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The card that stops a walk-away alarm, on the real home screen. When the
 * state names an alarm is `WalkAwayAlarmToStopTest`'s; this is the screen
 * following it, with Notifications refused, and the button's wire.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class MainScreenStopAlarmTest {

    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        prefs = Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
        }
        shadowOf(app).grantPermissions(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val radar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(radar).setName("RearVue8")
        shadowOf(adapter).setBondedDevices(setOf(radar))
        RadarStateBus.clear()
        ShadowSystemClock.simulateDeepSleep(Duration.ofHours(1))
    }

    @After
    fun tearDown() {
        BikeRadarService.radarLinkStateForUi = null
        RadarStateBus.clear()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    /** A radar off long enough for "I've parked", with the dashcam alarm sounding. */
    private fun dashcamAlarm(): RadarLinkState {
        val now = SystemClock.elapsedRealtime()
        return RadarLinkState(
            radarOffSinceMs = now - 40_000L,
            sessionRadarConnectedMs = 600_000L,
            walkAwayArmed = true,
            lastWalkAwayFireMs = now - 10_000L,
            walkAwayAlarmOwner = WalkAwayAlarmKind.DASHCAM,
        )
    }

    private fun radarAlarm(kind: WalkAwayAlarmKind): RadarLinkState {
        val now = SystemClock.elapsedRealtime()
        return dashcamAlarm().copy(lastWalkAwayFireMs = null, radarLeftOnFiredAtMs = now - 10_000L, walkAwayAlarmOwner = kind)
    }

    private class FakeOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
        override val lifecycle: Lifecycle get() = registry
    }

    private val owner = FakeOwner()

    private fun show(state: RadarLinkState): MutableStateFlow<RadarLinkState> {
        val link = MutableStateFlow(state)
        BikeRadarService.radarLinkStateForUi = link
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MainScreen(navController = rememberNavController(), prefs = prefs)
            }
        }
        // A rider's pause, past the hold on taps as the screen arrives.
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        return link
    }

    private fun stop() = compose.onNodeWithText("Stop the alarm")

    /** One line of the card, whose merged node is displayed while any part of it is. */
    private fun line(text: String) = compose.onNodeWithText(text, useUnmergedTree = true)

    private fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top

    @Test
    fun aSoundingAlarmPutsItsTitleAndAFullSizeButtonOnTop() {
        show(dashcamAlarm())
        line("Dashcam still on").assertIsDisplayed()
        compose.onNodeWithText("Dashcam still on")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        stop().assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(48.dp)
        assertTrue("above the status card", top("Stop the alarm") < top("Finished your ride?"))
        assertTrue("under the wordmark", top("Dashcam still on") > 0f)
    }

    @Test
    fun aRadarLeftOnIsNamed() {
        show(radarAlarm(WalkAwayAlarmKind.RADAR))
        line("Radar still on?").assertIsDisplayed()
        line("Looks like the radar went out of range while still on. Go back and turn it off.").assertIsDisplayed()
        stop().assertIsDisplayed()
    }

    @Test
    fun aRadarAndDashcamLeftOnAreNamed() {
        show(radarAlarm(WalkAwayAlarmKind.RADAR_AND_DASHCAM))
        line("Radar and dashcam still on?").assertIsDisplayed()
        line("Looks like the radar went out of range while still on, and the dashcam was on too. Turn them both off.")
            .assertIsDisplayed()
        stop().assertIsDisplayed()
    }

    @Test
    fun aDashcamLeftOnSaysWhatToDo() {
        show(dashcamAlarm())
        line("The radar has disconnected but the dashcam is still on. Turn it off to save its battery.").assertIsDisplayed()
    }

    private fun scrollToTheBottom() {
        compose.onNodeWithText("I don't have one").performScrollTo()
        compose.waitForIdle()
    }

    private fun anAlarmStartingScrollsBackToIt() {
        val link = show(dashcamAlarm().copy(lastWalkAwayFireMs = null, walkAwayAlarmOwner = null))
        scrollToTheBottom()
        compose.onNodeWithText("I've parked").assertIsNotDisplayed()
        link.value = dashcamAlarm()
        compose.waitForIdle()
        stop().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h480dp")
    fun anAlarmStartingScrollsPortraitBackToItsButton() = anAlarmStartingScrollsBackToIt()

    @Test
    @Config(qualifiers = "w891dp-h250dp-land")
    fun anAlarmStartingScrollsLandscapeBackToItsButton() = anAlarmStartingScrollsBackToIt()

    /** A rider who scrolls away from the card is left there, until they leave the screen and come back. */
    private fun comingBackToAnAlarmScrollsBackToIt() {
        val link = show(dashcamAlarm())
        scrollToTheBottom()
        stop().assertIsNotDisplayed()
        link.value = link.value.copy(lastWalkAwayFireMs = SystemClock.elapsedRealtime())
        compose.mainClock.advanceTimeBy(6_000)
        compose.waitForIdle()
        stop().assertIsNotDisplayed()

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        stop().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h480dp")
    fun comingBackToAnAlarmScrollsPortraitBackToItsButton() = comingBackToAnAlarmScrollsBackToIt()

    @Test
    @Config(qualifiers = "w891dp-h250dp-land")
    fun comingBackToAnAlarmScrollsLandscapeBackToItsButton() = comingBackToAnAlarmScrollsBackToIt()

    /** The drag is still held as the alarm starts, and goes on after it. */
    private fun anAlarmStartingUnderADragScrollsBackToIt() {
        val link = show(dashcamAlarm().copy(lastWalkAwayFireMs = null, walkAwayAlarmOwner = null))
        scrollToTheBottom()
        val finger = compose.onNodeWithText("I don't have one")
        finger.performTouchInput {
            down(center)
            moveBy(Offset(0f, 40f))
        }
        compose.waitForIdle()
        compose.onNodeWithText("I've parked").assertIsNotDisplayed()
        link.value = dashcamAlarm()
        compose.waitForIdle()
        compose.onRoot().performTouchInput {
            moveBy(Offset(0f, -40f))
            up()
        }
        compose.waitForIdle()
        stop().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w411dp-h480dp")
    fun anAlarmStartingUnderADragScrollsPortraitBackToItsButton() = anAlarmStartingUnderADragScrollsBackToIt()

    @Test
    @Config(qualifiers = "w891dp-h250dp-land")
    fun anAlarmStartingUnderADragScrollsLandscapeBackToItsButton() = anAlarmStartingUnderADragScrollsBackToIt()

    /** A permission dialog over the app pauses it without stopping it. */
    @Test
    @Config(qualifiers = "w411dp-h480dp")
    fun aPauseLeavesTheListWhereTheRiderScrolledIt() {
        show(dashcamAlarm())
        scrollToTheBottom()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        stop().assertIsNotDisplayed()
    }

    @Test
    fun theTitleAndWhatToDoAreReadAsOneAndTheButtonApart() {
        show(dashcamAlarm())
        compose.onNodeWithText("Dashcam still on")
            .assert(hasText("The radar has disconnected but the dashcam is still on. Turn it off to save its battery."))
            .assertContentDescriptionEquals("Dashcam still on\nThe radar has disconnected but the dashcam is still on. Turn it off to save its battery.")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assert(!hasClickAction())
            .assert(!hasText("Stop the alarm"))
        stop().assert(hasClickAction())
    }

    /** The height is what a 393 dp wide phone leaves in landscape under its status and gesture bars. */
    @Test
    @Config(qualifiers = "es-w851dp-h345dp-land")
    fun theButtonIsWholeAtDoubleTextSizeInLandscape() {
        RuntimeEnvironment.setFontScale(2f)
        show(radarAlarm(WalkAwayAlarmKind.RADAR_AND_DASHCAM))
        line("¿Radar y cámara encendidos?").assertIsDisplayed()
        val button = compose.onNodeWithText("Detener alarma").fetchSemanticsNode()
        assertEquals("clipped, top ${button.positionInRoot.y}", button.size.height.toFloat(), button.boundsInRoot.height, 0.5f)
    }

    @Test
    fun theCardGoesWithTheAlarm() {
        val link = show(dashcamAlarm())
        stop().assertIsDisplayed()
        link.value = link.value.copy(walkAwayDismissed = true)
        compose.waitForIdle()
        stop().assertDoesNotExist()
        compose.onNodeWithText("Dashcam still on").assertDoesNotExist()
    }

    /** Nothing changes in the state when the radar alarm's one sounding ends, so the screen's clock takes the card away. */
    @Test
    fun theRadarAlarmsCardGoesOnceItsSoundEnds() {
        show(radarAlarm(WalkAwayAlarmKind.RADAR))
        stop().assertIsDisplayed()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(50))
        compose.mainClock.advanceTimeBy(6_000)
        compose.waitForIdle()
        stop().assertDoesNotExist()
    }

    @Test
    fun aDropWithNoAlarmShowsNoCard() {
        show(dashcamAlarm().copy(lastWalkAwayFireMs = null, walkAwayAlarmOwner = null))
        compose.onNodeWithText("Finished your ride?").assertIsDisplayed()
        stop().assertDoesNotExist()
    }

    @Test
    fun theButtonDismissesTheAlarmAsTheNotificationDoes() = theButtonDismisses()

    /** Landscape is its own layout, with its own wire to the button. */
    @Test
    @Config(qualifiers = "w891dp-h411dp-land")
    fun theLandscapeButtonDismissesTheAlarmToo() = theButtonDismisses()

    /** From the tap to the service's own dismiss, through the receiver the notification's button uses. */
    private fun theButtonDismisses() {
        val controller = Robolectric.buildService(BikeRadarService::class.java).create()
        val service = controller.get()
        val coordinator = service.radarLinkCoordinator
        show(dashcamAlarm())
        shadowOf(app).clearStartedServices()
        stop().performClick()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        val sent = shadowOf(app).nextStartedService
        assertEquals("es.jjrh.bikeradar.WALKAWAY_DISMISS", sent?.action)
        assertEquals(false, coordinator.snapshot().walkAwayDismissed)
        service.onStartCommand(sent, 0, 1)
        assertEquals(true, coordinator.snapshot().walkAwayDismissed)
        controller.destroyAndWait()
    }

    /** With the service gone, the same button starts none: only the receiver knows to clear the alert instead. */
    @Test
    fun aButtonLeftOnScreenAfterTheServiceStopsStartsNone() {
        show(dashcamAlarm())
        shadowOf(app).clearStartedServices()
        BikeRadarService.radarLinkStateForUi = null
        stop().performClick()
        compose.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(app).nextStartedService)
    }

    /** The card goes on the first tap; what comes up under the finger is touched [afterMs] later. */
    private fun touchParkedAfterTheCardGoes(afterMs: Long): String? {
        val link = show(dashcamAlarm())
        shadowOf(app).clearStartedServices()
        compose.mainClock.autoAdvance = false
        link.value = link.value.copy(walkAwayDismissed = true)
        repeat(5) { compose.mainClock.advanceTimeByFrame() }
        stop().assertDoesNotExist()
        compose.mainClock.advanceTimeBy(afterMs)
        val spot: Offset = compose.onNode(hasText("I've parked") and hasClickAction()).fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput {
            down(spot)
            up()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        return shadowOf(app).nextStartedService?.action
    }

    @Test
    fun theSecondTapOfADoubleTapDoesNotReachIveParked() {
        assertNull(touchParkedAfterTheCardGoes(afterMs = 150))
    }

    @Test
    fun aTapPastTheDoubleTapTimeoutReachesIveParked() {
        assertEquals("es.jjrh.bikeradar.END_RIDE", touchParkedAfterTheCardGoes(afterMs = 320))
    }
}
