// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.CameraLightMode
import es.jjrh.bikeradar.RadarLightMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Contract tests for [Prefs], the single SharedPreferences-backed settings
 * store the whole app reads through [Prefs.snapshot] / [Prefs.flow]. The
 * value here is not the getter/setter plumbing but the logic layered on top:
 * the clamp ranges that keep out-of-range slider values safe, the
 * corrupt-value enum fallbacks that stop a mangled pref from crashing a
 * read, the km/h to m/s derivation the detector consumes, and the
 * identifier redaction in the diagnostic dump.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PrefsTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // Robolectric isolates the prefs file per test, but an explicit clear
        // keeps the default-value assertions independent of test ordering
        // (matches EBikeOwnershipPrefsTest).
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit().clear().apply()
        prefs = Prefs(context)
    }

    @Test
    fun snapshotReportsDocumentedDefaultsOnAFreshStore() {
        val s = prefs.snapshot()
        assertFalse(prefs.firstRunComplete)
        assertTrue(s.serviceEnabled)
        assertEquals(50, s.alertVolume)
        assertEquals(20, s.alertMaxDistanceM)
        assertEquals(50, s.visualMaxDistanceM)
        assertEquals(1.0f, s.overlayOpacity, 0f)
        assertEquals(5, s.radarLongOfflineThresholdMinutes)
        assertEquals(30, s.radarLongOfflineCapSec)
        assertEquals(0L, s.pausedUntilEpochMs)
        assertFalse(s.devModeUnlocked)
        assertEquals(0L, s.haLastValidatedEpochMs)
        assertEquals(20, s.batteryLowThresholdPct)
        assertFalse(s.batteryShowLabels)
        assertEquals(DashcamOwnership.UNANSWERED, s.dashcamOwnership)
        assertNull(s.dashcamMac)
        assertNull(s.dashcamDisplayName)
        assertFalse(s.dashcamWarnWhenOff)
        assertEquals(HaIntent.UNSET, s.haIntent)
        assertTrue(s.walkAwayAlarmEnabled)
        assertEquals(30, s.walkAwayAlarmThresholdSec)
        assertTrue(s.adaptiveAlertsEnabled)
        assertTrue(s.turnAwareAlertsEnabled)
        assertFalse(s.precogEnabled)
        // Off until rides show it is worth what it costs: a later first urgent
        // on some close cars, and none for a car wrongly predicted wide or
        // one that stops qualifying inside the wait.
        assertFalse(s.urgentUnconfidentWaitEnabled)
        assertTrue(prefs.dumpAll().contains("urgent_unconfident_wait_enabled=false"))
        // Default ON, deliberately: a rider whose radar reports no speed and
        // who has no eBike gets no drop cue at all without it, so a switch
        // defaulted off would leave that rider exactly where the bug did.
        assertTrue(s.radarDropTrackFallbackEnabled)
        // The measured window, and the one the corpus figures in the fallback's
        // own documentation describe. A rider who never opens the slider must
        // keep it, or those figures stop describing the shipped behaviour.
        assertEquals(30, s.radarDropTrackWindowSec)
        assertFalse(s.closePassLoggingEnabled)
        assertEquals(1.0f, s.closePassEmitMinRangeXM, 0f)
        assertEquals(15, s.closePassRiderSpeedFloorKmh)
        assertEquals(6, s.closePassClosingSpeedFloorMs)
        // The snapshot field, not the getter: OverlayPipeline gates the
        // urgent cue on this one, so it is the value that reaches a rider.
        assertEquals(1.5f, s.urgentPassClearanceM, 0.001f)
        assertFalse(s.autoLightModeEnabled)
        assertEquals(CameraLightMode.DAY_FLASH, s.cameraLightDayMode)
        assertEquals(CameraLightMode.LOW, s.cameraLightNightMode)
        assertFalse(s.eBikeDataEnabled)
        assertEquals(EBikeOwnership.UNANSWERED, s.eBikeOwnership)
        assertFalse(s.eBikeUnknownObjectLogEnabled)
        // Capture logging is opt-in: a fresh install must not write ride logs.
        assertFalse(s.captureLoggingEnabled)
        // Opt-in for a second reason: the setup transcript is the only sink
        // that records the radar's serial number and device-ID frame, and
        // every disclosure of it starts from "off by default".
        assertFalse(s.setupTranscriptEnabled)
    }

    @Test
    fun writtenValuesPersistAndSurfaceInAFreshInstanceSnapshot() {
        prefs.firstRunComplete = true
        prefs.serviceEnabled = false
        prefs.alertVolume = 80
        prefs.alertMaxDistanceM = 25
        prefs.visualMaxDistanceM = 60
        prefs.overlayOpacity = 0.7f
        prefs.radarLongOfflineThresholdMinutes = 45
        prefs.radarLongOfflineCapSec = 60
        prefs.pausedUntilEpochMs = 999L
        prefs.devModeUnlocked = true
        prefs.haLastValidatedEpochMs = 123L
        prefs.batteryLowThresholdPct = 15
        prefs.batteryShowLabels = true
        prefs.dashcamOwnership = DashcamOwnership.YES
        prefs.dashcamMac = "AA:BB:CC:DD:EE:FF"
        prefs.dashcamDisplayName = "Front cam"
        prefs.dashcamWarnWhenOff = true
        prefs.haIntent = HaIntent.YES
        prefs.walkAwayAlarmEnabled = false
        prefs.walkAwayAlarmThresholdSec = 60
        prefs.adaptiveAlertsEnabled = false
        prefs.precogEnabled = true
        prefs.urgentUnconfidentWaitEnabled = true
        prefs.radarDropTrackFallbackEnabled = false
        prefs.radarDropTrackWindowSec = 600
        prefs.closePassLoggingEnabled = true
        prefs.closePassEmitMinRangeXM = 1.5f
        prefs.closePassRiderSpeedFloorKmh = 20
        prefs.closePassClosingSpeedFloorMs = 8
        prefs.autoLightModeEnabled = true
        prefs.cameraLightDayMode = CameraLightMode.HIGH
        prefs.cameraLightNightMode = CameraLightMode.NIGHT_FLASH
        prefs.radarLightAutoModeEnabled = true
        prefs.radarLightDayMode = RadarLightMode.SOLID
        prefs.radarLightNightMode = RadarLightMode.PELOTON
        prefs.radarMac = "11:22:33:44:55:66"
        prefs.radarDisplayName = "Tail Unit 8"
        prefs.eBikeDataEnabled = true
        prefs.eBikeOwnership = EBikeOwnership.NO
        prefs.eBikeUnknownObjectLogEnabled = true
        prefs.radarSettingsProbeEnabled = true
        prefs.captureLoggingEnabled = true
        prefs.setupTranscriptEnabled = true

        // A new instance reads the same backing file: proves the setters
        // persisted rather than caching in the original object.
        val s = Prefs(context).snapshot()
        assertTrue(Prefs(context).firstRunComplete)
        assertFalse(s.serviceEnabled)
        assertEquals(80, s.alertVolume)
        assertEquals(25, s.alertMaxDistanceM)
        assertEquals(60, s.visualMaxDistanceM)
        assertEquals(0.7f, s.overlayOpacity, 0f)
        assertEquals(45, s.radarLongOfflineThresholdMinutes)
        assertEquals(60, s.radarLongOfflineCapSec)
        assertEquals(999L, s.pausedUntilEpochMs)
        assertTrue(s.devModeUnlocked)
        assertEquals(123L, s.haLastValidatedEpochMs)
        assertEquals(15, s.batteryLowThresholdPct)
        assertTrue(s.batteryShowLabels)
        assertEquals(DashcamOwnership.YES, s.dashcamOwnership)
        assertEquals("AA:BB:CC:DD:EE:FF", s.dashcamMac)
        assertEquals("Front cam", s.dashcamDisplayName)
        assertTrue(s.dashcamWarnWhenOff)
        assertEquals(HaIntent.YES, s.haIntent)
        assertFalse(s.walkAwayAlarmEnabled)
        assertEquals(60, s.walkAwayAlarmThresholdSec)
        assertFalse(s.adaptiveAlertsEnabled)
        assertTrue(s.precogEnabled)
        assertTrue(s.urgentUnconfidentWaitEnabled)
        // A ride with it on has to be identifiable from a bug report.
        assertTrue(Prefs(context).dumpAll().contains("urgent_unconfident_wait_enabled=true"))
        assertFalse(s.radarDropTrackFallbackEnabled)
        assertEquals(600, s.radarDropTrackWindowSec)
        assertTrue(s.closePassLoggingEnabled)
        assertEquals(1.5f, s.closePassEmitMinRangeXM, 0f)
        assertEquals(20, s.closePassRiderSpeedFloorKmh)
        assertEquals(8, s.closePassClosingSpeedFloorMs)
        assertTrue(s.autoLightModeEnabled)
        assertEquals(CameraLightMode.HIGH, s.cameraLightDayMode)
        assertEquals(CameraLightMode.NIGHT_FLASH, s.cameraLightNightMode)
        assertTrue(s.radarLightAutoModeEnabled)
        assertEquals(RadarLightMode.SOLID, s.radarLightDayMode)
        assertEquals(RadarLightMode.PELOTON, s.radarLightNightMode)
        assertEquals("11:22:33:44:55:66", s.radarMac)
        assertEquals("Tail Unit 8", s.radarDisplayName)
        assertTrue(s.eBikeDataEnabled)
        assertEquals(EBikeOwnership.NO, s.eBikeOwnership)
        assertTrue(s.eBikeUnknownObjectLogEnabled)
        assertTrue(s.radarSettingsProbeEnabled)
        assertTrue(s.captureLoggingEnabled)
        assertTrue(s.setupTranscriptEnabled)
    }

    @Test
    fun legacyLdiEnabledKeyMigratesToTheNewKeyAndIsRemoved() {
        // The feature was previously stored under "ldi_enabled" (when it was
        // named after Bosch's official LDI protocol). Existing users have the
        // legacy key set; on first read of eBikeDataEnabled the getter must
        // copy the value into "ebike_data_enabled" and delete the legacy key
        // (plus its two now-deleted siblings). Pinned so a refactor that drops
        // the migration silently resets every existing user.
        val sp = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        sp.edit()
            .clear()
            .putBoolean("ldi_enabled", true)
            .putString("ldi_bonded_address", "11:22:33:44:55:66")
            .putBoolean("ldi_onboarding_resume_point", true)
            .commit()
        val fresh = Prefs(context)
        assertTrue(fresh.eBikeDataEnabled) // value carried across
        val after = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        assertTrue(after.contains("ebike_data_enabled"))
        assertFalse(after.contains("ldi_enabled"))
        assertFalse(after.contains("ldi_bonded_address"))
        assertFalse(after.contains("ldi_onboarding_resume_point"))
    }

    @Test
    fun migrationDoesNotOverwriteAnExistingNewKey() {
        // The migration guard is `contains(LEGACY) && !contains(NEW)`. If both
        // keys are present (e.g. after a downgrade/reinstall cycle), the new
        // key must win and the legacy key must be ignored - dropping the
        // `!contains(NEW)` conjunct in a refactor would silently clobber an
        // explicit user-set value with a stale legacy bool. Pinned to catch
        // that refactor.
        val sp = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        sp.edit()
            .clear()
            .putBoolean("ldi_enabled", true) // stale legacy: would say ON
            .putBoolean("ebike_data_enabled", false) // explicit new: rider turned it OFF
            .commit()
        val fresh = Prefs(context)
        assertFalse(fresh.eBikeDataEnabled) // new key wins
    }

    @Test
    fun aParkedTimeStoredUnderTheOldKeyIsReadWithItsDefaultAsFive() {
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((stored, read) in listOf(30 to 5, 60 to 60, 29 to 29, 31 to 31, 5 to 5, 120 to 120, 1 to 5, 999 to 120)) {
            raw.edit().putInt("radar_long_offline_threshold_min", stored).commit()
            assertEquals("stored $stored", read, Prefs(context).radarLongOfflineThresholdMinutes)
            assertEquals("stored $stored, snapshot", read, Prefs(context).snapshot().radarLongOfflineThresholdMinutes)
            assertTrue("stored $stored, bundle", Prefs(context).dumpAll().lines().contains("parked_after_min=$read"))
        }
        assertFalse("reading writes nothing", raw.contains("parked_after_min"))
    }

    @Test
    fun aParkedTimeChosenAfterwardsIsKeptWhateverItIsAndLeavesTheOldKeyAlone() {
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        raw.edit().putInt("radar_long_offline_threshold_min", 60).commit()
        for (chosen in listOf(30, 5, 45)) {
            prefs.radarLongOfflineThresholdMinutes = chosen
            assertEquals(chosen, Prefs(context).radarLongOfflineThresholdMinutes)
            assertEquals(chosen, raw.getInt("parked_after_min", -1))
            assertEquals("an older version still finds its own", 60, raw.getInt("radar_long_offline_threshold_min", -1))
        }
    }

    @Test
    fun aParkedTimeStoredOutsideTheSliderRangeReadsInsideIt() {
        // A hand-edited or restored file arrives past the setter.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((stored, read) in listOf(0 to 5, 500 to 120)) {
            raw.edit().putInt("parked_after_min", stored).commit()
            assertEquals("stored $stored", read, Prefs(context).radarLongOfflineThresholdMinutes)
        }
    }

    @Test
    fun nonSnapshotPropertiesRoundTrip() {
        // captureLogShareWarningSeen is a real persisted property that
        // snapshot() does not surface; round-trip it so a regression in
        // its key wiring is still caught.
        assertFalse(prefs.captureLogShareWarningSeen)
        prefs.captureLogShareWarningSeen = true
        val fresh = Prefs(context)
        assertTrue(fresh.captureLogShareWarningSeen)

        // Same class of property: the dirty-restart diagnostics persist
        // across process death by definition, so their key wiring matters.
        assertFalse(prefs.serviceRunningMarker)
        assertEquals(0, prefs.dirtyRestartCount)
        prefs.serviceRunningMarker = true
        prefs.dirtyRestartCount += 1
        val fresh2 = Prefs(context)
        assertTrue(fresh2.serviceRunningMarker)
        assertEquals(1, fresh2.dirtyRestartCount)
    }

    @Test
    fun rangedIntegersClampBelowFloorAndAboveCeiling() {
        prefs.radarLongOfflineThresholdMinutes = 1 // floor 5
        assertEquals(5, prefs.radarLongOfflineThresholdMinutes)
        prefs.radarLongOfflineThresholdMinutes = 999 // ceiling 120
        assertEquals(120, prefs.radarLongOfflineThresholdMinutes)

        prefs.radarLongOfflineCapSec = 0
        assertEquals(5, prefs.radarLongOfflineCapSec)
        prefs.radarLongOfflineCapSec = 999
        assertEquals(120, prefs.radarLongOfflineCapSec)

        prefs.walkAwayAlarmThresholdSec = 1 // floor 15
        assertEquals(15, prefs.walkAwayAlarmThresholdSec)
        prefs.walkAwayAlarmThresholdSec = 999 // ceiling 120
        assertEquals(120, prefs.walkAwayAlarmThresholdSec)

        prefs.closePassRiderSpeedFloorKmh = 1 // floor 5
        assertEquals(5, prefs.closePassRiderSpeedFloorKmh)
        prefs.closePassRiderSpeedFloorKmh = 99 // ceiling 30
        assertEquals(30, prefs.closePassRiderSpeedFloorKmh)

        prefs.closePassClosingSpeedFloorMs = 0 // floor 3
        assertEquals(3, prefs.closePassClosingSpeedFloorMs)
        prefs.closePassClosingSpeedFloorMs = 99 // ceiling 15
        assertEquals(15, prefs.closePassClosingSpeedFloorMs)

        // Literal bounds: a hand-edited or backed-up value outside the ladder
        // the slider offers still has to reach the drop gate as a window it
        // was measured against.
        prefs.radarDropTrackWindowSec = 1 // floor 30
        assertEquals(30, prefs.radarDropTrackWindowSec)
        prefs.radarDropTrackWindowSec = 99_999 // ceiling 3600
        assertEquals(3600, prefs.radarDropTrackWindowSec)
        prefs.radarDropTrackWindowSec = 600 // in-range round-trip
        assertEquals(600, prefs.radarDropTrackWindowSec)
        // The bundle is where a hardware report shows which window a drop was
        // judged on, so the setting has to reach it.
        assertTrue(prefs.dumpAll().contains("radar_drop_track_window_sec=600"))

        // Signed clamp to +/-MAX (mount offset; 0 = centred stays valid).
        prefs.radarLateralOffsetCm = 999
        assertEquals(Prefs.RADAR_LATERAL_OFFSET_MAX_CM, prefs.radarLateralOffsetCm)
        prefs.radarLateralOffsetCm = -999
        assertEquals(-Prefs.RADAR_LATERAL_OFFSET_MAX_CM, prefs.radarLateralOffsetCm)
        prefs.radarLateralOffsetCm = 12 // in-range round-trip
        assertEquals(12, prefs.radarLateralOffsetCm)
    }

    @Test
    fun rangedFloatsClampBelowFloorAndAboveCeiling() {
        prefs.overlayOpacity = 0.1f // floor 0.5
        assertEquals(0.5f, prefs.overlayOpacity, 0f)
        prefs.overlayOpacity = 5f // ceiling 1.0
        assertEquals(1.0f, prefs.overlayOpacity, 0f)

        prefs.closePassEmitMinRangeXM = 0.0f // floor 0.3
        assertEquals(0.3f, prefs.closePassEmitMinRangeXM, 0f)
        prefs.closePassEmitMinRangeXM = 9f // ceiling 2.0
        assertEquals(2.0f, prefs.closePassEmitMinRangeXM, 0f)
    }

    @Test
    fun anOutOfRangeTrafficWindowWrittenPastTheSetterIsStillClamped() {
        // The clamp lives on both sides, so a test that writes through the
        // setter cannot see the getter's half at all. This writes straight into
        // the backing file, which is the route a value actually arrives by:
        // an Android backup restored from a build whose ladder ended somewhere
        // else. An hour is the widest window measured against the drop gate.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        raw.edit().putInt(Prefs.KEY_RADAR_DROP_TRACK_WINDOW_SEC, 86_400).commit()
        assertEquals(3600, Prefs(context).radarDropTrackWindowSec)
        raw.edit().putInt(Prefs.KEY_RADAR_DROP_TRACK_WINDOW_SEC, 0).commit()
        assertEquals(30, Prefs(context).radarDropTrackWindowSec)
    }

    @Test
    fun theAlertDistanceIsWrittenInsideTheSliderRange() {
        // Read back from the file, so the setter's half is seen alone. The
        // urgent cue's near-third coverage is pinned across the slider's range
        // only (`a near-third car at the floor closing speed fires the urgent
        // at every slider distance`, which sweeps it).
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((written, stored) in listOf(57 to 40, 41 to 40, 40 to 40, 25 to 25, 10 to 10, 9 to 10, 5 to 10)) {
            prefs.alertMaxDistanceM = written
            assertEquals("wrote $written", stored, raw.getInt(Prefs.KEY_ALERT_MAX_DISTANCE_M, -1))
        }
    }

    @Test
    fun anAlertDistanceStoredOutsideTheSliderRangeReadsInsideIt() {
        // A hand-edited or restored file arrives past the setter.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((stored, read) in listOf(57 to 40, 41 to 40, 40 to 40, 25 to 25, 10 to 10, 9 to 10, 5 to 10)) {
            raw.edit().putInt(Prefs.KEY_ALERT_MAX_DISTANCE_M, stored).commit()
            assertEquals("stored $stored", read, Prefs(context).alertMaxDistanceM)
            assertEquals("stored $stored, snapshot", read, Prefs(context).snapshot().alertMaxDistanceM)
        }
    }

    @Test
    fun corruptEnumValuesFallBackToDefaults() {
        // Write a value the enum can't parse straight into the backing file,
        // bypassing the typed setters, to drive the runCatching fallback that
        // protects a read from a downgrade- or corruption-mangled pref.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        raw.edit()
            .putString(Prefs.KEY_DASHCAM_OWNERSHIP, "NONSENSE")
            .putString(Prefs.KEY_HA_INTENT, "???")
            .putString(Prefs.KEY_CAMERA_LIGHT_DAY_MODE, "PURPLE")
            .putString(Prefs.KEY_CAMERA_LIGHT_NIGHT_MODE, "")
            .putString(Prefs.KEY_EBIKE_OWNERSHIP, "maybe")
            .commit()
        val fresh = Prefs(context)
        assertEquals(DashcamOwnership.UNANSWERED, fresh.dashcamOwnership)
        assertEquals(HaIntent.UNSET, fresh.haIntent)
        assertEquals(CameraLightMode.DAY_FLASH, fresh.cameraLightDayMode)
        assertEquals(CameraLightMode.LOW, fresh.cameraLightNightMode)
        assertEquals(EBikeOwnership.UNANSWERED, fresh.eBikeOwnership)
    }

    @Test
    fun riderSpeedFloorIsExposedInMetresPerSecond() {
        prefs.closePassRiderSpeedFloorKmh = 18
        assertEquals(18 / 3.6f, prefs.closePassRiderSpeedFloorMs, 0.0001f)
    }

    @Test
    fun cameraLinkProbeIsItsOwnSlotAndIsDumpedReadable() {
        // Its own slot, not the radar's: a rider with one working device and
        // one broken one needs the bundle to name which. Writing one must
        // leave the other alone.
        assertNull(prefs.cameraLinkProbe)
        assertTrue(prefs.dumpAll().contains("camera_link_probe=<unset>"))

        prefs.radarLinkProbe = "since=1 svc=3200[3204] out=handshake-ok"
        prefs.cameraLinkProbe = "since=2 svc=2800[2811] out=tx-char-missing"
        assertEquals("since=2 svc=2800[2811] out=tx-char-missing", prefs.cameraLinkProbe)
        assertEquals(
            "the radar slot must be untouched",
            "since=1 svc=3200[3204] out=handshake-ok",
            prefs.radarLinkProbe,
        )
        val dump = prefs.dumpAll()
        assertTrue(dump.contains("camera_link_probe=since=2 svc=2800[2811] out=tx-char-missing"))
        assertTrue(dump.contains("radar_link_probe=since=1 svc=3200[3204] out=handshake-ok"))
    }

    @Test
    fun cameraLinkProbeGoesThroughTheSameRedactionAsTheRadars() {
        // The bundle is pasted into public issues. The value cannot carry an
        // address by construction today, which is exactly why this is pinned:
        // nothing else would notice if the redaction were dropped from the
        // new line.
        prefs.cameraLinkProbe = "since=2 dev=AA:BB:CC:DD:EE:FF out=tx-char-missing"
        val dump = prefs.dumpAll()
        assertFalse("an address must not reach the dump: $dump", dump.contains("AA:BB:CC:DD:EE:FF"))
        assertTrue(dump.contains("camera_link_probe=since=2 dev=<redacted> out=tx-char-missing"))
    }

    @Test
    fun radarLinkProbeDefaultsNullRoundTripsAndIsDumpedReadable() {
        assertNull(prefs.radarLinkProbe)
        assertTrue(prefs.dumpAll().contains("radar_link_probe=<unset>"))

        prefs.radarLinkProbe = "since=1786034957178 svc=3200[3203,3204] out=v2-cccd"
        assertEquals("since=1786034957178 svc=3200[3203,3204] out=v2-cccd", prefs.radarLinkProbe)
        // Dumped in full: redacting it would remove the only thing it is for.
        assertTrue(
            prefs.dumpAll().contains("radar_link_probe=since=1786034957178 svc=3200[3203,3204] out=v2-cccd"),
        )
    }

    @Test
    fun radarLegacyTallyDefaultsNullRoundTripsAndIsDumpedReadable() {
        assertNull(prefs.radarLegacyTally)
        assertTrue(prefs.dumpAll().contains("radar_legacy_tally=<unset>"))

        prefs.radarLegacyTally = "frames=412 hb=380 threat=32 rec=0 unparsed=0"
        assertEquals("frames=412 hb=380 threat=32 rec=0 unparsed=0", prefs.radarLegacyTally)
        // Dumped in full, like the connection probe beside it: this line IS the
        // diagnostic, and it carries counts rather than identifiers. Without
        // the dump assertion the pref round-trips and reaches nobody, which is
        // the same as not recording it.
        assertTrue(
            prefs.dumpAll().contains("radar_legacy_tally=frames=412 hb=380 threat=32 rec=0 unparsed=0"),
        )
    }

    @Test
    fun radarFirmwareRevDefaultsNullAndRoundTrips() {
        assertNull(prefs.radarFirmwareRev)
        prefs.radarFirmwareRev = "6.70"
        assertEquals("6.70", prefs.radarFirmwareRev)
        assertEquals("6.70", prefs.snapshot().radarFirmwareRev)
        // A radar swap clears it back to unknown (Settings does this when a
        // different unit is pinned).
        prefs.radarFirmwareRev = null
        assertNull(prefs.radarFirmwareRev)
    }

    @Test
    fun isPausedTracksThePausedUntilTimestamp() {
        prefs.pausedUntilEpochMs = System.currentTimeMillis() + 60_000L
        assertTrue(prefs.isPaused)
        prefs.pausedUntilEpochMs = System.currentTimeMillis() - 60_000L
        assertFalse(prefs.isPaused)
    }

    @Test
    fun flowEmitsCurrentSnapshotImmediately() = runTest {
        prefs.alertVolume = 77
        val first = prefs.flow.first()
        assertEquals(77, first.alertVolume)
    }

    @Test
    fun flowReemitsOnChangeButCollapsesDuplicates() = runTest {
        val seen = mutableListOf<PrefsSnapshot>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            prefs.flow.toList(seen)
        }
        runCurrent()
        assertEquals(1, seen.size) // the initial send
        prefs.serviceEnabled = false
        runCurrent()
        assertEquals(2, seen.size)
        // distinctUntilChanged: re-writing the same value emits nothing new.
        prefs.serviceEnabled = false
        runCurrent()
        assertEquals(2, seen.size)
        job.cancel()
    }

    @Test
    fun aWriteDuringTheFirstReadIsTheLastValueCollected() {
        // The first read is held with the old volume already in hand.
        val seen = volumesCollectedWithAWriteAt(VOLUME_READ)
        assertEquals("collected $seen", 85, seen.lastOrNull())
    }

    @Test
    fun aWriteBeforeTheListenerIsRegisteredIsStillCollected() {
        // Held on the way into registration: a first read that did not wait
        // for it would read the old volume and never hear of the change.
        val seen = volumesCollectedWithAWriteAt(REGISTER)
        assertEquals("collected $seen", 85, seen.lastOrNull())
    }

    /** Collects the volume from [Prefs.flow] on an IO thread, holds the flow
     *  once at [point], changes the volume from 40 to 85 while it is held,
     *  and returns every volume collected. */
    private fun volumesCollectedWithAWriteAt(point: String): List<Int> {
        prefs.alertVolume = 40
        val real = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holdOnce = AtomicBoolean(true)
        fun reached(at: String) {
            if (at == point && holdOnce.compareAndSet(true, false)) {
                held.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        val holding = object : SharedPreferences by real {
            override fun getInt(key: String?, defValue: Int): Int = real.getInt(key, defValue).also {
                if (key == Prefs.KEY_ALERT_VOLUME) reached(VOLUME_READ)
            }

            override fun registerOnSharedPreferenceChangeListener(
                listener: SharedPreferences.OnSharedPreferenceChangeListener?,
            ) {
                reached(REGISTER)
                real.registerOnSharedPreferenceChangeListener(listener)
            }
        }
        val holdingContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = holding
        }
        val seen = Collections.synchronizedList(mutableListOf<Int>())
        val job = CoroutineScope(Dispatchers.IO).launch {
            Prefs(holdingContext).flow.collect { seen += it.alertVolume }
        }
        try {
            assertTrue("the flow never reached $point", held.await(5, TimeUnit.SECONDS))
            // Room for a read that does not wait on the hold to be collected first.
            Thread.sleep(200)
            prefs.alertVolume = 85
            release.countDown()
            val deadline = System.currentTimeMillis() + 5_000L
            while (85 !in seen && System.currentTimeMillis() < deadline) Thread.sleep(10)
            // Room for an older read still in flight to land after it.
            Thread.sleep(200)
            return synchronized(seen) { seen.toList() }
        } finally {
            release.countDown()
            runBlocking { job.cancelAndJoin() }
        }
    }

    @Test
    fun clearingTheDashcamPickIsOneChangeNotThree() {
        prefs.dashcamOwnership = DashcamOwnership.NO
        prefs.dashcamMac = "AA:BB:CC:DD:EE:FF"
        prefs.dashcamDisplayName = "Front cam"
        prefs.dashcamWarnWhenOff = true
        val sp = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        val seen = mutableListOf<PrefsSnapshot>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> seen += prefs.snapshot() }
        sp.registerOnSharedPreferenceChangeListener(listener)

        prefs.clearDashcamPick()

        // The FIRST thing any observer sees: written one key at a time, this
        // is a screen showing the camera's name beside a Pick button.
        val first = seen.first()
        assertNull(first.dashcamMac)
        assertNull(first.dashcamDisplayName)
        assertFalse(first.dashcamWarnWhenOff)
        assertEquals("whether there is a camera is a separate answer", DashcamOwnership.NO, first.dashcamOwnership)
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    @Test
    fun pinningARadarIsOneChange() {
        prefs.radarMac = "AA:AA:AA:AA:AA:AA"
        prefs.radarDisplayName = "Tail Unit 8"
        prefs.radarFirmwareRev = "6.70"
        val sp = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        val seen = mutableListOf<PrefsSnapshot>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> seen += prefs.snapshot() }
        sp.registerOnSharedPreferenceChangeListener(listener)

        prefs.setRadarPin("BB:BB:BB:BB:BB:BB", "Tail Unit 9", keepFirmwareRev = false)

        // The first thing a running service sees: written one key at a time,
        // it would start the new radar's link under the old one's name.
        val first = seen.first()
        assertEquals("BB:BB:BB:BB:BB:BB", first.radarMac)
        assertEquals("Tail Unit 9", first.radarDisplayName)
        assertNull(first.radarFirmwareRev)
        sp.unregisterOnSharedPreferenceChangeListener(listener)

        prefs.radarFirmwareRev = "6.80"
        prefs.setRadarPin("BB:BB:BB:BB:BB:BB", "Tail Unit 9", keepFirmwareRev = true)
        assertEquals("6.80", prefs.radarFirmwareRev)
    }

    @Test
    fun dumpAllRedactsIdentifiersButKeepsSettings() {
        prefs.dashcamMac = "AA:BB:CC:DD:EE:FF"
        prefs.dashcamDisplayName = "My dashcam"
        prefs.alertVolume = 42
        val dump = prefs.dumpAll()
        assertTrue(dump.contains("dashcam_mac=<redacted>"))
        assertTrue(dump.contains("dashcam_display_name=<redacted>"))
        assertFalse("the raw MAC must never appear in the dump", dump.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(dump.contains("My dashcam"))
        assertTrue(dump.contains("alert_volume=42"))
        assertTrue(dump.contains("ebike_unknown_object_log_enabled=false"))
    }

    @Test
    fun dumpAllMarksUnsetIdentifiersAsUnset() {
        val dump = prefs.dumpAll()
        assertTrue(dump.contains("dashcam_mac=<unset>"))
        assertTrue(dump.contains("dashcam_display_name=<unset>"))
    }

    /**
     * [Prefs.dumpAll] is a hand-maintained `buildString`
     * that enumerates every field by name, and the diagnostic bundle it
     * produces is meant to be pasted into public issue trackers. The two
     * existing dump tests only pin the fields we already know to redact -
     * nothing fails if a future contributor adds a new user-identifying field
     * (another MAC, a bonded address, a serial) and emits it raw instead of
     * routing it through [Prefs.redactPresence]. This is the future-proof
     * guard: it seeds identifiers shaped like a BLE MAC (including a display
     * name that is itself MAC-shaped, to prove names are redacted too) and
     * asserts the whole dump contains no MAC-shaped substring. A new raw
     * identifier whose value happens to look like a MAC trips this test; the
     * companion test below catches verbatim leaks of any shape.
     */
    @Test
    fun dumpAllNeverEmitsAnythingMatchingAMacAddress() {
        prefs.dashcamMac = "AA:BB:CC:DD:EE:FF"
        // A display name shaped like a MAC: proves names are redacted too,
        // not merely the field we happen to call the "MAC".
        prefs.dashcamDisplayName = "AA:BB:CC:DD:EE:FF"
        // The probe is dumped readable, so it is the one field whose safety
        // rests on its producer rather than on this file. Seed it with the
        // thing a future producer change could put there.
        prefs.radarLinkProbe = "since=1 svc=3200[3204] out=handshake-ok AA:BB:CC:DD:EE:FF"
        val dump = prefs.dumpAll()
        val macRegex = Regex("""\b([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\b""")
        assertFalse(
            "A sensitive field is being dumped without redactPresence(): " +
                "the diagnostic bundle contains a BLE-MAC-shaped value and is " +
                "pasted into public issue trackers. Route the new field through " +
                "Prefs.redactPresence(). Dump was:\n$dump",
            macRegex.containsMatchIn(dump),
        )
    }

    /**
     * Companion to the dump-coverage test above: pins that the seeded identifier *values*
     * never appear verbatim in the dump (catching leaks of any shape, not just
     * MAC-shaped), while the redaction markers for the two known identifier
     * fields are present. The key strings and the `<redacted>` marker are
     * copied verbatim from [Prefs.dumpAll] / [Prefs.redactPresence].
     */
    @Test
    fun dumpAllNeverEmitsSeededIdentifierValuesVerbatim() {
        prefs.dashcamMac = "11:22:33:44:55:66"
        prefs.dashcamDisplayName = "Rider's Personal Dashcam 9000"
        val dump = prefs.dumpAll()
        assertFalse(
            "the raw MAC must never appear in the dump",
            dump.contains("11:22:33:44:55:66"),
        )
        assertFalse(
            "the raw display name must never appear in the dump",
            dump.contains("Rider's Personal Dashcam 9000"),
        )
        assertTrue(dump.contains("dashcam_mac=<redacted>"))
        assertTrue(dump.contains("dashcam_display_name=<redacted>"))
    }

    @Test
    fun dumpAllNeverEmitsTheManualCoordinates() {
        // The Privacy screen says they never appear in a diagnostic bundle,
        // and the MAC-shaped check above cannot see a decimal.
        prefs.setManualLocation(51.5074, -0.1278)
        val dump = prefs.dumpAll()
        assertFalse(dump, dump.contains("51.5"))
        assertFalse(dump, dump.contains("0.127"))
        assertTrue(dump.contains("manual_location_set=true"))
    }

    @Test
    fun redactPresenceDistinguishesUnsetFromPresent() {
        assertEquals("<unset>", Prefs.redactPresence(null))
        assertEquals("<unset>", Prefs.redactPresence(""))
        assertEquals("<unset>", Prefs.redactPresence("   "))
        assertEquals("<redacted>", Prefs.redactPresence("anything"))
    }

    private companion object {
        // Couples to Prefs' private file name; the corrupt-enum test needs to
        // write past the typed setters into the same backing store.
        const val PREFS_FILE = "bike_radar_prefs"

        const val VOLUME_READ = "volume read"
        const val REGISTER = "register"
    }

    @Test
    fun `urgent pass clearance clamps to the range the slider can express`() {
        // Literal bounds, not the constants: reading them back from the code
        // under test would keep this green whatever they became. The floor
        // matters most - the lower the margin, the more confident passes are
        // vetoed. It does not silence the cue outright: most urgent
        // candidates never get a confident fit and the gate fails open, and
        // a predicted hit is never vetoed at any margin.
        prefs.urgentPassClearanceM = 9f
        assertEquals(3.0f, prefs.urgentPassClearanceM, 0.001f)
        prefs.urgentPassClearanceM = 0.1f
        assertEquals(0.5f, prefs.urgentPassClearanceM, 0.001f)
        prefs.urgentPassClearanceM = 1.5f
        assertEquals(1.5f, prefs.urgentPassClearanceM, 0.001f)
    }

    @Test
    fun `the closing-speed ceiling defaults to no limit and reaches the snapshot and the bundle`() {
        // The unset path is the one every install takes, including every
        // upgrader who never moved the slider, and the snapshot is what the
        // alert pipeline reads. A rider who chose 35 keeps it.
        assertNull(prefs.closingSpeedCeilingMs)
        assertNull(prefs.snapshot().closingSpeedCeilingMs)
        assertTrue(prefs.dumpAll().contains("closing_speed_ceiling_ms=none"))
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE).edit()
            .putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 35).commit()
        assertEquals(35, Prefs(context).snapshot().closingSpeedCeilingMs)
    }

    @Test
    fun `the closing-speed ceiling clamps to the slider's range and round-trips no limit`() {
        prefs.closingSpeedCeilingMs = 99
        assertEquals(50, prefs.closingSpeedCeilingMs)
        prefs.closingSpeedCeilingMs = 10
        assertEquals(35, prefs.closingSpeedCeilingMs)
        prefs.closingSpeedCeilingMs = 45
        assertEquals(45, Prefs(context).closingSpeedCeilingMs)
        prefs.closingSpeedCeilingMs = null
        assertNull(Prefs(context).closingSpeedCeilingMs)
        assertNull(prefs.snapshot().closingSpeedCeilingMs)
        assertTrue(prefs.dumpAll().contains("closing_speed_ceiling_ms=none"))
    }

    @Test
    fun `a closing-speed ceiling written past the setter is still clamped`() {
        // A restored backup from a build with a different ladder arrives this
        // way. 0 is the stored form of no limit, so it must stay that.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        raw.edit().putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 200).commit()
        assertEquals(50, Prefs(context).closingSpeedCeilingMs)
        raw.edit().putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 20).commit()
        assertEquals(35, Prefs(context).closingSpeedCeilingMs)
        raw.edit().putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 0).commit()
        assertNull(Prefs(context).closingSpeedCeilingMs)
    }

    @Test
    fun `a closing-speed ceiling between stops reads as the nearest stop`() {
        // The decider gets what the slider shows: a stored 37 must not label
        // as 126 km/h while 133 km/h is in force.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        raw.edit().putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 37).commit()
        assertEquals(35, Prefs(context).closingSpeedCeilingMs)
        raw.edit().putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 38).commit()
        assertEquals(40, Prefs(context).closingSpeedCeilingMs)
        raw.edit().putInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, 48).commit()
        assertEquals(50, Prefs(context).closingSpeedCeilingMs)
        prefs.closingSpeedCeilingMs = 42
        assertEquals(40, raw.getInt(Prefs.KEY_CLOSING_SPEED_CEILING_MS, -1))
    }

    @Test
    fun `the overlay starts as a wide strip on the right`() {
        // Upgraders never wrote either key, so this is also where they land.
        assertFalse(prefs.overlayOnLeft)
        assertFalse(prefs.overlayNarrow)
        assertFalse(prefs.snapshot().overlayOnLeft)
        assertFalse(prefs.snapshot().overlayNarrow)
        val dump = prefs.dumpAll()
        assertTrue(dump, dump.contains("overlay_on_left=false"))
        assertTrue(dump, dump.contains("overlay_narrow=false"))
    }

    @Test
    fun `the overlay side and width are stored apart and reach the snapshot and the bundle`() {
        // One at a time, so two settings sharing a key or a field cannot pass.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        prefs.overlayOnLeft = true
        assertTrue(raw.getBoolean("overlay_on_left", false))
        assertFalse(raw.contains("overlay_narrow"))
        assertTrue(Prefs(context).snapshot().overlayOnLeft)
        assertFalse(Prefs(context).snapshot().overlayNarrow)
        assertTrue(Prefs(context).dumpAll().contains("overlay_on_left=true"))
        assertTrue(Prefs(context).dumpAll().contains("overlay_narrow=false"))

        prefs.overlayOnLeft = false
        prefs.overlayNarrow = true
        assertTrue(raw.getBoolean("overlay_narrow", false))
        assertFalse(Prefs(context).overlayOnLeft)
        assertTrue(Prefs(context).overlayNarrow)
        assertFalse(Prefs(context).snapshot().overlayOnLeft)
        assertTrue(Prefs(context).snapshot().overlayNarrow)
        assertTrue(Prefs(context).dumpAll().contains("overlay_on_left=false"))
        assertTrue(Prefs(context).dumpAll().contains("overlay_narrow=true"))
    }

    @Test
    fun `the overlay is drawn at full height until the rider shortens it`() {
        // Upgraders never wrote the key, so this is also where they land.
        assertEquals(100, prefs.overlayHeightPercent)
        assertEquals(100, prefs.snapshot().overlayHeightPercent)
        assertTrue(prefs.dumpAll().contains("overlay_height_percent=100"))
    }

    @Test
    fun `the overlay height round-trips and reaches the snapshot and the bundle`() {
        prefs.overlayHeightPercent = 85
        assertEquals(85, Prefs(context).overlayHeightPercent)
        assertEquals(85, Prefs(context).snapshot().overlayHeightPercent)
        assertTrue(Prefs(context).dumpAll().contains("overlay_height_percent=85"))
    }

    @Test
    fun `the overlay height is written inside the slider range`() {
        // Read back from the file, so the setter's half is seen alone.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((written, stored) in listOf(10 to 70, 69 to 70, 70 to 70, 100 to 100, 101 to 100, 250 to 100)) {
            prefs.overlayHeightPercent = written
            assertEquals("wrote $written", stored, raw.getInt(Prefs.KEY_OVERLAY_HEIGHT_PERCENT, -1))
        }
    }

    @Test
    fun `an overlay height stored outside the slider range reads inside it`() {
        // A hand-edited or restored file arrives past the setter.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((stored, read) in listOf(0 to 70, 69 to 70, 101 to 100, 500 to 100)) {
            raw.edit().putInt(Prefs.KEY_OVERLAY_HEIGHT_PERCENT, stored).commit()
            assertEquals("stored $stored", read, Prefs(context).overlayHeightPercent)
            assertEquals("stored $stored, snapshot", read, Prefs(context).snapshot().overlayHeightPercent)
        }
    }

    @Test
    fun `the fade is unset until the rider chooses, and stays unset through the snapshot and the bundle`() {
        // Upgraders never wrote the key, so this is also where they land.
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        assertFalse(raw.contains("overlay_fade_distant"))
        assertNull(prefs.overlayFadeDistant)
        assertNull(Prefs(context).snapshot().overlayFadeDistant)
        assertTrue(prefs.dumpAll().contains("overlay_fade_distant=follows_radar"))
    }

    @Test
    fun `each fade choice round-trips and reaches the snapshot and the bundle`() {
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for (choice in listOf(false, true)) {
            prefs.overlayFadeDistant = choice
            assertEquals(choice, raw.getBoolean("overlay_fade_distant", !choice))
            assertEquals(choice, Prefs(context).overlayFadeDistant)
            assertEquals(choice, Prefs(context).snapshot().overlayFadeDistant)
            assertTrue(Prefs(context).dumpAll().contains("overlay_fade_distant=$choice"))
        }
        prefs.overlayFadeDistant = null
        assertFalse("clearing removes the key", raw.contains("overlay_fade_distant"))
        assertNull(Prefs(context).snapshot().overlayFadeDistant)
    }

    @Test
    fun `a fade choice made while collecting reaches the flow`() = runTest {
        val seen = mutableListOf<PrefsSnapshot>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { prefs.flow.toList(seen) }
        runCurrent()
        prefs.overlayFadeDistant = false
        runCurrent()
        assertEquals(listOf(null, false), seen.map { it.overlayFadeDistant })
        job.cancel()
    }

    @Test
    fun `a ride ends after three minutes until the rider chooses`() {
        assertEquals(3, prefs.rideEndAfterMinutes)
        assertEquals(3, prefs.snapshot().rideEndAfterMinutes)
        assertTrue(prefs.dumpAll().lines().contains("ride_end_after_min=3"))
    }

    @Test
    fun `each ride end time round-trips and reaches the snapshot and the bundle`() {
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for (choice in listOf(5, 10, 15, 3)) {
            prefs.rideEndAfterMinutes = choice
            assertEquals(choice, raw.getInt("ride_end_after_min", -1))
            assertEquals(choice, Prefs(context).rideEndAfterMinutes)
            assertEquals(choice, Prefs(context).snapshot().rideEndAfterMinutes)
            assertTrue(Prefs(context).dumpAll().lines().contains("ride_end_after_min=$choice"))
        }
    }

    @Test
    fun `a ride end time that is not on offer becomes the nearest that is`() {
        val raw = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        for ((given, snapped) in listOf(Int.MIN_VALUE to 3, -1 to 3, 0 to 3, 4 to 3, 6 to 5, 7 to 5, 8 to 10, 12 to 10, 13 to 15, 999 to 15)) {
            raw.edit().putInt("ride_end_after_min", given).commit()
            assertEquals("stored $given", snapped, Prefs(context).rideEndAfterMinutes)
            raw.edit().clear().commit()
            prefs.rideEndAfterMinutes = given
            assertEquals("wrote $given", snapped, raw.getInt("ride_end_after_min", -1))
        }
    }

    @Test
    fun `urgent pass clearance defaults to the shipped margin when never set`() {
        // The clamp test above writes before it reads, so it says nothing
        // about the value a rider who never opens the slider actually gets -
        // and that unset path is the one every install takes. A fallback of
        // 0.5 here would veto every confident pass that clears at all, with
        // the rest of the suite still green.
        assertEquals(1.5f, prefs.urgentPassClearanceM, 0.001f)
    }
}
