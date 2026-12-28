// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** [content] on the app's background, for a picture: without one the light
 *  text and translucent layers are drawn on an empty bitmap. */
@Composable
internal fun OnAppBackground(content: @Composable () -> Unit) {
    UiTheme {
        Box(modifier = Modifier.background(LocalBrColors.current.bg)) { content() }
    }
}
