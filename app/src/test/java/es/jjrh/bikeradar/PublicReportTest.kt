// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import es.jjrh.bikeradar.ui.reportSections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.TimeZone

/**
 * The report a rider pastes into a public issue. Every held-back item is
 * seeded into a fixture and looked for in the output; every kept field is
 * asserted as the text it prints.
 */
class PublicReportTest {

    private val now = 1_797_760_800_000L
    private val day = 86_400_000L
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private val crash = listOf(
        "bike-radar crash report",
        "time_ms: ${now - 2 * day - 3_600_000L}",
        "version: 1.16.0 (116)",
        "build: app version=1.16.0 code=116 build=release",
        "thread: main",
        "exception: java.lang.IllegalStateException: my-home.example.net",
        "",
        "java.lang.IllegalStateException: my-home.example.net",
        "\tat es.jjrh.bikeradar.RadarLinkController.run(RadarLinkController.kt:1249)",
    ).joinToString("\n")

    private val full = PublicReport.Input(
        buildStamp = "# app version=1.16.0 code=116 build=release",
        androidRelease = "16",
        sdkInt = 36,
        phoneMaker = "Google",
        phoneModel = "Pixel 9",
        setupComplete = true,
        alertsOn = true,
        paused = false,
        nearbyDevicesGranted = true,
        notificationsShown = true,
        walkAwayNotificationShown = true,
        overlayGranted = true,
        locationGranted = false,
        exactAlarmsAllowed = null,
        radarPinned = false,
        rangeOnlyStream = false,
        radarFirmware = "4.20",
        radarProbe = "since=${now - 3 * day - 5 * 3_600_000L} svc=1800[2a00,2a01] 3200[3203,3204] out=handshake-ok",
        cameraProbe = null,
        legacyTally = null,
        cameraSetUp = true,
        cameraPaired = true,
        lightAutoSwitch = false,
        eBikeDataOn = false,
        eBikeStage = EBikeStage.NOT_STARTED,
        alertVolume = 50,
        alertDistanceM = 20,
        rideEndAfterMin = 3,
        urgentHold = false,
        lookahead = false,
        reduceBurnIn = false,
        dropAlertWithoutSpeed = false,
        haSetUp = true,
        haOutcomes = mapOf(HaFamily.BATTERY to null, HaFamily.CLOSE_PASS to HaFailure.AUTH),
        storageAvailable = true,
        captureLogCount = 3,
        crashReportCount = 1,
        uncleanRestarts = 2,
        journalLines = listOf(
            "1999-12-20 09:45:29 service started (unclean restarts=2 notifications=on)",
            "1999-12-20 09:45:31 radar link start Tail Unit 8",
            "1999-12-20 10:00:00 radar conn state status=0 newState=2",
        ),
        newestCrash = crash,
        knownDeviceNames = emptyList(),
    )

    private val none = full.copy(
        setupComplete = false,
        alertsOn = false,
        paused = true,
        nearbyDevicesGranted = false,
        notificationsShown = false,
        walkAwayNotificationShown = false,
        overlayGranted = false,
        radarFirmware = null,
        radarProbe = null,
        cameraSetUp = false,
        haSetUp = false,
        haOutcomes = emptyMap(),
        captureLogCount = 0,
        crashReportCount = 0,
        uncleanRestarts = 0,
        journalLines = emptyList(),
        newestCrash = null,
    )

    private fun build(input: PublicReport.Input = full) = PublicReport.build(input, now, utc)

    private fun line(out: String, prefix: String) = out.lines().single { it.startsWith(prefix) }

    @Test
    fun theWholeReportForAFixture() {
        assertEquals(
            """
            Bike Radar problem report
            app version=1.16.0 code=116 build=release
            Android 16 (SDK 36), Google Pixel 9
            Setup done: yes. Alerts: on, not paused
            Permissions: nearby devices yes, notifications yes, walk-away alarm notification yes, overlay yes, location no
            Radar chosen in Settings: no. Stream: full or none yet. Firmware: 4.20
            Last radar connection: svc=1800[2a00,2a01] 3200[3203,3204] out=handshake-ok (first seen 3 d before this report)
            Last camera connection: none
            Last range-only stream: none
            Front camera: set up, paired yes, light auto-switch off. eBike data: off
            Alert volume 50, alert distance 20 m, ride ends after 3 min
            Experimental: urgent hold off, lookahead off, reduce burn-in off, drop alert without speed off
            Home Assistant: set up
              battery: ok
              ride_edge: no result recorded
              ride_summary: no result recorded
              close_pass: FAILED (AUTH)
              ebike_lock: no result recorded
              ebike_battery: no result recorded
              ride_final: no result recorded
            Capture logs on phone: 3. Crash reports on phone: 1. Unclean restarts: 2

            --- Connection log (newest 3, times before the newest line) ---
            -14m31s service started (unclean restarts=2 notifications=on)
            -14m29s radar link start [radar]
            0s radar conn state status=0 newState=2

            --- Newest crash (2 d before this report) ---
            java.lang.IllegalStateException
                at es.jjrh.bikeradar.RadarLinkController.run(RadarLinkController.kt:1249)
            """.trimIndent(),
            build(),
        )
    }

