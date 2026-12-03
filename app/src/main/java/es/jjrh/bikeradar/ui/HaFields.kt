// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.sp

// The Home Assistant address and token inputs, shared by setup and Settings.
// The modifier carries the field's name for TalkBack (`HaScreensConsistencyTest`).

private val HaFieldTextStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp)

@Composable
private fun haFieldColors(): TextFieldColors {
    val br = LocalBrColors.current
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = br.fg,
        unfocusedTextColor = br.fg,
        focusedBorderColor = br.brand,
        unfocusedBorderColor = br.hairline2,
        cursorColor = br.brand,
        focusedContainerColor = br.bgElev1,
        unfocusedContainerColor = br.bgElev1,
    )
}

@Composable
internal fun HaUrlInput(value: String, onValueChange: (String) -> Unit, modifier: Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        // Example value, not prose: left literal (translators keep the URL).
        placeholder = { Text("https://homeassistant.local:8123", color = LocalBrColors.current.fgDim) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Next,
            autoCorrectEnabled = false,
        ),
        colors = haFieldColors(),
        textStyle = HaFieldTextStyle,
        modifier = modifier,
    )
}

/**
 * While hidden, accessibility services are given the mask, not the token: the
 * secure field alone would hand them the token itself
 * (`theTokenIsMaskedForAccessibilityUntilShown` in `HaStepConnectionTest` and
 * `SettingsHaConnectionTest`). Autofill reads its own property, so a password
 * manager still gets the token, and copy and cut stay blocked even when shown
 * (both pinned in the Settings test).
 */
@Composable
internal fun HaTokenInput(
    state: TextFieldState,
    visible: Boolean,
    onToggleVisible: () -> Unit,
    showLabel: String,
    hideLabel: String,
    modifier: Modifier,
) {
    val br = LocalBrColors.current
    val mask = if (visible) null else "•".repeat(state.text.length)
    OutlinedSecureTextField(
        state = state,
        // Example value, not prose: a sample JWT prefix, left literal.
        placeholder = { Text("eyJ0eXAiOiJKV1QiLCJh…", color = br.fgDim) },
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        trailingIcon = {
            IconButton(onClick = onToggleVisible) {
                Icon(
                    imageVector = if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = if (visible) hideLabel else showLabel,
                    tint = br.fgMuted,
                )
            }
        },
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
            autoCorrectEnabled = false,
        ),
        colors = haFieldColors(),
        textStyle = HaFieldTextStyle,
        modifier = modifier.semantics { if (mask != null) editableText = AnnotatedString(mask) },
    )
}

/** Empties the field and its undo history, so Ctrl+Z cannot bring a cleared
 *  token back (`HaFieldsTest`). */
internal fun TextFieldState.forget() {
    clearText()
    undoState.clearHistory()
}

/** Keeps only the text: the default saver also keeps the undo history, which
 *  holds a token the rider has replaced (`HaFieldsTest`). */
internal val TokenTextSaver = Saver<TextFieldState, String>(
    save = { it.text.toString() },
    restore = { TextFieldState(it) },
)
