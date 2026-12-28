// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Exercises [HaClient]'s live HTTP path against a loopback
 * `com.sun.net.httpserver.HttpServer` (plain JDK, no test dependency).
 * [HaClientGuardsTest] pins `isConfigured` and the pure JSON builders; this
 * pins the refusals that open no socket and what goes on the wire: the
 * request method, path, bearer header, JSON body, the 2xx/non-2xx/exception
 * branches, and the two-write fan-out for the discrete-event publishers.
 *
 * 127.0.0.1 is a loopback host, so [HaUrlPolicy] permits the cleartext
 * bearer token and the publish path runs end to end.
 */
@RunWith(RobolectricTestRunner::class)
class HaClientHttpTest {

    private data class Recorded(
        val method: String,
        val path: String,
        val auth: String?,
        val contentType: String?,
        val body: String,
    )

    private lateinit var server: HttpServer
    private lateinit var executor: ExecutorService
    private val requests = CopyOnWriteArrayList<Recorded>()

    /**
     * Maps the request's MQTT topic (null for the no-body ping GET) to the
     * status code to reply with. Defaults to a flat 200; tests override it
     * either wholesale (a flat code) or per-topic (to fail exactly one of a
     * fan-out's two writes).
     */
    @Volatile private var statusFor: (String?) -> Int = { 200 }

    /** What `/api/` answers with; Home Assistant's documented body by default. */
    @Volatile private var pingBody = """{"message": "API running."}"""

    /** When set, `/api/` sends a 200 and the start of a body, then goes quiet. */
    @Volatile private var pingStalls = false

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        // A small pool so the parallel async writes in publishClosePassEvent /
        // publishRideEdge are served concurrently rather than serialised.
        executor = Executors.newFixedThreadPool(4)
        server.executor = executor
        server.createContext("/") { exchange ->
            handle(exchange)
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        // server.stop does not touch a user-supplied executor; shut it down so
        // its non-daemon threads don't pile up across the test run.
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        requests.add(
            Recorded(
                method = exchange.requestMethod,
                path = exchange.requestURI.path,
                auth = exchange.requestHeaders.getFirst("Authorization"),
                contentType = exchange.requestHeaders.getFirst("Content-Type"),
                body = body,
            ),
        )
        if (pingStalls && exchange.requestURI.path == "/api/") {
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("""{"mess""".toByteArray())
            exchange.responseBody.flush()
            // Past the client's read timeout, so the timeout is what ends the read.
            Thread.sleep(20_000)
            return
        }
        val topic = if (body.isNotEmpty()) JSONObject(body).optString("topic").ifEmpty { null } else null
        val payload = (if (exchange.requestURI.path == "/api/") pingBody else "{}").toByteArray()
        exchange.sendResponseHeaders(statusFor(topic), payload.size.toLong())
        exchange.responseBody.use { it.write(payload) }
    }

    /** Reply with [code] to every request regardless of topic. */
    private fun respondAll(code: Int) {
        statusFor = { code }
    }

    private fun baseUrl() = "http://127.0.0.1:${server.address.port}"

    private fun client(token: String = "tok") = HaClient(baseUrl(), token)

    /** A loopback URL whose port has no listener, to drive the catch branch. */
    private fun deadPortUrl(): String {
        val sock = ServerSocket(0)
        val port = sock.localPort
        sock.close()
        return "http://127.0.0.1:$port"
    }

    @Test
    fun publishMqttSendsAuthorizedJsonPostAndReportsSuccess() = runTest {
        respondAll(200)
        val ok = client().publishMqtt("bikeradar/x/battery", "88", retain = true)
        assertTrue(ok)
        assertEquals(1, requests.size)
        val req = requests.single()
        assertEquals("POST", req.method)
        assertEquals("/api/services/mqtt/publish", req.path)
        assertEquals("Bearer tok", req.auth)
        assertEquals("application/json", req.contentType)
        val sent = JSONObject(req.body)
        assertEquals("bikeradar/x/battery", sent.getString("topic"))
        assertEquals("88", sent.getString("payload"))
        assertTrue(sent.getBoolean("retain"))
        assertEquals(0, sent.getInt("qos"))
    }

    @Test
    fun publishMqttReturnsFalseOnServerError() = runTest {
        respondAll(500)
        assertFalse(client().publishMqtt("t", "p", retain = false))
        assertEquals(1, requests.size)
    }

    @Test
    fun publishMqttReturnsFalseWhenConnectionRefused() = runTest {
        val client = HaClient(deadPortUrl(), "tok")
        assertFalse(client.publishMqtt("t", "p", retain = false))
        assertTrue("no request should reach a dead port", requests.isEmpty())
    }

    @Test
    fun pingReturnsSuccessWithCodeOn2xx() = runTest {
        respondAll(200)
        val r = client().ping()
        assertTrue(r.isSuccess)
        assertTrue(r.getOrThrow().contains("200"))
        val req = requests.single()
        assertEquals("GET", req.method)
        assertEquals("/api/", req.path)
        assertEquals("Bearer tok", req.auth)
    }