    @Test
    fun theReportForARiderWithNothingSetUp() {
        assertEquals(
            """
            Bike Radar problem report
            app version=1.16.0 code=116 build=release
            Android 16 (SDK 36), Google Pixel 9
            Setup done: no. Alerts: off, paused
            Permissions: nearby devices no, notifications no, walk-away alarm notification no, overlay no, location no
            Radar chosen in Settings: no. Stream: full or none yet. Firmware: none yet
            Last radar connection: none
            Last camera connection: none
            Last range-only stream: none
            Front camera: not set up. eBike data: off
            Alert volume 50, alert distance 20 m, ride ends after 3 min
            Experimental: urgent hold off, lookahead off, reduce burn-in off, drop alert without speed off
            Home Assistant: not set up
            Capture logs on phone: 0. Crash reports on phone: 0. Unclean restarts: 0

            --- Connection log ---
            (no connection events found)

            --- Newest crash ---
            (none)
            """.trimIndent(),
            build(none),
        )
    }

    @Test
    fun theScreensSectionsPutBackTogetherAreTheWholeReport() {
        for (report in listOf(build(), build(none))) {
            val rejoined = reportSections(report).joinToString("\n\n") { (heading, body) -> if (body == null) heading else "$heading\n$body" }
            assertEquals(report, rejoined)
        }
    }

    @Test
    fun everyOtherSettingPrintsItsOtherValue() {
        val out = build(
            full.copy(
                radarPinned = true,
                rangeOnlyStream = true,
                cameraPaired = false,
                lightAutoSwitch = true,
                eBikeDataOn = true,
                eBikeStage = EBikeStage.NO_BONDED_BIKE,
                locationGranted = true,
                alertVolume = 75,
                alertDistanceM = 35,
                rideEndAfterMin = 12,
                legacyTally = "frames=120 hb=40 threat=3 rec=2 split=0 unparsed=1",
                cameraProbe = "since=${now + day} svc=none out=no-gatt",
            ),
        )
        assertEquals("Radar chosen in Settings: yes. Stream: range-only. Firmware: 4.20", line(out, "Radar chosen"))
        assertEquals("Front camera: set up, paired no, light auto-switch on. eBike data: on, no paired eBike", line(out, "Front camera"))
        assertEquals(
            "Permissions: nearby devices yes, notifications yes, walk-away alarm notification yes, overlay yes, location yes",
            line(out, "Permissions"),
        )
        assertEquals("Alert volume 75, alert distance 35 m, ride ends after 12 min", line(out, "Alert volume"))
        assertEquals("Last range-only stream: frames=120 hb=40 threat=3 rec=2 split=0 unparsed=1", line(out, "Last range-only"))
        // A phone clock set back makes the age negative; it reads as today.
        assertEquals("Last camera connection: svc=none out=no-gatt (first seen 0 d before this report)", line(out, "Last camera"))
    }

    @Test
    fun eachExperimentPrintsItsOwnValue() {
        fun printed(input: PublicReport.Input) = line(build(input), "Experimental")
        assertEquals("Experimental: urgent hold on, lookahead off, reduce burn-in off, drop alert without speed off", printed(full.copy(urgentHold = true)))
        assertEquals("Experimental: urgent hold off, lookahead on, reduce burn-in off, drop alert without speed off", printed(full.copy(lookahead = true)))
        assertEquals("Experimental: urgent hold off, lookahead off, reduce burn-in on, drop alert without speed off", printed(full.copy(reduceBurnIn = true)))
        assertEquals("Experimental: urgent hold off, lookahead off, reduce burn-in off, drop alert without speed on", printed(full.copy(dropAlertWithoutSpeed = true)))
    }

