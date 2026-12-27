// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

/**
 * Forces an author adding a line to the link journal to say what kind of line
 * it is, and fails if a rider-facing one lacks its words in any locale.
 *
 * Every file that reaches the journal is scanned, and [everyFileThatReachesTheJournalIsListed]
 * is what makes "every" true, in the only sense a source scan can: a file that
 * constructs the journal, names the service's field, or takes a `journal` or
 * `log` lambda has to be in [writers], or be one of the [readers]. A class
 * handed a writer's lambda under some other name is the one shape it cannot
 * see. Each literal a writer hands the journal is then one of two things. A
 * machinery line, named in [machinery], which the Privacy copy covers as a
 * class: what the app's own machinery did, "plus app events of the same
 * kind", a phrase [theEnglishDisclosureCarriesTheMachineryClass] pins.
 * Or a rider-facing event, named in [declared] with the phrase each locale's
 * disclosure must carry for it. A literal in neither fails.
 *
 * What stays with the author is the classification itself: an event written
 * into [machinery] passes. That is why the Privacy copy is written as a
 * class with examples rather than a closed list. An instruction in a KDoc to
 * keep the disclosure in step is not a mechanism, because a commit can break
 * it silently; the two lists are the mechanism, and the classification is the
 * one decision they leave to a reader.
 */
