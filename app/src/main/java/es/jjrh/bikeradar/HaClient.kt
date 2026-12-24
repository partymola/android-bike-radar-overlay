// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.util.Log
import es.jjrh.bikeradar.ui.REPO_URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Publishes to Home Assistant via the MQTT discovery model.
 *
 * Uses `/api/services/mqtt/publish` rather than `/api/states/<entity>` so
 * entities are properly registry-backed: their state survives HA restarts,
 * and Spook no longer flags automations referencing them as
 * "non-existing entity".
 *
 * HA prerequisite: the MQTT integration must be enabled. The app itself
 * never talks to the MQTT broker - HA does the publish on our behalf.
 *
 * Topics and unique ids are namespaced under [NS]; Home Assistant builds the
 * entity ids from the device name instead (see [deviceJson]). [NS] named a
 * radar vendor until now, which was wrong twice over: the app supports one
 * vendor's radars but the same namespace also carries the front camera and
 * every ride statistic, so it labelled ride facts with a radar brand.
 *
 * The rename is breaking, and handled rather than dropped on the rider:
 * [cleanupStaleDiscoveryTopics] retires the old configs as each device's new
 * entity appears, so the old ones do not sit beside them permanently
 * unavailable. Automations referencing the old ids still have to be
 * repointed by hand; the CHANGELOG says so.
 */
// `open` (with [publishMqtt] and the two close-pass publishers below) so a test
// double can record publish attempts without a live broker. See
// OverlayPipelineDrivingTest and RecordingHaClient.
open class HaClient(private val baseUrl: String, token: String) {
    /**
     * The token's visible ASCII characters, the only ones a bearer token can
     * hold (RFC 6750). A pasted token can pick up a line break or an invisible
     * character where it wrapped, and Android refuses a line break inside a
     * header value (`aPastedTokenIsSentWithoutWhatNoTokenContains`).
     */
    private val token = token.filter { it in '!'..'~' }

    fun isConfigured(): Boolean = baseUrl.isNotBlank() && token.isNotBlank()

    /**
     * Why the most recent publish on THIS instance failed, or null if none
     * has. Read by [HaPublisher] when a publish returns false, so the status
     * surfaces can say what went wrong rather than only that something did.
     *
     * An instance field rather than a return type because every publish
     * helper here returns Boolean and a dozen call sites read it.
     *
     * WHAT ACTUALLY HOLDS, which is narrower than "one client per publish":
     * a reader must take the value off the instance that performed the
     * publish. Some callers do build a client per publish; the close-pass
     * path reads the service's shared, long-lived one, which is also used
     * concurrently by the front-light publish. Two concurrent publishes on a
     * shared instance can therefore cross-attribute a cause. They run against
     * the same host and token, so the classification is the same in practice,
     * but do not write a comment claiming otherwise.
     *
     * Volatile: `publishRideEdge` fires two publishes concurrently, and both
     * write this before the awaited read.
     */
    @Volatile
    var lastFailure: HaFailure? = null
        protected set

    open suspend fun publishMqtt(topic: String, payload: String, retain: Boolean): Boolean {
        if (!isConfigured()) return false
        haUrlRefusal(baseUrl)?.let {
            // The cause only: the message names the host (`aRefusedPublishLogsItsCauseAndNotTheHost`).
            Log.w(TAG, "HA mqtt/publish $topic refused: ${it.failure}")
            lastFailure = it.failure
            return false
        }
        return withContext(Dispatchers.IO) {
            try {
                val url = URL("${baseUrl.trimEnd('/')}/api/services/mqtt/publish")
                val body = JSONObject()
                    .put("topic", topic)
                    .put("payload", payload)
                    .put("retain", retain)
                    .put("qos", 0)
                    .toString()
                val conn = openConnection(url).apply {
                    requestMethod = "POST"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = HA_TIMEOUT_MS
                    readTimeout = HA_TIMEOUT_MS
                    doOutput = true
                }
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                drainAndReturn(conn, code)
                if (code !in 200..299) {
                    Log.w(TAG, "HA mqtt/publish $topic -> $code")
                    lastFailure = classifyHaFailure(code = code)
                }
                code in 200..299
            } catch (t: Throwable) {
                // Class name only: a refused header's message carries the token (`aRefusedHeaderFailsThePublishRatherThanThrowing`).
                Log.w(TAG, "HA mqtt/publish $topic failed: ${t.javaClass.simpleName}")
                lastFailure = classifyHaFailure(error = t.javaClass.simpleName)
                false
            }
        }
    }

