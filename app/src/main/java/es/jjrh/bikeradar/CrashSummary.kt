// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

/**
 * A crash report cut down to what is safe in a public issue: the exception
 * class chain and the code locations, each kept by shape. Messages go, since
 * one can carry the rider's Home Assistant host. A message can run over several
 * lines, so a line shaped like a header counts only where the trace puts one:
 * the first `exception:` line, and a cause or suppressed header straight after
 * a frame or a `... N more` line. A message line shaped like a frame is kept
 * only if it ends in a source location (file and line, Unknown Source,
 * SourceFile or Native Method) (`CrashSummaryTest`).
 */
internal object CrashSummary {

    const val MAX_FRAMES = 15

    fun parse(report: String): List<String> {
        val out = mutableListOf<String>()
        var frames = 0
        var exceptionSeen = false
        var afterFrame = false
        for (line in report.lines()) {
            val first = !exceptionSeen && line.startsWith(EXCEPTION_PREFIX)
            if (first) exceptionSeen = true
            val header = when {
                first -> EXCEPTION.matchEntire(line)?.groupValues?.get(1)
                afterFrame -> CHAINED.firstNotNullOfOrNull { (pattern, prefix) -> pattern.matchEntire(line)?.let { prefix + it.groupValues[1] } }
                else -> null
            }
            val frame = FRAME.matchEntire(line)
            if (header != null) {
                out += header
            } else if (frame != null && frames < MAX_FRAMES) {
                out += "    at ${frame.groupValues[1]}"
                frames++
            }
            afterFrame = frame != null || MORE.matches(line)
        }
        return out
    }

    fun timeMs(report: String): Long? = report.lines().firstNotNullOfOrNull { TIME.matchEntire(it) }?.groupValues?.get(1)?.toLongOrNull()

    private const val EXCEPTION_PREFIX = "exception: "

    /** A class name, whose last segment starts with a capital as a class's does
     *  and a host's does not. */
    private const val CLASS = """((?:[A-Za-z_$][A-Za-z0-9_$]*\.)*[A-Z_$][A-Za-z0-9_$]*)(?:: .*)?"""

    private val EXCEPTION = Regex("$EXCEPTION_PREFIX$CLASS")

    private val CHAINED = listOf(
        Regex("Caused by: $CLASS") to "Caused by: ",
        Regex("""\s+Suppressed: $CLASS""") to "Suppressed: ",
    )

    private val FRAME = Regex(
        """\s+at ([A-Za-z_$][A-Za-z0-9_$.<>-]*\((?:[A-Za-z_$][A-Za-z0-9_$]*\.(?:kt|java):[0-9]+|(?:Unknown Source|SourceFile)(?::[0-9]+)?|Native Method)\))""",
    )

    private val MORE = Regex("""\s+\.\.\. [0-9]+ more""")

    private val TIME = Regex("""time_ms: ([0-9]+)""")
}
