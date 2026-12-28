// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Boundary coverage for [AttentionItemsDeriver]. Every threshold is pinned
 * on both sides (at, just below, just above) so a shifted comparison or a
 * flipped `<=`/`<` fails here - this is a `*Deriver`, held to the tighter
 * branch floor.
 */
class AttentionItemsDeriverTest {

    private fun inputs(
        radarBatteryPct: Int? = null,
        dashcamConfigured: Boolean = false,
        dashcamBatteryPct: Int? = null,
        ebikeSeen: Boolean = false,
        ebikeSoc: Int? = null,
        audioFailureCount: Int = 0,
        uncleanRestart: Boolean = false,
    ) = AttentionItemsDeriver.Inputs(
        radarBatteryPct = radarBatteryPct,
        dashcamConfigured = dashcamConfigured,
        dashcamBatteryPct = dashcamBatteryPct,
        ebikeSeen = ebikeSeen,
        ebikeSoc = ebikeSoc,
        audioFailureCount = audioFailureCount,
        uncleanRestart = uncleanRestart,
    )

    // ── radar battery ────────────────────────────────────────────────────

    @Test fun radarBattery_null_producesNoItem() {
        assertEquals(emptyList<AttentionItem>(), AttentionItemsDeriver.derive(inputs(radarBatteryPct = null)))
    }

