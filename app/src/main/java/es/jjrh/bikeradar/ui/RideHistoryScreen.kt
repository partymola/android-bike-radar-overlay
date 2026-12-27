// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RideHistoryRecord
import es.jjrh.bikeradar.RideHistoryStore
import es.jjrh.bikeradar.UrgentWarningEntry
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local ride history - the plain list over [RideHistoryStore]. One row
 * per finished ride: when, how far, how much traffic, how close it got,
 * and any urgent warning or radar drop. Works fully offline; nothing here
 * needs Home Assistant.
 */
@Composable
fun RideHistoryScreen(navController: NavController) {
    UiTheme {
        RideHistoryBody(navController)
    }
}

@Composable
private fun RideHistoryBody(navController: NavController) {
    val ctx = LocalContext.current
    var records by remember { mutableStateOf<List<RideHistoryRecord>>(emptyList()) }
    LaunchedEffect(Unit) {
        records = withContext(Dispatchers.IO) {
            RideHistoryStore({ ctx.getExternalFilesDir(null) }).readAll()
        }
    }
    RideHistoryContent(
        records = records,
        onBack = { navController.popBackStack() },
        onOpenAlertSounds = { navController.navigate("settings/alert-sounds") },
        onOpenAdvanced = { navController.navigate("settings/advanced") },
        rideEndAfterMinutes = remember { Prefs(ctx).rideEndAfterMinutes },
    )
}

/** Stateless leaf so snapshot tests can render fixed records without a
 *  store or a NavController. */
@Composable
internal fun RideHistoryContent(
    records: List<RideHistoryRecord>,
    onBack: () -> Unit,
    onOpenAlertSounds: () -> Unit = {},
    rideEndAfterMinutes: Int = Prefs.DEFAULT_RIDE_END_AFTER_MIN,
    onOpenAdvanced: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(modifier = Modifier.fillMaxSize()) {
            SettingsHeader(stringResource(R.string.ride_history_title), onBack = onBack)
            if (records.isEmpty()) {
                RideHistoryEmpty(rideEndAfterMinutes)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "ride-end-hint") {
                        val advanced = settingsPath(R.string.settings_home_advanced_title, onOpenAdvanced)
                        SettingsPathText(
                            sentence = stringResource(R.string.ride_history_ride_end_hint, rideEndAfterMinutes, advanced.path),
                            path = advanced,
                            color = br.fgMuted,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            horizontalPadding = 4.dp,
                        )
                    }
                    items(records, key = { "${it.startedAtMs}-${it.endedAtMs}" }) { rec ->
                        RideHistoryRow(rec, onOpenAlertSounds)
                    }
                }
            }
        }
    }
}

@Composable
private fun RideHistoryEmpty(rideEndAfterMinutes: Int) {
    val br = LocalBrColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp)) {
        Text(
            text = stringResource(R.string.ride_history_empty_title),
            color = br.fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.ride_history_empty_body, rideEndAfterMinutes),
            color = br.fgMuted,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
    }
}

/**
 * A ride row's stats segments, which [rideHistoryStatsTexts] joins with
 * bullets: the vehicles detected behind, then the approximate count that passed
 * with the close passes nested in it, then the tightest pass's clearance.
 * Without a passed figure (an older ride, or a radar with no lateral channel)
 * the close passes stand alone, and a ride that did not count close passes
 * shows none (`RideHistoryStatsLineTest`).
 */
internal fun rideHistoryStatsSegments(res: Resources, locale: Locale, rec: RideHistoryRecord): List<String> {
    val detected = res.getQuantityString(R.plurals.ride_history_detected, rec.overtakes, rec.overtakes)
    val closeCounted = rec.closePassesCounted != false
    val passed = rec.vehiclesPassed
    val passSegment = when {
        passed != null && closeCounted -> res.getQuantityString(
            R.plurals.ride_history_passed_close,
            passed,
            passed,
            res.getQuantityString(R.plurals.ride_history_close_in_passed, rec.closePasses, rec.closePasses),
        )
        passed != null -> res.getQuantityString(R.plurals.ride_history_passed, passed, passed)
        closeCounted -> res.getQuantityString(R.plurals.ride_history_close_passes, rec.closePasses, rec.closePasses)
        else -> null
    }
    val tightest = rec.tightestPassClearanceM?.let {
        res.getString(R.string.ride_history_tightest, String.format(locale, "%.1f", it))
    }
    return listOfNotNull(detected, passSegment, tightest)
}

private const val NO_BREAK_SPACE = '\u00A0'

/** What the row lays out, one text per segment: each but the last ends in a
 *  bullet, held to it by a no-break space (`RideHistoryStatsLineTest`). */
internal fun rideHistoryStatsTexts(segments: List<String>): List<String> = segments.mapIndexed { i, segment ->
    if (i < segments.lastIndex) "$segment$NO_BREAK_SPACE•" else segment
}

