// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.SharedPreferences

/**
 * The name<->MAC cache for devices the app has seen (radar, dashcam). Persisted
 * as a `name|mac` string set so a battery advert can be attributed to a display
 * name, so the ride-summary and `ride_final` publishes can label their HA
 * entities, and so a radar that is not the pick, started with no sighting,
 * keeps its name (`DeviceStarter.startRadarIfIdle`). Pure SharedPreferences I/O -
 * extracted from [BikeRadarService] so the HA publisher and the dashcam read
 * path share one store instead of reaching back into the service. Entries a
 * readable paired list lacks are pruned at kickstart
 * (`DeviceStarter.kickstartFromCache`).
 */
internal class KnownDevices(private val prefs: SharedPreferences) {

    fun load(): List<Pair<String, String>> {
        val raw = prefs.getStringSet(KEY_KNOWN, emptySet()) ?: emptySet()
        return raw.mapNotNull {
            val p = it.split("|", limit = 2)
            if (p.size == 2) p[0] to p[1] else null
        }
    }

    fun save(devs: List<Pair<String, String>>) {
        prefs.edit().putStringSet(KEY_KNOWN, devs.map { "${it.first}|${it.second}" }.toSet()).apply()
    }

    companion object {
        private const val KEY_KNOWN = "known_devices"
    }
}