    @Test fun radarBattery_atThreshold_fires() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 25)),
            AttentionItemsDeriver.derive(inputs(radarBatteryPct = 25)),
        )
    }

    @Test fun radarBattery_justBelowThreshold_fires() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 24)),
            AttentionItemsDeriver.derive(inputs(radarBatteryPct = 24)),
        )
    }

    @Test fun radarBattery_justAboveThreshold_silent() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(radarBatteryPct = 26)),
        )
    }

    // ── dashcam battery (gated on configured) ────────────────────────────

    @Test fun dashcamBattery_notConfigured_neverFires() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(dashcamConfigured = false, dashcamBatteryPct = 1)),
        )
    }

    @Test fun dashcamBattery_configuredNullReading_noItem() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(dashcamConfigured = true, dashcamBatteryPct = null)),
        )
    }

    @Test fun dashcamBattery_atThreshold_fires() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.DASHCAM_BATTERY, 25)),
            AttentionItemsDeriver.derive(inputs(dashcamConfigured = true, dashcamBatteryPct = 25)),
        )
    }

    @Test fun dashcamBattery_justAboveThreshold_silent() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(dashcamConfigured = true, dashcamBatteryPct = 26)),
        )
    }

    // ── eBike charge (gated on seen) ─────────────────────────────────────

    @Test fun ebike_notSeen_neverFires() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(ebikeSeen = false, ebikeSoc = 1)),
        )
    }

    @Test fun ebike_seenNullSoc_noItem() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(ebikeSeen = true, ebikeSoc = null)),
        )
    }

    @Test fun ebike_atThreshold_fires() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.EBIKE_BATTERY, 20)),
            AttentionItemsDeriver.derive(inputs(ebikeSeen = true, ebikeSoc = 20)),
        )
    }

    @Test fun ebike_justAboveThreshold_silent() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(ebikeSeen = true, ebikeSoc = 21)),
        )
    }

    // ── audio failures ───────────────────────────────────────────────────

    @Test fun audioFailures_zero_silent() {
        assertEquals(emptyList<AttentionItem>(), AttentionItemsDeriver.derive(inputs(audioFailureCount = 0)))
    }

    @Test fun audioFailures_one_fires() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.AUDIO_FAILURES, 1)),
            AttentionItemsDeriver.derive(inputs(audioFailureCount = 1)),
        )
    }

    // ── unclean restart ──────────────────────────────────────────────────

    @Test fun uncleanRestart_true_fires() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART)),
            AttentionItemsDeriver.derive(inputs(uncleanRestart = true)),
        )
    }

    @Test fun uncleanRestart_false_silent() {
        assertEquals(emptyList<AttentionItem>(), AttentionItemsDeriver.derive(inputs(uncleanRestart = false)))
    }

    @Test fun uncleanRestart_carriesItsCause() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 2)),
            AttentionItemsDeriver.derive(inputs(uncleanRestart = true).copy(restartCause = 2)),
        )
    }

    @Test fun aCauseWithNoRestartIsNoItem() {
        assertEquals(
            emptyList<AttentionItem>(),
            AttentionItemsDeriver.derive(inputs(uncleanRestart = false).copy(restartCause = 2)),
        )
    }

    // ── a restart reported on its own ────────────────────────────────────

    @Test fun withRestart_appendsItLastToThePreviousRidesItems() {
        assertEquals(
            listOf(
                AttentionItem(AttentionKind.RADAR_BATTERY, 12),
                AttentionItem(AttentionKind.AUDIO_FAILURES, 2),
                AttentionItem(AttentionKind.UNCLEAN_RESTART, 3),
            ),
            AttentionItemsDeriver.withRestart(
                listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 12), AttentionItem(AttentionKind.AUDIO_FAILURES, 2)),
                AttentionItem(AttentionKind.UNCLEAN_RESTART, 3),
            ),
        )
    }

    @Test fun withRestart_replacesAnOlderRestart() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.RADAR_BATTERY, 12), AttentionItem(AttentionKind.UNCLEAN_RESTART, 1)),
            AttentionItemsDeriver.withRestart(
                listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, 2), AttentionItem(AttentionKind.RADAR_BATTERY, 12)),
                AttentionItem(AttentionKind.UNCLEAN_RESTART, 1),
            ),
        )
    }

    @Test fun withRestart_onNothingStoredIsTheRestartAlone() {
        assertEquals(
            listOf(AttentionItem(AttentionKind.UNCLEAN_RESTART, null)),
            AttentionItemsDeriver.withRestart(emptyList(), AttentionItem(AttentionKind.UNCLEAN_RESTART, null)),
        )
    }

    // ── ordering ─────────────────────────────────────────────────────────

    @Test fun allItems_areInFixedOrder() {
        val items = AttentionItemsDeriver.derive(
            inputs(
                radarBatteryPct = 5,
                dashcamConfigured = true,
                dashcamBatteryPct = 5,
                ebikeSeen = true,
                ebikeSoc = 5,
                audioFailureCount = 2,
                uncleanRestart = true,
            ),
        )
        assertEquals(
            listOf(
                AttentionKind.RADAR_BATTERY,
                AttentionKind.DASHCAM_BATTERY,
                AttentionKind.EBIKE_BATTERY,
                AttentionKind.AUDIO_FAILURES,
                AttentionKind.UNCLEAN_RESTART,
            ),
            items.map { it.kind },
        )
    }

    // ── live-clear (home card) ───────────────────────────────────────────

    private val fullFeed = listOf(
        AttentionItem(AttentionKind.RADAR_BATTERY, 10),
        AttentionItem(AttentionKind.DASHCAM_BATTERY, 10),
        AttentionItem(AttentionKind.EBIKE_BATTERY, 10),
        AttentionItem(AttentionKind.AUDIO_FAILURES, 3),
        AttentionItem(AttentionKind.UNCLEAN_RESTART),
    )

    @Test fun filter_nullLive_keepsEverything() {
        assertEquals(
            fullFeed,
            AttentionItemsDeriver.filterUnresolved(fullFeed, AttentionItemsDeriver.LiveState(null, null, null)),
        )
    }

    @Test fun filter_eachBatteryAboveItsThresholdClearsItsOwnItemAlone() {
        val all = fullFeed.map { it.kind }
        fun left(radar: Int? = null, dashcam: Int? = null, ebike: Int? = null) = AttentionItemsDeriver
            .filterUnresolved(fullFeed, AttentionItemsDeriver.LiveState(radar, dashcam, ebike)).map { it.kind }
        // At the threshold the device is still low (resolved is strictly above).
        assertEquals(all, left(radar = 25, dashcam = 25, ebike = 20))
        assertEquals(all - AttentionKind.RADAR_BATTERY, left(radar = 26))
        assertEquals(all - AttentionKind.DASHCAM_BATTERY, left(dashcam = 26))
        assertEquals(all - AttentionKind.EBIKE_BATTERY, left(ebike = 21))
    }

    @Test fun filter_historicalItems_neverCleared() {
        val historical = listOf(
            AttentionItem(AttentionKind.AUDIO_FAILURES, 3),
            AttentionItem(AttentionKind.UNCLEAN_RESTART),
        )
        val live = AttentionItemsDeriver.LiveState(100, 100, 100)
        assertEquals(historical, AttentionItemsDeriver.filterUnresolved(historical, live))
    }
}
