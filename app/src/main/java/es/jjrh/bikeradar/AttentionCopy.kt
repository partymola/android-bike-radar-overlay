// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * Maps an [AttentionItem] to the string resource that renders it, so the
 * post-ride notification and the home-screen attention card show identical
 * wording without either owning the copy. Kept out of the deriver so the
 * derivation stays Android-free; kept out of both surfaces so they can't
 * drift apart.
 *
 * A [Line] is either a [Line.Simple] (one string, optional numeric arg) or a
 * [Line.Plural] (count-agreeing). The caller resolves it with the API it has
 * - `stringResource` / `pluralStringResource` in Compose, `getString` /
 * `getQuantityString` on a notification's `Resources`.
 */
object AttentionCopy {

    sealed interface Line {
        data class Simple(@StringRes val res: Int, val arg: Int?) : Line
        data class Plural(@PluralsRes val res: Int, val count: Int) : Line
    }

    fun lineFor(item: AttentionItem): Line = when (item.kind) {
        AttentionKind.RADAR_BATTERY -> Line.Simple(R.string.attention_radar_battery, item.value)
        AttentionKind.DASHCAM_BATTERY -> Line.Simple(R.string.attention_dashcam_battery, item.value)
        AttentionKind.EBIKE_BATTERY -> Line.Simple(R.string.attention_ebike_battery, item.value)
        AttentionKind.AUDIO_FAILURES -> Line.Plural(R.plurals.attention_audio_failures, item.value ?: 0)
        AttentionKind.UNCLEAN_RESTART -> Line.Simple(restartLine(item.value), null)
    }

    /** No cause, or one this build does not know, gets the general line. */
    private fun restartLine(cause: Int?): Int = when (cause) {
        RestartCause.LOW_MEMORY -> R.string.attention_restart_low_memory
        RestartCause.CRASHED -> R.string.attention_restart_crashed
        RestartCause.NOT_RESPONDING -> R.string.attention_restart_not_responding
        else -> R.string.attention_unclean_restart
    }
}
