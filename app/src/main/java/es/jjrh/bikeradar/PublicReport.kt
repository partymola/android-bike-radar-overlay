// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import java.util.TimeZone

/**
 * The problem report a rider copies into a public issue.
 *
 * What it can hold is what [Input] can carry, and `PublicReportInputTest` pins
 * its fields and their types. Device-supplied text is kept only in the shape
 * the app expects of it, journal lines through [ReportJournal], the newest
 * crash through [CrashSummary], and times only as offsets and ages
 * (`PublicReportTest`).
 */
internal object PublicReport {

    /**
     * @param haOutcomes per stream: null for a publish that worked, else its
     *   cause. Absent when [HaHealthBus] holds none: nothing published since
     *   the app started, or cleared since, as by a passed connection test.
     * @param journalLines link-journal lines in file order, oldest first.
     * @param knownDeviceNames names the app knows, swept from the journal.
     */
    data class Input(
        val buildStamp: String,
        val androidRelease: String,
        val sdkInt: Int,
        val phoneMaker: String,
        val phoneModel: String,
        val setupComplete: Boolean,
        val alertsOn: Boolean,
        val paused: Boolean,
        val nearbyDevicesGranted: Boolean,
        val notificationsShown: Boolean,
        val walkAwayNotificationShown: Boolean,
        val overlayGranted: Boolean,
        val locationGranted: Boolean,
        /** Null where Android gives the rider no exact-alarm permission to take away. */
        val exactAlarmsAllowed: Boolean?,
        val radarPinned: Boolean,
        val rangeOnlyStream: Boolean,
        val radarFirmware: String?,
        val radarProbe: String?,
        val cameraProbe: String?,
        val legacyTally: String?,
        val cameraSetUp: Boolean,
        /** Null when the paired list could not be read. */
        val cameraPaired: Boolean?,
        val lightAutoSwitch: Boolean,
        val eBikeDataOn: Boolean,
        val eBikeStage: EBikeStage,
        val alertVolume: Int,
        val alertDistanceM: Int,
        val rideEndAfterMin: Int,
        val urgentHold: Boolean,
        val lookahead: Boolean,
        val reduceBurnIn: Boolean,
        val dropAlertWithoutSpeed: Boolean,
        val haSetUp: Boolean,
        val haOutcomes: Map<HaFamily, HaFailure?>,
        val storageAvailable: Boolean,
        val captureLogCount: Int,
        val crashReportCount: Int,
        val uncleanRestarts: Int,
        val journalLines: List<String>,
        val newestCrash: String?,
        val knownDeviceNames: List<String>,
    )

    const val MAX_JOURNAL_LINES = 30

    const val TITLE = "Bike Radar problem report"
    const val LOG_HEADING = "--- Connection log"
    const val CRASH_HEADING = "--- Newest crash"

