// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Guards on the [HaClient] entrypoints that have no business hitting the
 * network: empty-credential and malformed-URL paths must short-circuit
 * BEFORE any HttpURLConnection is opened. A regression here ships as
 * "phone tries to talk to localhost on every overtake" — a battery,
 * privacy, and stability footgun.
 *
 * The full publish path is exercised live; this layer only verifies the
 * "don't even try" branches that would otherwise be silent.
 */
@RunWith(RobolectricTestRunner::class)
class HaClientGuardsTest {

    @Test
    fun isConfiguredFalseForEmpty() {
        assertFalse(HaClient(baseUrl = "", token = "").isConfigured())
    }

    @Test
    fun isConfiguredFalseForBlankWhitespace() {
        assertFalse(HaClient(baseUrl = "   ", token = "tok").isConfigured())
        assertFalse(HaClient(baseUrl = "https://h", token = "  ").isConfigured())
    }

    @Test
    fun isConfiguredTrueWhenBothPresent() {
        assertTrue(HaClient(baseUrl = "https://h.example", token = "tok").isConfigured())
    }

    @Test
    fun publishMqttReturnsFalseWhenUnconfigured() = runTest {
        val client = HaClient(baseUrl = "", token = "")
        assertFalse(client.publishMqtt("topic", "payload", retain = false))
    }

    @Test
    fun publishMqttReturnsFalseForCleartextWanUrl() = runTest {
        // 8.8.8.8 is a non-LAN address; HaUrlPolicy must refuse cleartext
        // bearer-token transmission to it. publishMqtt should bail before
        // opening a connection.
        val client = HaClient(baseUrl = "http://8.8.8.8", token = "tok")
        assertFalse(client.publishMqtt("topic", "payload", retain = false))
    }

    @Test
    fun publishMqttReturnsFalseForMalformedUrl() = runTest {
        val client = HaClient(baseUrl = "not a url at all", token = "tok")
        assertFalse(client.publishMqtt("topic", "payload", retain = false))
    }

    @Test
    fun pingFailsWhenUnconfigured() = runTest {
        val r = HaClient(baseUrl = "", token = "").ping()
        assertTrue(r.isFailure)
    }

    @Test
    fun probeMqttServiceFailsWhenUnconfigured() = runTest {
        val r = HaClient(baseUrl = "", token = "").probeMqttService()
        assertTrue(r.isFailure)
    }

    @Test
    fun publishBatteryDiscoveryReturnsFalseWhenUnconfigured() = runTest {
        val client = HaClient(baseUrl = "", token = "")
        assertFalse(client.publishBatteryDiscovery("tail_unit_8", "Tail Unit 8"))
    }

    @Test
    fun publishBatteryStateReturnsFalseWhenUnconfigured() = runTest {
        val client = HaClient(baseUrl = "", token = "")
        assertFalse(client.publishBatteryState("tail_unit_8", 75))
    }

    @Test
    fun publishClosePassDiscoveryReturnsFalseWhenUnconfigured() = runTest {
        val client = HaClient(baseUrl = "", token = "")
        assertFalse(client.publishClosePassDiscovery("tail_unit_8", "Tail Unit 8"))
    }

    @Test
    fun closePassDiscoveryPayloadOmitsValueTemplate() {
        // Regression test for the v0.6.0 close-pass bug: a `value_template`
        // rendering to a bare string caused HA's MQTT-event integration
        // to drop every event with "No valid JSON event payload detected".
        // The published event JSON already has a top-level `event_type`
        // field, so the integration parses it natively when no template
        // is set.
        val payload = HaClient(baseUrl = "https://h.example", token = "tok")
            .buildClosePassDiscoveryPayload("tail_unit_8", "Tail Unit 8")
        assertFalse(
            "value_template breaks HA's mqtt event entity",
            payload.has("value_template"),
        )
        // Sanity: the discovery still lists close_pass as an accepted
        // event type, otherwise the integration rejects events whose
        // event_type isn't in the configured set.
        val eventTypes = payload.getJSONArray("event_types")
        assertTrue(
            "event_types must include close_pass",
            (0 until eventTypes.length()).any { eventTypes.getString(it) == "close_pass" },
        )
        // Keeps the two in step so a future edit cannot move one without the
        // other. It is NOT what fixes the entity id: with `has_entity_name`
        // set on a named device, HA builds the id from the device name plus
        // the entity's display name and does not use `object_id` at all. The
        // published ride-summary ids show it: they read `..._close_passes` and
        // `..._peak_closing_speed` (the display names) rather than
        // `close_pass_count` / `peak_closing_kmh` (the object_ids). Never
        // claim HA binds entity_id to object_id - it is false, and this
        // assertion is not evidence for it.
        assertEquals(
            "unique_id and object_id must stay in step",
            payload.getString("unique_id"),
            payload.getString("object_id"),
        )
        // event-state and attributes share the topic; if they ever
        // diverge HA can't correlate the event with its payload.
        assertEquals(
            "state_topic must equal json_attributes_topic",
            payload.getString("state_topic"),
            payload.getString("json_attributes_topic"),
        )
    }

    @Test
    fun theHaDeviceIsNamedForTheApp() {
        // HA builds a new install's entity ids from this name, so it decides
        // `sensor.bike_radar_tail_unit_8_...`. Every family shares one device.
        val client = HaClient(baseUrl = "https://h.example", token = "tok")
        val names = listOf(client.buildClosePassDiscoveryPayload("tail_unit_8", "Tail Unit 8")) +
            client.buildRideSummaryDiscoveryPayloads("tail_unit_8", "Tail Unit 8").map { it.second }
        for (payload in names) {
            val device = payload.getJSONObject("device")
            assertEquals("Bike Radar Tail Unit 8", device.getString("name"))
            // The identity HA groups an existing install's entities under. A
            // change here moves every rider's entities to a new device.
            assertEquals("bikeradar_tail_unit_8", device.getJSONArray("identifiers").getString(0))
            assertEquals(1, device.getJSONArray("identifiers").length())
            assertEquals("bikeradar_reader", device.getString("via_device"))
        }
    }

    @Test
    fun rideSummaryDiscoveryUsesPayloadNoneSentinel() {
        // Regression test for the ride-summary "no value" bug: numeric
        // sensors with no data (peak_closing_kmh and the other nullable ones,
        // and the close-pass figures on an uncounted ride) are omitted from
        // the state JSON. The value_template's default() must render HA's
        // PAYLOAD_NONE sentinel ("None") so the sensor goes Unknown. The
        // bare "unknown" sentinel makes HA try to parse it as a float for
        // these numeric sensors and reject the payload.
        val payloads = HaClient(baseUrl = "https://h.example", token = "tok")
            .buildRideSummaryDiscoveryPayloads("tail_unit_8", "Tail Unit 8")
        for ((_, payload) in payloads) {
            val template = payload.getString("value_template")
            assertFalse(
                "value_template for ${payload.getString("object_id")} must not use the " +
                    "bare 'unknown' sentinel (HA only maps 'None' to Unknown)",
                template.contains("default('unknown')"),
            )
            assertTrue(
                "value_template for ${payload.getString("object_id")} must use " +
                    "default('None') so missing values render as HA's PAYLOAD_NONE",
                template.contains("default('None')"),
            )
        }
    }
}
