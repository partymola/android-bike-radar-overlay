// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ipc

import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.Vehicle
import es.jjrh.bikeradar.VehicleSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The projection from the internal model onto the cross-app contract.
 *
 * Expected values are literals rather than the production constants: asserting
 * a constant against itself stays green when the constant is wrong.
 */
class RadarStateProjectionTest {

    private fun vehicle(
        id: Int = 1,
        distanceM: Int = 30,
        speedMs: Float = -5f,
        size: VehicleSize = VehicleSize.CAR,
        lateralPos: Float = 0.25f,
        rangeXm: Float = 1.5f,
        isBehind: Boolean = false,
        lateralUnknown: Boolean = false,
    ) = Vehicle(
        id = id,
        distanceM = distanceM,
        speedMs = speedMs,
        size = size,
        lateralPos = lateralPos,
        rangeXm = rangeXm,
        isBehind = isBehind,
        lateralUnknown = lateralUnknown,
    )

    @Test
    fun everySourceAdvertisesExactlyWhatItCanMeasure() {
        // Exhaustive on purpose: a new DataSource makes this fail until someone
        // writes its literal, which is the moment the mapping starts to matter.
        assertEquals(
            mapOf(DataSource.NONE to 0, DataSource.V1 to 0, DataSource.V2 to 15),
            DataSource.entries.associateWith { RadarStateProjection.capabilitiesOf(it) },
        )
    }

    @Test
    fun aV2StreamAdvertisesEveryCapability() {
        assertEquals(15, RadarStateProjection.capabilitiesOf(DataSource.V2))
    }

    @Test
    fun aRangeOnlyStreamAdvertisesNothingItCannotMeasure() {
        assertEquals(0, RadarStateProjection.capabilitiesOf(DataSource.V1))
    }

    @Test
    fun noSourceAdvertisesNothing() {
        assertEquals(0, RadarStateProjection.capabilitiesOf(DataSource.NONE))
    }

    @Test
    fun vehicleSizeIsAMeasurementOnlyOnTheV2Stream() {
        assertTrue(DataSource.V2.hasVehicleSize)
        assertFalse("a range-only stream carries no class byte", DataSource.V1.hasVehicleSize)
        assertFalse(DataSource.NONE.hasVehicleSize)
    }

    @Test
    fun aTargetThatHasOvertakenTheRiderIsReportedAsAhead() {
        assertTrue(RadarStateProjection.toParcel(vehicle(isBehind = true), DataSource.V2).isAhead)
        assertFalse(RadarStateProjection.toParcel(vehicle(isBehind = false), DataSource.V2).isAhead)
    }

    @Test
    fun anUnusableLateralFrameIsReportedAsNotKnown() {
        assertFalse(RadarStateProjection.toParcel(vehicle(lateralUnknown = true), DataSource.V2).lateralKnown)
        assertTrue(RadarStateProjection.toParcel(vehicle(lateralUnknown = false), DataSource.V2).lateralKnown)
    }

    @Test
    fun aSentinelRunCrossesTheWireCarryingAHeldOffset() {
        // What the decoder produces mid-run: the flag is set, and rangeXm holds
        // the offset from the last MEASURED frame, so the number on the wire is
        // plausible rather than empty. A consumer reading rangeXm without
        // checking lateralKnown draws the target where it last was, not where
        // it is. The run continues to close range, so this reaches a consumer
        // on exactly the frames where a target is nearest.
        val held = vehicle(distanceM = 6, lateralPos = 1f, rangeXm = 3f, lateralUnknown = true)
        val p = RadarStateProjection.toParcel(held, DataSource.V2)
        assertFalse("the flag is the only marker that this is not a measurement", p.lateralKnown)
        assertEquals("the held value still crosses, so the flag has to be read", 3f, p.rangeXm, 0f)
        assertEquals(6, p.distanceM)
    }

    @Test
    fun everyVehicleClassMapsToItsOwnWireCode() {
        assertEquals(0, RadarStateProjection.toParcel(vehicle(size = VehicleSize.CAR), DataSource.V2).size)
        assertEquals(1, RadarStateProjection.toParcel(vehicle(size = VehicleSize.TRUCK), DataSource.V2).size)
    }

