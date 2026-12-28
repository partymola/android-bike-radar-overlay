// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.DashcamStatusDeriver.Config
import org.junit.Assert.assertEquals
import org.junit.Test

class DashcamStatusDeriverTest {

    private val fresh = 37_000L
    private val cold = 10_000L
    private val chosen = Config(warnWhenOff = true, selectedSlug = "front_cam_2")

    /** The session began at 1,000 s on the clock that dates the readings. */
    private fun derive(
        config: Config,
        entries: Map<String, BatteryEntry> = emptyMap(),
        nowMs: Long,
        seen: Boolean = false,
    ) = DashcamStatusDeriver.derive(config, entries, nowMs, 1_000_000L, seen, fresh, cold)

    private fun readAt(ms: Long, slug: String = "front_cam_2") = mapOf(slug to BatteryEntry(slug, "Front Cam", 80, readAtMs = ms))

    @Test fun warnOffAlwaysOk() {
        assertEquals(DashcamStatus.Ok, derive(chosen.copy(warnWhenOff = false), nowMs = 1_060_000L))
    }

    @Test fun noSelectionAlwaysOk() {
        assertEquals(DashcamStatus.Ok, derive(chosen.copy(selectedSlug = null), nowMs = 1_060_000L))
    }

    @Test fun aCameraNotSeenIsSearchedForFor10SecondsThenMissing() {
        assertEquals(DashcamStatus.Searching, derive(chosen, nowMs = 1_009_999L))
        assertEquals(DashcamStatus.Missing, derive(chosen, nowMs = 1_010_000L))
        assertEquals(10_000L, BikeRadarService.DASHCAM_COLD_START_MS)
    }

    @Test fun aSeenCameraIsOkFor37SecondsThenDropped() {
        val entries = readAt(1_020_000L)
        assertEquals(DashcamStatus.Ok, derive(chosen, entries, nowMs = 1_056_999L, seen = true))
        assertEquals(DashcamStatus.Dropped, derive(chosen, entries, nowMs = 1_057_000L, seen = true))
    }

    @Test fun selectedSlugMismatchBehavesAsUnseen() {
        // User selected "front_cam_2" but only a "front_cam_3" entry exists: treat as not seen.
        assertEquals(DashcamStatus.Missing, derive(chosen, readAt(1_014_000L, slug = "front_cam_3"), nowMs = 1_015_000L))
    }

    @Test fun seenLatchWinsOverColdStart() {
        // If the dashcam was seen and then went stale within the cold-start
        // window, we still treat it as Dropped — Searching is only for the
        // "no signal yet this session" case.
        assertEquals(DashcamStatus.Dropped, derive(chosen, readAt(965_000L), nowMs = 1_005_000L, seen = true))
    }
}
