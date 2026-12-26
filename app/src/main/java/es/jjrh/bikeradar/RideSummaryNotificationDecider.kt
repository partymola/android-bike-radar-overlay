// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Decides when the post-ride summary notification fires and when the
 * per-ride stats begin a new ride. Pure JVM; the service evaluates it
 * from the walk-away tick.
 *
 * Model:
 *  - **Ride end** is "the radar has been off for [POST_DWELL_MS]". The
 *    radar powers down minutes after the bike stops moving, so a
 *    sustained off-episode is the most reliable radar-only end-of-ride
 *    signal; the dwell absorbs mid-ride drops, which reconnect well
 *    inside it. One post per off-episode. A later ride's summary
 *    replaces the notification. A restart notice can take the same slot
 *    ([RideSummaryEdgeTracker]).
 *  - **Meaningful-ride gate** ([isMeaningful]) keeps bench connects and
 *    doorstep blips silent: a ride must have accumulated real exposure,
 *    distance, or at least one close pass before a summary is worth a
 *    notification.
 *  - **Ride start** is a reconnect after an off-gap of at least the
 *    caller-supplied threshold (the service passes [NEW_RIDE_GAP_MS]), or
 *    after any gap in which the summary posted, since its totals are
 *    already in the ride history. So
 *    a stop with the radar off for [POST_DWELL_MS] splits a meaningful
 *    ride in two, deliberately (`RideSummaryEdgeTrackerTest`, "radar
 *    returns after a short off having posted starts a new ride anyway"). A
 *    shorter gap with no post continues the same ride and its stats. After
 *    a mid-ride restart, a return no tick saw counts too, judged on the
 *    radar's net off-time.
 *
 * This is a post-ride informational surface by design: silent channel,
 * no in-ride component. The restart notice in the same slot is about an
 * earlier ride, and can post as the next ride starts or a dwell after a
 * restart whose radar never streams. The notification is also bridged to a
 * paired watch by the platform for free.
 */
object RideSummaryNotificationDecider {

    /** Radar-off dwell before the summary posts. Long enough that a
     *  mid-ride BLE drop (reconnect loop caps at single-digit seconds,
     *  long-offline relaxation starts at 5 min at the soonest) never fires
     *  it; short enough that the summary is on the phone by the time the
     *  rider has parked and pulled out their phone. */
    const val POST_DWELL_MS = 180_000L

    /** A radar back after this long off starts a new ride, and a front camera
     *  back after it arms its light's failure alert again. A ride with no radar
     *  ends after this long with no riding, and a stretch of connecting attempts
     *  ([RadarLinkState.connectingSinceMs]) once no link has opened for longer
     *  than this. Fixed, not the rider's parked time
     *  ([es.jjrh.bikeradar.data.Prefs.radarLongOfflineThresholdMinutes]): at
     *  that one's 5 minutes, a radar back after a 10 minute stop would sound
     *  no "back" pulse, and one dead since such a stop would be cued late
     *  (`RadarLinkCoordinatorTest.aRadarBackAfterTenMinutesIsStillTheSameRide`,
     *  `aRadarDeadSinceATenMinuteStopIsStillThisRidesDrop`). */
    const val NEW_RIDE_GAP_MS = 30 * 60_000L

    /** Exposure floor: rides shorter than this with no other signal are
     *  treated as bench tests / doorstep blips. */
    const val MIN_EXPOSURE_SECONDS = 300L

    /** Distance floor that qualifies a ride on its own (short rides with
     *  the radar streaming the whole way are real rides). */
    const val MIN_DISTANCE_KM = 1.0f

    fun isMeaningful(snap: RideStatsSnapshot): Boolean = snap.exposureSeconds >= MIN_EXPOSURE_SECONDS ||
        snap.distanceRiddenKm >= MIN_DISTANCE_KM ||
        snap.closePassCount > 0

    fun shouldPost(
        radarOffSinceMs: Long?,
        nowMs: Long,
        alreadyPosted: Boolean,
        snap: RideStatsSnapshot,
    ): Boolean = radarOffSinceMs != null &&
        !alreadyPosted &&
        nowMs - radarOffSinceMs >= POST_DWELL_MS &&
        isMeaningful(snap)

    /** A reconnect after at least [longOffThresholdMs] of radar silence
     *  starts a new ride (fresh stats). */
    fun shouldStartNewRide(offDurationMs: Long, longOffThresholdMs: Long): Boolean = offDurationMs >= longOffThresholdMs
}
