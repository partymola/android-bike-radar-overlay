// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The one way in to the problem report: About's Help row. */
@RunWith(RobolectricTestRunner::class)
class SettingsAboutReportRowTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun theReportRowOpensTheReportScreen() {
        lateinit var nav: NavHostController
        composeRule.setContent {
            nav = rememberNavController()
            UiTheme {
                NavHost(nav, startDestination = "settings/about") {
                    composable("settings/about") { SettingsAboutBody(nav) {} }
                    composable("settings/report-problem") {}
                }
            }
        }
        composeRule.onNodeWithText("HELP").performScrollTo()
        composeRule.onNodeWithText("Report a problem").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("settings/report-problem", nav.currentDestination?.route)
    }

    @Test
    fun theRouteIsInTheGraph() {
        val graph = RepoFiles.mainSource("MainActivity.kt").readText()
        assertTrue(graph.contains("composable(\"settings/report-problem\")"))
    }
}
