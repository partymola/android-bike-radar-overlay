// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.access

/**
 * What the settings row says about apps the rider has allowed.
 *
 * Pure, so the wording and the counting are testable without a screen. The
 * distinction that matters is between no app at all and an app allowed to
 * change the tail light: those are different levels of trust and the row
 * should not read the same for both.
 */
enum class RadarAccessSummary {
    /**
     * No counted grant allows anything. Settings does not count a grant
     * refused last time, so this can stand while such a grant is listed.
     */
    NONE,

    /** At least one app can see the radar; none can act on the hardware. */
    READING,

    /** At least one app can change the tail light or hide the overlay. */
    CONTROLLING,
    ;

    companion object {
        fun of(grants: List<RadarGrant>): RadarAccessSummary = when {
            grants.any { it.control } -> CONTROLLING
            grants.any { it.read } -> READING
            else -> NONE
        }
    }
}
