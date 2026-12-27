// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * A slider row's value keeps the size it has beside a one-letter title, however
 * many lines the real title takes at large text, and stays clear of the title,
 * which is at least as wide as its longest word.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsSliderRowLargeTextTest {

    @get:Rule val composeRule = createComposeRule()

    /** One production slider with its longest value; [inCard] as its screen frames it. */
    private class Slider(val title: Int, val inCard: Boolean, val value: (Lang) -> Pair<Int, Array<Any>>)

    private class Lang(val tag: String, val decimal: String)

    private fun plain(title: Int, format: Int, vararg args: Any) = Slider(title, false) { format to arrayOf(*args) }

    private fun card(title: Int, format: Int, vararg args: Any) = Slider(title, true) { format to arrayOf(*args) }

    private val sliders = listOf(
        plain(R.string.settings_radar_alert_volume_title, R.string.settings_radar_percent_value, 100),
        plain(R.string.settings_radar_alert_distance_title, R.string.settings_radar_meters_value, 40),
        Slider(R.string.settings_radar_urgent_clearance_title, false) {
            R.string.settings_radar_meters_decimal_value to arrayOf("3${it.decimal}0")
        },
        Slider(R.string.settings_radar_closing_ceiling_title, false) {
            R.string.settings_radar_closing_ceiling_none to emptyArray()
        },
        plain(R.string.settings_radar_visual_distance_title, R.string.settings_radar_meters_value, 80),
        Slider(R.string.settings_radar_overlay_dimmer_title, false) {
            when (it.tag) {
                "en" -> R.string.settings_radar_overlay_dim_medium
                else -> R.string.settings_radar_overlay_dim_off
            } to emptyArray()
        },
        plain(R.string.settings_radar_overlay_height_title, R.string.settings_radar_percent_value, 100),
        plain(R.string.settings_advanced_ride_end_title, R.string.settings_radar_minutes_value, 15),
        plain(R.string.settings_radar_idle_after_title, R.string.settings_radar_minutes_value, 120),
        plain(R.string.settings_radar_idle_interval_title, R.string.settings_radar_seconds_value, 120),
        card(R.string.settings_radar_low_battery_title, R.string.settings_radar_percent_value, 50),
        Slider(R.string.settings_radar_lateral_clearance_title, true) {
            R.string.settings_radar_meters_decimal_value to arrayOf("2${it.decimal}0")
        },
        card(R.string.settings_radar_min_rider_speed_title, R.string.settings_radar_kmh_value, 30),
        card(R.string.settings_radar_min_closing_speed_title, R.string.settings_radar_ms_value, 15),
        card(R.string.settings_exp_drop_window_title, R.string.settings_radar_minutes_value, 60),
        card(R.string.settings_dashcam_threshold_title, R.string.settings_dashcam_threshold_value, 120),
        plain(R.string.settings_radardev_position_title, R.string.settings_radardev_position_right, 20),
    )

    private data class Case(val name: String, val title: String, val value: String, val inCard: Boolean, val width: Int, val scale: Float)

    @Test
    fun aLongTitleAtLargeTextLeavesTheValueWhole() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val cases = listOf(Lang("en", "."), Lang("es", ","), Lang("pl", ",")).flatMap { lang ->
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(lang.tag)) }
            val res = app.createConfigurationContext(config).resources
            listOf(411, 360).flatMap { width ->
                listOf(1f, 1.3f, 1.5f, 2f).flatMap { scale ->
                    sliders.map { slider ->
                        val (format, args) = slider.value(lang)
                        val title = res.getString(slider.title)
                        Case("${lang.tag} $width x$scale $title", title, res.getString(format, *args), slider.inCard, width, scale)
                    }
                }
            }
        }
        var shown by mutableStateOf(cases.first() to cases.first().title)
        var longestWord = 0f
        composeRule.setContent {
            val (case, title) = shown
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, case.scale)) {
                UiTheme {
                    val style = LocalTextStyle.current.merge(TextStyle(fontSize = 14.sp))
                    longestWord = rememberTextMeasurer().measure(title, style).multiParagraph.intrinsics.minIntrinsicWidth
                    key(case, title) {
                        Box(Modifier.requiredWidth(case.width.dp)) {
                            val row = @Composable {
                                SettingsSliderRow(
                                    title = title,
                                    valueDisplay = case.value,
                                    helper = null,
                                    value = 0f,
                                    valueRange = 0f..1f,
                                    onValueChange = {},
                                    paddingHorizontal = if (case.inCard) 0.dp else 20.dp,
                                )
                            }
                            if (case.inCard) NestedCard { row() } else row()
                        }
                    }
                }
            }
        }
        val lost = cases.mapNotNull { case ->
            val (_, alone) = titleAndValue { shown = case to "A" }
            val (_, digit) = titleAndValue { shown = case.copy(value = "0") to "A" }
            val (title, value) = titleAndValue { shown = case to case.title }
            val whole = value.size == alone.size &&
                value.size.height == digit.size.height &&
                (title.boundsInRoot.right < value.boundsInRoot.left || title.boundsInRoot.bottom <= value.boundsInRoot.top)
            when {
                !whole -> "${case.name}: value ${value.size} for ${alone.size}, one line ${digit.size.height}"
                title.size.width < longestWord.toInt() -> "${case.name}: title ${title.size.width} wide for a word of $longestWord"
                else -> null
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    /** The row's two printed texts, which clear their semantics and so are found by that. */
    private fun titleAndValue(show: () -> Unit): Pair<SemanticsNode, SemanticsNode> {
        composeRule.runOnIdle(show)
        composeRule.waitForIdle()
        val texts = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            if (node.config.isClearingSemantics) texts += node
            node.children.forEach(::walk)
        }
        walk(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
        assertEquals(2, texts.size)
        return texts[0] to texts[1]
    }
}
