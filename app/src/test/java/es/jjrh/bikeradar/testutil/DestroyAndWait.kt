// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import android.os.Looper
import es.jjrh.bikeradar.BikeRadarService
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/** Destroys the service and waits until none of its own coroutines runs. A
 *  tick still in flight would write into the next test's files. */
fun ServiceController<BikeRadarService>.destroyAndWait() {
    destroy()
    get().awaitCoroutines()
}

/** For a service created by calling onCreate directly. */
fun BikeRadarService.destroyAndWait() {
    onDestroy()
    awaitCoroutines()
}

/** The wait alone, for a test that checks the stop itself before anything
 *  else runs. */
fun BikeRadarService.awaitCoroutines() {
    val job = scope.coroutineContext.job
    val deadline = System.currentTimeMillis() + 5_000L
    while (!job.isCompleted) {
        check(System.currentTimeMillis() < deadline) { "the service's coroutines outlived it" }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(1)
    }
}
