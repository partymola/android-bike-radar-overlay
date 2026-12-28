// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies the phone-battery capture-log line shape: comment-prefixed
 * (so existing decoders skip it) and structured key=value pairs that
 * survive a `grep "# phone"` post-ride.
 */
class PhoneBatteryLogTest {

    private fun line(level: Int = 50, scale: Int = 100, tempDc: Int = 280, plugged: Int = 0, unixMs: Long = 1L) = BikeRadarService.formatPhoneBatteryLog(unixMs = unixMs, level = level, scale = scale, tempDc = tempDc, plugged = plugged)

    @Test fun aReadingIsWrittenAsPercentTemperatureAndCharging() {
        assertEquals("# phone t=1709123456789 level=87 temp_dc=285 charging=false", line(level = 87, tempDc = 285, unixMs = 1709123456789L))
        assertEquals("# phone t=1 level=50 temp_dc=250 charging=true", line(tempDc = 250, plugged = 2))
        // Some manufacturers report scale=200 for half-percent resolution.
        assertEquals("# phone t=1 level=50 temp_dc=280 charging=false", line(level = 100, scale = 200))
    }

    @Test fun aValueThePhoneDidNotGiveStillLeavesALine() {
        assertEquals("no level", "# phone t=1 level=-1 temp_dc=280 charging=false", line(level = -1))
        assertEquals("no scale", "# phone t=1 level=-1 temp_dc=280 charging=false", line(scale = 0))
        // EXTRA_TEMPERATURE absent → caller passes Int.MIN_VALUE.
        assertEquals("no temperature", "# phone t=1 level=50 temp_dc=-2147483648 charging=false", line(tempDc = Int.MIN_VALUE))
    }
}
