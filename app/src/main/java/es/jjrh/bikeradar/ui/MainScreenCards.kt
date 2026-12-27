// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsBike
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import es.jjrh.bikeradar.AttentionCopy
import es.jjrh.bikeradar.AttentionItem
import es.jjrh.bikeradar.AttentionKind
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.ClosePassStateBus
import es.jjrh.bikeradar.EBikeStage
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.WalkAwayAlarmKind
import es.jjrh.bikeradar.isHollow
import es.jjrh.bikeradar.isMuted
import es.jjrh.bikeradar.textRes
import es.jjrh.bikeradar.titleRes

// ── Hero status card ─────────────────────────────────────────────────

@Composable
internal fun HeroStatusCard(status: MainStatus, cta: StatusCta?) {
    val br = LocalBrColors.current
    val (dotColor, pulse) = dotForStatus(status.tone, status.icon, br)
    BrCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 20.dp, bottom = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    StatusDot(color = dotColor, pulse = pulse, size = 10.dp)
                }
                Spacer(modifier = Modifier.width(14.dp))
                // One stop for TalkBack, announced as the screen's heading.
                Column(modifier = Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
                    Text(
                        text = status.headline,
                        color = br.fg,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    status.subtitle?.let {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = it,
                            color = br.fgMuted,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
            if (cta != null) {
                Spacer(modifier = Modifier.height(14.dp))
                CardButton(label = cta.label, onClick = cta.onClick)
            }
        }
    }
}

/** A button TalkBack names as one, at full touch height, like the dashcam
 *  prompt's two below (`HeroStatusCardA11yTest`, `MainScreenBackgroundRestrictedTest`). */
@Composable
private fun CardButton(label: String, filled: Boolean = false, onClick: () -> Unit) {
    val br = LocalBrColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (filled) br.brand else br.bgElev2)
            .border(1.dp, if (filled) br.brand else br.hairline2, RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (filled) br.bg else br.fg,
            fontSize = 13.sp,
            fontWeight = if (filled) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}

// ── Walk-away alarm card ─────────────────────────────────────────────

/** On top of the home screen while an alarm sounds or can repeat
 *  ([es.jjrh.bikeradar.RadarLinkState.walkAwayAlarmToStop]): the way to stop it
 *  for a rider whose notifications are off, shown to every rider
 *  (`MainScreenStopAlarmTest`). */
@Composable
internal fun WalkAwayAlarmCard(alarm: WalkAwayAlarmKind, onStop: () -> Unit) {
    val title = stringResource(alarm.titleRes)
    val whatToDo = stringResource(alarm.textRes)
    BrCard(modifier = Modifier.fillMaxWidth()) {
        // Merged and described, so TalkBack has the title and what to do as one
        // item; the button stays its own. The button is above the longer line
        // so that large text in landscape does not push it off the screen
        // (`MainScreenStopAlarmTest`).
        Column(
            modifier = Modifier
                .semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = "$title\n$whatToDo"
                }
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            Text(
                text = title,
                color = LocalBrColors.current.fg,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.height(12.dp))
            CardButton(label = stringResource(R.string.main_walkaway_stop), filled = true, onClick = onStop)
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = whatToDo,
                color = LocalBrColors.current.fgMuted,
                fontSize = 13.sp,
            )
        }
    }
}

// ── Background-restricted row ────────────────────────────────────────

/** Under the hero while [showBackgroundRestrictedRow] holds. A row, not a
 *  hero state: the radar can be live while it shows. */
@Composable
internal fun BackgroundRestrictedRow(onOpenAppInfo: () -> Unit) {
    val br = LocalBrColors.current
    BrCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StatusDot(color = br.caution, size = 8.dp)
                Text(
                    text = stringResource(R.string.main_background_restricted),
                    color = br.fg,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            CardButton(label = stringResource(R.string.settings_perm_open_app_info), onClick = onOpenAppInfo)
        }
    }
}

