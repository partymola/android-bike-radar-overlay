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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import es.jjrh.bikeradar.HaFailure
import es.jjrh.bikeradar.HaFailureException
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.HaIntent
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.haUrlRefusal
import kotlinx.coroutines.launch

// ── Home Assistant ───────────────────────────────────────────────────

/** [current] is false while setup shows another step. */
@Composable
internal fun HaStep(onNext: () -> Unit, prefs: Prefs, current: Boolean = true) {
    val ctx = LocalContext.current
    val br = LocalBrColors.current
    val scope = rememberCoroutineScope()
    val creds = remember { HaCredentials(ctx) }

    // The fields survive the activity being recreated
    // (`HaStepConnectionTest.typedFieldsSurviveRecreation`), and a look at
    // another step. A token left showing is hidden again then: the pager keeps
    // a step with a focused field composed, so leaving does not reset it
    // (`OnboardingStepOrderTest.aTypedTokenIsKeptButHiddenOnComingBackFromTheNextStep`,
    // `aTypedTokenIsKeptButHiddenOnReturningFromTheStepBefore`).
    var urlField by rememberSaveable { mutableStateOf(creds.baseUrl) }
    val tokenState = rememberSaveable(saver = TokenTextSaver) { TextFieldState(creds.token) }
    var tokenVisible by remember { mutableStateOf(false) }
    LaunchedEffect(current) { if (!current) tokenVisible = false }
    var pingResult by remember { mutableStateOf<Result<String>?>(null) }
    var mqttResult by remember { mutableStateOf<Result<String>?>(null) }
    var pinging by remember { mutableStateOf(false) }
    val canSubmit = urlField.isNotBlank() && tokenState.text.isNotBlank()
    // A result belongs to the token it was tested with
    // (`HaStepConnectionTest.editingTheTokenAfterATestClearsBothChips`).
    LaunchedEffect(tokenState.text.toString()) {
        pingResult = null
        mqttResult = null
    }
    val savedWithoutTestingMsg = stringResource(R.string.onboarding_ha_saved_without_testing)

    val prefsSnap by prefs.flow.collectAsState(initial = prefs.snapshot())
    // Treat existing saved creds as implicit YES so legacy installs (or
    // anyone who configured HA in Settings) skip the chooser entirely.
    val effectiveIntent = when {
        prefsSnap.haIntent == HaIntent.NO -> HaIntent.NO
        prefsSnap.haIntent == HaIntent.YES || creds.isConfigured() -> HaIntent.YES
        else -> HaIntent.UNSET
    }
    val onContinueSaving: () -> Unit = continueSaving@{
        if (canSubmit) {
            val url = urlField.trim()
            val token = tokenState.text.toString().trim()
            val refusal = haUrlRefusal(url)
            if (refusal != null) {
                pingResult = Result.failure(refusal)
                mqttResult = null
                return@continueSaving
            }
            // A verified time belongs to the values it was earned on.
            if (creds.save(url, token)) prefs.haLastValidatedEpochMs = 0L
            prefs.haIntent = HaIntent.YES
            // 0 means no test has passed since these values were last changed.
            if (prefs.haLastValidatedEpochMs == 0L) {
                android.widget.Toast.makeText(
                    ctx,
                    savedWithoutTestingMsg,
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        onNext()
    }

    val title = stringResource(R.string.onboarding_ha_title)
    Column(modifier = Modifier.fillMaxSize().semantics { paneTitle = title }) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            // No "Optional" mark on this step - the chooser owns the
            // decision now, so duplicating optionality in the hero would
            // suggest a separate skip path that doesn't exist.
            StepHeroBlock(
                icon = Icons.Default.Home,
                tint = Color(0xFFFF8A3D),
                mark = stringResource(R.string.onboarding_step_4_of_5),
                title = title,
                sub = stringResource(R.string.onboarding_ha_sub),
            )
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (effectiveIntent) {
                    HaIntent.UNSET -> HaIntentChooser(
                        onUseHa = { prefs.haIntent = HaIntent.YES },
                        onNotForMe = {
                            prefs.haIntent = HaIntent.NO
                            onNext()
                        },
                    )
                    HaIntent.YES -> HaFieldsBlock(
                        urlField = urlField,
                        onUrlChange = {
                            urlField = it
                            // A result belongs to the address it was tested with.
                            pingResult = null
                            mqttResult = null
                        },
                        tokenState = tokenState,
                        tokenVisible = tokenVisible,
                        onToggleTokenVisible = { tokenVisible = !tokenVisible },
                        pingResult = pingResult,
                        mqttResult = mqttResult,
                        pinging = pinging,
                        canSubmit = canSubmit,
                        onTest = {
                            pinging = true
                            val url = urlField.trim()
                            val tok = tokenState.text.toString().trim()
                            scope.launch {
                                runHaTest(url, tok, creds, prefs) {
                                    urlField.trim() == url && tokenState.text.toString().trim() == tok
                                }?.let {
                                    pingResult = it.ping
                                    mqttResult = it.mqtt
                                }
                                pinging = false
                            }
                        },
                        onChangeIntent = {
                            // Tapping the "change" pill must actually return
                            // the user to the chooser. Without clearing creds
                            // + local field state, `effectiveIntent` keeps
                            // re-deriving YES via the implicit-creds rule and
                            // the pill looks inert for legacy installs.
                            creds.clear()
                            prefs.haLastValidatedEpochMs = 0L
                            urlField = ""
                            tokenState.forget()
                            tokenVisible = false
                            pingResult = null
                            mqttResult = null
                            prefs.haIntent = HaIntent.UNSET
                        },
                    )
                    HaIntent.NO -> HaSkippedCard(
                        onChangeMind = { prefs.haIntent = HaIntent.UNSET },
                    )
                }
                // Only disclose egress once the rider has opted into HA -
                // nothing is sent in the chooser or "not for me" states.
                if (effectiveIntent == HaIntent.YES) {
                    HaStepPrivacyNote()
                }
            }
        }
        // Footer is intent-aware. UNSET: chooser drives nav, no footer.
        // YES with empty/partial fields: dual CTA so the user can still
        // bail via Skip-for-now. YES with both fields filled: only
        // Continue - the user has clearly opted into HA, and Skip-for-now
        // would silently leave typed creds unsaved. A refused address gets the
        // dual CTA too, since Continue cannot get past it
        // (`HaStepConnectionTest.aRefusedAddressOffersSkipForNowUntilItIsEdited`).
        // The "change" pill remains the bail path. NO: single Continue.
        val refused = (pingResult?.exceptionOrNull() as? HaFailureException)?.failure.let {
            it == HaFailure.INSECURE_REFUSED || it == HaFailure.URL_INVALID
        }
        when (effectiveIntent) {
            HaIntent.UNSET -> Unit
            HaIntent.YES -> if (canSubmit && !refused) {
                FooterCta(
                    label = stringResource(R.string.common_continue),
                    enabled = true,
                    onClick = onContinueSaving,
                )
            } else {
                FooterCtaDual(
                    primary = stringResource(R.string.common_continue),
                    secondary = stringResource(R.string.onboarding_skip_for_now),
                    primaryEnabled = canSubmit,
                    onPrimary = onContinueSaving,
                    onSecondary = onNext,
                )
            }
            HaIntent.NO -> FooterCta(
                label = stringResource(R.string.common_continue),
                enabled = true,
                onClick = onNext,
            )
        }
    }
}