    @Test
    fun theBikeCodeIsReservedAndNeverProduced() {
        val emitted = VehicleSize.entries.map { RadarStateProjection.toParcel(vehicle(size = it), DataSource.V2).size }
        assertFalse("the radar reports no bikes, so the wire must not claim one", 2 in emitted)
        VehicleSize.entries.forEach { assertNotEquals(2, RadarStateProjection.toParcel(vehicle(size = it), DataSource.V2).size) }
    }

    @Test
    fun closingSpeedIsCarriedInKmhAndKeepsItsSign() {
        assertEquals(36, RadarStateProjection.toParcel(vehicle(speedMs = -10f), DataSource.V2).closingKmh)
        assertEquals(-18, RadarStateProjection.toParcel(vehicle(speedMs = 5f), DataSource.V2).closingKmh)
    }

    @Test
    fun aRangeOnlyTrackProjectsAsDefaultsRatherThanMeasurements() {
        // Built the way RadarV1Decoder builds one: range is the only reading,
        // and every other value is a default. Nothing in the target itself says
        // so, which is why the state carries the capability bits.
        val v1 = Vehicle(id = 4, distanceM = 25, speedMs = 0f, lateralUnknown = true)
        val p = RadarStateProjection.toParcel(v1, DataSource.V1)
        assertEquals("a zero closing speed here is a default, not a stopped car", 0, p.closingKmh)
        assertEquals("CAR is the default, not a classification", 0, p.size)
        assertEquals(0f, p.lateralPos, 0f)
        assertEquals(0f, p.rangeXm, 0f)
        assertFalse(p.lateralKnown)
    }