    fun build(input: Input, nowMs: Long, zone: TimeZone): String = with(input) {
        buildString {
            appendLine(TITLE)
            appendLine(kept(buildStamp.removePrefix("# "), BUILD_STAMP, "(unusual build stamp)"))
            appendLine("Android ${kept(androidRelease, RELEASE, UNREADABLE)} (SDK $sdkInt), ${kept(phoneMaker, PHONE, UNREADABLE)} ${kept(phoneModel, PHONE, UNREADABLE)}")
            appendLine("Setup done: ${yesNo(setupComplete)}. Alerts: ${onOff(alertsOn)}, ${if (paused) "paused" else "not paused"}")
            val exactAlarms = exactAlarmsAllowed?.let { ", exact alarms ${yesNo(it)}" }.orEmpty()
            appendLine(
                "Permissions: nearby devices ${yesNo(nearbyDevicesGranted)}, notifications ${yesNo(notificationsShown)}, " +
                    "walk-away alarm notification ${yesNo(walkAwayNotificationShown)}, " +
                    "overlay ${yesNo(overlayGranted)}, location ${yesNo(locationGranted)}$exactAlarms",
            )
            val firmware = radarFirmware?.let { kept(it, FIRMWARE, UNUSUAL) } ?: "none yet"
            appendLine("Radar chosen in Settings: ${yesNo(radarPinned)}. Stream: ${if (rangeOnlyStream) "range-only" else "full or none yet"}. Firmware: $firmware")
            appendLine("Last radar connection: ${probe(radarProbe, nowMs)}")
            appendLine("Last camera connection: ${probe(cameraProbe, nowMs)}")
            appendLine("Last range-only stream: ${legacyTally?.let { kept(it, TALLY, UNUSUAL) } ?: "none"}")
            val paired = cameraPaired?.let { yesNo(it) } ?: "unknown"
            val camera = if (cameraSetUp) "set up, paired $paired, light auto-switch ${onOff(lightAutoSwitch)}" else "not set up"
            appendLine("Front camera: $camera. eBike data: ${if (eBikeDataOn) "on, ${stageWords(eBikeStage)}" else "off"}")
            appendLine("Alert volume $alertVolume, alert distance $alertDistanceM m, ride ends after $rideEndAfterMin min")
            appendLine(
                "Experimental: urgent hold ${onOff(urgentHold)}, lookahead ${onOff(lookahead)}, " +
                    "reduce burn-in ${onOff(reduceBurnIn)}, drop alert without speed ${onOff(dropAlertWithoutSpeed)}",
            )
            if (haSetUp) {
                appendLine("Home Assistant: set up")
                for (stream in HaFamily.entries) {
                    val outcome = when {
                        stream !in haOutcomes -> "no result recorded"
                        else -> haOutcomes[stream]?.let { "FAILED (${causeName(it)})" } ?: "ok"
                    }
                    appendLine("  ${streamName(stream)}: $outcome")
                }
            } else {
                appendLine("Home Assistant: not set up")
            }
            val captures = if (storageAvailable) "$captureLogCount" else "unknown"
            val crashes = if (storageAvailable) "$crashReportCount" else "unknown"
            appendLine("Capture logs on phone: $captures. Crash reports on phone: $crashes. Unclean restarts: $uncleanRestarts")
            appendLine()
            appendJournal(input, zone)
            appendLine()
            appendCrash(input, nowMs)
        }.trimEnd('\n')
    }

    private fun StringBuilder.appendJournal(input: Input, zone: TimeZone) {
        val taken = input.journalLines.takeLast(MAX_JOURNAL_LINES)
        when {
            !input.storageAvailable -> appendLine("$LOG_HEADING ---").appendLine(NO_STORAGE)
            taken.isEmpty() -> appendLine("$LOG_HEADING ---").appendLine("(no connection events found)")
            else -> {
                val reshaped = ReportJournal.reshape(taken, zone, input.knownDeviceNames)
                appendLine("$LOG_HEADING (newest ${taken.size}, times before the newest line) ---")
                reshaped.lines.forEach { appendLine(it) }
                when (reshaped.leftOut) {
                    0 -> Unit
                    1 -> appendLine("(1 line left out: another app version's format, or a time or name the report does not print)")
                    else -> appendLine("(${reshaped.leftOut} lines left out: another app version's format, or a time or name the report does not print)")
                }
            }
        }
    }

    private fun StringBuilder.appendCrash(input: Input, nowMs: Long) {
        val report = input.newestCrash
        when {
            !input.storageAvailable -> appendLine("$CRASH_HEADING ---").appendLine(NO_STORAGE)
            report == null -> appendLine("$CRASH_HEADING ---").appendLine("(none)")
            else -> {
                val age = CrashSummary.timeMs(report)?.let { "${days(nowMs - it)} d before this report" } ?: "age unknown"
                appendLine("$CRASH_HEADING ($age) ---")
                val summary = CrashSummary.parse(report)
                if (summary.isEmpty()) appendLine("(could not be read, or nothing readable in it)") else summary.forEach { appendLine(it) }
            }
        }
    }