/** The urgent warnings and radar drops of a ride, empty for a ride with
 *  neither, which shows nothing rather than a zero
 *  (`RideHistoryRareCueLineTest`). */
internal fun rideHistoryRareParts(res: Resources, rec: RideHistoryRecord): List<String> {
    val urgents = rec.urgentWarningRuns.takeIf { it > 0 }?.let {
        res.getQuantityString(R.plurals.ride_history_urgent_warnings, it, it)
    }
    val drops = rec.radarDrops.takeIf { it > 0 }?.let {
        // A drop cannot outlast its ride (`aDropLongerThanTheRideReadsAsTheRidesLength`).
        val longest = rideHistoryDuration(res, rec.longestRadarDropMs.coerceAtMost(rec.endedAtMs - rec.startedAtMs))
        // Exactly one drop has its own string: in some languages a plural's
        // `one` also matches 21, 31 and so on.
        if (it == 1) {
            res.getString(R.string.ride_history_radar_drop_once, longest)
        } else {
            res.getQuantityString(R.plurals.ride_history_radar_drops, it, it, longest)
        }
    }
    return listOfNotNull(urgents, drops)
}

/** [rideHistoryRareParts] as the line lays them out, one text per part with a
 *  bullet after each but the last, as on the stats line, and a capital to
 *  open it (`theWarningsAndDropsShareOneLine`). */
internal fun rideHistoryRareTexts(parts: List<String>, locale: Locale): List<String> = rideHistoryStatsTexts(
    parts.mapIndexed { i, part -> if (i == 0) part.replaceFirstChar { it.titlecase(locale) } else part },
)

/** Whole seconds, with minutes from one minute up. A length too long to count
 *  reads as the longest the row can show, never a negative time
 *  (`aLengthTooLongToCountReadsAsTheLongestTheRowCanShow`). */
internal fun rideHistoryDuration(res: Resources, ms: Long): String {
    val s = ((ms.coerceIn(0L, Long.MAX_VALUE - 500L) + 500L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return when {
        s < 60 -> res.getString(R.string.ride_history_duration_s, s)
        s % 60 == 0 -> res.getString(R.string.ride_history_duration_min, s / 60)
        else -> res.getString(R.string.ride_history_duration_min_s, s / 60, s % 60)
    }
}

/** What the radar reported for one urgent warning, the rider's speed first.
 *  A slow-path speed that rounds to 0 reads as stopped
 *  (`RideHistoryRareCueLineTest`). */
internal fun rideHistoryUrgentBody(res: Resources, e: UrgentWarningEntry): String {
    val rider = when {
        !e.slowPath || e.riderKmh == 0 -> res.getString(R.string.ride_history_urgent_stopped)
        e.riderKmh != null -> res.getString(R.string.ride_history_urgent_riding, e.riderKmh)
        else -> null
    }
    val reported = res.getString(R.string.ride_history_urgent_reported, e.distanceBehindM, e.closingKmh)
    return listOfNotNull(rider, reported).joinToString(" ")
}

private val ZERO_WIDTH_SPACE = Char(0x200B)

@Composable
private fun RideHistoryRow(rec: RideHistoryRecord, onOpenAlertSounds: () -> Unit) {
    val br = LocalBrColors.current
    // Observable locale read so rows reformat on a runtime locale switch.
    // The configuration locale list is never empty; ROOT is a type-level fallback.
    val locale = LocalConfiguration.current.locales.get(0) ?: Locale.ROOT
    val dayFmt = remember(locale) { SimpleDateFormat("EEE d MMM", locale) }
    val timeFmt = remember(locale) { SimpleDateFormat("HH:mm", locale) }
    val day = dayFmt.format(Date(rec.startedAtMs))
    // A zero-width space after the dash: Unicode line breaking allows no break
    // between a hyphen and a digit, so a range too wide for the row would
    // otherwise break inside a time (`RideHistoryTimeRangeTest`).
    val timeRange = "${timeFmt.format(Date(rec.startedAtMs))}-$ZERO_WIDTH_SPACE${timeFmt.format(Date(rec.endedAtMs))}"

    // Resources after the configuration read above, as Compose's own string
    // lookups do it, so the line follows a locale change.
    val res = LocalContext.current.resources
    val segments = rideHistoryStatsSegments(res, locale, rec)
    val rareParts = rideHistoryRareParts(res, rec)
    // What the figures leave out, under them.
    val note = when {
        rec.restarted -> R.string.ride_history_restarted
        rec.partial -> R.string.ride_history_partial
        else -> null
    }

    BrCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = if (rareParts.isEmpty() && note == null) 12.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    // The time range moves whole under the day when both do not fit.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = day,
                            color = br.fg,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = timeRange,
                            color = br.fgDim,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    // One Text per segment, so a line breaks between segments and
                    // inside one only where it alone is wider than the row
                    // (`RideHistorySnapshotTest.populatedSpanishLargeFont`).
                    // TalkBack reads the segments as one line without the bullets
                    // (`RideHistoryStatsRowA11yTest`).
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.clearAndSetSemantics { contentDescription = segments.joinToString(", ") },
                    ) {
                        rideHistoryStatsTexts(segments).forEach { text ->
                            Text(
                                text = text,
                                color = if (rec.closePasses > 0) br.fgMuted else br.fgDim,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
                // A stored 0 can be a distance never measured, so it is not shown
                // (`RideHistoryDistanceTest`).
                if (rec.distanceKm != 0f) {
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(
                            R.string.ride_history_km_value,
                            String.format(locale, "%.1f", rec.distanceKm),
                        ),
                        color = br.fg,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                    )
                }
            }
            // The rare-cue line pads itself, so the note pads below only when last.
            note?.let {
                Text(
                    text = stringResource(it),
                    color = br.fgMuted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = if (rareParts.isEmpty()) 12.dp else 0.dp),
                )
            }
            if (rareParts.isNotEmpty()) RideRareCues(rec, rareParts, locale, timeFmt, onOpenAlertSounds)
        }
    }
}

