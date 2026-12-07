// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Which records of the range-only stream are one car, and what the cues make
 * of it. A track is keyed on `vid & 0x7F`. In six rides with traffic from one
 * radar unit in its range-only mode, bit 6 set and cleared within running
 * tracks and no packet held both `v` and `v ^ 0x40`; no capture shows whether
 * any radar uses bit 6 as part of the id. So a record on the sibling key is
 * the same car only when it is 2 m or less from the other form in one packet,
 * or within 10 m of a sibling track heard in the last 800 ms that the packet
 * did not name; otherwise it is another car. Not covered: two cars on sibling
 * ids that never share a packet show as one when the later appears inside
 * that window and distance.
 *
 * A track's id and birth are fixed when it is born, or born again after
 * [RadarV1Decoder.STALE_MS] unseen, and the decider and the ride count tell
 * cars apart by id and birth, as on the full-data stream.
 *
 * The cue tests drive packets through the real decoder and decider, each
 * payload decided as the legacy loop publishes it, at a 20 m alert distance
 * with no rider speed: bands 3 within 6 m, 2 within 13 m, 1 within 20 m.
 */
class RadarV1TrackIdentityTest {

    /** A threat packet of (vid, metres) records, vids as sent, flag 0. */
    private fun threat(vararg records: Pair<Int, Int>): ByteArray = byteArrayOf(0x02) +
        records.fold(ByteArray(0)) { a, (vid, d) -> a + byteArrayOf(vid.toByte(), d.toByte(), 0) }

    private fun tracks(state: RadarState?) = state?.vehicles?.map { it.id to it.distanceM }

    private fun births(state: RadarState?) = state?.vehicles?.associate { it.id to it.bornAtMs }

    /** Feeds each (time, packet) to a fresh decoder; returns it and the last state. */
    private fun run(vararg steps: Pair<Long, ByteArray>): Pair<RadarV1Decoder, RadarState?> {
        var now = 0L
        val d = RadarV1Decoder(nowMs = { now })
        var state: RadarState? = null
        for ((t, packet) in steps) {
            now = t
            state = d.feed(packet)
        }
        return d to state
    }

    // ── the decoder ──────────────────────────────────────────────────────

    @Test
    fun aFlipOfBit6KeepsOneTrackAndItsBirth() {
        val (_, state) = run(1_000L to threat(0x81 to 10), 1_100L to threat(0xC1 to 9))
        assertEquals(listOf(1 to 9), tracks(state))
        assertEquals(1_000L, state!!.vehicles.single().bornAtMs)
        assertEquals(1_100L, state.vehicles.single().heardAtMs)
    }

    @Test
    fun aFlipBackKeepsTheTrackItsIdAndItsBirth() {
        val (_, state) = run(1_000L to threat(0x81 to 10), 1_100L to threat(0xC1 to 9), 1_200L to threat(0x81 to 10))
        assertEquals(listOf(1 to 10), tracks(state))
        assertEquals(mapOf(1 to 1_000L), births(state))
    }

    @Test
    fun aSiblingRecordWithin10mOfTheLiveTrackContinuesItAndOneFurtherIsASecondCar() {
        assertEquals(listOf(1 to 30), tracks(run(1_000L to threat(0x81 to 20), 1_100L to threat(0xC1 to 30)).second))
        assertEquals(listOf(1 to 20, 65 to 31), tracks(run(1_000L to threat(0x81 to 20), 1_100L to threat(0xC1 to 31)).second))
    }

    @Test
    fun aSiblingRecordFarFromTheLiveTrackIsASecondCarThatStays() {
        val (d, state) = run(
            1_000L to threat(0x81 to 30),
            1_100L to threat(0xC1 to 8),
            1_200L to threat(0x81 to 29),
        )
        assertEquals(listOf(65 to 8, 1 to 29), tracks(state))
        assertEquals(mapOf(65 to 1_100L, 1 to 1_000L), births(state))
        assertEquals("frames=3 hb=0 threat=3 rec=3 split=1 unparsed=0", d.sessionTally(frames = 3))
    }

    @Test
    fun bothFormsInOnePacketFarApartAreTwoCarsCountedAsOneSplit() {
        val (d, state) = run(
            1_000L to threat(0x81 to 30, 0xC1 to 8),
            1_100L to threat(0x81 to 30, 0xC1 to 8),
        )
        assertEquals(listOf(65 to 8, 1 to 30), tracks(state))
        assertEquals("frames=2 hb=0 threat=2 rec=4 split=1 unparsed=0", d.sessionTally(frames = 2))
    }

