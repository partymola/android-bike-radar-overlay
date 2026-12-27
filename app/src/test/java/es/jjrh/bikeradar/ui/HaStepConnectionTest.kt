// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.net.httpserver.HttpServer
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.HaIntent
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ComposeTeardownDrain
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.accessibleText
import es.jjrh.bikeradar.testutil.drawnText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Setup's Home Assistant test reports the MQTT integration as well as the
 * connection, as Settings does: a Home Assistant without MQTT answers the
 * ping, then nothing the app publishes arrives. Driven through the real
 * step against a loopback Home Assistant, so the wiring is what is tested.
 */
@RunWith(AndroidJUnit4::class)
class HaStepConnectionTest {

    @get:Rule(order = 0)
    val drain = ComposeTeardownDrain()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var server: HttpServer

    /** Status for the MQTT probe; the ping always answers 200. */
    @Volatile private var probeStatus = 200

    /** When set, the ping counts down [pingArrived] and waits for this before answering. */
    @Volatile private var pingHeld: CountDownLatch? = null
    private val pingArrived = CountDownLatch(1)

    private val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestURI.path == "/api/") {
                pingArrived.countDown()
                pingHeld?.await(5, TimeUnit.SECONDS)
            }
            val code = if (exchange.requestURI.path == "/api/") 200 else probeStatus
            val body = (if (exchange.requestURI.path == "/api/") """{"message": "API running."}""" else "{}").toByteArray()
            exchange.sendResponseHeaders(code, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun testFromSetup() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply { haIntent = HaIntent.YES }
        compose.setContent { UiTheme { HaStep(onNext = {}, prefs = prefs) } }
        compose.onNodeWithText("Test connection").performScrollTo().performClick()
    }

    private val tokenField get() = compose.onNode(hasContentDescription("Long-lived access token") and hasSetTextAction())

    /** Scrolls the field into view first: the button's nearest scroller is the field's own. */
    private fun tapTokenEye(label: String) {
        tokenField.performScrollTo()
        compose.onNodeWithContentDescription(label).performClick()
    }

    // Chips render upper case.
    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text, substring = true, ignoreCase = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun aWorkingMqttIntegrationIsReported() {
        testFromSetup()
        waitForText("MQTT: ready")
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertExists()
    }

    @Test
    fun aMissingMqttIntegrationIsReported() {
        probeStatus = 404
        testFromSetup()
        waitForText("MQTT: not found in HA")
        compose.onNodeWithText("Home Assistant answers, but MQTT may not be set up in it.", substring = true).assertExists()
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertExists()
    }

    @Test
    fun editingTheAddressAfterATestClearsBothChips() {
        testFromSetup()
        waitForText("MQTT: ready")
        compose.onNodeWithText(baseUrl).performTextReplacement("$baseUrl/")
        compose.onNodeWithText("MQTT: ready", ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
    }

    /** Both what is drawn and what accessibility services are given. */
    @Test
    fun theTokenIsMaskedForAccessibilityUntilShown() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply { haIntent = HaIntent.YES }
        compose.setContent { UiTheme { HaStep(onNext = {}, prefs = prefs) } }
        assertEquals("•••", drawnText(tokenField))
        assertEquals("•••", accessibleText(tokenField))
        // No character is shown as it is typed, and the mask keeps up.
        tokenField.performTextInput("x")
        assertEquals("••••", drawnText(tokenField))
        assertEquals("••••", accessibleText(tokenField))
        tapTokenEye("Show token")
        assertEquals("tokx", drawnText(tokenField))
        assertEquals("tokx", accessibleText(tokenField))
        tapTokenEye("Hide token")
        assertEquals("••••", drawnText(tokenField))
        assertEquals("••••", accessibleText(tokenField))
    }

    /** Changing one's mind forgets what was typed as well as what was saved. */
    @Test
    fun changingTheChoiceAndComingBackStartsEmpty() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply { haIntent = HaIntent.YES }
        compose.setContent { UiTheme { HaStep(onNext = {}, prefs = prefs) } }
        compose.onNodeWithText(baseUrl).performTextReplacement("https://typed.example")
        tokenField.performTextReplacement("typed")
        compose.onNodeWithText("Using Home Assistant · change").performClick()
        compose.onNodeWithText("I use Home Assistant").performClick()
        for (label in listOf("Base URL", "Long-lived access token")) {
            val field = compose.onNode(hasContentDescription(label) and hasSetTextAction()).fetchSemanticsNode()
            assertEquals("", field.config[SemanticsProperties.EditableText].text)
        }
        assertFalse(HaCredentials(app).isConfigured())
    }

    @Test
    fun changingTheChoiceHidesTheNextTokenTyped() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply { haIntent = HaIntent.YES }
        compose.setContent { UiTheme { HaStep(onNext = {}, prefs = prefs) } }
        tapTokenEye("Show token")
        compose.onNodeWithText("Using Home Assistant · change").performScrollTo().performClick()
        compose.onNodeWithText("I use Home Assistant").performClick()
        tokenField.performTextReplacement("typed")
        assertEquals("•••••", accessibleText(tokenField))
    }

    @Test
    fun editingTheTokenAfterATestClearsBothChips() {
        testFromSetup()
        waitForText("MQTT: ready")
        tapTokenEye("Show token")
        compose.onNodeWithText("tok").performTextReplacement("other")
        compose.onNodeWithText("MQTT: ready", ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
    }

    @Test
    fun movingTheCursorKeepsTheResult() {
        testFromSetup()
        waitForText("MQTT: ready")
        tokenField.performTextInputSelection(TextRange(1))
        compose.waitForIdle()
        assertEquals(TextRange(1), tokenField.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        compose.onNodeWithText("MQTT: ready", ignoreCase = true).assertExists()
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertExists()
    }

    @Test
    fun anEmptyTokenCannotBeTested() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply { haIntent = HaIntent.YES }
        compose.setContent { UiTheme { HaStep(onNext = {}, prefs = prefs) } }
        compose.onNodeWithText("Test connection").assertIsEnabled()
        tokenField.performTextReplacement("   ")
        compose.onNodeWithText("Test connection").assertIsNotEnabled()
    }

    /** The result belongs to the address that was tested, not the one typed since. */
    @Test
    fun anAddressEditedWhileTheTestRunsIsNeitherReportedNorSaved() {
        pingHeld = CountDownLatch(1)
        testFromSetup()
        assertTrue(pingArrived.await(5, TimeUnit.SECONDS))
        compose.onNodeWithText(baseUrl).performTextReplacement("http://127.0.0.1:1")
        pingHeld!!.countDown()
        waitForText("Test connection")
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("MQTT: ready", ignoreCase = true).assertDoesNotExist()
        assertEquals(baseUrl, HaCredentials(app).baseUrl)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    /** The token likewise. */
    @Test
    fun aTokenEditedWhileTheTestRunsIsNeitherReportedNorSaved() {
        pingHeld = CountDownLatch(1)
        testFromSetup()
        assertTrue(pingArrived.await(5, TimeUnit.SECONDS))
        tapTokenEye("Show token")
        compose.onNodeWithText("tok").performTextReplacement("other")
        pingHeld!!.countDown()
        waitForText("Test connection")
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
        assertEquals("tok", HaCredentials(app).token)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    private fun waitForAVerifiedTime() {
        // The chips first: reading the screen is what runs its main thread.
        waitForText("MQTT: ready")
        compose.waitUntil(timeoutMillis = 5_000) { Prefs(app).haLastValidatedEpochMs > 0L }
    }

    /** The verified time belongs to what was tested, not to what is saved after it. */
    @Test
    fun anAddressEditedAfterATestLosesItsVerifiedTimeOnContinue() {
        testFromSetup()
        waitForAVerifiedTime()
        compose.onNodeWithText(baseUrl).performTextReplacement("http://127.0.0.1:1")
        compose.onNodeWithText("Continue").performClick()
        assertEquals("http://127.0.0.1:1", HaCredentials(app).baseUrl)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    @Test
    fun aTokenEditedAfterATestLosesItsVerifiedTimeOnContinue() {
        testFromSetup()
        waitForAVerifiedTime()
        tapTokenEye("Show token")
        compose.onNodeWithText("tok").performTextReplacement("other")
        compose.onNodeWithText("Continue").performClick()
        assertEquals("other", HaCredentials(app).token)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    @Test
    fun continuingWithWhatWasTestedKeepsItsVerifiedTime() {
        testFromSetup()
        waitForAVerifiedTime()
        val verifiedAt = Prefs(app).haLastValidatedEpochMs
        compose.onNodeWithText("Continue").performClick()
        assertEquals(verifiedAt, Prefs(app).haLastValidatedEpochMs)
    }

    /** How many times the step moved on. */
    private var nexts = 0

    private fun continueWith(url: String): Boolean {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply { haIntent = HaIntent.YES }
        compose.setContent { UiTheme { HaStep(onNext = { nexts += 1 }, prefs = prefs) } }
        compose.onNodeWithText("Skip for now").assertDoesNotExist()
        compose.onNodeWithText(baseUrl).performTextReplacement(url)
        compose.onNodeWithText("Continue").performClick()
        compose.waitForIdle()
        return nexts == 1
    }

    /** Settings refuses to save these, and every publish would refuse them too. */
    @Test
    fun aCleartextAddressOutsideTheHomeNetworkIsNotSavedOnContinue() {
        assertFalse(continueWith("http://example.com:8123"))
        assertEquals(baseUrl, HaCredentials(app).baseUrl)
        waitForText("URL: HTTPS needed")
    }

    @Test
    fun aMalformedAddressIsNotSavedOnContinue() {
        assertFalse(continueWith("homeassistant.local:8123"))
        assertEquals(baseUrl, HaCredentials(app).baseUrl)
        waitForText("URL: not valid")
    }

    /** Continue cannot get past a refused address, so setup offers the way on it offers empty fields. */
    @Test
    fun aRefusedAddressOffersSkipForNowUntilItIsEdited() {
        continueWith("http://example.com:8123")
        compose.onNodeWithText("Skip for now").assertExists()
        compose.onNodeWithText("http://example.com:8123").performTextReplacement("https://example.com:8123")
        compose.onNodeWithText("Skip for now").assertDoesNotExist()
    }

    /** Continue sits in the footer, so on a short screen the refusal it raises is scrolled to. */
    @Test
    @Config(qualifiers = "w360dp-h480dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aRefusalOnAShortScreenIsBroughtIntoView() {
        continueWith("http://example.com:8123")
        compose.onNodeWithText("URL: HTTPS needed", ignoreCase = true).assertIsDisplayed()
        compose.onNodeWithText("Not saved, and nothing was sent.", substring = true).assertIsDisplayed()
    }

    @Test
    fun skippingAfterARefusalMovesOnAndSavesNothing() {
        assertFalse(continueWith("homeassistant.local:8123"))
        compose.onNodeWithText("Skip for now").performClick()
        assertEquals(1, nexts)
        assertEquals(baseUrl, HaCredentials(app).baseUrl)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    @Test
    fun anUntestedAddressThePolicyAcceptsIsSavedOnContinue() {
        assertTrue(continueWith("http://homeassistant.local:8123"))
        assertEquals("http://homeassistant.local:8123", HaCredentials(app).baseUrl)
    }

    @Test
    fun anUntestedAddressWithNoDotIsSavedOnContinue() {
        assertTrue(continueWith("http://nas:8123"))
        assertEquals("http://nas:8123", HaCredentials(app).baseUrl)
    }

    /** Coming back to the step and leaving it unedited has tested nothing new, and changed nothing. */
    @Test
    fun continuingUnchangedOnALaterVisitKeepsItsVerifiedTime() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app).apply {
            haIntent = HaIntent.YES
            haLastValidatedEpochMs = 1_234L
        }
        compose.setContent { UiTheme { HaStep(onNext = {}, prefs = prefs) } }
        compose.onNodeWithText("Continue").performClick()
        assertEquals(1_234L, Prefs(app).haLastValidatedEpochMs)
        assertNull("told a tested connection was not tested", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun continuingWithWhatWasJustTestedSaysNothing() {
        testFromSetup()
        waitForAVerifiedTime()
        compose.onNodeWithText("Continue").performClick()
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun continuingWithAnUntestedAddressSaysItWasNotTested() {
        assertTrue(continueWith("http://nas:8123"))
        assertEquals("Saved without testing", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun continuingAfterEditingWhatWasTestedSaysItWasNotTested() {
        testFromSetup()
        waitForAVerifiedTime()
        compose.onNodeWithText(baseUrl).performTextReplacement("http://nas:8123")
        compose.onNodeWithText("Continue").performClick()
        assertEquals("Saved without testing", ShadowToast.getTextOfLatestToast())
    }

    /** The step sends the rider to Home Assistant for a token, so Android can recreate the screen half typed. */
    @Test
    fun typedFieldsSurviveRecreation() {
        val restore = StateRestorationTester(compose)
        restore.setContent { UiTheme { HaStep(onNext = {}, prefs = Prefs(app).apply { haIntent = HaIntent.YES }) } }
        compose.onNode(hasContentDescription("Base URL") and hasSetTextAction()).performTextReplacement("https://typed.example")
        tokenField.performTextReplacement("typed")
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("https://typed.example").assertExists()
        tapTokenEye("Show token")
        assertEquals("typed", accessibleText(tokenField))
        assertEquals("typed", drawnText(tokenField))
    }
}
