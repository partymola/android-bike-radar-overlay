// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * The link journal as the public report prints it: default-deny on line shape.
 *
 * A line prints only if it matches one of [TEMPLATES], each a writer's literal
 * with its holes typed, and every name hole prints as its template's [Role].
 * `JournalScopeIsDisclosedTest.theReportTemplatesAreExactlyTheLinesTheWritersWrite`
 * keeps the templates equal to what the writers write, and
 * `everyJournalLiteralIsTheWholeArgument` keeps a value from being appended
 * after a literal. A line in any other shape, such as one an older version
 * wrote, prints only as a count, and so does one whose holes hold a date or an
 * epoch, which the journal's masking keeps whole. Known device names found in
 * the other holes are replaced as well.
 */
internal object ReportJournal {

    enum class Role(val shown: String) { RADAR("[radar]"), CAMERA("[camera]"), DEVICE("[device]") }

    class Template(val literal: String, val role: Role? = null) {
        private val parts: List<String> = HOLE.split(literal)
        private val holes: List<String> = HOLE.findAll(literal).map { it.value }.toList()

        val fixedLength: Int = parts.sumOf { it.length }

        val regex: Regex = Regex(
            buildString {
                parts.forEachIndexed { i, fixed ->
                    if (fixed.isNotEmpty()) append(Regex.escape(fixed))
                    if (i < holes.size) append("(").append(holePattern(holes[i])).append(")")
                }
            },
        )

        init {
            check(holes.any { it in NAME_HOLES } == (role != null)) { "\"$literal\" has a name slot exactly when it has a role" }
            // render() reads hole i from group i + 1.
            check(regex.toPattern().matcher("").groupCount() == holes.size) { "a hole type in \"$literal\" has a capturing group" }
        }

        private fun holePattern(hole: String): String = if (hole in NAME_HOLES) ".*" else checkNotNull(HOLE_TYPES[hole]) { "no type for $hole in \"$literal\"" }

        /** The matched event with each name hole as the role and [sweep] over the other holes. */
        fun render(match: MatchResult, sweep: (String) -> String): String = buildString {
            parts.forEachIndexed { i, fixed ->
                append(fixed)
                if (i < holes.size) append(if (holes[i] in NAME_HOLES) checkNotNull(role).shown else sweep(match.groupValues[i + 1]))
            }
        }
    }

    data class Reshaped(val lines: List<String>, val leftOut: Int)

    /**
     * @param lines journal lines in file order, oldest first, each starting
     *   with its local wall-clock stamp.
     * @param zone the zone the stamps were written in.
     * @param knownNames device names the app knows, raw.
     */
    fun reshape(lines: List<String>, zone: TimeZone, knownNames: List<String>): Reshaped {
        val names = knownNames.map(LogRedaction::shareable).filter { it.length >= MIN_SWEPT_NAME }.sortedByDescending { it.length }
        val sweep = { hole: String -> names.fold(hole) { acc, n -> acc.replace(n, Role.DEVICE.shown) } }
        val stampFormat = SimpleDateFormat(STAMP_FORMAT, Locale.ROOT).apply {
            timeZone = zone
            isLenient = false
        }
        val shown = mutableListOf<Pair<Long, String>>()
        var leftOut = 0
        for (raw in lines) {
            val line = LINE.matchEntire(LogRedaction.shareable(raw))
            val atMs = line?.let { parseOrNull(stampFormat, it.groupValues[1]) }
            val event = line?.groupValues?.get(2)
            val rendered = event?.let { e -> BY_SPECIFICITY.firstNotNullOfOrNull { t -> t.regex.matchEntire(e)?.let { t.render(it, sweep) } } }
            if (atMs == null || rendered == null || TIME_SHAPED.containsMatchIn(rendered)) leftOut++ else shown += atMs to rendered
        }
        val newest = shown.lastOrNull()?.first
        return Reshaped(shown.map { (atMs, text) -> "${offset(checkNotNull(newest) - atMs)} $text" }, leftOut)
    }

    private fun parseOrNull(format: SimpleDateFormat, stamp: String): Long? = try {
        format.parse(stamp)?.time
    } catch (_: ParseException) {
        null
    }

    /** How long before the newest line, to the second. A line stamped after
     *  it, after a clock change, reads with a plus. */
    private fun offset(beforeMs: Long): String {
        val sign = when {
            beforeMs > 0 -> "-"
            beforeMs < 0 -> "+"
            else -> ""
        }
        val s = Math.abs(beforeMs) / 1000
        val days = s / 86_400
        val h = s / 3_600 % 24
        val m = s / 60 % 60
        val sec = s % 60
        return sign + when {
            days > 0 -> String.format(Locale.ROOT, "%dd%02dh%02dm%02ds", days, h, m, sec)
            h > 0 -> String.format(Locale.ROOT, "%dh%02dm%02ds", h, m, sec)
            m > 0 -> String.format(Locale.ROOT, "%dm%02ds", m, sec)
            else -> String.format(Locale.ROOT, "%ds", sec)
        }
    }

