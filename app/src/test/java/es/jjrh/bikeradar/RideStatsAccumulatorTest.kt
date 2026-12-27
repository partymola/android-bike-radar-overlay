// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideStatsAccumulatorTest {

    private class FakeClock(start: Long = 1_000L) {
        var now: Long = start
        val provider: () -> Long = { now }
        fun advance(ms: Long) {
            now += ms
        }
    }

    private fun acc(clock: FakeClock = FakeClock()) = RideStatsAccumulator(clock.provider, clock.provider)

    /** A frame with close-pass counting off and no turn. */
    private fun RideStatsAccumulator.observeFrame(state: RadarState) = observeFrame(state, counting = false, turnState = TurnStateDecider.State.IDLE)

    private fun veh(
        id: Int,
        distanceM: Int = 20,
        speedMs: Float = -8f,
        size: VehicleSize = VehicleSize.CAR,
        isBehind: Boolean = false,
        isAlongsideStationary: Boolean = false,
        lateralUnknown: Boolean = false,
        bornAtMs: Long = 0L,
    ) = Vehicle(
        id = id,
        distanceM = distanceM,
        speedMs = speedMs,
        size = size,
        lateralPos = 0.5f,
        isBehind = isBehind,
        isAlongsideStationary = isAlongsideStationary,
        lateralUnknown = lateralUnknown,
        rangeXmRaw = 0.5f * RadarV2Decoder.LATERAL_FULL_M,
        bornAtMs = bornAtMs,
    )

    private fun radarState(
        vehicles: List<Vehicle> = emptyList(),
        bikeSpeedMs: Float? = null,
    ) = RadarState(vehicles = vehicles, source = DataSource.V2, bikeSpeedMs = bikeSpeedMs)

    /** A range-only legacy state: every track carries lateralUnknown because
     *  the source has no lateral channel at all, which is a different thing
     *  from a bad frame on a source that does. */
    private fun legacyState(vehicles: List<Vehicle>, bikeSpeedMs: Float? = null) = RadarState(vehicles = vehicles, source = DataSource.V1, bikeSpeedMs = bikeSpeedMs)

    @Test
    fun aLegacyRideStillCountsItsVehicles() {
        // The lateralUnknown skip is per-FRAME on a source that has lateral.
        // Applied to a source that has none it skips every frame, and the
        // rider finishes a ride the app beeped through with a record showing
        // no vehicles, no exposure, and therefore no ride-history row at all.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(legacyState(listOf(veh(1, lateralUnknown = true))))
        clock.advance(500L)
        a.observeFrame(legacyState(listOf(veh(1, lateralUnknown = true))))
        clock.advance(500L)
        a.observeFrame(legacyState(listOf(veh(2, lateralUnknown = true))))

        val snap = a.snapshot()
        assertEquals("both legacy tracks must be counted", 2, snap.overtakesTotal)
    }

    private fun closeEvent(
        ts: Long = 1_000L,
        clearance: Float = 0.7f,
        closingKmh: Int = 30,
        side: ClosePassDetector.Side = ClosePassDetector.Side.RIGHT,
        size: VehicleSize = VehicleSize.CAR,
        severity: ClosePassDetector.Severity = ClosePassDetector.Severity.VERY_CLOSE,
    ) = ClosePassDetector.Event(
        timestampMs = ts,
        clearanceM = clearance,
        side = side,
        rangeYM = 5f,
        closingSpeedKmh = closingKmh,
        riderSpeedKmh = 25,
        vehicleSize = size,
        emitThresholdM = 1.0f,
        severity = severity,
    )

    // ── distance integration across a radar gap ──────────────────────────────

    @Test
    fun aRadarGapContributesNoDistance() {
        // The radar drops for ten minutes mid-ride. Nothing was observed in
        // that window, so nothing may be integrated: at the last known 5.5 m/s
        // an uncapped dt silently adds 3.3 km to ride history and the Home
        // Assistant sensor, and deflates alerts-per-km by the same factor.
        val clock = FakeClock()
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))
        clock.advance(600_000L)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))

        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 0.001f)
    }

    @Test
    fun theWidestContinuousIntervalStillIntegrates() {
        // The boundary itself, inclusive side. Nearest fixtures were 1 s and
        // 600 s, so an off-by-one or a retuned window moved silently between
        // them. 5 s at 5.5 m/s is 27.5 m.
        val clock = FakeClock()
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))
        clock.advance(5_000L)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))

        assertEquals(0.0275f, a.snapshot().distanceRiddenKm, 0.0002f)
    }

    @Test
    fun oneMillisecondPastTheWidestIntervalIsADropout() {
        // The exclusive side. One frame later than the link's own stall
        // threshold is a gap the radar did not observe, so it contributes
        // nothing rather than the 27.5 m the interval above earns.
        val clock = FakeClock()
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))
        clock.advance(5_001L)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))

        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 0.0001f)
    }

    @Test
    fun anOrdinaryFrameIntervalStillIntegrates() {
        // The guard must not swallow normal multi-Hz frames: 5.5 m/s for one
        // second is 5.5 m.
        val clock = FakeClock()
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))
        clock.advance(1_000L)
        a.observeFrame(radarState(bikeSpeedMs = 5.5f))

        assertEquals(0.0055f, a.snapshot().distanceRiddenKm, 0.0002f)
    }

    // ── overtakes_total ──────────────────────────────────────────────────────

    @Test
    fun overtakesTotalDedupsByTrackIdAndBirth() {
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1), veh(2))))
        a.observeFrame(radarState(listOf(veh(1), veh(2), veh(3))))
        a.observeFrame(radarState(listOf(veh(2), veh(3))))
        assertEquals(3, a.snapshot().overtakesTotal)
    }

    @Test
    fun overtakesTotalSkipsBehindButCountsLateralUnknownTracks() {
        // A lateral-unknown frame is a stale CHANNEL, not a bad frame: the
        // track's presence and distance are measured on it, and those are what
        // an overtake count rests on. Only a track already past the rider is
        // skipped. Counting it was the point of narrowing the skip; the
        // decoder's longer sentinel runs mean a whole track can carry the flag.
        val a = acc()
        a.observeFrame(
            radarState(
                listOf(
                    veh(1, isBehind = true),
                    veh(2, lateralUnknown = true),
                    veh(3),
                ),
            ),
        )
        assertEquals(2, a.snapshot().overtakesTotal)
    }

    @Test
    fun aWhollyUnmeasuredTrackStillCountsAndSetsThePeakClosingSpeed() {
        // The case the narrowing exists for: the radar reports the track for
        // its whole life without ever measuring its lateral position. Its
        // closing speed is a real reading, so it must reach peakClosingKmh.
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1, speedMs = -12f, lateralUnknown = true))))
        val s = a.snapshot()
        assertEquals(1, s.overtakesTotal)
        assertEquals(43, s.peakClosingKmh)
    }

    @Test
    fun overtakesTotalSkipsTracksBeyond40m() {
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1, distanceM = 50), veh(2, distanceM = 30))))
        assertEquals(1, a.snapshot().overtakesTotal)
    }

    @Test
    fun aSecondCarOnAReusedIdIsASecondOvertake() {
        // The radar recycles its one-byte ids within a ride; the birth stamp
        // tells the cars apart.
        val a = acc()
        a.observeFrame(radarState(listOf(veh(7, bornAtMs = 100L))))
        a.observeFrame(radarState())
        a.observeFrame(radarState(listOf(veh(7, bornAtMs = 900L))))
        assertEquals(2, a.snapshot().overtakesTotal)
    }

    @Test
    fun aCarRebornOnItsOldIdAfterAPruneCountsAgain() {
        // Deliberate: a birth stamp cannot tell a car the radar lost and found
        // again from a new car on a recycled id, and nor can a reconnect.
        val a = acc()
        a.observeFrame(radarState(listOf(veh(3, bornAtMs = 100L))))
        a.observeFrame(radarState())
        a.observeFrame(radarState(listOf(veh(3, bornAtMs = 1_000L))))
        a.dropOpenTracks()
        a.observeFrame(radarState(listOf(veh(3, bornAtMs = 5_000L))))
        assertEquals(3, a.snapshot().overtakesTotal)
    }

    @Test
    fun oneCarAcrossManyFramesIsOneOvertake() {
        val a = acc()
        repeat(5) { i ->
            a.observeFrame(radarState(listOf(veh(7, distanceM = 30 - i * 5, bornAtMs = 100L))))
        }
        assertEquals(1, a.snapshot().overtakesTotal)
    }

    @Test
    fun aLegacyStreamCountsACarOncePerAppearance() {
        // Through the decoder: a car whose id flips bit 6 nearby is one car,
        // and a track seen again after it aged out is a new birth.
        var now = 1_000L
        val decoder = RadarV1Decoder(nowMs = { now })
        val a = acc()
        fun at(t: Long, vid: Int) {
            now = t
            a.observeFrame(decoder.feed(byteArrayOf(0x02, vid.toByte(), 20, 0))!!)
        }
        at(1_000L, 0x84)
        at(1_100L, 0xC4)
        at(1_200L, 0x84)
        assertEquals(1, a.snapshot().overtakesTotal)
        at(3_201L, 0x84)
        assertEquals(2, a.snapshot().overtakesTotal)
    }

    // ── peak closing speed ───────────────────────────────────────────────────

    @Test
    fun peakClosingTakesMaxAcrossFrames() {
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1, speedMs = -5f)))) // 18 km/h
        a.observeFrame(radarState(listOf(veh(2, speedMs = -12f)))) // 43 km/h
        a.observeFrame(radarState(listOf(veh(3, speedMs = -7f)))) // 25 km/h
        assertEquals(43, a.snapshot().peakClosingKmh)
    }

    @Test
    fun peakClosingIgnoresStationaryAndReceding() {
        val a = acc()
        a.observeFrame(
            radarState(
                listOf(
                    veh(1, speedMs = 0f), // stationary
                    veh(2, speedMs = 5f), // receding
                    veh(3, speedMs = -3f), // 11 km/h closing
                ),
            ),
        )
        assertEquals(10, a.snapshot().peakClosingKmh) // -3 * 3.6 = 10.8 → 10 (toInt truncates)
    }

    @Test
    fun aReadingAboveTheBoundAloneLeavesThePeakUnknown() {
        // 37.5 m/s is a phantom seen in ride captures.
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1, speedMs = -37.5f))))
        assertNull("a phantom alone leaves the peak unknown", a.snapshot().peakClosingKmh)
    }

    @Test
    fun aPhantomLeavesAnEarlierRealPeakAlone() {
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1, speedMs = -12f)))) // 43 km/h
        a.observeFrame(radarState(listOf(veh(2, speedMs = -37.5f))))
        a.observeFrame(radarState(listOf(veh(3, speedMs = -7f)))) // 25 km/h
        assertEquals(43, a.snapshot().peakClosingKmh)
    }

    @Test
    fun thePeakBoundIsThirtyFiveMetresPerSecondInclusive() {
        // Both sides on literal speeds, one radar quantum apart.
        val over = acc()
        over.observeFrame(radarState(listOf(veh(1, speedMs = -35.5f))))
        assertNull("one quantum over the bound is not a peak", over.snapshot().peakClosingKmh)

        val at = acc()
        at.observeFrame(radarState(listOf(veh(1, speedMs = -35f))))
        assertEquals("the bound itself is a peak", 126, at.snapshot().peakClosingKmh)
    }

    @Test
    fun peakClosingIsNullWhenNoApproachingVehicleObserved() {
        val a = acc()
        a.observeFrame(radarState(emptyList()))
        a.observeFrame(radarState(listOf(veh(1, speedMs = 0f)))) // stationary
        a.observeFrame(radarState(listOf(veh(1, speedMs = 5f)))) // receding
        assertNull(a.snapshot().peakClosingKmh)
    }

    // ── distance ridden ──────────────────────────────────────────────────────

    @Test
    fun distanceIntegratesBikeSpeedOverTime() {
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 5f)) // first frame, no prev → no integration
        clock.advance(1_000L) // 1 s elapsed
        a.observeFrame(radarState(bikeSpeedMs = 5f)) // 5 m/s * 1 s = 5 m
        clock.advance(2_000L) // 2 s elapsed
        a.observeFrame(radarState(bikeSpeedMs = 10f)) // ... carries 10 m/s for next interval
        val s = a.snapshot()
        // First interval: 5 m. Second integrated using last known speed at frame 2 (5 m/s) for 2s = 10 m.
        // Total: 15 m = 0.015 km.
        assertTrue(
            "expected ~0.015 km, got ${s.distanceRiddenKm}",
            s.distanceRiddenKm in 0.013f..0.017f,
        )
    }

    @Test
    fun distanceCarriesLastKnownBikeSpeedAcrossNullFrames() {
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 8f))
        clock.advance(1_000L)
        a.observeFrame(radarState(bikeSpeedMs = null)) // no speed update; previous still applies
        // 8 m/s * 1 s = 8 m
        assertTrue(a.snapshot().distanceRiddenKm in 0.007f..0.009f)
    }

    // ── distance: the radar's stationary floor ───────────────────────────────

    /** The radar as it streams: one full device-status frame with speed byte
     *  [rawSpeed] (0.25 m/s a step), then a frame with no target every
     *  [stepMs] for [durationMs], each snapshot fed to [a] through the real
     *  decoder. A still radar sends no further status frame, so the decoder
     *  carries the first one's speed on every snapshot. */
    private fun streamAtRawSpeed(a: RideStatsAccumulator, clock: FakeClock, rawSpeed: Int, durationMs: Long, stepMs: Long = 100L) {
        val decoder = RadarV2Decoder(nowMs = clock.provider)
        a.observeFrame(decoder.feed(byteArrayOf(0x06, 0x00, 0x00, 0x00, 0x00, rawSpeed.toByte()))!!)
        repeat((durationMs / stepMs).toInt()) {
            clock.advance(stepMs)
            a.observeFrame(decoder.feed(byteArrayOf(0x02, 0x00))!!)
        }
    }

    @Test
    fun theRadarsStationaryFloorAddsNoDistance() {
        // Raw 2 (0.5 m/s) is what the radar reports for a still bike, and the
        // speed the alert decider calls stopped.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        streamAtRawSpeed(a, clock, rawSpeed = 2, durationMs = 60_000L)
        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 0.0001f)
    }

    @Test
    fun oneStepAboveTheFloorIsRidden() {
        // Raw 3 (0.75 m/s) for a minute is 45 m.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        streamAtRawSpeed(a, clock, rawSpeed = 3, durationMs = 60_000L)
        assertEquals(0.045f, a.snapshot().distanceRiddenKm, 0.0005f)
    }

    @Test
    fun aParkedRadarsSessionPostsNoRideSummary() {
        // Forty minutes at the floor would be 1.2 km if the floor counted,
        // past the summary's distance floor, and the session would post a
        // summary and be kept in ride history.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        streamAtRawSpeed(a, clock, rawSpeed = 2, durationMs = 2_400_000L, stepMs = 1_000L)
        assertFalse(RideSummaryNotificationDecider.isMeaningful(a.snapshot()))
    }

    @Test
    fun aStopAtTheFloorStillMarksAChangeOnEveryFrame() {
        // The ride summary is published only on a change, and Home Assistant
        // marks it unavailable ten minutes after its last publish.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        val decoder = RadarV2Decoder(nowMs = clock.provider)
        a.observeFrame(decoder.feed(byteArrayOf(0x06, 0x00, 0x00, 0x00, 0x00, 0x02))!!)
        repeat(3) { i ->
            a.markPublished()
            clock.advance(1_000L)
            a.observeFrame(decoder.feed(byteArrayOf(0x02, 0x00))!!)
            assertTrue("frame $i", a.changedSinceLast())
        }
        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 0.0001f)
    }

    @Test
    fun aStepBelowTheFloorAddsNoDistanceAndStillMarksAChange() {
        // Raw 1 (0.25 m/s).
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        val decoder = RadarV2Decoder(nowMs = clock.provider)
        a.observeFrame(decoder.feed(byteArrayOf(0x06, 0x00, 0x00, 0x00, 0x00, 0x01))!!)
        repeat(3) { i ->
            a.markPublished()
            clock.advance(1_000L)
            a.observeFrame(decoder.feed(byteArrayOf(0x02, 0x00))!!)
            assertTrue("frame $i", a.changedSinceLast())
        }
        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 0.0001f)
    }

    @Test
    fun aCarriedSpeedOfZeroMarksNoChange() {
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = 0f))
        a.markPublished()
        clock.advance(1_000L)
        a.observeFrame(radarState(bikeSpeedMs = 0f))
        assertFalse(a.changedSinceLast())
    }

    // ── distance: the eBike's speed ──────────────────────────────────────────

    /** A frame whose distance runs on [ebikeSpeedMs], which the pipeline
     *  gives while the eBike's snapshot is fresh and null otherwise. */
    private fun RideStatsAccumulator.observeWithEBikeSpeed(state: RadarState, ebikeSpeedMs: Float?) = observeFrame(state, counting = false, turnState = TurnStateDecider.State.IDLE, ebikeSpeedMs = ebikeSpeedMs)

    @Test
    fun distanceIntegratesTheSpeedItIsGivenRatherThanTheRadars() {
        // The eBike's 6 m/s against the radar's 5 m/s, for one second.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 5f), 6f)
        clock.advance(1_000L)
        a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 5f), 6f)
        assertEquals(0.006f, a.snapshot().distanceRiddenKm, 0.00001f)
    }

    @Test
    fun aStopByTheEBikesSpeedStillMarksAChangeOnEveryFrame() {
        // The eBike reads 0.0 at a stop while the radar keeps its 0.5 m/s
        // floor. The change marker stays on the radar's speed, so the summary
        // still goes out each minute through the stop.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        val decoder = RadarV2Decoder(nowMs = clock.provider)
        a.observeWithEBikeSpeed(decoder.feed(byteArrayOf(0x06, 0x00, 0x00, 0x00, 0x00, 0x02))!!, 0f)
        repeat(3) { i ->
            a.markPublished()
            clock.advance(1_000L)
            a.observeWithEBikeSpeed(decoder.feed(byteArrayOf(0x02, 0x00))!!, 0f)
            assertTrue("frame $i", a.changedSinceLast())
        }
        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 0.0001f)
    }

    @Test
    fun theStationaryBarAppliesToTheSpeedGiven() {
        // A minute at 0.5 m/s adds nothing and at 0.51 m/s adds 30.6 m, while
        // the radar, lagging the stop, still reads 5 m/s.
        fun minuteAt(speedMs: Float): Float {
            val clock = FakeClock(start = 0L)
            val a = acc(clock)
            a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 5f), speedMs)
            repeat(60) {
                clock.advance(1_000L)
                a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 5f), speedMs)
            }
            return a.snapshot().distanceRiddenKm
        }
        assertEquals(0.0f, minuteAt(0.5f), 0.00001f)
        assertEquals(0.0306f, minuteAt(0.51f), 0.00001f)
    }

    @Test
    fun aMovingEBikeWithNoRadarSpeedAddsDistanceAndMarksAChange() {
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeWithEBikeSpeed(radarState(), 5f)
        a.markPublished()
        clock.advance(1_000L)
        a.observeWithEBikeSpeed(radarState(), 5f)
        assertTrue(a.changedSinceLast())
        assertEquals(0.005f, a.snapshot().distanceRiddenKm, 0.00001f)
    }

    @Test
    fun aRangeOnlyRideWithAnEBikeIsKeptOnItsDistanceAlone() {
        // Five minutes with no traffic, at the eBike's 4 m/s or with no eBike.
        fun ride(ebikeMs: Float?): RideStatsSnapshot {
            val clock = FakeClock(start = 0L)
            val a = acc(clock)
            a.observeWithEBikeSpeed(legacyState(emptyList()), ebikeMs)
            repeat(300) {
                clock.advance(1_000L)
                a.observeWithEBikeSpeed(legacyState(emptyList()), ebikeMs)
            }
            return a.snapshot()
        }
        fun posts(s: RideStatsSnapshot) = RideSummaryNotificationDecider.shouldPost(radarOffSinceMs = 300_000L, nowMs = 480_000L, alreadyPosted = false, snap = s, dwellMs = 180_000L)
        fun row(s: RideStatsSnapshot) = RideCheckpointDecider.plan(prevRecord = null, snap = s, radarOffSinceMs = null, nowMonoMs = 300_000L, nowWallMs = 300_000L)

        val with = ride(4f)
        assertEquals("no traffic to qualify on", 0L, with.exposureSeconds)
        assertTrue("the summary posts", posts(with))
        assertEquals("the history row", 1.2f, row(with)!!.distanceKm, 0.0001f)

        val without = ride(null)
        assertFalse(posts(without))
        assertNull(row(without))
    }

    @Test
    fun aSpeedThatStopsComingIsNotCarriedOnARadarWithNoSpeed() {
        // The eBike's 4 m/s for two intervals, then none on a radar that
        // reports no speed, as when its snapshot ages out: 8 m, and no more.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeWithEBikeSpeed(radarState(), 4f)
        clock.advance(1_000L)
        a.observeWithEBikeSpeed(radarState(), 4f)
        repeat(3) {
            clock.advance(1_000L)
            a.observeWithEBikeSpeed(radarState(), null)
        }
        assertEquals(0.008f, a.snapshot().distanceRiddenKm, 0.00001f)
    }

    @Test
    fun anEBikeSpeedOutsideTheBoundLeavesDistanceOnTheRadars() {
        // One second each beside the radar's 5 m/s. 182.04 m/s is a raw 65535.
        fun secondAt(ebikeMs: Float): Float {
            val clock = FakeClock(start = 0L)
            val a = acc(clock)
            a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 5f), ebikeMs)
            clock.advance(1_000L)
            a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 5f), ebikeMs)
            return a.snapshot().distanceRiddenKm
        }
        assertEquals(0.005f, secondAt(182.04f), 0.00001f)
        assertEquals(0.005f, secondAt(-1f), 0.00001f)
        assertEquals("the bound itself counts", 0.035f, secondAt(35f), 0.00001f)
        assertEquals(0.005f, secondAt(35.01f), 0.00001f)
    }

    @Test
    fun alertsWithNoSpeedToMeasureDistanceStayOutOfThePerKmRate() {
        // A radar that reports no speed, with eBike data for the first
        // kilometre: two alerts in it and three after it stops.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeWithEBikeSpeed(radarState(), 4f)
        repeat(250) {
            clock.advance(1_000L)
            a.observeWithEBikeSpeed(radarState(), 4f)
        }
        repeat(2) { a.observeAlertCue("beep count=1") }
        clock.advance(1_000L)
        a.observeWithEBikeSpeed(radarState(), null)
        repeat(3) { a.observeAlertCue("urgent") }
        clock.advance(3_349_000L) // an hour in all
        val s = a.snapshot()
        assertEquals(1.004f, s.distanceRiddenKm, 0.0001f)
        assertEquals("two alerts over the distance they came in", 1.992f, s.alertsPerKm!!, 0.001f)
        assertEquals("every alert counts per hour", 5f, s.alertsPerHourOfRide!!, 0.001f)
    }

    @Test
    fun withNoSpeedGivenTheRadarsLastSpeedIsCarried() {
        // No eBike, and frames the radar sends no speed with, as between its
        // status frames: 8 m/s carried over both intervals is 16 m.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeWithEBikeSpeed(radarState(bikeSpeedMs = 8f), null)
        repeat(2) {
            clock.advance(1_000L)
            a.observeWithEBikeSpeed(radarState(), null)
        }
        assertEquals(0.016f, a.snapshot().distanceRiddenKm, 0.00001f)
    }

    @Test
    fun thePassedGateStaysOnTheRadarsSpeed() {
        // A car closes, draws level and is lost beside the rider.
        fun ride(radarMs: Float, ebikeMs: Float): RideStatsSnapshot {
            val a = acc()
            a.observeWithEBikeSpeed(radarState(listOf(veh(1, distanceM = 20)), bikeSpeedMs = radarMs), ebikeMs)
            a.observeWithEBikeSpeed(radarState(listOf(veh(1, distanceM = 2)), bikeSpeedMs = radarMs), ebikeMs)
            a.observeWithEBikeSpeed(radarState(bikeSpeedMs = radarMs), ebikeMs)
            return a.snapshot()
        }
        assertEquals(1, ride(radarMs = 5f, ebikeMs = 0f).vehiclesPassed)
        assertEquals(0, ride(radarMs = 0.5f, ebikeMs = 5f).vehiclesPassed)
    }

    @Test
    fun aRideWithNoEBikeKeepsItsDistance() {
        // The committed replay fixture through the real decoder, with no
        // eBike speed, as the pipeline gives it with no eBike: the fixture's
        // distance on the radar's speed alone.
        var now = 0L
        val decoder = RadarV2Decoder(nowMs = { now })
        val a = RideStatsAccumulator({ now }, { now })
        javaClass.classLoader!!.getResourceAsStream("replay-fixture.txt")!!.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                val (ms, hex) = line.split(' ', limit = 2)
                now = ms.toLong()
                decoder.feed(hex.hexToBytes())?.let { a.observeWithEBikeSpeed(it, null) }
            }
        }
        assertEquals(0.3930395f, a.snapshot().distanceRiddenKm, 0f)
    }

    // ── exposure ─────────────────────────────────────────────────────────────

    @Test
    fun exposureCountsOnlyIntervalsWithTraffic() {
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(emptyList())) // no prev → no interval
        clock.advance(2_000L)
        a.observeFrame(radarState(listOf(veh(1)))) // traffic now; 2 s exposure
        clock.advance(3_000L)
        a.observeFrame(radarState(emptyList())) // no traffic; this 3s interval has traffic per the START frame
        clock.advance(1_000L)
        a.observeFrame(radarState(emptyList())) // no traffic this interval either
        // Exposure semantics: interval counts iff the FRAME being processed has any traffic.
        // Interval 2 (2s): empty→veh1, frame has traffic → 2s.
        // Interval 3 (3s): veh1→empty, frame has no traffic → 0s.
        // Interval 4 (1s): empty→empty → 0s.
        assertEquals(2L, a.snapshot().exposureSeconds)
    }

    // ── close-pass counters ──────────────────────────────────────────────────

    @Test
    fun closePassCountIncrementsPerEvent() {
        val a = acc()
        a.observeClosePass(closeEvent())
        a.observeClosePass(closeEvent())
        a.observeClosePass(closeEvent())
        assertEquals(3, a.snapshot().closePassCount)
    }

    @Test
    fun grazingCountTracksGrazingSubset() {
        val a = acc()
        a.observeClosePass(closeEvent(severity = ClosePassDetector.Severity.VERY_CLOSE))
        a.observeClosePass(closeEvent(severity = ClosePassDetector.Severity.GRAZING))
        a.observeClosePass(closeEvent(severity = ClosePassDetector.Severity.GRAZING))
        val s = a.snapshot()
        assertEquals(3, s.closePassCount)
        assertEquals(2, s.grazingCount)
    }

    @Test
    fun hgvCountTracksTruckSubset() {
        val a = acc()
        a.observeClosePass(closeEvent(size = VehicleSize.CAR))
        a.observeClosePass(closeEvent(size = VehicleSize.TRUCK))
        a.observeClosePass(closeEvent(size = VehicleSize.TRUCK))
        a.observeClosePass(closeEvent(size = VehicleSize.CAR))
        val s = a.snapshot()
        assertEquals(4, s.closePassCount)
        assertEquals(2, s.hgvClosePassCount)
    }

    // ── tightest pass ────────────────────────────────────────────────────────

    @Test
    fun tightestPassUpdatesOnNewMinimum() {
        val a = acc()
        a.observeClosePass(closeEvent(clearance = 0.8f, side = ClosePassDetector.Side.RIGHT))
        a.observeClosePass(closeEvent(clearance = 0.4f, side = ClosePassDetector.Side.LEFT))
        a.observeClosePass(closeEvent(clearance = 0.6f, side = ClosePassDetector.Side.RIGHT))
        val tp = a.snapshot().tightestPass
        assertNotNull(tp)
        assertEquals(0.4f, tp!!.clearanceM, 0.001f)
        assertEquals(ClosePassDetector.Side.LEFT, tp.side)
    }

    @Test
    fun tightestPassNullBeforeAnyEvent() {
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1))))
        assertNull(a.snapshot().tightestPass)
    }

    // ── p90 closing speed ────────────────────────────────────────────────────

    @Test
    fun p90PicksHighEndOfDistribution() {
        val a = acc()
        for (kmh in listOf(20, 25, 30, 35, 40, 45, 50, 55, 60, 70)) {
            a.observeClosePass(closeEvent(closingKmh = kmh))
        }
        val p90 = a.snapshot().closingSpeedP90Kmh
        assertNotNull(p90)
        assertTrue("p90 of 20..70 should sit near 60-65, got $p90", p90!! in 60..65)
    }

    @Test
    fun p90IsNullWithNoSamples() {
        val a = acc()
        assertNull(a.snapshot().closingSpeedP90Kmh)
    }

    // ── change detection ─────────────────────────────────────────────────────

    @Test
    fun changedSinceLastFlipsOnObserveFrame() {
        val a = acc()
        a.markPublished()
        assertEquals(false, a.changedSinceLast())
        a.observeFrame(radarState(listOf(veh(1))))
        assertEquals(true, a.changedSinceLast())
    }

    @Test
    fun changedSinceLastFlipsOnClosePass() {
        val a = acc()
        a.markPublished()
        assertEquals(false, a.changedSinceLast())
        a.observeClosePass(closeEvent())
        assertEquals(true, a.changedSinceLast())
    }

    @Test
    fun markPublishedClearsChangedFlag() {
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1))))
        assertEquals(true, a.changedSinceLast())
        a.markPublished()
        assertEquals(false, a.changedSinceLast())
    }

    @Test
    fun aCarAlreadyDetectedIsNoChangeToPublishAndANewOneIs() {
        // Docked and not closing, so it adds no exposure time and no peak.
        val clock = FakeClock()
        val a = acc(clock)
        val first = veh(1, speedMs = 0f, isAlongsideStationary = true)
        val second = veh(2, speedMs = 0f, isAlongsideStationary = true)
        a.observeFrame(radarState(listOf(first)))
        a.markPublished()
        clock.advance(1_000L)
        a.observeFrame(radarState(listOf(first)))
        assertFalse(a.changedSinceLast())
        clock.advance(1_000L)
        a.observeFrame(radarState(listOf(first, second)))
        assertTrue(a.changedSinceLast())
    }

    // ── ride start ───────────────────────────────────────────────────────────

    @Test
    fun aRideWithNoFrameYetIsDatedFromConstruction() {
        val clock = FakeClock(start = 12_345L)
        val a = acc(clock)
        clock.advance(60_000L)
        assertEquals(12_345L, a.snapshot().rideStartedAtMs)
    }

    @Test
    fun theRideIsDatedFromItsFirstFrame() {
        // The service builds the accumulator when it starts, which can be
        // hours before the radar is switched on.
        val clock = FakeClock(start = 12_345L)
        val a = acc(clock)
        clock.advance(60_000L)
        a.observeFrame(radarState())
        clock.advance(6_000L) // a dropout mid-ride keeps the start
        a.observeFrame(radarState())
        assertEquals(72_345L, a.snapshot().rideStartedAtMs)
    }

    @Test
    fun theFirstFramesStartIsAChangeToPublish() {
        // Home Assistant may already hold the start from before the frame.
        val a = acc()
        a.markPublished()
        a.observeFrame(radarState())
        assertEquals(true, a.changedSinceLast())
    }

    @Test
    fun theHourlyRateCountsFromTheFirstFrame() {
        val clock = FakeClock()
        val a = acc(clock)
        clock.advance(36_000_000L) // ten hours before the radar is switched on
        a.observeFrame(radarState())
        repeat(6) { a.observeAlertCue("beep count=3") }
        clock.advance(1_800_000L)
        assertEquals(12.0f, a.snapshot().alertsPerHourOfRide!!, 1e-4f)
    }

    // ── alarm-fatigue rates ───────────────────────────────────────────────────

    /**
     * 12 km at 10 m/s, integrated the way a ride actually arrives: a frame a
     * second for 1200 s. Two frames 20 minutes apart would be quicker but
     * would only accumulate because of the very gap the accumulator now
     * refuses to integrate, so the helper would be testing the bug.
     */
    private fun rideTwelveKm(a: RideStatsAccumulator, clock: FakeClock) {
        a.observeFrame(radarState(bikeSpeedMs = 10f)) // seed speed, no integration yet
        repeat(1_200) {
            clock.advance(1_000L)
            a.observeFrame(radarState(bikeSpeedMs = 10f))
        }
    }

    @Test
    fun freshRideHasNullAlarmRates() {
        val s = acc().snapshot()
        assertNull(s.alertsPerKm)
        assertNull(s.alertsPerHourOfRide)
    }

    @Test
    fun rideStartTracksWallWhileDistanceTracksMonotonic() {
        // The dual-clock split: rideStartedAtMs is the wall epoch
        // (exported/persisted), while distance + duration integrate on the
        // monotonic clock so a mid-ride wall jump can't inflate or drop them.
        val wall = FakeClock(start = 1_700_000_000_000L)
        val mono = FakeClock(start = 10_000L)
        val a = RideStatsAccumulator(wall.provider, mono.provider)
        assertEquals(1_700_000_000_000L, a.rideStartedAtMs)
        a.observeFrame(radarState(bikeSpeedMs = 10f))
        wall.advance(-3_600_000L) // wall clock steps back 1 h mid-ride
        mono.advance(1_000L) // 1 s of real elapsed time
        a.observeFrame(radarState(bikeSpeedMs = 10f))
        val s = a.snapshot()
        // rideStartedAtMs is the wall value at the first frame, immune to the
        // later wall jump; distance is the 1 s monotonic dt at 10 m/s.
        assertEquals(1_700_000_000_000L, s.rideStartedAtMs)
        assertEquals(0.01f, s.distanceRiddenKm, 1e-4f)
    }

    @Test
    fun thirtyMinuteRideWithSixAlarmsYieldsTwelvePerHourAndHalfPerKm() {
        val clock = FakeClock()
        val a = acc(clock)
        rideTwelveKm(a, clock)
        repeat(3) { a.observeAlertCue("beep count=3") }
        repeat(3) { a.observeAlertCue("urgent") }
        clock.advance(600_000L) // total ride elapsed (monotonic) = 30 min
        val s = a.snapshot()
        assertEquals(0.5f, s.alertsPerKm!!, 1e-4f)
        assertEquals(12.0f, s.alertsPerHourOfRide!!, 1e-4f)
    }

    @Test
    fun oneCueWithZeroDistanceSuppressesPerKmButKeepsPerHour() {
        val clock = FakeClock()
        val a = acc(clock)
        a.observeAlertCue("beep count=2")
        clock.advance(60_000L) // 1 min elapsed, no distance ridden
        val s = a.snapshot()
        assertNull("div-by-zero distance must not publish a per-km rate", s.alertsPerKm)
        assertEquals(60.0f, s.alertsPerHourOfRide!!, 1e-4f)
    }

    @Test
    fun informationalCuesAreExcludedFromTheAlarmTally() {
        val clock = FakeClock()
        val a = acc(clock)
        rideTwelveKm(a, clock)
        a.observeAlertCue("clear")
        a.observeAlertCue("radar_drop")
        a.observeAlertCue("radar_reconnect")
        val s = a.snapshot()
        // Distance accrued (so not null) but no alarm cue counted -> rate 0.
        assertEquals(0.0f, s.alertsPerKm!!, 1e-4f)
        assertEquals(0.0f, s.alertsPerHourOfRide!!, 1e-4f)
    }

    @Test
    fun failedCuesAreExcludedFromTheAlarmTally() {
        // A `cue_failed ` line means the speaker stayed silent; counting it
        // would inflate alerts-per-km with alerts the rider never heard. The
        // exclusion must hold even though the failed tag CONTAINS the bare
        // alarm tags - a match loosened from startsWith to contains would
        // silently count them, and only this test would notice.
        val clock = FakeClock()
        val a = acc(clock)
        rideTwelveKm(a, clock)
        a.observeAlertCue("cue_failed beep count=2")
        a.observeAlertCue("cue_failed urgent")
        val s = a.snapshot()
        assertEquals(0.0f, s.alertsPerKm!!, 1e-4f)
        assertEquals(0.0f, s.alertsPerHourOfRide!!, 1e-4f)
    }

    // ── distance: carried-speed positivity gate ───────────────────────────────

    // covers RideStatsAccumulator.kt:78
    @Test
    fun negativeCarriedSpeedAccruesNoDistance() {
        // A spurious negative bike speed must never subtract distance. The
        // first frame seeds lastBikeSpeedMs = -5, so the next interval's
        // speedForInterval is -5f, which neither speed gate lets through.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(bikeSpeedMs = -5f)) // seed carried speed = -5
        clock.advance(1_000L)
        a.observeFrame(radarState(bikeSpeedMs = -5f))
        assertEquals(0.0f, a.snapshot().distanceRiddenKm, 1e-6f)
    }

    // ── exposure filters ──────────────────────────────────────────────────────

    // covers RideStatsAccumulator.kt:87
    @Test
    fun exposureSkipsAlongsideStationaryFrames() {
        // The interval is attributed to the current frame's traffic. A frame
        // whose only vehicle is alongside-stationary does not count as
        // in-traffic, so exposure stays 0. Kills a mutant that drops the
        // `!v.isAlongsideStationary` term from anyTraffic.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(emptyList())) // seed prev
        clock.advance(2_000L)
        a.observeFrame(radarState(listOf(veh(1, isAlongsideStationary = true))))
        assertEquals(0L, a.snapshot().exposureSeconds)
    }

    // covers RideStatsAccumulator.kt:88
    @Test
    fun exposureCountsLateralUnknownFrames() {
        // A sentinel frame IS real traffic: the car is there and its distance
        // is measured, which is all this gate asks. Skipping it stopped "in
        // traffic" time accruing while the radar was actively reporting a
        // vehicle behind the rider.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(emptyList())) // seed prev
        clock.advance(2_000L)
        a.observeFrame(radarState(listOf(veh(1, lateralUnknown = true))))
        assertEquals(2L, a.snapshot().exposureSeconds)
    }

    // covers RideStatsAccumulator.kt:89
    @Test
    fun exposureSkipsOutOfRangeFrames() {
        // A vehicle beyond MAX_TRACK_DISTANCE_M (40 m) does not put the rider
        // in traffic for exposure purposes. Kills a mutant that drops or widens
        // the `v.distanceM in 0..MAX_TRACK_DISTANCE_M` bound in anyTraffic.
        val clock = FakeClock(start = 0L)
        val a = acc(clock)
        a.observeFrame(radarState(emptyList())) // seed prev
        clock.advance(2_000L)
        a.observeFrame(radarState(listOf(veh(1, distanceM = 50))))
        assertEquals(0L, a.snapshot().exposureSeconds)
    }

    // ── extrema: out-of-range skip ────────────────────────────────────────────

    @Test
    fun outOfRangeVehicleSkippedForPeakClosing() {
        // A vehicle beyond MAX_TRACK_DISTANCE_M is `continue`d before the
        // peak-closing update, however fast it closes.
        val a = acc()
        a.observeFrame(radarState(listOf(veh(1, distanceM = 50, speedMs = -20f))))
        assertNull("out-of-range vehicle must not set peak closing", a.snapshot().peakClosingKmh)
    }

    // ── p90: exact interpolated values ────────────────────────────────────────

    // covers RideStatsAccumulator.kt:213
    @Test
    fun p90InterpolatesExactlyBetweenTwoSamples() {
        // [10, 20]: rank = 0.9 * (2 - 1) = 0.9, lo = 0, hi = 1, frac = 0.9.
        // value = (10 + 0.9 * (20 - 10)).toInt() = 19.0.toInt() = 19.
        // Asserting the exact value (not a range) so a dropped interpolation
        // term (e.g. returning sorted[lo] = 10) fails.
        val a = acc()
        a.observeClosePass(closeEvent(closingKmh = 10))
        a.observeClosePass(closeEvent(closingKmh = 20))
        assertEquals(19, a.snapshot().closingSpeedP90Kmh)
    }

    // covers RideStatsAccumulator.kt:213
    @Test
    fun p90OfSingleSampleIsThatSample() {
        // [42]: size 1, rank = 0.9 * 0 = 0, lo = 0, hi = min(1, 0) = 0,
        // frac = 0. value = (42 + 0 * 0).toInt() = 42. Exercises the hi-clamp
        // (min(lo + 1, size - 1)) that prevents an index overflow on one sample.
        val a = acc()
        a.observeClosePass(closeEvent(closingKmh = 42))
        assertEquals(42, a.snapshot().closingSpeedP90Kmh)
    }
}
