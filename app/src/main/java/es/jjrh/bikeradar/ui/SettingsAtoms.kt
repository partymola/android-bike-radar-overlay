// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import es.jjrh.bikeradar.CameraLightMode
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.RadarLightMode

/**
 * Shared atoms for the redesigned Settings flow. Mirrors the JSX
 * `SettingsHeader`, `Row`, `SectionLabel`, `Toggle` patterns in
 * `settings-screens.jsx` (the JSX names are unprefixed; the Compose
 * ports use `Br*` for the colliding subset). Used by SettingsHome +
 * every sub-screen.
 */

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsHeader(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** At the far end of the title's line, 8 dp or more from it
     *  (`besideTheTitleThePillKeeps8DpClearOfIt`), or under the title where the
     *  two do not fit (`thePillGoesUnderTheTitleWhereTheyDoNot`). */
    trailing: (@Composable () -> Unit)? = null,
) {
    val frame = modifier
        .fillMaxWidth()
        .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 20.dp)
    if (trailing == null) {
        BackAndTitle(title, onBack, frame)
    } else {
        FlowRow(
            modifier = frame,
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            BackAndTitle(title, onBack, Modifier.padding(end = 8.dp))
            trailing()
        }
    }
}

@Composable
private fun BackAndTitle(title: String, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val br = LocalBrColors.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.common_back),
                tint = br.fg,
                modifier = Modifier.size(22.dp),
            )
        }
        Text(
            text = title,
            color = br.fg,
            fontSize = 22.sp,
            lineHeight = 28.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = (-0.3).sp,
            modifier = Modifier.semantics { heading() },
        )
    }
}

/**
 * Section label with the JSX `SectionLabel`'s padding. A Spacer is
 * NOT included — call sites add their own vertical breathing room.
 */
@Composable
fun SettingsSectionLabel(text: String) {
    val br = LocalBrColors.current
    Text(
        text = text.uppercase(),
        color = br.fgDim,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.sp,
        letterSpacing = 1.4.sp,
        modifier = Modifier
            .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 10.dp)
            .semantics { heading() },
    )
}

/**
 * Tappable settings home row: icon (in tinted-bg square), title +
 * subtitle, and at the end a chevron-right, or [chevronIcon] for a row that
 * expands in place. Mirrors JSX `Row` in settings-screens.jsx.
 */
@Composable
fun SettingsRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    isLast: Boolean = false,
    rightContent: @Composable (() -> Unit)? = null,
    chevron: Boolean = true,
    clickable: Boolean = true,
    enabled: Boolean = true,
    /** For a row that expands in place: the down or up arrow instead of the
     *  navigating chevron, and the state and action TalkBack reads. */
    chevronIcon: ImageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
    stateDescription: String? = null,
    onClickLabel: String? = null,
    /** A path [subtitle] names, shown in the brand colour; see [SettingsPath]. */
    subtitlePath: String? = null,
) {
    val br = LocalBrColors.current
    Column(
        modifier = if (clickable) {
            Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick)
                .then(if (stateDescription != null) Modifier.semantics { this.stateDescription = stateDescription } else Modifier)
        } else if (!enabled) {
            // One stop, said to be disabled
            // (`theTailLightsModeRowsAreOneStopEachMarkedDisabled`).
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) { disabled() }
        } else {
            Modifier.fillMaxWidth()
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconTint.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, color = if (enabled) br.fg else br.fgMuted, fontSize = 14.sp)
                if (subtitle != null) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (subtitlePath == null) AnnotatedString(subtitle) else withPathInColour(subtitle, subtitlePath, br.brand),
                        color = if (enabled) br.fgDim else br.fgFaint,
                        fontSize = 12.sp,
                    )
                }
            }
            if (rightContent != null) rightContent()
            // The end icon implies the row does something when tapped, so
            // suppress it on non-clickable rows even if the caller forgot
            // to pair the two flags.
            if (chevron && clickable) {
                Icon(
                    imageVector = chevronIcon,
                    contentDescription = null,
                    tint = br.fgFaint,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (!isLast) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .padding(start = 20.dp, end = 20.dp)
                    .background(br.hairline),
            )
        }
    }
}

