// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What Home Assistant is sent for the eBike's lock state: the entity, the
 *  device it sits on, the two states, and the retirement. Robolectric for
 *  org.json. */
@RunWith(RobolectricTestRunner::class)
class HaClientEBikeLockTest {

    private val client = RecordingHaClient()

    @Test
    fun theEntityIsAReadOnlyEnumSensorThatNeverExpires() {
        val payload = client.buildEBikeLockDiscoveryPayload()
        assertEquals(
            setOf("object_id", "unique_id", "name", "has_entity_name", "state_topic", "json_attributes_topic", "value_template", "device_class", "options", "icon", "device", "origin"),
            payload.keys().asSequence().toSet(),
        )
        assertEquals("enum", payload.getString("device_class"))
        // The two states the tests below send; Home Assistant ignores any other.
        assertEquals("""["Unlocked","Locked or off"]""", payload.getJSONArray("options").toString())
        assertEquals("bikeradar_ebike_lock_state", payload.getString("object_id"))
        assertEquals("bikeradar_ebike_lock_state", payload.getString("unique_id"))
        assertEquals("Lock state", payload.getString("name"))
        assertEquals(true, payload.getBoolean("has_entity_name"))
        assertEquals("bikeradar/ebike/lock", payload.getString("state_topic"))
        assertEquals("bikeradar/ebike/lock", payload.getString("json_attributes_topic"))
        assertEquals("{{ value_json.state }}", payload.getString("value_template"))
        assertEquals("mdi:bicycle", payload.getString("icon"))
    }

    @Test
    fun theEBikeHasADeviceOfItsOwnWithNoMakerModelOrBluetoothName() {
        val device = client.buildEBikeLockDiscoveryPayload().getJSONObject("device")
        assertEquals(setOf("identifiers", "name", "via_device"), device.keys().asSequence().toSet())
        assertEquals("[\"bikeradar_ebike\"]", device.getJSONArray("identifiers").toString())
        assertEquals("Bike Radar eBike", device.getString("name"))
        assertEquals("bikeradar_reader", device.getString("via_device"))
    }

    @Test
    fun theDiscoveryIsRetainedOnItsConfigTopic() = runBlocking {
        assertTrue(client.publishEBikeLockDiscovery())
        assertEquals(listOf(RecordingHaClient.LOCK_CONFIG_TOPIC), client.sends.map { it.first })
        assertEquals(listOf(RecordingHaClient.LOCK_CONFIG_TOPIC), client.retained.toList())
        assertEquals("bikeradar_ebike_lock_state", JSONObject(client.sends.single().second).getString("unique_id"))
    }

    @Test
    fun aLockedOrSwitchedOffBikeIsSentAsOneRetainedState() = runBlocking {
        assertTrue(client.publishEBikeLockState(true, "1970-01-01T10:00:00Z"))
        assertEquals(listOf(RecordingHaClient.LOCK_STATE_TOPIC to """{"state":"Locked or off","since":"1970-01-01T10:00:00Z"}"""), client.sends.toList())
        assertEquals(listOf(RecordingHaClient.LOCK_STATE_TOPIC), client.retained.toList())
    }

    @Test
    fun anUnlockedBikeIsSentAsUnlocked() = runBlocking {
        assertTrue(client.publishEBikeLockState(false, "1970-01-01T10:05:00Z"))
        assertEquals(listOf(RecordingHaClient.LOCK_STATE_TOPIC to """{"state":"Unlocked","since":"1970-01-01T10:05:00Z"}"""), client.sends.toList())
    }

    @Test
    fun retiringEmptiesTheConfigThenTheState() = runBlocking {
        assertTrue(client.retireEBikeLock())
        assertEquals(
            listOf(RecordingHaClient.LOCK_CONFIG_TOPIC to "", RecordingHaClient.LOCK_STATE_TOPIC to ""),
            client.sends.toList(),
        )
        assertEquals(listOf(RecordingHaClient.LOCK_CONFIG_TOPIC, RecordingHaClient.LOCK_STATE_TOPIC), client.retained.toList())
    }

    @Test
    fun aRetirementWhoseConfigIsRefusedLeavesTheStateAndFails() = runBlocking {
        client.answer = { topic, _ -> topic != RecordingHaClient.LOCK_CONFIG_TOPIC }
        assertFalse(client.retireEBikeLock())
        assertEquals(listOf(RecordingHaClient.LOCK_CONFIG_TOPIC), client.sends.map { it.first })
    }
}