@Composable
private fun dotForStatus(
    tone: MainStatusTone,
    icon: MainStatusIcon,
    br: BrColors,
): Pair<Color, Boolean> {
    // Map MainStatus to mockup's dot+pulse pairs.
    //   Scanning stopped    -> fgDim, no pulse  (matches `serviceOff`)
    //   Waiting for radar   -> fgDim, pulse     (matches `searching`)
    //   Connecting to radar -> caution, pulse
    //   Paused              -> fgDim, no pulse
    //   Bluetooth off       -> caution, no pulse
    //   Not paired          -> danger, no pulse
    //   Nearby devices missing -> danger, pulse
    //   Notifications missing  -> caution, pulse
    //   Live + dashcam off  -> caution, pulse  (matches `dashcamMissing`)
    //   Live + HA down      -> safe, no pulse  (still live; HA is a side-channel)
    //   Live + good         -> safe, no pulse
    return when (icon) {
        MainStatusIcon.PlayCircle, MainStatusIcon.PauseCircle -> br.fgDim to false
        // BT-off (Warn tone) and Radar-not-paired (Error tone) share this
        // icon. The dot uses the tone so the two states are visually
        // distinct: caution amber for "fixable in two taps", danger red
        // for "no radar to talk to".
        MainStatusIcon.BluetoothDisabled -> when (tone) {
            MainStatusTone.Warn -> br.caution to false
            else -> br.danger to false
        }
        // Warn is connecting: the System row's amber for the same radar.
        MainStatusIcon.Sensors -> when (tone) {
            MainStatusTone.Warn -> br.caution to true
            else -> br.fgDim to true
        }
        // Error is Nearby devices missing: the app does not start the service.
        MainStatusIcon.Warning -> when (tone) {
            MainStatusTone.Error -> br.danger to true
            else -> br.caution to true
        }
        MainStatusIcon.CheckCircle -> when (tone) {
            MainStatusTone.Good -> br.safe to false
            else -> br.fg to false
        }
    }
}

