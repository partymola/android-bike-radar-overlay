// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.RideHistoryStore
import es.jjrh.bikeradar.data.Prefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The line above the rides, with the rider's own ride end time. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryRideEndHintTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private val nbsp = Char(0x00A0)

    private fun openWithTenMinutesAndARide() {
        Prefs(app).rideEndAfterMinutes = 10
        RideHistoryStore({ app.getExternalFilesDir(null) }).append(ride)
        composeRule.setContent { RideHistoryScreen(navController = rememberNavController()) }
    }

    private fun assertShows(text: String) {
        composeRule.waitUntilExactlyOneExists(hasText(text), timeoutMillis = 5_000L)
    }

    @Test
    fun theTimeIsTheRiders() {
        openWithTenMinutesAndARide()
        assertShows("A ride ends once the radar has been off for 10${nbsp}min. Change that in Settings → Advanced.")
    }

    @Test
    @Config(qualifiers = "es")
    fun theTimeIsTheRidersInSpanish() {
        openWithTenMinutesAndARide()
        assertShows("Una ruta termina cuando el radar lleva 10${nbsp}min apagado. Cambia ese tiempo en Ajustes → Avanzado.")
    }

    @Test
    @Config(qualifiers = "pl")
    fun theTimeIsTheRidersInPolish() {
        openWithTenMinutesAndARide()
        assertShows("Przejazd kończy się, gdy radar jest wyłączony od 10${nbsp}min. Ten czas zmienisz w menu Ustawienia → Zaawansowane.")
    }

    @Test
    fun aTimeChangedInAdvancedShowsOnTheWayBack() {
        Prefs(app).rideEndAfterMinutes = 10
        RideHistoryStore({ app.getExternalFilesDir(null) }).append(ride)
        lateinit var nav: NavHostController
        composeRule.setContent {
            nav = rememberNavController()
            NavHost(nav, startDestination = "history") {
                composable("history") { RideHistoryScreen(nav) }
                composable("settings/advanced") {}
            }
        }
        assertShows("A ride ends once the radar has been off for 10${nbsp}min. Change that in Settings → Advanced.")

        composeRule.runOnIdle { nav.navigate("settings/advanced") }
        composeRule.waitForIdle()
        Prefs(app).rideEndAfterMinutes = 15
        composeRule.runOnIdle { nav.popBackStack() }

        assertShows("A ride ends once the radar has been off for 15${nbsp}min. Change that in Settings → Advanced.")
    }

    @Test
    fun anEmptyHistoryDoesNotShowIt() {
        composeRule.setContent { UiTheme { RideHistoryContent(records = emptyList(), onBack = {}, onOpenAdvanced = {}) } }
        composeRule.onNodeWithText("No rides yet").assertExists()
        composeRule.onNodeWithText("A ride ends once", substring = true).assertDoesNotExist()
    }

    private val ride = RideHistoryRecord(
        startedAtMs = 1_780_733_520_000L,
        endedAtMs = 1_780_733_520_000L + 35 * 60_000L,
        overtakes = 4,
        closePasses = 0,
        grazingPasses = 0,
        hgvClosePasses = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        distanceKm = 10.8f,
        exposureSeconds = 0L,
        alertsPerKm = null,
        tightestPassClearanceM = null,
        tightestPassClosingKmh = null,
    )
}