    /**
     * Whether Home Assistant answers at the base URL with this token. A
     * failure is a [HaFailureException] unless the URL or token is blank.
     *
     * A 2xx counts only with a JSON object carrying a string `message`, the
     * shape of Home Assistant's documented `GET /api/` answer
     * (`{"message": "API running."}`), so a router page that answers 2xx is
     * not taken for it. The text itself is not checked, so a release that
     * rewords it is still recognised (`HaClientHttpTest`). At most
     * [PING_BODY_MAX_BYTES] of it are read, so a stream served at `/api/`
     * cannot fill memory, and a body that fails to arrive after the 2xx is
     * not Home Assistant's either (`aPingBodyPastTheCapIsNotHomeAssistant`,
     * `aPingWhoseBodyStopsArrivingIsNotHomeAssistant`).
     */
    suspend fun ping(): Result<String> {
        if (!isConfigured()) return Result.failure(Exception("Not configured"))
        haUrlRefusal(baseUrl)?.let { return Result.failure(it) }
        return withContext(Dispatchers.IO) {
            try {
                val url = URL("${baseUrl.trimEnd('/')}/api/")
                val conn = openConnection(url).apply {
                    requestMethod = "GET"
                    setRequestProperty("Authorization", "Bearer $token")
                    connectTimeout = HA_TEST_TIMEOUT_MS
                    readTimeout = HA_TEST_TIMEOUT_MS
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val body = try {
                        conn.inputStream.use { stream ->
                            val buf = ByteArray(PING_BODY_MAX_BYTES)
                            var n = 0
                            while (n < buf.size) {
                                val read = stream.read(buf, n, buf.size - n)
                                if (read < 0) break
                                n += read
                            }
                            String(buf, 0, n, Charsets.UTF_8)
                        }
                    } catch (t: Throwable) {
                        return@withContext Result.failure(HaFailureException(HaFailure.NOT_HOME_ASSISTANT, "$code", "HTTP $code, body unreadable: ${t.javaClass.simpleName}", t))
                    }
                    if (runCatching { JSONObject(body).opt("message") is String }.getOrDefault(false)) {
                        Result.success("OK ($code)")
                    } else {
                        Result.failure(HaFailureException(HaFailure.NOT_HOME_ASSISTANT, "$code", "HTTP $code, not Home Assistant's API"))
                    }
                } else {
                    drainAndReturn(conn, code)
                    Result.failure(HaFailureException(classifyPingFailure(code = code), "$code", "HTTP $code"))
                }
            } catch (t: Throwable) {
                // Neither message nor cause: a refused header's message carries the token (`aTestRefusedByTheHeaderRulesCarriesNoToken`).
                val name = t.javaClass.simpleName
                Result.failure(HaFailureException(classifyPingFailure(error = name), name, name))
            }
        }
    }

    /**
     * Probes whether HA's MQTT integration is loaded by calling
     * `mqtt.publish` with an empty retained message to a probe topic.
     * HA returns 2xx when the service exists (even if the broker is
     * temporarily offline, HA accepts the call and queues). A 400 or
     * 404 typically means the MQTT integration hasn't been set up.
     * ping() verifies HA reachability; this verifies the downstream
     * feature path the app actually depends on. A failure is a
     * [HaFailureException] unless the URL or token is blank.
     */
    suspend fun probeMqttService(): Result<String> {
        if (!isConfigured()) return Result.failure(Exception("Not configured"))
        haUrlRefusal(baseUrl)?.let { return Result.failure(it) }
        return withContext(Dispatchers.IO) {
            try {
                val url = URL("${baseUrl.trimEnd('/')}/api/services/mqtt/publish")
                val body = JSONObject()
                    .put("topic", "$NS/_probe")
                    .put("payload", "")
                    .put("retain", true)
                    .put("qos", 0)
                    .toString()
                val conn = openConnection(url).apply {
                    requestMethod = "POST"
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Content-Type", "application/json")
                    connectTimeout = HA_TEST_TIMEOUT_MS
                    readTimeout = HA_TEST_TIMEOUT_MS
                    doOutput = true
                }
                conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                drainAndReturn(conn, code)
                if (code in 200..299) {
                    Result.success("MQTT OK")
                } else {
                    val failure = classifyMqttProbeFailure(code)
                    val message = when (failure) {
                        HaFailure.MQTT_MISSING -> "HA's MQTT integration is not enabled"
                        HaFailure.MQTT_AUTH -> "Token rejected for mqtt.publish"
                        else -> "MQTT probe HTTP $code"
                    }
                    Result.failure(HaFailureException(failure, "$code", message))
                }
            } catch (t: Throwable) {
                // As in [ping] (`aTestRefusedByTheHeaderRulesCarriesNoToken`).
                val name = t.javaClass.simpleName
                Result.failure(HaFailureException(classifyMqttProbeFailure(null), name, name))
            }
        }
    }

    /**
     * What a rider's "test" button checks: that Home Assistant answers with
     * this token, then, only if it does, that its MQTT integration is there,
     * since every publish goes through it. Setup and Settings both test
     * through here, so neither reports a Home Assistant as working without
     * also checking MQTT (`HaClientHttpTest`, `HaStepConnectionTest`,
     * `SettingsHaConnectionTest`).
     */
    suspend fun testConnection(): HaConnectionTest {
        val ping = ping()
        return HaConnectionTest(ping, if (ping.isSuccess) probeMqttService() else null)
    }

    /** Open so a test can read the timeouts each request sets (`HaClientHttpTest`). */
    internal open fun openConnection(url: URL): HttpURLConnection = url.openConnection() as HttpURLConnection

    /**
     * Read the response stream to completion so the underlying TCP socket
     * can be returned to the JDK keep-alive pool. Without this (or with
     * `disconnect()`) every publish opens a fresh TCP+TLS connection and
     * fully wakes the radio - which dominates background battery cost when
     * the heartbeat fires every 5 minutes for the whole ride.
     */
    private fun drainAndReturn(conn: HttpURLConnection, code: Int) {
        try {
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            stream?.use { while (it.read() != -1) {} }
        } catch (_: Throwable) {
            // Body draining is best-effort; if it fails the keep-alive
            // pool just won't reuse this socket. No correctness impact.
        }
    }