@Composable
internal fun HaIntentChooser(onUseHa: () -> Unit, onNotForMe: () -> Unit) {
    val br = LocalBrColors.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        IntentCard(
            title = stringResource(R.string.onboarding_ha_use_title),
            subtitle = stringResource(R.string.onboarding_ha_use_sub),
            filled = true,
            onClick = onUseHa,
        )
        IntentCard(
            title = stringResource(R.string.onboarding_ha_notforme_title),
            subtitle = stringResource(R.string.onboarding_ha_notforme_sub),
            filled = false,
            onClick = onNotForMe,
        )
        Text(
            text = stringResource(R.string.onboarding_ha_change_later),
            color = br.fgDim,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 4.dp, start = 2.dp),
        )
    }
}

@Composable
internal fun IntentCard(
    title: String,
    subtitle: String,
    filled: Boolean,
    onClick: () -> Unit,
) {
    val br = LocalBrColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (filled) br.brand.copy(alpha = 0.12f) else br.bgElev1)
            .border(
                1.dp,
                if (filled) br.brand.copy(alpha = 0.40f) else br.hairline,
                RoundedCornerShape(12.dp),
            )
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(onClick = onClick)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = br.fg,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    color = br.fgMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
            // Trailing chevron makes the tappability obvious - two stacked
            // cards with similar weight read as ambient panels otherwise.
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = br.fgMuted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
internal fun HaFieldsBlock(
    urlField: String,
    onUrlChange: (String) -> Unit,
    tokenState: TextFieldState,
    tokenVisible: Boolean,
    onToggleTokenVisible: () -> Unit,
    pingResult: Result<String>?,
    pinging: Boolean,
    canSubmit: Boolean,
    onTest: () -> Unit,
    onChangeIntent: () -> Unit,
    mqttResult: Result<String>? = null,
) {
    val br = LocalBrColors.current
    // Selected-state pill: keeps the user's pick visible and one tap away
    // from reverting, without taking the screen space a full chooser card
    // would. heightIn ensures a reasonable tap target.
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(br.brand.copy(alpha = 0.12f))
            .border(1.dp, br.brand.copy(alpha = 0.30f), RoundedCornerShape(999.dp))
            .semantics { role = Role.Button }
            .clickable(onClick = onChangeIntent)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.onboarding_ha_using_pill),
            color = br.fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
    Field(label = stringResource(R.string.onboarding_ha_url_label)) { fieldModifier ->
        HaUrlInput(value = urlField, onValueChange = onUrlChange, modifier = fieldModifier)
    }
    Field(
        label = stringResource(R.string.onboarding_ha_token_label),
        hint = stringResource(R.string.onboarding_ha_token_hint),
    ) { fieldModifier ->
        HaTokenInput(
            state = tokenState,
            visible = tokenVisible,
            onToggleVisible = onToggleTokenVisible,
            showLabel = stringResource(R.string.onboarding_ha_show_token),
            hideLabel = stringResource(R.string.onboarding_ha_hide_token),
            modifier = fieldModifier,
        )
    }
    val testEnabled = canSubmit && !pinging
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(br.bgElev2)
            .clickable(enabled = testEnabled, role = Role.Button, onClick = onTest),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Default.FlashOn,
                contentDescription = null,
                tint = if (testEnabled) br.brand else br.fgDim,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text =
                if (pinging) {
                    stringResource(R.string.onboarding_ha_testing)
                } else {
                    stringResource(R.string.onboarding_ha_test_connection)
                },
                color = if (testEnabled) br.fg else br.fgDim,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
    // A refusal comes from the footer's Continue, so the result may be off screen.
    val resultInView = remember { BringIntoViewRequester() }
    LaunchedEffect(pingResult) {
        if (pingResult?.isFailure == true) resultInView.bringIntoView()
    }
    HaTestResult(
        pingResult = pingResult,
        mqttResult = mqttResult,
        fixStyle = TextStyle(color = br.fgDim, fontSize = 11.sp),
        modifier = Modifier.bringIntoViewRequester(resultInView),
    )
    // When fields are incomplete, the dual footer shows a disabled
    // Continue with no inline reason. A muted hint here makes the
    // gating explicit without crowding the populated state.
    if (!canSubmit && pingResult == null) {
        Text(
            text = stringResource(R.string.onboarding_ha_enter_to_continue),
            color = br.fgDim,
            fontSize = 11.sp,
        )
    }
}

