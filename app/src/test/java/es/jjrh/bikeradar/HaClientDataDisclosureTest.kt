// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Guards the [DataDisclosure] anchor against drift. The anchor is the single
 * source of truth the privacy disclosures key off (see
 * `scripts/privacy-disclosure-check.sh` and the Settings → Privacy screen).
 *
 * The completeness test reads [HaClient]'s source and fails if it publishes a
 * namespaced data topic whose family is not registered in the anchor - so a
 * new `publishMqtt("$NS/$slug/foo", ...)` cannot ship until `foo` is added
 * to [DataDisclosure.outbound], which in turn forces a Privacy-screen update
 * (enforced by `scripts/privacy-disclosure-check.sh`). This test runs in
 * `testDebugUnitTest`, so CI catches the drift. Robolectric for the JSON the
 * device-block test reads.
 */
@RunWith(RobolectricTestRunner::class)
class HaClientDataDisclosureTest {

    @Test
    fun everyOutboundTopicFamilyIsRegisteredInTheAnchor() {
        val source = readMainSource("HaClient.kt")
        // Whole "$NS/..." literals, in either interpolation form - the brace
        // form is already used elsewhere in that file for entity ids, so a
        // topic written that way must not slip past. A concatenated topic
        // ("$NS/" + seg) still would; the non-empty assertion below catches
        // only total silence, not that case.
        val families = Regex("\"\\\$\\{?NS\\}?/[^\"]*\"")
            .findAll(source)
            .map { it.value.trim('"') }
            .map { normaliseFamily(it) }
            .filter { it.isNotEmpty() && it != "_probe" }
            .toSet()

        assertTrue(
            "found no namespaced topic literals in HaClient - the scan pattern no longer " +
                "matches how topics are written, so this guard is passing vacuously",
            families.isNotEmpty(),
        )

        val registered = DataDisclosure.outbound.map { it.topicFamily }.toSet()
        val undisclosed = families - registered
        assertTrue(
            "HaClient publishes outbound topic families absent from DataDisclosure.outbound: " +
                "$undisclosed. Register each in the anchor AND disclose it in SettingsPrivacy.kt.",
            undisclosed.isEmpty(),
        )
    }

    @Test
    fun theDeviceBlockCarriesOnlyTheFieldsItDiscloses() {
        // Every discovery config carries this block, so a field added to it
        // reaches Home Assistant with no topic of its own for the scan above.
        val client = HaClient(baseUrl = "https://h.example", token = "tok")
        val payloads = listOf(client.buildClosePassDiscoveryPayload("rearvue8", "RearVue8")) +
            client.buildRideSummaryDiscoveryPayloads("rearvue8", "RearVue8").map { it.second }
        for (payload in payloads) {
            assertEquals(
                setOf("identifiers", "name", "manufacturer", "model", "via_device"),
                payload.getJSONObject("device").keys().asSequence().toSet(),
            )
        }
    }

    @Test
    fun anchorEntriesAreWellFormedAndUnique() {
        val outbound = DataDisclosure.outbound
        assertTrue("anchor must not be empty", outbound.isNotEmpty())
        outbound.forEach {
            assertTrue("blank topicFamily in $it", it.topicFamily.isNotBlank())
            assertTrue("blank category in $it", it.category.isNotBlank())
            assertTrue("blank disclosureKeyword in $it", it.disclosureKeyword.isNotBlank())
        }
        val families = outbound.map { it.topicFamily }
        assertEquals("duplicate topicFamily in anchor", families.size, families.toSet().size)
    }

    /** Reduce a topic literal to its anchor family: drop the `$NS/` prefix, a
     *  trailing `/last`, any `$slug` segment, and flatten remaining `/` to `_`. */
    private fun normaliseFamily(topic: String): String = topic.removePrefix("\$NS/")
        .removeSuffix("/last")
        .replace("\${slug}/", "")
        .replace("\$slug/", "")
        .replace("\${slug}", "")
        .replace("\$slug", "")
        .replace("/", "_")

    private fun readMainSource(fileName: String): String = RepoFiles.mainSource(fileName).readText()
}