    @Test
    fun aPairedListThatCouldNotBeReadLeavesTheCamerasPairingUnknown() {
        val out = build(full.copy(cameraPaired = null))
        assertEquals("Front camera: set up, paired unknown, light auto-switch off. eBike data: off", line(out, "Front camera"))
    }

    /** Android has the rider's say over exact alarms only up to 13; above, there is nothing to print. */
    @Test
    fun exactAlarmsArePrintedOnlyWhenTheyCanBeTakenAway() {
        fun permissions(allowed: Boolean?) = line(build(full.copy(exactAlarmsAllowed = allowed)), "Permissions").substringAfter("location no")
        assertEquals(", exact alarms yes", permissions(true))
        assertEquals(", exact alarms no", permissions(false))
        assertEquals("", permissions(null))
    }

    @Test
    fun eachEBikeStagePrintsItsOwnWords() {
        val words = EBikeStage.entries.associateWith { line(build(full.copy(eBikeDataOn = true, eBikeStage = it)), "Front camera").substringAfter("data: on, ") }
        assertEquals(
            mapOf(
                EBikeStage.NOT_STARTED to "not started",
                EBikeStage.NOT_PERMITTED to "not permitted",
                EBikeStage.NO_BONDED_BIKE to "no paired eBike",
                EBikeStage.WAITING to "waiting",
                EBikeStage.RECEIVING to "receiving",
            ),
            words,
        )
    }

    @Test
    fun eachHomeAssistantCausePrintsItsOwnName() {
        val printed = HaFailure.entries.associateWith { line(build(full.copy(haOutcomes = mapOf(HaFamily.EBIKE_BATTERY to it))), "  ebike_battery") }
        assertEquals(
            mapOf(
                HaFailure.AUTH to "  ebike_battery: FAILED (AUTH)",
                HaFailure.NOT_HOME_ASSISTANT to "  ebike_battery: FAILED (NOT_HOME_ASSISTANT)",
                HaFailure.INSECURE_REFUSED to "  ebike_battery: FAILED (INSECURE_REFUSED)",
                HaFailure.URL_INVALID to "  ebike_battery: FAILED (URL_INVALID)",
                HaFailure.HOST_UNREACHABLE to "  ebike_battery: FAILED (HOST_UNREACHABLE)",
                HaFailure.TLS to "  ebike_battery: FAILED (TLS)",
                HaFailure.SERVER_ERROR to "  ebike_battery: FAILED (SERVER_ERROR)",
                HaFailure.MQTT_MISSING to "  ebike_battery: FAILED (MQTT_MISSING)",
                HaFailure.MQTT_AUTH to "  ebike_battery: FAILED (MQTT_AUTH)",
                HaFailure.MQTT_FAILED to "  ebike_battery: FAILED (MQTT_FAILED)",
                HaFailure.UNKNOWN to "  ebike_battery: FAILED (UNKNOWN)",
            ),
            printed,
        )
    }

    @Test
    fun storageThatCannotBeReadIsSaidSo() {
        val out = build(full.copy(storageAvailable = false))
        assertEquals("Capture logs on phone: unknown. Crash reports on phone: unknown. Unclean restarts: 2", line(out, "Capture logs"))
        assertTrue(out.endsWith("--- Connection log ---\n(phone storage not readable)\n\n--- Newest crash ---\n(phone storage not readable)"))
        assertFalse(out.contains("radar link start"))
        assertFalse(out.contains("IllegalStateException"))
    }

    @Test
    fun theConnectionLogTakesTheNewest30() {
        val older = (0 until 5).map { "1999-12-20 10:00:%02d radar V2 stream live".format(Locale.ROOT, it) }
        val newer = (5 until 35).map { "1999-12-20 10:00:%02d radar handshake complete".format(Locale.ROOT, it) }
        val out = build(full.copy(journalLines = older + newer))
        assertTrue(out.contains("--- Connection log (newest 30, times before the newest line) ---\n-29s radar handshake complete\n"))
        assertEquals(30, out.lines().count { it.endsWith("radar handshake complete") })
        assertFalse(out.contains("stream live"))
    }

    @Test
    fun linesInAnotherShapeAreCountedAtTheEndOfTheLog() {
        val one = build(full.copy(journalLines = full.journalLines + "1999-12-20 10:00:01 MyRadar said hello"))
        assertTrue(one.contains("0s radar conn state status=0 newState=2\n(1 line left out: another app version's format, or a time or name the report does not print)\n\n--- Newest crash"))
        val all = build(full.copy(journalLines = listOf("1999-12-20 10:00:01 MyRadar said hello", "garbage")))
        assertTrue(all.contains("--- Connection log (newest 2, times before the newest line) ---\n(2 lines left out: another app version's format, or a time or name the report does not print)\n\n"))
        assertFalse(all.contains("MyRadar"))
    }

