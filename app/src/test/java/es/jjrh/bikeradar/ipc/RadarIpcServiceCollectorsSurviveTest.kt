// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ipc

import es.jjrh.bikeradar.testutil.RepoFiles
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * A throw must not be able to end either cross-app collector.
 *
 * The failure is silent and permanent rather than noisy. An exception escaping
 * a `collect` body cancels that coroutine, and the SupervisorJob then keeps the
 * service alive with nothing to restart it, so either every consumer's stream
 * stops for good or revalidation stops and an app the rider revoked carries on
 * receiving frames. Nothing raises: the exception dies with the Job.
 *
 * Two halves, because neither is worth anything alone. The first drives a throw
 * through the wrapper. The second reads the source, because no Robolectric test
 * can make `broadcast` or `revalidate` actually throw, so nothing else could
 * tell whether the collectors use the wrapper at all - which is the half that
 * would silently stop being true.
 */
@RunWith(RobolectricTestRunner::class)
class RadarIpcServiceCollectorsSurviveTest {

    private fun service() = Robolectric.buildService(RadarIpcService::class.java).create().get()

    @Test
    fun aThrowingTurnDoesNotPropagate() {
        var ran = false

        service().survive("feed") {
            ran = true
            throw IllegalStateException("the package manager died")
        }

        assertTrue("the block must have run", ran)
    }

    @Test
    fun anErrorIsSwallowedToo() {
        // `Exception` is the narrowing that looks harmless and is not: an
        // `Error` from deep in the framework ends the collector just as
        // permanently, and reads to a rider exactly the same way.
        service().survive("revalidation") { throw StackOverflowError() }
    }

    @Test
    fun cancellationStillPropagates() {
        // Teardown cancels the scope, and swallowing that would leave a
        // collector running against a service that has gone.
        val s = service()

        assertThrows(CancellationException::class.java) {
            s.survive("feed") { throw CancellationException("service stopping") }
        }
    }

    @Test
    fun bothCollectorsRunTheirTurnThroughIt() {
        val text = RepoFiles.mainSource("ipc/RadarIpcService.kt").readText()

        // Comments stripped first: `survive(` appears in this file's own prose
        // about the wrapper, and a substring test over raw source would accept
        // a collector that only mentions it.
        val code = text.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .filterNot { it.startsWith("import ") }
            .joinToString("\n")

        // Any launch or async, however it is spelled, so a third collector
        // cannot arrive unseen.
        assertEquals(
            "the service should launch exactly the feed and the revalidation",
            2,
            Regex("""\b(launch|async)""").findAll(code).count(),
        )
        // A collector that does not wrap its turn dies on the first throw,
        // permanently and silently. A wrapper outside the collect is no help.
        assertEquals(
            "each collect must wrap its turn",
            2,
            Regex("""\.collect(Latest)?\s*\{\s*survive\(""").findAll(code).count(),
        )
    }
}
