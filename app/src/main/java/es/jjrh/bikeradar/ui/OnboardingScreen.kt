// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import es.jjrh.bikeradar.R
import es.jjrh.bikeradar.data.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Setup's screens as [Prefs.setupScreen] stores them; the pager's steps follow
// on from FIRST_STEP. An update that adds, drops or reorders one moves a rider
// who is part-way through.
private const val DEMO = 0
private const val VOLUME = 1
private const val FIRST_STEP = 2

/**
 * Mockup-fidelity onboarding pager, after the sound demo and the alert volume.
 * Five-step structure:
 * Permissions -> Pair devices -> Radar position -> Home Assistant (optional) ->
 * Connect your eBike.
 *
 * Closed part-way, it reopens on the screen the rider left, or on Permissions
 * if the rider was past it and Nearby devices is no longer granted
 * (`OnboardingResumeTest`).
 *
 * Each page continues to its own fixed index, never `currentPage + 1`: a page
 * sliding out is still composed and its Continue still answers
 * (`OnboardingStepOrderTest`).
 *
 * Top: progress bar (5 segments) + Skip on the right.
 * Each step: StepHero(icon, tint) -> Mark / H1 / Sub -> step body ->
 * sticky FooterCta. The eBike step uses `Last step` instead of `Step N
 * of 5` because it's terminal.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun OnboardingScreen(
    navController: NavController,
    prefs: Prefs,
    onFinished: () -> Unit,
) {
    UiTheme {
        OnboardingScreenBody(navController, prefs, onFinished)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OnboardingScreenBody(
    navController: NavController,
    prefs: Prefs,
    onFinished: () -> Unit,
) {
    val br = LocalBrColors.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    // Where setup opens with no saved state to restore. Permissions holds
    // Continue until its required grant is there, and Android can take the
    // grant back between launches.
    val reopenOn = remember {
        val left = prefs.setupScreen
        if (left > FIRST_STEP && PERMISSIONS.any { it.required && !isSpecGranted(ctx, it) }) FIRST_STEP else left
    }
    val pagerState = rememberPagerState(initialPage = (reopenOn - FIRST_STEP).coerceAtLeast(0), pageCount = { 5 })
    var demoDone by rememberSaveable { mutableStateOf(reopenOn >= VOLUME) }
    var volumeDone by rememberSaveable { mutableStateOf(reopenOn >= FIRST_STEP) }

    val screen = when {
        !demoDone -> DEMO
        !volumeDone -> VOLUME
        else -> FIRST_STEP + pagerState.currentPage
    }
    LaunchedEffect(screen) { prefs.setupScreen = screen }

    BackHandler(enabled = pagerState.currentPage > 0) {
        scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
    }
    // Back walks the way Continue came: first step to volume, volume to demo.
    BackHandler(enabled = volumeDone && pagerState.currentPage == 0) { volumeDone = false }
    BackHandler(enabled = demoDone && !volumeDone) { demoDone = false }

    // A tap is swallowed within the double-tap timeout of the lift of the last
    // tap that went through, for that long each time setup appears or its
    // window regains focus, and
    // while a step slides: whatever the first tap pressed, the riding-aid
    // notice, the dashcam picker, the coordinate dialog or a permission prompt
    // included, can leave a setup control under the finger. The first tap while
    // the window has no focus, such as one into the other half of a split
    // screen, is dropped on purpose too, and opens the same window. Not saved,
    // so a restore arms it again. The second tap of every double tap is dropped
    // on purpose, so a double tap in the Home Assistant fields selects no word
    // (a long press still selects), and a drag that starts inside the window is
    // dropped too. Only taps open it; TalkBack and keyboard activation pass
    // untouched (`OnboardingDoubleTapTest`, `OnboardingSlowSlideTest`,
    // `OnboardingStepOrderTest`). A swallowed tap does not restart it, so the
    // third tap of a fast triple tap acts once it is past the first's timeout,
    // deliberately (`aThirdTapPastTheTimeoutOfTheFirstMovesOn`).
    val doubleTapMs = LocalViewConfiguration.current.doubleTapTimeoutMillis
    val windowInfo = LocalWindowInfo.current
    val focused = windowInfo.isWindowFocused
    var arriving by remember { mutableStateOf(true) }
    LaunchedEffect(focused) {
        arriving = true
        if (focused) {
            delay(doubleTapMs)
            arriving = false
        }
    }

    Box(
        modifier = Modifier.fillMaxSize().pointerInput(pagerState) {
            var lastTapUpMs: Long? = null
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val timeoutMs = viewConfiguration.doubleTapTimeoutMillis
                val swallow = arriving || pagerState.isScrollInProgress || lastTapUpMs.let { it != null && down.uptimeMillis - it < timeoutMs }
                val unfocusedTap = arriving && !windowInfo.isWindowFocused
                if (swallow) down.consume()
                var isTap = true
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (swallow) event.changes.forEach { it.consume() }
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change != null && (change.position - down.position).getDistance() > viewConfiguration.touchSlop) isTap = false
                    if (event.changes.none { it.pressed }) {
                        if (isTap && (!swallow || unfocusedTap)) lastTapUpMs = event.changes.maxOf { it.uptimeMillis }
                        if (isTap && unfocusedTap) arriving = false
                        break
                    }
                }
            }
        },
    ) {
        // The sound demo, then the volume, come first, ahead of the numbered
        // steps, so they are not among them. Riders already past onboarding
        // find both in Settings instead.
        when {
            !demoDone -> SoundDemoScreen(prefs = prefs, mark = R.string.sound_demo_mark, onDone = { demoDone = true }, followsAlertDistance = false)
            !volumeDone -> AlertVolumeScreen(prefs = prefs, mark = R.string.sound_demo_mark, onDone = { volumeDone = true })
            else -> Column(modifier = Modifier.fillMaxSize().background(br.bg).systemBarsPadding()) {
                // Top bar: progress + Skip
                TopProgress(currentPage = pagerState.currentPage, onSkip = onFinished)

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                    userScrollEnabled = false,
                ) { page ->
                    when (page) {
                        0 -> PermissionsStep(
                            prefs = prefs,
                            onContinue = { scope.launch { pagerState.animateScrollToPage(1) } },
                        )
                        1 -> PairingStep(
                            navController = navController,
                            prefs = prefs,
                            onFinish = { scope.launch { pagerState.animateScrollToPage(2) } },
                        )
                        2 -> RadarPositionStep(
                            prefs = prefs,
                            onContinue = { scope.launch { pagerState.animateScrollToPage(3) } },
                        )
                        3 -> HaStep(
                            onNext = { scope.launch { pagerState.animateScrollToPage(4) } },
                            prefs = prefs,
                            current = pagerState.currentPage == page,
                        )
                        4 -> EBikeStep(
                            prefs = prefs,
                            onFinish = onFinished,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun TopProgress(currentPage: Int, onSkip: () -> Unit) {
    val br = LocalBrColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // A minimum, so a large font grows the bar instead of clipping Skip.
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (i in 0..4) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (i <= currentPage) br.brand else br.hairline2),
                )
            }
        }
        // A button at full touch height, not a text link: it ends setup
        // (`OnboardingSkipButtonTest`). Ordered after the step's content so
        // TalkBack reaches it last. The step is not its sibling, so the index
        // alone does not settle that; on an emulator running TalkBack, focus
        // reached the step before Skip setup. `OnboardingAccessibilityTest`
        // pins the index only.
        Box(
            modifier = Modifier
                .semantics { traversalIndex = 1f }
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onSkip)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.onboarding_skip_setup),
                color = br.fgMuted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}
