// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideSummaryNotificationDeciderTest {

    private fun snap(
        exposureSeconds: Long = 0L,
        distanceKm: Float = 0f,
        closePasses: Int = 0,
    ) = RideStatsSnapshot(
        overtakesTotal = 10,
        closePassCount = closePasses,
        grazingCount = 0,
        hgvClosePassCount = 0,
        peakClosingKmh = null,
        closingSpeedP90Kmh = null,
        distanceRiddenKm = distanceKm,
        exposureSeconds = exposureSeconds,
        tightestPass = null,
        rideStartedAtMs = 0L,
        alertsPerKm = null,
        alertsPerHourOfRide = null,
    )

    @Test fun `each meaningful-ride signal qualifies on its own`() {
        assertTrue(RideSummaryNotificationDecider.isMeaningful(snap(exposureSeconds = 300L)))
        assertTrue(RideSummaryNotificationDecider.isMeaningful(snap(distanceKm = 1.0f)))
        assertTrue(RideSummaryNotificationDecider.isMeaningful(snap(closePasses = 1)))
        assertFalse(RideSummaryNotificationDecider.isMeaningful(snap(exposureSeconds = 299L, distanceKm = 0.9f)))
    }

    @Test fun `new ride starts only past the long-off threshold`() {
        val threshold = 30L * 60_000L
        assertFalse(RideSummaryNotificationDecider.shouldStartNewRide(threshold - 1, threshold))
        assertTrue(RideSummaryNotificationDecider.shouldStartNewRide(threshold, threshold))
    }
}
