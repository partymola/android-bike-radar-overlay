// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pins the close-pass payload [OverlayPipeline] sends, whose shape Home
 * Assistant subscribers depend on. [OverlayPipelineDrivingTest] drives the
 * per-frame loop.
 */
@RunWith(RobolectricTestRunner::class)
class OverlayPipelineTest {

    @Test
    fun closePassJsonContainsRequiredHaFields() {
        val ev = ClosePassDetector.Event(
            // Epoch 0: the format is what this pins, not the moment.
            timestampMs = 0L,
            clearanceM = 0.83f,
            side = ClosePassDetector.Side.LEFT,
            rangeYM = 4.2f,
            closingSpeedKmh = 42,
            riderSpeedKmh = 18,
            vehicleSize = VehicleSize.CAR,
            emitThresholdM = 1.0f,
            severity = ClosePassDetector.Severity.VERY_CLOSE,
        )
        val json: JSONObject = OverlayPipeline.closePassJson(ev)
        // Pin the field names + types HA's MQTT subscriber template config
        // expects. Any rename here breaks downstream automations silently.
        assertEquals("1970-01-01T00:00:00Z", json.getString("ts"))
        assertEquals(0.83, json.getDouble("min_range_x_m"), 0.001)
        assertEquals("left", json.getString("side"))
        assertEquals(4.2, json.getDouble("range_y_at_min_m"), 0.001)
        assertEquals(42, json.getInt("closing_speed_kmh"))
        assertEquals(18, json.getInt("rider_speed_kmh"))
        assertEquals("CAR", json.getString("vehicle_size"))
        assertEquals(1.0, json.getDouble("threshold_m"), 0.001)
        assertEquals("very_close", json.getString("severity"))
    }

    @Test
    fun closePassJsonRoundsMinRangeToTwoDecimalsAndYRangeToOne() {
        // The decoder produces float clearances; HA's gauge cards prefer
        // bounded precision so the JSON encoder rounds. A future refactor
        // that drops the String.format step would silently produce noisy
        // 5-dp payloads.
        val ev = ClosePassDetector.Event(
            timestampMs = 0L,
            clearanceM = 0.8765432f,
            side = ClosePassDetector.Side.RIGHT,
            rangeYM = 12.34567f,
            closingSpeedKmh = 0,
            riderSpeedKmh = 0,
            vehicleSize = VehicleSize.TRUCK,
            emitThresholdM = 1.5f,
            severity = ClosePassDetector.Severity.GRAZING,
        )
        val json = OverlayPipeline.closePassJson(ev)
        assertEquals(0.88, json.getDouble("min_range_x_m"), 0.001)
        assertEquals(12.3, json.getDouble("range_y_at_min_m"), 0.05)
    }
}
