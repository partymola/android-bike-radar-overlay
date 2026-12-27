// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.data.EBikeOwnership
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * Opening the app does not start the service until setup is finished, and only
 * its reader can turn setup's eBike step green, so the step asks for it
 * whenever the rider is on it having said they have one.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingEBikeReaderStartTest {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun open(ownership: EBikeOwnership) {
        val prefs = Prefs(app).apply {
            eBikeOwnership = ownership
            eBikeDataEnabled = ownership == EBikeOwnership.YES
        }
        compose.setContent { UiTheme { EBikeStep(prefs = prefs, onFinish = {}) } }
        compose.waitForIdle()
    }

    private fun assertReaderAskedFor() {
        val started = shadowOf(app).nextStartedService
        assertEquals("es.jjrh.bikeradar.START_EBIKE_READER", started?.action)
        assertEquals(BikeRadarService::class.java.name, started?.component?.className)
    }

    @Test
    fun theStepReopenedAfterAYesAsksForTheReader() {
        open(EBikeOwnership.YES)
        assertReaderAskedFor()
    }

    @Test
    fun comingBackToTheStepAsksAgain() {
        open(EBikeOwnership.YES)
        shadowOf(app).clearStartedServices()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertNull(shadowOf(app).peekNextStartedService())
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertReaderAskedFor()
    }

    @Test
    fun theQuestionUnansweredStartsNothingUntilAYes() {
        open(EBikeOwnership.UNANSWERED)
        assertNull(shadowOf(app).peekNextStartedService())
        compose.onNodeWithText("I have one").performClick()
        compose.waitForIdle()
        assertReaderAskedFor()
    }

    @Test
    fun aNoStartsNothing() {
        open(EBikeOwnership.NO)
        assertNull(shadowOf(app).peekNextStartedService())
    }
}