    @Test
    fun bothFormsInOnePacketWithin2mAreOneCarAtTheNearerForm() {
        assertEquals(listOf(1 to 7), tracks(run(1_000L to threat(0x81 to 7, 0xC1 to 7)).second))
        assertEquals(listOf(1 to 7), tracks(run(1_000L to threat(0xC1 to 9, 0x81 to 7)).second))
        assertEquals(listOf(65 to 7), tracks(run(1_000L to threat(0x81 to 9, 0xC1 to 7)).second))
        assertEquals(listOf(1 to 7, 65 to 10), tracks(run(1_000L to threat(0x81 to 7, 0xC1 to 10)).second))
        val (d, _) = run(1_000L to threat(0x81 to 7, 0xC1 to 9))
        assertEquals("frames=1 hb=0 threat=1 rec=2 split=0 unparsed=0", d.sessionTally(frames = 1))
    }

    @Test
    fun bothFormsInOnePacketWithin2mContinueTheLiveTrack() {
        for (packet in listOf(threat(0x81 to 10, 0xC1 to 11), threat(0xC1 to 11, 0x81 to 10), threat(0x81 to 11, 0xC1 to 10))) {
            val (_, state) = run(1_000L to threat(0xC1 to 12), 1_100L to packet)
            assertEquals(listOf(65 to 10), tracks(state))
            assertEquals(mapOf(65 to 1_000L), births(state))
        }
    }

    @Test
    fun aTrackReportedOnItsOwnKeyIsNotTakenOverByItsSibling() {
        val (_, state) = run(
            1_000L to threat(0x81 to 10, 0xC1 to 20),
            1_100L to threat(0x81 to 15, 0xC1 to 20),
            1_200L to threat(0x81 to 16),
        )
        assertEquals(listOf(1 to 16, 65 to 20), tracks(state))
        assertEquals(mapOf(1 to 1_000L, 65 to 1_000L), births(state))
    }

    @Test
    fun aSiblingTrackIsContinuedOnlyIfHeardWithin800ms() {
        assertEquals(listOf(1 to 9), tracks(run(1_000L to threat(0x81 to 10), 1_800L to threat(0xC1 to 9)).second))
        assertEquals(listOf(65 to 9, 1 to 10), tracks(run(1_000L to threat(0x81 to 10), 1_801L to threat(0xC1 to 9)).second))
    }

    @Test
    fun aSiblingRecordAtTheFarSentinelStillNamesItsKeyInThePacket() {
        val (d, state) = run(1_000L to threat(0x81 to 10), 1_100L to threat(0x81 to 0xFF, 0xC1 to 9))
        assertEquals(listOf(65 to 9, 1 to 10), tracks(state))
        assertEquals("frames=2 hb=0 threat=2 rec=2 split=1 unparsed=0", d.sessionTally(frames = 2))
    }

    @Test
    fun theSkipped0xFDFirstRecordNamesNoKey() {
        // That shape is skipped as a possible marker rather than read as a
        // target, so a 0xBD record beside it still continues the live track
        // on 0xFD.
        val (_, state) = run(1_000L to threat(0xFD to 5), 1_100L to threat(0xFD to 0, 0xBD to 6))
        assertEquals(listOf(125 to 6), tracks(state))
    }

    @Test
    fun twoCarsOnSiblingIdsStayTwoWhenTheyDrawWithin2m() {
        val (_, state) = run(1_000L to threat(0x81 to 10, 0xC1 to 20), 1_100L to threat(0x81 to 15, 0xC1 to 16))
        assertEquals(listOf(1 to 15, 65 to 16), tracks(state))
    }

    @Test
    fun aSiblingReportedInTheSamePacketIsNotContinuedFromIt() {
        for (packet in listOf(threat(0x81 to 10, 0xC1 to 15), threat(0xC1 to 15, 0x81 to 10))) {
            val (d, state) = run(1_000L to threat(0x81 to 10), 1_100L to packet)
            assertEquals(listOf(1 to 10, 65 to 15), tracks(state))
            assertEquals(mapOf(1 to 1_000L, 65 to 1_100L), births(state))
            assertEquals("frames=2 hb=0 threat=2 rec=3 split=1 unparsed=0", d.sessionTally(frames = 2))
        }
    }

    @Test
    fun aNewCarBesideAContinuedTrackIsANewBirthOnTheFreeId() {
        val (_, state) = run(
            1_000L to threat(0x81 to 10),
            1_100L to threat(0xC1 to 9),
            1_200L to threat(0xC1 to 8, 0x81 to 30),
        )
        assertEquals(listOf(1 to 8, 65 to 30), tracks(state))
        assertEquals(mapOf(1 to 1_000L, 65 to 1_200L), births(state))
    }