    suspend fun publishBatteryDiscovery(slug: String, deviceName: String): Boolean {
        val topic = "$DISCOVERY_PREFIX/sensor/${NS}_${slug}_battery/config"
        val payload = JSONObject()
            .put("object_id", "${NS}_${slug}_battery")
            .put("unique_id", "${NS}_${slug}_battery")
            .put("name", "battery")
            .put("has_entity_name", true)
            .put("state_topic", "$NS/$slug/battery")
            .put("device_class", "battery")
            .put("unit_of_measurement", "%")
            .put("state_class", "measurement")
            .put("device", deviceJson(slug, deviceName))
            .put("origin", originJson())
            .toString()
        return publishMqtt(topic, payload, retain = true)
    }

    /**
     * Names the app on every discovery config. Home Assistant's schema accepts
     * only `name`, `sw_version` and `support_url` here and it drops a whole
     * config whose origin has any other key; configs are retained, so that
     * would take every entity down from the next restart. That is Home
     * Assistant's behaviour; `HaClientOriginTest` pins the two keys sent.
     */
    private fun originJson(): JSONObject = JSONObject()
        .put("name", "Bike Radar")
        .put("support_url", REPO_URL)

    /**
     * The HA device every entity of [slug] groups under, one definition for
     * the radar's and dashcam's families; the eBike's is [eBikeDeviceJson].
     * Its name is what HA builds a new
     * install's entity ids from (`has_entity_name`), so
     * `sensor.bike_radar_<device>_battery`; an
     * existing install keeps the ids its registry already holds, keyed on
     * `unique_id`. Both are Home Assistant's behaviour, and the payloads'
     * `object_id` plays no part in either; a Home Assistant release that
     * still read it would give `bikeradar_` ids instead. The name itself is
     * pinned by `HaClientGuardsTest.theHaDeviceIsNamedForTheApp`.
     */
    private fun deviceJson(slug: String, deviceName: String): JSONObject = JSONObject()
        .put("identifiers", JSONArray().put("${NS}_$slug"))
        .put("name", "Bike Radar ${cleanDeviceName(deviceName)}")
        .put("via_device", "${NS}_reader")

    /**
     * Retire discovery configs this app published under names it no longer
     * uses, by publishing an empty retained payload to each.
     *
     * Every naming generation the app has shipped has to stay listed here.
     * An entity whose config is not retired does not disappear when the app
     * stops feeding it - it sits in the rider's Home Assistant as
     * permanently unavailable, beside the new one, and looks like a bug in
     * the app rather than a rename.
     *
     * [LEGACY_NS] is the vendor-named generation replaced by [NS]. It covers
     * all four families, not just battery: the earlier generations above only
     * ever published battery, but by then the app also published front-light
     * mode, close-pass events and the ride-summary sensors.
     *
     * It also empties the ride summary older versions retained, so a sensor
     * not yet pointed at [publishRideSummaryState]'s topic has nothing to
     * replay (`theCleanupEmptiesTheRideSummaryOlderVersionsRetained`), and
     * retires [DROPPED_RIDE_SENSORS] under both namespaces
     * (`theCleanupRetiresTheRideSensorsNoLongerPublished`).
     */
    suspend fun cleanupStaleDiscoveryTopics(slugs: List<String>): Boolean {
        if (!isConfigured()) return false
        val topics = buildList {
            for (s in slugs) {
                add("$DISCOVERY_PREFIX/sensor/$s/${s}_battery/config")
                add("$DISCOVERY_PREFIX/sensor/${s}_battery/config")
                add("$DISCOVERY_PREFIX/sensor/${LEGACY_NS}_${s}_battery/config")
                add("$DISCOVERY_PREFIX/sensor/${LEGACY_NS}_${s}_front_mode/config")
                add("$DISCOVERY_PREFIX/event/${LEGACY_NS}_${s}_close_pass/config")
                for (field in RIDE_SUMMARY_SENSORS.map { it.field } + DROPPED_RIDE_SENSORS) {
                    add("$DISCOVERY_PREFIX/sensor/${LEGACY_NS}_${s}_$field/config")
                }
                for (field in DROPPED_RIDE_SENSORS) {
                    add("$DISCOVERY_PREFIX/sensor/${NS}_${s}_$field/config")
                }
                // Not a config: the summary older versions retained.
                add("$NS/$s/ride_summary")
            }
            add("$DISCOVERY_PREFIX/sensor/${LEGACY_NS}_probe_83390a_battery/config")
            add("$DISCOVERY_PREFIX/sensor/${LEGACY_NS}_probe_83390b_battery/config")
        }
        var allOk = true
        for (t in topics) {
            val ok = publishMqtt(t, payload = "", retain = true)
            if (!ok) allOk = false
        }
        return allOk
    }

    private fun cleanDeviceName(raw: String): String = raw.replace(Regex("[^\\x20-\\x7E]"), "").trim().ifEmpty { "device" }

    suspend fun publishBatteryState(slug: String, pct: Int): Boolean = publishMqtt("$NS/$slug/battery", pct.toString(), retain = true)

    /**
     * Publishes the MQTT-Discovery config for the front-camera/light mode entity.
     * Idempotent: the retained discovery topic is a no-op on re-publish.
     * Publish-only: no setter topic is registered so a compromised broker
     * cannot remote-control the light.
     */
    suspend fun publishFrontModeDiscovery(slug: String, deviceName: String): Boolean {
        val topic = "$DISCOVERY_PREFIX/sensor/${NS}_${slug}_front_mode/config"
        val payload = JSONObject()
            .put("object_id", "${NS}_${slug}_front_mode")
            .put("unique_id", "${NS}_${slug}_front_mode")
            .put("name", "Front mode")
            .put("has_entity_name", true)
            .put("state_topic", "$NS/$slug/front_mode")
            .put("icon", "mdi:car-light-high")
            .put("device", deviceJson(slug, deviceName))
            .put("origin", originJson())
            .toString()
        return publishMqtt(topic, payload, retain = true)
    }