    @Test
    fun aPingToLocalhostReachesTheServer() = runTest {
        respondAll(200)
        val r = HaClient("http://localhost:${server.address.port}", "tok").ping()
        assertTrue(r.isSuccess)
        assertEquals("/api/", requests.single().path)
    }

    @Test
    fun pingReturnsFailureOnNon2xx() = runTest {
        respondAll(503)
        val r = client().ping()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("503"))
    }

    @Test
    fun pingReturnsFailureOnConnectionRefused() = runTest {
        val r = HaClient(deadPortUrl(), "tok").ping()
        assertTrue(r.isFailure)
    }

    @Test
    fun probeMqttServiceSucceedsOn2xx() = runTest {
        respondAll(200)
        val r = client().probeMqttService()
        assertTrue(r.isSuccess)
        assertEquals("MQTT OK", r.getOrThrow())
        val req = requests.single()
        assertEquals("POST", req.method)
        assertEquals("/api/services/mqtt/publish", req.path)
        assertEquals("bikeradar/_probe", JSONObject(req.body).getString("topic"))
    }

    @Test
    fun probeMqttServiceMaps404ToIntegrationNotEnabled() = runTest {
        respondAll(404)
        val r = client().probeMqttService()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("MQTT integration is not enabled"))
    }

    @Test
    fun probeMqttServiceMaps400ToIntegrationNotEnabled() = runTest {
        respondAll(400)
        val r = client().probeMqttService()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("MQTT integration is not enabled"))
    }

    // ── the cause a failed publish leaves behind ────────────────────────────
    //
    // Every reader writes `ha.lastFailure ?: HaFailure.UNKNOWN`, so setting
    // this field to a constant degrades every rider-visible cause to UNKNOWN
    // with the classifier, the bus and all of HaHealthBusTest still green.
    // These are what fail instead.

    @Test
    fun aRejectedTokenLeavesAnAuthCause() = runTest {
        respondAll(401)
        val c = client()
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.AUTH, c.lastFailure)
    }

    @Test
    fun aServerErrorLeavesAServerCause() = runTest {
        respondAll(500)
        val c = client()
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.SERVER_ERROR, c.lastFailure)
    }

    /** The endpoint the test's MQTT check calls, so the same answer means the same thing. */
    @Test
    fun aPublishAnswered404LeavesAMissingMqttCause() = runTest {
        respondAll(404)
        val c = client()
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.MQTT_MISSING, c.lastFailure)
    }

    @Test
    fun aPublishAnswered400LeavesAMissingMqttCause() = runTest {
        respondAll(400)
        val c = client()
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.MQTT_MISSING, c.lastFailure)
    }

    @Test
    fun aFreshClientHasNoCauseAndSuccessDoesNotClearOne() = runTest {
        // Both halves of the actual contract, which is narrower than "the
        // cause reflects the last publish". A fresh instance starts null, and
        // a success does NOT clear a recorded cause - so a reader must take
        // the value off the instance that performed the FAILED publish, which
        // is what the field's KDoc says. Pinned rather than left implicit
        // because the close-pass path reads a shared, long-lived client.
        respondAll(200)
        val c = client()
        assertNull("a fresh client has nothing to report", c.lastFailure)
        assertTrue(c.publishMqtt("t", "p", retain = false))
        assertNull(c.lastFailure)

        respondAll(401)
        val failing = client()
        assertFalse(failing.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.AUTH, failing.lastFailure)
        respondAll(200)
        assertTrue(failing.publishMqtt("t", "p", retain = false))
        assertEquals(
            "a success leaves the cause standing; readers must scope to the failed publish",
            HaFailure.AUTH,
            failing.lastFailure,
        )
    }

    @Test
    fun probeMqttServiceMaps401ToTokenRejected() = runTest {
        respondAll(401)
        val r = client().probeMqttService()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("Token rejected"))
    }

    @Test
    fun probeMqttServiceMaps403ToTokenRejected() = runTest {
        // 401 and 403 share the "Token rejected" branch; pin 403 too so a
        // regression dropping it from that condition is caught.
        respondAll(403)
        val r = client().probeMqttService()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("Token rejected"))
    }

    @Test
    fun probeMqttServiceMapsOtherCodeToGenericFailure() = runTest {
        respondAll(503)
        val r = client().probeMqttService()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("MQTT probe HTTP 503"))
    }

    @Test
    fun testConnectionProbesMqttAfterAGoodPing() = runTest {
        respondAll(200)
        val r = client().testConnection()
        assertTrue(r.ping.isSuccess)
        assertEquals("MQTT OK", r.mqtt?.getOrThrow())
        assertEquals(listOf("/api/", "/api/services/mqtt/publish"), requests.map { it.path })
    }

    @Test
    fun testConnectionReportsAMissingMqttIntegration() = runTest {
        statusFor = { topic -> if (topic == null) 200 else 404 }
        val r = client().testConnection()
        assertTrue(r.ping.isSuccess)
        assertTrue(r.mqtt!!.exceptionOrNull()!!.message!!.contains("MQTT integration is not enabled"))
    }

    @Test
    fun testConnectionSkipsTheProbeAfterAFailedPing() = runTest {
        respondAll(401)
        val r = client().testConnection()
        assertTrue(r.ping.isFailure)
        assertNull(r.mqtt)
        assertEquals(1, requests.size)
    }

    // ── timeouts ─────────────────────────────────────────────────────────────

    /** Keeps every connection it opens, so a test can read its timeouts. */
    private class TimeoutReadingClient(baseUrl: String) : HaClient(baseUrl, "tok") {
        val opened = CopyOnWriteArrayList<HttpURLConnection>()

        override fun openConnection(url: URL): HttpURLConnection = super.openConnection(url).also { opened.add(it) }
    }

    @Test
    fun theConnectionTestWaitsTenSecondsForEachRequest() = runTest {
        respondAll(200)
        val c = TimeoutReadingClient(baseUrl())
        assertTrue(c.testConnection().mqtt!!.isSuccess)
        assertEquals(2, c.opened.size)
        for (conn in c.opened) {
            assertEquals(10_000, conn.connectTimeout)
            assertEquals(10_000, conn.readTimeout)
        }
    }

    @Test
    fun aPublishStillGivesUpAfterThreeSeconds() = runTest {
        respondAll(200)
        val c = TimeoutReadingClient(baseUrl())
        assertTrue(c.publishMqtt("t", "p", retain = false))
        val conn = c.opened.single()
        assertEquals(3_000, conn.connectTimeout)
        assertEquals(3_000, conn.readTimeout)
    }

    // ── a pasted token ──────────────────────────────────────────────────────

    /**
     * A token copied from a wrapped note or message can carry a line break or
     * an invisible character. None can be part of a working token, and Android
     * refuses a line break inside a header value.
     */
    @Test
    fun aPastedTokenIsSentWithoutWhatNoTokenContains() = runTest {
        respondAll(200)
        // No-break space, zero-width space, BOM, Hangul filler, ellipsis, a tag character.
        val nonAscii = listOf(0xa0, 0x200b, 0xfeff, 0x3164, 0x2026, 0xe0001).map { String(Character.toChars(it)) }
        val strays = listOf("\n", "\r\n", "\t", " ", "\u0001", "\u007f") + nonAscii
        for (stray in strays) {
            requests.clear()
            assertTrue("pinged with ${stray.map { it.code }}", client("$TOKEN_LEFT$stray$TOKEN_RIGHT").ping().isSuccess)
            assertEquals("Bearer $TOKEN_LEFT$TOKEN_RIGHT", requests.single().auth)
        }
        requests.clear()
        assertTrue(client("${nonAscii[1]}$TOKEN_LEFT\r\n").publishMqtt("t", "p", retain = false))
        assertEquals("Bearer $TOKEN_LEFT", requests.single().auth)
    }

    @Test
    fun aTokenOfOnlyInvisibleCharactersIsNotConfigured() = runTest {
        val c = client(String(Character.toChars(0x200b)) + String(Character.toChars(0xfeff)))
        assertFalse(c.isConfigured())
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertTrue(c.ping().isFailure)
        assertTrue(c.probeMqttService().isFailure)
        assertTrue(requests.isEmpty())
    }

    // ── a header the HTTP stack refuses ─────────────────────────────────────

    /**
     * Refuses the bearer header as Android's HTTP stack refuses a bad value
     * (AOSP okhttp's `Headers.Builder.checkNameAndValue`): an
     * IllegalArgumentException with the whole value in its message.
     */
    private class HeaderRefusingClient(baseUrl: String) : HaClient(baseUrl, "$TOKEN_LEFT$TOKEN_RIGHT") {
        override fun openConnection(url: URL): HttpURLConnection = object : HttpURLConnection(url) {
            override fun setRequestProperty(key: String, value: String) {
                require(key != "Authorization") { "Unexpected char in header value: $value" }
                super.setRequestProperty(key, value)
            }

            override fun connect() = throw IOException("not reached by these tests")

            override fun disconnect() {}

            override fun usingProxy() = false
        }
    }

    private fun assertFailureLoggedWithoutToken(topic: String) {
        val logs = ShadowLog.getLogs()
        assertTrue("the failure is logged", logs.any { it.msg.contains("mqtt/publish $topic failed") })
        for (log in logs) {
            for (half in listOf(TOKEN_LEFT, TOKEN_RIGHT)) {
                assertFalse("log line carries the token: ${log.msg}", log.msg.contains(half))
                assertFalse("logged throwable carries the token", log.throwable?.stackTraceToString()?.contains(half) == true)
            }
        }
    }

    @Test
    fun aRefusedHeaderFailsThePublishRatherThanThrowing() = runTest {
        val c = HeaderRefusingClient(baseUrl())
        assertFalse(c.publishMqtt("bikeradar/ctl/battery", "p", retain = false))
        assertEquals(HaFailure.UNKNOWN, c.lastFailure)
        assertFailureLoggedWithoutToken("bikeradar/ctl/battery")
    }

    @Test
    fun aConnectionThatCannotBeOpenedFailsThePublish() = runTest {
        val c = object : HaClient(baseUrl(), "tok") {
            override fun openConnection(url: URL): HttpURLConnection = throw IOException("no connection")
        }
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.UNKNOWN, c.lastFailure)
    }

    /** `URI` accepts a non-numeric port, so the URL policy passes it; `URL` does not. */
    @Test
    fun aUrlTheHttpStackCannotParseFailsThePublish() = runTest {
        val c = HaClient("https://nas:abc", "tok")
        assertFalse(c.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.URL_INVALID, c.lastFailure)
    }

    @Test
    fun aTestRefusedByTheHeaderRulesCarriesNoToken() = runTest {
        val c = HeaderRefusingClient(baseUrl())
        val ping = c.ping()
        val probe = c.probeMqttService()
        assertEquals(HaFailure.UNKNOWN to "IllegalArgumentException", ping.cause())
        assertEquals(HaFailure.MQTT_FAILED to "IllegalArgumentException", probe.cause())
        for (r in listOf(ping, probe)) {
            val trace = r.exceptionOrNull()!!.stackTraceToString()
            for (half in listOf(TOKEN_LEFT, TOKEN_RIGHT)) assertFalse("failure carries the token: $trace", trace.contains(half))
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun probeMqttServiceReturnsFailureOnConnectionRefused() = runTest {
        val r = HaClient(deadPortUrl(), "tok").probeMqttService()
        assertTrue(r.isFailure)
    }

    @Test
    fun pingPropagatesCleartextRefusalWithoutOpeningASocket() = runTest {
        // 8.8.8.8 is a non-LAN host, so HaUrlPolicy refuses the cleartext
        // bearer token. ping() must surface that refusal as the failure
        // reason (distinct from a network error) and never hit the wire.
        val r = HaClient(baseUrl = "http://8.8.8.8", token = "tok").ping()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("Refused"))
        assertTrue(requests.isEmpty())
    }

    @Test
    fun probeMqttServicePropagatesCleartextRefusalWithoutOpeningASocket() = runTest {
        val r = HaClient(baseUrl = "http://8.8.8.8", token = "tok").probeMqttService()
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("Refused"))
        assertTrue(requests.isEmpty())
    }

    // ── the cause each test step carries to the screens ─────────────────────

    private fun Result<String>.cause(): Pair<HaFailure, String?> = (exceptionOrNull() as HaFailureException).let { it.failure to it.detail }

    @Test
    fun aPingCarriesItsCauseAndCode() = runTest {
        respondAll(401)
        assertEquals(HaFailure.AUTH to "401", client().ping().cause())
        respondAll(404)
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "404", client().ping().cause())
        respondAll(502)
        assertEquals(HaFailure.SERVER_ERROR to "502", client().ping().cause())
    }

    // ── what counts as Home Assistant answering ─────────────────────────────

    @Test
    fun aPingAnsweredWithTheDocumentedBodyIsHomeAssistant() = runTest {
        pingBody = """{"message": "API running."}"""
        assertTrue(client().ping().isSuccess)
    }

    @Test
    fun aPingAnsweredWithAnotherMessageIsStillHomeAssistant() = runTest {
        pingBody = """{"message": "API is up"}"""
        assertTrue(client().ping().isSuccess)
    }

    @Test
    fun aPingAnsweredWithAWebPageIsNotHomeAssistant() = runTest {
        pingBody = "<html><body>Router login</body></html>"
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", client().ping().cause())
    }

    @Test
    fun aPingAnsweredWithNothingIsNotHomeAssistant() = runTest {
        pingBody = ""
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", client().ping().cause())
    }

    @Test
    fun aPingAnsweredWithJsonLackingAMessageIsNotHomeAssistant() = runTest {
        pingBody = """{"status": "ok"}"""
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", client().ping().cause())
        pingBody = """{"message": 5}"""
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", client().ping().cause())
        pingBody = """["message"]"""
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", client().ping().cause())
    }

    /** The body is read up to 4 KB, far more than Home Assistant's answer. */
    @Test
    fun aPingBodyPastTheCapIsNotHomeAssistant() = runTest {
        pingBody = """{"message": "API running.", "pad": "${"x".repeat(4_000)}"}"""
        assertTrue("an answer under the cap is read whole", client().ping().isSuccess)
        pingBody = """{"message": "API running.", "pad": "${"x".repeat(5_000)}"}"""
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", client().ping().cause())
    }

    /** A real connection for a GET, whose read timeout is three seconds, whatever
     *  the client sets; `theConnectionTestWaitsTenSecondsForEachRequest` pins what
     *  it sets. */
    private class ShortReadConnection(url: URL, private val real: HttpURLConnection) : HttpURLConnection(url) {
        override fun setRequestMethod(method: String) {
            real.requestMethod = method
        }

        override fun setRequestProperty(key: String, value: String) = real.setRequestProperty(key, value)

        override fun setConnectTimeout(timeout: Int) {
            real.connectTimeout = timeout
        }

        override fun setReadTimeout(timeout: Int) {
            real.readTimeout = 3_000
        }

        override fun getResponseCode(): Int = real.responseCode

        override fun getInputStream(): InputStream = real.inputStream

        override fun connect() = real.connect()

        override fun disconnect() = real.disconnect()

        override fun usingProxy() = real.usingProxy()
    }

    /** Something answered 2xx, so a body that stops arriving is not an unreachable host. */
    @Test
    fun aPingWhoseBodyStopsArrivingIsNotHomeAssistant() = runTest {
        pingStalls = true
        val c = object : HaClient(baseUrl(), "tok") {
            override fun openConnection(url: URL): HttpURLConnection = ShortReadConnection(url, super.openConnection(url))
        }
        val r = c.ping()
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", r.cause())
        assertEquals("HTTP 200, body unreadable: SocketTimeoutException", r.exceptionOrNull()!!.message)
    }

    @Test
    fun aTestAnsweredByAWebPageSkipsTheMqttCheck() = runTest {
        pingBody = "<html></html>"
        val r = client().testConnection()
        assertEquals(HaFailure.NOT_HOME_ASSISTANT to "200", r.ping.cause())
        assertNull(r.mqtt)
        assertEquals(listOf("/api/"), requests.map { it.path })
    }

    @Test
    fun aPingThatCannotConnectCarriesTheExceptionsName() = runTest {
        assertEquals(HaFailure.HOST_UNREACHABLE to "ConnectException", HaClient(deadPortUrl(), "tok").ping().cause())
    }

    @Test
    fun aProbeCarriesItsCauseAndCode() = runTest {
        respondAll(404)
        assertEquals(HaFailure.MQTT_MISSING to "404", client().probeMqttService().cause())
        respondAll(403)
        assertEquals(HaFailure.MQTT_AUTH to "403", client().probeMqttService().cause())
        respondAll(503)
        assertEquals(HaFailure.MQTT_FAILED to "503", client().probeMqttService().cause())
    }

    @Test
    fun aProbeThatCannotConnectIsAFailedCheck() = runTest {
        assertEquals(HaFailure.MQTT_FAILED to "ConnectException", HaClient(deadPortUrl(), "tok").probeMqttService().cause())
    }

    @Test
    fun aRefusedUrlCarriesItsCauseOnEveryPath() = runTest {
        val wan = HaClient(baseUrl = "http://8.8.8.8", token = "tok")
        assertEquals(HaFailure.INSECURE_REFUSED to null, wan.ping().cause())
        assertEquals(HaFailure.INSECURE_REFUSED to null, wan.probeMqttService().cause())
        assertFalse(wan.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.INSECURE_REFUSED, wan.lastFailure)
        val malformed = HaClient(baseUrl = "homeassistant.local:8123", token = "tok")
        assertEquals(HaFailure.URL_INVALID to null, malformed.ping().cause())
        assertFalse(malformed.publishMqtt("t", "p", retain = false))
        assertEquals(HaFailure.URL_INVALID, malformed.lastFailure)
        assertTrue(requests.isEmpty())
    }

    /** A refusal's message names the rider's host, so the log takes the cause only. */
    @Test
    fun aRefusedPublishLogsItsCauseAndNotTheHost() = runTest {
        ShadowLog.clear()
        assertFalse(HaClient(baseUrl = "http://ha.example.org", token = "tok").publishMqtt("bikeradar/wan/battery", "p", retain = false))
        val logs = ShadowLog.getLogs()
        val lines = logs.map { it.msg }.filter { "mqtt/publish" in it }
        assertEquals(listOf("HA mqtt/publish bikeradar/wan/battery refused: INSECURE_REFUSED"), lines)
        for (log in logs) {
            assertFalse("log line carries the host: ${log.msg}", log.msg.contains("example.org"))
            assertFalse("logged throwable carries the host", log.throwable?.stackTraceToString()?.contains("example.org") == true)
        }
        assertTrue(requests.isEmpty())
    }

    /** A failed lookup's message names the host, so the log takes the class name only. */
    @Test
    fun aPublishThatCannotFindTheHostLogsNoHost() = runTest {
        ShadowLog.clear()
        val c = object : HaClient(baseUrl = "https://ha.example.org", token = "tok") {
            override fun openConnection(url: URL): HttpURLConnection = throw java.net.UnknownHostException("Unable to resolve host \"ha.example.org\"")
        }
        assertFalse(c.publishMqtt("bikeradar/dns/battery", "p", retain = false))
        val logs = ShadowLog.getLogs()
        assertEquals(listOf("HA mqtt/publish bikeradar/dns/battery failed: UnknownHostException"), logs.map { it.msg }.filter { "mqtt/publish" in it })
        for (log in logs) {
            assertFalse("log line carries the host: ${log.msg}", log.msg.contains("example.org"))
            assertFalse("logged throwable carries the host", log.throwable?.stackTraceToString()?.contains("example.org") == true)
        }
    }

    @Test
    fun publishClosePassEventDoesTwoWritesAndTagsEventType() = runTest {
        respondAll(200)
        val event = JSONObject().put("side", "left").put("clearance_m", 0.9)
        val ok = client().publishClosePassEvent("tail_unit_8", event)
        assertTrue(ok)
        assertEquals(2, requests.size)
        // Both writes carry the same payload with event_type added; one to the
        // base topic, one to /last. Inspect the bodies, not request order
        // (the two async writes race).
        val topics = requests.map { JSONObject(it.body).getString("topic") }.toSet()
        assertEquals(
            setOf("bikeradar/tail_unit_8/close_pass", "bikeradar/tail_unit_8/close_pass/last"),
            topics,
        )
        for (req in requests) {
            val sent = JSONObject(JSONObject(req.body).getString("payload"))
            assertEquals("close_pass", sent.getString("event_type"))
            assertEquals("left", sent.getString("side"))
        }
    }

    @Test
    fun publishClosePassEventReturnsFalseWhenOnlyTheRetainedWriteFails() = runTest {
        // Fail exactly the /last write, leaving the base-topic write at 200.
        // This pins the `&&` in `j1.await() && j2.await()`: a regression to
        // `||` would let one success mask the failure and report true.
        statusFor = { topic -> if (topic != null && topic.endsWith("/last")) 500 else 200 }
        val ok = client().publishClosePassEvent("tail_unit_8", JSONObject().put("k", "v"))
        assertFalse(ok)
        assertEquals(2, requests.size)
    }

    @Test
    fun publishRideEdgeDoesTwoWritesWithEdgeTypeAndTimestamp() = runTest {
        respondAll(200)
        val ok = client().publishRideEdge("started", EPOCH_ISO)
        assertTrue(ok)
        assertEquals(2, requests.size)
        val topics = requests.map { JSONObject(it.body).getString("topic") }.toSet()
        assertEquals(setOf("bikeradar/ride/edge", "bikeradar/ride/edge/last"), topics)
        for (req in requests) {
            val sent = JSONObject(JSONObject(req.body).getString("payload"))
            assertEquals("ride_started", sent.getString("event_type"))
            assertEquals(EPOCH_ISO, sent.getString("timestamp"))
        }
    }

    @Test
    fun publishRideEdgeReturnsFalseWhenOnlyTheRetainedWriteFails() = runTest {
        statusFor = { topic -> if (topic != null && topic.endsWith("/last")) 500 else 200 }
        assertFalse(client().publishRideEdge("ended", EPOCH_ISO))
        assertEquals(2, requests.size)
    }

    @Test
    fun publishBatteryDiscoveryPostsRetainedConfig() = runTest {
        respondAll(200)
        assertTrue(client().publishBatteryDiscovery("tail_unit_8", "Tail Unit 8"))
        val req = requests.single()
        val sent = JSONObject(req.body)
        assertEquals(
            "homeassistant/sensor/bikeradar_tail_unit_8_battery/config",
            sent.getString("topic"),
        )
        assertTrue(sent.getBoolean("retain"))
    }

    @Test
    fun publishClosePassDiscoveryReturnsFalseOnServerError() = runTest {
        respondAll(500)
        assertFalse(client().publishClosePassDiscovery("tail_unit_8", "Tail Unit 8"))
        assertEquals(1, requests.size)
    }

    @Test
    fun publishBatteryStatePostsPercentToStateTopic() = runTest {
        respondAll(200)
        assertTrue(client().publishBatteryState("tail_unit_8", 73))
        val sent = JSONObject(requests.single().body)
        assertEquals("bikeradar/tail_unit_8/battery", sent.getString("topic"))
        assertEquals("73", sent.getString("payload"))
    }

    @Test
    fun publishFrontModeDiscoveryAndStatePost() = runTest {
        respondAll(200)
        assertTrue(client().publishFrontModeDiscovery("front_cam_2", "Front Cam 2"))
        assertTrue(client().publishFrontModeState("front_cam_2", "Day Flash"))
        assertEquals(2, requests.size)
        assertEquals(
            "homeassistant/sensor/bikeradar_front_cam_2_front_mode/config",
            JSONObject(requests[0].body).getString("topic"),
        )
        val state = JSONObject(requests[1].body)
        assertEquals("bikeradar/front_cam_2/front_mode", state.getString("topic"))
        assertEquals("Day Flash", state.getString("payload"))
    }

    @Test
    fun cleanupStaleDiscoveryTopicsClearsAllWhenServerAccepts() = runTest {
        respondAll(200)
        assertTrue(client().cleanupStaleDiscoveryTopics(listOf("tail_unit_8")))
        // Retiring a config means a retained EMPTY payload; anything else
        // leaves the entity in the rider's Home Assistant as unavailable.
        assertTrue(requests.all { JSONObject(it.body).getString("payload").isEmpty() })
        assertTrue(requests.all { JSONObject(it.body).getBoolean("retain") })

        // Every family the app has ever published must be retired, not just
        // battery: by the time the namespace changed it also published
        // light mode, close-pass events and the ride-summary sensors, and
        // an unretired config is what leaves a permanently unavailable
        // entity beside the new one.
        val topics = requests.map { JSONObject(it.body).getString("topic") }
        assertTrue("battery", topics.contains("homeassistant/sensor/varia_tail_unit_8_battery/config"))
        assertTrue("front mode", topics.contains("homeassistant/sensor/varia_tail_unit_8_front_mode/config"))
        assertTrue("close pass", topics.contains("homeassistant/event/varia_tail_unit_8_close_pass/config"))
        assertTrue("a ride stat", topics.contains("homeassistant/sensor/varia_tail_unit_8_alerts_per_km/config"))
        // 2 pre-namespace battery configs; 16 legacy ones (battery, front
        // mode, close pass, and 13 ride stats: 11 published now, 2 dropped);
        // the 2 dropped ride stats under the current namespace; the old
        // ride-summary state; 2 probe topics. The legacy list includes the
        // passed count, which that namespace never published.
        assertEquals(23, requests.size)
    }

    /** A sensor no longer published has to be retired under each namespace
     *  that published it, or it stays in Home Assistant as unavailable. */
    @Test
    fun theCleanupRetiresTheRideSensorsNoLongerPublished() = runTest {
        respondAll(200)
        assertTrue(client().cleanupStaleDiscoveryTopics(listOf("tail_unit_8")))
        val sent = requests.map { JSONObject(it.body) }
        for (topic in listOf(
            "homeassistant/sensor/varia_tail_unit_8_min_lateral_clearance_m/config",
            "homeassistant/sensor/varia_tail_unit_8_close_pass_conversion_rate/config",
            "homeassistant/sensor/bikeradar_tail_unit_8_min_lateral_clearance_m/config",
            "homeassistant/sensor/bikeradar_tail_unit_8_close_pass_conversion_rate/config",
        )) {
            val write = sent.single { it.getString("topic") == topic }
            assertEquals(topic, "", write.getString("payload"))
            assertTrue(topic, write.getBoolean("retain"))
        }
        assertTrue(client().publishRideSummaryDiscovery("tail_unit_8", "Tail Unit 8"))
        val configured = requests.drop(sent.size).map { JSONObject(it.body).getString("topic") }
        assertTrue(configured.none { "min_lateral" in it || "conversion_rate" in it })
    }

    @Test
    fun cleanupStaleDiscoveryTopicsReturnsFalseWhenAnyWriteFails() = runTest {
        respondAll(500)
        assertFalse(client().cleanupStaleDiscoveryTopics(listOf("tail_unit_8")))
    }

    @Test
    fun publishRideSummaryDiscoveryPostsElevenRetainedSensors() = runTest {
        respondAll(200)
        assertTrue(client().publishRideSummaryDiscovery("tail_unit_8", "Tail Unit 8"))
        assertEquals(11, requests.size)
        assertTrue(requests.all { JSONObject(it.body).getBoolean("retain") })
    }

    @Test
    fun theCountsOfVehiclesAreNamedForWhatTheyCount() = runTest {
        // The state keys are what a rider's automations read, so only the
        // display names moved. A new install builds its entity ids from them;
        // an existing install keeps the ids its registry already holds.
        respondAll(200)
        assertTrue(client().publishRideSummaryDiscovery("tail_unit_8", "Tail Unit 8"))
        val byField = requests.map { JSONObject(it.body) }.associateBy { it.getString("topic").substringAfterLast("tail_unit_8_").removeSuffix("/config") }
        fun name(field: String) = JSONObject(byField.getValue(field).getString("payload")).getString("name")
        assertEquals("Vehicles detected behind", name("overtakes_total"))
        assertEquals("Vehicles passed (approx.)", name("vehicles_passed"))
    }

    @Test
    fun theVehiclesPassedSensorReadsItsOwnKeyAndIsUnknownWithoutIt() = runTest {
        respondAll(200)
        assertTrue(client().publishRideSummaryDiscovery("tail_unit_8", "Tail Unit 8"))
        val config = requests.map { JSONObject(it.body) }
            .single { it.getString("topic") == "homeassistant/sensor/bikeradar_tail_unit_8_vehicles_passed/config" }
        val payload = JSONObject(config.getString("payload"))
        assertEquals("bikeradar_tail_unit_8_vehicles_passed", payload.getString("unique_id"))
        assertEquals("bikeradar/tail_unit_8/ride_summary/state", payload.getString("state_topic"))
        assertEquals("{{ value_json.vehicles_passed | default('None') }}", payload.getString("value_template"))
        assertEquals("total_increasing", payload.getString("state_class"))
    }

    /** Older versions left a retained copy on the topic without `/state`; no
     *  sensor may read it, for its state or its attributes. */
    @Test
    fun everyRideSummarySensorReadsTheStateTopic() = runTest {
        respondAll(200)
        assertTrue(client().publishRideSummaryDiscovery("tailunit", "Tail Unit"))
        val configs = requests.map { JSONObject(JSONObject(it.body).getString("payload")) }
        assertEquals(11, configs.size)
        for (c in configs) {
            assertEquals("bikeradar/tailunit/ride_summary/state", c.getString("state_topic"))
            assertEquals("bikeradar/tailunit/ride_summary/state", c.getString("json_attributes_topic"))
        }
    }

    /** A retained summary is replayed whenever Home Assistant resubscribes, and
     *  every message restarts the sensors' 600 s expiry, so a retained one
     *  shows the last ride for ten minutes after each restart. */
    @Test
    fun theRideSummaryStateIsNotRetained() = runTest {
        respondAll(200)
        assertTrue(client().publishRideSummaryState("tailunit", RideStatsAccumulator().snapshot()))
        val sent = JSONObject(requests.single().body)
        assertEquals("bikeradar/tailunit/ride_summary/state", sent.getString("topic"))
        assertFalse(sent.getBoolean("retain"))
    }

    /** The retained copy older versions left is emptied, so a sensor not yet
     *  pointed at the new topic has no ride to replay. */
    @Test
    fun theCleanupEmptiesTheRideSummaryOlderVersionsRetained() = runTest {
        respondAll(200)
        assertTrue(client().cleanupStaleDiscoveryTopics(listOf("tailunit")))
        val old = requests.map { JSONObject(it.body) }.single { it.getString("topic") == "bikeradar/tailunit/ride_summary" }
        assertEquals("", old.getString("payload"))
        assertTrue(old.getBoolean("retain"))
    }

    @Test
    fun publishRideSummaryStateSerialisesFullSnapshot() = runTest {
        respondAll(200)
        val snapshot = RideStatsSnapshot(
            overtakesTotal = 12,
            closePassCount = 3,
            grazingCount = 2,
            hgvClosePassCount = 1,
            peakClosingKmh = 47,
            closingSpeedP90Kmh = 39,
            distanceRiddenKm = 9.4f,
            exposureSeconds = 320,
            tightestPass = TightestPass(
                tsMs = 1_716_534_000_000L,
                side = ClosePassDetector.Side.LEFT,
                vehicleSize = VehicleSize.TRUCK,
                clearanceM = 0.85f,
                closingKmh = 47,
                rangeYM = 2.1f,
            ),
            rideStartedAtMs = 1_716_533_000_000L,
            alertsPerKm = 0.32f,
            alertsPerHourOfRide = 11.3f,
            closePassesCounted = true,
            vehiclesPassed = 5,
        )
        assertTrue(client().publishRideSummaryState("tail_unit_8", snapshot))
        val sent = JSONObject(JSONObject(requests.single().body).getString("payload"))
        assertEquals(12, sent.getInt("overtakes_total"))
        assertEquals(5, sent.getInt("vehicles_passed"))
        assertEquals(3, sent.getInt("close_pass_count"))
        assertEquals(2, sent.getInt("grazing_count"))
        assertEquals(1, sent.getInt("hgv_close_pass_count"))
        assertEquals(47, sent.getInt("peak_closing_kmh"))
        assertEquals(0.32, sent.getDouble("alerts_per_km"), 1e-4)
        assertEquals(11.3, sent.getDouble("alerts_per_hour_of_ride"), 1e-4)
        val tightest = sent.getJSONObject("tightest_pass")
        assertEquals("left", tightest.getString("side"))
        assertEquals("TRUCK", tightest.getString("vehicle_size"))
    }

    @Test
    fun publishRideSummaryStateOmitsNullableFieldsWhenAbsent() = runTest {
        respondAll(200)
        val snapshot = RideStatsSnapshot(
            overtakesTotal = 0,
            closePassCount = 0,
            grazingCount = 0,
            hgvClosePassCount = 0,
            peakClosingKmh = null,
            closingSpeedP90Kmh = null,
            distanceRiddenKm = 0f,
            exposureSeconds = 0,
            tightestPass = null,
            rideStartedAtMs = 1_716_533_000_000L,
            alertsPerKm = null,
            alertsPerHourOfRide = null,
        )
        assertTrue(client().publishRideSummaryState("tail_unit_8", snapshot))
        val sent = JSONObject(JSONObject(requests.single().body).getString("payload"))
        assertFalse(sent.has("peak_closing_kmh"))
        assertFalse(sent.has("closing_speed_p90_kmh"))
        assertFalse(sent.has("tightest_pass"))
        assertFalse(sent.has("alerts_per_km"))
        assertFalse(sent.has("alerts_per_hour_of_ride"))
        // No passed figure is not a zero: the sensor reads Unknown.
        assertFalse(sent.has("vehicles_passed"))
    }

    @Test
    fun aPassedCountOfZeroIsPublishedAsZero() = runTest {
        respondAll(200)
        val snapshot = RideStatsSnapshot(
            overtakesTotal = 4,
            closePassCount = 0,
            grazingCount = 0,
            hgvClosePassCount = 0,
            peakClosingKmh = null,
            closingSpeedP90Kmh = null,
            distanceRiddenKm = 0f,
            exposureSeconds = 0,
            tightestPass = null,
            rideStartedAtMs = 1_716_533_000_000L,
            alertsPerKm = null,
            alertsPerHourOfRide = null,
            vehiclesPassed = 0,
        )
        assertTrue(client().publishRideSummaryState("tail_unit_8", snapshot))
        val sent = JSONObject(JSONObject(requests.single().body).getString("payload"))
        assertEquals(0, sent.getInt("vehicles_passed"))
    }

    private companion object {
        // Opaque ISO timestamp fixture; publishRideEdge passes it through
        // verbatim, so the exact instant is irrelevant to the round-trip.
        const val EPOCH_ISO = "1970-01-01T00:00:00Z"

        const val TOKEN_LEFT = "leftHalfOfToken"
        const val TOKEN_RIGHT = "rightHalfOfToken"
    }
}
