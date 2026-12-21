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

/** What Home Assistant is sent for each finished ride: the event entity's
 *  discovery and the `ride_final` event built from a history row. Robolectric
 *  for org.json. */
@RunWith(RobolectricTestRunner::class)
class HaClientRideFinalTest {

    private val client = RecordingHaClient()

    private fun ride(
        counted: Boolean? = true,
        partial: Boolean = false,
        passed: Int? = 3,
        peak: Int? = 41,
        p90: Int? = 35,
        minLateral: Float? = 0.75f,
        perKm: Float? = 0.5f,
        tightest: Float? = 0.75f,
        tightestKmh: Int? = 38,
        distance: Float = 6.5f,
    ) = RideHistoryRecord(
        startedAtMs = 700_000_000_000L,
        endedAtMs = 700_001_800_000L,
        overtakes = 12,
        closePasses = 5,
        grazingPasses = 2,
        hgvClosePasses = 1,
        peakClosingKmh = peak,
        closingSpeedP90Kmh = p90,
        minLateralClearanceM = minLateral,
        distanceKm = distance,
        exposureSeconds = 420L,
        alertsPerKm = perKm,
        tightestPassClearanceM = tightest,
        tightestPassClosingKmh = tightestKmh,
        partial = partial,
        closePassesCounted = counted,
        vehiclesPassed = passed,
        urgentWarnings = listOf(UrgentWarningEntry(atMs = 700_000_600_000L, slowPath = true, distanceBehindM = 9, closingKmh = 40, riderKmh = 12, onCall = false)),
        urgentWarningRuns = 1,
        radarDrops = 2,
        longestRadarDropMs = 4_000L,
        radarSlug = "tail_unit_8",
    )

    @Test fun theDiscoveryIsARetainedEventEntityOnTheRadarsDevice() = runBlocking {
        assertTrue(client.publishRideFinalDiscovery("tail_unit_8", "Tail Unit 8"))
        val (topic, body) = client.sends.single()
        assertEquals("homeassistant/event/bikeradar_tail_unit_8_ride_final/config", topic)
        assertEquals(listOf(topic), client.retained.toList())
        val payload = JSONObject(body)
        // No object_id, no template and no attributes topic: HA reads the
        // event's own keys as its attributes.
        assertEquals(
            setOf("unique_id", "name", "has_entity_name", "state_topic", "event_types", "device", "origin"),
            payload.keys().asSequence().toSet(),
        )
        assertEquals("bikeradar_tail_unit_8_ride_final", payload.getString("unique_id"))
        assertEquals("Ride", payload.getString("name"))
        assertEquals(true, payload.getBoolean("has_entity_name"))
        assertEquals("bikeradar/tail_unit_8/ride_final", payload.getString("state_topic"))
        assertEquals("""["ride_final"]""", payload.getJSONArray("event_types").toString())
        assertEquals(
            "the radar's own device, as its other entities have it",
            """{"identifiers":["bikeradar_tail_unit_8"],"name":"Bike Radar Tail Unit 8","via_device":"bikeradar_reader"}""",
            payload.getJSONObject("device").toString(),
        )
    }

    @Test fun theEventIsSentUnretainedOnTheRadarsTopic() = runBlocking {
        assertTrue(client.publishRideFinal("tail_unit_8", ride()))
        val (topic, body) = client.sends.single()
        assertEquals("bikeradar/tail_unit_8/ride_final", topic)
        assertEquals(emptyList<String>(), client.retained.toList())
        assertEquals("ride_final", JSONObject(body).getString("event_type"))
    }

    @Test fun theEventCarriesOnlyTheFieldsItDiscloses() {
        // Urgent warnings and radar drops are in the row and stay out of the event.
        val event = client.buildRideFinalEvent(ride())
        assertEquals(
            "The ride_final event's keys changed. Disclose each new key in settings_privacy_to_ha_publish " +
                "(every locale) and the README, then update this list.",
            setOf(
                "event_type", "ride_started_at", "ride_ended_at", "partial", "overtakes_total", "vehicles_passed",
                "distance_ridden_km", "exposure_seconds", "close_pass_count", "grazing_count", "hgv_close_pass_count",
                "peak_closing_kmh", "closing_speed_p90_kmh", "min_lateral_clearance_m", "alerts_per_km", "tightest_pass",
            ),
            event.keys().asSequence().toSet(),
        )
        assertEquals(setOf("clearance_m", "closing_kmh"), event.getJSONObject("tightest_pass").keys().asSequence().toSet())
    }