    @Test
    fun aRangeOnlyStateSaysItMeasuredNoneOfIt() {
        val state = RadarState(
            vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f, lateralUnknown = true)),
            source = DataSource.V1,
        )
        val p = RadarStateProjection.toParcel(state)
        assertEquals("nothing on this stream is measured beyond range", 0, p.capabilities)
        assertFalse("no device-status frame exists on V1, so rider speed is never known", p.riderSpeedKnown)
        assertEquals(0f, p.bikeSpeedMs, 0f)
    }

    @Test
    fun aFullyCapableStateSaysSo() {
        val state = RadarState(
            vehicles = listOf(vehicle()),
            source = DataSource.V2,
            bikeSpeedMs = 6.5f,
        )
        val p = RadarStateProjection.toParcel(state)
        assertEquals(15, p.capabilities)
        assertTrue(p.riderSpeedKnown)
        assertEquals(6.5f, p.bikeSpeedMs, 0f)
    }

    @Test
    fun aRiderSpeedNotYetReportedIsNotAStoppedRider() {
        // The transient the capability bit cannot express: a V2 radar has
        // connected, so HAS_RIDER_SPEED is set, but no device-status frame has
        // arrived and bikeSpeedMs is still null.
        val state = RadarState(vehicles = emptyList(), source = DataSource.V2, bikeSpeedMs = null)
        val p = RadarStateProjection.toParcel(state)
        assertEquals("the stream can measure it", 15, p.capabilities)
        assertFalse("but it has not yet, and 0f must not read as stationary", p.riderSpeedKnown)
    }

    @Test
    fun aLiveV2StreamIsReportedAsDelivering() {
        // Without this only NONE and V1 are checked, and `source == V1` passes
        // both. That inversion would make the main hardware report a dead link.
        assertTrue(RadarStateProjection.toParcel(RadarState(source = DataSource.V2)).streamLive)
    }

    @Test
    fun targetsInOneFrameKeepTheirOwnFlags() {
        // Every other multi-target fixture differs only in id, so a writer that
        // read the first target's booleans for all of them, or a projection that
        // hoisted lateral to the frame, would pass unnoticed.
        val state = RadarState(
            vehicles = listOf(
                vehicle(id = 1, lateralUnknown = false, isBehind = false),
                vehicle(id = 2, lateralUnknown = true, isBehind = false),
                vehicle(id = 3, lateralUnknown = false, isBehind = true),
            ),
            source = DataSource.V2,
        )
        val out = RadarStateProjection.toParcel(state).vehicles
        assertEquals(listOf(true, false, true), out.map { it.lateralKnown })
        assertEquals(listOf(false, false, true), out.map { it.isAhead })
    }

    @Test
    fun aStreamWithNoLateralChannelReportsNoUsableLateralFrame() {
        val v = vehicle(lateralUnknown = false)
        assertFalse(
            "a range-only stream cannot have a usable lateral read",
            RadarStateProjection.toParcel(v, DataSource.V1).lateralKnown,
        )
        assertTrue(RadarStateProjection.toParcel(v, DataSource.V2).lateralKnown)
    }

    @Test
    fun aStoppedRiderIsAMeasurementNotAnAbsentOne() {
        // The discriminating case for riderSpeedKnown: a reported zero means the
        // rider is stopped, an absent one means nothing has been reported. Every
        // other fixture has the flag and a non-zero value moving together.
        val state = RadarState(vehicles = emptyList(), source = DataSource.V2, bikeSpeedMs = 0f)
        val p = RadarStateProjection.toParcel(state)
        assertTrue("a reported zero is a measurement", p.riderSpeedKnown)
        assertEquals(0f, p.bikeSpeedMs, 0f)
    }

    @Test
    fun aRiderSpeedWithoutTheCapabilityBehindItIsNotReportedAsKnown() {
        // The two must not be able to contradict each other on the wire.
        val state = RadarState(vehicles = emptyList(), source = DataSource.V1, bikeSpeedMs = 4f)
        assertFalse(RadarStateProjection.toParcel(state).riderSpeedKnown)
    }

    @Test
    fun everyTargetInAStateIsProjectedInOrder() {
        val state = RadarState(
            vehicles = listOf(vehicle(id = 3), vehicle(id = 1), vehicle(id = 2)),
            source = DataSource.V2,
        )
        val p = RadarStateProjection.toParcel(state)
        assertEquals(listOf(3, 1, 2), p.vehicles.map { it.id })
        assertFalse("targets are present, so the lane is not clear", p.isClear)

        val empty = RadarStateProjection.toParcel(RadarState(vehicles = emptyList(), source = DataSource.V2))
        assertTrue("no targets on a live stream is a clear lane", empty.isClear)
    }

    @Test
    fun aStateCarriesItsOwnTimestamp() {
        val p = RadarStateProjection.toParcel(RadarState(timestamp = 1_234L, source = DataSource.V2))
        assertEquals(1_234L, p.timestamp)
    }

    @Test
    fun anAppWithNoRadarDoesNotReportAClearRoad() {
        // The value sitting in the bus before anything connects. Its targets,
        // capabilities and isClear are identical to a range-only radar seeing an
        // empty road, so streamLive is the only thing telling them apart.
        val p = RadarStateProjection.toParcel(RadarState())
        assertFalse("no radar has ever been attached", p.streamLive)
        assertTrue(p.isClear)
        assertEquals(emptyList<RadarVehicleParcel>(), p.vehicles)

        val liveButClear = RadarStateProjection.toParcel(
            RadarState(vehicles = emptyList(), source = DataSource.V1),
        )
        assertTrue("a radar is delivering, the road is just empty", liveButClear.streamLive)
        assertEquals(
            "every other field is identical, which is why streamLive exists",
            p.capabilities,
            liveButClear.capabilities,
        )
    }

    @Test
    fun theRemainingFieldsAreCarriedThrough() {
        val p = RadarStateProjection.toParcel(vehicle(id = 7, distanceM = 42, lateralPos = -0.5f, rangeXm = -2.25f), DataSource.V2)
        assertEquals(7, p.id)
        assertEquals(42, p.distanceM)
        assertEquals(-0.5f, p.lateralPos, 0f)
        assertEquals(-2.25f, p.rangeXm, 0f)
    }
}
