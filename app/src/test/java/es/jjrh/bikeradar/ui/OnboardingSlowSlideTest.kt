// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.Manifest
import android.app.Application
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Setup with the system's animations slowed, as the developer option's longer
 * scales leave them: a step still slides after the double-tap timeout, and a
 * tap on the next step's Continue passing under the finger must not land.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp")
class OnboardingSlowSlideTest {

    @get:Rule val composeRule = createComposeRule(
        ComposeUiTestConfig(
            effectContext = object : MotionDurationScale {
                override val scaleFactor = 5f
            },
        ),
    )

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    }

    @After
    fun tearDown() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun pause() {
        composeRule.mainClock.advanceTimeBy(5_000)
        composeRule.waitForIdle()
    }

    @Test
    fun aTapPastTheTimeoutWhileTheNextStepSlidesInIsIgnored() {
        composeRule.setContent {
            OnboardingScreen(navController = rememberNavController(), prefs = Prefs(app), onFinished = {})
        }
        pause()
        repeat(2) {
            composeRule.onNodeWithText("Continue").performClick()
            pause()
        }
        composeRule.onNodeWithText("Grant permissions").assertIsDisplayed()
        val leaving = placed("Continue").single()
        composeRule.mainClock.autoAdvance = false
        composeRule.onRoot().performTouchInput {
            down(leaving.boundsInRoot.center)
            up()
        }
        composeRule.mainClock.advanceTimeBy(320, ignoreFrameDuration = true)
        composeRule.waitForIdle()
        assertTrue("the step had stopped sliding after 320 ms", placed("Grant permissions").isNotEmpty())
        val arriving = placed("Continue").filter { it.id != leaving.id }
        assertTrue("the next step's Continue is not on screen yet", arriving.size == 1)
        val bounds = arriving.single().boundsInRoot
        val width = composeRule.onRoot().fetchSemanticsNode().size.width
        assertTrue("the next step's Continue is not on screen yet: $bounds", bounds.left < width)
        composeRule.onRoot().performTouchInput {
            down(Offset((bounds.left + minOf(bounds.right, width.toFloat())) / 2, bounds.center.y))
            up()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Pair your devices").assertIsDisplayed()
        assertTrue(placed("Where's your radar mounted?").isEmpty())
    }

    private fun placed(text: String) = composeRule.onAllNodesWithText(text).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }
}
