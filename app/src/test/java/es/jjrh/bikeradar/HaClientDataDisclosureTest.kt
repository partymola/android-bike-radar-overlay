// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.content.Context
import android.content.res.Configuration
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.RepoFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale

/**
 * Guards the [DataDisclosure] anchor against drift. The anchor is the single
 * source of truth the privacy disclosures key off (see
 * `scripts/privacy-disclosure-check.sh` and the Settings → Privacy screen).
 *
 * The completeness test reads [HaClient]'s source and fails if it publishes a
 * namespaced data topic whose family is not registered in the anchor - so a
 * new `publishMqtt("$NS/$slug/foo", ...)` cannot ship until `foo` is added
 * to [DataDisclosure.outbound], which in turn forces a Privacy-screen update
 * (enforced by `scripts/privacy-disclosure-check.sh`). This test runs in
 * `testDebugUnitTest`, so CI catches the drift. Robolectric for the JSON the
 * device-block and close-pass tests read, and for each locale's strings.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class HaClientDataDisclosureTest {

    @Test
    fun everyOutboundTopicFamilyIsRegisteredInTheAnchor() {
        val source = readMainSource("HaClient.kt")
        // Whole "$NS/..." literals, in either interpolation form - the brace
        // form is already used elsewhere in that file for entity ids, so a
        // topic written that way must not slip past. A concatenated topic
        // ("$NS/" + seg) still would; the non-empty assertion below catches
        // only total silence, not that case.
        val families = Regex("\"\\\$\\{?NS\\}?/[^\"]*\"")
            .findAll(source)
            .map { it.value.trim('"') }
            // Only ever emptied, by cleanupStaleDiscoveryTopics.
            .filter { it != "\$NS/\$s/ride_summary" }
            .map { normaliseFamily(it) }
            .filter { it.isNotEmpty() && it != "_probe" }
            .toSet()

        assertTrue(
            "found no namespaced topic literals in HaClient - the scan pattern no longer " +
                "matches how topics are written, so this guard is passing vacuously",
            families.isNotEmpty(),
        )

        val registered = DataDisclosure.outbound.map { it.topicFamily }.toSet()
        val undisclosed = families - registered
        assertTrue(
            "HaClient publishes outbound topic families absent from DataDisclosure.outbound: " +
                "$undisclosed. Register each in the anchor AND disclose it in SettingsPrivacy.kt.",
            undisclosed.isEmpty(),
        )
    }

    @Test
    fun theDeviceBlockCarriesOnlyTheFieldsItDiscloses() {
        // Every discovery config carries this block, so a field added to it
        // reaches Home Assistant with no topic of its own for the scan above.
        val client = HaClient(baseUrl = "https://h.example", token = "tok")
        val payloads = listOf(
            client.buildClosePassDiscoveryPayload("tail_unit_8", "Tail Unit 8"),
            client.buildRideFinalDiscoveryPayload("tail_unit_8", "Tail Unit 8"),
            client.buildEBikeLockDiscoveryPayload(),
            client.buildEBikeBatteryDiscoveryPayload(),
        ) +
            client.buildRideSummaryDiscoveryPayloads("tail_unit_8", "Tail Unit 8").map { it.second }
        for (payload in payloads) {
            assertEquals(
                setOf("identifiers", "name", "via_device"),
                payload.getJSONObject("device").keys().asSequence().toSet(),
            )
        }
    }

    @Test
    fun theClosePassEventCarriesOnlyTheFieldsItDiscloses() = runTest {
        // A key added to the event rides a topic the scan above already
        // accepts, so the payloads the pipeline itself publishes are read:
        // a car passing very close on the right, a truck grazing on the left.
        val payloads = closePassPayloads(VehicleSize.CAR, lateralPos = 0.25f) +
            closePassPayloads(VehicleSize.TRUCK, lateralPos = -0.1f)
        assertEquals("each pass publishes the event and its retained copy", 4, payloads.size)
        assertEquals(setOf("very_close", "grazing"), payloads.map { it.getString("severity") }.toSet())
        assertEquals(setOf("CAR", "TRUCK"), payloads.map { it.getString("vehicle_size") }.toSet())
        assertEquals(setOf("right", "left"), payloads.map { it.getString("side") }.toSet())
        for (payload in payloads) {
            assertEquals(
                "The close-pass event's keys changed. Add each new key to CLOSE_PASS_DISCLOSURE " +
                    "with the phrase naming it in each locale's close-pass bullet " +
                    "(settings_privacy_to_ha_publish), and to that bullet in every locale.",
                CLOSE_PASS_DISCLOSURE.keys + "event_type",
                payload.keys().asSequence().toSet(),
            )
        }
    }

    @Test
    fun eachLocalesClosePassBulletNamesEveryKeyOfTheEvent() {
        val app: Context = ApplicationProvider.getApplicationContext()
        val bullets = mutableSetOf<String>()
        for ((tag, lead) in listOf("en" to "close-pass log", "es" to "registro de adelantamientos ajustados", "pl" to "dziennik bliskich wyprzedzeń")) {
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val paragraph = app.createConfigurationContext(config).resources.getString(R.string.settings_privacy_to_ha_publish)
            val bullet = paragraph.lines().filter { it.contains(lead) }
            assertEquals("the $tag Home Assistant paragraph has one line with '$lead': $bullet", 1, bullet.size)
            bullets += bullet.single()
            for ((key, phrases) in CLOSE_PASS_DISCLOSURE) {
                for (phrase in phrases.map { it.of(tag) }) {
                    assertTrue(
                        "The $tag close-pass bullet (settings_privacy_to_ha_publish) no longer says '$phrase', " +
                            "which discloses the event key $key. Name it in that bullet, or update CLOSE_PASS_DISCLOSURE.",
                        bullet.single().contains(phrase),
                    )
                }
            }
        }
        assertEquals("each locale resolved its own text", 3, bullets.size)
    }

    @Test
    fun eachLocalesHomeAssistantParagraphNamesTheLockStateItsTimeAndWhatItCannotTellApart() {
        // The privacy check reads the anchor's keyword in English only.
        val app: Context = ApplicationProvider.getApplicationContext()
        // Lead, the two states it cannot tell apart, and the time sent with it.
        val said = mapOf(
            "en" to listOf("your eBike's lock state", "locked or switched off", "the time the phone heard it"),
            "es" to listOf("el estado de bloqueo de tu eBike", "bloqueada o apagada", "la hora a la que lo detectó"),
            "pl" to listOf("stan blokady roweru", "zablokowany lub wyłączony", "godziną, o której odczytał go telefon"),
        )
        for ((tag, phrases) in said) {
            val (lead, states, time) = phrases
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val paragraph = app.createConfigurationContext(config).resources.getString(R.string.settings_privacy_to_ha_publish)
            val bullet = paragraph.lines().filter { it.contains(lead) }
            assertEquals("the $tag Home Assistant paragraph has one line with '$lead': $bullet", 1, bullet.size)
            assertTrue("the $tag lock-state bullet must say '$states'", bullet.single().contains(states))
            assertTrue("the $tag lock-state bullet must say '$time'", bullet.single().contains(time))
        }
    }

    @Test
    fun eachLocalesHomeAssistantParagraphNamesTheDriveBatteryAndThePause() {
        // The privacy check reads the anchor's keyword in English only.
        val app: Context = ApplicationProvider.getApplicationContext()
        val said = mapOf(
            "en" to ("your eBike's drive battery level" to "while alerts are paused"),
            "es" to ("el nivel de batería de tu eBike" to "mientras las alertas están en pausa"),
            "pl" to ("poziom baterii roweru" to "gdy alerty są wstrzymane"),
        )
        for ((tag, phrases) in said) {
            val (lead, pause) = phrases
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val paragraph = app.createConfigurationContext(config).resources.getString(R.string.settings_privacy_to_ha_publish)
            val bullet = paragraph.lines().filter { it.contains(lead) }
            assertEquals("the $tag Home Assistant paragraph has one line with '$lead': $bullet", 1, bullet.size)
            assertTrue("the $tag drive battery bullet must say '$pause'", bullet.single().contains(pause))
        }
    }

    @Test
    fun eachLocalesHomeAssistantParagraphNamesEachFinishedRideWhatIsCutShortAndWhatIsNeverSent() {
        // The privacy check reads the anchor's keyword in English only.
        val said = mapOf(
            "en" to listOf("each finished ride", "whether the app stopped before the ride ended", "No ride from before you set up HA is sent", "it can now and then arrive twice"),
            "es" to listOf("cada ruta terminada", "si la app se detuvo antes de terminar la ruta", "Nunca se envía una ruta de antes de configurar HA", "alguna vez puede llegar dos veces"),
            "pl" to listOf("każdy zakończony przejazd", "czy aplikacja zatrzymała się przed końcem przejazdu", "Przejazdy sprzed skonfigurowania HA nigdy nie są wysyłane", "czasem może dotrzeć dwukrotnie"),
        )
        for ((tag, phrases) in said) {
            val (lead, partial, before, twice) = phrases
            val bullet = haParagraph(tag).lines().filter { it.contains(lead) }
            assertEquals("the $tag Home Assistant paragraph has one line with '$lead': $bullet", 1, bullet.size)
            assertTrue("the $tag finished-ride bullet must say '$partial'", bullet.single().contains(partial))
            assertTrue("the $tag finished-ride bullet must say '$before'", bullet.single().contains(before))
            assertTrue("the $tag finished-ride bullet must say '$twice'", bullet.single().contains(twice))
        }
    }

    @Test
    fun eachLocalesRideHistoryParagraphNamesTheRadarAndTheRidesHomeAssistantGets() {
        val app: Context = ApplicationProvider.getApplicationContext()
        val said = mapOf(
            "en" to listOf(
                "which radar recorded each ride",
                "each ride's main figures go there",
                "without its urgent warnings or radar disconnects",
                "not in your Android backup or the phone-to-phone transfer either",
            ),
            "es" to listOf(
                "qué radar registró cada ruta",
                "las cifras principales de cada ruta",
                "sin los avisos urgentes ni las desconexiones del radar",
                "que se envían a Home Assistant si lo configuras",
                "tampoco está en tu copia de seguridad de Android ni en la transferencia directa entre teléfonos",
            ),
            "pl" to listOf(
                "radar, który zarejestrował każdy przejazd",
                "trafiają do niego główne dane każdego przejazdu",
                "bez pilnych ostrzeżeń i rozłączeń radaru",
                "nie trafia do kopii zapasowej Androida ani do transferu między telefonami",
            ),
        )
        for ((tag, phrases) in said) {
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val paragraph = app.createConfigurationContext(config).resources.getString(R.string.settings_privacy_on_phone_rides)
            for (phrase in phrases) {
                assertTrue("the $tag ride-history paragraph must say '$phrase'", paragraph.contains(phrase))
            }
            val empty = app.createConfigurationContext(config).resources.getString(R.string.ride_history_empty_body)
            assertTrue("the $tag empty history must name Home Assistant: $empty", empty.contains("Home Assistant"))
        }
    }

    private fun haParagraph(tag: String): String {
        val app: Context = ApplicationProvider.getApplicationContext()
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return app.createConfigurationContext(config).resources.getString(R.string.settings_privacy_to_ha_publish)
    }

    @Test
    fun eachClosePassKeyHasItsOwnPhrases() {
        // An empty list would pass the bullet test above for any wording, and a
        // phrase shared by two keys lets one stand in for the other.
        for ((key, phrases) in CLOSE_PASS_DISCLOSURE) {
            assertTrue("CLOSE_PASS_DISCLOSURE has no phrase for $key", phrases.isNotEmpty())
        }
        for (tag in listOf("en", "es", "pl")) {
            val all = CLOSE_PASS_DISCLOSURE.values.flatten().map { it.of(tag) }
            assertEquals("a $tag phrase in CLOSE_PASS_DISCLOSURE names two keys: $all", all.size, all.toSet().size)
        }
    }

    @Test
    fun anchorEntriesAreWellFormedAndUnique() {
        val outbound = DataDisclosure.outbound
        assertTrue("anchor must not be empty", outbound.isNotEmpty())
        outbound.forEach {
            assertTrue("blank topicFamily in $it", it.topicFamily.isNotBlank())
            assertTrue("blank category in $it", it.category.isNotBlank())
            assertTrue("blank disclosureKeyword in $it", it.disclosureKeyword.isNotBlank())
        }
        val families = outbound.map { it.topicFamily }
        assertEquals("duplicate topicFamily in anchor", families.size, families.toSet().size)
    }

    /** The close-pass payloads the real pipeline publishes for one pass of a
     *  vehicle closing at 8 m/s and drawing level [lateralPos] across. */
    private fun TestScope.closePassPayloads(size: VehicleSize, lateralPos: Float): List<JSONObject> {
        val context: Context = ApplicationProvider.getApplicationContext()
        val prefs = Prefs(context)
        val beeper = AlertBeeper(audioManager = context.getSystemService(AudioManager::class.java), onCue = {})
        val ha = RecordingHaClient()
        val stats = RideStatsAccumulator()
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        RadarStateBus.clear()
        prefs.closePassLoggingEnabled = true
        try {
            val pipeline = OverlayPipeline(
                prefs = prefs,
                ha = { ha },
                beeper = beeper,
                overlayHost = object : OverlayHost {
                    override fun createView() = RadarOverlayView(context)
                    override fun canDrawOverlays() = false
                    override fun setRangeOnly(rangeOnly: Boolean) {}
                    override fun attach(view: RadarOverlayView): Throwable? = null
                    override fun detach(view: RadarOverlayView) {}
                    override fun appliedWidthDpAndAlpha(): Pair<Int, Float>? = null
                    override fun onConfigurationChanged() {}
                },
                phoneBattery = object : PhoneBatterySource {
                    override fun readSnapshot(): PhoneBatteryReading? = null
                },
                rideStats = { stats },
                overlayPrefsSnapshot = { prefs.snapshot() },
                ebike = EBikeSnapshotCoordinator(clock = { 0L }, clog = {}, publishRideEdge = { _, _ -> }, nowIso = { "" }),
                currentRadarMac = { "AA:BB:CC:00:00:01" },
                macToSlug = { mapOf("AA:BB:CC:00:00:01" to "testradar") },
                clog = {},
                ioDispatcher = Dispatchers.Unconfined,
            )
            val job = pipeline.attach(this, "TestRadar")
            runCurrent()
            val base = System.currentTimeMillis()
            for ((i, distanceM) in listOf(20, 14, 3, 2).withIndex()) {
                val car = Vehicle(id = 7, distanceM = distanceM, speedMs = -8f, size = size, lateralPos = lateralPos, rangeXmRaw = lateralPos * 3f)
                RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = base + i * 100L, vehicles = listOf(car), bikeSpeedMs = 5f))
                runCurrent()
            }
            RadarStateBus.publish(RadarState(source = DataSource.V2, timestamp = base + 500L, vehicles = emptyList(), bikeSpeedMs = 5f))
            runCurrent()
            job.cancel()
            runCurrent()
        } finally {
            prefs.closePassLoggingEnabled = false
            RadarStateBus.clear()
            ClosePassStateBus.reset()
            beeper.release()
            Dispatchers.resetMain()
        }
        return ha.sends.toList()
            .filter { it.first == "bikeradar/testradar/close_pass" || it.first == "bikeradar/testradar/close_pass/last" }
            .map { JSONObject(it.second) }
    }

    /** Reduce a topic literal to its anchor family: drop the `$NS/` prefix, a
     *  trailing `/last`, any `$slug` segment, and flatten remaining `/` to `_`. */
    private fun normaliseFamily(topic: String): String = topic.removePrefix("\$NS/")
        .removeSuffix("/last")
        .replace("\${slug}/", "")
        .replace("\$slug/", "")
        .replace("\${slug}", "")
        .replace("\$slug", "")
        .replace("/", "_")

    private fun readMainSource(fileName: String): String = RepoFiles.mainSource(fileName).readText()

    /** A phrase as each locale's close-pass bullet says it. */
    private class Said(val en: String, val es: String, val pl: String) {
        fun of(tag: String) = when (tag) {
            "es" -> es
            "pl" -> pl
            else -> en
        }
    }

    private companion object {
        /** Each key of the close-pass event but `event_type`, with the phrases
         *  naming it in the close-pass bullet of each locale's
         *  settings_privacy_to_ha_publish. */
        val CLOSE_PASS_DISCLOSURE: Map<String, List<Said>> = mapOf(
            "ts" to listOf(Said("the time", "la hora", "czas")),
            "rider_speed_kmh" to listOf(Said("your speed", "tu velocidad", "Twoja prędkość")),
            "vehicle_size" to listOf(Said("size", "tamaño del vehículo", "wielkość pojazdu")),
            "side" to listOf(Said("side", "el lado", "strona")),
            "min_range_x_m" to listOf(Said("clearance", "distancia lateral", "odstęp")),
            "range_y_at_min_m" to listOf(Said("distance behind", "distancia por detrás", "odległość z tyłu")),
            "closing_speed_kmh" to listOf(Said("closing speed", "velocidad de aproximación", "prędkość zbliżania")),
            "threshold_m" to listOf(Said("threshold", "umbral", "próg")),
            "severity" to listOf(Said("very close", "muy ajustado", "bardzo blisko"), Said("grazing", "casi un roce", "o włos")),
        )
    }
}
