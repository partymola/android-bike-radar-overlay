// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.Vehicle
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The Overlay page's example traffic at [elapsedMs], for the strip on that page
 * only: it never goes to `RadarStateBus`. With [rangeOnly] it carries what a
 * distance-only radar reports.
 *
 * One car waits close behind, so the strip is never empty at any visual
 * distance, and three pass it. The rider is slow and the cars close at about
 * 22, 32 and 57 km/h. Adaptive colours paint the first amber where fixed ones
 * paint it green, and only the last is fast enough to turn the border red,
 * with either (`OverlayDemoTrafficTest`).
 */
internal fun overlayDemoState(elapsedMs: Long, rangeOnly: Boolean): RadarState {
    // Starts part way in, so the first picture already holds cars.
    val t = ((elapsedMs + FIRST_MOMENT_MS) % LOOP_MS) / 1000f
    val follower = Vehicle(
        id = 1,
        distanceM = (7.5f + 1.5f * sin(2f * PI.toFloat() * t / (LOOP_MS / 1000f))).roundToInt(),
        speedMs = 0f,
    )
    val passing = PASSING.mapNotNull { car ->
        val distance = (ENTERS_AT_M - car.closingMs * (t - car.entersAtS)).roundToInt()
        if (t < car.entersAtS || distance !in 1..ENTERS_AT_M.roundToInt()) {
            null
        } else {
            Vehicle(id = car.id, distanceM = distance, speedMs = -car.closingMs, lateralPos = car.lateralPos)
        }
    }
    val vehicles = listOf(follower) + passing
    return RadarState(
        vehicles = if (rangeOnly) {
            vehicles.map { Vehicle(id = it.id, distanceM = it.distanceM, speedMs = 0f, lateralUnknown = true) }
        } else {
            vehicles
        },
        timestamp = 0L,
        source = if (rangeOnly) DataSource.V1 else DataSource.V2,
        bikeSpeedMs = if (rangeOnly) null else 8f / 3.6f,
    )
}

private class PassingCar(val id: Int, val entersAtS: Float, val closingMs: Float, val lateralPos: Float)

private val PASSING = listOf(
    PassingCar(id = 2, entersAtS = 0f, closingMs = 6f, lateralPos = 0.55f),
    PassingCar(id = 3, entersAtS = 5f, closingMs = 9f, lateralPos = 0.45f),
    PassingCar(id = 4, entersAtS = 10f, closingMs = 16f, lateralPos = 0.6f),
)

private const val ENTERS_AT_M = 80f
private const val LOOP_MS = 16_000L
private const val FIRST_MOMENT_MS = 9_000L
