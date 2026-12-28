// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The landscape home screen with more device rows than its right column has
 *  room for: Settings keeps its full height, and every row can be reached. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainScreenLandscapeSettingsTest {

    @get:Rule val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun home(scanning: Boolean) {
        compose.setContent {
            UiTheme {
                Box(Modifier.fillMaxSize()) {
                    MainScreenContent(
                        scanning = scanning,
                        status = MainStatus(MainStatusIcon.CheckCircle, MainStatusTone.Good, "Radar live", "Dashcam on"),
                        cta = null,
                        showBackgroundRestricted = false,
                        onOpenAppInfo = {},
                        btEnabled = true,
                        showBtOffBanner = false,
                        showDashcamPrompt = false,
                        radarFresh = scanning,
                        eBikeDataEnabled = true,
                        ebikeStage = EBikeStage.NO_BONDED_BIKE,
                        hasBond = true,
                        dashcamOwned = true,
                        dashcamFresh = scanning,
                        dashcamPaired = true,
                        radarBattery = null,
                        dashcamBattery = null,
                        haStatus = HaStatus.READY,
                        closePassLoggingEnabled = false,
                        rideStored = false,
                        isLandscape = true,
                        onWordmarkLongPress = {},
                        onBtBannerTap = {},
                        onSettingsClick = {},
                        onSystemRowClick = {},
                        onDashcamYes = {},
                        onDashcamNo = {},
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun assertSettingsIsWhole() {
        val button: SemanticsNode = compose
            .onNode(hasText(app.getString(R.string.common_settings)) and hasClickAction())
            .fetchSemanticsNode()
        assertEquals(46f * compose.density.density, button.size.height.toFloat(), 1f)
        assertEquals(button.size.height.toFloat(), button.boundsInRoot.height, 1f)
    }

    @Test
    @Config(qualifiers = "w915dp-h369dp-land-xxhdpi")
    fun fourRowsLeaveSettingsItsFullHeight() {
        home(scanning = true)
        assertSettingsIsWhole()
    }

    @Test
    @Config(qualifiers = "pl-w640dp-h360dp-land-xxhdpi")
    fun atDoubleTextSizeSettingsIsWholeAndTheLastRowCanBeReached() {
        RuntimeEnvironment.setFontScale(2f)
        home(scanning = false)
        assertSettingsIsWhole()
        compose.onNodeWithText(app.getString(R.string.main_system_home_assistant)).performScrollTo().assertIsDisplayed()
        assertSettingsIsWhole()
    }
}
