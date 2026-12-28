// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.Prefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** An empty history names the rider's own ride end time. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RideHistoryEmptyTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private val nbsp = Char(0x00A0)

    private fun openWithTenMinutes() {
        Prefs(app).rideEndAfterMinutes = 10
        composeRule.setContent { RideHistoryScreen(navController = rememberNavController()) }
    }

    @Test
    fun theTimeIsTheRiders() {
        openWithTenMinutes()
        composeRule.onNodeWithText("Each ride lands here once the radar has been off for 10${nbsp}min.", substring = true).assertExists()
    }

    /** The floors are `RideSummaryNotificationDecider.isMeaningful`'s. */
    private fun assertNamesTheRideNotKept(sentence: String) {
        openWithTenMinutes()
        composeRule.onNodeWithText(sentence, substring = true).assertExists()
    }

    @Test
    fun itSaysWhichRideIsNotKept() = assertNamesTheRideNotKept(
        "Only rides with at least 1${nbsp}km measured, 5${nbsp}min of traffic behind you or a counted close pass are kept.",
    )

    @Test
    @Config(qualifiers = "es")
    fun itSaysWhichRideIsNotKeptInSpanish() = assertNamesTheRideNotKept(
        "Solo se guardan las rutas en las que se mide al menos 1${nbsp}km, hay al menos 5${nbsp}min de tráfico detrás o se cuenta un adelantamiento ajustado.",
    )

    @Test
    @Config(qualifiers = "pl")
    fun itSaysWhichRideIsNotKeptInPolish() = assertNamesTheRideNotKept(
        "Zapisywane są tylko przejazdy, w których zmierzono co najmniej 1${nbsp}km, ruch z tyłu trwał łącznie co najmniej 5${nbsp}min lub zliczono bliskie wyprzedzenie.",
    )

    @Test
    @Config(qualifiers = "es")
    fun theTimeIsTheRidersInSpanish() {
        openWithTenMinutes()
        composeRule.onNodeWithText("Cada ruta aparece aquí cuando el radar lleva 10${nbsp}min apagado.", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = "pl")
    fun theTimeIsTheRidersInPolish() {
        openWithTenMinutes()
        composeRule.onNodeWithText("Każdy przejazd pojawia się tu, gdy radar jest wyłączony od 10${nbsp}min.", substring = true).assertExists()
    }
}
