// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Files that act on the camera: link to it, probe it, or publish it. */
    private val mustNotReadTheRawMac = listOf(
        "BikeRadarService.kt",
        "DeviceStarter.kt",
        "RideEndReporter.kt",
        "BatteryReader.kt",
        "OverlayPipeline.kt",
        "CameraLightLinkController.kt",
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

    @Test
    fun theFilesThatActOnTheCameraReadNothingElse() {
        // The allow-list above is a set of names, so a file moving into it is a
        // one-word edit. These three are the ones where that edit would cost
        // the rider something, so they are named on their own.
        mustNotReadTheRawMac.forEach { name ->
            val reads = rawReadsIn(RepoFiles.mainSource(name))
            assertEquals("$name acts on the camera and must read only activeDashcamMac", emptyList<String>(), reads)
        }
    }

    @Test
    fun theSweepReadsTheSourcesAndCanStillSeeARawRead() {
        // Anti-vacuity, and the counting half is the weak one: a count over the
        // ALLOW-LISTED files stays healthy under a predicate narrowed to a
        // spelling those files happen to use, which is why the literals below
        // carry the real weight.
        val kt = mainSources()
        assertTrue("the sweep must reach the main sources, found ${kt.size}", kt.size > 20)
        val seen = kt.filter { it.name in mayReadTheRawMac }.sumOf { rawReadsIn(it).size }
        // The floor is per allow-listed FILE rather than a total, so a
        // predicate that stops seeing one file's spelling drops below it. A
        // total floor is met by one file carrying them all.
        val filesSeen = kt.count { it.name in mayReadTheRawMac && rawReadsIn(it).isNotEmpty() }
        assertTrue("the sweep must still recognise a raw read, saw $seen", seen >= 3)
        assertEquals(
            "every file allowed to read the raw value must still be seen doing so",
            mayReadTheRawMac.size,
            filesSeen,
        )
    }

    @Test
    fun thePredicateStillMatchesEverySpellingAReaderUses() {
        // Each of these is a line shape this repo uses or has used. A predicate
        // narrowed to any one of them (`prefs\.dashcamMac`, say) stops seeing
        // the others, and the count above would not notice.
        listOf(
            "        val dashcamSlug = prefsSnap.dashcamMac?.let { mac ->",
            "        val savedMac = prefs.dashcamMac",
            "    val dashcamMac: String?,",
            "        dashcamMac = prefsSnap.dashcamMac,",
            "            if (prefs.dashcamMac.equals(mac, ignoreCase = true)) {",
        ).forEach {
            assertTrue("the predicate must still see a raw read written as: $it", rawRead.containsMatchIn(it))
        }
        listOf(
            "val mac = prefs.activeDashcamMac ?: return null",
            "        val dashcamSlug = prefsSnap.activeDashcamMac?.let { mac ->",
        ).forEach {
            assertTrue("and must not count the gated accessor as one: $it", !rawRead.containsMatchIn(it))
        }
    }

    @Test
    fun everyNamedFileIsInsideTheSweep() {
        // Narrowing the sweep to a subtree would pass the size check above while
        // silently dropping the files that matter. Every name both lists carry
        // has to be reachable from the walk itself.
        val swept = mainSources().map { it.name }.toSet()
        (mayReadTheRawMac + mustNotReadTheRawMac).forEach {
            assertTrue("$it must be inside the sweep, or the sweep has been narrowed", it in swept)
        }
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

    @Test
    fun theScenarioPlayerTouchesNothingWhenTheRiderHasAPick() {
        // One condition, and it reads the STORED pick. Deciding it on what a
        // reader can see instead lends the demo camera to a rider who switched
        // theirs off, the state onboarding's skip and the home prompt both
        // produce, and the demo then shows a camera their ride never would.
        // `DemoDashcamLendTest` drives the run; this pins the expression the
        // borrow is decided on and that exactly two blocks are guarded by it.
        // Comment lines are dropped: the prose here explains the gated
        // accessor and would otherwise satisfy a search for it.
        val src = RepoFiles.mainSource("SyntheticScenarioService.kt")
            .readLines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")
        assertTrue(
            "the borrow must be decided on the stored pick",
            Regex("""val borrowing = savedMac == null""").containsMatchIn(src),
        )
        assertEquals(
            "the lend and its end must both sit under that one guard",
            2,
            Regex("""if \(borrowing\) \{""").findAll(src).count(),
        )
        assertTrue(
            "and no code there may consult the gated accessor to decide it",
            "activeDashcamMac" !in src,
        )
    }

    /** A stored write to a dashcam setting, not a comparison. */
    private val dashcamWrite = Regex("""prefs\.dashcam\w+\s*=(?!=)""")

    @Test
    fun theScenarioPlayerStoresNoDashcamSetting() {
        // Its demo camera lives in memory, so a run the app dies in leaves the
        // rider's settings as they were (`DemoDashcamLendTest`). A stored write
        // here would outlive such a run. The scan sees property assignments
        // and the Prefs helpers that store or clear the rider's pick. Any other
        // write route, `clearOldDemoDashcam` included, is left to the behaviour
        // tests.
        val src = RepoFiles.mainSource("SyntheticScenarioService.kt").readText()
        assertEquals(
            "the scenario player must not store a dashcam setting",
            emptyList<String>(),
            dashcamWrite.findAll(src).map { it.value }.toList(),
        )
        assertFalse("nor clear the rider's pick", "clearDashcamPick" in src)
        assertFalse("nor store one", "setDashcamPick" in src)
        assertTrue("the run must lend the demo camera in memory", "Prefs.demoDashcamLent = true" in src)
        assertTrue("and end the lend", "Prefs.demoDashcamLent = false" in src)
    }

    @Test
    fun theWriteScanStillSeesAStoredWrite() {
        listOf(
            "            prefs.dashcamMac = mac",
            "                prefs.dashcamOwnership = choice",
        ).forEach { assertTrue("the scan must see a stored write written as: $it", dashcamWrite.containsMatchIn(it)) }
        assertTrue(
            "and must not count a comparison as one",
            !dashcamWrite.containsMatchIn("            if (prefs.dashcamMac == x)"),
        )
    }
}
