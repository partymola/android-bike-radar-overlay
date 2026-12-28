// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Intent
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Proxy contract test for [ScreenshotCaptureService]'s start/stop ordering.
 *
 * On API 31-33 a service started via startForegroundService() MUST call
 * startForeground() within ~5 s or the framework throws
 * ForegroundServiceDidNotStartInTimeException. Every early-exit path in
 * onStartCommand that runs BEFORE beginProjection (STOP, invalid/missing
 * extras, unknown action) used to call stopSelf() without ever entering
 * foreground - a latent crash on those API levels.
 *
 * Robolectric does NOT enforce the real FGS timer, so these tests cannot
 * reproduce the crash. Instead they pin the CONTRACT that prevents it: each
 * early-exit path must enter THEN exit foreground (startForeground() followed
 * by stopForeground()) and stop itself. We assert via `isForegroundStopped`
 * because the helper removes the notification with STOP_FOREGROUND_REMOVE
 * (which the shadow clears), so the notification object itself is not a
 * reliable signal. Crucially this discriminates fixed from broken: before the
 * fix these paths did a bare stopSelf() with no foreground lifecycle at all,
 * so `isForegroundStopped` is false and the assertions fail.
 *
 * The valid-projection happy path is intentionally not covered here: it needs
 * a shadowed MediaProjection, which is out of scope for this contract fence.
 */
@RunWith(RobolectricTestRunner::class)
class ScreenshotCaptureServiceTest {

    @Test
    fun everyEarlyExitEntersForegroundThenStops() {
        val actions = listOf(
            // With no result extras, resultCode defaults to 0 and resultData is
            // null, so onStartCommand bails before beginProjection.
            "missing extras" to ScreenshotCaptureService.ACTION_START,
            // Delivered via startForegroundService(), so the timer runs here too.
            "stop" to ScreenshotCaptureService.ACTION_STOP,
            "unknown action" to "es.jjrh.bikeradar.NOT_A_REAL_ACTION",
        )
        for ((name, startAction) in actions) {
            val intent = Intent().apply { action = startAction }
            val service = Robolectric.buildService(ScreenshotCaptureService::class.java, intent).create().startCommand(0, 1).get()

            assertTrue("$name must enter then exit foreground, not a bare stopSelf", shadowOf(service).isForegroundStopped)
            assertTrue("$name must stop the service after foregrounding", shadowOf(service).isStoppedBySelf)
        }
    }
}