/**
 * Card that wraps a group of SettingsRow children. Shared frame for the
 * Settings home's section row groupings.
 */
@Composable
fun SettingsRowGroup(
    modifier: Modifier = Modifier,
    paddingHorizontal: Dp = 16.dp,
    /** A hairline edge, for a group set among bordered cards. */
    bordered: Boolean = false,
    content: @Composable () -> Unit,
) {
    val br = LocalBrColors.current
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = paddingHorizontal)
            .clip(shape)
            .background(br.bgElev1)
            .then(if (bordered) Modifier.border(1.dp, br.hairline, shape) else Modifier),
    ) {
        content()
    }
}

/**
 * Toggle row used inside sub-screens — title + sub + [BrToggle] on the
 * right. Border-bottom hairline unless `isLast`. Matches the JSX `Row`
 * variant with a `right={<Toggle/>}` and `chevron={false}`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsToggleRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    isLast: Boolean = true,
    leadingIcon: ImageVector? = null,
    leadingTint: Color? = null,
    /** Top for a subtitle many lines long, so the switch sits by its title
     *  rather than beside a line in the middle of the text. */
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    /** For a row in a narrowed column: the switch goes under the text where
     *  its longest word does not fit beside it
     *  (`besideTheStripAtTheLargestTextNoSpanishWordIsBroken`). */
    switchMayWrap: Boolean = false,
) {
    val br = LocalBrColors.current
    // The row is the toggleable node, not the pill inside it: merging
    // puts the title on the switch node and makes the whole row the
    // tap target. SettingsToggleRowSemanticsTest pins it.
    val row = Modifier
        .fillMaxWidth()
        .toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        )
        .padding(horizontal = 20.dp, vertical = 14.dp)
    val parts: @Composable (Modifier) -> Unit = { textWeight ->
        if (leadingIcon != null) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background((leadingTint ?: br.fgMuted).copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = leadingTint ?: br.fgMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Column(modifier = textWeight) {
            Text(text = title, color = if (enabled) br.fg else br.fgMuted, fontSize = 14.sp)
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = br.fgDim,
                    fontSize = 12.sp,
                )
            }
        }
        BrToggle(checked = checked, enabled = enabled)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        if (switchMayWrap) {
            FlowRow(
                modifier = row,
                itemVerticalAlignment = verticalAlignment,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) { parts(Modifier.weight(1f)) }
        } else {
            Row(
                modifier = row,
                verticalAlignment = verticalAlignment,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) { parts(Modifier.weight(1f)) }
        }
        if (!isLast) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .padding(start = 20.dp, end = 20.dp)
                    .background(br.hairline),
            )
        }
    }
}

/** A place a written sentence names: [path] as it stands in the sentence, what
 *  TalkBack says a tap does, and the tap. A line naming one is a button at
 *  least 48 dp tall with the path in the brand colour (`SettingsPathTapTest`). */
internal class SettingsPath(val path: String, val actionLabel: String, val onOpen: () -> Unit)

/** The path "Settings → [title]" to the screen with that title. */
@Composable
internal fun settingsPath(@StringRes title: Int, onOpen: () -> Unit): SettingsPath {
    val screen = stringResource(title)
    return SettingsPath(
        path = stringResource(R.string.settings_path, stringResource(R.string.common_settings), screen),
        actionLabel = stringResource(R.string.a11y_action_open_screen, screen),
        onOpen = onOpen,
    )
}

internal fun withPathInColour(sentence: String, path: String, colour: Color): AnnotatedString = buildAnnotatedString {
    append(sentence)
    val start = sentence.indexOf(path)
    if (start >= 0) addStyle(SpanStyle(color = colour), start, start + path.length)
}

