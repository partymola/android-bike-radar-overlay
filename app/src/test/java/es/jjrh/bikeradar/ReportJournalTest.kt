// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/**
 * The public report's connection log is default-deny on line shape: a line
 * prints only if it matches a template the writers use, with every device name
 * slot shown as a role. That the templates are exactly the written lines is
 * pinned in `JournalScopeIsDisclosedTest`.
 */
class ReportJournalTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun reshape(vararg lines: String, known: List<String> = emptyList(), zone: TimeZone = utc) = ReportJournal.reshape(lines.toList(), zone, known)

    @Test
    fun eachNameSlotPrintsItsRole() {
        val out = reshape(
            "1999-12-20 10:00:00 radar link start My Radar 4",
            "1999-12-20 10:00:01 radar re-paired (broadcast) Sam's tail light",
            "1999-12-20 10:00:02 camera link start Front Cam",
            "1999-12-20 10:00:03 device paired; treated as a sighting Tail Unit 8",
            "1999-12-20 10:00:04 scan wake ignored: app not running, service start refused (Tail Unit 8)",
        )
        assertEquals(
            listOf(
                "-4s radar link start [radar]",
                "-3s radar re-paired (broadcast) [radar]",
                "-2s camera link start [camera]",
                "-1s device paired; treated as a sighting [device]",
                "0s scan wake ignored: app not running, service start refused ([device])",
            ),
            out.lines,
        )
        assertEquals(0, out.leftOut)
    }

    @Test
    fun aNullNamePrintsItsRoleToo() {
        assertEquals(listOf("0s radar link start [radar]"), reshape("1999-12-20 10:00:00 radar link start null").lines)
    }

    @Test
    fun aLineInAnUnknownShapePrintsOnlyAsACount() {
        val out = reshape(
            "1999-12-20 10:00:00 radar link start MyRadar",
            "1999-12-20 10:00:01 radar connected to MyRadar at last",
            "1999-12-20 10:00:02 MyRadar",
        )
        assertEquals(listOf("0s radar link start [radar]"), out.lines)
        assertEquals(2, out.leftOut)
        assertFalse(out.lines.joinToString().contains("MyRadar"))
    }

    @Test
    fun aNameInASlotForAnotherValuePrintsOnlyAsACount() {
        // An older version's line in a current shape, with a name where this
        // version writes a token or a number.
        val out = reshape(
            "1999-12-20 10:00:00 radar handshake aborted at My Radar (quick reconnect)",
            "1999-12-20 10:00:01 radar conn state status=Garage newState=2",
            "1999-12-20 10:00:02 radar V2 stream ended with unknown header bits Garage",
        )
        assertEquals(emptyList<String>(), out.lines)
        assertEquals(3, out.leftOut)
    }

    @Test
    fun aDateOrAnEpochInAHolePrintsOnlyAsACount() {
        // The journal's masking keeps a date, a key=value number and a number
        // of ms whole, so a time can reach a hole in a current shape.
        val out = reshape(
            "1999-12-20 10:00:00 radar conn state status=1797500000000 newState=2",
            "1999-12-20 10:00:01 radar reconnect in 1797500000ms (post-ABORT)",
            "1999-12-20 10:00:02 radar handshake aborted at 1999-12-20 (quick reconnect)",
            "1999-12-20 10:00:03 radar handshake aborted at pre-1999-12-20 (quick reconnect)",
            "1999-12-20 10:00:04 radar reconnect in 179750000ms (post-ABORT)",
        )
        assertEquals(listOf("0s radar reconnect in 179750000ms (post-ABORT)"), out.lines)
        assertEquals(4, out.leftOut)
    }

    @Test
    fun aPermissionSlotHoldingAnythingButThePermissionsTitlePrintsOnlyAsACount() {
        val out = reshape(
            "1999-12-20 10:00:00 scan wake ignored: Bluetooth permission revoked since the scan started - re-grant Garage Radar to restore the radar link",
            "1999-12-20 10:00:01 scan wake ignored: Bluetooth permission revoked since the scan started - re-grant Dispositivos cercanos to restore the radar link",
        )
        assertEquals(
            listOf("0s scan wake ignored: Bluetooth permission revoked since the scan started - re-grant Dispositivos cercanos to restore the radar link"),
            out.lines,
        )
        assertEquals(1, out.leftOut)
    }

    @Test
    fun theHoleTypesAreTheOnesListedHere() {
        val number = "-?[0-9#]+"
        val word = "[A-Za-z0-9_$.#-]+"
        assertEquals(
            mapOf(
                "\${decision.cueCount}" to number,
                "\$cue" to number,
                "\$rideSec" to number,
                "\$appliedGraceSec" to number,
                "\$counted" to number,
                "\${RadarLeftOnDecider.CALIBRATION_SWITCH_OFFS}" to number,
                "\${delayMs}" to number,
                "\$status" to number,
                "\$newState" to number,
                "\${SERVICES_DISCOVERY_BOUND_MS}" to number,
                "\${DISCONNECT_ANSWER_MS}" to number,
                "\${ageMs}" to number,
                "\${gapMs}" to number,
                "\$dropped" to number,
                "\${prefs.dirtyRestartCount}" to number,
                "\$diedSecs" to number,
                "\$gen" to number,
                "\$lateSec" to number,
                "\$offSec" to number,
                "\$tookSec" to number,
                "\$waitedSec" to number,
                "\$lost" to number,
                "\$why" to word,
                "\${ride.refusal}" to word,
                "\${t.className()}" to word,
                "\$exact" to word,
                "\$phase" to word,
                "\$mode" to word,
                "\$ok" to word,
                "\$via" to word,
                "\$handshakeAbort" to word,
                "\${step.word}" to word,
                "\$threw" to word,
                "\${e.className()}" to word,
                "\${it.className()}" to word,
                "\${error.className()}" to word,
                "\${hexByte(unseenBitsJournalled)}" to "0x[0-9A-Fa-f]{1,2}",
                "\${hexByte(dec.unseenHeaderBits)}" to "0x[0-9A-Fa-f]{1,2}",
                "\$subscribed" to word,
                "\${leftover.partial}" to word,
                "\$notificationState" to word,
                "\$reasonText" to word,
                "\$namedText" to word,
                "\$carried" to word,
                "\$from" to word,
                "\$startStage" to word,
                "\$tag" to """ \(post-ABORT\)| \(backoff=[0-9#]+ms\)""",
                "\$received" to "never|-?[0-9#]+ms ago",
                "\$tally" to "[a-z]+=-?[0-9#]+(?: [a-z]+=-?[0-9#]+)*",
                "\$kind" to "notify enable|descriptor write|read|write|MTU",
                "\$permission" to """\QNearby devices\E|\QDispositivos cercanos\E|\QUrządzenia w pobliżu\E""",
            ),
            ReportJournal.HOLE_TYPES,
        )
    }

    @Test
    fun aLineWhoseStampDoesNotParseIsCountedAndTheNewestShownLineIsTheAnchor() {
        val out = reshape(
            "1999-12-20 10:00:00 radar handshake complete",
            "1999-12-20 10:00:30 radar V2 stream live",
            "1999-13-45 99:00:00 radar V2 stream live",
            "radar V2 stream live",
        )
        assertEquals(listOf("-30s radar handshake complete", "0s radar V2 stream live"), out.lines)
        assertEquals(2, out.leftOut)
    }

    @Test
    fun theMostSpecificTemplateWins() {
        // Also a "radar link start $name" line with "refused: bond lost" as the
        // name; the fixed line is the one that tells a maintainer something.
        assertEquals(
            listOf("0s radar link start refused: bond lost"),
            reshape("1999-12-20 10:00:00 radar link start refused: bond lost").lines,
        )
    }

    @Test
    fun holesKeepWhatTheWritersPutInThem() {
        val lines = listOf(
            "radar reconnect in 30000ms (backoff=30000ms)",
            "radar reconnect in 1500ms (post-ABORT)",
            "radar V2 stream silent 12000ms, last received never, loop=waiting; tearing down",
            "radar legacy stream silent 8000ms, last received 7999ms ago, loop=battery; tearing down",
            "radar legacy stream ended frames=12 hb=3 threat=0 rec=1 split=0 unparsed=2",
            "radar GATT descriptor write threw DeadObjectException; op failed",
            "camera GATT notify enable threw SecurityException; op failed",
            "eBike status: GATT MTU threw a.b.C\$1; op failed",
            "radar handshake aborted at submode-2 (quick reconnect)",
            "radar V2 stream ended with unknown header bits 0x0c",
            "scan wake ignored: Bluetooth permission revoked since the scan started - re-grant Urządzenia w pobliżu to restore the radar link",
            "service start owes a mid-ride restart (carried=true, died -3 s before the start, from checkpoint)",
            "service started (unclean restarts=2 notifications=on)",
            "service restart cause: reason=10 named=none",
            "ebike reader not started: NO_BONDED_BIKE",
            "radar light NIGHT mode=DAY_FLASH applied=true",
            "radar light HELD mode=PELOTON applied=true",
            "camera light DAY mode=NIGHT_FLASH applied=false",
            "camera light NIGHT mode=LOW ended with the link",
            "pause ended 28800 s late (exact alarms allowed=true)",
            "ride saved 28800 s after the radar went off",
            "ride not saved yet: the history did not take it (no-storage)",
            "ride not saved yet: the history did not take it (FileNotFoundException)",
            "ride waited to be saved: the history had not taken it (no-storage)",
            "ride end held up: a pass asked for 28800 s ago has not finished",
            "radar capture log took 28800 s to close",
            "log lines lost while the file could not be written (lost=1200)",
            "no-radar alert sounded (cue 2, 95 s into the ride, grace 120 s)",
        )
        val out = reshape(*lines.map { "1999-12-20 10:00:00 $it" }.toTypedArray())
        assertEquals(lines.map { "0s $it" }, out.lines)
        assertEquals(0, out.leftOut)
    }

    @Test
    fun aKnownNameInAnotherHoleIsReplaced() {
        // An older version's line can carry a name in a slot this version
        // fills with a token. The sweep matches the masked form the line holds.
        val out = reshape(
            "1999-12-20 10:00:00 radar handshake aborted at XYZ##### (quick reconnect)",
            known = listOf("XYZ12345"),
        )
        assertEquals(listOf("0s radar handshake aborted at [device] (quick reconnect)"), out.lines)
    }

    @Test
    fun theSweepLeavesTheTemplatesOwnWordsAndShortNamesAlone() {
        // A radar the rider named "handshake" must not blank the line's own
        // words, and a two-letter name would hit half the tokens there are.
        val out = reshape(
            "1999-12-20 10:00:00 radar handshake aborted at amv-open (quick reconnect)",
            known = listOf("handshake", "mv"),
        )
        assertEquals(listOf("0s radar handshake aborted at amv-open (quick reconnect)"), out.lines)
    }

    @Test
    fun anAddressOrSerialInAHoleIsMasked() {
        val out = reshape("1999-12-20 10:00:00 radar handshake aborted at AA:BB:CC:DD:EE:FF (quick reconnect)")
        assertFalse(out.lines.joinToString().contains("AA:BB"))
        val serial = reshape("1999-12-20 10:00:00 radar handshake aborted at XYZ12345 (quick reconnect)")
        assertEquals(listOf("0s radar handshake aborted at XYZ##### (quick reconnect)"), serial.lines)
    }

    @Test
    fun offsetsAreToTheSecondBeforeTheNewestLine() {
        val out = reshape(
            "1999-12-17 08:59:58 radar handshake complete",
            "1999-12-20 09:45:29 radar handshake complete",
            "1999-12-20 09:59:59 radar handshake complete",
            "1999-12-20 10:00:00 radar handshake complete",
        )
        assertEquals(
            listOf("-3d01h00m02s", "-14m31s", "-1s", "0s"),
            out.lines.map { it.substringBefore(' ') },
        )
    }

    @Test
    fun fileOrderIsKeptAcrossTheAutumnClockChange() {
        // London repeats an hour on the last Sunday of October. The first
        // line was written first, so it stays first, and reads as after the newest.
        val london = TimeZone.getTimeZone("Europe/London")
        val out = reshape(
            "1999-10-31 01:50:00 radar handshake complete",
            "1999-10-31 01:05:00 radar V2 stream live",
            "1999-10-31 01:06:00 service stopping",
            zone = london,
        )
        assertEquals(
            listOf("+44m00s radar handshake complete", "-1m00s radar V2 stream live", "0s service stopping"),
            out.lines,
        )
    }

    @Test
    fun theZoneIsAParameter() {
        // London skips an hour on the last Sunday of March; UTC does not.
        val lines = arrayOf("1999-03-28 00:59:00 radar handshake complete", "1999-03-28 02:00:00 service stopping")
        assertEquals("-1m00s", reshape(*lines, zone = TimeZone.getTimeZone("Europe/London")).lines.first().substringBefore(' '))
        assertEquals("-1h01m00s", reshape(*lines, zone = utc).lines.first().substringBefore(' '))
    }

    @Test
    fun everyTemplateHasItsRoleExactlyWhenItHasANameSlot() {
        val named = ReportJournal.TEMPLATES.filter { it.role != null }.map { it.literal to it.role }.toSet()
        assertEquals(
            setOf(
                "radar link start \$name" to ReportJournal.Role.RADAR,
                "radar re-paired (\$via) \$name" to ReportJournal.Role.RADAR,
                "camera link start \$name" to ReportJournal.Role.CAMERA,
                "device paired; treated as a sighting \$shownName" to ReportJournal.Role.DEVICE,
                "scan wake ignored: app not running, service start refused (\$name)" to ReportJournal.Role.DEVICE,
            ),
            named,
        )
    }

    @Test
    fun everyTemplateMatchesItsOwnLiteralWithItsHolesFilled() {
        // Each template compiles and accepts a line of its own shape: a hole
        // left without a type fails at load, before this runs.
        assertTrue(ReportJournal.TEMPLATES.size > 90)
        for (t in ReportJournal.TEMPLATES) {
            val line = "1999-12-20 10:00:00 " + t.literal.replace(Regex("""\$\{[^}]*\}|\$[A-Za-z_][A-Za-z0-9_]*""")) { sampleFor(it.value) }
            val out = reshape(line)
            assertEquals("${t.literal} did not match a line of its own shape", 0, out.leftOut)
        }
    }

    private fun sampleFor(hole: String): String = when (hole) {
        "\$tag" -> " (post-ABORT)"
        "\$received" -> "never"
        "\$tally" -> "frames=1 hb=0"
        "\$kind" -> "read"
        "\$permission" -> "Nearby devices"
        "\$name", "\$shownName" -> "Some Name"
        "\${hexByte(unseenBitsJournalled)}", "\${hexByte(dec.unseenHeaderBits)}" -> "0x0c"
        else -> "7"
    }
}
