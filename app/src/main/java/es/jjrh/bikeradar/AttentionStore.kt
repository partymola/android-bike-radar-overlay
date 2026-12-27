// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.SharedPreferences
import es.jjrh.bikeradar.data.writeFromThisThread
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single-slot persistence for the current needs-attention feed.
 *
 * [RideEndReporter] writes the freshly derived items once per ride summary
 * (see its `maybePostRideSummary`); the home screen reads them back so the
 * attention card survives a process death - the rider's recovery path when
 * the post-ride notification is dismissed by mistake. One mutable slot, not
 * an append-only log, so [save] fully replaces the set:
 * this ride's items are the whole truth, and an empty list clears the card.
 * A ride that ends after a mid-ride restart with no summary of its own adds
 * the restart to the stored set instead (`AttentionItemsDeriver.withRestart`),
 * until the next summary replaces it.
 *
 * Stored as a compact JSON array of `{k, v}` objects (kind ordinal name +
 * optional value) in its own SharedPreferences file. Corrupt or
 * unknown-kind entries are skipped on read rather than failing the load.
 */
internal class AttentionStore(private val prefs: SharedPreferences) {

    fun save(items: List<AttentionItem>) {
        val arr = JSONArray()
        for (item in items) {
            val o = JSONObject().put(KEY_KIND, item.kind.name)
            if (item.value != null) o.put(KEY_VALUE, item.value)
            arr.put(o)
        }
        prefs.edit().putString(KEY_ITEMS, arr.toString()).writeFromThisThread()
    }

    /** Rider dismissed an item from the home card: drop that kind from the
     *  persisted set. The next ride summary re-derives the whole set, so a
     *  condition that still holds (a battery still low) comes back then, a
     *  battery's only if its level was read for that ride -
     *  dismiss mutes the current feed, it is not an ack that survives rides. */
    fun remove(kind: AttentionKind) {
        save(load().filterNot { it.kind == kind })
    }

    fun load(): List<AttentionItem> {
        val raw = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val kind = runCatching { AttentionKind.valueOf(o.getString(KEY_KIND)) }.getOrNull()
                    ?: return@mapNotNull null
                val value = if (o.has(KEY_VALUE) && !o.isNull(KEY_VALUE)) o.getInt(KEY_VALUE) else null
                AttentionItem(kind, value)
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    companion object {
        const val PREFS_NAME = "attention"
        private const val KEY_ITEMS = "items"
        private const val KEY_KIND = "k"
        private const val KEY_VALUE = "v"
    }
}
