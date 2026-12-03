// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * Minimal cue-playing surface. [AlertBeeper] implements it, and so does the
 * sound demo's lazily built player; the Debug cue preview, the demo and the
 * Alert sounds page are unit-tested against fakes of it, without an
 * AudioTrack-backed beeper.
 */
internal interface CuePlayer {
    fun play(beeps: Int)
    fun playClear()
    fun playUrgent()
    fun playRadarDropped()
    fun playRadarReconnected()
}

/**
 * The one mapping from an alert cue to a sound, shared by the ride, the debug
 * overlay and the sound demo, so none of them can route a cue to a different
 * sound than the others.
 */
internal fun CuePlayer.playCue(cue: AlertCue) {
    when (cue) {
        is AlertCue.Beep -> play(cue.count)
        AlertCue.Clear -> playClear()
        AlertCue.Urgent -> playUrgent()
        AlertCue.Silence -> {}
    }
}

/**
 * Pure dispatch for the dev cue-preview (Debug screen): play the cue named
 * [name] on [player], or nothing if the name is unknown or [player] is null
 * (the warm beeper is only allocated between onCreate and onDestroy). Names are
 * the `BikeRadarService.CUE_*` constants the Debug buttons send. Bypasses the
 * deciders' firing gates - purely the audio, to audition one cue in isolation.
 */
internal fun playPreviewCue(name: String?, player: CuePlayer?) {
    if (player == null) return
    when (name) {
        BikeRadarService.CUE_BEEP_1 -> player.play(1)
        BikeRadarService.CUE_BEEP_2 -> player.play(2)
        BikeRadarService.CUE_BEEP_3 -> player.play(3)
        BikeRadarService.CUE_CLEAR -> player.playClear()
        BikeRadarService.CUE_URGENT -> player.playUrgent()
        BikeRadarService.CUE_DROPPED -> player.playRadarDropped()
        BikeRadarService.CUE_RECONNECTED -> player.playRadarReconnected()
    }
}
