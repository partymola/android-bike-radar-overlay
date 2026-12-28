// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import es.jjrh.bikeradar.data.Prefs
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The question Stop scanning asks on Settings → Radar: its list in Spanish and
 * Polish (English: [SettingsRadarDeviceStopScanningTest]), and goldens of it
 * where it fits and where it scrolls. A dialog is its own window, so the whole
 * screen is captured.
 */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w393dp-h873dp-440dpi")
class StopScanningQuestionTest {

    @get:Rule val composeRule = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun ask(button: String) {
        val prefs = Prefs(app)
        composeRule.setContent { SettingsRadarDevice(rememberNavController(), prefs) }
        composeRule.onNode(hasText(button) and hasClickAction()).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    private fun assertLists(list: String) {
        composeRule.onNode(hasText(list, substring = true) and hasAnyAncestor(isDialog())).assertExists()
    }

    @Test
    @Config(qualifiers = "es")
    fun theQuestionListsWhatStopsInSpanish() {
        ask("Detener la búsqueda")
        assertLists(
            "en la notificación de la app.\n\n" +
                "Todo lo que la app hace en segundo plano se detiene:\n" +
                "• las alertas\n" +
                "• la barra lateral\n" +
                "• las alarmas al alejarte\n" +
                "• el aviso de olvido de bloqueo\n" +
                "• el cambio automático de las luces\n" +
                "• el historial de rutas\n" +
                "• el envío de datos a Home Assistant\n" +
                "• los datos en directo del radar a otras apps",
        )
    }

    @Test
    @Config(qualifiers = "pl")
    fun theQuestionListsWhatStopsInPolish() {
        ask("Zatrzymaj skanowanie")
        assertLists(
            "w powiadomieniu aplikacji.\n\n" +
                "Zatrzyma się wszystko, co aplikacja robi w tle:\n" +
                "• alerty\n" +
                "• nakładka\n" +
                "• alarmy oddalenia się\n" +
                "• przypomnienie o zablokowaniu roweru\n" +
                "• automatyczne przełączanie świateł\n" +
                "• historia przejazdów\n" +
                "• wysyłanie danych do Home Assistant\n" +
                "• przekazywanie bieżących danych radaru innym aplikacjom",
        )
    }

    @Test
    fun picture() {
        ask("Stop scanning")
        captureScreenRoboImage()
    }

    @Test
    @Config(qualifiers = "es-w360dp-h780dp-440dpi")
    fun pictureLargestTextSpanish() {
        RuntimeEnvironment.setFontScale(2f)
        ask("Detener la búsqueda")
        captureScreenRoboImage()
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h780dp-440dpi")
    fun pictureLargestTextPolish() {
        RuntimeEnvironment.setFontScale(2f)
        ask("Zatrzymaj skanowanie")
        captureScreenRoboImage()
    }

    @Test
    @Config(qualifiers = "w873dp-h393dp-land-440dpi")
    fun pictureLandscape() {
        ask("Stop scanning")
        captureScreenRoboImage()
    }
}
