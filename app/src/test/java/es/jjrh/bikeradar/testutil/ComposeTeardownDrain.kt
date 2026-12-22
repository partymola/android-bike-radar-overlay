// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.testutil

import android.os.Looper
import org.junit.rules.ExternalResource
import org.robolectric.Shadows.shadowOf

/**
 * Runs what a compose rule's teardown leaves on the main looper, before
 * Robolectric empties it. Disposing a focused text field writes snapshot
 * state, and Compose sends that write on through `AndroidUiDispatcher.Main`,
 * which posts to the main looper once and waits for the post to run. The
 * dispatcher outlives the test and the post does not, so without this rule
 * nothing dispatched to it runs again in that test JVM, and a screen composed
 * outside a compose rule, as `captureRoboImage { }` does, never runs its
 * effects (`ComposeTeardownDrainTest`).
 *
 * Every test class that leaves a text field focused declares it outside its
 * compose rule: `@get:Rule(order = 0)`, with the compose rule at `order = 1`.
 * `MainActivitySmokeTest`, which destroys a composed activity with no compose
 * rule, declares it too.
 */
class ComposeTeardownDrain : ExternalResource() {
    override fun after() = shadowOf(Looper.getMainLooper()).idle()
}
