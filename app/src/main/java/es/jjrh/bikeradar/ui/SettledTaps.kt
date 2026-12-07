// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.view.ViewTreeObserver
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
 * resumed), and not while [arriving]: the double-tap timeout after a change,
 * which covers a phone with animations off, and after the window gains focus.
 * So the second tap of a double tap cannot act on the screen it left, on
 * whatever the next one has under the finger, the riding-aid notice's button
 * included, or on the screen a closing dialog uncovers. The whole gesture is
 * dropped; TalkBack and keys pass untouched (`LeaveOnceDoubleTapTest`,
 * `ScreenRegainsFocusDoubleTapTest`, `ScreenRegainsFocusKeyTest`).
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

/**
 * Material3's AlertDialog, ignoring touches on it and outside it for the
 * double-tap timeout after it first shows. A dialog is a window of its own,
 * outside the graph's [settledTapsOnly], so the second tap of the double tap
 * that opened it would land on whatever option or button is under the finger,
 * or close it. The window, not the modifier, handles a tap outside the dialog.
 * TalkBack and keys pass (`DialogDoubleTapTest`). Every dialog in the app goes
 * through this one (`SettledAlertDialogOnlyTest`).
 */
@Composable
internal fun SettledAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
) {
    val armedMs = LocalViewConfiguration.current.doubleTapTimeoutMillis
    val arming = remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(armedMs)
        arming.value = false
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        // Material3 puts this modifier on the box holding the whole dialog, its buttons included.
        modifier = Modifier.settledTapsOnly(key = Unit) { !arming.value },
        dismissButton = dismissButton,
        title = title,
        text = text,
        properties = DialogProperties(dismissOnClickOutside = !arming.value),
    )
}

private object NoValueYet

/** True for the double-tap timeout after the screen on show changes, and after its window gains focus. */
@Composable
internal fun rememberArriving(navController: NavController): State<Boolean> = rememberArriving(shown = navController.currentBackStackEntryAsState().value?.id ?: NoValueYet)

/** One window, which each arrival restarts, so an earlier one's end never cuts a later one short. */
private class Arrival(private val scope: CoroutineScope, private val lengthMs: Long) {
    val arriving = mutableStateOf(false)
    private var clearing: Job? = null

    fun arm() {
        arriving.value = true
        clearing?.cancel()
        clearing = scope.launch {
            delay(lengthMs)
            arriving.value = false
        }
    }
}

/**
 * True for the double-tap timeout after [shown] changes from one value to
 * another, not when it first gets one, and after each time the window gains
 * focus, at launch too: a dialog closing, or the app coming to the front, puts
 * this window under the finger (`ScreenRegainsFocusDoubleTapTest`,
 * `NoScreenBeforeTheNoticeTest`).
 */
@Composable
internal fun rememberArriving(shown: Any?): State<Boolean> {
    val arrivalMs = LocalViewConfiguration.current.doubleTapTimeoutMillis
    val scope = rememberCoroutineScope()
    val arrival = remember { Arrival(scope, arrivalMs) }
    var previous by remember { mutableStateOf<Any?>(NoValueYet) }
    LaunchedEffect(shown) {
        val first = previous === NoValueYet
        previous = shown
        if (!first) arrival.arm()
    }
    // A listener, not LocalWindowInfo.isWindowFocused, whose change reaches an effect a frame late.
    val view = LocalView.current
    DisposableEffect(view) {
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (focused) arrival.arm() }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        // Read again: attaching merges a view's own observer into the window's and kills it.
        onDispose { view.viewTreeObserver.let { if (it.isAlive) it.removeOnWindowFocusChangeListener(listener) } }
    }
    return arrival.arriving
}