    /** Publishes the current front-camera/light mode as a retained state value. */
    suspend fun publishFrontModeState(slug: String, modeName: String): Boolean = publishMqtt("$NS/$slug/front_mode", modeName, retain = true)

    /**
     * Publishes the HA MQTT-Discovery config for the close-pass event
     * entity. Uses HA's native `event` platform (discrete, time-stamped
     * events with payload attributes, and a built-in history view) rather
     * than a sensor with json_attributes_topic — close passes are
     * discrete occurrences, not a continuous state.
     *
     * Idempotent: the discovery topic is retained, so republishing on
     * every service start is a no-op on the HA side. Call once per
     * session if the feature is enabled.
     */
    open suspend fun publishClosePassDiscovery(slug: String, deviceName: String): Boolean {
        val topic = "$DISCOVERY_PREFIX/event/${NS}_${slug}_close_pass/config"
        val payload = buildClosePassDiscoveryPayload(slug, deviceName).toString()
        return publishMqtt(topic, payload, retain = true)
    }

    /**
     * Discovery payload for the close-pass event entity. Extracted from
     * [publishClosePassDiscovery] so unit tests can assert on the JSON
     * shape without needing a live MQTT broker.
     *
     * No `value_template`: the published event payload is already a JSON
     * object whose top-level `event_type` field matches the
     * `event_types` list, which is exactly what HA's MQTT-event
     * integration expects. Adding any template that renders to a bare
     * string causes every event to be dropped with "No valid JSON
     * event payload detected" - the integration calls
     * `json_loads_object()` on the rendered result and rejects scalars.
     */
    internal fun buildClosePassDiscoveryPayload(slug: String, deviceName: String): JSONObject {
        val eventTopic = "$NS/$slug/close_pass"
        return JSONObject()
            .put("object_id", "${NS}_${slug}_close_pass")
            .put("unique_id", "${NS}_${slug}_close_pass")
            .put("name", "Close pass")
            .put("has_entity_name", true)
            .put("state_topic", eventTopic)
            .put("event_types", JSONArray().put("close_pass"))
            .put("json_attributes_topic", eventTopic)
            .put("device", deviceJson(slug, deviceName))
            .put("origin", originJson())
    }

    /**
     * Publishes a single close-pass event. Two writes: one non-retained
     * event to the main topic (consumed by HA's event entity + HA
     * Recorder / InfluxDB if the MQTT bridge is wired), and one retained
     * write to `/last` so a fresh dashboard card has something to
     * display on load without waiting for the next overtake.
     */
    open suspend fun publishClosePassEvent(slug: String, eventJson: JSONObject): Boolean {
        val topic = "$NS/$slug/close_pass"
        val payload = JSONObject(eventJson.toString()).put("event_type", "close_pass").toString()
        return coroutineScope {
            val j1 = async { publishMqtt(topic, payload, retain = false) }
            val j2 = async { publishMqtt("$topic/last", payload, retain = true) }
            j1.await() && j2.await()
        }
    }

    /**
     * The event entity each finished ride goes to, on the radar's device. No
     * `object_id`, which Home Assistant no longer reads, and neither a template
     * nor an attributes topic: the event's own keys are its attributes. Home
     * Assistant restores the last event at its restart; that is its
     * behaviour, and what this pins is the keys sent
     * (`HaClientRideFinalTest.theDiscoveryIsARetainedEventEntityOnTheRadarsDevice`).
     */
    suspend fun publishRideFinalDiscovery(slug: String, deviceName: String): Boolean = publishMqtt("$DISCOVERY_PREFIX/event/${NS}_${slug}_ride_final/config", buildRideFinalDiscoveryPayload(slug, deviceName).toString(), retain = true)

    internal fun buildRideFinalDiscoveryPayload(slug: String, deviceName: String): JSONObject = JSONObject()
        .put("unique_id", "${NS}_${slug}_ride_final")
        .put("name", "Ride")
        .put("has_entity_name", true)
        .put("state_topic", rideFinalTopic(slug))
        .put("event_types", JSONArray().put(RIDE_FINAL))
        .put("device", deviceJson(slug, deviceName))
        .put("origin", originJson())

    /** Never retained: Home Assistant drops a retained message on an event
     *  topic, and a copy would only replay a ride. */
    internal suspend fun publishRideFinal(slug: String, record: RideHistoryRecord): Boolean = publishMqtt(rideFinalTopic(slug), buildRideFinalEvent(record).toString(), retain = false)

    private fun rideFinalTopic(slug: String) = "$NS/$slug/ride_final"