/** A sentence naming [path], tappable over its whole width. */
@Composable
internal fun SettingsPathText(
    sentence: String,
    path: SettingsPath,
    color: Color,
    fontSize: TextUnit,
    horizontalPadding: Dp,
    verticalPadding: Dp = 0.dp,
    lineHeight: TextUnit = TextUnit.Unspecified,
) {
    Text(
        text = withPathInColour(sentence, path.path, LocalBrColors.current.brand),
        color = color,
        fontSize = fontSize,
        lineHeight = lineHeight,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = path.actionLabel, role = Role.Button, onClick = path.onOpen)
            .heightIn(min = 48.dp)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding)
            .wrapContentHeight(),
    )
}

/**
 * A setting's details under its switch row, at the card's width: one item for
 * each "• " line of [text], with a hanging indent. Each item is a screen
 * reader's stop of its own, and a tap on one does not reach the switch
 * (`SettingsWalkAwayDetailsTest`). An item naming one of [paths] opens it.
 */
@Composable
internal fun SettingsBullets(text: String, paths: List<SettingsPath> = emptyList()) {
    val br = LocalBrColors.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        text.split("\n").forEach { line ->
            val item = line.removePrefix("• ")
            val path = paths.firstOrNull { it.path in item }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (path == null) {
                            Modifier
                        } else {
                            Modifier
                                .clickable(onClickLabel = path.actionLabel, role = Role.Button, onClick = path.onOpen)
                                .heightIn(min = 48.dp)
                                .wrapContentHeight()
                        },
                    )
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(text = "•", color = br.fgDim, fontSize = 12.sp, modifier = Modifier.clearAndSetSemantics {})
                Text(
                    text = if (path == null) AnnotatedString(item) else withPathInColour(item, path.path, br.brand),
                    color = br.fgDim,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

/**
 * Slider-with-helper card used in radar/alerts and dashcam sub-screens.
 * Mockup shows: title row + "value" right-aligned in mono brand colour, or
 * below the title where it does not fit, helper subtitle below in `fgDim`,
 * then Slider, all inside the surrounding card.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsSliderRow(
    title: String,
    valueDisplay: String,
    helper: String?,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (() -> Unit)? = null,
    steps: Int = 0,
    paddingHorizontal: Dp = 20.dp,
    paddingBottom: Dp = 18.dp,
    /** For a scale [onValueChange] snaps unevenly: the value one notch up or
     *  down from the one given. A screen reader's adjustment and an arrow key
     *  then move one notch, where the platform's own step can snap back to
     *  where it started. Every request moves exactly one notch toward the value
     *  asked for, however far it is, deliberately
     *  (`MountOffsetSliderAccessibilityTest`). */
    notchFrom: ((value: Float, up: Boolean) -> Float)? = null,
    /** [helper] says the control does nothing. A screen reader meets it before
     *  the slider's name, so it is spoken with the title first
     *  (`aSliderWithoutEffectSpeaksItsTitleBeforeSayingSo`). */
    withoutEffect: Boolean = false,
) {
    val br = LocalBrColors.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = paddingHorizontal)
            .padding(bottom = paddingBottom),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.Bottom,
        ) {
            // The slider carries the title and the value, so neither is a stop
            // of its own: the row reads as its helper, if any, then the named
            // slider (`OnboardingAccessibilityTest`).
            // The weight measures the value first, so a long title cannot take
            // its width, and the value moves below when the title's longest word
            // does not fit beside it (`SettingsSliderRowLargeTextTest`).
            Text(text = title, color = br.fg, fontSize = 14.sp, modifier = Modifier.weight(1f).clearAndSetSemantics {})
            Text(
                text = valueDisplay,
                color = br.brand,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
        if (helper != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = helper,
                color = br.fgDim,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = if (withoutEffect) Modifier.semantics { contentDescription = "$title\n$helper" } else Modifier,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        BrSlider(
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            steps = steps,
            // Name the control and say the value the row is already showing.
            // Left alone the node carries only the slider's position in its
            // range, which is the value while a scale is linear and is not once
            // one is not: the traffic look-back's positions index a ladder from
            // 30 s to an hour, so two thirds along is 10 min rather than 40.
            // The two properties are not interchangeable - the state is
            // re-announced on every step of an adjustment and the name is not,
            // so the title goes in the name or a rider stepping through a
            // ladder hears it seven times. The name is text, not a content
            // description: Compose hands a slider's own description over on a
            // child node and leaves the slider's node info without it
            // (`AccessibilityNodesTest`), and TalkBack 16 on the emulator then
            // reads the slider as "Centred, Slider".
            // Pinned on two of this atom's callers: SettingsExperimentalWindowTest's
            // theSliderAnnouncesTheWindowItIsOnAndNotItsPositionInTheRange and
            // OnboardingAccessibilityTest's theMountOffsetSliderIsNamed.
            modifier = Modifier.then(
                if (notchFrom == null) {
                    Modifier
                } else {
                    // Arrow keys, a D-pad and a number pad's arrows step by
                    // notches too, as Material steps them: Right is down the
                    // range right-to-left. The key up is taken as well, or
                    // Material saves a second time. Page Up and Down are left to
                    // Material. At either end a press is still taken: Material
                    // would take it anyway, and save on its key up
                    // (`atTheLargestOffsetAnArrowPressSavesNothing`).
                    Modifier.onPreviewKeyEvent { event ->
                        val up = when (event.key) {
                            Key.DirectionUp, Key.NumPadDirectionUp -> true
                            Key.DirectionDown, Key.NumPadDirectionDown -> false
                            Key.DirectionRight, Key.NumPadDirectionRight -> !isRtl
                            Key.DirectionLeft, Key.NumPadDirectionLeft -> isRtl
                            else -> return@onPreviewKeyEvent false
                        }
                        if (event.type == KeyEventType.KeyDown) {
                            val next = notchFrom(value, up)
                            if (next != value) {
                                onValueChange(next)
                                onValueChangeFinished?.invoke()
                            }
                        }
                        true
                    }
                },
            ).semantics {
                text = AnnotatedString(title)
                stateDescription = valueDisplay
                if (notchFrom != null) {
                    setProgress { requested ->
                        if (requested == value) return@setProgress false
                        val next = notchFrom(value, requested > value)
                        if (next == value) return@setProgress false
                        onValueChange(next)
                        onValueChangeFinished?.invoke()
                        true
                    }
                }
            },
        )
    }
}

/** A slider's `steps` for one stop at each whole number of [range]: a screen
 *  reader's step and an arrow key then move one unit, and round back to where
 *  they started (`SettingsUnitSliderStepTest`). */
internal fun unitSteps(range: ClosedFloatingPointRange<Float>): Int = (range.endInclusive - range.start).toInt() - 1

/**
 * Outlined button for low-frequency / destructive actions; caller picks
 * the tone. Prefixed `Br` to avoid colliding with
 * `androidx.compose.material3.OutlinedButton` on auto-import.
 */
@Composable
fun BrOutlinedButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: Color? = null,
    leadingIcon: ImageVector? = null,
) {
    val br = LocalBrColors.current
    val effectiveTone = tone ?: br.fg
    val labelColor = if (enabled) effectiveTone else br.fgDim
    // hairline2 (14% white alpha) is invisible on bgElev1; fgDim hits ~3.7:1
    // contrast which clears WCAG 3:1 for non-text UI components.
    val borderColor = if (enabled) effectiveTone else br.fgDim
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, borderColor, RoundedCornerShape(10.dp))
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = labelColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = label,
                color = labelColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * The trailing mark on a row that leaves the app for a browser.
 *
 * A chevron says "this navigates somewhere in here". A row that hands off to
 * another app has to say something different, or the rider taps expecting a
 * screen and loses their place. One definition so every such row agrees.
 */