/**
 * The ride's urgent warnings behind one toggle line under the stats, closed
 * at first. The card itself stays untappable (`RideHistoryStatsRowA11yTest`);
 * a ride with drops and no warning has nothing to open, so its line is plain
 * text. No copy or share: the text is not selectable.
 */
@Composable
private fun RideRareCues(
    rec: RideHistoryRecord,
    parts: List<String>,
    locale: Locale,
    timeFmt: SimpleDateFormat,
    onOpenAlertSounds: () -> Unit,
) {
    val br = LocalBrColors.current
    val res = LocalContext.current.resources
    val hasWarnings = rec.urgentWarningRuns > 0
    // Each ride's item in the list keeps its own state, under the list's key.
    var expanded by rememberSaveable { mutableStateOf(false) }
    val stateText = stringResource(if (expanded) R.string.common_expanded else R.string.common_collapsed)
    val actionText = stringResource(if (expanded) R.string.ride_history_hide_warnings else R.string.ride_history_show_warnings)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let {
                if (hasWarnings) {
                    it.clickable(onClickLabel = actionText, role = Role.Button) { expanded = !expanded }
                        .semantics { stateDescription = stateText }
                        .heightIn(min = 48.dp)
                } else {
                    it
                }
            }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // One Text per part, so the line breaks between parts first, as the
        // stats line does (`RideHistoryRareCueSnapshotTest.openedSpanishLargeFont`).
        // TalkBack hears the parts without the bullet (`talkBackHearsTheStateAndWhatATapDoes`).
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.weight(1f).clearAndSetSemantics { contentDescription = parts.joinToString(", ") },
        ) {
            rideHistoryRareTexts(parts, locale).forEach { text ->
                Text(
                    text = text,
                    color = br.fgMuted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
            }
        }
        if (hasWarnings) {
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = br.fgDim,
                modifier = Modifier.size(18.dp),
            )
        }
    }
    if (!hasWarnings || !expanded) return
    Column(
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rec.urgentWarnings.forEach { e ->
            Column(modifier = Modifier.semantics(mergeDescendants = true) {}) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = timeFmt.format(Date(e.atMs)),
                        color = br.fgDim,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    val title = stringResource(R.string.alert_sound_urgent_title)
                    Text(
                        text = if (e.times > 1) {
                            "$title$NO_BREAK_SPACE" + res.getQuantityString(R.plurals.ride_history_urgent_times, e.times, e.times)
                        } else {
                            title
                        },
                        color = br.fg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                Text(
                    text = rideHistoryUrgentBody(res, e),
                    color = br.fgMuted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
                if (e.onCall) {
                    Text(
                        text = stringResource(R.string.ride_history_urgent_on_call),
                        color = br.fgMuted,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        }
        val more = rec.urgentWarningRuns - rec.urgentWarnings.size
        if (more > 0) {
            Text(
                text = stringResource(R.string.ride_history_urgent_more, more),
                color = br.fgMuted,
                fontSize = 12.sp,
            )
        }
        Text(
            text = stringResource(R.string.ride_history_urgent_footnote),
            color = br.fgDim,
            fontSize = 11.sp,
            lineHeight = 15.sp,
        )
        val link = stringResource(R.string.ride_history_hear_urgent)
        Text(
            text = link,
            color = br.brand,
            fontSize = 12.sp,
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onOpenAlertSounds)
                // The glyph is drawn, not read (`theHearTheWarningLinkOpensAlertSounds`).
                .clearAndSetSemantics { contentDescription = link.removeSuffix("›").trimEnd() }
                .heightIn(min = 48.dp)
                .wrapContentHeight(),
        )
    }
}
