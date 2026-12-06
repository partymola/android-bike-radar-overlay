// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import kotlinx.coroutines.delay

/**
 * The length of each fade in the app's navigation graph, rather than
 * navigation's default 700 ms. [settledTapsOnly] ignores touches while one
 * runs, so it is kept to the double-tap timeout, the time they are ignored for
 * anyway: a longer fade leaves a rider's next tap doing nothing for longer
 * (`LeaveOnceDoubleTapTest.aTapPastTheFadeLands`).
 */
internal const val SCREEN_FADE_MS = 300

/**
 * For the app's navigation graph: lets a touch through only once the screen on
 * show has settled. Not while one screen fades out and the next fades in, each
 * fade [SCREEN_FADE_MS] at normal animation speed (the destination is not yet
 * resumed), and not while [arriving], the double-tap timeout after a change,
 * which covers a phone with animations off. So the second tap of a double tap
 * cannot act on the screen it left or on whatever the next one has under the
 * finger, the riding-aid notice's button included. The whole gesture is
 * dropped; TalkBack passes untouched (`LeaveOnceDoubleTapTest`).
 */
internal fun Modifier.settledTapsOnly(navController: NavController, arriving: State<Boolean>): Modifier = settledTapsOnly(key = navController) {
    navController.currentBackStackEntry?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true && !arriving.value
}

/** Drops each whole gesture that starts while [settled] is false; TalkBack passes untouched. */
internal fun Modifier.settledTapsOnly(key: Any, settled: () -> Boolean): Modifier = pointerInput(key) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (settled()) return@awaitEachGesture
        down.consume()
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}

private object NoValueYet

/** True for the double-tap timeout after the screen on show changes; not at launch. */
@Composable
internal fun rememberArriving(navController: NavController): State<Boolean> = rememberArriving(shown = navController.currentBackStackEntryAsState().value?.id ?: NoValueYet)

/** True for the double-tap timeout after [shown] changes from one value to another; not when it first gets one. */
@Composable
internal fun rememberArriving(shown: Any?): State<Boolean> {
    val arrivalMs = LocalViewConfiguration.current.doubleTapTimeoutMillis
    var previous by remember { mutableStateOf<Any?>(NoValueYet) }
    val arriving = remember { mutableStateOf(false) }
    LaunchedEffect(shown) {
        val first = previous === NoValueYet
        previous = shown
        if (first) return@LaunchedEffect
        arriving.value = true
        delay(arrivalMs)
        arriving.value = false
    }
    return arriving
}
