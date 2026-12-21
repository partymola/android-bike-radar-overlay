// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A crash report's messages can carry the rider's Home Assistant host, so the
 * public summary keeps only class names and code locations, each by shape.
 */
class CrashSummaryTest {

    private val report = listOf(
        "bike-radar crash report",
        "time_ms: 1766000000000",
        "version: 1.16.0 (116)",
        "build: app version=1.16.0 code=116 build=release",
        "thread: main",
        "exception: java.lang.IllegalStateException: could not reach my-home.example.net at 192.168.1.5",
        "\tat x(192.168.1.5)",
        "",
        "java.lang.IllegalStateException: could not reach my-home.example.net at 192.168.1.5",
        "\tat x(192.168.1.5)",
        "\tat es.jjrh.bikeradar.RadarLinkController.run(RadarLinkController.kt:1249)",
        "\tat http://my-home.example.net(Foo.kt:1)",
        "\tat java.lang.Thread.run(Thread.java:1012)",
        "Caused by: es.jjrh.bikeradar.HaFailureException: http://my-home.example.net:8123 serial XYZ#####",
        "\tat es.jjrh.bikeradar.HaClient.post(Unknown Source:4)",
        "\tat dalvik.system.VMStack.getThreadStackTrace(Native Method)",
        "\tat es.jjrh.bikeradar.HaClient.<init>(SourceFile)",
        "\t... 3 more",
        "\tSuppressed: java.io.IOException: closing 10.0.0.2",
        "\t\tat es.jjrh.bikeradar.Foo.close(Foo.kt:7)",
    ).joinToString("\n")

    @Test
    fun keepsTheClassChainAndCodeLocationsAndNothingElse() {
        assertEquals(
            listOf(
                "java.lang.IllegalStateException",
                "    at es.jjrh.bikeradar.RadarLinkController.run(RadarLinkController.kt:1249)",
                "    at java.lang.Thread.run(Thread.java:1012)",
                "Caused by: es.jjrh.bikeradar.HaFailureException",
                "    at es.jjrh.bikeradar.HaClient.post(Unknown Source:4)",
                "    at dalvik.system.VMStack.getThreadStackTrace(Native Method)",
                "    at es.jjrh.bikeradar.HaClient.<init>(SourceFile)",
                "Suppressed: java.io.IOException",
                "    at es.jjrh.bikeradar.Foo.close(Foo.kt:7)",
            ),
            CrashSummary.parse(report),
        )
    }

    @Test
    fun noHostAddressOrSerialFromAMessageSurvives() {
        val out = CrashSummary.parse(report).joinToString("\n")
        for (leak in listOf("my-home", "192.168", "10.0.0.2", "8123", "XYZ", "serial", "could not", "closing", "thread", "main")) {
            assertFalse("$leak reached the summary:\n$out", out.contains(leak))
        }
    }

    @Test
    fun aFakeFrameInAMessageIsDropped() {
        // A message can hold a newline, so its second line can look like a frame.
        val out = CrashSummary.parse("exception: a.B: first\n\tat x(192.168.1.5)\n\tat a.B.c(B.kt:3)")
        assertEquals(listOf("a.B", "    at a.B.c(B.kt:3)"), out)
    }

    @Test
    fun aMessageWhoseLinesLookLikeCausesPrintsNoneOfThem() {
        val message = "could not reach\nCaused by: homeassistant.local\nCaused by: myhome.duckdns.org"
        val out = CrashSummary.parse(
            "time_ms: 1766000000000\nexception: java.lang.IllegalStateException: $message\n\n" +
                "java.lang.IllegalStateException: $message\n\tat a.B.c(B.kt:3)",
        )
        assertEquals(listOf("java.lang.IllegalStateException", "    at a.B.c(B.kt:3)"), out)
    }

    @Test
    fun aCauseOrSuppressedHeaderCountsOnlyAfterAFrame() {
        // A message continues on the lines after its header, so a header there
        // is message text even when it is shaped like a class name.
        val out = CrashSummary.parse(
            "exception: a.B: x\nexception: Garage.Host\nCaused by: Garage.Host\n\tSuppressed: Garage.Host\n\tat a.B.c(B.kt:3)\n" +
                "Caused by: a.C\n\t... 2 more\n\tSuppressed: a.D",
        )
        assertEquals(listOf("a.B", "    at a.B.c(B.kt:3)", "Caused by: a.C", "Suppressed: a.D"), out)
    }

    @Test
    fun aClassNameEndsInACapitalisedSegment() {
        // A host name has the dotted shape of a class name, and ends lowercase.
        val out = CrashSummary.parse("exception: my.home.lan: x\n\tat a.B.c(B.kt:3)\nCaused by: nas.local: y\n\tat a.B.d(B.kt:4)\nCaused by: a.b.Bad\$Inner")
        assertEquals(listOf("    at a.B.c(B.kt:3)", "    at a.B.d(B.kt:4)", "Caused by: a.b.Bad\$Inner"), out)
    }

    @Test
    fun aClassNameThatIsNotOneIsDropped() {
        // A masked or forged class name fails the shape; nothing after it is read.
        val out = CrashSummary.parse("exception: a.B###: x\nCaused by: http://host.example: y\n\tat a.B.c(B.kt:3)")
        assertEquals(listOf("    at a.B.c(B.kt:3)"), out)
    }

    @Test
    fun aFourDigitLineNumberSurvives() {
        val out = CrashSummary.parse("exception: a.B: x\n\tat a.B.c(B.kt:12345)")
        assertEquals("    at a.B.c(B.kt:12345)", out.last())
    }

    @Test
    fun aReportCutMidLineDropsThePartialFrame() {
        val out = CrashSummary.parse("exception: a.B: x\n\tat a.B.c(B.kt:3)\n\tat a.B.d(B.k")
        assertEquals(listOf("a.B", "    at a.B.c(B.kt:3)"), out)
    }

    @Test
    fun atMost15Frames() {
        val frames = (1..20).joinToString("\n") { "\tat a.B.c$it(B.kt:$it)" }
        val out = CrashSummary.parse("exception: a.B: x\n$frames")
        assertEquals(16, out.size)
        assertEquals("    at a.B.c15(B.kt:15)", out.last())
    }

    @Test
    fun aCauseAfterMoreFramesThanAreKeptIsStillKept() {
        val frames = (1..20).joinToString("\n") { "\tat a.B.c$it(B.kt:$it)" }
        val out = CrashSummary.parse("exception: a.B: x\n$frames\nCaused by: a.C: y\n\tat a.C.d(C.kt:1)")
        assertEquals("Caused by: a.C", out.last())
    }

    @Test
    fun theTimeIsReadFromItsOwnLine() {
        assertEquals(1766000000000L, CrashSummary.timeMs(report))
        assertNull(CrashSummary.timeMs("exception: a.B: x\ntime_ms: soon"))
    }

    @Test
    fun aReportTheLoggerWritesIsSummarised() {
        val thrown = IllegalStateException("host my-home.example.net", java.io.IOException("10.0.0.2"))
        val text = CrashLogger.formatReport(1766000000000L, "main", thrown, "1.16.0", 116, "app version=1.16.0 code=116 build=release")
        val out = CrashSummary.parse(text)
        assertEquals("java.lang.IllegalStateException", out.first())
        assertEquals(1, out.count { it == "Caused by: java.io.IOException" })
        assertFalse(out.joinToString("\n").contains("my-home"))
        assertFalse(out.joinToString("\n").contains("10.0.0.2"))
    }
}
