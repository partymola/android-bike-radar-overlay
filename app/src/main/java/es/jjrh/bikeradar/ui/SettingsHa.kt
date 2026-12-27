// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.HaFailure
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.HaHealthBus
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.HaStatusDeriver
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.haUrlRefusal
import kotlinx.coroutines.launch

@Composable
fun SettingsHa(navController: NavController, prefs: Prefs) {
    UiTheme {
        SettingsHaBody(navController, prefs)
    }
}

@Composable
private fun SettingsHaBody(navController: NavController, prefs: Prefs) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val creds = remember { HaCredentials(ctx) }
    val haHealth by HaHealthBus.state.collectAsState()
    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    // The fields and whether the token is shown survive the activity being
    // recreated (`SettingsHaConnectionTest.typedFieldsSurviveRecreation`).
    var urlField by rememberSaveable { mutableStateOf(creds.baseUrl) }
    val tokenState = rememberSaveable(saver = TokenTextSaver) { TextFieldState(creds.token) }
    var tokenVisible by rememberSaveable { mutableStateOf(false) }
    var pingResult by remember { mutableStateOf<Result<String>?>(null) }
    var mqttResult by remember { mutableStateOf<Result<String>?>(null) }
    var pinging by remember { mutableStateOf(false) }
    var haConfigured by remember { mutableStateOf(creds.baseUrl.isNotBlank() && creds.token.isNotBlank()) }
    // The (url, token) the current chip is reporting on. Set whenever
    // pingResult is set, cleared when the user edits past it. Lets the
    // chip-clear logic be exact — independent of Compose's recomposition
    // timing or any in-flight ping coroutine.
    var resultForCreds by remember { mutableStateOf<Pair<String, String>?>(null) }

    // Clear chip feedback once the user has typed past the URL/token
    // the chip was reporting on. Comparing pinned values rather than
    // gating on `!pinging` makes the behaviour independent of timing —
    // the chip survives any keystroke that didn't change the inputs the
    // result was for, and an in-flight ping completing later still
    // pins its own result snapshot.
    LaunchedEffect(urlField, tokenState.text.toString()) {
        val pinned = resultForCreds
        if (pinned != null && pinned != (urlField.trim() to tokenState.text.toString().trim())) {
            pingResult = null
            mqttResult = null
            resultForCreds = null
        }
    }

    val savedWithoutTestingMsg = stringResource(R.string.settings_ha_saved_without_testing_toast)
    val configClearedMsg = stringResource(R.string.settings_ha_config_cleared_toast)
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val clearConfiguration = {
        confirmClear = false
        creds.clear()
        prefs.haLastValidatedEpochMs = 0L
        // Reset the onboarding intent flag so a fresh re-trigger (or onbtest
        // variant) shows the chooser again rather than landing on an empty
        // fields form.
        prefs.haIntent = es.jjrh.bikeradar.data.HaIntent.UNSET
        urlField = ""
        tokenState.forget()
        haConfigured = false
        pingResult = null
        mqttResult = null
        resultForCreds = null
        android.widget.Toast.makeText(ctx, configClearedMsg, android.widget.Toast.LENGTH_SHORT).show()
    }
    SettingsHaContent(
        urlField = urlField,
        onUrlChange = { urlField = it },
        tokenState = tokenState,
        tokenVisible = tokenVisible,
        onToggleTokenVisible = { tokenVisible = !tokenVisible },
        pingResult = pingResult,
        mqttResult = mqttResult,
        pinging = pinging,
        haHealth = haHealth,
        haConfigured = haConfigured,
        onBack = { navController.popBackStack() },
        onTestAndSave = {
            val url = urlField.trim()
            val tok = tokenState.text.toString().trim()
            val refusal = haUrlRefusal(url)
            if (refusal != null) {
                // Preserve any previously saved working creds.
                // Pill keeps reflecting actual storage state.
                pingResult = Result.failure(refusal)
                mqttResult = null
                resultForCreds = url to tok
                return@SettingsHaContent
            }
            pinging = true
            scope.launch {
                runHaTest(url, tok, creds, prefs) {
                    urlField.trim() == url && tokenState.text.toString().trim() == tok
                }?.let {
                    pingResult = it.ping
                    mqttResult = it.mqtt
                    resultForCreds = url to tok
                    if (it.ping.isSuccess) haConfigured = true
                }
                pinging = false
            }
        },
        onSaveWithoutTesting = {
            val url = urlField.trim()
            val tok = tokenState.text.toString().trim()
            val refusal = haUrlRefusal(url)
            if (refusal != null) {
                pingResult = Result.failure(refusal)
                mqttResult = null
                resultForCreds = url to tok
                return@SettingsHaContent
            }
            creds.save(url, tok)
            // The "validated" timestamp keys off ping(); a save
            // bypassing test must invalidate it, otherwise any
            // "creds last verified N days ago" cue misleads.
            prefs.haLastValidatedEpochMs = 0L
            prefs.haIntent = es.jjrh.bikeradar.data.HaIntent.YES
            haConfigured = url.isNotBlank() && tok.isNotBlank()
            android.widget.Toast.makeText(ctx, savedWithoutTestingMsg, android.widget.Toast.LENGTH_SHORT).show()
        },
        onClear = { confirmClear = true },
    )

    // Asked first: getting a token back means making a new one in Home Assistant.
    if (confirmClear) {
        ConfirmDangerDialog(
            title = stringResource(R.string.settings_ha_clear_dialog_title),
            body = stringResource(R.string.settings_ha_clear_dialog_body),
            confirmLabel = stringResource(R.string.settings_ha_clear_config),
            onConfirm = clearConfiguration,
            onDismiss = { confirmClear = false },
        )
    }
}

