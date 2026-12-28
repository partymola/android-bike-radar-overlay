// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The notification's pause action never breaks across two lines, on its own
 * or where the app's text quotes it: every space in it is a no-break space.
 */
@RunWith(RobolectricTestRunner::class)
class PauseLabelNoBreakTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun assertUnbroken(label: String) {
        assertEquals(label, app.getString(R.string.svc_main_notif_action_pause))
        for (quoting in listOf(
            R.string.settings_radar_stop_scanning_helper,
            R.string.settings_radar_stop_dialog_body,
            R.string.settings_privacy_permissions_body,
        )) {
            val text = app.getString(quoting)
            assertTrue("${app.resources.getResourceEntryName(quoting)}: $text", label in text)
        }
    }

    @Test
    fun english() = assertUnbroken("Pause\u00a01h")

    @Test
    @Config(qualifiers = "es")
    fun spanish() = assertUnbroken("Pausar\u00a01\u00a0h")

    @Test
    @Config(qualifiers = "pl")
    fun polish() = assertUnbroken("Wstrzymaj\u00a0na\u00a01\u00a0h")
}