    @Test
    fun knownNamesReachTheJournalSweep() {
        val out = build(
            full.copy(
                journalLines = listOf("1999-12-20 10:00:00 radar handshake aborted at Garage1 (quick reconnect)"),
                knownDeviceNames = listOf("Garage1"),
            ),
        )
        assertTrue(out.contains("0s radar handshake aborted at [device] (quick reconnect)"))
        assertFalse(out.contains("Garage1"))
    }

    @Test
    fun theFirmwareIsKeptOnlyInAVersionShape() {
        fun fw(v: String) = line(build(full.copy(radarFirmware = v)), "Radar chosen").substringAfter("Firmware: ")
        assertEquals("2026.10", fw("2026.10"))
        assertEquals("4.20", fw("4.20"))
        assertEquals("3.1.12b", fw("3.1.12b"))
        assertEquals("(unusual format)", fw("SN 58213"))
        assertEquals("(unusual format)", fw("A1.2"))
        assertEquals("(unusual format)", fw("1.2.3.4.5.6.7.8"))
        // Four parts at most, even within the length cap.
        assertEquals("(unusual format)", fw("1.2.3.4.5"))
        // Three parts of four digits, over the length cap alone.
        assertEquals("(unusual format)", fw("1234.5678.1234"))
        assertEquals("(unusual format)", fw("1.2abcd"))
        assertEquals("(unusual format)", fw(""))
    }

    @Test
    fun aFirmwareWithARunOfFiveDigitsIsUnusual() {
        // A version part runs to four digits; a longer run is a serial's shape.
        fun fw(v: String) = line(build(full.copy(radarFirmware = v)), "Radar chosen").substringAfter("Firmware: ")
        assertEquals("(unusual format)", fw("58213"))
        assertEquals("(unusual format)", fw("1.58213"))
        assertEquals("(unusual format)", fw("4.20.12345"))
        assertEquals("1.2.3.4", fw("1.2.3.4"))
        assertEquals("2026.10", fw("2026.10"))
    }

    @Test
    fun thePhoneIsKeptOnlyInAModelShapeAndUnmasked() {
        fun phone(maker: String, model: String, release: String = "16") = line(build(full.copy(phoneMaker = maker, phoneModel = model, androidRelease = release)), "Android")
        assertEquals("Android 16 (SDK 36), samsung SM-S9180", phone("samsung", "SM-S9180"))
        assertEquals("Android 16 (SDK 36), (unreadable) Pixel 9", phone("Goo<gle>", "Pixel 9"))
        assertEquals("Android 16 (SDK 36), Google (unreadable)", phone("Google", "Pixel\n9"))
        assertEquals("Android 16 (SDK 36), Google (unreadable)", phone("Google", "x".repeat(41)))
        assertEquals("Android (unreadable) (SDK 36), Google Pixel 9", phone("Google", "Pixel 9", release = "16 beta;"))
    }

    @Test
    fun theProbeIsKeptOnlyInItsOwnShape() {
        fun probe(v: String) = line(build(full.copy(radarProbe = v)), "Last radar").substringAfter(": ")
        assertEquals(
            "svc=+3 more out=amv-16 (first seen 0 d before this report)",
            probe("since=$now svc=+3 more out=amv-16"),
        )
        assertEquals(
            "svc=1800[] 3200[3203] +2 more out=discovery-unanswered (first seen 1 d before this report)",
            probe("since=${now - day} svc=1800[] 3200[3203] +2 more out=discovery-unanswered"),
        )
        assertEquals("(unusual format)", probe("since=$now svc=my.home.net out=x"))
        assertEquals("(unusual format)", probe("since=$now svc=none out=handshake ok"))
        assertEquals("(unusual format)", probe("svc=none out=no-gatt"))
    }

    @Test
    fun theTallyIsKeptOnlyAsCounts() {
        fun tally(v: String) = line(build(full.copy(legacyTally = v)), "Last range-only").substringAfter(": ")
        assertEquals("frames=1", tally("frames=1"))
        assertEquals("(unusual format)", tally("frames=1 host=nas.local"))
    }

