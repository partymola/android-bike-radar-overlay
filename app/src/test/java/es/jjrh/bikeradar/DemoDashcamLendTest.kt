// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.DashcamOwnership
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * With no camera picked, the Debug scenario shows a demo camera for its run.
 * It must never be stored: a run the app dies in skips the run's own end, and
 * whatever it had stored would stay. Older builds did store it, so the app's
 * start clears what they left.
 */
@RunWith(RobolectricTestRunner::class)
class DemoDashcamLendTest {

    private val app: BikeRadarApp = ApplicationProvider.getApplicationContext()
    private val sp: SharedPreferences get() = app.getSharedPreferences("bike_radar_prefs", Context.MODE_PRIVATE)

    /** The run a test started, ended in [tearDown] if a failed assertion
     *  left it publishing. */
    private var running: SyntheticScenarioService? = null

    @Before
    fun clear() {
        RadarStateBus.clear()
        BatteryStateBus.clearForTest()
        sp.edit().clear().commit()
        Prefs.demoDashcamLent = false
        LocationCache.overrideForTest(null, null)
    }

    @After
    fun tearDown() {
        running?.let { if (!shadowOf(it).isStoppedBySelf) stopRun(it) }
        clear()
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(what, condition())
    }

    private fun startRun(): SyntheticScenarioService {
        val s = Robolectric.buildService(SyntheticScenarioService::class.java).create().get()
        running = s
        awaitTrue("the scenario publishes") { RadarStateBus.state.value.scenarioTimeMs != null }
        return s
    }

    private fun stopRun(s: SyntheticScenarioService) {
        s.onDestroy()
        awaitTrue("the run has ended") { shadowOf(s).isStoppedBySelf }
    }

    private fun stored(): Map<String, *> = HashMap(sp.all)

    /** The app's start writes a migration flag of its own. */
    private fun storedDashcam(): Map<String, *> = stored().filterKeys {
        it in setOf("dashcam_mac", "dashcam_display_name", "dashcam_warn_when_off", "dashcam_ownership")
    }

    private fun writeBack(all: Map<String, *>) {
        val e = sp.edit().clear()
        all.forEach { (k, v) ->
            when (v) {
                is String -> e.putString(k, v)
                is Boolean -> e.putBoolean(k, v)
                is Int -> e.putInt(k, v)
                else -> error("unexpected $k=$v")
            }
        }
        e.commit()
    }

    @Test
    fun aRunShowsTheDemoCameraAndStoresNothing() {
        Prefs(app).dashcamOwnership = DashcamOwnership.NO
        val before = stored()
        assertEquals("the fixture reached the settings file", "NO", before["dashcam_ownership"])
        val s = startRun()

        val prefs = Prefs(app)
        assertEquals("every reader sees the demo camera", "AA:BB:CC:DD:EE:FF", prefs.activeDashcamMac)
        assertTrue("with its camera-off warning", prefs.dashcamWarnWhenOff)
        assertEquals("under the demo slug", "vue_synth", BikeRadarService.macToSlug["AA:BB:CC:DD:EE:FF"])
        val snap = prefs.snapshot()
        assertNull("the screens keep showing the rider's own settings", snap.activeDashcamMac)
        assertNull(snap.dashcamMac)
        assertNull(snap.dashcamDisplayName)
        assertFalse(snap.dashcamWarnWhenOff)
        assertTrue("and so does the diagnostic dump", "dashcam_warn_when_off=false\n" in prefs.dumpAll())
        assertEquals("nothing is stored as the run starts", before, stored())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(25))
        awaitTrue("the demo camera has reported") { BatteryStateBus.entries.value["vue_synth"] != null }
        assertEquals("nor once the demo camera is heard", before, stored())

