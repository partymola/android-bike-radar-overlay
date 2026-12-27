// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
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
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.net.httpserver.HttpServer
import es.jjrh.bikeradar.HaClient
import es.jjrh.bikeradar.HaFailure
import es.jjrh.bikeradar.HaFamily
import es.jjrh.bikeradar.HaHealth
import es.jjrh.bikeradar.HaHealthBus
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ComposeTeardownDrain
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import es.jjrh.bikeradar.testutil.accessibleText
import es.jjrh.bikeradar.testutil.drawnText
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowDialog
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Settings' Test and save reports the MQTT integration from the shared
 * connection test, driven through the real screen against a loopback Home
 * Assistant. The setup half is `HaStepConnectionTest`.
 */
@RunWith(AndroidJUnit4::class)
class SettingsHaConnectionTest {

    @get:Rule(order = 0)
    val drain = ComposeTeardownDrain()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var server: HttpServer

    /** When set, the ping counts down [pingArrived] and waits for this before answering. */
    @Volatile private var pingHeld: CountDownLatch? = null

    @Volatile private var pingStatus = 200

    @Volatile private var probeStatus = 404
    private val pingArrived = CountDownLatch(1)

    private val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        HaHealthBus.reset()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestURI.path == "/api/") {
                pingArrived.countDown()
                pingHeld?.await(5, TimeUnit.SECONDS)
            }
            val code = if (exchange.requestURI.path == "/api/") pingStatus else probeStatus
            val body = (if (exchange.requestURI.path == "/api/") """{"message": "API running."}""" else "{}").toByteArray()
            exchange.sendResponseHeaders(code, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        HaHealthBus.reset()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun openSettings() {
        HaCredentials(app).save(baseUrl, "tok")
        val prefs = Prefs(app)
        compose.setContent { SettingsHa(rememberNavController(), prefs) }
    }

    // Chips render upper case.
    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text, substring = true, ignoreCase = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun aMissingMqttIntegrationIsReported() {
        openSettings()
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
        waitForText("MQTT: not found in HA")
    }

    /** A publish calls the endpoint the test's MQTT check calls, so a 404 there reads the same. */
    @Test
    fun aPublishThatFindsNoMqttShowsTheMqttCauseOnTheCard() {
        // Saved first: a change of credentials forgets every outcome.
        HaCredentials(app).save(baseUrl, "tok")
        val client = HaClient(baseUrl, "tok")
        assertFalse(runBlocking { client.publishMqtt("bikeradar/x/battery", "88", retain = true) })
        HaHealthBus.reportError(HaFamily.BATTERY, "battery publish failed", client.lastFailure ?: HaFailure.UNKNOWN)
        openSettings()
        compose.onNodeWithText("Last error: MQTT: not found in HA").assertExists()
        compose.onNodeWithText("Last error: HA: not at that URL").assertDoesNotExist()
    }

    private fun retestAfterAFailedRide() {
        HaCredentials(app).save(baseUrl, "tok")
        HaHealthBus.reportError(HaFamily.BATTERY, "battery publish failed", HaFailure.HOST_UNREACHABLE)
        openSettings()
        compose.onNodeWithText("Last error: HA: unreachable").assertExists()
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
    }

    /** The test's MQTT check is a publish that worked, so an older failure no longer describes these values. */
    @Test
    fun aPassingRetestOfTheSameValuesClearsTheLastError() {
        probeStatus = 200
        retestAfterAFailedRide()
        waitForText("MQTT: ready")
        compose.onNodeWithText("Last error", substring = true).assertDoesNotExist()
        assertEquals(HaHealth.Unknown, HaHealthBus.state.value)
    }

    @Test
    fun aRetestWhoseMqttCheckFailsKeepsTheLastError() {
        retestAfterAFailedRide()
        waitForText("MQTT: not found in HA")
        compose.onNodeWithText("Last error: HA: unreachable").assertExists()
    }

    @Test
    fun aFailedTestSavesNothing() {
        pingStatus = 401
        openSettings()
        compose.onNodeWithContentDescription("Show token").performClick()
        compose.onNodeWithText("tok").performTextReplacement("other")
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
        waitForText("HA: token rejected")
        assertEquals("tok", HaCredentials(app).token)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    private val tokenField get() = compose.onNode(hasContentDescription("Long-lived access token") and hasSetTextAction())

    /** Both what is drawn and what accessibility services are given. */
    @Test
    fun theTokenIsMaskedForAccessibilityUntilShown() {
        openSettings()
        assertEquals("•••", drawnText(tokenField))
        assertEquals("•••", accessibleText(tokenField))
        // No character is shown as it is typed, and the mask keeps up.
        tokenField.performTextInput("x")
        assertEquals("••••", drawnText(tokenField))
        assertEquals("••••", accessibleText(tokenField))
        // A password manager is still given the token itself.
        assertEquals("tokx", tokenField.fetchSemanticsNode().config[SemanticsProperties.FillableData].textValue.toString())
        compose.onNodeWithContentDescription("Show token").performClick()
        assertEquals("tokx", drawnText(tokenField))
        assertEquals("tokx", accessibleText(tokenField))
        // Shown, a selection still offers no copy or cut.
        tokenField.performTextInputSelection(TextRange(0, 2))
        val shown = tokenField.fetchSemanticsNode().config
        assertEquals(TextRange(0, 2), shown[SemanticsProperties.TextSelectionRange])
        assertFalse(SemanticsActions.CopyText in shown || SemanticsActions.CutText in shown)
        compose.onNodeWithContentDescription("Hide token").performClick()
        assertEquals("••••", drawnText(tokenField))
        assertEquals("••••", accessibleText(tokenField))
    }

    @Test
    fun anEmptyTokenCanBeNeitherTestedNorSaved() {
        openSettings()
        compose.onNodeWithText("Test and save").assertIsEnabled()
        tokenField.performTextReplacement("   ")
        compose.onNodeWithText("Test and save").assertIsNotEnabled()
        compose.onNodeWithText("Save without testing").assertIsNotEnabled()
    }

    /** Taps the screen's Clear button and waits until its dialog takes a tap. */
    private fun askToClear() {
        compose.onNodeWithText("Clear HA configuration").performScrollTo().performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    private val inDialog = hasAnyAncestor(isDialog())

    @Test
    fun clearingAsksFirstAndSaysWhatGoes() {
        openSettings()
        askToClear()
        compose.onNodeWithText("Clear HA configuration?").assertExists()
        compose.onNodeWithText(
            "The app forgets your URL and token and stops sending to Home Assistant. " +
                "To connect again you'll need to enter both.",
        ).assertExists()
        assertTrue(HaCredentials(app).isConfigured())
    }

    @Test
    fun cancellingTheClearKeepsTheConfiguration() {
        openSettings()
        askToClear()
        compose.onNode(hasText("Cancel") and inDialog).performClick()
        compose.onNodeWithText("Clear HA configuration?").assertDoesNotExist()
        assertEquals("tok", HaCredentials(app).token)
        compose.onNodeWithText(baseUrl).assertExists()
    }

    @Test
    fun clearingEmptiesBothFieldsAndTheStore() {
        openSettings()
        compose.onNodeWithText(baseUrl).performTextReplacement("https://typed.example")
        tokenField.performTextReplacement("typed")
        askToClear()
        compose.onNode(hasText("Clear HA configuration") and inDialog).performClick()
        compose.onNodeWithText("Clear HA configuration?").assertDoesNotExist()
        for (label in listOf("Base URL", "Long-lived access token")) {
            val field = compose.onNode(hasContentDescription(label) and hasSetTextAction()).fetchSemanticsNode()
            assertEquals("", field.config[SemanticsProperties.EditableText].text)
        }
        assertFalse(HaCredentials(app).isConfigured())
    }

    @Test
    fun theClearQuestionSurvivesRecreation() {
        HaCredentials(app).save(baseUrl, "tok")
        val restore = StateRestorationTester(compose)
        restore.setContent { SettingsHa(rememberNavController(), Prefs(app)) }
        askToClear()
        restore.emulateSavedInstanceStateRestore()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithText("Clear HA configuration?").assertExists()
        assertTrue(HaCredentials(app).isConfigured())
        compose.onNode(hasText("Clear HA configuration") and inDialog).performClick()
        compose.waitForIdle()
        assertFalse(HaCredentials(app).isConfigured())
    }

    @Test
    fun backClosesTheClearQuestionAndKeepsTheConfiguration() {
        openSettings()
        askToClear()
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Clear HA configuration?").assertDoesNotExist()
        assertEquals("tok", HaCredentials(app).token)
    }

    /** The answer to a test still running must not bring the cleared values back. */
    @Test
    fun clearingWhileATestRunsLeavesNothingSaved() {
        pingHeld = CountDownLatch(1)
        openSettings()
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
        assertTrue(pingArrived.await(5, TimeUnit.SECONDS))
        askToClear()
        compose.onNode(hasText("Clear HA configuration") and inDialog).performClick()
        pingHeld!!.countDown()
        waitForText("Test and save")
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("MQTT: not found in HA", ignoreCase = true).assertDoesNotExist()
        assertFalse(HaCredentials(app).isConfigured())
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    @Test
    fun editingTheTokenAfterATestClearsTheResult() {
        openSettings()
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
        waitForText("MQTT: not found in HA")
        compose.onNodeWithContentDescription("Show token").performClick()
        compose.onNodeWithText("tok").performTextReplacement("other")
        compose.onNodeWithText("MQTT: not found in HA", ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
    }

    /** What the rider has typed, and whether the token is shown, outlive the activity being recreated. */
    @Test
    fun typedFieldsSurviveRecreation() {
        HaCredentials(app).save(baseUrl, "tok")
        val restore = StateRestorationTester(compose)
        restore.setContent { SettingsHa(rememberNavController(), Prefs(app)) }
        compose.onNodeWithText(baseUrl).performTextReplacement("https://typed.example")
        compose.onNodeWithContentDescription("Show token").performClick()
        compose.onNodeWithText("tok").performTextReplacement("typed")
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("https://typed.example").assertExists()
        assertEquals("typed", accessibleText(tokenField))
        assertEquals("typed", drawnText(tokenField))
    }

    /** The same check setup's Continue runs. */
    @Test
    fun aCleartextAddressOutsideTheHomeNetworkIsNotSavedWithoutTesting() {
        openSettings()
        compose.onNodeWithText(baseUrl).performTextReplacement("http://example.com:8123")
        compose.onNodeWithText("Save without testing").performScrollTo().performClick()
        waitForText("URL: HTTPS needed")
        assertEquals(baseUrl, HaCredentials(app).baseUrl)
    }

    /** The result belongs to the address that was tested, not the one typed since. */
    @Test
    fun anAddressEditedWhileTheTestRunsIsNeitherReportedNorSaved() {
        pingHeld = CountDownLatch(1)
        openSettings()
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
        assertTrue(pingArrived.await(5, TimeUnit.SECONDS))
        compose.onNodeWithText(baseUrl).performTextReplacement("http://127.0.0.1:1")
        pingHeld!!.countDown()
        waitForText("Test and save")
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("MQTT: not found in HA", ignoreCase = true).assertDoesNotExist()
        assertEquals(baseUrl, HaCredentials(app).baseUrl)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }

    /** The token likewise. */
    @Test
    fun aTokenEditedWhileTheTestRunsIsNeitherReportedNorSaved() {
        pingHeld = CountDownLatch(1)
        openSettings()
        compose.onNodeWithText("Test and save").performScrollTo().performClick()
        assertTrue(pingArrived.await(5, TimeUnit.SECONDS))
        compose.onNodeWithContentDescription("Show token").performClick()
        compose.onNodeWithText("tok").performTextReplacement("other")
        pingHeld!!.countDown()
        waitForText("Test and save")
        compose.onNodeWithText("HA: saved", ignoreCase = true).assertDoesNotExist()
        assertEquals("tok", HaCredentials(app).token)
        assertEquals(0L, Prefs(app).haLastValidatedEpochMs)
    }
}