@Composable
internal fun HaSkippedCard(onChangeMind: () -> Unit) {
    val br = LocalBrColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(br.bgElev1)
            .border(1.dp, br.hairline, RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        Text(
            text = stringResource(R.string.onboarding_ha_skipped_title),
            color = br.fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.onboarding_ha_skipped_body),
            color = br.fgMuted,
            fontSize = 12.sp,
            lineHeight = 17.sp,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(8.dp))
                .border(1.dp, br.hairline2, RoundedCornerShape(8.dp))
                .semantics { role = Role.Button }
                .clickable(onClick = onChangeMind)
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.onboarding_ha_use_ha_button),
                color = br.fg,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

/**
 * The HA step's "What's sent" disclosure. Extracted (unlike the other steps'
 * inline notes) because [HaStepSnapshotTest] renders the HA leaf composables
 * directly rather than the stateful [HaStep], so this keeps the golden's copy
 * identical to what the real screen shows. Only rendered in the HaIntent.YES
 * state - nothing is sent before the rider opts in.
 */
@Composable
internal fun HaStepPrivacyNote() {
    StepPrivacyNote(
        heading = stringResource(R.string.onboarding_ha_privacy_heading),
        bullets = listOf(
            stringResource(R.string.onboarding_ha_bullet_sends),
            stringResource(R.string.onboarding_ha_bullet_only_ha),
            stringResource(R.string.onboarding_ha_bullet_private),
        ),
    )
}

/** A label above the [input] it names, and an optional hint below. */
@Composable
private fun Field(
    label: String,
    hint: String? = null,
    input: @Composable (Modifier) -> Unit,
) {
    val br = LocalBrColors.current
    Column {
        // The field carries the label for TalkBack (`HaScreensConsistencyTest`).
        Text(
            text = label,
            color = br.fgMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.2.sp,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Spacer(modifier = Modifier.height(6.dp))
        input(Modifier.fillMaxWidth().semantics { contentDescription = label })
        if (hint != null) {
            Spacer(modifier = Modifier.height(5.dp))
            Text(text = hint, color = br.fgDim, fontSize = 11.sp)
        }
    }
}