@Composable
fun LeavesAppGlyph() {
    Icon(
        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
        contentDescription = null,
        tint = LocalBrColors.current.fgDim,
        modifier = Modifier.size(14.dp),
    )
}

/**
 * Outlined-button row for low-frequency settings actions that aren't
 * toggles (open another app, release a bond). Matches the visual register
 * of [SettingsToggleRow] - leading icon in a tinted square, title +
 * optional subtitle on the left - but the trailing affordance is an
 * outlined button instead of a toggle. Useful for one-shot actions that
 * the rider invokes rarely and never need to "undo" by tapping again.
 */
@Composable
fun SettingsActionRow(
    leadingIcon: ImageVector,
    leadingTint: Color,
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    /** What TalkBack says a tap does, inside its own "double-tap to %s": a
     *  lowercase infinitive, never [actionLabel] (`ClickLabelTest`). */
    clickLabel: String,
    subtitle: String? = null,
    isLast: Boolean = true,
    actionIcon: ImageVector? = null,
    actionTint: Color? = null,
    titleMaxLines: Int = Int.MAX_VALUE,
) {
    val br = LocalBrColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(leadingTint.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = leadingTint,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = br.fg,
                    fontSize = 14.sp,
                    maxLines = titleMaxLines,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        color = br.fgDim,
                        fontSize = 12.sp,
                    )
                }
            }
            // Inline outlined button sized to its label rather than the
            // BrOutlinedButton's fill-width layout - the row already has a
            // leading icon and a title block; the action lives on the right
            // edge like a chevron would.
            //
            // The drawn box is at least 34dp tall. Compose extends a clickable that
            // small to a 48dp touch target by itself (`theBinIsBigEnoughToHit`
            // taps outside the drawn edge); minimumInteractiveComponentSize
            // reserves that 48dp in layout, so nothing beside the button can
            // sit inside its target. It moves the layout only where the title
            // block or the button is under 48dp: the saved-dashcam row grows
            // taller and the radar-access bin takes 48dp of width, so those
            // goldens change without it. In their goldens the eBike and radar
            // rows are already bigger.
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .border(1.dp, br.hairline2, RoundedCornerShape(8.dp))
                    .clickable(
                        onClickLabel = clickLabel,
                        role = Role.Button,
                        onClick = onAction,
                    )
                    .padding(horizontal = if (actionIcon != null) 8.dp else 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (actionIcon != null) {
                    // The label still reaches a screen reader through the
                    // icon's description, so the affordance loses width
                    // rather than meaning. Worth it where the title beside it
                    // is an app name that would otherwise be squeezed to a
                    // few characters.
                    Icon(
                        imageVector = actionIcon,
                        contentDescription = actionLabel,
                        tint = actionTint ?: br.fg,
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Text(
                        text = actionLabel,
                        color = br.fg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        if (!isLast) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .padding(start = 20.dp, end = 20.dp)
                    .background(br.hairline),
            )
        }
    }
}