    /**
     * One history row under the ride summary's keys, with `ride_ended_at` and
     * `partial`, true when the app stopped with the radar still connected, so
     * the figures may cover only part of the ride. The urgent warnings, radar
     * drops and restart mark the row also holds stay out, and a figure the
     * ride lacks is left out, as in [buildRideSummaryState]
     * (`HaClientRideFinalTest.theEventCarriesOnlyTheFieldsItDiscloses`). So is
     * a distance of 0, which the live summary sends when measured: the row
     * holds 0 both for a ride that never moved and for one on a radar that
     * reports no speed, with no eBike data
     * (`aRideWithNoDistanceMeasuredLeavesTheDistanceOut`).
     */
    internal fun buildRideFinalEvent(record: RideHistoryRecord): JSONObject {
        val event = JSONObject()
            .put("event_type", RIDE_FINAL)
            .put("ride_started_at", java.time.Instant.ofEpochMilli(record.startedAtMs).toString())
            .put("ride_ended_at", java.time.Instant.ofEpochMilli(record.endedAtMs).toString())
            .put("partial", record.partial)
            .put("overtakes_total", record.overtakes)
            .put("exposure_seconds", record.exposureSeconds)
        if (record.distanceKm > 0f) event.put("distance_ridden_km", record.distanceKm.asWritten())
        if (record.closePassesCounted == true) {
            event.put("close_pass_count", record.closePasses)
                .put("grazing_count", record.grazingPasses)
                .put("hgv_close_pass_count", record.hgvClosePasses)
        }
        record.vehiclesPassed?.let { event.put("vehicles_passed", it) }
        record.peakClosingKmh?.let { event.put("peak_closing_kmh", it) }
        record.closingSpeedP90Kmh?.let { event.put("closing_speed_p90_kmh", it) }
        record.alertsPerKm?.let { event.put("alerts_per_km", it.asWritten()) }
        record.tightestPassClearanceM?.let { clearance ->
            event.put("tightest_pass", JSONObject().put("clearance_m", clearance.asWritten()).putOpt("closing_kmh", record.tightestPassClosingKmh))
        }
        return event
    }

    /** The float's shortest decimal: `toDouble()` would send 6.3f as
     *  6.300000190734863 (`HaClientRideFinalTest.eachDecimalGoesAsTheRideHoldsIt`,
     *  `RideSummaryUncountedPayloadTest.eachDecimalGoesAsTheRideHoldsIt`). */
    private fun Float.asWritten(): Double = toString().toDouble()

    /**
     * Publish a ride-edge event (started or ended) inferred from
     * the Bosch eBike snapshot stream. Two writes (close-pass-event
     * pattern): one non-retained to the main topic for HA event
     * entities, one retained `/last` so a fresh dashboard card has
     * something to render on reload.
     *
     * Topic: `<NS>/ride/edge` (and `<NS>/ride/edge/last`). Unlike the
     * discovery families there is no config topic to retire, so a rider
     * subscribing to the old path has to repoint it by hand.
     *
     * @param edge "started" or "ended".
     * @param timestampIso ISO-8601 UTC timestamp of the edge.
     */
    suspend fun publishRideEdge(edge: String, timestampIso: String): Boolean {
        val topic = "$NS/ride/edge"
        val payload = JSONObject()
            .put("event_type", "ride_$edge")
            .put("timestamp", timestampIso)
            .toString()
        return coroutineScope {
            val j1 = async { publishMqtt(topic, payload, retain = false) }
            val j2 = async { publishMqtt("$topic/last", payload, retain = true) }
            j1.await() && j2.await()
        }
    }

    /**
     * The eBike's lock state: a read-only enum sensor with no command topic and
     * no `expire_after`, on a device of its own, since the lock is often heard
     * after the radar has dropped (`HaClientEBikeLockTest`). Home Assistant
     * ignores a state outside the options and keeps the last one.
     */
    suspend fun publishEBikeLockDiscovery(): Boolean = publishMqtt(EBIKE_LOCK_CONFIG_TOPIC, buildEBikeLockDiscoveryPayload().toString(), retain = true)

    internal fun buildEBikeLockDiscoveryPayload(): JSONObject = JSONObject()
        .put("object_id", "${NS}_ebike_lock_state")
        .put("unique_id", "${NS}_ebike_lock_state")
        .put("name", "Lock state")
        .put("has_entity_name", true)
        .put("state_topic", EBIKE_LOCK_TOPIC)
        .put("json_attributes_topic", EBIKE_LOCK_TOPIC)
        .put("value_template", "{{ value_json.state }}")
        .put("device_class", "enum")
        .put("options", JSONArray().put(EBIKE_UNLOCKED).put(EBIKE_LOCKED_OR_OFF))
        .put("icon", "mdi:bicycle")
        .put("device", eBikeDeviceJson())
        .put("origin", originJson())

    /** The device the eBike's lock and drive battery share: a fixed name,
     *  never the bike's Bluetooth name, and no maker or model. */
    private fun eBikeDeviceJson(): JSONObject = JSONObject()
        .put("identifiers", JSONArray().put("${NS}_ebike"))
        .put("name", "Bike Radar eBike")
        .put("via_device", "${NS}_reader")

    /** Retained: the state stands until the next one is heard. "Locked or
     *  off" because the bike reports the two alike. */
    suspend fun publishEBikeLockState(locked: Boolean, sinceIso: String): Boolean = publishMqtt(EBIKE_LOCK_TOPIC, buildEBikeLockState(locked, sinceIso).toString(), retain = true)

    internal fun buildEBikeLockState(locked: Boolean, sinceIso: String): JSONObject = JSONObject()
        .put("state", if (locked) EBIKE_LOCKED_OR_OFF else EBIKE_UNLOCKED)
        .put("since", sinceIso)

    /** Removes the entity, then its retained state. */
    suspend fun retireEBikeLock(): Boolean = publishMqtt(EBIKE_LOCK_CONFIG_TOPIC, "", retain = true) &&
        publishMqtt(EBIKE_LOCK_TOPIC, "", retain = true)

