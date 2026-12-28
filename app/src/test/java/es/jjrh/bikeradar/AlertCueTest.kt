// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the decider-event -> audio-cue mapping. This is the wiring
 * BikeRadarService runs on each new radar frame and DebugOverlayService on
 * each scenario frame; a mis-mapping (a close pass routed to the impact cue,
 * or a dropped beep count) would defeat the well-tested AlertDecider and
 * AlertBeeper on either end, so it is pinned here rather than left to the
 * untested service loop.
 */
class AlertCueTest {

    @Test fun clear_mapsToClear() {
        assertEquals(AlertCue.Clear, AlertCue.forEvent(AlertDecider.Event.Clear))
    }

    @Test fun urgent_mapsToUrgent() {
        assertEquals(
            AlertCue.Urgent,
            AlertCue.forEvent(AlertDecider.Event.UrgentApproach()),
        )
    }

    @Test fun none_mapsToSilence() {
        assertEquals(AlertCue.Silence, AlertCue.forEvent(AlertDecider.Event.None))
    }

    // The tier count is what distinguishes one beep cue from another, so it
    // has to survive the mapping at both ends of its range.
    @Test fun beep_countExtremesPropagate() {
        assertEquals(AlertCue.Beep(1), AlertCue.forEvent(AlertDecider.Event.Beep(1)))
        assertEquals(AlertCue.Beep(3), AlertCue.forEvent(AlertDecider.Event.Beep(3)))
    }
}