    @Test
    fun theTwoIdsOfAPairStayDistinctAsTracksComeAndGo() {
        val (_, state) = run(
            1_000L to threat(0x81 to 10),
            // Continued on 0xC1, keeping id 1.
            1_100L to threat(0xC1 to 9),
            // A second car on 0x81 takes the free id, 65.
            1_200L to threat(0x81 to 30),
            2_000L to threat(0x81 to 30),
            3_000L to threat(0x81 to 30),
            // The first car has aged out; a new car on 0xC1 takes id 1.
            3_200L to threat(0x81 to 29, 0xC1 to 5),
        )
        assertEquals(listOf(1 to 5, 65 to 29), tracks(state))
        assertEquals(mapOf(1 to 3_200L, 65 to 1_200L), births(state))
    }

    @Test
    fun aVid0xFDRecordNearALiveTrack61ContinuesIt() {
        val (_, state) = run(1_000L to threat(0xBD to 12), 1_100L to threat(0xFD to 11))
        assertEquals(listOf(61 to 11), tracks(state))
    }

    @Test
    fun aTrackKeepsItsBirthWhileHeardAndGetsANewOneWhenSeenAgainAfterAgeingOut() {
        var now = 1_000L
        val d = RadarV1Decoder(nowMs = { now })
        fun birthAt(t: Long, metres: Int): Long {
            now = t
            return d.feed(threat(0x81 to metres))!!.vehicles.single().bornAtMs
        }
        assertEquals(1_000L, birthAt(1_000L, 20))
        // 2000 ms unseen is still the same track; 2001 ms is not.
        assertEquals(1_000L, birthAt(3_000L, 18))
        assertEquals(5_001L, birthAt(5_001L, 16))
    }

    @Test
    fun aRangeOnlyTrackCarriesNoBirthDistance() {
        // So the ghost filter, which reads the birth distance, never holds one.
        val v = RadarV1Decoder(nowMs = { 1_000L }).feed(threat(0x81 to 5))!!.vehicles.single()
        assertEquals(Int.MAX_VALUE, v.bornDistanceM)
        assertEquals(false, v.bornInformative)
    }

    @Test
    fun twoRecordsOfOneVidInOnePacketKeepTheNearer() {
        for (packet in listOf(threat(0x81 to 8, 0x81 to 30), threat(0x81 to 30, 0x81 to 8))) {
            val d = RadarV1Decoder(nowMs = { 1_000L })
            assertEquals(listOf(1 to 8), tracks(d.feed(packet)))
            assertEquals("frames=1 hb=0 threat=1 rec=2 split=0 unparsed=0", d.sessionTally(frames = 1))
        }
    }

    @Test
    fun aCollisionKeepsTheTracksBirth() {
        val (_, state) = run(1_000L to threat(0x81 to 12), 1_100L to threat(0x81 to 30, 0x81 to 11))
        assertEquals(mapOf(1 to 1_000L), births(state))
    }

    // ── the cues ─────────────────────────────────────────────────────────

    private class Ride {
        var now = 1_000L
        val decoder = RadarV1Decoder(nowMs = { now })
        val decider = AlertDecider()
        val heard = mutableListOf<String>()

        fun at(t: Long, payload: ByteArray) {
            now = t
            val state = decoder.feed(payload) ?: decoder.currentState()
            when (val ev = decider.decide(state.vehicles, alertMaxM = 20, nowMs = t)) {
                is AlertDecider.Event.Beep -> heard += "$t Beep(${ev.count})"
                AlertDecider.Event.Clear -> heard += "$t Clear"
                is AlertDecider.Event.UrgentApproach -> heard += "$t Urgent"
                AlertDecider.Event.None -> {}
            }
        }

        /** One payload every 100 ms from [from] to [to], built from the time. */
        fun every100(from: Long, to: Long, payload: (Long) -> ByteArray) {
            for (t in from..to step 100L) at(t, payload(t))
        }
    }

    /** A car closing 1 m every 100 ms from 20 m at t=1000 to 6 m at t=2400:
     *  heard at 1, 2 and 3. */
    private val approach = listOf("1100 Beep(1)", "1700 Beep(2)", "2400 Beep(3)")

    @Test
    fun aCarWhoseIdFlipsBit6IsNotAnnouncedAgain() {
        val r = Ride()
        r.every100(1_000L, 2_400L) { threat(0xA4 to (20 - (it - 1_000L) / 100).toInt()) }
        r.every100(2_500L, 2_900L) { threat(0xA4 to 6) }
        // The same car, its bit 6 now set, a metre nearer.
        r.every100(3_000L, 4_500L) { threat(0xE4 to 5) }
        assertEquals(approach, r.heard)
    }