@RunWith(RobolectricTestRunner::class)
class JournalScopeIsDisclosedTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    /**
     * A file that writes to the journal, the call shape it uses, and the calls
     * that forward another writer's line rather than write one of their own,
     * each mapped to the writer it feeds. A forwarder carries no literal, so
     * it is excluded from the literal count by its exact text, and it may
     * appear once: a second class wired the same way is a new writer.
     */
    private class Writer(val file: String, call: String, val forwarders: Map<String, String> = emptyMap()) {
        val calls = Regex(call)
        val literal = Regex(call + """\s*"([^"]*)"""")
    }

    private val writers = listOf(
        Writer("RadarLinkCoordinator.kt", """journal\("""),
        Writer("RadarLinkController.kt", """journal\("""),
        Writer("RadarTailLight.kt", """journal\("""),
        Writer("CameraLightLinkController.kt", """journal\("""),
        Writer("RideCheckpoint.kt", """journal\("""),
        Writer("ReconnectBanner.kt", """journal\("""),
        Writer(
            "BikeRadarService.kt",
            """linkJournal\.log\(""",
            forwarders = mapOf("linkJournal.log(it)" to "RideCheckpoint.kt"),
        ),
        Writer("DeviceStarter.kt", """journal\("""),
        Writer("RideEndReporter.kt", """journal\("""),
        Writer("WalkAwayAlarm.kt", """journal\("""),
        Writer("EBikeReaderLifecycle.kt", """journal\(""", forwarders = mapOf("journal(m)" to "EBikeStatusReader.kt")),
        Writer("BatteryScanReceiver.kt", """\.log\("""),
        Writer("InternalControlReceiver.kt", """\.log\("""),
        Writer("EBikeStatusReader.kt", """(?<![\w.])log\("""),
        // The journal's own line, in the file's own shape.
        Writer("LinkEventJournal.kt", """(?<![\w.])note\("""),
    )

    /** Files that open the journal to read it and never write. */
    private val readers = setOf("DebugScreen.kt", "ReportGatherer.kt")

    /** Writers the service hands its journal to as a method reference. */
    private val handedByReference = setOf(
        "RadarLinkCoordinator.kt",
        "RadarLinkController.kt",
        "CameraLightLinkController.kt",
        "ReconnectBanner.kt",
        "EBikeReaderLifecycle.kt",
        "DeviceStarter.kt",
        "RideEndReporter.kt",
        "WalkAwayAlarm.kt",
    )

    /**
     * Each rider-facing event, with the words each locale's connection-log
     * disclosure has to carry for it.
     *
     * The phrases live HERE rather than in the assertions, so adding an event
     * cannot be cleared by adding a line to a list: the row demands a phrase,
     * and the phrase is then looked for in every locale, Polish through
     * [polish]. Several events
     * legitimately share one phrase.
     */
    private data class Event(val literal: String, val en: String, val es: String)

    private val declared = listOf(
        Event("dead-radar alert sounded (cue ${'$'}{decision.cueCount})", "drop alert", "aviso de desconexión"),
        Event("dead-radar alert kept silent by a call (cue \${decision.cueCount})", "drop alert", "aviso de desconexión"),
        Event("dead-radar alert could not play (cue \$cue)", "drop alert", "aviso de desconexión"),
        Event("dead-radar alert held back: the rider ended the ride", "drop alert", "aviso de desconexión"),
        Event("dead-radar alert held back: the eBike read locked", "drop alert", "aviso de desconexión"),
        Event("dead-radar alert held back: riding not confirmed", "drop alert", "aviso de desconexión"),
        // Why that alert may not have come, where nothing says one was due.
        Event("alerts paused with the radar off", "drop alert", "aviso de desconexión"),
        // The same sound as the drop alert, played for a ride the radar never joined.
        Event("no-radar alert sounded (cue ${'$'}{decision.cueCount}, ${'$'}rideSec s into the ride, grace ${'$'}appliedGraceSec s)", "drop alert", "aviso de desconexión"),
        Event("no-radar alert kept silent by a call (cue \${decision.cueCount}, \$rideSec s into the ride, grace \$appliedGraceSec s)", "drop alert", "aviso de desconexión"),
        Event("no-radar alert could not play (cue \$cue)", "drop alert", "aviso de desconexión"),
        Event("ride ended by rider", "ride is over", "ruta ha terminado"),
        Event("walk-away alarm snoozed by rider", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm dismissed by rider", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away snooze over, alarm re-armed", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away snooze over, alarm no longer armed", "walk-away alarm", "alarma al alejarte"),
        // A walk-away alert's button tapped after its service stopped.
        Event("walk-away alarm cleared by rider; no service running", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm volume restored; the service stopped mid-alarm", "walk-away alarm", "alarma al alejarte"),
        // The radar-left-on alarm, which the disclosure calls the walk-away alarm too.
        Event("walk-away alarm counted a radar switch-off (\$counted of \${RadarLeftOnDecider.CALIBRATION_SWITCH_OFFS})", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm calibration restarted: the radar link ended unclearly", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm calibration change undone: Bluetooth went off", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm armed: the radar may have been left on", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm sounded: radar left on", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm sounded: radar and dashcam left on", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm sounded: dashcam still heard", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm stopped: dashcam switched off", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm stopped: dashcam no longer heard", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm stopped by a settings change", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm tone did not stop: \${e.className()}", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm: dashcam counted switched off", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm armed for the dashcam", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm armed but cannot sound", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm not armed: the radar showed riding", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm not armed: the eBike read unlocked", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm disarmed for the dashcam: not heard", "walk-away alarm", "alarma al alejarte"),
        Event("walk-away alarm disarmed for the dashcam: switched off", "walk-away alarm", "alarma al alejarte"),
        light("radar light \$phase mode=\$mode applied=true"),
        light("radar light \$phase mode=\$mode applied=false"),
        light("radar light \$phase mode=\$mode alerted"),
        light("radar light \$phase mode=\$mode answered after the rider changed the light"),
        light("radar light \$phase mode=\$mode ended with the link"),
        light("radar light \$phase mode=\$mode failed before the link ended"),
        light("radar light left alone: the held mode is not one the app sets again"),
        light("radar light press forgotten: auto-switch off"),
        light("radar light press forgotten: another radar"),
        light("radar light press forgotten: off past the parked time"),
        light("radar light slot changed on the radar: auto-mode holds off"),
        light("radar light set for another app mode=\$mode applied=\$ok"),
        light("camera light \$phase mode=\$mode applied=\$ok"),
        light("camera light \$phase mode=\$mode ended with the link"),
        light("camera light left alone: auto-mode is held off"),
        light("camera light press forgotten: off past the parked time"),
        light("camera light press forgotten: unpaired"),
        light("camera light press forgotten: another camera"),
        light("camera light changed on the camera: auto-mode holds off"),
    )

    /** One phrase for both lights, so no locale can name only one. */
    private fun light(literal: String) = Event(
        literal,
        "the radar tail light or the dashcam light being set or changed",
        "se ajusta o cambia la luz trasera del radar o la de la cámara delantera",
    )

    /**
     * Lines recording what the app's own machinery did: a link transition,
     * a service start or stop, a recovery, a rebuild. No rider action and no
     * cue the rider heard, which is what separates them from [declared].
     * Exact text rather than a pattern, so a new line has to be added here by
     * hand by someone deciding it is machinery and not an event.
     */
    private val machinery = setOf(
        "radar bond removed; reconnect loop stopped",
        "radar link start refused: bond lost",
        "radar link start \$name",
        "radar re-paired (\$via) \$name",
        "radar reconnect in \${delayMs}ms\$tag",
        // The app's own ration of wakelock. No device named and no cue sounded.
        "radar connect hold spent; the phone can sleep while the radar connects",
        "radar conn state status=\$status newState=\$newState",
        "radar connectGatt returned null",
        "radar services discovery failed",
        "radar services discovery not answered in \${SERVICES_DISCOVERY_BOUND_MS}ms",
        "radar connected, running handshake",
        "radar legacy candidate; cache refresh=true",
        "radar legacy fallback unavailable (cache refresh failed)",
        "radar legacy stream attempt after \$handshakeAbort",
        "radar handshake aborted at \$handshakeAbort (quick reconnect)",
        "radar handshake complete",
        "radar V2 stream live",
        "radar V2 stream silent \${ageMs}ms, last received \$received, loop=\${step.word}; tearing down",
        "radar disconnect not answered in \${DISCONNECT_ANSWER_MS}ms; link closed",
        // An exception's class name, which names no device.
        "radar disconnect threw \$threw; link closed",
        // Also a class name: the first GATT call on a connection that threw.
        "radar GATT \$kind threw \${e.className()}; op failed",
        "radar GATT close threw \${it.className()}",
        "camera GATT close threw \${it.className()}",
        "eBike status: GATT close threw \${it.className()}",
        "radar connectGatt threw \${it.className()}",
        "radar handshake aborted at \$handshakeAbort after a GATT call threw (backoff)",
        "camera GATT \$kind threw \${e.className()}; op failed",
        "camera connectGatt threw \${it.className()}",
        "camera handshake failed at \$handshakeAbort after a GATT call threw (backoff)",
        "eBike status: GATT \$kind threw \${e.className()}; op failed",
        "eBike status: connectGatt threw \${it.className()}",
        "eBike status: read loop threw \${e.className()}",
        "radar light state subscribe failed",
        "radar link lost status=\$status \${gapMs}ms after its last frame",
        // What the link delivered, not a speed: no device named, no cue sounded.
        "radar V2 stream ended with no bike speed",
        // What the link saw, as header bits: no device named, no cue sounded.
        "radar V2 unknown header bits so far \${hexByte(unseenBitsJournalled)}",
        "radar V2 stream ended with unknown header bits \${hexByte(dec.unseenHeaderBits)}",
        "radar legacy stream subscribe ok=\$subscribed",
        "radar legacy stream silent \${ageMs}ms, last received \$received, loop=\${step.word}; tearing down",
        "radar legacy stream live",
        "radar legacy stream ended \$tally",
        // Why the reconnect after it came late. A length of time only.
        "radar capture log took \$tookSec s to close",
        // Machinery, like the camera's exit below: the rider's pick is the
        // event, and this is the link following it. No cue sounded and no
        // device named.
        "radar link moving to the pinned radar",
        // The paired list is the event, whether the rider unpaired the radar
        // or never paired it; this is the link following it. No cue sounded
        // and no device named.
        "radar link moving: the linked radar is not paired",
        // The same, for another radar seen or paired while the link waits for
        // one that never was.
        "radar link moving: the linked radar was started with no sighting",
        // The cache following the paired list. A count only: no device named
        // and no cue sounded.
        "known devices dropped: not paired (dropped=\$dropped)",
        // The link declining to follow a pin it cannot reach yet.
        "radar pin not bonded; link kept",
        // The pairing is the rider's; this is the app acting on it.
        "device paired; treated as a sighting \$shownName",
        "camera link start \$name",
        // Machinery: the rider's switch is the event, and this is the link
        // noticing it. No cue sounded and no device named.
        "camera link exit: no longer the selected camera",
        "camera link exit: auto-switch off",
        // The same, for the camera's pairing removed.
        "camera link exit: no longer paired",
        // The paired list again: the link has none to start to.
        "camera link not started: not paired",
        "camera conn state status=\$status newState=\$newState",
        "camera connectGatt returned null",
        "camera services discovery failed",
        "camera services discovery not answered in \${SERVICES_DISCOVERY_BOUND_MS}ms",
        "camera handshake failed at \$handshakeAbort (quick reconnect)",
        "camera handshake complete",
        "camera light state subscribe failed",
        // The app's own window failing to go up. No device named and no cue
        // sounded.
        "reconnect banner not shown: overlay permission not granted",
        "reconnect banner not shown: \${error.className()}",
        "ride found in the checkpoint and added to the history (partial=\${leftover.partial})",
        // The history's own write, with a length of time: no device named and
        // no cue sounded.
        "ride saved \$offSec s after the radar went off",
        // Why there is no such write, or not yet: a word or an exception's
        // class name, and none of the ride's figures.
        "ride not saved yet: the history did not take it (\$why)",
        "ride waited to be saved: the history had not taken it (\${ride.refusal})",
        "ride not saved: too little traffic and distance, and no close pass counted",
        "crash checkpoint could not be read and was replaced; any ride in it is lost",
        "crash checkpoint held no readable ride and was deleted",
        "crash checkpoint held no readable ride and could not be deleted",
        "crash checkpoint held an unreadable ride beside a readable one",
        "crash checkpoint could not be cleared of a ride that was saved",
        "ride end pass threw \${t.className()}",
        "ride end held up: a pass asked for \$waitedSec s ago has not finished",
        "service started (unclean restarts=\${prefs.dirtyRestartCount} notifications=\$notificationState)",
        // Android's exit reason recorded for the ride's process id, and the
        // cause the attention item names from it. A code or "none".
        "service restart cause: reason=\$reasonText named=\$namedText",
        // Whether the restart was carried, how long before the start its ride's
        // process died and which record timed that: no process id, no device.
        "service start owes a mid-ride restart (carried=\$carried, died \$diedSecs s before the start, from \$from)",
        "audio tracks rebuilt after a play failure (gen=\$gen)",
        // The app's own timer coming late: no device named, no cue sounded.
        "pause ended \$lateSec s late (exact alarms allowed=\$exact)",
        "bluetooth adapter off: links torn down, event scan dead",
        "bluetooth adapter on: scan re-registered, links kickstarted",
        "ebike reader not started: \$startStage",
        "ebike lock reading dropped as the ride began",
        // Machinery, like the camera's exit above: the switch is the event,
        // and this is the app stopping the reader or dropping its last
        // reading for it. No cue sounded and no device named.
        "ebike data switched off",
        // The same, for the bike's pairing removed.
        "ebike unpaired; reader stopped",
        "service stopping",
        // The log's own gap, as a count.
        "log lines lost while the file could not be written (lost=\$lost)",
        "service start abandoned: Nearby devices not granted",
        "scan wake ignored: app not running, service start refused (\$name)",
        "scan wake ignored: Bluetooth permission revoked since the scan started - re-grant \$permission to restore the radar link",
        "eBike status: connect attempt",
        "eBike status: service discovery failed",
        "eBike status: service discovery not answered in \${SERVICES_DISCOVERY_BOUND_MS}ms",
        "eBike status: status characteristic not found",
        "eBike status: CCCD subscribe failed",
        "eBike status: subscribed; streaming",
    )

    private val sources: Map<String, String> by lazy { writers.associate { it.file to RepoFiles.mainSource(it.file).readText() } }

    private fun source(w: Writer): String = sources.getValue(w.file)

    private fun literals(w: Writer): List<String> = w.literal.findAll(source(w)).map { it.groupValues[1] }.toList()

    private val literalsByWriter: Map<String, List<String>> by lazy { writers.associate { it.file to literals(it) } }

    @Test
    fun everyFileThatReachesTheJournalIsListed() {
        // The writer list is what "every writer" rests on. A file that opens
        // the journal itself, or takes a `journal` or `log` lambda the service
        // can hand it through, is either a listed writer or a reader; anything
        // else is a writer nobody scans. Exact equality, so the walk cannot
        // decay to finding only the journal's own class.
        val root = checkNotNull(RepoFiles.mainSource("BikeRadarService.kt").parentFile)
        val reaching = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { Regex("""LinkEventJournal\(|linkJournal|\b(journal|log):\s*\(?\(String\) -> Unit""").containsMatchIn(it.readText()) }
            .map { it.name }
            .toSet()
        assertEquals(writers.map { it.file }.toSet() + readers, reaching)

        // Inside the service every mention is the field, a literal call, a
        // forwarder, or a hand-off by reference to a writer named above; a
        // hand-off to anything else is a new writer. Which constructor each
        // hand-off sits in is not pinned, only how many there are.
        val service = writers.single { it.file == "BikeRadarService.kt" }
        val lines = source(service).lines().filter { "linkJournal" in it }
        val handoffs = lines.count { it.trim() == "journal = linkJournal::log," }
        assertEquals("the service hands its journal by reference to exactly `handedByReference`", handedByReference.size, handoffs)
        assertTrue(handedByReference.all { h -> writers.any { it.file == h } })
        for (w in writers) {
            for ((forwarder, fed) in w.forwarders) {
                assertEquals("`$forwarder` feeds one writer, $fed; a second is a new writer", 1, source(w).lines().count { forwarder in it })
                assertTrue(writers.any { it.file == fed })
            }
        }
        val unclassified = lines.filter { line ->
            val t = line.trim()
            !t.startsWith("private val linkJournal = LinkEventJournal(") &&
                t != "journal = linkJournal::log," &&
                service.forwarders.keys.none { it in t } &&
                !Regex(service.calls.pattern + """"[^"]*"\)""").containsMatchIn(t)
        }
        assertEquals("service lines using the journal in a shape this test cannot classify", emptyList<String>(), unclassified)
    }

    @Test
    fun everyWriterIsSeenWritingSomething() {
        // Anti-vacuity, per file. A renamed method empties one writer's list,
        // and every comparison below is satisfied by an empty list, so the
        // check would go quiet at the moment it stopped seeing.
        for ((file, found) in literalsByWriter) {
            assertTrue("the journal scan found nothing in $file", found.isNotEmpty())
        }
    }

    @Test
    fun everyJournalCallIsOneThisTestCanSee() {
        // A call whose first argument is not a plain string literal, one built
        // from a val or a conditional, is invisible to the literal regex, so
        // the classification below would pass while the new line went
        // undisclosed. Forwarders are excluded by exact text.
        for (w in writers) {
            val src = source(w)
            val calls = w.calls.findAll(src).count()
            val forwarded = w.forwarders.keys.sumOf { src.split(it).size - 1 }
            assertEquals(
                "a journal call in ${w.file} does not take a plain string literal, " +
                    "so the disclosure check cannot see what it writes",
                calls - forwarded,
                literals(w).size,
            )
        }
    }

    @Test
    fun everyJournalLineIsEitherMachineryOrADeclaredEvent() {
        // The classification. Failing here is the moment an author decides
        // which list a new line belongs to.
        val events = declared.map { it.literal }.toSet()
        for ((file, found) in literalsByWriter) {
            for (literal in found) {
                assertTrue(
                    "$file writes \"$literal\" to the journal, which is neither in `machinery` nor a " +
                        "declared event: add it to one, and if it is an event, the words each " +
                        "locale's disclosure carries for it",
                    literal in machinery || literal in events,
                )
            }
        }
    }

    @Test
    fun theReportTemplatesAreExactlyTheLinesTheWritersWrite() {
        // The public report prints a journal line only if it matches one of
        // these, with each name slot shown as a role, so a new line is left out
        // of the report until its template says which of its holes is a name.
        val templates = ReportJournal.TEMPLATES.map { it.literal }
        assertEquals("a template is listed twice", templates.size, templates.toSet().size)
        assertEquals(literalsByWriter.values.flatten().toSet(), templates.toSet())
    }

    @Test
    fun theReportKnowsThePermissionTitleInEveryShippedLocale() {
        // The scan receiver writes the Nearby devices title in the app's
        // language, and the report prints that line only with one of these.
        val parser = app.resources.getXml(R.xml.locales_config)
        val locales = mutableListOf<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                locales += parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
            }
        }
        val titles = locales.map { tag ->
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            app.createConfigurationContext(config).getString(R.string.permission_nearby_title)
        }
        assertEquals(titles.toSet(), ReportJournal.NEARBY_PERMISSION_TITLES.toSet())
        assertEquals(titles.size, ReportJournal.NEARBY_PERMISSION_TITLES.size)
    }

    @Test
    fun everyJournalLiteralIsTheWholeArgument() {
        // A value appended after the literal would reach the journal, and the
        // report, without a template slot. The literal closes the call.
        for (w in writers) {
            val closed = Regex(w.literal.pattern + """\s*,?\s*\)""").findAll(source(w)).count()
            assertEquals("a journal call in ${w.file} appends something after its literal", literals(w).size, closed)
        }
    }

    @Test
    fun theCoordinatorWritesOnlyDeclaredEvents() {
        // The coordinator writes nothing but rider-facing events: a machinery
        // line appearing there is an event in disguise.
        val coordinator = writers.single { it.file == "RadarLinkCoordinator.kt" }
        val events = declared.map { it.literal }.toSet()
        assertEquals(emptyList<String>(), literals(coordinator).filter { it !in events })
    }

    @Test
    fun everyDeclaredEventAndMachineryLineIsStillWritten() {
        // Both lists are exact text, so they rot when a line is reworded: the
        // old entry sits satisfied by nothing while the new wording fails
        // classification. Both halves fail loudly rather than one silently.
        val written = literalsByWriter.values.flatten().toSet()
        val stale = (machinery + declared.map { it.literal }) - written
        assertTrue("entries no writer writes any more: $stale", stale.isEmpty())
    }

    @Test
    fun theEnglishDisclosureCarriesTheMachineryClass() {
        // The sentence that covers every `machinery` line at once, and the
        // antecedent that gives "of the same kind" its scope: every device
        // class a machinery line names, and the data each line carries.
        // Narrowed in any locale, lines would go undisclosed with nothing
        // else red.
        val body = app.getString(R.string.settings_privacy_on_phone_linklog)
        for (phrase in listOf("plus app events of the same kind", "a ride being saved or why it was not", "radar", "dashcam", "eBike", "service", "device names", "times", "what happened")) {
            assertTrue("the connection-log disclosure does not mention $phrase: $body", body.contains(phrase))
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun theSpanishDisclosureCarriesTheMachineryClassToo() {
        val body = app.getString(R.string.settings_privacy_on_phone_linklog)
        for (phrase in listOf("además de eventos de la app del mismo tipo", "cuando se guarda una ruta o el motivo por el que no se guarda", "radar", "cámara delantera", "eBike", "servicio", "nombres de dispositivo", "horas", "qué ocurrió")) {
            assertTrue("la copia del registro de conexiones no menciona $phrase: $body", body.contains(phrase))
        }
    }

    @Test
    @Config(qualifiers = "+pl")
    fun thePolishDisclosureCarriesTheMachineryClassToo() {
        val body = app.getString(R.string.settings_privacy_on_phone_linklog)
        for (phrase in listOf("a także podobne zdarzenia", "zapisanie przejazdu lub powód, dla którego go nie zapisano", "radaru", "kamery", "eBike", "usługi aplikacji", "nazwy urządzeń", "czas", "rodzaj zdarzenia")) {
            assertTrue("polski opis dziennika połączeń nie wspomina: $phrase: $body", body.contains(phrase))
        }
    }

    /** The Polish words for each declared event's English phrase. */
    private val polish = mapOf(
        "drop alert" to "sygnał utraty połączenia",
        "ride is over" to "zakończenie jazdy",
        "walk-away alarm" to "alarmu oddalenia się",
        "the radar tail light or the dashcam light being set or changed" to "ustawienie lub zmiana tylnego światła albo światła kamery",
    )

    @Test
    @Config(qualifiers = "+pl")
    fun thePolishDisclosureCarriesThemToo() {
        val body = app.getString(R.string.settings_privacy_on_phone_linklog)
        for (en in declared.map { it.en }.distinct()) {
            val phrase = polish[en]
            assertTrue("no Polish words for the event phrase \"$en\": add them to `polish`", phrase != null)
            assertTrue("polski opis dziennika połączeń nie wspomina: $phrase: $body", body.contains(checkNotNull(phrase)))
        }
    }

    @Test
    fun noMachineryLineSpeaksOfTheRider() {
        // The classification is the author's call, but a line about the rider
        // or a cue is an event whatever list it was put in.
        val riderFacing = Regex("""\b(rider|alert|alarm|snooze|snoozed|dismiss|dismissed|you|your)\b""", RegexOption.IGNORE_CASE)
        assertEquals(emptyList<String>(), machinery.filter { riderFacing.containsMatchIn(it) })
    }

    @Test
    fun theReadersNeverWrite() {
        // A reader is exempt from the scan by name, so a `.log(` added to one
        // would be classified by nobody.
        for (r in readers) {
            val src = RepoFiles.mainSource("ui/$r").readText()
            assertEquals("$r writes to the journal and is listed as a reader", 0, Regex("""\.log\(""").findAll(src).count())
        }
    }

    @Test
    fun theEnglishDisclosureCarriesEveryDeclaredEventsWords() {
        val body = app.getString(R.string.settings_privacy_on_phone_linklog)
        for (phrase in declared.map { it.en }.distinct()) {
            assertTrue("the connection-log disclosure does not mention $phrase: $body", body.contains(phrase))
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun theSpanishDisclosureCarriesThemToo() {
        // Its own test rather than a loop over locales, because the failure
        // this guards is one locale saying something NARROWER than its sibling,
        // and `privacy-disclosure-check.sh` does not look for these phrases.
        val body = app.getString(R.string.settings_privacy_on_phone_linklog)
        for (phrase in declared.map { it.es }.distinct()) {
            assertTrue("la copia del registro de conexiones no menciona $phrase: $body", body.contains(phrase))
        }
    }
}
