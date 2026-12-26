// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Pure logic for "did the rider take manual control of the front camera light".
 *
 * Unlike the radar tail light, the front camera DOES echo the mode we wrote on
 * its mode-state notify (6a4e2f14), so the override signal is a CHANGE in the
 * device-reported mode ([isChange]) to one that differs from the last mode WE
 * wrote ([isOverride]) - a physical side-button press. (The radar can't use the
 * second test: a radar type-override never updates 2f14 - see
 * [RadarLightOverrideDecider], which has only the first.)
 */
object CameraLightOverrideDecider {

    /**
     * True when the [observed] mode differs from [previous], the one before it
     * on this connection. The first on a connection has none before it and is
     * never a change: a camera reports its own mode once because it is
     * subscribed to.
     */
    fun isChange(previous: CameraLightMode?, observed: CameraLightMode): Boolean = previous != null && observed != previous

    /**
     * True when the [observed] device mode differs from the [expected] mode we
     * last wrote - the rider pressed the side button. A null [expected] (no write
     * has landed on this camera since it was last off for the deadband, or was
     * unpaired) is never an override; across a brief reconnect the last written
     * mode stands.
     */
    fun isOverride(expected: CameraLightMode?, observed: CameraLightMode): Boolean = expected != null && observed != expected

    /**
     * Clear a session override only after the front link has been down for at
     * least [deadbandMs]: a brief reconnect keeps the override across a blip
     * (don't fight the rider's deliberate choice), but a long gap / ride end
     * re-arms auto-mode. A null [offSinceMs] (never disconnected) never clears.
     */
    fun shouldClearOverride(offSinceMs: Long?, nowMs: Long, deadbandMs: Long): Boolean = offSinceMs != null && nowMs - offSinceMs >= deadbandMs
}
