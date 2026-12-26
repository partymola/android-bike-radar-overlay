// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.RadarLinkState
import es.jjrh.bikeradar.WalkAwayAlarmKind
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The dashcam alarm sounded 10 s ago and can still repeat. */
private fun alarmDue() {
    val now = SystemClock.elapsedRealtime()
    BikeRadarService.radarLinkStateForUi = MutableStateFlow(
        RadarLinkState(
            radarOffSinceMs = now - 40_000L,
            sessionRadarConnectedMs = 600_000L,
            walkAwayArmed = true,
            lastWalkAwayFireMs = now - 10_000L,
            walkAwayAlarmOwner = WalkAwayAlarmKind.DASHCAM,
        ),
    )
}

/**
 * A rider who left the app on another screen opens it on the home screen while
 * a walk-away alarm can be stopped there, and one already inside stays put.
 */
@RunWith(AndroidJUnit4::class)
class AlarmReturnsHomeTest :
    LeaveOnceHarness({
        safetyNoticeAcknowledged = true
        firstRunComplete = true
        serviceEnabled = false
    }) {

    @After
    fun noService() {
        BikeRadarService.radarLinkStateForUi = null
    }

    private fun openAlerts() {
        tap("Settings", scroll = false)
        tap("Alerts")
        assertEquals("Alerts", screen())
    }

    /** Down to [leftAt] and back: CREATED is another app in front, STARTED a dialog over this one. */
    private fun leaveAndComeBack(leftAt: Lifecycle.State = Lifecycle.State.CREATED) {
        compose.activityRule.scenario.moveToState(leftAt)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        pause()
    }

    @Test
    fun reopeningWhileAnAlarmCanBeStoppedLandsOnHome() {
        openAlerts()
        alarmDue()
        leaveAndComeBack()
        assertEquals(listOf("home"), trail())
    }

    @Test
    fun reopeningWithNoAlarmKeepsTheScreen() {
        openAlerts()
        BikeRadarService.radarLinkStateForUi = MutableStateFlow(RadarLinkState())
        leaveAndComeBack()
        assertEquals(listOf("Alerts", "Settings", "home"), trail())
    }

    @Test
    fun anAlarmStartingWhileTheRiderIsInsideLeavesTheScreen() {
        openAlerts()
        alarmDue()
        pause()
        assertEquals("Alerts", screen())
        leaveAndComeBack(leftAt = Lifecycle.State.STARTED)
        assertEquals("Alerts", screen())
    }

    /** A rotation stops and starts the activity with the rider still inside. */
    @Test
    fun aRotationKeepsTheScreenAndTheNextReopeningDoesNot() {
        openAlerts()
        alarmDue()
        compose.activityRule.scenario.recreate()
        pause()
        assertEquals("Alerts", screen())
        leaveAndComeBack()
        assertEquals("home", screen())
    }
}

/** Setup has no home screen beneath it to return to. */
@RunWith(AndroidJUnit4::class)
class AlarmReturnsHomeDuringSetupTest :
    LeaveOnceHarness({
        safetyNoticeAcknowledged = true
        serviceEnabled = false
    }) {

    @After
    fun noService() {
        BikeRadarService.radarLinkStateForUi = null
    }

    @Test
    fun reopeningDuringSetupStaysInSetup() {
        val before = screen()
        alarmDue()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        pause()
        assertEquals("setup", before)
        assertEquals("setup", screen())
    }
}