    /** [stored] as `since=<ms> <body>`, the body kept only in the probe's own
     *  shape and the stamp as an age. */
    private fun probe(stored: String?, nowMs: Long): String {
        if (stored == null) return "none"
        val parsed = LinkProbe.parse(stored) ?: return UNUSUAL
        if (!PROBE.matches(parsed.body)) return UNUSUAL
        return "${parsed.body} (first seen ${days(nowMs - parsed.sinceMs)} d before this report)"
    }

    /** Whole days, and 0 for a time after now, which a clock set back gives. */
    private fun days(ms: Long): Long = ms.coerceAtLeast(0) / 86_400_000L

    private fun kept(value: String, shape: Regex, otherwise: String) = if (shape.matches(value)) value else otherwise

    private fun yesNo(b: Boolean) = if (b) "yes" else "no"

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    // Literal words rather than enum names, which release shrinking may not keep.
    private fun stageWords(s: EBikeStage) = when (s) {
        EBikeStage.NOT_STARTED -> "not started"
        EBikeStage.NOT_PERMITTED -> "not permitted"
        EBikeStage.NO_BONDED_BIKE -> "no paired eBike"
        EBikeStage.WAITING -> "waiting"
        EBikeStage.RECEIVING -> "receiving"
    }

    private fun streamName(f: HaFamily) = when (f) {
        HaFamily.BATTERY -> "battery"
        HaFamily.RIDE_EDGE -> "ride_edge"
        HaFamily.RIDE_SUMMARY -> "ride_summary"
        HaFamily.CLOSE_PASS -> "close_pass"
        HaFamily.EBIKE_LOCK -> "ebike_lock"
        HaFamily.EBIKE_BATTERY -> "ebike_battery"
        HaFamily.RIDE_FINAL -> "ride_final"
    }

    private fun causeName(f: HaFailure) = when (f) {
        HaFailure.AUTH -> "AUTH"
        HaFailure.NOT_HOME_ASSISTANT -> "NOT_HOME_ASSISTANT"
        HaFailure.INSECURE_REFUSED -> "INSECURE_REFUSED"
        HaFailure.URL_INVALID -> "URL_INVALID"
        HaFailure.HOST_UNREACHABLE -> "HOST_UNREACHABLE"
        HaFailure.TLS -> "TLS"
        HaFailure.SERVER_ERROR -> "SERVER_ERROR"
        HaFailure.MQTT_MISSING -> "MQTT_MISSING"
        HaFailure.MQTT_AUTH -> "MQTT_AUTH"
        HaFailure.MQTT_FAILED -> "MQTT_FAILED"
        HaFailure.UNKNOWN -> "UNKNOWN"
    }

    private const val UNUSUAL = "(unusual format)"
    private const val UNREADABLE = "(unreadable)"
    private const val NO_STORAGE = "(phone storage not readable)"

    private val BUILD_STAMP = Regex("""app version=[0-9A-Za-z._-]+ code=[0-9]+ build=[a-z]+(?: commit=[0-9a-f]+(?:-dirty)?| commit=unknown)?""")
    private val RELEASE = Regex("""[0-9A-Za-z.]{1,10}""")
    private val PHONE = Regex("""[0-9A-Za-z ._()+-]{1,40}""")
    private val FIRMWARE = Regex("""(?=.{1,12}$)[0-9]{1,4}(?:\.[0-9]{1,4}){0,3}[A-Za-z]{0,3}""")
    private val TALLY = Regex("""[a-z]+=[0-9]+(?: [a-z]+=[0-9]+)*""")

    private const val TAG = "[0-9A-Fa-f]{4}"
    private val PROBE = Regex("""svc=(?:none|$TAG\[(?:$TAG(?:,$TAG)*)?\](?: $TAG\[(?:$TAG(?:,$TAG)*)?\])*(?: \+[0-9]+ more)?|\+[0-9]+ more) out=[a-z0-9-]+""")
}
