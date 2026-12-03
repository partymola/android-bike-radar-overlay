// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/** Colour band for a battery percentage shown in the UI. */
enum class BatteryChipLevel { NORMAL, LOW, CRITICAL }

/**
 * Is this reading at or below the rider's own low-battery threshold?
 *
 * The single predicate behind both low-battery surfaces: the chip's colour
 * band and the overlay's low-battery marker. They are one question asked in
 * two places, so they read one function - a threshold of 20 means "warn me at
 * 20 percent", and a rider who sees an amber chip must also get the marker.
 * Holding the boundary in two expressions is what let them answer differently
 * at exactly the threshold.
 */
fun batteryIsLow(pct: Int, lowThresholdPct: Int): Boolean = pct <= lowThresholdPct

/**
 * Band a battery reading against the rider's own low-battery threshold.
 *
 * The chip used fixed 10 / 20 cuts while `batteryLowThresholdPct` is
 * rider-configurable and drives the in-ride low-battery marker. Set the
 * threshold to 30 and the marker showed while the chip still rendered
 * neutral, so the number the rider was warned about and the number on screen
 * disagreed.
 *
 * [CRITICAL] is half the threshold, keeping the shape of the original bands
 * (10 was half of the default 20) rather than inventing a second setting.
 */
fun batteryChipLevel(pct: Int, lowThresholdPct: Int): BatteryChipLevel = when {
    pct <= lowThresholdPct / 2 -> BatteryChipLevel.CRITICAL
    batteryIsLow(pct, lowThresholdPct) -> BatteryChipLevel.LOW
    else -> BatteryChipLevel.NORMAL
}

/**
 * Which devices the overlay should mark as low on battery.
 *
 * A reading only counts while it is recent enough to still describe the
 * device: an entry the app has not refreshed within [staleAfterMs] says
 * nothing about the battery now, and marking on it would be the
 * stale-reading-as-live-claim the chips also refuse to make.
 *
 * The two windows are deliberately different, not accidentally so: the
 * caller passes `BATTERY_STALE_MS` (15 min) here, while the chips use
 * `BATTERY_UI_FRESH_MS` (30 s). The marker is an in-ride glance at a slowly
 * moving quantity, where a reading minutes old is still worth showing; the
 * chip is a "connected right now" claim on a screen being read at rest,
 * where it is not. So a five-minute-old reading can mark on the overlay and
 * be dropped in Settings. That is intended; do not collapse them to one.
 *
 * Extracted rather than inlined in the overlay loop so the boundary has a
 * test of its own. Inline, it sat inside a coroutine no unit test reaches,
 * which is how it came to disagree with [batteryIsLow] by one percent.
 */
fun lowBatterySlugs(
    entries: Collection<BatteryEntry>,
    lowThresholdPct: Int,
    nowMs: Long,
    staleAfterMs: Long,
): Set<String> = entries
    .filter { batteryIsLow(it.pct, lowThresholdPct) && nowMs - it.readAtMs < staleAfterMs }
    .map { it.slug }
    .toSet()

/**
 * Of the [low] devices, the ones the overlay marks: the picked camera, and a
 * radar, known by its name ([DeviceNameMatcher.isUnambiguousRadar], the test
 * the battery read uses) or by address ([radarSlugs]: the linked and pinned
 * radars). The overlay draws any low device but the camera as the radar, and
 * a camera the rider has unpicked keeps its last reading on [BatteryStateBus]
 * (`aCameraNoLongerPickedIsNotMarked`).
 */
fun overlayBatterySlugs(
    low: Set<String>,
    entries: Map<String, BatteryEntry>,
    dashcamSlug: String?,
    radarSlugs: Set<String>,
): Set<String> = low.filterTo(HashSet()) { slug ->
    slug == dashcamSlug ||
        slug in radarSlugs ||
        entries[slug]?.let { DeviceNameMatcher.isUnambiguousRadar(it.name) } == true
}
