// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAudioManager
import java.util.concurrent.Executor

/**
 * Pins the audio-focus and MODE_IN_CALL behaviour of [AlertBeeper].
 *
 * These tests pin the focus request shape, the back-to-back
 * extension, the in-call suppression (MODE_IN_CALL telephony and
 * MODE_IN_COMMUNICATION VoIP), and the release path.
 *
 * Uses a same-thread `Executor` so each `play*()` call runs inline.
 */
@RunWith(RobolectricTestRunner::class)
class AlertBeeperFocusTest {

    private lateinit var audioManager: AudioManager
    private lateinit var shadowAm: ShadowAudioManager

    @Before fun setup() {
        val ctx = RuntimeEnvironment.getApplication()
        audioManager = ctx.getSystemService(AudioManager::class.java)
        shadowAm = shadowOf(audioManager)
    }

    @After fun tearDown() {
        // Reset mode so cross-test bleed cannot fake a MODE_IN_CALL state.
        audioManager.setMode(AudioManager.MODE_NORMAL)
    }

    private val directExecutor: Executor = Executor { it.run() }

    // Robolectric cannot drive MODE_STATIC AudioTracks (no shadow
    // static-write), so plays are forced to report success: these tests pin
    // focus and suppression, not playback. The failure/rebuild orchestration
    // is pinned by AlertBeeperResilienceTest through the same seam.
    private fun newBeeper(): AlertBeeper = AlertBeeper(
        audioManager = audioManager,
        executor = directExecutor,
        playTrackOverride = { true },
    )

    private fun beeperRecordingCues(into: MutableList<String>): AlertBeeper = AlertBeeper(
        audioManager = audioManager,
        executor = directExecutor,
        onCue = { into.add(it) },
        playTrackOverride = { true },
    )

    private fun lastFocusRequest(): AudioFocusRequest? = shadowAm.lastAudioFocusRequest?.audioFocusRequest