    @Test
    fun aCarOnTheSiblingIdHeldBehindIsHeardWhenItClosesAfterTheFirstLeft() {
        val r = Ride()
        // Car A on 0xA4 closes from 16 m; car B on 0xE4 holds 19 m back, in
        // range so the road never reads clear, in the same packets and never
        // within 2 m of car A.
        r.every100(1_000L, 2_000L) { threat(0xA4 to (16 - (it - 1_000L) / 100).toInt(), 0xE4 to 19) }
        r.every100(2_100L, 2_900L) { threat(0xA4 to 6, 0xE4 to 19) }
        // Car A leaves; car B holds, then closes 1 m every 100 ms from 9000.
        r.every100(3_000L, 10_300L) { threat(0xE4 to (19 - maxOf(0L, it - 9_000L) / 100).toInt()) }
        // Car A was last tracked at 4900; 2 s later car B is heard at its own
        // band, then at each band it closes into.
        assertEquals(
            listOf("1100 Beep(1)", "1300 Beep(2)", "2000 Beep(3)", "6900 Beep(1)", "9600 Beep(2)", "10300 Beep(3)"),
            r.heard,
        )
    }

    @Test
    fun aDifferentCarOnTheSiblingIdSoonAfterIsTakenForTheFirst() {
        // The accepted cost of the continuity rule, deliberately: a car on the
        // sibling id within 800 ms and 10 m of the last report continues the
        // first car's track, so it is silent at every band the first was
        // heard at.
        val r = Ride()
        r.every100(1_000L, 2_400L) { threat(0xA4 to (20 - (it - 1_000L) / 100).toInt()) }
        r.every100(2_500L, 2_900L) { threat(0xA4 to 6) }
        // Car A goes quiet; 700 ms after it was last heard a different car
        // appears on 0xE4 12 m back and closes to 2 m.
        r.every100(3_000L, 3_500L) { byteArrayOf(0x02) }
        r.every100(3_600L, 4_600L) { threat(0xE4 to (12 - (it - 3_600L) / 100).toInt()) }
        assertEquals(approach, r.heard)
    }

    @Test
    fun aCarOnTheSiblingIdAfterTheFirstWentQuietIsANewCar() {
        val r = Ride()
        r.every100(1_000L, 2_400L) { threat(0xA4 to (20 - (it - 1_000L) / 100).toInt()) }
        r.every100(2_500L, 2_900L) { threat(0xA4 to 6) }
        // Car A goes quiet. 900 ms after it was last heard a car on 0xE4
        // appears 9 m behind where car A was and closes past it.
        r.every100(3_000L, 3_700L) { byteArrayOf(0x02) }
        r.every100(3_800L, 5_000L) { threat(0xE4 to (15 - (it - 3_800L) / 100).toInt()) }
        assertEquals(approach + listOf("4800 Beep(3)"), r.heard)
    }

    @Test
    fun aSecondCarOnAnIdHeardEarlierInTheEpisodeIsANewCar() {
        val r = Ride()
        r.every100(1_000L, 9_800L) { t ->
            val e = t - 1_000L
            val records = mutableListOf<Pair<Int, Int>>()
            // Car A on id 44, heard at 3 and last reported at 2500.
            if (e <= 1_500L) records += 0xAC to maxOf(6, (20 - e / 100).toInt())
            // Car C on id 31 comes into range behind it and settles in band 2.
            records += 0x9F to if (e <= 1_500L) 30 else maxOf(13, (19 - (e - 1_600L) / 500).toInt())
            // A second car on id 44, first reported at 5000 40 m back, closing
            // 2 m every 100 ms from 8000.
            if (e >= 4_000L) records += 0xAC to (40 - 2 * maxOf(0L, e - 7_000L) / 100).toInt()
            threat(*records.toTypedArray())
        }
        // Car A was last tracked at 4500; 2 s later car C is heard at its own
        // band, and the car on id 44 is heard as it closes past car C.
        assertEquals(approach + listOf("6500 Beep(2)", "9400 Beep(2)", "9700 Beep(3)"), r.heard)
    }

    @Test
    fun aLaterCarOnTheIdOfOneThatAgedOutIsHeardAtItsOwnBands() {
        // Guards the birth stamp: both cars publish id 26, so only their
        // births tell them apart.
        val r = Ride()
        r.every100(1_000L, 3_500L) { t -> threat(0x9A to maxOf(0, (20 - (t - 1_000L) / 100).toInt())) }
        r.every100(3_600L, 5_700L) { byteArrayOf(0x02) }
        // A second car on 0x9A, closing from 30 m.
        r.every100(5_800L, 8_500L) { t -> threat(0x9A to (30 - (t - 5_800L) / 100).toInt()) }
        // The first was last tracked at 5500, so 2 s later the second is heard
        // at its own band.
        assertEquals(approach + listOf("7500 Beep(2)", "8200 Beep(3)"), r.heard)
    }
}
