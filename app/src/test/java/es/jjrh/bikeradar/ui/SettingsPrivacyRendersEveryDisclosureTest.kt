// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Every `settings_privacy_*` string is on the screen.
 *
 * `scripts/privacy-disclosure-check.sh` proves those strings EXIST and agree
 * with the manifest and the MQTT anchor. It never opens `SettingsPrivacy.kt`,
 * so deleting a `PrivacyP(stringResource(...))` call leaves the string in
 * `strings_privacy.xml`, keeps that gate green, and silently removes a disclosure from
 * the one screen a rider reads to check what the app does. The screen's single
 * golden covers only the top of a screen taller than a viewport, so it does
 * not see the loss either.
 *
 * The key list comes from the generated `R.string` rather than a copy kept
 * here, so a disclosure added tomorrow is covered without anyone remembering
 * this file. A disclosure deleted from the strings and the screen together
 * leaves the list too, and only the tokens the script names are backstopped.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsPrivacyRendersEveryDisclosureTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun everyDisclosureStringIsOnTheScreen() {
        val keys = R.string::class.java.fields.filter { it.name.startsWith("settings_privacy_") }
        // A renamed prefix would leave nothing to look for.
        assertTrue("${keys.size} disclosure strings found", keys.size >= 5)
        composeRule.setContent { SettingsPrivacy(rememberNavController()) }
        composeRule.waitForIdle()

        val missing = keys.filter { key ->
            val text = app.getString(key.getInt(null))
            // Up to a placeholder, whose value is the screen's.
            val matcher = if ('%' in text) hasText(text.substringBefore('%'), substring = true) else hasText(text)
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()
        }.map { it.name }

        assertEquals(emptyList<String>(), missing)
    }
}