    @Test fun eachFigureGoesUnderItsOwnKey() {
        val event = client.buildRideFinalEvent(ride())
        assertEquals("ride_final", event.getString("event_type"))
        assertEquals("1992-03-07T20:26:40Z", event.getString("ride_started_at"))
        assertEquals("1992-03-07T20:56:40Z", event.getString("ride_ended_at"))
        assertEquals(false, event.getBoolean("partial"))
        assertEquals(12, event.getInt("overtakes_total"))
        assertEquals(3, event.getInt("vehicles_passed"))
        assertEquals(6.5, event.getDouble("distance_ridden_km"), 1e-4)
        assertEquals(420, event.getInt("exposure_seconds"))
        assertEquals(5, event.getInt("close_pass_count"))
        assertEquals(2, event.getInt("grazing_count"))
        assertEquals(1, event.getInt("hgv_close_pass_count"))
        assertEquals(41, event.getInt("peak_closing_kmh"))
        assertEquals(35, event.getInt("closing_speed_p90_kmh"))
        assertEquals(0.75, event.getDouble("min_lateral_clearance_m"), 1e-4)
        assertEquals(0.5, event.getDouble("alerts_per_km"), 1e-4)
        assertEquals(0.75, event.getJSONObject("tightest_pass").getDouble("clearance_m"), 1e-4)
        assertEquals(38, event.getJSONObject("tightest_pass").getInt("closing_kmh"))
    }

    @Test fun eachDecimalGoesAsTheRideHoldsIt() {
        val sent = JSONObject(client.buildRideFinalEvent(ride(distance = 6.3f, minLateral = 0.7f, perKm = 0.7f, tightest = 6.3f)).toString())
        assertEquals(6.3, sent.getDouble("distance_ridden_km"), 0.0)
        assertEquals(0.7, sent.getDouble("min_lateral_clearance_m"), 0.0)
        assertEquals(0.7, sent.getDouble("alerts_per_km"), 0.0)
        assertEquals(6.3, sent.getJSONObject("tightest_pass").getDouble("clearance_m"), 0.0)
    }

    @Test fun aRideCutShortSaysSo() {
        assertEquals(true, client.buildRideFinalEvent(ride(partial = true)).getBoolean("partial"))
    }

    @Test fun aRideThatNeverCountedClosePassesSendsNoClosePassFigures() {
        for (counted in listOf(false, null)) {
            val event = client.buildRideFinalEvent(ride(counted = counted))
            for (key in listOf("close_pass_count", "grazing_count", "hgv_close_pass_count")) assertFalse("$counted $key", event.has(key))
            assertEquals(12, event.getInt("overtakes_total"))
        }
    }

    @Test fun aFigureTheRideLacksIsLeftOutNotSentAsZero() {
        val event = client.buildRideFinalEvent(
            ride(passed = null, peak = null, p90 = null, minLateral = null, perKm = null, tightest = null, tightestKmh = null),
        )
        for (key in listOf("vehicles_passed", "peak_closing_kmh", "closing_speed_p90_kmh", "min_lateral_clearance_m", "alerts_per_km", "tightest_pass")) {
            assertFalse(key, event.has(key))
        }
    }

    @Test fun aRideWithNoDistanceMeasuredLeavesTheDistanceOut() {
        // A radar that reports no speed, with no eBike data: the row holds 0.
        assertFalse(client.buildRideFinalEvent(ride(distance = 0f)).has("distance_ridden_km"))
    }

    /** The history row of 250 s with one car behind a range-only radar, the
     *  eBike at [ebikeSpeedMs] or absent. */
    private fun rangeOnlyRide(ebikeSpeedMs: Float?): RideHistoryRecord {
        var now = 0L
        val decoder = RadarV1Decoder(nowMs = { now })
        val stats = RideStatsAccumulator({ 700_000_000_000L + now }, { now })
        for (t in 0L..250_000L step 1_000L) {
            now = t
            val state = decoder.feed(byteArrayOf(0x02, 0x84.toByte(), 20, 0))!!
            stats.observeFrame(state, 6f, counting = false, turnState = TurnStateDecider.State.IDLE, ebikeSpeedMs = ebikeSpeedMs)
        }
        return RideHistoryRecord.fromSnapshot(stats.snapshot(), endedAtMs = 700_000_250_000L)
    }

    @Test fun aRangeOnlyRideSendsADistanceOnlyWithAnEBike() {
        val with = client.buildRideFinalEvent(rangeOnlyRide(ebikeSpeedMs = 5f))
        assertEquals("250 s at 5 m/s", 1.25, with.getDouble("distance_ridden_km"), 1e-4)
        val without = client.buildRideFinalEvent(rangeOnlyRide(ebikeSpeedMs = null))
        assertFalse(without.has("distance_ridden_km"))
        assertEquals("the ride's other figures still go", 250, without.getInt("exposure_seconds"))
    }

    @Test fun aTightestPassWithNoClosingSpeedKeepsItsClearance() {
        val pass = client.buildRideFinalEvent(ride(tightestKmh = null)).getJSONObject("tightest_pass")
        assertEquals(setOf("clearance_m"), pass.keys().asSequence().toSet())
    }
}