// ── System card ──────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BluetoothOffBanner(onTap: () -> Unit) {
    val br = LocalBrColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(LocalBrShapes.current.r3))
            .background(br.danger.copy(alpha = 0.10f))
            .border(1.dp, br.danger.copy(alpha = 0.30f), RoundedCornerShape(LocalBrShapes.current.r3))
            .clickable(onClick = onTap)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        // The action takes the next line when the title's longest word does
        // not fit beside it (`TextBesideTextLargeTextTest`).
        FlowRow(
            itemVerticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StatusDot(color = br.danger, size = 8.dp)
            Text(
                text = stringResource(R.string.main_bt_banner_title),
                color = br.fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(R.string.main_bt_banner_action),
                color = br.danger,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

// ── Needs-attention card ─────────────────────────────────────────────

/**
 * Home-screen needs-attention card (bucket 3). Shows the items of the last
 * summary, plus a restart reported on its own since - the rider's recovery
 * path when the notification is dismissed by mistake. Rendered only when
 * [items] is non-empty; the caller (the screen body) loads the persisted feed
 * and live-clears resolved items; the copy is resolved here so the card and
 * the notification share [AttentionCopy].
 *
 * Each row carries a dismiss X - the only exit for the historical kinds
 * (restart, audio failures), which no live reading ever clears. Dismiss
 * mutes the persisted item; a condition that still holds re-derives at the
 * next ride end.
 *
 * A calm amber (caution) accent, never a red alarm: these are things to do
 * tonight, not a live threat.
 */
@Composable
internal fun AttentionCard(items: List<AttentionItem>, onDismiss: (AttentionKind) -> Unit) {
    val br = LocalBrColors.current
    BrCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = br.caution,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.attention_title),
                    color = br.fg,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            items.forEach { item ->
                val line = when (val copy = AttentionCopy.lineFor(item)) {
                    is AttentionCopy.Line.Simple ->
                        if (copy.arg != null) stringResource(copy.res, copy.arg) else stringResource(copy.res)
                    is AttentionCopy.Line.Plural -> pluralStringResource(copy.res, copy.count, copy.count)
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(text = "•", color = br.caution, fontSize = 13.sp)
                    Text(
                        text = line,
                        color = br.fgMuted,
                        fontSize = 13.sp,
                        lineHeight = 17.sp,
                        modifier = Modifier.weight(1f),
                    )
                    // Compact target on purpose: a rare, parked-phone tap on a
                    // calm card - full 48 dp boxes would double the row height.
                    IconButton(
                        onClick = { onDismiss(item.kind) },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.attention_dismiss_cd, line),
                            tint = br.fgMuted,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SystemCard(
    radarFresh: Boolean,
    ebikeStage: EBikeStage = EBikeStage.NOT_STARTED,
    radarLimited: Boolean = false,
    radarConnecting: Boolean = false,
    hasBond: Boolean,
    btEnabled: Boolean,
    dashcamOwned: Boolean,
    dashcamFresh: Boolean,
    dashcamPaired: Boolean,
    radarBattery: BatteryEntry?,
    dashcamBattery: BatteryEntry?,
    haStatus: HaStatus,
    ebikeEnabled: Boolean = false,
    ebikeReceiving: Boolean = false,
    ebikeBatterySoc: Int? = null,
    /** The rider's low-battery threshold, so the chips band where the
     *  overlay's low-battery marker shows. Nothing sounds for a low
     *  battery; the threshold drives that marker and these colours only. */
    batteryLowThresholdPct: Int = DEFAULT_BATTERY_LOW_THRESHOLD_PCT,
    /** Tapping a row opens the screen that owns that device. One callback
     *  with a target rather than four, so adding a row does not thread a
     *  fifth lambda through both orientations.
     *
     *  NO DEFAULT, and neither has [SystemRowRender]: with one, a caller that
     *  forgets it compiles clean and renders rows carrying a chevron that does
     *  nothing. The chevron is a promise the type system should be made to
     *  keep. */
    onRowClick: (SystemRowTarget) -> Unit,
) {
    val br = LocalBrColors.current

    // `linked` means bonded AND the transport is up, per deviceLinkState's
    // own contract. Bluetooth off therefore reads NOT_PAIRED, and the reason
    // is named exactly once above this card - by the banner, or by the hero
    // when the hero is already the Bluetooth-off card - never per-row. The
    // eBike row is the one exception, for a missing Nearby devices grant only:
    // its stage names it (`shownEBikeStage`), as its own screen does.
    //
    // The radar gets the transport half for free and cannot be given anything
    // else: `getBondedDevices` returns an EMPTY SET with the adapter off, so
    // with the radio down the app genuinely cannot tell whether a radar is
    // bonded. The camera's state comes from stored prefs, which survive the
    // radio, so its conjunct is spelled out to keep the two rows agreeing
    // rather than splitting into "Not paired" and "No signal" at the same
    // instant for the same cause.
    //
    // Battery chip follows isDelivering, so a range-only radar still shows a
    // percentage: it is a fact about the device, not a claim about cover.
    val radarLink = deviceLinkState(
        linked = btEnabled && hasBond,
        fresh = radarFresh,
        limited = radarLimited,
        connecting = radarConnecting,
    )
    val radarRow = SystemRow(
        icon = Icons.Default.Sensors,
        label = stringResource(R.string.main_system_rear_radar),
        value = stringResource(radarLinkLabel(radarLink)),
        muted = radarLink.muted,
        battery = if (radarLink.isDelivering) radarBattery?.pct else null,
        dot = when (radarLink) {
            DeviceLinkState.NOT_PAIRED -> br.fgDim
            DeviceLinkState.LIVE -> br.safe
            // Amber, not green: a range-only link cannot raise the urgent
            // warning, and a link still being established is not cover yet.
            DeviceLinkState.LIMITED -> br.caution
            DeviceLinkState.CONNECTING -> br.caution
            DeviceLinkState.NO_SIGNAL -> br.caution
        },
        hollow = radarLink.hollow,
        target = SystemRowTarget.RADAR,
    )

    val dashcamLink = deviceLinkState(
        linked = btEnabled && dashcamOwned && dashcamPaired,
        fresh = dashcamFresh,
    )
    val dashcamRow = SystemRow(
        icon = Icons.Default.Videocam,
        label = stringResource(R.string.main_system_front_dashcam),
        // The state, not the device's name. Every other row in this card
        // answers "is it working", and a row that answered "Front cam"
        // instead was the odd one out - the radar row never named its device
        // either, and the rider has only one camera to be told about.
        value = stringResource(dashcamLinkLabel(dashcamLink)),
        muted = dashcamLink.muted,
        battery = if (dashcamLink.isDelivering) dashcamBattery?.pct else null,
        dot = when (dashcamLink) {
            DeviceLinkState.NOT_PAIRED -> br.fgDim
            DeviceLinkState.LIVE -> br.safe
            DeviceLinkState.LIMITED, DeviceLinkState.CONNECTING -> br.caution
            DeviceLinkState.NO_SIGNAL -> br.caution
        },
        hollow = dashcamLink.hollow,
        target = SystemRowTarget.DASHCAM,
    )

    // eBike live-data status (read from the proprietary channel Flow uses).
    // Battery % + dot, no data dump - shown only when the feature is on.
    val ebikeRow = SystemRow(
        icon = Icons.AutoMirrored.Filled.DirectionsBike,
        label = stringResource(R.string.main_system_ebike),
        value = stringResource(ebikeStatusLabel(ebikeReceiving, ebikeStage)),
        muted = !ebikeReceiving,
        battery = ebikeBatteryChipSoc(ebikeReceiving, ebikeBatterySoc),
        dot = if (ebikeReceiving) br.safe else br.caution,
        target = SystemRowTarget.EBIKE,
    )

    // Four states, same vocabulary as Settings: never claim a working
    // connection from stored credentials alone. Grey solid (not amber) for
    // CONFIGURED - nothing has been observed, but nothing has failed either.
    val haRow = SystemRow(
        icon = Icons.Default.Home,
        label = stringResource(R.string.main_system_home_assistant),
        value = stringResource(haStatusLabel(haStatus)),
        muted = haStatus.isMuted,
        battery = null,
        dot = when (haStatus) {
            HaStatus.NOT_CONFIGURED -> br.fgDim
            HaStatus.CONFIGURED -> br.fgDim
            HaStatus.READY -> br.safe
            HaStatus.UNREACHABLE -> br.caution
        },
        hollow = haStatus.isHollow,
        target = SystemRowTarget.HA,
    )

    BrCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            SectionLabel(stringResource(R.string.main_section_system))
            Spacer(modifier = Modifier.height(10.dp))
            SystemRowRender(
                row = radarRow,
                isFirst = true,
                batteryLowThresholdPct = batteryLowThresholdPct,
                onClick = onRowClick,
            )
            SystemRowRender(
                row = dashcamRow,
                isFirst = false,
                batteryLowThresholdPct = batteryLowThresholdPct,
                onClick = onRowClick,
            )
            if (ebikeEnabled) {
                SystemRowRender(
                    row = ebikeRow,
                    isFirst = false,
                    batteryLowThresholdPct = batteryLowThresholdPct,
                    onClick = onRowClick,
                )
            }
            SystemRowRender(
                row = haRow,
                isFirst = false,
                batteryLowThresholdPct = batteryLowThresholdPct,
                onClick = onRowClick,
            )
        }
    }
}

private data class SystemRow(
    val icon: ImageVector,
    val label: String,
    val value: String,
    val muted: Boolean,
    val battery: Int?,
    val dot: Color,
    val hollow: Boolean = false,
    /** Where tapping the row goes. Null renders a plain, inert row. */
    val target: SystemRowTarget? = null,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemRowRender(
    row: SystemRow,
    isFirst: Boolean,
    batteryLowThresholdPct: Int = DEFAULT_BATTERY_LOW_THRESHOLD_PCT,
    onClick: (SystemRowTarget) -> Unit,
) {
    val br = LocalBrColors.current
    if (!isFirst) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(br.hairline),
        )
    }
    val target = row.target
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let { if (target != null) it.clickable { onClick(target) } else it }
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = row.icon,
            contentDescription = null,
            tint = if (row.muted) br.fgDim else br.fgMuted,
            modifier = Modifier.size(17.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = row.label,
                color = if (row.muted) br.fgMuted else br.fg,
                fontSize = 13.sp,
            )
            Spacer(modifier = Modifier.height(3.dp))
            // FlowRow, not Row: landscape puts this card in a narrow column
            // where the status word and the battery chip do not both fit
            // beside the chevron. Wrapping keeps both readable; the
            // alternative was truncating one of them, and neither is
            // expendable - "Limited" is the state a rider most needs to read,
            // and a percentage missing a digit reads as a different number.
            FlowRow(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = row.value,
                    color = br.fgDim,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    // One line, so the FlowRow above moves the chip down
                    // rather than breaking this word across two. Ellipsis
                    // because the default clips mid-glyph with nothing marking
                    // it, and the Spanish strings are the long ones.
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                if (row.battery != null) {
                    BatteryChip(pct = row.battery, lowThresholdPct = batteryLowThresholdPct)
                }
            }
        }
        StatusDot(color = row.dot, hollow = row.hollow, size = 7.dp)
        // Same convention as the Settings rows: a chevron means the row
        // navigates, so it appears only where one actually does.
        if (target != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = br.fgFaint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

// ── Close-pass stats card ─────────────────────────────────────────────

/** [rideStored] has no default: ride history is kept whether or not counting
 *  is on, so a stored ride alone offers the link (`ClosePassHistoryLinkTest`).
 *  [rangeOnly]: this bike's radar reports distance only, so nothing can be
 *  counted. Known from its stream, and between streams from the remembered
 *  radar (`ClosePassCardStoredRadarTest`). */
@Composable
internal fun ClosePassStatsCard(
    loggingEnabled: Boolean,
    rideStored: Boolean,
    rangeOnly: Boolean,
    onClick: () -> Unit = {},
    onOpenSettings: () -> Unit,
) {
    val br = LocalBrColors.current
    val count by ClosePassStateBus.sessionCount.collectAsState()
    val historyAvailable = loggingEnabled || count > 0 || rideStored
    val cardModifier = Modifier
        .fillMaxWidth()
        .let { if (historyAvailable) it.clickable(onClick = onClick) else it }
    BrCard(modifier = cardModifier) {
        Column(
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp)
                .animateContentSize(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.weight(1f)) {
                    SectionLabel(stringResource(R.string.main_section_close_passes))
                }
                if (historyAvailable) {
                    Text(
                        text = stringResource(R.string.main_close_passes_history_link),
                        color = br.fgDim,
                        fontSize = 11.sp,
                    )
                }
            }
            // No figure while counting is off or the radar is distance-only,
            // unless a pass was already counted this session
            // (`ClosePassCardFigureTest`).
            if (count > 0 || (loggingEnabled && !rangeOnly)) {
                Spacer(modifier = Modifier.height(10.dp))
                val countDesc = pluralStringResource(R.plurals.main_close_passes_count_desc, count, count)
                Text(
                    text = count.toString(),
                    color = if (count > 0) br.fg else br.fgDim,
                    fontFamily = FontFamily.Default,
                    fontWeight = FontWeight.Light,
                    fontSize = 38.sp,
                    letterSpacing = (-1).sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics {
                        contentDescription = countDesc
                    },
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.main_close_passes_caption),
                    color = br.fgDim,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            }
            if (rangeOnly) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.main_close_passes_range_only_hint),
                    color = br.fgDim,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                )
            } else if (!loggingEnabled) {
                val closePasses = settingsPath(R.string.settings_home_close_pass_title, onOpenSettings)
                val sentence = stringResource(R.string.main_close_passes_empty_hint, closePasses.path)
                // With history to open, the whole card opens it: a tap of its
                // own here would take the card's middle and leave history two
                // strips under 48 dp (`ClosePassHistoryLinkTest`,
                // `SettingsPathTapTest`).
                if (historyAvailable) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(text = sentence, color = br.fgDim, fontSize = 11.sp, lineHeight = 15.sp)
                } else {
                    SettingsPathText(
                        sentence = sentence,
                        path = closePasses,
                        color = br.fgDim,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        horizontalPadding = 0.dp,
                    )
                }
            }
        }
    }
}

// ── Dashcam ownership prompt (kept for first-run flows) ─────────────

@Composable
internal fun DashcamPromptCard(onYes: () -> Unit, onNo: () -> Unit) {
    val br = LocalBrColors.current
    BrCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = stringResource(R.string.main_dashcam_prompt_title),
                color = br.fg,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.main_dashcam_prompt_body),
                color = br.fgMuted,
                fontSize = 12.sp,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    modifier = Modifier
                        .weight(1.4f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(br.dashcam)
                        .clickable(role = Role.Button, onClick = onYes),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.main_dashcam_prompt_yes),
                        color = br.bg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .border(1.dp, br.hairline2, RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, onClick = onNo),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(R.string.main_dashcam_prompt_no),
                        color = br.fg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}
