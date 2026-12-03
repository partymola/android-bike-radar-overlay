// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.text.TextLayoutResult

/** The text a field lays out: for a masked field, the mask rather than what it holds. */
fun drawnText(node: SemanticsNodeInteraction): String {
    val layouts = mutableListOf<TextLayoutResult>()
    node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
    return layouts.single().layoutInput.text.text
}

/** The text a field gives accessibility services. */
fun accessibleText(node: SemanticsNodeInteraction): String = node.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