    /**
     * The eBike's drive battery, on the lock's device, with no `expire_after`:
     * the level stands as last heard (`HaClientEBikeBatteryTest`). Its unique
     * id and state topic are not the ones [publishBatteryDiscovery] and
     * [publishBatteryState] give a radar whose name slugs to `ebike`.
     */
    suspend fun publishEBikeBatteryDiscovery(): Boolean = publishMqtt(EBIKE_BATTERY_CONFIG_TOPIC, buildEBikeBatteryDiscoveryPayload().toString(), retain = true)

    internal fun buildEBikeBatteryDiscoveryPayload(): JSONObject = JSONObject()
        .put("unique_id", "${NS}_ebike_soc")
        .put("name", "Drive battery")
        .put("has_entity_name", true)
        .put("state_topic", EBIKE_BATTERY_TOPIC)
        .put("device_class", "battery")
        .put("unit_of_measurement", "%")
        .put("state_class", "measurement")
        .put("device", eBikeDeviceJson())
        .put("origin", originJson())

    /** Retained, as the lock's state is. */
    suspend fun publishEBikeBatteryState(pct: Int): Boolean = publishMqtt(EBIKE_BATTERY_TOPIC, pct.toString(), retain = true)

    /** Removes the entity, then its retained state. */
    suspend fun retireEBikeBattery(): Boolean = publishMqtt(EBIKE_BATTERY_CONFIG_TOPIC, "", retain = true) &&
        publishMqtt(EBIKE_BATTERY_TOPIC, "", retain = true)

    /**
     * Publishes the HA MQTT-Discovery config for the per-ride summary
     * sensors. Eleven sensors share the single state topic
     * `<NS>/<slug>/ride_summary/state` and decompose its JSON via value_template,
     * so one MQTT message updates every sensor atomically. All sensors
     * sit under the same `device.identifiers` as the battery + close-pass
     * entities so they group on a single HA device card.
     *
     * `expire_after: 600` flips each sensor to `unavailable` ten minutes
     * after the last publish, so stale ride numbers do not sit on the
     * dashboard once the rider has put the bike away.
     */
    suspend fun publishRideSummaryDiscovery(slug: String, deviceName: String): Boolean {
        var allOk = true
        for ((topic, payload) in buildRideSummaryDiscoveryPayloads(slug, deviceName)) {
            if (!publishMqtt(topic, payload.toString(), retain = true)) allOk = false
        }
        return allOk
    }

    /**
     * Discovery payloads for the eleven per-ride summary sensors, paired with
     * their config topics. Extracted from [publishRideSummaryDiscovery] so
     * unit tests can assert on the JSON shape - notably the value_template's
     * no-value sentinel - without needing a live MQTT broker.
     *
     * Fields with no data (the nullable ones, the passed count on a radar
     * with no lateral channel, a distance not measured, and the three
     * close-pass figures on a ride that never counted them) are omitted from
     * the state JSON, so the
     * value_template's `default('None')` renders the literal string "None".
     * That is the one sentinel HA's MQTT sensor maps to the Unknown state
     * (PAYLOAD_NONE); `default('unknown')` would instead make HA try to
     * parse "unknown" as a float for these numeric sensors and reject the
     * payload with a "could not parse as a number" error.
     */
    internal fun buildRideSummaryDiscoveryPayloads(
        slug: String,
        deviceName: String,
    ): List<Pair<String, JSONObject>> {
        val stateTopic = rideSummaryStateTopic(slug)
        val device = deviceJson(slug, deviceName)
        return RIDE_SUMMARY_SENSORS.map { s ->
            val topic = "$DISCOVERY_PREFIX/sensor/${NS}_${slug}_${s.field}/config"
            val payload = JSONObject()
                .put("object_id", "${NS}_${slug}_${s.field}")
                .put("unique_id", "${NS}_${slug}_${s.field}")
                .put("name", s.displayName)
                .put("has_entity_name", true)
                .put("state_topic", stateTopic)
                .put("value_template", "{{ value_json.${s.field} | default('None') }}")
                .put("json_attributes_topic", stateTopic)
                .put("state_class", s.stateClass)
                .put("expire_after", RIDE_SUMMARY_EXPIRE_AFTER_S)
                .put("device", device)
                .put("origin", originJson())
            if (s.deviceClass != null) payload.put("device_class", s.deviceClass)
            if (s.unit != null) payload.put("unit_of_measurement", s.unit)
            if (s.precision != null) payload.put("suggested_display_precision", s.precision)
            topic to payload
        }
    }

    /**
     * Publishes the current ride-summary snapshot to the shared state topic.
     * The JSON includes scalar fields (read by each sensor's
     * value_template) plus structured attributes (`tightest_pass`,
     * `ride_started_at`).
     *
     * Never retained, unlike battery and front mode: HA restarts a sensor's
     * `expire_after` on any message, so a retained copy replayed at an HA
     * restart or broker reconnect would show the last ride again for ten
     * minutes (`theRideSummaryStateIsNotRetained`). The discovery configs point
     * every sensor at this topic, not the one older versions kept a retained
     * copy on (`everyRideSummarySensorReadsTheStateTopic`); a radar's sensors
     * stay on the old one until it next publishes, and
     * [cleanupStaleDiscoveryTopics] empties that copy.
     */
    suspend fun publishRideSummaryState(slug: String, snapshot: RideStatsSnapshot): Boolean = publishMqtt(rideSummaryStateTopic(slug), buildRideSummaryState(snapshot).toString(), retain = false)

