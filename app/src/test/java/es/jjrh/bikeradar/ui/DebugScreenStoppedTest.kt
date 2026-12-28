// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.Prefs
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Debug buttons that would start the service, which after Stop scanning
 *  would link the radar and beep while the home screen says scanning stopped. */
@RunWith(RobolectricTestRunner::class)
class DebugScreenStoppedTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(app).apply { radarSettingsProbeEnabled = true }
    }

    private fun buttons(): List<String> = listOf(
        R.string.debug_force_radar_reconnect,
        R.string.debug_cue_beep1,
        R.string.debug_cue_beep2,
        R.string.debug_cue_beep3,
        R.string.debug_cue_clear,
        R.string.debug_cue_urgent,
        R.string.debug_cue_dropped,
        R.string.debug_cue_reconnected,
        R.string.debug_send,
    ).map { app.getString(it) } + listOf("10", "1f", "0", "5")

    private fun show(scanning: Boolean) {
        prefs.serviceEnabled = scanning
        composeRule.setContent { DebugScreen(rememberNavController(), prefs) }
        composeRule.waitForIdle()
    }

    private fun button(label: String) = composeRule.onNode(hasText(label) and hasClickAction())

    @Test
    fun theyTakeNoTapOnceScanningIsStopped() {
        show(scanning = false)
        buttons().forEach { button(it).assertIsNotEnabled() }
    }

    @Test
    fun theyTakeATapWhileScanning() {
        show(scanning = true)
        buttons().forEach { button(it).assertIsEnabled() }
    }
}
