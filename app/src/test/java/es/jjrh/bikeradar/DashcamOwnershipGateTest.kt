// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The rider's dashcam ownership switch turning off keeps their picked device,
 * so the pick is no longer what stops the app using it - `activeDashcamMac` is.
 * Anything that LINKS to the camera or READS it must go through that accessor,
 * and nothing else re-derives the rule.
 */
@RunWith(RobolectricTestRunner::class)
class DashcamOwnershipGateTest {

    /**
     * Files allowed to read the raw `dashcamMac`, each with the reason.
     *
     * The first three hold it: `Prefs` defines both the raw value and the gate,
     * the picker writes it, and the dashcam settings screen shows the rider
     * which device is remembered - which is the whole point of keeping it.
     *
     * The next three RENDER and never act, and each already resolves its
     * rider-facing state through the ownership value at the point of use
     * (`deviceLinkState` answers NOT_PAIRED whenever `linked` is false, the
     * battery chip is gated on that answer, and the onboarding step shows the
     * pick inside a `when (dashcamOwnership)` arm). The onboarding step and the
     * radar screen also read it to keep the remembered camera out of the radar
     * pick, which acts on nothing. They are here deliberately rather than
     * migrated, because the gating they do is a fact about those expressions;
     * a new FILE reading the raw value is what this test is for.
     */
    private val mayReadTheRawMac = setOf(
        "Prefs.kt",
        "DashcamPickerSheet.kt",
        "SettingsDashcam.kt",
        "MainScreen.kt",
        "SettingsScreen.kt",
        "OnboardingPairingStep.kt",
        "SettingsRadarDevice.kt",
        // The Debug scenario player lends itself a demo camera only when the
        // rider has none stored, so it reads the raw value to decide. Every
        // reader then reaches the demo camera through the gate.
        "SyntheticScenarioService.kt",
    )

    private fun mainSourceDir(): File {
        val anchor = RepoFiles.mainSource("EnablingSequence.kt")
        return requireNotNull(anchor.parentFile) { "EnablingSequence.kt must sit in a directory" }
    }

    private fun mainSources(): List<File> = mainSourceDir().walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .toList()

    /** A read of the raw property, not of `activeDashcamMac`. The single
     *  lookbehind is what excludes the accessor: the character before its `D`
     *  is a word character, so no second `(?<!active)` is needed and one that
     *  looked load-bearing would be dead. */
    private val rawRead = Regex("""(?<!\w)[Dd]ashcamMac\b""")

    // No line-level "contains activeDashcamMac" exemption: the regex already
    // rejects that spelling, and a line-level one would silently excuse a line
    // carrying both, which is exactly how a raw read would come back.
    private fun rawReadsIn(file: File): List<String> = file.readLines()
        .filter { rawRead.containsMatchIn(it) }
        .map { it.trim() }

    @Test
    fun theDashcamIsOnlyReachedThroughTheOwnershipGate() {
        val offenders = mainSources()
            .filter { it.name !in mayReadTheRawMac }
            .flatMap { f -> rawReadsIn(f).map { "${f.name}: $it" } }
        assertEquals(
            "a camera the rider switched off must not be linked, probed or published. " +
                "Read Prefs.activeDashcamMac, or add the file to mayReadTheRawMac with its reason. Found: $offenders",
            emptyList<String>(),
            offenders,
        )
    }

    /** So the sweep above can fail: the allowed files are its known raw reads,
     *  in more than one directory and spelled in more than one way. */
    @Test
    fun theSweepStillSeesEveryAllowedFilesRawRead() {
        val seen = mainSources().filter { rawReadsIn(it).isNotEmpty() }.map { it.name }.toSet()
        assertEquals(mayReadTheRawMac, seen)
        // These link to the camera, read it, publish it or sound its alarm, so
        // they are never allowed, whatever reason the list gives.
        val actOnTheCamera = setOf(
            "BikeRadarService.kt",
            "DeviceStarter.kt",
            "RideEndReporter.kt",
            "BatteryReader.kt",
            "OverlayPipeline.kt",
            "CameraLightLinkController.kt",
            "DashcamProbe.kt",
            "RadarLinkCoordinator.kt",
        )
        assertEquals("a name no file has", emptySet<String>(), actOnTheCamera - mainSources().map { it.name }.toSet())
        assertEquals(emptySet<String>(), mayReadTheRawMac intersect actOnTheCamera)
    }

    @Test
    fun theGateHidesAPickTheRiderSwitchedOffAndGivesItBack() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.dashcamMac = "11:22:33:44:55:66"
        prefs.dashcamOwnership = DashcamOwnership.YES
        assertEquals("11:22:33:44:55:66", prefs.activeDashcamMac)

        prefs.dashcamOwnership = DashcamOwnership.NO
        assertNull("a camera the rider switched off must not be reachable", prefs.activeDashcamMac)
        assertEquals("but the pick survives, so turning it back on is an undo", "11:22:33:44:55:66", prefs.dashcamMac)

        prefs.dashcamOwnership = DashcamOwnership.YES
        assertEquals("11:22:33:44:55:66", prefs.activeDashcamMac)
    }

    @Test
    fun anUnansweredOwnershipQuestionReachesNoCamera() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.dashcamMac = "11:22:33:44:55:66"
        prefs.dashcamOwnership = DashcamOwnership.UNANSWERED
        assertNull("only an explicit yes reaches the camera", prefs.activeDashcamMac)
    }

    @Test
    fun theSnapshotAnswersTheGateTheSameWayThePrefsDo() {
        // The dashcam settings screen reads the SNAPSHOT's accessor, not the
        // Prefs one, and every other test here asserts the Prefs one. Both
        // delegate to the same private rule, so what this pins is the
        // delegation: point the snapshot at the raw mac and the screen resolves
        // a battery slug for a camera the rider switched off, suite still green.
        val prefs = Prefs(ApplicationProvider.getApplicationContext())
        prefs.dashcamMac = "11:22:33:44:55:66"
        prefs.dashcamOwnership = DashcamOwnership.YES
        assertEquals("11:22:33:44:55:66", prefs.snapshot().activeDashcamMac)

        prefs.dashcamOwnership = DashcamOwnership.NO
        assertNull("the snapshot must hide it too", prefs.snapshot().activeDashcamMac)
        assertEquals("while still carrying the raw pick", "11:22:33:44:55:66", prefs.snapshot().dashcamMac)
    }

    @Test
    fun noNameIsBothOfferedAsTheCameraAndReadAsARadar() {
        // The battery read treats a radar's name as permission to connect, and
        // the rider's switch governs only what they picked as the camera. So no
        // name should pass both. That holds because both sites ask the same
        // predicate, which no behaviour test can see: narrow the
        // picker's exclusion alone and a radar becomes pickable, stays readable
        // once switched off, and every other test still passes.
        val picker = RepoFiles.mainSource("ui/DashcamPickerSheet.kt").readText()
        assertTrue(
            "the picker must keep out exactly what the battery read calls a radar",
            "if (DeviceNameMatcher.isUnambiguousRadar(name)) return@mapNotNull null" in picker,
        )
        val mayRead = RepoFiles.mainSource("BatteryReader.kt").readText()
            .substringAfter("private fun mayRead(")
            .substringBefore("@SuppressLint")
        assertEquals(
            "and the battery read must use that predicate and no other name test",
            listOf("isUnambiguousRadar"),
            Regex("""DeviceNameMatcher\.(\w+)""").findAll(mayRead).map { it.groupValues[1] }.toList(),
        )
    }
}