/**
 * Stateless leaf for the HA settings screen. The body owns the saved
 * creds slot, the field-invalidation [LaunchedEffect], and the
 * test/save coroutines; this composable only renders the current
 * state. Snapshot tests can render it without a [LocalContext], a
 * [HaCredentials], or a coroutine scope.
 */
@Composable
internal fun SettingsHaContent(
    urlField: String,
    onUrlChange: (String) -> Unit,
    tokenState: TextFieldState,
    tokenVisible: Boolean,
    onToggleTokenVisible: () -> Unit,
    pingResult: Result<String>?,
    mqttResult: Result<String>?,
    pinging: Boolean,
    haHealth: HaHealth,
    haConfigured: Boolean,
    onBack: () -> Unit,
    onTestAndSave: () -> Unit,
    onSaveWithoutTesting: () -> Unit,
    onClear: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        ) {
            SettingsHeader(stringResource(R.string.settings_ha_title), onBack = onBack)

            // Connection state pill. Same derivation as the home screen's
            // System row and the Settings menu subtitle: stored credentials
            // are setup, not a connection, so they no longer read as one.
            val haStatus = HaStatusDeriver.derive(haConfigured, haHealth)
            ConnectionStateCard(status = haStatus, health = haHealth)

            Spacer(modifier = Modifier.height(14.dp))
            HaField(label = stringResource(R.string.settings_ha_base_url_label)) { fieldModifier ->
                HaUrlInput(value = urlField, onValueChange = onUrlChange, modifier = fieldModifier)
            }
            HaField(label = stringResource(R.string.onboarding_ha_token_label)) { fieldModifier ->
                HaTokenInput(
                    state = tokenState,
                    visible = tokenVisible,
                    onToggleVisible = onToggleTokenVisible,
                    showLabel = stringResource(R.string.settings_ha_show_token),
                    hideLabel = stringResource(R.string.settings_ha_hide_token),
                    modifier = fieldModifier,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            SideBySideOrStacked(
                spacing = 10.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                BrandButton(
                    text = if (pinging) {
                        stringResource(R.string.settings_ha_testing)
                    } else {
                        stringResource(R.string.settings_ha_test_and_save)
                    },
                    enabled = !pinging && urlField.isNotBlank() && tokenState.text.isNotBlank(),
                    onClick = onTestAndSave,
                )
                GhostButton(
                    text = stringResource(R.string.settings_ha_save_without_testing),
                    enabled = urlField.isNotBlank() && tokenState.text.isNotBlank(),
                    onClick = onSaveWithoutTesting,
                )
            }

            // Clear button: removes the stored creds + resets the connected
            // pill. The privacy screen documents this as the off-switch
            // for HA publishing; without it, the only way to disconnect
            // would be uninstalling.
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                GhostButton(
                    text = stringResource(R.string.settings_ha_clear_config),
                    enabled = haConfigured,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onClear,
                )
            }

            if (pingResult != null || mqttResult != null) {
                Spacer(modifier = Modifier.height(10.dp))
                HaTestResult(
                    pingResult = pingResult,
                    mqttResult = mqttResult,
                    fixStyle = TextStyle(color = br.fgMuted, fontSize = 12.sp, lineHeight = 16.sp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }

            // Points at Home Assistant rather than listing ids, because the app
            // cannot know them: HA derives an entity id from the device name
            // and the entity's display name using its own slug rules, and does
            // not use the payload's `object_id`. Reproducing that here would be
            // a second copy of another system's naming rule, free to drift.
            // Two branches, because until a publish has succeeded there is
            // nothing in HA to go and look at, and sending the rider there
            // would have them hunting for entities that do not exist yet.
            SettingsSectionLabel(stringResource(R.string.settings_ha_published_entities))
            Text(
                text = if (haStatus == HaStatus.READY) {
                    stringResource(R.string.settings_ha_entities_look_up_in_ha)
                } else {
                    stringResource(R.string.settings_ha_entities_after_publishing)
                },
                color = br.fgMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )

            Spacer(modifier = Modifier.height(28.dp))
        }
    }
}

@Composable
private fun ConnectionStateCard(status: HaStatus, health: HaHealth) {
    val br = LocalBrColors.current
    val accent = when (status) {
        HaStatus.READY -> br.safe
        HaStatus.UNREACHABLE -> br.caution
        HaStatus.CONFIGURED, HaStatus.NOT_CONFIGURED -> br.fgDim
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(accent.copy(alpha = 0.08f))
            .border(1.dp, accent.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusDot(color = accent, size = 8.dp)
        Column {
            Text(
                // The same word the home row and the Settings menu use. Each
                // of these three surfaces once had its own: READY was
                // "Connected" here, "Connected · MQTT ready" in the menu and
                // "MQTT ready" on the home card, for one state of one link.
                text = stringResource(haStatusLabel(status)),
                color = accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            val subtitle = when (status) {
                HaStatus.NOT_CONFIGURED -> stringResource(R.string.settings_ha_add_url_token)
                HaStatus.UNREACHABLE -> stringResource(
                    R.string.settings_ha_last_error,
                    stringResource(haFailureChip((health as? HaHealth.Error)?.cause ?: HaFailure.UNKNOWN)),
                )
                // Publishing happens at ride edges, so a correct setup sits
                // here for most of a session. It must not claim discovery is
                // active on the strength of a saved token.
                HaStatus.CONFIGURED -> stringResource(R.string.settings_ha_nothing_published_yet)
                HaStatus.READY -> stringResource(R.string.settings_ha_mqtt_discovery_active)
            }
            Text(
                text = subtitle,
                color = br.fgMuted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

/** A label above the [input] it names. */
@Composable
private fun HaField(
    label: String,
    input: @Composable (Modifier) -> Unit,
) {
    val br = LocalBrColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        // The field carries the label for TalkBack (`HaScreensConsistencyTest`).
        Text(
            text = label.uppercase(),
            color = br.fgDim,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 10.sp,
            letterSpacing = 1.0.sp,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Spacer(modifier = Modifier.height(6.dp))
        input(Modifier.fillMaxWidth().semantics { contentDescription = label })
    }
}

/** The children in equal halves of one line, or one under another at full width
 *  when any of them needs more than a half to stay on one line. */
@Composable
private fun SideBySideOrStacked(
    spacing: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val share = (constraints.maxWidth - gap * (measurables.size - 1)) / measurables.size
        val sideBySide = measurables.all { it.maxIntrinsicWidth(Constraints.Infinity) <= share }
        val width = if (sideBySide) share else constraints.maxWidth
        val placeables = measurables.map { it.measure(Constraints.fixedWidth(width)) }
        val height = if (sideBySide) {
            placeables.maxOf { it.height }
        } else {
            placeables.sumOf { it.height } + gap * (placeables.size - 1)
        }
        layout(constraints.maxWidth, height) {
            var offset = 0
            placeables.forEach {
                if (sideBySide) it.placeRelative(offset, 0) else it.placeRelative(0, offset)
                offset += (if (sideBySide) it.width else it.height) + gap
            }
        }
    }
}

@Composable
private fun BrandButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) br.brand else br.bgElev2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (enabled) br.bg else br.fgDim,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun GhostButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(1.dp, br.hairline2, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = if (enabled) br.fg else br.fgDim,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
    }
}
