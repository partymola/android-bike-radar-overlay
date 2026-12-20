// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What Home Assistant is sent for the eBike's drive battery: the entity, the
 *  device it sits on, the level, and the retirement. Robolectric for
 *  org.json. */
@RunWith(RobolectricTestRunner::class)
class HaClientEBikeBatteryTest {

    private val client = RecordingHaClient()

    @Test
    fun theEntityIsABatterySensorThatNeverExpires() {
        val payload = client.buildEBikeBatteryDiscoveryPayload()
        // No object_id, which Home Assistant no longer reads, and no expire_after.
        assertEquals(
            setOf("unique_id", "name", "has_entity_name", "state_topic", "device_class", "unit_of_measurement", "state_class", "device", "origin"),
            payload.keys().asSequence().toSet(),
        )
        assertEquals("bikeradar_ebike_soc", payload.getString("unique_id"))
        assertEquals("Drive battery", payload.getString("name"))
        assertEquals(true, payload.getBoolean("has_entity_name"))
        assertEquals("bikeradar/ebike/drive_battery", payload.getString("state_topic"))
        assertEquals("battery", payload.getString("device_class"))
        assertEquals("%", payload.getString("unit_of_measurement"))
        assertEquals("measurement", payload.getString("state_class"))
    }

    @Test
    fun itSitsOnTheLocksDevice() {
        val device = client.buildEBikeBatteryDiscoveryPayload().getJSONObject("device")
        assertEquals(setOf("identifiers", "name", "via_device"), device.keys().asSequence().toSet())
        assertEquals("[\"bikeradar_ebike\"]", device.getJSONArray("identifiers").toString())
        assertEquals("Bike Radar eBike", device.getString("name"))
        assertEquals("bikeradar_reader", device.getString("via_device"))
        assertEquals(client.buildEBikeLockDiscoveryPayload().getJSONObject("device").toString(), device.toString())
    }

    @Test
    fun theDiscoveryIsRetainedOnItsConfigTopic() = runBlocking {
        assertTrue(client.publishEBikeBatteryDiscovery())
        assertEquals(listOf(CONFIG), client.sends.map { it.first })
        assertEquals(listOf(CONFIG), client.retained.toList())
        assertEquals("bikeradar_ebike_soc", JSONObject(client.sends.single().second).getString("unique_id"))
    }

    @Test
    fun itsIdAndTopicAreNotTheOnesARadarNamedEBikeWouldTake() = runBlocking {
        client.publishBatteryDiscovery("ebike", "eBike")
        client.publishEBikeBatteryDiscovery()
        val (radar, bike) = client.sends.toList()
        assertEquals("homeassistant/sensor/bikeradar_ebike_battery/config", radar.first)
        assertNotEquals(radar.first, bike.first)
        assertNotEquals(JSONObject(radar.second).getString("unique_id"), JSONObject(bike.second).getString("unique_id"))
    }

    @Test
    fun itsLevelDoesNotLandOnTheTopicARadarNamedEBikeSendsItsBatteryTo() = runBlocking {
        client.publishBatteryState("ebike", 50)
        client.publishEBikeBatteryState(72)
        assertEquals(listOf("bikeradar/ebike/battery" to "50", "bikeradar/ebike/drive_battery" to "72"), client.sends.toList())
    }

    @Test
    fun theLevelIsSentAsOneRetainedWholeNumber() = runBlocking {
        assertTrue(client.publishEBikeBatteryState(72))
        assertEquals(listOf(STATE to "72"), client.sends.toList())
        assertEquals(listOf(STATE), client.retained.toList())
    }

    @Test
    fun retiringEmptiesTheConfigThenTheState() = runBlocking {
        assertTrue(client.retireEBikeBattery())
        assertEquals(listOf(CONFIG to "", STATE to ""), client.sends.toList())
        assertEquals(listOf(CONFIG, STATE), client.retained.toList())
    }

    @Test
    fun aRetirementWhoseConfigIsRefusedLeavesTheStateAndFails() = runBlocking {
        client.answer = { topic, _ -> topic != CONFIG }
        assertFalse(client.retireEBikeBattery())
        assertEquals(listOf(CONFIG), client.sends.map { it.first })
    }

    private companion object {
        const val STATE = RecordingHaClient.BATTERY_STATE_TOPIC
        const val CONFIG = RecordingHaClient.BATTERY_CONFIG_TOPIC
    }
}
