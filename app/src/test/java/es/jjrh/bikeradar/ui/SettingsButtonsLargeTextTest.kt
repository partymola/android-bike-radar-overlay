// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.HaFailure
import es.jjrh.bikeradar.HaFailureException
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * Buttons, result chips and screen titles on the settings screens, in English,
 * Spanish and Polish at twice the text size: no label is cut, two buttons that
 * cannot both keep one line stack, a chip that does not fit beside another moves
 * below it whole, and a title's two lines are 28 sp apart.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsButtonsLargeTextTest {

    @get:Rule val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Application>()

    private data class Shown(val lang: String, val width: Int, val scale: Float)

    private var shown by mutableStateOf<Shown?>(null)
    private var content: @Composable () -> Unit = {}

    @Test
    fun theHomeAssistantButtonsKeepTheirLabelsWhole() {
        content = { Ha() }
        host()
        val lost = mutableListOf<String>()
        for (case in cases(listOf(393, 360), listOf(2f))) {
            val res = resources(case.lang)
            val screen = show(case)
            val save = screen.first(res.getString(R.string.settings_ha_test_and_save))
            val untested = screen.first(res.getString(R.string.settings_ha_save_without_testing))
            val clear = screen.first(res.getString(R.string.settings_ha_clear_config))
            listOf(save, untested, clear).forEach { it.cut()?.let { why -> lost += "$case: $why" } }
            val stacked = untested.positionInRoot.y >= save.positionInRoot.y + save.size.height
            val oneLineEach = save.layout().lineCount == 1 && untested.layout().lineCount == 1
            if (!stacked && !oneLineEach) lost += "$case: side by side on two lines"
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun theHomeAssistantButtonsShareALineWhereBothFit() {
        content = { Ha() }
        host()
        val screen = show(Shown("en", 448, 1f))
        val res = resources("en")
        val save = screen.first(res.getString(R.string.settings_ha_test_and_save))
        val untested = screen.first(res.getString(R.string.settings_ha_save_without_testing))
        assertEquals(save.positionInRoot.y, untested.positionInRoot.y)
    }

    @Test
    fun theResultChipsMoveBelowEachOtherWhole() {
        content = {
            Ha(
                ping = Result.success("ok"),
                mqtt = Result.failure(HaFailureException(HaFailure.MQTT_MISSING, "404", "not enabled")),
            )
        }
        host()
        val lost = mutableListOf<String>()
        for (case in cases(listOf(393, 360), listOf(2f))) {
            val res = resources(case.lang)
            val chips = listOf(R.string.settings_ha_chip_ha_saved, R.string.settings_ha_chip_mqtt_missing)
                .map { res.getString(it).uppercase() }
            val wide = show(case.copy(width = WIDE)).let { screen -> chips.map { screen.first(it).size } }
            val screen = show(case)
            chips.forEachIndexed { i, chip ->
                val node = screen.first(chip)
                // The result is padded 16 dp a side and a chip 9 dp a side.
                val room = (case.width - 32 - 18) * DENSITY
                node.cut()?.let { lost += "$case: $it" }
                if (wide[i].width <= room && node.size != wide[i]) lost += "$case: \"$chip\" ${node.size} for ${wide[i]}"
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun theOpenButtonKeepsItsLabelWhole() {
        content = {
            SettingsActionRow(
                leadingIcon = Icons.Default.Notifications,
                leadingTint = Color.White,
                title = "A",
                actionLabel = LocalResources.current.getString(R.string.settings_radardev_open),
                onAction = {},
                clickLabel = "a",
            )
        }
        host()
        val lost = cases(listOf(411, 360), listOf(2f)).mapNotNull { case ->
            show(case).first(resources(case.lang).getString(R.string.settings_radardev_open)).cut()?.let { "$case: $it" }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun theOutlinedButtonGrowsWithALabelOnTwoLines() {
        content = {
            BrOutlinedButton(label = LocalResources.current.getString(R.string.settings_radar_stop_scanning), onClick = {})
        }
        host()
        val lost = cases(listOf(200), listOf(2f)).mapNotNull { case ->
            show(case).first(resources(case.lang).getString(R.string.settings_radar_stop_scanning))
                .cut()?.let { "$case: $it" }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    @Test
    fun aTitleOnTwoLinesHasThem28SpApart() {
        content = {
            SettingsHeader(title = LocalResources.current.getString(R.string.settings_home_radar_access_title), onBack = {})
        }
        host()
        val layout = show(Shown("en", 280, 1f))
            .first(resources("en").getString(R.string.settings_home_radar_access_title))
            .layout()
        assertEquals(28f * DENSITY, layout.getLineTop(1) - layout.getLineTop(0), 0.5f)
    }

    @Composable
    private fun Ha(ping: Result<String>? = null, mqtt: Result<String>? = null) {
        SettingsHaContent(
            urlField = "https://homeassistant.local:8123",
            onUrlChange = {},
            tokenState = rememberTextFieldState("token"),
            tokenVisible = false,
            onToggleTokenVisible = {},
            pingResult = ping,
            mqttResult = mqtt,
            pinging = false,
            haHealth = HaHealth.Unknown,
            haConfigured = true,
            onBack = {},
            onTestAndSave = {},
            onSaveWithoutTesting = {},
            onClear = {},
        )
    }

    private fun cases(widths: List<Int>, scales: List<Float>) = listOf("en", "es", "pl").flatMap { lang ->
        widths.flatMap { width -> scales.map { Shown(lang, width, it) } }
    }

    private fun resources(lang: String) = localised(lang).resources

    private fun localised(lang: String) = app.createConfigurationContext(
        Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(lang)) },
    )

    private fun host() {
        composeRule.setContent {
            val case = shown ?: return@setContent
            val context = remember(case.lang) { localised(case.lang) }
            CompositionLocalProvider(
                LocalContext provides context,
                LocalConfiguration provides context.resources.configuration,
                LocalResources provides context.resources,
                LocalDensity provides Density(LocalDensity.current.density, case.scale),
            ) {
                key(case) {
                    UiTheme {
                        Box(Modifier.requiredWidth(case.width.dp)) { content() }
                    }
                }
            }
        }
    }

    private fun show(case: Shown): List<SemanticsNode> {
        composeRule.runOnIdle { shown = case }
        composeRule.waitForIdle()
        val texts = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            if (node.config.getOrNull(SemanticsProperties.Text) != null) texts += node
            node.children.forEach(::walk)
        }
        walk(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        return texts
    }

    private fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun List<SemanticsNode>.first(text: String) = firstOrNull { it.text() == text } ?: error("no \"$text\" on screen")

    private fun SemanticsNode.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    /** Why the text is not all there to read, or null. */
    private fun SemanticsNode.cut(): String? {
        val layout = layout()
        val text = layout.layoutInput.text.text
        val needed = layout.getLineBottom(layout.lineCount - 1)
        if (needed > size.height + 1) return "\"$text\" needs $needed of ${size.height}"
        return (0 until layout.lineCount - 1)
            .map { text.substring(layout.getLineStart(it), layout.getLineEnd(it)) }
            .firstOrNull { !it.last().isWhitespace() && it.last() != '-' }
            ?.let { "\"$text\" breaks after \"$it\"" }
    }

    private companion object {
        const val WIDE = 1000
        const val DENSITY = 3
    }
}
