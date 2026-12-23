// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class BatteryEntry(
    val slug: String,
    val name: String,
    val pct: Int,
    val readAtMs: Long = System.currentTimeMillis(),
    /** Monotonic (elapsedRealtime) sibling of [readAtMs], for staleness that
     *  must survive a wall-clock jump: the dashcam probe's ride cadence reads
     *  it, while the overlay's camera glyph and the screens read [readAtMs].
     *  The walk-away alarm reads neither
     *  (`RadarLinkCoordinator.dashcamHeardAtMs`,
     *  `RadarLinkCoordinatorTest.aSightingWithNoContactIsNotHeard`). */
    val lastSeenElapsedMs: Long = SystemClock.elapsedRealtime(),
    /** When [pct] was read, on elapsedRealtime. [BatteryStateBus.markSeen]
     *  leaves it, which keeps an earlier ride's level out of the charge
     *  reminders
     *  (`BikeRadarServiceRideEndTest.theDashcamChargeReminderIsNotRaisedFromAnEarlierRidesLevel`). */
    val levelReadElapsedMs: Long = lastSeenElapsedMs,
)

/**
 * Widest age at which a stored battery read may still be shown as a live
 * reading. Matches the window the radar and dashcam sub-screens already apply.
 *
 * The bus is never cleared in production - the service owns its lifetime - so
 * an entry read once at the start of a ride sits there for the rest of the
 * process. Any surface that renders an entry without checking this is claiming
 * a device is connected on the strength of a reading that may be hours old.
 */
const val BATTERY_UI_FRESH_MS = 30_000L

/** True when [readAtMs] is recent enough to render as a live reading. */
fun batteryReadIsFresh(
    readAtMs: Long,
    nowMs: Long,
    windowMs: Long = BATTERY_UI_FRESH_MS,
): Boolean = nowMs - readAtMs < windowMs

object BatteryStateBus {
    private val _entries = MutableStateFlow<Map<String, BatteryEntry>>(emptyMap())
    val entries: StateFlow<Map<String, BatteryEntry>> = _entries

    /** Store [entry] if its reading is a percentage, and say whether it was.
     *  Every reading passes through here, so this is the one range check: a
     *  caller sends a reading on only when this returns true
     *  (`onlyAPercentageIsTakenAndARefusalKeepsTheLastReading`). Atomic, so
     *  concurrent callers cannot drop each other's writes. */
    fun update(entry: BatteryEntry): Boolean {
        if (entry.pct !in 0..100) return false
        _entries.update { it + (entry.slug to entry) }
        return true
    }

    /** Refresh readAtMs (wall, what the glyph and screens show) and
     *  lastSeenElapsedMs (monotonic, the probe's ride cadence) on an existing
     *  entry without changing pct. Used when we
     *  see the device in an advert but the throttle is skipping the actual
     *  GATT read: the advert proves liveness to the screen, and is no contact
     *  as far as the walk-away alarm is concerned. Also when a device answers
     *  with a byte [update] refuses (`aRefusedReadingAfterAValidOneKeepsTheDeviceSeen`).
     *  No-op if the slug has no
     *  prior entry (first sighting still goes through a full read + [update]). */
    fun markSeen(
        slug: String,
        nowMs: Long = System.currentTimeMillis(),
        elapsedMs: Long = SystemClock.elapsedRealtime(),
    ) {
        _entries.update { prev ->
            val existing = prev[slug] ?: return@update prev
            prev + (slug to existing.copy(readAtMs = nowMs, lastSeenElapsedMs = elapsedMs))
        }
    }

    /** Empty the bus so this process-wide singleton doesn't leak entries
     *  between tests. Production has no need to clear (the service owns the
     *  lifetime); only the unit suite calls this from tearDown. */
    @VisibleForTesting
    fun clearForTest() {
        _entries.value = emptyMap()
    }
}
