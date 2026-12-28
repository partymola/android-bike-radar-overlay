// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pins [lightsSubtitle] - the consolidated Settings home "Light auto-mode" row
 * subtitle that summarises both lights. The radar-only branches matter most:
 * a rider with no dashcam must NOT be told about a light they lack, and "off"
 * must not read as a light that is off.
 *
 * Runs under Robolectric so the externalised copy resolves from the real
 * string resources; the assertions pin the resolved words exactly, which
 * also locks the branch-to-copy mapping.
 */
@RunWith(RobolectricTestRunner::class)
class LightsSubtitleTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    private fun subtitle(rearAuto: Boolean, frontAuto: Boolean, ownership: DashcamOwnership) = lightsSubtitle(
        ctx,
        SnapshotFixtures.defaultPrefsSnapshot().copy(
            radarLightAutoModeEnabled = rearAuto,
            autoLightModeEnabled = frontAuto,
            dashcamOwnership = ownership,
        ),
    )

    private fun withoutDashcam() = listOf(
        subtitle(rearAuto = false, frontAuto = false, ownership = DashcamOwnership.NO),
        subtitle(rearAuto = true, frontAuto = false, ownership = DashcamOwnership.NO),
        // The dashcam light's flag left set by a rider who has not said they own one.
        subtitle(rearAuto = false, frontAuto = true, ownership = DashcamOwnership.UNANSWERED),
        subtitle(rearAuto = true, frontAuto = true, ownership = DashcamOwnership.UNANSWERED),
    )

    private fun withDashcam() = listOf(
        subtitle(rearAuto = false, frontAuto = false, ownership = DashcamOwnership.YES),
        subtitle(rearAuto = true, frontAuto = false, ownership = DashcamOwnership.YES),
        subtitle(rearAuto = false, frontAuto = true, ownership = DashcamOwnership.YES),
        subtitle(rearAuto = true, frontAuto = true, ownership = DashcamOwnership.YES),
    )

    @Test
    fun `without a dashcam the row says only on or off`() {
        assertEquals(listOf("Off", "On", "Off", "On"), withoutDashcam())
    }

    /** The reason stands only where the radar is all that keeps the tail light
     *  from being switched and no dashcam light is. */
    @Test
    fun `a distance-only radar is named as why no light is switched`() {
        fun distanceOnly(rearAuto: Boolean, frontAuto: Boolean, ownership: DashcamOwnership) = lightsSubtitle(
            ctx,
            SnapshotFixtures.defaultPrefsSnapshot().copy(
                radarLightAutoModeEnabled = rearAuto,
                autoLightModeEnabled = frontAuto,
                dashcamOwnership = ownership,
            ),
            distanceOnly = true,
        )
        val reason = "Not on this radar: it reports distance only"
        assertEquals(
            listOf(reason, reason, "Dashcam light only", "Off", "Off"),
            listOf(
                distanceOnly(rearAuto = true, frontAuto = false, ownership = DashcamOwnership.NO),
                distanceOnly(rearAuto = true, frontAuto = false, ownership = DashcamOwnership.YES),
                distanceOnly(rearAuto = true, frontAuto = true, ownership = DashcamOwnership.YES),
                distanceOnly(rearAuto = false, frontAuto = false, ownership = DashcamOwnership.NO),
                distanceOnly(rearAuto = false, frontAuto = false, ownership = DashcamOwnership.YES),
            ),
        )
    }

    @Test
    fun `a dashcam owner is told which lights are switched`() {
        assertEquals(
            listOf("Off", "Tail light only", "Dashcam light only", "Tail light and dashcam light"),
            withDashcam(),
        )
    }

    @Test
    @Config(qualifiers = "+es")
    fun `in Spanish the words are about the auto-mode, not a lit light`() {
        assertEquals(listOf("Desactivado", "Activado", "Desactivado", "Activado"), withoutDashcam())
        assertEquals(
            listOf("Desactivado", "Solo la luz trasera", "Solo la luz de la cámara", "Luz trasera y luz de la cámara"),
            withDashcam(),
        )
    }

    @Test
    @Config(qualifiers = "+pl")
    fun `in Polish the words are about the auto-mode, not a lit light`() {
        assertEquals(listOf("Wyłączony", "Włączony", "Wyłączony", "Włączony"), withoutDashcam())
        assertEquals(
            listOf("Wyłączony", "Tylko tylne światło", "Tylko światło kamery", "Tylne światło i światło kamery"),
            withDashcam(),
        )
    }
}
