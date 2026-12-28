// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A setting with two values, each a card with a radio mark. [onChoose] gets
 *  every tap, one on the chosen card included, and whether it was the first. */
@Composable
internal fun SettingsChoicePair(
    title: String,
    first: String,
    second: String,
    firstChosen: Boolean,
    onChoose: (first: Boolean) -> Unit,
    helper: String? = null,
) {
    val br = LocalBrColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 18.dp)) {
        // The group has no name of its own, so the title is spoken once
        // (`eachPairOfCardsHasItsTitleSpokenOnce`).
        Text(title, color = br.fg, fontSize = 14.sp, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
        SideBySideWhereTheyFit(Modifier.fillMaxWidth().selectableGroup()) {
            ChoiceCard(first, firstChosen) { onChoose(true) }
            ChoiceCard(second, !firstChosen) { onChoose(false) }
        }
        if (helper != null) {
            Text(
                text = helper,
                color = br.fgDim,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
            )
        }
    }
}

@Composable
private fun ChoiceCard(label: String, chosen: Boolean, onClick: () -> Unit) {
    val br = LocalBrColors.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (chosen) br.brand.copy(alpha = 0.10f) else br.bgElev1)
            .border(if (chosen) 2.dp else 1.dp, if (chosen) br.brand else br.hairline2, shape)
            .selectable(selected = chosen, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = chosen, onClick = null)
        Text(label, color = br.fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
    }
}

/** Both cards at half the width, or one above the other where either label
 *  would not fit its half (`cardsStandOneAboveTheOtherWhereALabelDoesNotFit`). */
@Composable
private fun SideBySideWhereTheyFit(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val gap = 10.dp.roundToPx()
        val width = constraints.maxWidth
        val half = (width - gap) / 2
        val sideBySide = measurables.all { it.maxIntrinsicWidth(Constraints.Infinity) <= half }
        val placeables = if (sideBySide) {
            val height = measurables.maxOf { it.minIntrinsicHeight(half) }
            measurables.map { it.measure(Constraints.fixed(half, height)) }
        } else {
            measurables.map { it.measure(Constraints(minWidth = width, maxWidth = width)) }
        }
        val height = if (sideBySide) placeables.first().height else placeables.sumOf { it.height } + gap
        layout(width, height) {
            var offset = 0
            placeables.forEach {
                if (sideBySide) it.placeRelative(offset, 0) else it.placeRelative(0, offset)
                offset += gap + if (sideBySide) it.width else it.height
            }
        }
    }
}
