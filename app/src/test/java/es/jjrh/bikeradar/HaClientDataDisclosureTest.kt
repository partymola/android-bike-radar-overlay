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
 * `scripts/privacy-disclosure-check.sh` and the Settings → About → Privacy screen).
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
        // Lead, the two states it cannot tell apart, the time sent with it, and
        // that new credentials get it again.
        val said = mapOf(
            "en" to listOf("your eBike's lock state", "locked or switched off", "the time the phone heard it", "The last state heard is sent again when you save a new HA URL or token: at once, or, with scanning stopped, when it next starts"),
            "es" to listOf("el estado de bloqueo de tu eBike", "bloqueada o apagada", "la hora a la que lo detectó", "El último estado detectado se vuelve a enviar si guardas una URL o un token nuevos de HA: enseguida o, si la búsqueda está detenida, cuando vuelva a iniciarse"),
            "pl" to listOf("stan blokady roweru", "zablokowany lub wyłączony", "godziną, o której odczytał go telefon", "Ostatni odczytany stan jest wysyłany ponownie po zapisaniu nowego adresu URL lub tokenu HA: od razu, a gdy skanowanie jest zatrzymane, po jego ponownym uruchomieniu"),
        )
        for ((tag, phrases) in said) {
            val (lead, states, time, again) = phrases
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            val paragraph = app.createConfigurationContext(config).resources.getString(R.string.settings_privacy_to_ha_publish)
            val bullet = paragraph.lines().filter { it.contains(lead) }
            assertEquals("the $tag Home Assistant paragraph has one line with '$lead': $bullet", 1, bullet.size)
            assertTrue("the $tag lock-state bullet must say '$states'", bullet.single().contains(states))
            assertTrue("the $tag lock-state bullet must say '$time'", bullet.single().contains(time))
            assertTrue("the $tag lock-state bullet must say '$again'", bullet.single().contains(again))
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
            "en" to listOf("each finished ride", "whether the app stopped with the radar still connected", "No ride already in the ride history when you set up HA is sent", "it can now and then arrive twice", "If you later change the HA URL, the new server gets any rides that could not be sent to the old one"),
            "es" to listOf("cada ruta terminada", "si la app se detuvo con el radar aún conectado", "No se envía ninguna ruta que ya esté en el historial cuando configuras HA", "alguna vez puede llegar dos veces", "Si más tarde cambias la URL de HA, el servidor nuevo recibe las rutas que no se hayan podido enviar al anterior"),
            "pl" to listOf("każdy zakończony przejazd", "czy aplikacja zatrzymała się, gdy radar był nadal połączony", "Przejazdy, które są już w historii w chwili skonfigurowania HA, nie są wysyłane", "czasem może dotrzeć dwukrotnie", "Jeśli później zmienisz adres URL HA, przejazdy, których nie udało się wysłać na poprzedni serwer, trafią do nowego"),
        )
        for ((tag, phrases) in said) {
            val (lead, partial, before, twice, moved) = phrases
            val bullet = haParagraph(tag).lines().filter { it.contains(lead) }
            assertEquals("the $tag Home Assistant paragraph has one line with '$lead': $bullet", 1, bullet.size)
            assertTrue("the $tag finished-ride bullet must say '$partial'", bullet.single().contains(partial))
            assertTrue("the $tag finished-ride bullet must say '$before'", bullet.single().contains(before))
            assertTrue("the $tag finished-ride bullet must say '$twice'", bullet.single().contains(twice))
            assertTrue("the $tag finished-ride bullet must say '$moved'", bullet.single().contains(moved))
        }
    }

    @Test
    fun eachLocalesFinishedRideBulletSaysWhenItGoesAndWhichRideWaitsForTheNextStart() {
        val said = mapOf(
            "en" to listOf(
                "each finished ride, once the radar has been off for the time you set (3 to 15\u00a0min) and then the phone has been awake for a minute",
                "A ride not yet sent when the app stops, for example when you tap \"Stop scanning\", goes out when the app next starts.",
            ),
            "es" to listOf(
                "cada ruta terminada, cuando el radar lleva apagado el tiempo que elijas (de 3 a 15\u00a0min) y después el teléfono lleva un minuto activo",
                "Una ruta aún sin enviar cuando la app se detiene, por ejemplo al tocar «Detener la búsqueda», se envía cuando la app vuelve a iniciarse.",
            ),
            "pl" to listOf(
                "każdy zakończony przejazd, gdy radar jest wyłączony przez ustawiony czas (od 3 do 15\u00a0min), a potem telefon przez minutę pozostaje aktywny",
                "Przejazd jeszcze niewysłany w chwili zatrzymania aplikacji, na przykład przyciskiem „Zatrzymaj skanowanie”, jest wysyłany przy następnym uruchomieniu aplikacji.",
            ),
        )
        for ((tag, phrases) in said) {
            for (phrase in phrases) assertTrue("$tag must say '$phrase'", haParagraph(tag).contains(phrase))
        }
    }

    @Test
    fun eachLocalesFinishedRideBulletNamesEveryKeyOfTheEvent() {
        val ride = RideHistoryRecord(
            startedAtMs = 700_000_000_000L, endedAtMs = 700_001_800_000L, overtakes = 12, closePasses = 5, grazingPasses = 2,
            hgvClosePasses = 1, peakClosingKmh = 41, closingSpeedP90Kmh = 35, distanceKm = 6.5f,
            exposureSeconds = 420L, alertsPerKm = 0.5f, tightestPassClearanceM = 0.75f, tightestPassClosingKmh = 38,
            // The restart mark, urgent warnings and radar drops are the screen's,
            // and the event does not carry them.
            partial = false, closePassesCounted = true, vehiclesPassed = 3, restarted = true,
            urgentWarnings = listOf(UrgentWarningEntry(atMs = 700_000_600_000L, slowPath = true, distanceBehindM = 9, closingKmh = 40, riderKmh = 12, onCall = false)),
            urgentWarningRuns = 1, radarDrops = 2, longestRadarDropMs = 4_000L, radarSlug = "tail_unit_8",
        )
        val event = HaClient(baseUrl = "https://h.example", token = "tok").buildRideFinalEvent(ride)
        assertEquals(
            "The ride_final event's keys changed. Add each new key to RIDE_FINAL_DISCLOSURE with the phrase naming it " +
                "in each locale's finished-ride bullet (settings_privacy_to_ha_publish), and to that bullet in every locale.",
            RIDE_FINAL_DISCLOSURE.keys + "event_type",
            event.keys().asSequence().toSet(),
        )
        assertEquals(
            "The keys under tightest_pass changed. Name each new one in every locale's finished-ride bullet " +
                "(settings_privacy_to_ha_publish) and in the README's list of attributes.",
            setOf("clearance_m", "closing_kmh"),
            event.getJSONObject("tightest_pass").keys().asSequence().toSet(),
        )
        for ((tag, lead) in listOf("en" to "each finished ride", "es" to "cada ruta terminada", "pl" to "każdy zakończony przejazd")) {
            val bullet = haParagraph(tag).lines().single { it.contains(lead) }
            for ((key, said) in RIDE_FINAL_DISCLOSURE) {
                assertTrue("the $tag finished-ride bullet no longer says '${said.of(tag)}', which discloses $key", bullet.contains(said.of(tag)))
            }
        }
    }

    @Test
    fun eachLocalesEBikeLinesNameTheRideDistance() {
        // On setup's eBike step and the eBike screen, outside the Privacy
        // screen, so the privacy check does not read them.
        val phone = Said("Your bike's speed sets the ride distance", "La distancia de la ruta se calcula con la velocidad de tu bici", "Z prędkości roweru liczony jest dystans przejazdu")
        val homeAssistant = Said("including the ride distance", "incluida la distancia", "w tym dystans")
        for (tag in listOf("en", "es", "pl")) {
            for (id in listOf(R.string.onboarding_ebike_bullet_phone, R.string.settings_ebike_collected_item_phone)) {
                assertTrue("$tag: ${textIn(tag, id)}", textIn(tag, id).contains(phone.of(tag)))
            }
            for (id in listOf(R.string.onboarding_ebike_bullet_ha, R.string.settings_ebike_collected_item_ha)) {
                assertTrue("$tag: ${textIn(tag, id)}", textIn(tag, id).contains(homeAssistant.of(tag)))
            }
        }
    }

    @Test
    fun eachLocaleSaysWhereSentDistanceComesFromAndWhatTheBondListAndACrashReportHold() {
        val said = mapOf(
            R.string.settings_privacy_to_ha_publish to Said(
                "The ride distance, here and in the summary, comes from your eBike's speed when the app has it",
                "La distancia recorrida, aquí y en el resumen, sale de la velocidad de tu eBike cuando la app la recibe",
                "Dystans przejazdu, tutaj i w podsumowaniu, jest liczony z prędkości eBike, gdy aplikacja ją odbiera",
            ),
            R.string.settings_privacy_bluetooth_body to Said(
                "for a problem report, to say whether your dashcam is paired and to keep your devices' names out of it",
                "en un informe de problemas, para indicar si la cámara está emparejada y para que no aparezcan los nombres de tus dispositivos",
                "podawał, czy kamera jest sparowana, i nie zawierał nazw Twoich urządzeń",
            ),
            R.string.settings_privacy_on_phone_crashes to Said(
                "Its error message can include your Home Assistant address",
                "Su mensaje de error puede incluir la dirección de tu Home Assistant",
                "Komunikat błędu może zawierać adres Twojego Home Assistant",
            ),
        )
        for (tag in listOf("en", "es", "pl")) {
            for ((id, phrase) in said) assertTrue("$tag must say '${phrase.of(tag)}'", textIn(tag, id).contains(phrase.of(tag)))
        }
    }

    @Test
    fun eachLocalesRideHistoryParagraphNamesTheRadarAndTheRidesHomeAssistantGets() {
        val app: Context = ApplicationProvider.getApplicationContext()
        val said = mapOf(
            "en" to listOf(
                "which radar recorded each ride",
                "whether the app stopped with the radar still connected or restarted during the ride",
                "each ride's main figures go there",
                "without its urgent warnings or radar disconnects",
                "Neither the history nor that note is in your Android backup or the phone-to-phone transfer",
                "The distance comes from your eBike's speed when the app has it",
                "With a radar that reports distance only, there is no ride distance without eBike data",
            ),
            "es" to listOf(
                "qué radar registró cada ruta",
                "si la app se detuvo con el radar aún conectado o se reinició durante la ruta",
                "las cifras principales de cada ruta",
                "sin los avisos urgentes ni las desconexiones del radar",
                "que se envían a Home Assistant si lo configuras",
                "Ni el historial ni esa nota están en tu copia de seguridad de Android ni en la transferencia directa entre teléfonos",
                "La distancia sale de la velocidad de tu eBike cuando la app la recibe",
                "sin los datos de la eBike no hay distancia de la ruta",
            ),
            "pl" to listOf(
                "który radar zarejestrował każdy przejazd",
                "czy aplikacja zatrzymała się, gdy radar był nadal połączony, lub uruchomiła się ponownie w trakcie przejazdu",
                "trafiają do niego główne dane każdego przejazdu",
                "bez pilnych ostrzeżeń i rozłączeń radaru",
                "Ani historia, ani ta informacja nie trafiają do kopii zapasowej Androida ani do transferu między telefonami",
                "Dystans jest liczony z prędkości eBike, gdy aplikacja ją odbiera",
                "dystans przejazdu nie jest dostępny bez danych eBike",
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

    private fun textIn(tag: String, id: Int): String {
        val app: Context = ApplicationProvider.getApplicationContext()
        val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return app.createConfigurationContext(config).resources.getString(id)
    }

    private fun haParagraph(tag: String): String = textIn(tag, R.string.settings_privacy_to_ha_publish)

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

    /** A phrase as each locale says it. */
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

        private val RIDE_TIMES = Said("start and end time", "hora de inicio y de fin", "czas rozpoczęcia i zakończenia")
        private val CLOSE_PASS_COUNTS = Said("close-pass counts", "recuentos de adelantamientos ajustados", "liczba bliskich wyprzedzeń")
        private val CLOSING_SPEEDS = Said("closing speeds", "velocidades de aproximación", "prędkości zbliżania")

        /** Each key of the `ride_final` event but `event_type`, with the phrase
         *  naming it in the finished-ride bullet of each locale's
         *  settings_privacy_to_ha_publish. One phrase can name several keys. */
        val RIDE_FINAL_DISCLOSURE: Map<String, Said> = mapOf(
            "ride_started_at" to RIDE_TIMES,
            "ride_ended_at" to RIDE_TIMES,
            "partial" to Said("whether the app stopped with the radar still connected", "si la app se detuvo con el radar aún conectado", "czy aplikacja zatrzymała się, gdy radar był nadal połączony"),
            "overtakes_total" to Said("how many vehicles were detected behind you", "cuántos vehículos se detectaron detrás", "liczba pojazdów wykrytych z tyłu"),
            "vehicles_passed" to Said("roughly how many passed you", "aproximadamente, cuántos te adelantaron", "przybliżona liczba tych, które Cię wyprzedziły"),
            // With its neighbour, since a later sentence says "distance" too.
            "distance_ridden_km" to Said("end time, distance,", "de fin, distancia,", "zakończenia, dystans,"),
            "exposure_seconds" to Said("time with traffic behind you", "tiempo con tráfico detrás", "czas ruchu za rowerem"),
            "close_pass_count" to CLOSE_PASS_COUNTS,
            "grazing_count" to CLOSE_PASS_COUNTS,
            "hgv_close_pass_count" to CLOSE_PASS_COUNTS,
            "peak_closing_kmh" to CLOSING_SPEEDS,
            "closing_speed_p90_kmh" to CLOSING_SPEEDS,
            "alerts_per_km" to Said("alerts per km", "avisos por km", "alerty na kilometr"),
            "tightest_pass" to Said(
                "the tightest pass's clearance and closing speed",
                "la distancia lateral y la velocidad de aproximación del adelantamiento más ajustado",
                "odstęp i prędkość zbliżania przy najbliższym wyprzedzeniu",
            ),
        )
    }
}
