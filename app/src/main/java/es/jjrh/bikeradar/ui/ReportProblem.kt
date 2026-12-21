// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.PublicReport
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.TimeZone

internal const val ISSUE_CHOOSER_URL = "$REPO_URL/issues/new/choose"
internal const val REPORT_CLIP_LABEL = "Bike Radar problem report"
internal const val REPORT_TEXT_TAG = "report-text"

@Composable
fun ReportProblemScreen(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    UiTheme {
        ReportProblemBody(
            onBack = { navController.popBackStack() },
            onOpenUrl = { openLink(ctx, it) },
            readReport = { withContext(Dispatchers.IO) { readPublicReport(ctx, prefs, System.currentTimeMillis(), TimeZone.getDefault()) } },
        )
    }
}

/**
 * The report is read once per composition, so what the rider read is what a
 * later Copy puts on the clipboard
 * (`ReportProblemScreenTest.theReportIsReadOncePerVisit`); a rotation reads it
 * again and shows the new one. A read that throws gives a one-line report
 * naming the exception's class and where in the app it was thrown, never its
 * message, which can carry the rider's Home Assistant host.
 * The copy starts on a new line and is wrapped in a code fence, which keeps
 * GitHub from rendering it as Markdown, and the preview leaves both out.
 */
@Composable
internal fun ReportProblemBody(
    onBack: () -> Unit,
    onOpenUrl: (String) -> Unit,
    readReport: suspend () -> String,
) {
    val br = LocalBrColors.current
    val ctx = LocalContext.current
    val report by produceState<String?>(null) {
        value = try {
            readReport()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val frame = e.stackTrace.firstOrNull { it.className.startsWith("es.jjrh.bikeradar.") }
            val error = e.javaClass.name + frame?.let { " at ${it.className.substringAfterLast('.')}:${it.lineNumber}" }.orEmpty()
            Log.w("BikeRadar", "problem report not read: $error")
            "${PublicReport.TITLE}: could not be read ($error)"
        }
    }
    var copied by remember { mutableStateOf(false) }
    val copy = { text: String ->
        ctx.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(REPORT_CLIP_LABEL, "\n```\n$text\n```"))
        copied = true
    }

    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            SettingsHeader(stringResource(R.string.settings_about_report_title), onBack = onBack)
            Column(
                modifier = Modifier.padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val prose = TextStyle(color = br.fg, fontSize = 14.sp, lineHeight = 20.sp)
                Text(stringResource(R.string.report_intro), style = prose)
                Text(stringResource(R.string.report_steps), style = prose.copy(textIndent = TextIndent(restLine = 1.2.em)))
                Text(stringResource(R.string.report_times), style = prose.copy(color = br.fgMuted))
                Spacer(modifier = Modifier.height(4.dp))
                ReportButton(
                    label = stringResource(if (copied) R.string.report_copied else R.string.report_copy),
                    primary = true,
                    enabled = report != null,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    onClick = { report?.let(copy) },
                )
                ReportButton(
                    label = stringResource(R.string.report_copy_and_open),
                    primary = false,
                    enabled = report != null,
                    onClick = {
                        report?.let {
                            copy(it)
                            onOpenUrl(ISSUE_CHOOSER_URL)
                        }
                    },
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            ReportCard(report)
            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}

@Composable
private fun ReportButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val br = LocalBrColors.current
    val shape = RoundedCornerShape(12.dp)
    val labelColor = when {
        !enabled -> br.fgDim
        primary -> br.bg
        else -> br.fg
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(shape)
            .then(
                if (primary) {
                    Modifier.background(if (enabled) br.brand else br.bgElev2)
                } else {
                    Modifier.border(1.dp, if (enabled) br.hairline2 else br.hairline, shape)
                },
            )
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = label, color = labelColor, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            if (!primary) LeavesAppGlyph()
        }
    }
}

/**
 * One heading and one body per section, so TalkBack can jump between them.
 * The report is English in every locale, and each text carries that as a span
 * so TalkBack reads it with an English voice.
 */
@Composable
private fun ReportCard(report: String?) {
    val br = LocalBrColors.current
    val shape = RoundedCornerShape(12.dp)
    val mono = TextStyle(
        color = br.fgMuted,
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        textIndent = TextIndent(restLine = 2.em),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(shape)
            .background(br.bgElev1)
            .border(1.dp, br.hairline, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (report == null) {
            Text(stringResource(R.string.report_reading), style = TextStyle(color = br.fgMuted, fontSize = 14.sp, lineHeight = 20.sp))
            return@Column
        }
        reportSections(report).forEachIndexed { i, (heading, body) ->
            if (i > 0) Spacer(modifier = Modifier.height(8.dp))
            Text(english(heading), style = mono.copy(color = br.fg, fontWeight = FontWeight.SemiBold), modifier = Modifier.testTag(REPORT_TEXT_TAG).semantics { heading() })
            if (body != null) Text(english(body), style = mono, modifier = Modifier.testTag(REPORT_TEXT_TAG))
        }
    }
}

private fun english(text: String) = AnnotatedString(text, listOf(AnnotatedString.Range(SpanStyle(localeList = LocaleList("en")), 0, text.length)))

/** [report] split at its blank lines: each section's first line and the rest. */
internal fun reportSections(report: String): List<Pair<String, String?>> = report.split("\n\n").map { section ->
    val lines = section.split('\n', limit = 2)
    lines[0] to lines.getOrNull(1)
}