        stopRun(s)
        assertNull(prefs.activeDashcamMac)
        assertFalse(prefs.dashcamWarnWhenOff)
        assertNull("the demo slug goes with it", BikeRadarService.macToSlug["AA:BB:CC:DD:EE:FF"])
        assertEquals(before, stored())
    }

    @Test
    fun aRunTheAppDiesInLeavesTheRidersSettingsAsTheyWere() {
        Prefs(app).apply {
            dashcamOwnership = DashcamOwnership.YES
            dashcamWarnWhenOff = true
        }
        val s = startRun()
        assertNull(
            "a stored yes with no camera still shows the screens no demo camera",
            Prefs(app).snapshot().activeDashcamMac,
        )
        // What is stored mid-run is what a death mid-run leaves.
        val leftByADeath = stored()
        stopRun(s)
        writeBack(leftByADeath)

        app.onCreate()

        val prefs = Prefs(app)
        assertNull(prefs.dashcamMac)
        assertNull(prefs.dashcamDisplayName)
        assertTrue(prefs.dashcamWarnWhenOff)
        assertEquals(DashcamOwnership.YES, prefs.dashcamOwnership)
        assertNull(prefs.activeDashcamMac)
    }

    @Test
    fun aRunThatEndsOnItsOwnEndsTheDemoCamera() {
        Prefs(app).dashcamOwnership = DashcamOwnership.NO
        val before = stored()
        val s = startRun()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        awaitTrue("the run has ended") { shadowOf(s).isStoppedBySelf }

        val prefs = Prefs(app)
        assertNull(prefs.activeDashcamMac)
        assertFalse(prefs.dashcamWarnWhenOff)
        assertEquals(before, stored())
        s.onDestroy()
    }

    @Test
    fun aRidersOwnCameraIsNeverTouched() {
        Prefs(app).apply {
            dashcamMac = "11:22:33:44:55:66"
            dashcamDisplayName = "Front"
            dashcamWarnWhenOff = true
            dashcamOwnership = DashcamOwnership.NO
        }
        val before = stored()
        val s = startRun()
        assertNull("a camera the rider switched off is not replaced by the demo one", Prefs(app).activeDashcamMac)
        assertEquals(before, stored())
        stopRun(s)
        assertEquals(before, stored())
        app.onCreate()

        assertEquals(before, storedDashcam())
    }

    @Test
    fun aRidersCameraWithNoNameIsLeftAloneAtStart() {
        Prefs(app).apply {
            dashcamMac = "11:22:33:44:55:66"
            dashcamWarnWhenOff = true
            dashcamOwnership = DashcamOwnership.YES
        }
        val before = stored()

        app.onCreate()

        assertEquals(before, storedDashcam())
    }

    @Test
    fun theDemoAddressUnderAnotherNameIsLeftAloneAtStart() {
        Prefs(app).apply {
            dashcamMac = "AA:BB:CC:DD:EE:FF"
            dashcamDisplayName = "Front"
            dashcamWarnWhenOff = true
            dashcamOwnership = DashcamOwnership.YES
        }
        val before = stored()

        app.onCreate()

        assertEquals(before, storedDashcam())
    }

    @Test
    fun anAreaReadForTheDemoCameraIsDroppedWhenTheRunEnds() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        Prefs(app).autoLightModeEnabled = true
        val s = startRun()
        // What a refresh during the run keeps: the front light's auto-mode
        // wants an area while the demo camera is lent.
        LocationCache.overrideForTest(51.5, -0.1)
        stopRun(s)

        assertNull(LocationCache.current())
    }

    @Test
    fun theStartClearsItBeforeTheWalkAwayMigrationReadsThePick() {
        // Read after the clear, an older build's demo camera with its warning
        // off would switch the rider's walk-away alarm off for good.
        Prefs(app).apply {
            firstRunComplete = true
            dashcamMac = "AA:BB:CC:DD:EE:FF"
            dashcamWarnWhenOff = false
        }

        app.onCreate()

        assertTrue(Prefs(app).walkAwayAlarmEnabled)
    }

    @Test
    fun theStartClearsItBeforeTheLocationSync() {
        // A source check, as no behaviour test can fail here: the clear's own
        // write reaches the location listener the app registered at its first
        // start, which drops the area whatever the order.
        val src = RepoFiles.mainSource("BikeRadarApp.kt").readText()
        val clear = src.indexOf("clearOldDemoDashcam()")
        assertTrue("the app's start must clear an older build's demo camera", clear >= 0)
        assertTrue("before the location sync reads it", clear < src.indexOf("LocationCache.syncWithSettings("))
    }

    @Test
    fun anOlderBuildsDemoCameraIsClearedAndTheQuestionAskedAgain() {
        Prefs(app).apply {
            dashcamMac = "AA:BB:CC:DD:EE:FF"
            dashcamDisplayName = "Vue Synthetic"
            dashcamWarnWhenOff = true
            dashcamOwnership = DashcamOwnership.YES
        }

        app.onCreate()

        val prefs = Prefs(app)
        assertNull(prefs.dashcamMac)
        assertNull(prefs.dashcamDisplayName)
        assertFalse(prefs.dashcamWarnWhenOff)
        assertEquals(DashcamOwnership.UNANSWERED, prefs.dashcamOwnership)
    }

    @Test
    fun anOlderBuildsDemoCameraKeepsANoTheRiderGave() {
        // Stopped part-way through writing the demo camera: the rider's NO
        // was not yet overwritten.
        Prefs(app).apply {
            dashcamMac = "AA:BB:CC:DD:EE:FF"
            dashcamWarnWhenOff = true
            dashcamOwnership = DashcamOwnership.NO
        }

        app.onCreate()

        val prefs = Prefs(app)
        assertNull(prefs.dashcamMac)
        assertFalse(prefs.dashcamWarnWhenOff)
        assertEquals(DashcamOwnership.NO, prefs.dashcamOwnership)
    }

    @Test
    fun anOlderBuildsHalfReturnedDemoCameraIsClearedToo() {
        // Stopped part-way through putting the rider's settings back: their
        // empty pick restored, the demo name, warning and YES not yet.
        Prefs(app).apply {
            dashcamDisplayName = "Vue Synthetic"
            dashcamWarnWhenOff = true
            dashcamOwnership = DashcamOwnership.YES
        }

        app.onCreate()

        val prefs = Prefs(app)
        assertNull(prefs.dashcamDisplayName)
        assertFalse(prefs.dashcamWarnWhenOff)
        assertEquals(DashcamOwnership.UNANSWERED, prefs.dashcamOwnership)
    }
}