    @Test
    fun play_requestsTransientMayDuckFocusWithAlarmUsage() {
        val beeper = newBeeper()
        beeper.play(2)

        val req = lastFocusRequest()
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, req?.focusGain)
        assertEquals(AudioAttributes.USAGE_ALARM, req?.audioAttributes?.usage)
        beeper.release()
    }

    @Test
    fun play_skipsAudioPathInCall() {
        audioManager.setMode(AudioManager.MODE_IN_CALL)
        val beeper = newBeeper()
        beeper.play(2)

        assertTrue(
            "no focus request expected while MODE_IN_CALL is active",
            shadowAm.lastAudioFocusRequest == null,
        )
        beeper.release()
    }

    /** Plays every cue in [mode], a call, over loud media and a quiet alarm:
     *  none is tried, reported or given focus, and the alarm is not lifted. */
    private fun assertEveryCueIsWithheldIn(mode: Int) {
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        audioManager.setMode(mode)
        val heard = mutableListOf<String>()
        val beeper = AlertBeeper(
            audioManager = audioManager,
            executor = directExecutor,
            onCue = { heard.add(it) },
            playTrackOverride = { heard.add("tried") },
        )
        val cues = mapOf(
            "beep" to { beeper.play(2) },
            "clear" to { beeper.playClear() },
            "urgent" to { beeper.playUrgent() },
            "radar dropped" to { beeper.playRadarDropped() },
            "radar reconnected" to { beeper.playRadarReconnected() },
        )
        for ((name, play) in cues) {
            play()
            assertEquals(name, emptyList<String>(), heard)
            assertNull(name, shadowAm.lastAudioFocusRequest)
            assertEquals(name, 1, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
        }
        beeper.release()
    }

    @Test
    fun everyCueIsWithheldInACall() = assertEveryCueIsWithheldIn(AudioManager.MODE_IN_CALL)

    @Test
    fun everyCueIsWithheldInAnInternetCall() = assertEveryCueIsWithheldIn(AudioManager.MODE_IN_COMMUNICATION)

    @Test
    fun aRingingPhoneStillHearsEveryCue() {
        // Ringing is not a call yet, and an unanswered ring must not silence
        // the beeper. This pins suppressForCall itself, beside the table test
        // on the definition it reads.
        audioManager.setMode(AudioManager.MODE_RINGTONE)
        val cues = mutableListOf<String>()
        val beeper = beeperRecordingCues(cues)
        beeper.play(2)
        beeper.playUrgent()
        assertEquals(listOf("beep count=2", "urgent"), cues)
        beeper.release()
    }

    @Test
    fun aCueReadsSoundingUntilItsBurstEnds() {
        val beeper = newBeeper()
        val main = shadowOf(android.os.Looper.getMainLooper())
        assertFalse(beeper.cueSounding.value)
        beeper.play(1)
        assertTrue(beeper.cueSounding.value)
        // One 80 ms beep, then the 50 ms tail before the abandon timer.
        main.idleFor(java.time.Duration.ofMillis(129))
        assertTrue(beeper.cueSounding.value)
        main.idleFor(java.time.Duration.ofMillis(1))
        assertFalse(beeper.cueSounding.value)
        beeper.play(3)
        assertTrue(beeper.cueSounding.value)
        beeper.release()
    }

    @Test
    fun aReleasedBeeperNeverReadsQuiet() {
        // Something waiting for quiet must not take the service stopping for it.
        val main = shadowOf(android.os.Looper.getMainLooper())
        val idle = newBeeper()
        idle.release()
        assertTrue("released with no cue", idle.cueSounding.value)
        val mid = newBeeper()
        mid.play(1)
        mid.release()
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue("released mid-cue, past the cue's end", mid.cueSounding.value)
    }

    @Test
    fun aCueQueuedAheadOfTheReleaseLeavesItReadingSounding() {
        // The queued cue runs after release() returns and before its teardown,
        // with loud media and a quiet alarm level, so it lifts the floor.
        val main = shadowOf(android.os.Looper.getMainLooper())
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, 1, 0)
        val held = ArrayDeque<Runnable>()
        val cues = mutableListOf<String>()
        val beeper = AlertBeeper(
            audioManager = audioManager,
            executor = { held.addLast(it) },
            onCue = { cues.add(it) },
            playTrackOverride = { true },
        )
        beeper.play(1)
        beeper.release()
        while (held.isNotEmpty()) held.removeFirst().run()
        assertEquals("the queued cue plays", listOf("beep count=1"), cues)
        assertTrue("its burst lifts the alarm stream", audioManager.getStreamVolume(AudioManager.STREAM_ALARM) > 1)
        main.idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(beeper.cueSounding.value)
        // Its timer still gives the focus back and restores the rider's level.
        assertTrue(shadowAm.lastAbandonedAudioFocusRequest != null)
        assertEquals(1, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
    }

    @Test
    fun aCueSkippedForACallNeverReadsSounding() {
        audioManager.setMode(AudioManager.MODE_IN_CALL)
        val beeper = newBeeper()
        beeper.play(2)
        assertFalse(beeper.cueSounding.value)
        beeper.release()
    }

    @Test
    fun aReleaseMidCueGivesTheFocusBack() {
        val beeper = newBeeper()
        beeper.play(2)
        assertNull(shadowAm.lastAbandonedAudioFocusRequest)
        beeper.release()
        assertNotNull(shadowAm.lastAbandonedAudioFocusRequest)
    }

    @Test
    fun release_isIdempotent() {
        // Two release() calls in a row must not throw. The implementation
        // relies on AudioTrack.release() being a no-op after the first
        // release, ExecutorService.shutdown() being a no-op after shutdown,
        // and the focus-abandoned path being guarded by hasFocus.
        val beeper = newBeeper()
        beeper.play(2)
        beeper.release()
        beeper.release() // must not throw
    }

    @Test
    fun aCueStillSoundsWhenAnotherAppKeepsTheFocus() {
        shadowAm.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val cues = mutableListOf<String>()
        val beeper = beeperRecordingCues(cues)
        beeper.play(2)
        beeper.playUrgent()
        assertEquals(listOf("beep count=2", "urgent"), cues)
        beeper.release()
    }
}