    private fun rideSummaryStateTopic(slug: String) = "$NS/$slug/ride_summary/state"

    internal fun buildRideSummaryState(snapshot: RideStatsSnapshot): JSONObject {
        // Fields with no data are left out so HA reads them as Unknown; see
        // [buildRideSummaryDiscoveryPayloads] (`RideSummaryUncountedPayloadTest`).
        val payload = JSONObject()
            .put("overtakes_total", snapshot.overtakesTotal)
            .put("exposure_seconds", snapshot.exposureSeconds)
            .put("ride_started_at", java.time.Instant.ofEpochMilli(snapshot.rideStartedAtMs).toString())
        // Not `> 0`: the 0.0 at a ride's start marks a new cycle for Home
        // Assistant's total (`theLiveSummarySendsAMeasuredDistanceOfZero`).
        if (snapshot.distanceMeasured) payload.put("distance_ridden_km", snapshot.distanceRiddenKm.asWritten())
        if (snapshot.closePassesCounted) {
            payload.put("close_pass_count", snapshot.closePassCount)
                .put("grazing_count", snapshot.grazingCount)
                .put("hgv_close_pass_count", snapshot.hgvClosePassCount)
        }
        snapshot.vehiclesPassed?.let { payload.put("vehicles_passed", it) }
        snapshot.peakClosingKmh?.let { payload.put("peak_closing_kmh", it) }
        snapshot.closingSpeedP90Kmh?.let { payload.put("closing_speed_p90_kmh", it) }
        snapshot.alertsPerKm?.let { payload.put("alerts_per_km", it.asWritten()) }
        snapshot.alertsPerHourOfRide?.let { payload.put("alerts_per_hour_of_ride", it.asWritten()) }
        snapshot.tightestPass?.let { tp ->
            payload.put(
                "tightest_pass",
                JSONObject()
                    .put("ts", java.time.Instant.ofEpochMilli(tp.tsMs).toString())
                    .put("side", tp.side.name.lowercase())
                    .put("vehicle_size", tp.vehicleSize.name)
                    .put("clearance_m", tp.clearanceM.asWritten())
                    .put("closing_kmh", tp.closingKmh)
                    .put("range_y_m", tp.rangeYM.asWritten()),
            )
        }
        return payload
    }

    private data class RideSummarySensor(
        val field: String,
        val displayName: String,
        val stateClass: String,
        val deviceClass: String?,
        val unit: String?,
        val precision: Int?,
    )

    companion object {
        private const val TAG = "BikeRadar"
        private const val DISCOVERY_PREFIX = "homeassistant"

        /**
         * The namespace every topic and unique id is built from. One constant
         * so a rename is one edit and cannot be applied to some families and
         * not others - the previous name was spelled out at forty sites.
         *
         * Changing this again breaks every rider's automations. If it ever
         * changes, add the old value to [cleanupStaleDiscoveryTopics] so the
         * entities it created are retired rather than left unavailable.
         */
        const val NS = "bikeradar"

        /** The vendor-named generation [NS] replaced. Read only by
         *  [cleanupStaleDiscoveryTopics], to retire what it created. */
        private const val LEGACY_NS = "varia"

        private const val EBIKE_LOCK_TOPIC = "$NS/ebike/lock"
        private const val EBIKE_LOCK_CONFIG_TOPIC = "$DISCOVERY_PREFIX/sensor/${NS}_ebike_lock_state/config"
        private const val EBIKE_UNLOCKED = "Unlocked"
        private const val EBIKE_LOCKED_OR_OFF = "Locked or off"
        private const val EBIKE_BATTERY_TOPIC = "$NS/ebike/drive_battery"
        private const val EBIKE_BATTERY_CONFIG_TOPIC = "$DISCOVERY_PREFIX/sensor/${NS}_ebike_soc/config"
        private const val RIDE_FINAL = "ride_final"

        /**
         * The ride-summary sensor family, in one place so the publisher and
         * the stale-topic cleanup cannot disagree about which entities exist.
         * A sensor added here is published AND retired on the next rename.
         * A sensor removed from here goes in [DROPPED_RIDE_SENSORS].
         */
        private val RIDE_SUMMARY_SENSORS = listOf(
            // The key stays `overtakes_total`: it is what a rider's automations read.
            RideSummarySensor("overtakes_total", "Vehicles detected behind", "total_increasing", null, null, null),
            RideSummarySensor("vehicles_passed", "Vehicles passed (approx.)", "total_increasing", null, null, null),
            RideSummarySensor("close_pass_count", "Close passes", "total_increasing", null, null, null),
            RideSummarySensor("grazing_count", "Grazing passes", "total_increasing", null, null, null),
            RideSummarySensor("hgv_close_pass_count", "HGV close passes", "total_increasing", null, null, null),
            RideSummarySensor("peak_closing_kmh", "Peak closing speed", "measurement", "speed", "km/h", null),
            RideSummarySensor("closing_speed_p90_kmh", "Closing speed (p90)", "measurement", "speed", "km/h", null),
            RideSummarySensor("distance_ridden_km", "Distance ridden", "total_increasing", "distance", "km", 2),
            RideSummarySensor("exposure_seconds", "Time with traffic", "total_increasing", "duration", "s", null),
            RideSummarySensor("alerts_per_km", "Alerts per km", "measurement", null, "/km", 2),
            RideSummarySensor("alerts_per_hour_of_ride", "Alerts per hour", "measurement", null, "/h", 1),
        )

        /** Ride sensors published under [NS] and [LEGACY_NS] that are no
         *  longer part of the family, so only ever retired. */
        private val DROPPED_RIDE_SENSORS = listOf("min_lateral_clearance_m", "close_pass_conversion_rate")

        // 3 s connect+read keeps the radio awake at most ~6 s on a failed
        // publish during a flaky cell handover; the next heartbeat will
        // retry. mqtt.publish is a broker queue write, with no HA-side
        // processing that would justify a longer timeout.
        private const val HA_TIMEOUT_MS = 3000

        // The Test button's two requests: a rider watching a spinner, not a background radio cost.
        private const val HA_TEST_TIMEOUT_MS = 10_000

        // Home Assistant's `/api/` answer is a few dozen bytes.
        private const val PING_BODY_MAX_BYTES = 4096

        // 10 minutes. Past this, the ride-summary sensors flip to
        // `unavailable` so HA dashboards don't show stale numbers from the
        // last ride forever.
        private const val RIDE_SUMMARY_EXPIRE_AFTER_S = 600
    }
}

