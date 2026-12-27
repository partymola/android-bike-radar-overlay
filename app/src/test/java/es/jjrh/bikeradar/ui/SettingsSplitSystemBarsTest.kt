// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Overlay, Close passes and Advanced screens start below the status bar,
 *  which no golden draws. */
@RunWith(RobolectricTestRunner::class)
class SettingsSplitSystemBarsTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(app)
    }

    private fun composeView(view: View): ComposeView? = view as? ComposeView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { composeView(group.getChildAt(it)) } }

    private fun backTop() = composeRule.onNodeWithContentDescription("Back").fetchSemanticsNode().positionInRoot.y

    private fun assertMovesBelowTheStatusBar(screen: @Composable () -> Unit) {
        composeRule.setContent { screen() }
        composeRule.waitForIdle()
        val before = backTop()

        composeRule.runOnUiThread {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 120, 0, 0))
                .build()
            val view = checkNotNull(composeView(composeRule.activity.window.decorView))
            ViewCompat.dispatchApplyWindowInsets(view.getChildAt(0), insets)
        }
        composeRule.waitForIdle()

        assertEquals(before + 120f, backTop(), 0.5f)
    }

    @Test
    fun overlay() = assertMovesBelowTheStatusBar { SettingsOverlay(rememberNavController(), prefs) }

    @Test
    fun closePasses() = assertMovesBelowTheStatusBar { SettingsClosePass(rememberNavController(), prefs) }

    @Test
    fun advanced() = assertMovesBelowTheStatusBar { SettingsAdvanced(rememberNavController(), prefs) }
}
