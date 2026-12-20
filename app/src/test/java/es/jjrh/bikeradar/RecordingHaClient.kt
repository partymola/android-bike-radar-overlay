// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import java.util.Collections

/**
 * An [HaClient] configured with an https URL, or with [baseUrl] when a test
 * needs it unconfigured, that records every MQTT publish instead of sending it,
 * and answers with [answer]. A false answer sets [failure] as the cause, as a
 * real refused publish would.
 */
internal class RecordingHaClient(baseUrl: String = "https://ha.example.test") : HaClient(baseUrl, "tok") {
    /** Every publish attempted, as (topic, payload), recorded before it answers. */
    val sends: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())

    /** The topics in [sends] that were retained, in the same order. */
    val retained: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile var answer: suspend (topic: String, payload: String) -> Boolean = { _, _ -> true }

    @Volatile var failure: HaFailure = HaFailure.SERVER_ERROR

    override suspend fun publishMqtt(topic: String, payload: String, retain: Boolean): Boolean {
        sends += topic to payload
        if (retain) retained += topic
        val ok = answer(topic, payload)
        if (!ok) lastFailure = failure
        return ok
    }

    /** The battery states sent for [slug], in order. */
    fun batteryStates(slug: String): List<String> = sends.toList().filter { it.first == "bikeradar/$slug/battery" }.map { it.second }

    /** How many battery discoveries were sent for [slug]. */
    fun batteryDiscoveries(slug: String): Int = sends.toList().count { it.first == "homeassistant/sensor/bikeradar_${slug}_battery/config" }

    /** The front-light modes sent for [slug], in order. */
    fun frontModeStates(slug: String): List<String> = sends.toList().filter { it.first == "bikeradar/$slug/front_mode" }.map { it.second }

    /** How many front-light mode discoveries were sent for [slug]. */
    fun frontModeDiscoveries(slug: String): Int = sends.toList().count { it.first == frontModeDiscoveryTopic(slug) }

    fun frontModeDiscoveryTopic(slug: String) = "homeassistant/sensor/bikeradar_${slug}_front_mode/config"

    /** The eBike lock states sent, in order. */
    fun lockStates(): List<String> = sends.toList().filter { it.first == LOCK_STATE_TOPIC }.map { it.second }

    /** How many eBike lock discoveries were sent; a retirement's empty config is not one. */
    fun lockDiscoveries(): Int = sends.toList().count { it.first == LOCK_CONFIG_TOPIC && it.second.isNotEmpty() }

    /** The eBike drive battery levels sent, in order; a retirement's is "". */
    fun driveBatteryStates(): List<String> = sends.toList().filter { it.first == BATTERY_STATE_TOPIC }.map { it.second }

    /** How many eBike drive battery discoveries were sent; a retirement's empty config is not one. */
    fun driveBatteryDiscoveries(): Int = sends.toList().count { it.first == BATTERY_CONFIG_TOPIC && it.second.isNotEmpty() }

    /** The ride_final events attempted for [slug], in order. */
    fun rideFinalEvents(slug: String): List<org.json.JSONObject> = sends.toList().filter { it.first == "bikeradar/$slug/ride_final" }.map { org.json.JSONObject(it.second) }

    /** How many ride_final discoveries were attempted for [slug]. */
    fun rideFinalDiscoveries(slug: String): Int = sends.toList().count { it.first == "homeassistant/event/bikeradar_${slug}_ride_final/config" }

    companion object {
        const val LOCK_STATE_TOPIC = "bikeradar/ebike/lock"
        const val LOCK_CONFIG_TOPIC = "homeassistant/sensor/bikeradar_ebike_lock_state/config"
        const val BATTERY_STATE_TOPIC = "bikeradar/ebike/drive_battery"
        const val BATTERY_CONFIG_TOPIC = "homeassistant/sensor/bikeradar_ebike_soc/config"
    }
}
