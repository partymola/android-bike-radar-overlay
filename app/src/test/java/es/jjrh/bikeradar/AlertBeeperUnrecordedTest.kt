// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A cue played through [AlertBeeper.unrecorded] sounds as any other and is
 * reported behind a prefix, played or failed, so neither of the ride's tallies
 * (sounded alarms, failed plays) reads it.
 */
@RunWith(RobolectricTestRunner::class)
class AlertBeeperUnrecordedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cues = mutableListOf<String>()
    private var beeper: AlertBeeper? = null

    private fun beeper(plays: Boolean) = AlertBeeper(
        audioManager = context.getSystemService(AudioManager::class.java),
        executor = java.util.concurrent.Executor { it.run() },
        playTrackOverride = { plays },
        onCue = { cues += it },
    ).also { beeper = it }

    @After
    fun tearDown() {
        beeper?.release()
    }

    private fun CuePlayer.playEach() {
        play(3)
        playClear()
        playUrgent()
        playRadarDropped()
        playRadarReconnected()
    }

    @Test
    fun eachCueIsReportedUnrecorded() {
        beeper(plays = true).unrecorded.playEach()
        assertEquals(
            listOf(
                "unrecorded beep count=3",
                "unrecorded clear",
                "unrecorded urgent",
                "unrecorded radar_drop",
                "unrecorded radar_reconnect",
            ),
            cues,
        )
    }

    @Test
    fun aFailedOneIsReportedUnrecordedToo() {
        beeper(plays = false).unrecorded.play(2)
        assertEquals(listOf("unrecorded cue_failed beep count=2"), cues)
    }

    @Test
    fun theBeeperItselfStillReportsTheBareTags() {
        beeper(plays = true).playEach()
        assertEquals(listOf("beep count=3", "clear", "urgent", "radar_drop", "radar_reconnect"), cues)
    }

    @Test
    fun theRideTalliesNoUnrecordedCue() {
        val stats = RideStatsAccumulator()
        stats.markPublished()
        for (tag in listOf("unrecorded beep count=3", "unrecorded urgent")) stats.observeAlertCue(tag)
        assertFalse(stats.changedSinceLast())
        stats.observeAlertCue("urgent")
        assertTrue(stats.changedSinceLast())
    }

    @Test
    fun onlyTheRidesOwnFailedPlayIsACueFailure() {
        assertFalse(AlertBeeper.isCueFailure("unrecorded cue_failed beep count=2"))
        assertTrue(AlertBeeper.isCueFailure("cue_failed beep count=2"))
    }
}