    private const val STAMP_FORMAT = "yyyy-MM-dd HH:mm:ss"
    private val LINE = Regex("""([0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}) (.*)""")
    private val HOLE = Regex("""\$\{[^}]*\}|\$[A-Za-z_][A-Za-z0-9_]*""")

    /** A date, or an epoch in seconds or milliseconds. */
    private val TIME_SHAPED = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{10,}""")

    /** Shorter names would match inside the app's own tokens. */
    private const val MIN_SWEPT_NAME = 3

    private val NAME_HOLES = setOf("\$name", "\$shownName")

    private const val NUMBER = "-?[0-9#]+"
    private const val WORD = "[A-Za-z0-9_$.#-]+"

    /**
     * The Nearby devices permission's title in each language the app ships,
     * which is what the scan receiver writes into `$permission`.
     * `JournalScopeIsDisclosedTest` keeps it equal to the string in every
     * locale of `locales_config`.
     */
    val NEARBY_PERMISSION_TITLES = listOf("Nearby devices", "Dispositivos cercanos", "Urządzenia w pobliżu")

    /** What each writer puts in each hole, after the journal's masking. */
    val HOLE_TYPES: Map<String, String> = mapOf(
        "\${decision.cueCount}" to NUMBER,
        "\$cue" to NUMBER,
        "\$rideSec" to NUMBER,
        "\$appliedGraceSec" to NUMBER,
        "\$counted" to NUMBER,
        "\${RadarLeftOnDecider.CALIBRATION_SWITCH_OFFS}" to NUMBER,
        "\${delayMs}" to NUMBER,
        "\$status" to NUMBER,
        "\$newState" to NUMBER,
        "\${SERVICES_DISCOVERY_BOUND_MS}" to NUMBER,
        "\${DISCONNECT_ANSWER_MS}" to NUMBER,
        "\${ageMs}" to NUMBER,
        "\${gapMs}" to NUMBER,
        "\$dropped" to NUMBER,
        "\${prefs.dirtyRestartCount}" to NUMBER,
        "\$diedSecs" to NUMBER,
        "\$gen" to NUMBER,
        "\$lateSec" to NUMBER,
        "\$offSec" to NUMBER,
        "\$tookSec" to NUMBER,
        "\$waitedSec" to NUMBER,
        "\$lost" to NUMBER,
        "\$why" to WORD,
        "\${ride.refusal}" to WORD,
        "\${t.className()}" to WORD,
        "\$exact" to WORD,
        "\$phase" to WORD,
        "\$mode" to WORD,
        "\$ok" to WORD,
        "\$via" to WORD,
        "\$handshakeAbort" to WORD,
        "\${step.word}" to WORD,
        "\$threw" to WORD,
        "\${e.className()}" to WORD,
        "\${it.className()}" to WORD,
        "\${error.className()}" to WORD,
        "\${hexByte(unseenBitsJournalled)}" to "0x[0-9A-Fa-f]{1,2}",
        "\${hexByte(dec.unseenHeaderBits)}" to "0x[0-9A-Fa-f]{1,2}",
        "\$subscribed" to WORD,
        "\${leftover.partial}" to WORD,
        "\$notificationState" to WORD,
        "\$reasonText" to WORD,
        "\$namedText" to WORD,
        "\$carried" to WORD,
        "\$from" to WORD,
        "\$startStage" to WORD,
        "\$tag" to """ \(post-ABORT\)| \(backoff=[0-9#]+ms\)""",
        "\$received" to "never|-?[0-9#]+ms ago",
        "\$tally" to "[a-z]+=-?[0-9#]+(?: [a-z]+=-?[0-9#]+)*",
        "\$kind" to "notify enable|descriptor write|read|write|MTU",
        "\$permission" to NEARBY_PERMISSION_TITLES.joinToString("|") { Regex.escape(it) },
    )

    val TEMPLATES: List<Template> = listOf(
        Template("dead-radar alert sounded (cue \${decision.cueCount})"),
        Template("dead-radar alert kept silent by a call (cue \${decision.cueCount})"),
        Template("dead-radar alert could not play (cue \$cue)"),
        Template("dead-radar alert held back: the rider ended the ride"),
        Template("dead-radar alert held back: the eBike read locked"),
        Template("dead-radar alert held back: riding not confirmed"),
        Template("alerts paused with the radar off"),
        Template("no-radar alert sounded (cue \${decision.cueCount}, \$rideSec s into the ride, grace \$appliedGraceSec s)"),
        Template("no-radar alert kept silent by a call (cue \${decision.cueCount}, \$rideSec s into the ride, grace \$appliedGraceSec s)"),
        Template("no-radar alert could not play (cue \$cue)"),
        Template("ride ended by rider"),
        Template("walk-away alarm snoozed by rider"),
        Template("walk-away alarm dismissed by rider"),
        Template("walk-away snooze over, alarm re-armed"),
        Template("walk-away snooze over, alarm no longer armed"),
        Template("walk-away alarm cleared by rider; no service running"),
        Template("walk-away alarm volume restored; the service stopped mid-alarm"),
        Template("walk-away alarm counted a radar switch-off (\$counted of \${RadarLeftOnDecider.CALIBRATION_SWITCH_OFFS})"),
        Template("walk-away alarm calibration restarted: the radar link ended unclearly"),
        Template("walk-away alarm calibration change undone: Bluetooth went off"),
        Template("walk-away alarm armed: the radar may have been left on"),
        Template("walk-away alarm sounded: radar left on"),
        Template("walk-away alarm sounded: radar and dashcam left on"),
        Template("walk-away alarm sounded: dashcam still heard"),
        Template("walk-away alarm stopped: dashcam switched off"),
        Template("walk-away alarm stopped: dashcam no longer heard"),
        Template("walk-away alarm stopped by a settings change"),
        Template("walk-away alarm tone did not stop: \${e.className()}"),
        Template("walk-away alarm: dashcam counted switched off"),
        Template("walk-away alarm armed for the dashcam"),
        Template("walk-away alarm armed but cannot sound"),
        Template("walk-away alarm not armed: the radar showed riding"),
        Template("walk-away alarm not armed: the eBike read unlocked"),
        Template("walk-away alarm disarmed for the dashcam: not heard"),
        Template("walk-away alarm disarmed for the dashcam: switched off"),
        Template("radar light \$phase mode=\$mode applied=true"),
        Template("radar light \$phase mode=\$mode applied=false"),
        Template("radar light \$phase mode=\$mode alerted"),
        Template("radar light \$phase mode=\$mode answered after the rider changed the light"),
        Template("radar light \$phase mode=\$mode ended with the link"),
        Template("radar light \$phase mode=\$mode failed before the link ended"),
        Template("radar light left alone: the held mode is not one the app sets again"),
        Template("radar light press forgotten: auto-switch off"),
        Template("radar light press forgotten: another radar"),
        Template("radar light press forgotten: off past the parked time"),
        Template("radar light state subscribe failed"),
        Template("radar light slot changed on the radar: auto-mode holds off"),
        Template("radar light set for another app mode=\$mode applied=\$ok"),
        Template("radar bond removed; reconnect loop stopped"),
        Template("radar link start refused: bond lost"),
        Template("radar link start \$name", Role.RADAR),
        Template("radar re-paired (\$via) \$name", Role.RADAR),
        Template("radar reconnect in \${delayMs}ms\$tag"),
        Template("radar connect hold spent; the phone can sleep while the radar connects"),
        Template("radar conn state status=\$status newState=\$newState"),
        Template("radar connectGatt returned null"),
        Template("radar services discovery failed"),
        Template("radar services discovery not answered in \${SERVICES_DISCOVERY_BOUND_MS}ms"),
        Template("radar connected, running handshake"),
        Template("radar legacy candidate; cache refresh=true"),
        Template("radar legacy fallback unavailable (cache refresh failed)"),
        Template("radar legacy stream attempt after \$handshakeAbort"),
        Template("radar handshake aborted at \$handshakeAbort (quick reconnect)"),
        Template("radar handshake complete"),
        Template("radar V2 stream live"),
        Template("radar V2 stream silent \${ageMs}ms, last received \$received, loop=\${step.word}; tearing down"),
        Template("radar disconnect not answered in \${DISCONNECT_ANSWER_MS}ms; link closed"),
        Template("radar disconnect threw \$threw; link closed"),
        Template("radar GATT \$kind threw \${e.className()}; op failed"),
        Template("radar GATT close threw \${it.className()}"),
        Template("camera GATT close threw \${it.className()}"),
        Template("eBike status: GATT close threw \${it.className()}"),
        Template("radar connectGatt threw \${it.className()}"),
        Template("radar handshake aborted at \$handshakeAbort after a GATT call threw (backoff)"),
        Template("camera GATT \$kind threw \${e.className()}; op failed"),
        Template("camera connectGatt threw \${it.className()}"),
        Template("camera handshake failed at \$handshakeAbort after a GATT call threw (backoff)"),
        Template("eBike status: GATT \$kind threw \${e.className()}; op failed"),
        Template("eBike status: connectGatt threw \${it.className()}"),
        Template("eBike status: read loop threw \${e.className()}"),
        Template("radar link lost status=\$status \${gapMs}ms after its last frame"),
        Template("radar V2 stream ended with no bike speed"),
        Template("radar V2 unknown header bits so far \${hexByte(unseenBitsJournalled)}"),
        Template("radar V2 stream ended with unknown header bits \${hexByte(dec.unseenHeaderBits)}"),
        Template("radar legacy stream subscribe ok=\$subscribed"),
        Template("radar legacy stream silent \${ageMs}ms, last received \$received, loop=\${step.word}; tearing down"),
        Template("radar legacy stream live"),
        Template("radar legacy stream ended \$tally"),
        Template("radar capture log took \$tookSec s to close"),
        Template("radar link moving to the pinned radar"),
        Template("radar link moving: the linked radar is not paired"),
        Template("radar link moving: the linked radar was started with no sighting"),
        Template("known devices dropped: not paired (dropped=\$dropped)"),
        Template("radar pin not bonded; link kept"),
        Template("device paired; treated as a sighting \$shownName", Role.DEVICE),
        Template("camera link start \$name", Role.CAMERA),
        Template("camera link exit: no longer the selected camera"),
        Template("camera link exit: auto-switch off"),
        Template("camera link exit: no longer paired"),
        Template("camera conn state status=\$status newState=\$newState"),
        Template("camera connectGatt returned null"),
        Template("camera services discovery failed"),
        Template("camera services discovery not answered in \${SERVICES_DISCOVERY_BOUND_MS}ms"),
        Template("camera handshake failed at \$handshakeAbort (quick reconnect)"),
        Template("camera handshake complete"),
        Template("camera link not started: not paired"),
        Template("camera light \$phase mode=\$mode applied=\$ok"),
        Template("camera light \$phase mode=\$mode ended with the link"),
        Template("camera light left alone: auto-mode is held off"),
        Template("camera light press forgotten: off past the parked time"),
        Template("camera light press forgotten: unpaired"),
        Template("camera light press forgotten: another camera"),
        Template("camera light changed on the camera: auto-mode holds off"),
        Template("camera light state subscribe failed"),
        Template("reconnect banner not shown: overlay permission not granted"),
        Template("reconnect banner not shown: \${error.className()}"),
        Template("ride found in the checkpoint and added to the history (partial=\${leftover.partial})"),
        Template("ride saved \$offSec s after the radar went off"),
        Template("ride not saved yet: the history did not take it (\$why)"),
        Template("ride waited to be saved: the history had not taken it (\${ride.refusal})"),
        Template("ride not saved: too little traffic and distance, and no close pass counted"),
        Template("crash checkpoint could not be read and was replaced; any ride in it is lost"),
        Template("crash checkpoint held no readable ride and was deleted"),
        Template("crash checkpoint held no readable ride and could not be deleted"),
        Template("crash checkpoint held an unreadable ride beside a readable one"),
        Template("crash checkpoint could not be cleared of a ride that was saved"),
        Template("ride end pass threw \${t.className()}"),
        Template("ride end held up: a pass asked for \$waitedSec s ago has not finished"),
        Template("service started (unclean restarts=\${prefs.dirtyRestartCount} notifications=\$notificationState)"),
        Template("service restart cause: reason=\$reasonText named=\$namedText"),
        Template("service start owes a mid-ride restart (carried=\$carried, died \$diedSecs s before the start, from \$from)"),
        Template("audio tracks rebuilt after a play failure (gen=\$gen)"),
        Template("pause ended \$lateSec s late (exact alarms allowed=\$exact)"),
        Template("bluetooth adapter off: links torn down, event scan dead"),
        Template("bluetooth adapter on: scan re-registered, links kickstarted"),
        Template("ebike reader not started: \$startStage"),
        Template("ebike lock reading dropped as the ride began"),
        Template("ebike data switched off"),
        Template("ebike unpaired; reader stopped"),
        Template("log lines lost while the file could not be written (lost=\$lost)"),
        Template("service stopping"),
        Template("service start abandoned: Nearby devices not granted"),
        Template("scan wake ignored: app not running, service start refused (\$name)", Role.DEVICE),
        Template("scan wake ignored: Bluetooth permission revoked since the scan started - re-grant \$permission to restore the radar link"),
        Template("eBike status: connect attempt"),
        Template("eBike status: service discovery failed"),
        Template("eBike status: service discovery not answered in \${SERVICES_DISCOVERY_BOUND_MS}ms"),
        Template("eBike status: status characteristic not found"),
        Template("eBike status: CCCD subscribe failed"),
        Template("eBike status: subscribed; streaming"),
    )

    /** A line that two templates accept, such as "radar link start refused:
     *  bond lost", takes the one with the most fixed text. */
    private val BY_SPECIFICITY: List<Template> = TEMPLATES.sortedByDescending { it.fixedLength }
}
