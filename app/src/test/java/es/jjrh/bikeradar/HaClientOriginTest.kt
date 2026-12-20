// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.RepoFiles
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The origin block on every discovery config. Home Assistant accepts only
 * `name`, `sw_version` and `support_url` in it and drops a whole config whose
 * origin fails that schema; configs are retained, so one bad key would take
 * every entity the app has down from the next HA restart. Robolectric for
 * org.json.
 */
@RunWith(RobolectricTestRunner::class)
class HaClientOriginTest {

    /** Each discovery publisher by name, so the guard below and the configs
     *  checked come from one list: a name cannot be added without its call. */
    private val publishers: Map<String, suspend RecordingHaClient.() -> Unit> = mapOf(
        "publishBatteryDiscovery" to { publishBatteryDiscovery("tail_unit_8", "Tail Unit 8") },
        "publishFrontModeDiscovery" to { publishFrontModeDiscovery("front_unit_2", "Front Unit 2") },
        "publishClosePassDiscovery" to { publishClosePassDiscovery("tail_unit_8", "Tail Unit 8") },
        "publishRideSummaryDiscovery" to { publishRideSummaryDiscovery("tail_unit_8", "Tail Unit 8") },
        "publishEBikeLockDiscovery" to { publishEBikeLockDiscovery() },
        "publishEBikeBatteryDiscovery" to { publishEBikeBatteryDiscovery() },
        "publishRideFinalDiscovery" to { publishRideFinalDiscovery("tail_unit_8", "Tail Unit 8") },
    )

    /** Every discovery config the client publishes, read off the wire. */
    private fun publishedConfigs(): List<Pair<String, JSONObject>> = runBlocking {
        val client = RecordingHaClient()
        for (publish in publishers.values) publish(client)
        client.sends.filter { it.first.startsWith("homeassistant/") && it.first.endsWith("/config") }
            .map { it.first to JSONObject(it.second) }
    }

    @Test
    fun everyDiscoveryConfigNamesTheAppAsItsOrigin() {
        val configs = publishedConfigs()
        // battery, front mode, close pass, thirteen ride-summary sensors, lock,
        // drive battery, each finished ride
        assertEquals(19, configs.size)
        for ((topic, payload) in configs) {
            val origin = payload.getJSONObject("origin")
            assertEquals(topic, setOf("name", "support_url"), origin.keys().asSequence().toSet())
            assertEquals(topic, "Bike Radar", origin.getString("name"))
            assertEquals(topic, "https://github.com/partymola/android-bike-radar-overlay", origin.getString("support_url"))
        }
    }

    @Test
    fun everyDiscoveryPublisherIsCoveredAbove() {
        val inClient = Regex("""suspend fun (publish\w*Discovery)\(""")
            .findAll(RepoFiles.mainSource("HaClient.kt").readText())
            .map { it.groupValues[1] }
            .toSet()
        assertEquals(
            "a discovery publisher the origin test does not call; add it, with its call, to `publishers`",
            inClient,
            publishers.keys,
        )
    }
}