/** The outcome of [HaClient.testConnection]; [mqtt] is null when the ping
 *  failed and the probe was not run. */
data class HaConnectionTest(val ping: Result<String>, val mqtt: Result<String>?)

/**
 * Why the token may not be sent to [url], or null when it may: HTTPS always,
 * HTTP only to a home-network host (see [HaUrlPolicy]). The one check before
 * every request and every save, on both Home Assistant screens.
 */
fun haUrlRefusal(url: String): HaFailureException? = when (val r = HaUrlPolicy.validate(url)) {
    is HaUrlPolicy.Result.CleartextWanRefused ->
        HaFailureException(HaFailure.INSECURE_REFUSED, null, HaUrlPolicy.refusalMessage(r.host))
    HaUrlPolicy.Result.Malformed -> HaFailureException(HaFailure.URL_INVALID, null, HaUrlPolicy.malformedMessage())
    HaUrlPolicy.Result.Empty, HaUrlPolicy.Result.Ok -> null
}

/**
 * Single source of truth for every category of data Bike Radar sends
 * off-device (to the user's own Home Assistant), keyed by MQTT topic family.
 *
 * Why it exists: keeps the privacy disclosures honest as the app grows.
 * [HaClientDataDisclosureTest] fails if [HaClient] publishes a namespaced
 * data topic whose family is not registered here, or if the discovery
 * device block or the close-pass event gains a field, and
 * `HaClientRideFinalTest.theEventCarriesOnlyTheFieldsItDiscloses` if the
 * `ride_final` event does. `scripts/privacy-disclosure-check.sh` fails if a
 * registered flow's [Flow.disclosureKeyword] is missing from the Settings →
 * Privacy screen, or a close-pass field from its close-pass bullet. A new
 * topic family therefore forces both an entry here and a matching disclosure
 * update. A new key inside any other payload is caught by none of them and
 * must be disclosed by hand.
 */
object DataDisclosure {
    /**
     * @param topicFamily the distinctive MQTT topic token after the [NS]
     *   prefix, slug- and `/last`-stripped (e.g. `battery`, or the fixed
     *   `ride_edge` from `<NS>/ride/edge`). The `device` entry has no topic
     *   of its own: it names the device block the radar's and dashcam's
     *   discovery configs carry.
     * @param category human description of what is sent.
     * @param disclosureKeyword a substring that MUST appear in the Privacy
     *   screen's "What goes to your Home Assistant" copy.
     */
    data class Flow(val topicFamily: String, val category: String, val disclosureKeyword: String)

    val outbound: List<Flow> = listOf(
        // No topic of its own: the device block of the radar's and dashcam's
        // discovery configs carries the names
        // (`theDeviceBlockCarriesOnlyTheFieldsItDiscloses`); the eBike's
        // carries a fixed one
        // (`HaClientEBikeLockTest.theEBikeHasADeviceOfItsOwnWithNoMakerModelOrBluetoothName`,
        // `HaClientEBikeBatteryTest.itSitsOnTheLocksDevice`).
        Flow("device", "Radar and dashcam Bluetooth names, which name their Home Assistant devices", "Bluetooth names"),
        // Whole, since the eBike bullet says battery too.
        Flow("battery", "Radar and dashcam battery level", "radar and dashcam battery"),
        Flow("front_mode", "Front-light mode", "front-light mode"),
        // The bare word close-pass also matches the ride-summary bullet. No
        // quotes in comments here: the privacy check reads every third one.
        Flow("close_pass", "Close-pass events, one per close pass", "close-pass log"),
        Flow("ride_edge", "Ride start/end events", "ride start/end"),
        Flow("ebike_lock", "eBike lock state as last heard: unlocked, or locked or switched off, with the time heard", "locked or switched off"),
        Flow("ebike_drive_battery", "eBike drive battery level as last heard, not sent while alerts are paused", "drive battery"),
        Flow(
            "ride_summary_state",
            "Ride summary, updated every minute during the ride (start time, distance, vehicles detected behind, approximate vehicles passed, close-pass counts, closing speeds, time with traffic, alert rates, tightest pass)",
            "summary",
        ),
        // Its keys: HaClientRideFinalTest.theEventCarriesOnlyTheFieldsItDiscloses.
        Flow(
            "ride_final",
            "Each finished ride, with its final figures and whether the app stopped with the radar still connected; no urgent warnings or radar drops",
            "each finished ride",
        ),
    )
}