/** Asks before an action that is costly to undo, with Cancel taking the focus. */
@Composable
internal fun ConfirmDangerDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val br = LocalBrColors.current
    val cancelFocus = remember { FocusRequester() }
    // M3 AlertDialog doesn't auto-focus the dismiss button; force Cancel as default.
    LaunchedEffect(Unit) { cancelFocus.requestFocus() }
    SettledAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        // A list in the question can be taller than the screen
        // (`aLongQuestionScrolls`, `aLineMarksTheEdgeAQuestionGoesOnPast`).
        text = {
            val scrollState = rememberScrollState()
            Box {
                Text(body, modifier = Modifier.verticalScroll(scrollState))
                if (scrollState.canScrollBackward) ScrollEdgeHairline("confirmTopDivider", Alignment.TopCenter)
                if (scrollState.canScrollForward) ScrollEdgeHairline("confirmBottomDivider", Alignment.BottomCenter)
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(confirmLabel, color = br.danger) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                // On the button's own focus target: a focusable() here would
                // take the focus and no key would press it.
                modifier = Modifier.focusRequester(cancelFocus),
            ) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/**
 * A dialog choosing one of [options], each a radio row in one selectable
 * group. SettingsLightsModePickerSemanticsTest pins what TalkBack reads.
 */
@Composable
internal fun <T> RadioPickerDialog(
    title: String,
    options: List<T>,
    label: @Composable (T) -> String,
    current: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    SettledAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontSize = 16.sp) },
        text = {
            // Opened at the top, a short landscape dialog can hide the checked row
            // (`inLandscapeTheDashcamDaytimePickerOpensWithItsDefaultInView`).
            val currentInView = remember { BringIntoViewRequester() }
            LaunchedEffect(Unit) { currentInView.bringIntoView() }
            val scrollState = rememberScrollState()
            Box {
                Column(modifier = Modifier.selectableGroup().verticalScroll(scrollState)) {
                    options.forEach { option ->
                        Row(
                            modifier = Modifier
                                .then(if (option == current) Modifier.bringIntoViewRequester(currentInView) else Modifier)
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(selected = option == current, role = Role.RadioButton, onClick = { onSelect(option) })
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = option == current, onClick = null)
                            Text(text = label(option), fontSize = 14.sp)
                        }
                    }
                }
                // Compose draws no scrollbar: a hairline on an edge says more modes
                // lie past it (SettingsLightsModePickerSemanticsTest).
                if (scrollState.canScrollBackward) ScrollEdgeHairline("radioPickerTopDivider", Alignment.TopCenter)
                if (scrollState.canScrollForward) ScrollEdgeHairline("radioPickerBottomDivider", Alignment.BottomCenter)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun BoxScope.ScrollEdgeHairline(tag: String, edge: Alignment) {
    Box(
        modifier = Modifier
            .align(edge)
            .fillMaxWidth()
            .height(1.dp)
            .background(LocalBrColors.current.fgDim)
            .testTag(tag),
    )
}

/** A simple framed nested card (for slider groupings). */
@Composable
fun NestedCard(
    modifier: Modifier = Modifier,
    /** The rows' inset, so a card's text lines up with a [SettingsRowGroup]'s. */
    paddingHorizontal: Dp = 20.dp,
    paddingVertical: Dp = 14.dp,
    content: @Composable () -> Unit,
) {
    val br = LocalBrColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(br.bgElev1),
    ) {
        Column(modifier = Modifier.padding(horizontal = paddingHorizontal, vertical = paddingVertical)) {
            content()
        }
    }
}

@Composable
internal fun CameraLightMode.displayName(): String = when (this) {
    CameraLightMode.HIGH -> stringResource(R.string.settings_lightmode_high)
    CameraLightMode.MEDIUM -> stringResource(R.string.settings_lightmode_medium)
    CameraLightMode.LOW -> stringResource(R.string.settings_lightmode_low)
    CameraLightMode.NIGHT_FLASH -> stringResource(R.string.settings_lightmode_night_flash)
    CameraLightMode.DAY_FLASH -> stringResource(R.string.settings_lightmode_day_flash)
    CameraLightMode.OFF -> stringResource(R.string.settings_lightmode_off)
}

@Composable
internal fun RadarLightMode.displayName(): String = when (this) {
    RadarLightMode.NIGHT_FLASH -> stringResource(R.string.settings_lightmode_night_flash)
    RadarLightMode.DAY_FLASH -> stringResource(R.string.settings_lightmode_day_flash)
    RadarLightMode.SOLID -> stringResource(R.string.settings_lightmode_solid)
    RadarLightMode.PELOTON -> stringResource(R.string.settings_lightmode_peloton)
    RadarLightMode.OFF -> stringResource(R.string.settings_lightmode_off)
}
