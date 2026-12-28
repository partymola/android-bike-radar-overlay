// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.intl.LocaleList
import androidx.lifecycle.Lifecycle
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What the rider sees is what is copied, and nothing is copied or opened
 * before they ask. The report is built in `PublicReportTest`; this is the
 * screen around it.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReportProblemScreenTest {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val report = listOf(
        "Bike Radar problem report",
        "app version=1.16.0 code=116 build=release",
        "Setup done: yes. Alerts: on, not paused",
        "",
        "--- Connection log (newest 2, times before the newest line) ---",
        "-14m31s service started (unclean restarts=2 notifications=on)",
        "0s radar link start [radar]",
        "",
        "--- Newest crash ---",
        "(none)",
    ).joinToString("\n")

    private val opened = mutableListOf<String>()
    private val clipAtOpen = mutableListOf<String?>()

    private fun clipboard(): ClipboardManager = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)

    private fun clipText(): String? = clipboard().primaryClip?.getItemAt(0)?.text?.toString()

    private fun show(read: suspend () -> String = { report }) {
        compose.setContent {
            UiTheme {
                ReportProblemBody(
                    onBack = {},
                    onOpenUrl = {
                        clipAtOpen += clipText()
                        opened += it
                    },
                    readReport = read,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction())

    @Test
    fun theScreenShowsTheLiveReportAndOpensGitHub() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        compose.setContent { ReportProblemScreen(rememberNavController(), Prefs(app)) }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(REPORT_TEXT_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        // A report that cannot be read carries the same title, so look for a
        // line only a real one has.
        compose.onNodeWithText("could not be read", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Setup done: no. Alerts:", substring = true).assertExists()

        button("Copy and open GitHub").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(
            "https://github.com/partymola/android-bike-radar-overlay/issues/new/choose",
            shadowOf(app).nextStartedActivity?.dataString,
        )
    }

    @Test
    fun copyPutsTheFencedReportOnTheClipboard() {
        show()
        button("Copy report").performScrollTo().performClick()
        compose.waitForIdle()
        // A paste at the end of a template's text starts the fence on a line
        // of its own.
        assertEquals("\n```\n$report\n```", clipText())
        assertEquals("Bike Radar problem report", clipboard().primaryClipDescription?.label?.toString())
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun aReportThatCannotBeReadSaysSoInOneLineNamingTheErrorAndItsPlace() {
        show { throw IllegalStateException("my-home.example.net") }
        button("Copy report").performScrollTo().performClick()
        compose.waitForIdle()
        val line = clipText()!!.removePrefix("\n```\n").removeSuffix("\n```")
        val shape = Regex("""Bike Radar problem report: could not be read \(java\.lang\.IllegalStateException at ReportProblemScreenTest[A-Za-z0-9_$]*:[0-9]+\)""")
        assertTrue(line, shape.matches(line))
        compose.onNodeWithText(line).assertExists()
    }

    @Test
    fun anErrorThrownOutsideTheAppsCodeIsStillNamed() {
        show { throw IllegalStateException().apply { stackTrace = arrayOf(StackTraceElement("android.os.Parcel", "read", "Parcel.java", 7)) } }
        compose.onNodeWithText("Bike Radar problem report: could not be read (java.lang.IllegalStateException)").assertExists()
    }

    @Test
    fun aReadThatThrowsAnErrorAlsoSaysSoInOneLine() {
        show { throw StackOverflowError() }
        compose.onNodeWithText("Bike Radar problem report: could not be read (java.lang.StackOverflowError", substring = true).assertExists()
    }

    @Test
    fun everyReportTextIsMarkedEnglishForTalkBack() {
        show()
        val texts = compose.onAllNodesWithTag(REPORT_TEXT_TAG, useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.Text].single() }
        assertEquals(6, texts.size)
        for (t in texts) {
            assertEquals(t.text, listOf(AnnotatedString.Range(SpanStyle(localeList = LocaleList("en")), 0, t.text.length)), t.spanStyles)
        }
    }

    @Test
    fun nothingIsCopiedOrOpenedOnArrival() {
        clipboard().clearPrimaryClip()
        show()
        assertEquals(null, clipText())
        assertEquals(emptyList<String>(), opened)
    }

    @Test
    fun theShownSectionsAreTheWholeReport() {
        show()
        val shown = compose.onAllNodesWithTag(REPORT_TEXT_TAG, useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.Text].joinToString("") { t -> t.text } }
        val headings = compose.onAllNodesWithTag(REPORT_TEXT_TAG, useUnmergedTree = true).fetchSemanticsNodes()
            .map { SemanticsProperties.Heading in it.config }
        // Heading, body, heading, body...: one pair per section.
        assertEquals(listOf(true, false, true, false, true, false), headings)
        val joined = shown.chunked(2).joinToString("\n\n") { (h, b) -> "$h\n$b" }
        assertEquals(report, joined)
    }

    @Test
    fun copyAndOpenGitHubCopiesFirstThenOpensTheChooser() {
        clipboard().clearPrimaryClip()
        show()
        button("Copy and open GitHub").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("https://github.com/partymola/android-bike-radar-overlay/issues/new/choose"), opened)
        assertEquals(listOf("\n```\n$report\n```"), clipAtOpen)
    }

    @Test
    fun nothingCanBeCopiedBeforeTheReportIsRead() {
        val gate = CompletableDeferred<Unit>()
        show {
            gate.await()
            report
        }
        compose.onNodeWithText("Reading…").assertExists()
        button("Copy report").assertIsNotEnabled()
        button("Copy and open GitHub").assertIsNotEnabled()
    }

    @Test
    fun theReportIsReadOncePerVisit() {
        var n = 0
        show {
            n++
            if (n == 1) report else "something newer"
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        button("Copy report").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(1, n)
        assertEquals("\n```\n$report\n```", clipText())
    }

    @Test
    fun aCopySaysCopiedPolitely() {
        show()
        button("Copy and open GitHub").performScrollTo().performClick()
        compose.waitForIdle()
        button("Copied").assertIsEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Copy report").assertDoesNotExist()
    }

    @Test
    fun theButtonsComeBeforeTheReport() {
        show()
        val firstReportTop = compose.onAllNodesWithTag(REPORT_TEXT_TAG, useUnmergedTree = true).fetchSemanticsNodes()
            .minOf { it.positionInRoot.y }
        for (label in listOf("Copy report", "Copy and open GitHub")) {
            val b = button(label).fetchSemanticsNode()
            assertTrue("$label is not above the report", b.positionInRoot.y + b.size.height <= firstReportTop)
        }
    }

    @Test
    fun theButtonsAreAtLeast48dpTallAtTheDefaultFontSize() {
        show()
        for (label in listOf("Copy report", "Copy and open GitHub")) {
            val b = button(label).fetchSemanticsNode()
            assertTrue("$label is ${b.size.height}px tall, under 48 dp", b.size.height >= 48 * compose.density.density - 0.5f)
        }
    }

    @Test
    @Config(qualifiers = "es-w360dp-h800dp-xxhdpi", fontScale = 2.0f)
    fun theButtonsHoldTheirLabelsAtTwiceTheFontSize() {
        show()
        for (label in listOf("Copiar informe", "Copiar y abrir GitHub")) {
            val b = button(label).fetchSemanticsNode()
            assertTrue("$label is ${b.size.height}px tall, under 48 dp", b.size.height >= 48 * compose.density.density - 0.5f)
            val results = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(label), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val text = results.single()
            assertEquals("$label lost letters", label.length, text.getLineEnd(text.lineCount - 1))
            assertTrue("$label is cut off: ${text.size.height}px of text in a ${b.size.height}px button", text.size.height <= b.size.height)
        }
    }
}