    @Test
    fun theBuildStampIsKeptOnlyInItsOwnShape() {
        fun stamp(v: String) = build(full.copy(buildStamp = v)).lines()[1]
        assertEquals("app version=1.16.0-debug code=116 build=debug commit=abc1234-dirty", stamp("# app version=1.16.0-debug code=116 build=debug commit=abc1234-dirty"))
        assertEquals("app version=1.16.0 code=116 build=debug commit=unknown", stamp("app version=1.16.0 code=116 build=debug commit=unknown"))
        assertEquals("(unusual build stamp)", stamp("# app version=1.16.0 code=116 build=release host=my.nas"))
    }

    @Test
    fun aCrashWithNoTimeSaysItsAgeIsUnknown() {
        val out = build(full.copy(newestCrash = "exception: a.B: x\n\tat a.B.c(B.kt:3)"))
        assertTrue(out.endsWith("--- Newest crash (age unknown) ---\na.B\n    at a.B.c(B.kt:3)"))
    }

    @Test
    fun aCrashWithNothingReadableSaysSo() {
        val out = build(full.copy(newestCrash = "time_ms: $now\nexception: http://x: y"))
        assertTrue(out.endsWith("--- Newest crash (0 d before this report) ---\n(could not be read, or nothing readable in it)"))
    }

    @Test
    fun noAbsoluteTimeReachesTheReport() {
        val out = build(
            full.copy(
                radarProbe = "since=1797500000000 svc=none out=no-gatt",
                cameraProbe = "since=1797500000000 svc=none out=no-gatt",
                journalLines = listOf(
                    "1999-12-20 09:45:29 service started (unclean restarts=2 notifications=on)",
                    "1999-12-20 10:00:00 radar link start Bike 1999-12-20 10:00:00 BST",
                    "1999-12-20 10:00:00 radar link start 1797500000000 Europe/London +01:00",
                ),
                newestCrash = "time_ms: 1797500000000\nexception: a.B: at 1999-12-20 10:00:00 GMT\n\tat a.B.c(B.kt:3)",
            ),
        )
        for (pattern in listOf("""[0-9]{4}-[0-9]{2}-[0-9]{2}""", """[0-9]{2}:[0-9]{2}:[0-9]{2}""", """[0-9]{10,}""", """\b(UTC|GMT|BST|CET|CEST)\b""", """[+-][0-9]{2}:[0-9]{2}""", "Europe/")) {
            assertFalse("$pattern matched:\n$out", Regex(pattern).containsMatchIn(out))
        }
    }

    @Test
    fun digitsAreAsciiUnderALocaleWithOtherDigits() {
        val thai = Locale.forLanguageTag("th-TH-u-nu-thai")
        assertNotEquals('0', DecimalFormatSymbols.getInstance(thai).zeroDigit)
        val saved = Locale.getDefault()
        try {
            Locale.setDefault(thai)
            val out = build(full.copy(journalLines = listOf("1999-12-17 08:59:58 radar handshake complete", "1999-12-20 10:00:00 radar handshake complete")))
            assertTrue(out.contains("-3d01h00m02s radar handshake complete"))
            assertTrue("a non-ASCII digit:\n$out", out.none { it.isDigit() && it !in '0'..'9' })
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun aRealisticFullReportStaysUnder6500Characters() {
        val out = build(
            full.copy(
                radarProbe = "since=$now svc=1800[2a00,2a01,2a04] 1801[2a05] 180a[2a24,2a26,2a28,2a29] 180f[2a19] 3200[3203,3204] 6a4e[2811,2821] out=handshake-ok",
                cameraProbe = "since=$now svc=1800[2a00,2a01,2a04] 180a[2a24,2a26] 6a4e[2810,2820] out=handshake-ok",
                legacyTally = "frames=12000 hb=4000 threat=300 rec=200 split=10 unparsed=1",
                haOutcomes = HaFamily.entries.associateWith { HaFailure.HOST_UNREACHABLE },
                journalLines = (0 until 30).map {
                    "1999-12-20 10:%02d:00 radar V2 stream silent 12000ms, last received 11999ms ago, loop=lightstate; tearing down".format(Locale.ROOT, it)
                },
                newestCrash = "time_ms: $now\nexception: kotlinx.coroutines.JobCancellationException: x\n" +
                    (1..20).joinToString("\n") { "\tat es.jjrh.bikeradar.RadarLinkController\$runRadarConnection\$2\$invokeSuspend\$1.invoke(RadarLinkController.kt:1$it)" },
            ),
        )
        assertTrue("the report is ${out.length} characters", out.length < 6_500)
    }
}
