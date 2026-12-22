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
 * The report screen's own words are not a Privacy paragraph, so the
 * disclosure script cannot see them. In each locale they say the preview is
 * the whole report, that GitHub is public, and that the connection log's
 * times still let a reader tell roughly when the rider rode.
 */
@RunWith(RobolectricTestRunner::class)
class ReportProblemCopyTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun screen() = listOf(R.string.report_intro, R.string.report_steps, R.string.report_times).joinToString("\n") { app.getString(it) }

    private fun assertSays(vararg phrases: String) {
        val text = screen()
        for (p in phrases) assertTrue("the report screen does not say \"$p\":\n$text", text.contains(p))
    }

    @Test
    fun english() {
        assertSays("The whole report is below", "sends nothing by itself", "Everything you post on GitHub is public", "free account", "Times in the connection log", "roughly when you rode")
        assertEquals("Version 1.2.3 · Report a problem", app.getString(R.string.settings_home_about_subtitle, "1.2.3"))
    }

    @Test
    @Config(qualifiers = "+es")
    fun spanish() {
        assertSays("Abajo tienes el informe completo", "no envía nada por su cuenta", "GitHub es público", "cuenta gratuita", "Las horas del registro de conexiones", "aproximadamente cuándo montaste en bici")
        assertEquals("Versión 1.2.3 · Informar de un problema", app.getString(R.string.settings_home_about_subtitle, "1.2.3"))
    }

    @Test
    @Config(qualifiers = "+pl")
    fun polish() {
        assertSays("Cały raport jest poniżej", "sama niczego nie wysyła", "opublikujesz na GitHubie, jest publiczne", "darmowe konto", "Czas w dzienniku połączeń", "w przybliżeniu ustalić, kiedy")
        assertEquals("Wersja 1.2.3 · Zgłoś problem", app.getString(R.string.settings_home_about_subtitle, "1.2.3"))
    }
}
