// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import es.jjrh.bikeradar.AlertDecider
import es.jjrh.bikeradar.CameraLightMode
import es.jjrh.bikeradar.EBikeLockReport
import es.jjrh.bikeradar.RadarLightMode
import es.jjrh.bikeradar.RestartDebt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs

/** Tri-state so the upgrader / onboarding flow can distinguish "hasn't
 *  been asked yet" from "explicitly said no". */
enum class DashcamOwnership { UNANSWERED, YES, NO }

/** Tri-state ownership for the Bosch eBike live-data feature. Mirrors
 *  [DashcamOwnership] so the same UNANSWERED / YES / NO semantics apply:
 *  the onboarding step shows the chooser when UNANSWERED, walks through
 *  pairing on YES, skips on NO. NO is not permanent; the Settings ->
 *  eBike screen offers a promotion path back to YES. */
enum class EBikeOwnership { UNANSWERED, YES, NO }

/** Tri-state mirror of [DashcamOwnership] for the Home Assistant step.
 *  UNSET = onboarding hasn't asked the user; YES = user opted in (fields
 *  visible); NO = user opted out (skip card visible). The HA step is
 *  optional, so existing installs default to UNSET and the onboarding
 *  treats saved creds as implicit YES without writing the flag. */
enum class HaIntent { UNSET, YES, NO }

data class PrefsSnapshot(
    val serviceEnabled: Boolean,
    val alertVolume: Int,
    val alertMaxDistanceM: Int,
    val urgentPassClearanceM: Float,
    val closingSpeedCeilingMs: Int?,
    val visualMaxDistanceM: Int,
    val overlayOpacity: Float,
    val overlayOnLeft: Boolean,
    val overlayNarrow: Boolean,
    val overlayHeightPercent: Int,
    val overlayFadeDistant: Boolean?,
    val radarLongOfflineThresholdMinutes: Int,
    val radarLongOfflineCapSec: Int,
    val pausedUntilEpochMs: Long,
    val devModeUnlocked: Boolean,
    val haLastValidatedEpochMs: Long,
    val batteryLowThresholdPct: Int,
    val batteryShowLabels: Boolean,
    val dashcamOwnership: DashcamOwnership,
    val dashcamMac: String?,
    val dashcamDisplayName: String?,
    val dashcamWarnWhenOff: Boolean,
    val haIntent: HaIntent,
    val walkAwayAlarmEnabled: Boolean,
    val walkAwayAlarmThresholdSec: Int,
    val adaptiveAlertsEnabled: Boolean,
    val urgentLowSpeedEnabled: Boolean,
    val urgentUnconfidentWaitEnabled: Boolean,
    val precogEnabled: Boolean,
    val radarDropTrackFallbackEnabled: Boolean,
    val radarDropTrackWindowSec: Int,
    val turnAwareAlertsEnabled: Boolean,
    val closePassLoggingEnabled: Boolean,
    val closePassEmitMinRangeXM: Float,
    val closePassRiderSpeedFloorKmh: Int,
    val closePassClosingSpeedFloorMs: Int,
    val autoLightModeEnabled: Boolean,
    val cameraLightDayMode: CameraLightMode,
    val cameraLightNightMode: CameraLightMode,
    val radarLightAutoModeEnabled: Boolean,
    val radarLightDayMode: RadarLightMode,
    val radarLightNightMode: RadarLightMode,
    val radarMac: String?,
    val radarDisplayName: String?,
    val radarLateralOffsetCm: Int,
    val radarFirmwareRev: String?,
    val eBikeDataEnabled: Boolean,
    val eBikeOwnership: EBikeOwnership,
    val eBikeUnknownObjectLogEnabled: Boolean,
    val radarSettingsProbeEnabled: Boolean,
    val captureLoggingEnabled: Boolean,
    val setupTranscriptEnabled: Boolean,
    val radarLeftOnAlarmEnabled: Boolean,
    val rideEndAfterMinutes: Int,
) {
    /** See [Prefs.activeDashcamMac]; never the Debug scenario's lent camera,
     *  as nothing makes [Prefs.flow] emit when the lend changes
     *  (`aRunShowsTheDemoCameraAndStoresNothing`). */
    val activeDashcamMac: String?
        get() = activeDashcam(dashcamMac, dashcamOwnership)
}

/** The dashcam the app may act on: the remembered pick, but only while the
 *  rider's ownership switch is on. Turning that switch off keeps the pick so
 *  that turning it back on restores it, which is why the switch state has to
 *  be consulted at every point of use rather than once at the switch. */
private fun activeDashcam(mac: String?, ownership: DashcamOwnership): String? = mac.takeIf { ownership == DashcamOwnership.YES }

class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** What this phone has learned, which a new phone must learn again: kept
     *  out of the Android backup and the phone-to-phone transfer
     *  (`data_extraction_rules.xml`). */
    private val learned: SharedPreferences =
        context.applicationContext.getSharedPreferences(LEARNED_FILE, Context.MODE_PRIVATE)

    var firstRunComplete: Boolean
        get() = sp.getBoolean(KEY_FIRST_RUN_COMPLETE, false)
        set(v) {
            sp.edit().putBoolean(KEY_FIRST_RUN_COMPLETE, v).apply()
        }

    /** The setup screen the rider is on, numbered by
     *  [es.jjrh.bikeradar.ui.OnboardingScreen], so setup closed part-way
     *  reopens there (`OnboardingResumeTest`). In [learned]: a new phone has
     *  its own alarm volume, permissions and paired devices to go through.
     *  Means nothing once [firstRunComplete]. Not part of [snapshot] /
     *  [flow] / [dumpAll]. */
    var setupScreen: Int
        get() = learned.getInt(KEY_SETUP_SCREEN, 0)
        set(v) {
            learned.edit().putInt(KEY_SETUP_SCREEN, v).apply()
        }

    /** Whether the rider has acknowledged the riding-aid notice. Defaults to
     *  false, which is what makes one flag serve both audiences: a new install
     *  meets the screen before onboarding, and an install upgrading from a
     *  version that never wrote the key meets it once, at the next launch or
     *  in front of the first consent question another app opens.
     *  Two activities show the notice while it is false, and both store the
     *  tap: [es.jjrh.bikeradar.MainActivity] picks it as the start
     *  destination, and [es.jjrh.bikeradar.access.RadarConsentActivity] puts it
     *  in front of its question, after the decider's refusals. The second is
     *  the safety-relevant one, because it is exported and any installed app
     *  can start it; a third reader is a third way in and belongs in
     *  `NoScreenBeforeTheNoticeTest`. Deliberately absent from [snapshot] and
     *  [flow] even so. Both read it inside their composition rather than in
     *  `onCreate`'s body, so that is where to look for it, and each acts on its
     *  own tap rather than observing the key.
     *
     *  Absent from [dumpAll] for a stronger reason than that, and the reason
     *  is what keeps it out: the only way to produce a diagnostic bundle is
     *  the Debug screen, which is reached through Settings, which sits behind
     *  the notice. So this can only ever be true in a bundle that exists, and
     *  a field that can only print one value is not a diagnostic. In the
     *  session where the write itself failed it would read true as well, since
     *  the in-memory map already holds it - misreporting the one symptom it
     *  looks like it would explain. `first_run_complete` is still dumped, so
     *  "is this rider past onboarding" remains answerable. */
    var safetyNoticeAcknowledged: Boolean
        get() = sp.getBoolean(KEY_SAFETY_NOTICE_ACKNOWLEDGED, false)
        set(v) {
            sp.edit().putBoolean(KEY_SAFETY_NOTICE_ACKNOWLEDGED, v).apply()
        }

    var serviceEnabled: Boolean
        get() = sp.getBoolean(KEY_SERVICE_ENABLED, true)
        set(v) {
            sp.edit().putBoolean(KEY_SERVICE_ENABLED, v).apply()
        }

    var alertVolume: Int
        get() = sp.getInt(KEY_ALERT_VOLUME, 50)
        set(v) {
            sp.edit().putInt(KEY_ALERT_VOLUME, v).apply()
        }

    /** How close a vehicle must be predicted to come to the bike before the
     *  urgent (imminent-impact) cue is allowed to sound, measured from the
     *  bike's centreline. The awareness beeps and the all-clear read nothing
     *  from here, but that does NOT make the beeps independent of it: an
     *  urgent fire consumes the pending beep and advances the `lastBeepAtMs`
     *  the ordinary cooldown reads, and an urgent candidate is one of the
     *  disjuncts that arms a beep at all - so changing this margin can move
     *  a later beep. The all-clear genuinely is untouched; the urgent branch
     *  writes none of the clear state. Over the captures the replay gate
     *  compares, no beep or clear tally moved. Range matches the Settings
     *  slider so a hand-edited value cannot put the decider somewhere the UI
     *  cannot express. */
    var urgentPassClearanceM: Float
        get() = sp.getFloat(KEY_URGENT_PASS_CLEARANCE_M, AlertDecider.DEFAULT_PASS_CLEARANCE_M)
            .coerceIn(AlertDecider.MIN_PASS_CLEARANCE_M, AlertDecider.MAX_PASS_CLEARANCE_M)
        set(v) {
            sp.edit()
                .putFloat(
                    KEY_URGENT_PASS_CLEARANCE_M,
                    v.coerceIn(AlertDecider.MIN_PASS_CLEARANCE_M, AlertDecider.MAX_PASS_CLEARANCE_M),
                )
                .apply()
        }

    /** Closing speed (m/s) above which a target gets no beep and no urgent cue,
     *  or null for no limit. No limit until the rider moves the slider, which
     *  is the only writer; see [AlertDecider.MIN_CLOSING_CEILING_MS] for why.
     *  Stored as whole m/s with 0 meaning no limit; any other value is snapped
     *  to the nearest stop the Settings slider offers, on read and on write,
     *  so the label, the thumb and the decider never disagree. */
    var closingSpeedCeilingMs: Int?
        get() {
            val v = sp.getInt(KEY_CLOSING_SPEED_CEILING_MS, CLOSING_CEILING_NO_LIMIT)
            return if (v == CLOSING_CEILING_NO_LIMIT) null else snapClosingCeiling(v)
        }
        set(v) {
            sp.edit()
                .putInt(KEY_CLOSING_SPEED_CEILING_MS, v?.let(::snapClosingCeiling) ?: CLOSING_CEILING_NO_LIMIT)
                .apply()
        }

    /** Clamped to the Settings slider's range on read and on write
     *  (`PrefsTest` pins the clamp). The urgent cue's near-third coverage is
     *  pinned across that range only (`AlertDeciderTest`, "a near-third car at
     *  the floor closing speed fires the urgent at every slider distance"),
     *  which sweeps these bounds, so widening the slider widens the sweep and
     *  turns it red past 56 m. */
    var alertMaxDistanceM: Int
        get() = sp.getInt(KEY_ALERT_MAX_DISTANCE_M, DEFAULT_ALERT_MAX_DISTANCE_M)
            .coerceIn(MIN_ALERT_MAX_DISTANCE_M, MAX_ALERT_MAX_DISTANCE_M)
        set(v) {
            sp.edit().putInt(KEY_ALERT_MAX_DISTANCE_M, v.coerceIn(MIN_ALERT_MAX_DISTANCE_M, MAX_ALERT_MAX_DISTANCE_M)).apply()
        }

    var visualMaxDistanceM: Int
        get() = sp.getInt(KEY_VISUAL_MAX_DISTANCE_M, 50)
        set(v) {
            sp.edit().putInt(KEY_VISUAL_MAX_DISTANCE_M, v).apply()
        }

    /** Fill multiplier for the on-screen overlay (0.5..1.0). Acts on top
     *  of the per-paint alphas in [RadarOverlayView], so 1.0 leaves the
     *  overlay at its pre-feature look and lower values dim it on top of
     *  that. Floor of 0.5 keeps close-pass alerts legible against a bright
     *  app underneath. */
    var overlayOpacity: Float
        get() = sp.getFloat(KEY_OVERLAY_OPACITY, 1.0f).coerceIn(0.5f, 1.0f)
        set(v) {
            sp.edit().putFloat(KEY_OVERLAY_OPACITY, v.coerceIn(0.5f, 1.0f)).apply()
        }

    /** Put the overlay strip on the screen's left edge instead of the right.
     *  Only the window moves; nothing in the strip is mirrored. The dead-radar
     *  banner follows it ([es.jjrh.bikeradar.OverlayGeometry.banner]). */
    var overlayOnLeft: Boolean
        get() = sp.getBoolean(KEY_OVERLAY_ON_LEFT, false)
        set(v) {
            sp.edit().putBoolean(KEY_OVERLAY_ON_LEFT, v).apply()
        }

    /** Draw the overlay strip narrower ([es.jjrh.bikeradar.OverlayGeometry.strip]).
     *  The dead-radar banner keeps its width. */
    var overlayNarrow: Boolean
        get() = sp.getBoolean(KEY_OVERLAY_NARROW, false)
        set(v) {
            sp.edit().putBoolean(KEY_OVERLAY_NARROW, v).apply()
        }

    /** How much of the overlay strip's length is drawn, in percent. The
     *  window keeps its full height and the rest of it is left clear, so the
     *  bottom of the app underneath shows through. Clamped to the Settings
     *  slider's range on read and on write. */
    var overlayHeightPercent: Int
        get() = sp.getInt(KEY_OVERLAY_HEIGHT_PERCENT, MAX_OVERLAY_HEIGHT_PERCENT)
            .coerceIn(MIN_OVERLAY_HEIGHT_PERCENT, MAX_OVERLAY_HEIGHT_PERCENT)
        set(v) {
            sp.edit()
                .putInt(KEY_OVERLAY_HEIGHT_PERCENT, v.coerceIn(MIN_OVERLAY_HEIGHT_PERCENT, MAX_OVERLAY_HEIGHT_PERCENT))
                .apply()
        }

    /** Whether the overlay fades vehicles with distance: the rider's choice,
     *  or null until they make one, when it follows the radar
     *  ([es.jjrh.bikeradar.fadesWithDistance]). Null is the key's absence, so
     *  it survives a backup and an upgrade as "not chosen". */
    var overlayFadeDistant: Boolean?
        get() = if (sp.contains(KEY_OVERLAY_FADE_DISTANT)) sp.getBoolean(KEY_OVERLAY_FADE_DISTANT, true) else null
        set(v) {
            if (v == null) {
                sp.edit().remove(KEY_OVERLAY_FADE_DISTANT).apply()
            } else {
                sp.edit().putBoolean(KEY_OVERLAY_FADE_DISTANT, v).apply()
            }
        }

    /** "Count as parked after", in minutes. It decides two things. Once the
     *  radar has been offline this long, the radar and front camera loops relax
     *  their backoff cap to [radarLongOfflineCapSec], so the BLE stack idles
     *  during overnight parking instead of hammering GATT opens at the
     *  steady-state 8 s ceiling; the Settings copy names the radar's only. And
     *  once either light's own link has been down this long, a mode picked with
     *  its button is forgotten. It does not decide when a new ride starts:
     *  [es.jjrh.bikeradar.RideSummaryNotificationDecider.NEW_RIDE_GAP_MS] does.
     *
     *  With no choice stored under its own key, the older one's is read. A 30
     *  there reads as the default, since it was that key's default and cannot
     *  be told from a choice. Nothing writes the older key, so an older
     *  version of the app still finds its own value
     *  (`PrefsTest.aParkedTimeStoredUnderTheOldKeyIsReadWithItsDefaultAsFive`,
     *  `aParkedTimeChosenAfterwardsIsKeptWhateverItIsAndLeavesTheOldKeyAlone`). */
    var radarLongOfflineThresholdMinutes: Int
        get() {
            val stored = if (sp.contains(KEY_PARKED_AFTER_MIN)) {
                sp.getInt(KEY_PARKED_AFTER_MIN, PARKED_AFTER_DEFAULT_MIN)
            } else {
                sp.getInt(LEGACY_KEY_RADAR_LONG_OFFLINE_THRESHOLD_MIN, 30).let { if (it == 30) PARKED_AFTER_DEFAULT_MIN else it }
            }
            return stored.coerceIn(5, 120)
        }
        set(v) {
            sp.edit().putInt(KEY_PARKED_AFTER_MIN, v.coerceIn(5, 120)).apply()
        }

    /** Backoff cap once the radar has been offline past
     *  [radarLongOfflineThresholdMinutes]. Higher = longer idle and a
     *  slower reconnect when the radar comes back, and above 50 s a longer
     *  wait before the no-radar warning
     *  (`RadarLinkCoordinator.noRadarGraceMs`). */
    var radarLongOfflineCapSec: Int
        get() = sp.getInt(KEY_RADAR_LONG_OFFLINE_CAP_SEC, 30).coerceIn(5, 120)
        set(v) {
            sp.edit().putInt(KEY_RADAR_LONG_OFFLINE_CAP_SEC, v.coerceIn(5, 120)).apply()
        }

    /** How long the radar stays off before a ride is saved and its summary
     *  posts, in minutes: one of [RIDE_END_AFTER_CHOICES_MIN]. Any other value
     *  reads and is written as the nearest of them. */
    var rideEndAfterMinutes: Int
        get() = snapRideEndAfter(sp.getInt(KEY_RIDE_END_AFTER_MIN, DEFAULT_RIDE_END_AFTER_MIN))
        set(v) {
            sp.edit().putInt(KEY_RIDE_END_AFTER_MIN, snapRideEndAfter(v)).apply()
        }

    var pausedUntilEpochMs: Long
        get() = sp.getLong(KEY_PAUSED_UNTIL_EPOCH_MS, 0L)
        set(v) {
            sp.edit().putLong(KEY_PAUSED_UNTIL_EPOCH_MS, v).apply()
        }

    var devModeUnlocked: Boolean
        get() = sp.getBoolean(KEY_DEV_MODE_UNLOCKED, false)
        set(v) {
            sp.edit().putBoolean(KEY_DEV_MODE_UNLOCKED, v).apply()
        }

    var haLastValidatedEpochMs: Long
        get() = sp.getLong(KEY_HA_LAST_VALIDATED_EPOCH_MS, 0L)
        set(v) {
            sp.edit().putLong(KEY_HA_LAST_VALIDATED_EPOCH_MS, v).apply()
        }

    var batteryLowThresholdPct: Int
        get() = sp.getInt(KEY_BATTERY_LOW_THRESHOLD_PCT, DEFAULT_BATTERY_LOW_THRESHOLD_PCT)
        set(v) {
            sp.edit().putInt(KEY_BATTERY_LOW_THRESHOLD_PCT, v).apply()
        }

    var batteryShowLabels: Boolean
        get() = sp.getBoolean(KEY_BATTERY_SHOW_LABELS, false)
        set(v) {
            sp.edit().putBoolean(KEY_BATTERY_SHOW_LABELS, v).apply()
        }

    var dashcamOwnership: DashcamOwnership
        get() = runCatching {
            DashcamOwnership.valueOf(
                sp.getString(KEY_DASHCAM_OWNERSHIP, DashcamOwnership.UNANSWERED.name)!!,
            )
        }.getOrDefault(DashcamOwnership.UNANSWERED)
        set(v) {
            sp.edit().putString(KEY_DASHCAM_OWNERSHIP, v.name).apply()
        }

    var haIntent: HaIntent
        get() = runCatching {
            HaIntent.valueOf(sp.getString(KEY_HA_INTENT, HaIntent.UNSET.name)!!)
        }.getOrDefault(HaIntent.UNSET)
        set(v) {
            sp.edit().putString(KEY_HA_INTENT, v.name).apply()
        }

    /** Production writes go through [setDashcamPick], [clearDashcamPick] and
     *  [clearOldDemoDashcam]. */
    @set:VisibleForTesting
    var dashcamMac: String?
        get() = sp.getString(KEY_DASHCAM_MAC, null)
        set(v) {
            sp.edit().putString(KEY_DASHCAM_MAC, v).apply()
        }

    var dashcamDisplayName: String?
        get() = sp.getString(KEY_DASHCAM_DISPLAY_NAME, null)
        set(v) {
            sp.edit().putString(KEY_DASHCAM_DISPLAY_NAME, v).apply()
        }

    /** The dashcam every consumer that LINKS to the camera or READS it must
     *  go through: [dashcamMac] gated on the ownership switch. The raw value
     *  stays for the screens that show the remembered device and the picker
     *  that writes it; `theDashcamIsOnlyReachedThroughTheOwnershipGate` pins
     *  which files may read it. The demo camera while [demoDashcamLent]. */
    val activeDashcamMac: String?
        get() = if (demoDashcamLent) DEMO_DASHCAM_MAC else activeDashcam(dashcamMac, dashcamOwnership)

    /** On while [demoDashcamLent]. [snapshot] carries the stored value only,
     *  as nothing makes [flow] emit when the lend changes; [dumpAll] reports
     *  the stored setting (`DemoDashcamLendTest`). */
    var dashcamWarnWhenOff: Boolean
        get() = demoDashcamLent || storedDashcamWarnWhenOff
        set(v) {
            sp.edit().putBoolean(KEY_DASHCAM_WARN_WHEN_OFF, v).apply()
        }

    private val storedDashcamWarnWhenOff: Boolean
        get() = sp.getBoolean(KEY_DASHCAM_WARN_WHEN_OFF, false)

    /** Remember the camera the rider picked, which also answers the ownership
     *  question. [warnWhenOff] turns that warning on; false leaves it as it
     *  is. One edit, so no battery read starts with the new address and the
     *  old name (`DashcamPickerSaveTest.savingACameraIsOneChange`). */
    fun setDashcamPick(mac: String, name: String?, warnWhenOff: Boolean) {
        val e = sp.edit()
            .putString(KEY_DASHCAM_MAC, mac)
            .putString(KEY_DASHCAM_DISPLAY_NAME, name)
            .putString(KEY_DASHCAM_OWNERSHIP, DashcamOwnership.YES.name)
        if (warnWhenOff) e.putBoolean(KEY_DASHCAM_WARN_WHEN_OFF, true)
        e.apply()
    }

    /** Stop remembering the picked camera, and the warn-when-off choice made
     *  about it. One edit, so no observer sees a name with no device behind
     *  it, and the ownership switch is left alone: both pinned by
     *  `clearingTheDashcamPickIsOneChangeNotThree`. */
    fun clearDashcamPick() {
        sp.edit()
            .remove(KEY_DASHCAM_MAC)
            .remove(KEY_DASHCAM_DISPLAY_NAME)
            .putBoolean(KEY_DASHCAM_WARN_WHEN_OFF, false)
            .apply()
    }

    /** Older builds wrote the Debug scenario's demo camera into these settings
     *  and put the rider's back only when the run ended, so a run the app died
     *  in left it, or half of it, stored. That run stored it only with no
     *  camera picked, so the leftover is cleared. A stored YES becomes the
     *  unanswered question again: the leftover cannot show whether the demo or
     *  the rider gave it, so a rider who had said yes is asked once more
     *  (`anOlderBuildsDemoCameraIsClearedAndTheQuestionAskedAgain`). */
    fun clearOldDemoDashcam() {
        val mac = dashcamMac
        val name = dashcamDisplayName
        val leftover = (mac == DEMO_DASHCAM_MAC && (name == null || name == DEMO_DASHCAM_NAME)) ||
            (mac == null && name == DEMO_DASHCAM_NAME)
        if (!leftover) return
        val e = sp.edit()
            .remove(KEY_DASHCAM_MAC)
            .remove(KEY_DASHCAM_DISPLAY_NAME)
            .putBoolean(KEY_DASHCAM_WARN_WHEN_OFF, false)
        if (dashcamOwnership == DashcamOwnership.YES) e.putString(KEY_DASHCAM_OWNERSHIP, DashcamOwnership.UNANSWERED.name)
        e.apply()
    }

    /** Keep the dead-radar overlay banner up until the radar reconnects, instead
     *  of retiring it after the short cap. Only affects the plain banner: riders
     *  with NO Bosch eBike, and eBike riders whose lock the app does not know
     *  (an eBike rider with a lock reading is already gated on it); for them
     *  the banner may be the only dead-radar signal, so a safety-first rider can opt
     *  to never hide it mid-ride. Default off - an unbounded overlay is otherwise
     *  an uninstall driver. See [RadarLinkVisualDecider]. */
    var reconnectBannerPersistent: Boolean
        get() = sp.getBoolean(KEY_RECONNECT_BANNER_PERSISTENT, false)
        set(v) {
            sp.edit().putBoolean(KEY_RECONNECT_BANNER_PERSISTENT, v).apply()
        }

    /** Warn, with the radar-lost sound and a banner, when the eBike shows a
     *  ride under way and the radar has not been up during it. Default on.
     *  Needs the eBike link: nothing else tells the app the rider is riding.
     *  Off also silences a later ride whose radar stayed off since the last
     *  one. See `RadarLinkCoordinator.evaluateRadarDrop`. */
    var noRadarRideWarningEnabled: Boolean
        get() = sp.getBoolean(KEY_NO_RADAR_RIDE_WARNING, true)
        set(v) {
            sp.edit().putBoolean(KEY_NO_RADAR_RIDE_WARNING, v).apply()
        }

    /** Experimental. Let the dead-radar audio cue confirm a ride from traffic
     *  the radar reported, on a radar that cannot report the rider's own speed
     *  and for a rider with no eBike. Without it that rider's cue is not
     *  cautious, it is unreachable: both confirmation paths are defined on a
     *  speed nothing in their setup produces. Default on for that reason - a
     *  switch defaulted off would leave the bug in place for anyone who never
     *  finds it - and it is the way out for a rider who parks somewhere busy,
     *  where traffic near the ride's end can read as still riding. Reaches no
     *  other cohort: a radar with a speed channel keeps the measured speed
     *  gate. See the TRACK-PRESENCE FALLBACK note in
     *  [es.jjrh.bikeradar.RadarDropDecider] for what it costs. */
    var radarDropTrackFallbackEnabled: Boolean
        get() = sp.getBoolean(KEY_RADAR_DROP_TRACK_FALLBACK, true)
        set(v) {
            sp.edit().putBoolean(KEY_RADAR_DROP_TRACK_FALLBACK, v).apply()
        }

    /** How far back [radarDropTrackFallbackEnabled] looks for traffic when it
     *  decides whether the rider was still out on the bike at the moment the
     *  radar died. Sampled at the drop; the rider's own toggle above is read
     *  per tick, this is not.
     *
     *  The default of 30 s is the measured one: on the capture corpus it opens
     *  on 6 of 76 genuine ride-ends against the speed gate's 4, catches the
     *  same moving drops, and leaves the cue unreachable for 39% of riding time
     *  because the road behind is empty. The only other point ever measured on
     *  this gate is 45 s, which takes the ride-ends to 13 of 76 - so the cost
     *  of widening climbs steeply, and every rung above the first sits past
     *  anything measured. Do not confuse that with the SPEED gate's own "45 s
     *  hits 11", which is a different gate and a different question. The 39%
     *  is why it is a setting: on a quiet route the cue needs a longer
     *  look-back to fire at all, and the reason a longer one used to be
     *  unaffordable, the last traffic of the ride still reading as fresh when
     *  the radar goes off, is what the End ride control now answers. A rider
     *  who buys coverage this way keeps a beep at some parks; the control is
     *  how they end it.
     *
     *  It reaches the track path only. The speed gate keeps its own measured
     *  30 s ([es.jjrh.bikeradar.RadarLinkCoordinator.RADAR_DROP_ACTIVITY_FRESH_MS])
     *  whatever this says, which
     *  `RadarLinkCoordinatorTest.theSpeedGateKeepsItsOwnWindowWhateverTheRiderChooses`
     *  pins.
     *  Widening it also widens the ride wakelock's track term, or a drop this
     *  confirms could be left without the Doze protection its own timers need.
     *  That widening goes with [radarDropTrackFallbackEnabled]: the lock's own
     *  120 s floor holds either way, and only the part this setting adds is
     *  switched off with the cue it was added for. */
    var radarDropTrackWindowSec: Int
        get() = sp.getInt(KEY_RADAR_DROP_TRACK_WINDOW_SEC, RADAR_DROP_TRACK_WINDOW_DEFAULT_SEC)
            .coerceIn(RADAR_DROP_TRACK_WINDOW_MIN_SEC, RADAR_DROP_TRACK_WINDOW_MAX_SEC)
        set(v) {
            sp.edit().putInt(
                KEY_RADAR_DROP_TRACK_WINDOW_SEC,
                v.coerceIn(RADAR_DROP_TRACK_WINDOW_MIN_SEC, RADAR_DROP_TRACK_WINDOW_MAX_SEC),
            ).apply()
        }

    /** Wrist-haptic reminder when you walk off without locking the eBike (the
     *  case the walk-away alarm stays silent for). Default on - a theft-prevention
     *  nudge with an asymmetric cost (a dismissable buzz vs a stolen bike).
     *  eBike-only. See [ForgotToLockDecider]. */
    var forgotToLockAlertEnabled: Boolean
        get() = sp.getBoolean(KEY_FORGOT_TO_LOCK_ALERT, true)
        set(v) {
            sp.edit().putBoolean(KEY_FORGOT_TO_LOCK_ALERT, v).apply()
        }

    /** Sticky bit set the first time the user dismisses the capture-log
     *  share warning dialog. Used so the warning only shows once.
     *
     *  Superseded by [captureLogShareWarningSeenV2] and still written so a
     *  downgrade does not re-prompt; nothing reads it any more. */
    var captureLogShareWarningSeen: Boolean
        get() = sp.getBoolean(KEY_CAPTURE_LOG_SHARE_WARNING_SEEN, false)
        set(v) {
            sp.edit().putBoolean(KEY_CAPTURE_LOG_SHARE_WARNING_SEEN, v).apply()
        }

    /** The sticky bit the share dialog actually reads.
     *
     *  A second key rather than a condition on the first, because the dialog's
     *  body gained a category the old one never mentioned: with the setup
     *  transcript on, a capture log carries the radar's hardware identifiers.
     *  A rider who dismissed the old dialog would otherwise never see the new
     *  body, and that rider is precisely the one filing a hardware report.
     *
     *  Keying it on the transcript toggle instead was tried and is wrong: the
     *  transcript is excluded from the Share list until it CLOSES, and what
     *  closes it is the rider turning that toggle off, so the toggle reads
     *  false exactly when the file carrying identifiers becomes shareable. */
    var captureLogShareWarningSeenV2: Boolean
        get() = sp.getBoolean(KEY_CAPTURE_LOG_SHARE_WARNING_SEEN_V2, false)
        set(v) {
            sp.edit().putBoolean(KEY_CAPTURE_LOG_SHARE_WARNING_SEEN_V2, v).apply()
        }

    /** Master toggle for the walk-away alarm (radar-off-while-dashcam-
     *  on notification). Default on: asymmetric cost - false positive
     *  is one swipe, false negative is a drained or stolen dashcam.
     *  It once also needed [dashcamWarnWhenOff]; [migrateWalkAwayAlarms]
     *  keeps that rider's alarm silent across the change. */
    var walkAwayAlarmEnabled: Boolean
        get() = sp.getBoolean(KEY_WALKAWAY_ENABLED, true)
        set(v) {
            sp.edit().putBoolean(KEY_WALKAWAY_ENABLED, v).apply()
        }

    /** Once per install, for a rider past setup (`WalkAwayAlarmMigrationTest`).
     *  With a front camera picked and the overlay's camera-off warning off
     *  they could not hear the walk-away alarm while it needed that warning,
     *  so it is switched off rather than starting to sound now. That reads the
     *  remembered pick, so a camera switched off in Settings stays silent when
     *  it is switched back on. The radar-left-on alarm, new to them, starts
     *  as their walk-away switch stood: a rider who had turned that off is
     *  not given another alarm. The overlay warning does not reach it, since
     *  that warning defaulted off and was never a choice about an alarm. */
    fun migrateWalkAwayAlarms() {
        if (sp.getBoolean(KEY_WALKAWAY_ALARMS_MIGRATED, false)) return
        val e = sp.edit().putBoolean(KEY_WALKAWAY_ALARMS_MIGRATED, true)
        if (firstRunComplete) {
            val switchedOn = walkAwayAlarmEnabled
            if (switchedOn && dashcamMac != null && !dashcamWarnWhenOff) e.putBoolean(KEY_WALKAWAY_ENABLED, false)
            e.putBoolean(KEY_RADAR_LEFT_ON_ALARM, switchedOn)
        }
        e.apply()
    }

    /** Set once [es.jjrh.bikeradar.LogRedaction.maskStoredFilesOnce] has finished
     *  on this phone's files, which do not travel in a backup, so this does not
     *  either. Runtime state, not part of [snapshot] / [flow] / [dumpAll]. */
    var storedFilesMasked: Boolean
        get() = learned.getBoolean(KEY_STORED_FILES_MASKED, false)
        set(v) {
            learned.edit().putBoolean(KEY_STORED_FILES_MASKED, v).apply()
        }

    /** The eBike lock state this phone last heard, and when it first heard it,
     *  so a restart that hears the same state keeps that time in Home
     *  Assistant ([es.jjrh.bikeradar.HaPublisher.offerEBikeLock]), and one
     *  that never reached it is sent at the next start
     *  ([es.jjrh.bikeradar.HaPublisher.resendHeardLock]). Deleted when eBike
     *  data is switched off ([eBikeDataEnabled]).
     *  In [learned], since it describes this phone. Both fields in one edit,
     *  which also clears [ebikeLockDelivered]. Not part of [snapshot] / [flow]
     *  / [dumpAll] (`EBikeLockHeardPrefsTest`). */
    var ebikeLockHeard: EBikeLockReport?
        get() {
            val since = learned.getString(KEY_EBIKE_LOCK_HEARD_SINCE, null) ?: return null
            if (!learned.contains(KEY_EBIKE_LOCK_HEARD_LOCKED)) return null
            return EBikeLockReport(learned.getBoolean(KEY_EBIKE_LOCK_HEARD_LOCKED, false), since)
        }
        set(v) {
            val e = learned.edit().remove(KEY_EBIKE_LOCK_DELIVERED)
            if (v == null) {
                e.remove(KEY_EBIKE_LOCK_HEARD_LOCKED).remove(KEY_EBIKE_LOCK_HEARD_SINCE)
            } else {
                e.putBoolean(KEY_EBIKE_LOCK_HEARD_LOCKED, v.locked).putString(KEY_EBIKE_LOCK_HEARD_SINCE, v.sinceIso)
            }
            e.apply()
        }

    /** Whether Home Assistant got [ebikeLockHeard]. In [learned]. */
    var ebikeLockDelivered: Boolean
        get() = learned.getBoolean(KEY_EBIKE_LOCK_DELIVERED, false)
        set(v) {
            learned.edit().putBoolean(KEY_EBIKE_LOCK_DELIVERED, v).apply()
        }

    /** Set when eBike data is switched off with a lock state stored or
     *  [ebikeBatterySent], until the retirement of Home Assistant's copies
     *  ends, a lock is heard, or a drive battery level offered with eBike
     *  data back on has the battery entity kept for it
     *  ([es.jjrh.bikeradar.HaPublisher.retireEBikeLock]). Holds no state and
     *  no time. In [learned]. */
    var ebikeLockRetirePending: Boolean
        get() = learned.getBoolean(KEY_EBIKE_LOCK_RETIRE_PENDING, false)
        set(v) {
            learned.edit().putBoolean(KEY_EBIKE_LOCK_RETIRE_PENDING, v).apply()
        }

    /** Whether the drive battery's entity may be in Home Assistant, so a
     *  switch-off must retire it: set before a publish is attempted, and when
     *  a retirement keeps the entity for a level. Holds no level. In
     *  [learned]. Written with commit() when it turns true, so the mark is on
     *  disk before the discovery goes out. */
    var ebikeBatterySent: Boolean
        get() = learned.getBoolean(KEY_EBIKE_BATTERY_SENT, false)

        @SuppressLint("ApplySharedPref")
        set(v) {
            val e = learned.edit().putBoolean(KEY_EBIKE_BATTERY_SENT, v)
            if (v && !ebikeBatterySent) e.commit() else e.apply()
        }

    /** Deletes [ebikeLockHeard] and [ebikeBatterySent], setting
     *  [ebikeLockRetirePending] if either was there, in one edit
     *  (`EBikeLockHeardPrefsTest`). */
    fun forgetEBikeLock() {
        if (!learned.contains(KEY_EBIKE_LOCK_HEARD_SINCE) && !ebikeBatterySent) return
        learned.edit()
            .putBoolean(KEY_EBIKE_LOCK_RETIRE_PENDING, true)
            .remove(KEY_EBIKE_LOCK_HEARD_LOCKED)
            .remove(KEY_EBIKE_LOCK_HEARD_SINCE)
            .remove(KEY_EBIKE_LOCK_DELIVERED)
            .remove(KEY_EBIKE_BATTERY_SENT)
            .apply()
    }

    /** The radar-left-on alarm: the walk-away alarm, sounded once when the
     *  rider walks out of range with the radar still on, with or without a
     *  front camera ([es.jjrh.bikeradar.RadarLeftOnDecider]). Separate from
     *  [walkAwayAlarmEnabled], which governs only the camera-heard alarm. */
    var radarLeftOnAlarmEnabled: Boolean
        get() = sp.getBoolean(KEY_RADAR_LEFT_ON_ALARM, true)
        set(v) {
            sp.edit().putBoolean(KEY_RADAR_LEFT_ON_ALARM, v).apply()
        }

    /** Clean switch-offs this phone has seen from the radar at [mac], toward
     *  the [es.jjrh.bikeradar.RadarLeftOnDecider.CALIBRATION_SWITCH_OFFS] the
     *  alarm needs before it can sound. One radar is remembered at a time, so
     *  a different radar starts from 0, and so does the same one after a
     *  system update, which has changed how a switch-off ends before
     *  (`RadarLeftOnCalibrationPrefsTest`). */
    fun radarLeftOnSwitchOffs(mac: String): Int {
        val sameRadar = learned.getString(KEY_RADAR_LEFT_ON_CAL_MAC, null).equals(mac, ignoreCase = true)
        val sameSystem = learned.getString(KEY_RADAR_LEFT_ON_CAL_BUILD, null) == android.os.Build.FINGERPRINT
        return if (sameRadar && sameSystem) learned.getInt(KEY_RADAR_LEFT_ON_CAL_COUNT, 0) else 0
    }

    /** One edit, so the count is never read against another radar or build. */
    fun setRadarLeftOnSwitchOffs(mac: String, count: Int) {
        learned.edit()
            .putString(KEY_RADAR_LEFT_ON_CAL_MAC, mac)
            .putString(KEY_RADAR_LEFT_ON_CAL_BUILD, android.os.Build.FINGERPRINT)
            .putInt(KEY_RADAR_LEFT_ON_CAL_COUNT, count)
            .apply()
    }

    /** Threshold in seconds for the walk-away alarm. Min 15 s (any
     *  tighter races the radar reconnect loop), max 120 s (beyond
     *  that the rider is too far from the bike to act). Default 30 s
     *  is a compromise between caution (longer waits cover the
     *  rider's final lock-up fiddle) and urgency (shorter waits
     *  catch the rider before they walk out of earshot). */
    var walkAwayAlarmThresholdSec: Int
        get() = sp.getInt(KEY_WALKAWAY_THRESHOLD_SEC, 30).coerceIn(15, 120)
        set(v) {
            sp.edit().putInt(KEY_WALKAWAY_THRESHOLD_SEC, v.coerceIn(15, 120)).apply()
        }

    /** When true, the closing-speed colour bands on the overlay scale
     *  with the rider's own bike speed: a stopped rider sees amber /
     *  red sooner (any approach feels threatening when you can't move),
     *  a cruising rider sees them later (a 40 km/h closer is just
     *  traffic when you're doing 30). Covers the walk-of-shame case
     *  — puncture by the roadside — without a separate feature. */
    var adaptiveAlertsEnabled: Boolean
        get() = sp.getBoolean(KEY_ADAPTIVE_ALERTS, true)
        set(v) {
            sp.edit().putBoolean(KEY_ADAPTIVE_ALERTS, v).apply()
        }

    /** Fire the urgent imminent-impact cue while still riding at low speed
     *  (<= [es.jjrh.bikeradar.AlertDecider.URGENT_MOVING_MAX_KMH]), not only
     *  once stopped - the decelerating-into-a-junction case. Moving fires
     *  demand a stricter closing floor so routine overtakes stay on the
     *  ordinary tier beeps. Default on; the toggle is the safety valve if
     *  the extra urgents prove annoying on real rides. */
    var urgentLowSpeedEnabled: Boolean
        get() = sp.getBoolean(KEY_URGENT_LOW_SPEED, true)
        set(v) {
            sp.edit().putBoolean(KEY_URGENT_LOW_SPEED, v).apply()
        }

    /** Experimental. Hold the urgent cue for a vehicle already off to one
     *  side until its approach shows where it will pass, for up to
     *  [es.jjrh.bikeradar.AlertDecider.URGENT_UNCONFIDENT_WAIT_MS]. Fewer
     *  urgents for cars passing wide, at the cost of a later first urgent
     *  on some close ones, and none at all for a car the matured prediction
     *  wrongly calls wide or that stops qualifying before the wait ends.
     *  Default off until rides show it is worth that. */
    var urgentUnconfidentWaitEnabled: Boolean
        get() = sp.getBoolean(KEY_URGENT_UNCONFIDENT_WAIT, false)
        set(v) {
            sp.edit().putBoolean(KEY_URGENT_UNCONFIDENT_WAIT, v).apply()
        }

    /** Experimental. When true, the overlay renders each vehicle at its
     *  predicted position 1 s from now (extrapolated from the decoder's
     *  closing speed + lateral velocity) rather than its current
     *  position. Turns a position-only view into an intent view:
     *  overtakers swinging wide show that swing a second before it
     *  happens. Default off because the prediction can look jittery
     *  when lateral velocity is noisy. */
    var precogEnabled: Boolean
        get() = sp.getBoolean(KEY_PRECOG, false)
        set(v) {
            sp.edit().putBoolean(KEY_PRECOG, v).apply()
        }

    /** Hold the alert episode open through substantial corners. Cornering
     *  sweeps the radar's rear cone off every followed car, so without the
     *  hold each 90-degree turn with a follower produces a spurious all-clear
     *  plus a fresh beep when the same car is reacquired seconds later. Uses
     *  the gyroscope only while a ride is live. Default on.
     *
     *  Off, the decider sees no turn at all, so it also switches off the
     *  stricter mid-turn bar in [es.jjrh.bikeradar.BornCloseGate]: a vehicle
     *  first seen close behind can then earn its beep on closing a turn
     *  produced. Pinned by
     *  `OverlayPipelineDrivingTest.theCornerSettingAlsoGovernsTheCloseBehindFilter`.
     *  The setting and TURNING also shape the ride's passed count, through the
     *  ride statistics' own copy of that filter
     *  (`theCornerSettingAlsoGovernsWhichCarsFirstSeenCloseArePassed`). */
    var turnAwareAlertsEnabled: Boolean
        get() = sp.getBoolean(KEY_TURN_AWARE_ALERTS, true)
        set(v) {
            sp.edit().putBoolean(KEY_TURN_AWARE_ALERTS, v).apply()
        }

    /** Master toggle for close-pass event logging to Home Assistant.
     *  Off by default; opt-in because the feature is only useful if
     *  the user actually wants the dataset and has HA wired up. */
    var closePassLoggingEnabled: Boolean
        get() = sp.getBoolean(KEY_CLOSE_PASS_ENABLED, false)
        set(v) {
            sp.edit().putBoolean(KEY_CLOSE_PASS_ENABLED, v).apply()
        }

    /** Advanced: emit an event only if the clearance where the vehicle drew
     *  level was below this many metres. Default 1.0 m keeps the
     *  dataset focused on genuinely-unsafe passes; noise rejected
     *  here rather than filtered downstream. */
    var closePassEmitMinRangeXM: Float
        get() = sp.getFloat(KEY_CLOSE_PASS_EMIT_MIN_X_M, 1.0f).coerceIn(0.3f, 2.0f)
        set(v) {
            sp.edit().putFloat(KEY_CLOSE_PASS_EMIT_MIN_X_M, v.coerceIn(0.3f, 2.0f)).apply()
        }

    /** Advanced: minimum rider bike speed (km/h) for the detector to
     *  arm, checked on each frame the vehicle closes in until one passes.
     *  Storage stays in km/h - that's the unit the rider thinks in
     *  and the Settings slider exposes - while the engine consumes
     *  m/s via [closePassRiderSpeedFloorMs]. */
    var closePassRiderSpeedFloorKmh: Int
        get() = sp.getInt(KEY_CLOSE_PASS_RIDER_FLOOR_KMH, 15).coerceIn(5, 30)
        set(v) {
            sp.edit().putInt(KEY_CLOSE_PASS_RIDER_FLOOR_KMH, v.coerceIn(5, 30)).apply()
        }

    /** Same value as [closePassRiderSpeedFloorKmh], converted to m/s
     *  for the detector's m/s-canonical API. Read-only - the slider
     *  writes km/h. Float so the gate compares at full 0.25-m/s
     *  resolution. */
    val closePassRiderSpeedFloorMs: Float
        get() = closePassRiderSpeedFloorKmh / 3.6f

    /** Advanced: minimum closing speed (m/s) for the detector to arm.
     *  Filters lane-matched cruising and filtering — if the vehicle
     *  isn't genuinely overtaking, it's not a close pass. */
    var closePassClosingSpeedFloorMs: Int
        get() = sp.getInt(KEY_CLOSE_PASS_CLOSING_FLOOR_MS, 6).coerceIn(3, 15)
        set(v) {
            sp.edit().putInt(KEY_CLOSE_PASS_CLOSING_FLOOR_MS, v.coerceIn(3, 15)).apply()
        }

    /** Master toggle for front camera/light auto-mode. Default off: opt-in feature.
     *  When off, no BLE writes are sent to the light regardless of other settings. */
    var autoLightModeEnabled: Boolean
        get() = sp.getBoolean(KEY_AUTO_LIGHT_MODE, false)
        set(v) {
            sp.edit().putBoolean(KEY_AUTO_LIGHT_MODE, v).apply()
        }

    /** Light mode applied at front camera/light connect time (before local sunset). */
    var cameraLightDayMode: CameraLightMode
        get() = runCatching {
            CameraLightMode.valueOf(sp.getString(KEY_CAMERA_LIGHT_DAY_MODE, CameraLightMode.DAY_FLASH.name)!!)
        }.getOrDefault(CameraLightMode.DAY_FLASH)
        set(v) {
            sp.edit().putString(KEY_CAMERA_LIGHT_DAY_MODE, v.name).apply()
        }

    /** Light mode applied at local sunset. */
    var cameraLightNightMode: CameraLightMode
        get() = runCatching {
            CameraLightMode.valueOf(sp.getString(KEY_CAMERA_LIGHT_NIGHT_MODE, CameraLightMode.LOW.name)!!)
        }.getOrDefault(CameraLightMode.LOW)
        set(v) {
            sp.edit().putString(KEY_CAMERA_LIGHT_NIGHT_MODE, v.name).apply()
        }

    /** Auto-switch the rear radar's tail light by time of day, mirroring the
     *  dashcam light. Independent of [autoLightModeEnabled] so a rider can run
     *  either light's auto-mode without the other. Off by default (opt-in). */
    var radarLightAutoModeEnabled: Boolean
        get() = sp.getBoolean(KEY_RADAR_LIGHT_AUTO_MODE, false)
        set(v) {
            sp.edit().putBoolean(KEY_RADAR_LIGHT_AUTO_MODE, v).apply()
        }

    /** Radar tail-light mode applied at radar connect (before local sunset). */
    var radarLightDayMode: RadarLightMode
        get() = runCatching {
            RadarLightMode.valueOf(sp.getString(KEY_RADAR_LIGHT_DAY_MODE, RadarLightMode.DAY_FLASH.name)!!)
        }.getOrDefault(RadarLightMode.DAY_FLASH)
        set(v) {
            sp.edit().putString(KEY_RADAR_LIGHT_DAY_MODE, v.name).apply()
        }

    /** Radar tail-light mode applied at local sunset. */
    var radarLightNightMode: RadarLightMode
        get() = runCatching {
            RadarLightMode.valueOf(sp.getString(KEY_RADAR_LIGHT_NIGHT_MODE, RadarLightMode.NIGHT_FLASH.name)!!)
        }.getOrDefault(RadarLightMode.NIGHT_FLASH)
        set(v) {
            sp.edit().putString(KEY_RADAR_LIGHT_NIGHT_MODE, v.name).apply()
        }

    /** Rider-entered manual location (latitude) for the sunrise/sunset light
     *  auto-mode, stored as exact [Double] bits. Null (key absent) = unset.
     *  Feeds the location-decliner path only: [es.jjrh.bikeradar.RideLocationResolver]
     *  prefers valid manual coordinates over the approximate area over the London fallback,
     *  so a rider who declines location can still get accurate light-switch
     *  times without a timezone or country guess. Raw Double bits so a boundary
     *  value round-trips exactly; the resolver re-validates finiteness + range
     *  on read, so a corrupt pref can never reach the solar calc. Set both or
     *  neither - a single coordinate is not a point
     *  ([es.jjrh.bikeradar.RideLocationResolver.validManualLocation] enforces
     *  it). Deliberately NOT in [snapshot] / [flow]: it is read on demand by the
     *  light controllers and the Settings screen, and a home coordinate should
     *  not ride the app-wide reactive snapshot.
     *
     *  In the ordinary prefs file, so these ride the Android backup. That is
     *  intended - a new phone should not cost the rider working light times -
     *  so do not move them behind a `domain="sharedpref"` exclusion.
     *  `scripts/privacy-disclosure-check.sh` pins the matching disclosure. */
    val manualLocationLat: Double?
        get() = if (sp.contains(KEY_MANUAL_LOCATION_LAT)) {
            Double.fromBits(sp.getLong(KEY_MANUAL_LOCATION_LAT, 0L))
        } else {
            null
        }

    /** Longitude partner of [manualLocationLat]; see its KDoc for the storage,
     *  precedence, and both-or-neither contract. */
    val manualLocationLon: Double?
        get() = if (sp.contains(KEY_MANUAL_LOCATION_LON)) {
            Double.fromBits(sp.getLong(KEY_MANUAL_LOCATION_LON, 0L))
        } else {
            null
        }

    /** Write or clear BOTH manual coordinates in a SINGLE edit transaction.
     *  Atomic on purpose: two separate `apply()`s could be interrupted by a
     *  process death between them, leaving a hybrid pair (new latitude + stale
     *  longitude) that the both-present check passes and the solar calc would
     *  silently use. Pass a null for either to clear both. */
    fun setManualLocation(lat: Double?, lon: Double?) {
        val e = sp.edit()
        if (lat == null || lon == null) {
            e.remove(KEY_MANUAL_LOCATION_LAT).remove(KEY_MANUAL_LOCATION_LON)
        } else {
            e.putLong(KEY_MANUAL_LOCATION_LAT, lat.toRawBits())
                .putLong(KEY_MANUAL_LOCATION_LON, lon.toRawBits())
        }
        e.apply()
    }

    /** Calls [onChange] after any write to a setting the saved approximate area
     *  depends on: either light auto-mode, the front camera, or the manual
     *  coordinates ([es.jjrh.bikeradar.LocationCache]). Returns the listener,
     *  which the caller must keep: SharedPreferences holds it weakly. */
    fun onLocationSettingsChange(onChange: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val keys = setOf(
            KEY_AUTO_LIGHT_MODE,
            KEY_RADAR_LIGHT_AUTO_MODE,
            KEY_DASHCAM_OWNERSHIP,
            KEY_DASHCAM_MAC,
            KEY_MANUAL_LOCATION_LAT,
            KEY_MANUAL_LOCATION_LON,
        )
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            // A null key is a clear() of the whole file; none exists today.
            if (key == null || key in keys) onChange()
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    /** MAC of the radar the rider explicitly pinned for this bike, or null to
     *  use name-match. See [es.jjrh.bikeradar.RadarSelection]. Production
     *  writes go through [setRadarPin]. */
    @set:VisibleForTesting
    var radarMac: String?
        get() = sp.getString(KEY_RADAR_MAC, null)
        set(v) {
            sp.edit().putString(KEY_RADAR_MAC, v).apply()
        }

    /** Display name of the pinned radar, written with [radarMac]. */
    @set:VisibleForTesting
    var radarDisplayName: String?
        get() = sp.getString(KEY_RADAR_DISPLAY_NAME, null)
        set(v) {
            sp.edit().putString(KEY_RADAR_DISPLAY_NAME, v).apply()
        }

    /** Write a radar pin in ONE edit, so no observer sees the new address
     *  under the old name, and drop [radarFirmwareRev] unless
     *  [keepFirmwareRev] (`PrefsTest.pinningARadarIsOneChange`). */
    fun setRadarPin(mac: String, name: String, keepFirmwareRev: Boolean) {
        val e = sp.edit()
            .putString(KEY_RADAR_MAC, mac)
            .putString(KEY_RADAR_DISPLAY_NAME, name)
        if (!keepFirmwareRev) e.remove(KEY_RADAR_FIRMWARE_REV)
        e.apply()
    }

    /** Lateral offset of the radar's mount from the bike centreline, in cm.
     *  Positive = mounted right of centre, negative = left, 0 = centred (no
     *  correction). The decoder adds this to every target's rangeX so a car
     *  directly behind the bike reads centred even when the radar sits off to
     *  one side - fixing both the overlay position and the alongside-vs-behind
     *  classification. Clamped to +/-[RADAR_LATERAL_OFFSET_MAX_CM]; the Settings
     *  slider writes 0 (centred), or a magnitude from
     *  [RADAR_LATERAL_OFFSET_MIN_CM]..[RADAR_LATERAL_OFFSET_MAX_CM] cm on either
     *  side (1 cm granularity above the minimum). */
    var radarLateralOffsetCm: Int
        get() = sp.getInt(KEY_RADAR_LATERAL_OFFSET_CM, 0)
            .coerceIn(-RADAR_LATERAL_OFFSET_MAX_CM, RADAR_LATERAL_OFFSET_MAX_CM)
        set(v) {
            sp.edit().putInt(
                KEY_RADAR_LATERAL_OFFSET_CM,
                v.coerceIn(-RADAR_LATERAL_OFFSET_MAX_CM, RADAR_LATERAL_OFFSET_MAX_CM),
            ).apply()
        }

    /** Firmware revision string last read from the connected radar's standard
     *  Device Information Service (the enabling sequence reads it on every
     *  connection). Null until the first successful read; kept across
     *  sessions and shows on the Settings radar card and in capture-log
     *  lines.
     *
     *  Describes the LAST-CONNECTED radar, not a specific unit: pinning a
     *  different radar in Settings clears it, and every successful
     *  connection overwrites it, so a stale value can only outlive a radar
     *  swap for as long as the new unit's first firmware read fails. */
    var radarFirmwareRev: String?
        get() = sp.getString(KEY_RADAR_FIRMWARE_REV, null)
        set(v) {
            sp.edit().putString(KEY_RADAR_FIRMWARE_REV, v).apply()
        }

    /** What a radar connection attempt found and where it stopped, as formatted
     *  by [es.jjrh.bikeradar.LinkProbe]. Diagnostic, not a setting: it answers
     *  "why does this radar never go live?" for a rider whose device aborts
     *  before the capture log is ever opened.
     *
     *  The stamp is when this RESULT was first seen, not when the last attempt
     *  ran - an aborting link repeats the same answer every 1.5 s and the writer
     *  skips the unchanged rewrite. The writer keeps a first-seen stamp per
     *  distinct answer and seeds it from this value at process start, so a link
     *  alternating between two stopping points, or one carried across a reboot,
     *  still reports how long it has been failing. That skip does NOT bound the
     *  write rate: an alternating link changes the answer every attempt and so
     *  rewrites every attempt. Deliberately absent from
     *  [PrefsSnapshot]: no screen observes it, and a reconnect loop would
     *  otherwise recompose the UI on every attempt. */
    var radarLinkProbe: String?
        get() = sp.getString(KEY_RADAR_LINK_PROBE, null)
        set(v) {
            sp.edit().putString(KEY_RADAR_LINK_PROBE, v).apply()
        }

    /** Where the FRONT CAMERA link last stopped, same shape and same reasons
     *  as [radarLinkProbe] and written by the same recorder.
     *
     *  Its own slot rather than a shared one because the two links fail
     *  independently and for different reasons, and a single slot would let
     *  whichever reconnected last erase the other's answer - which is exactly
     *  the report worth having when only one of the two devices is broken.
     *  Deliberately absent from [PrefsSnapshot] for the same reason as the
     *  radar's: no screen observes it, and a reconnect loop would otherwise
     *  recompose the UI on every attempt. */
    var cameraLinkProbe: String?
        get() = sp.getString(KEY_CAMERA_LINK_PROBE, null)
        set(v) {
            sp.edit().putString(KEY_CAMERA_LINK_PROBE, v).apply()
        }

    /** Packet tally from the last legacy-stream session, printed in the
     *  diagnostic bundle and the problem report beside [radarLinkProbe].
     *
     *  The probe says where a link STOPPED; this says what a link that got
     *  all the way through actually carried. On a range-only radar those are
     *  different questions, and the second one has no other answer: a silent
     *  stream, an empty road, an unparsable stream and one that parses to
     *  nothing are indistinguishable without the counts. Stored rather than
     *  left in the link journal because a flapping link scrolls that journal's
     *  line cap. Deliberately absent from [PrefsSnapshot]: no screen observes
     *  it, and a reconnect loop would recompose the UI on every session. */
    var radarLegacyTally: String?
        get() = sp.getString(KEY_RADAR_LEGACY_TALLY, null)
        set(v) {
            sp.edit().putString(KEY_RADAR_LEGACY_TALLY, v).apply()
        }

    /** Address of the radar that streamed last, when that stream was distance
     *  only; null once any radar's V2 stream has started since. The link
     *  writes it (`RadarLinkLegacyStreamTest.aLegacyStreamThatDeliversIsRememberedAsDistanceOnly`,
     *  `aV2FrameFromAnotherRadarForgetsTheRememberedOne`), once per
     *  connection (`aSecondV2FrameLeavesTheRememberedRadarAlone`,
     *  `aSecondLegacyFrameLeavesTheRememberedRadarAlone`). The screens that
     *  go by it while no radar streams do so through
     *  [es.jjrh.bikeradar.RadarSelection.reportsDistanceOnly], whose KDoc
     *  names them, and the home close-pass card through
     *  [es.jjrh.bikeradar.RadarSelection.lastRideDistanceOnly]. Not in
     *  [PrefsSnapshot]: its readers take it directly. */
    var rangeOnlyRadarMac: String?
        get() = sp.getString(KEY_RANGE_ONLY_RADAR_MAC, null)
        set(v) {
            sp.edit().putString(KEY_RANGE_ONLY_RADAR_MAC, v).apply()
        }

    /** Enable the Bosch eBike live-data reader. Off by default. When off, the
     *  read-only status reader is never started and every downstream consumer
     *  (AlertDecider stationary override, walk-away disarm gate) sees a null
     *  `LiveDataSnapshot` and falls back to the radar's own bike-speed reading.
     *  Requires a Bosch Smart System eBike and the Bosch Flow app running;
     *  there is nothing to pair in this app - the reader listens on the link
     *  Flow already holds.
     *
     *  The getter performs a one-shot migration from the previous storage key
     *  (`ldi_enabled`, from when the feature was named after the official LDI
     *  protocol) so existing users keep their setting across the upgrade. The
     *  migration also clears two now-deleted legacy keys
     *  ([LEGACY_KEY_LDI_BONDED_ADDRESS], [LEGACY_KEY_LDI_ONBOARDING_RESUME]).
     *
     *  Switching it off deletes [ebikeLockHeard] and [ebikeBatterySent]
     *  ([forgetEBikeLock]) here, so with no service running too
     *  (`EBikeLockHeardPrefsTest`). */
    var eBikeDataEnabled: Boolean
        get() {
            if (sp.contains(LEGACY_KEY_LDI_ENABLED) && !sp.contains(KEY_EBIKE_DATA_ENABLED)) {
                val legacy = sp.getBoolean(LEGACY_KEY_LDI_ENABLED, false)
                sp.edit()
                    .putBoolean(KEY_EBIKE_DATA_ENABLED, legacy)
                    .remove(LEGACY_KEY_LDI_ENABLED)
                    .remove(LEGACY_KEY_LDI_BONDED_ADDRESS)
                    .remove(LEGACY_KEY_LDI_ONBOARDING_RESUME)
                    .apply()
                return legacy
            }
            return sp.getBoolean(KEY_EBIKE_DATA_ENABLED, false)
        }
        set(v) {
            sp.edit().putBoolean(KEY_EBIKE_DATA_ENABLED, v).apply()
            if (!v) forgetEBikeLock()
        }

    /** Rider's answer to the "do you have a Bosch Smart System eBike?"
     *  question. UNANSWERED = onboarding's eBike step hasn't run yet,
     *  show the chooser. YES = rider has one and pairing is the next
     *  step. NO = rider doesn't (or doesn't want this feature). NO is
     *  not permanent; Settings -> eBike offers a promotion back to YES. */
    var eBikeOwnership: EBikeOwnership
        get() = runCatching {
            EBikeOwnership.valueOf(
                sp.getString(KEY_EBIKE_OWNERSHIP, EBikeOwnership.UNANSWERED.name)!!,
            )
        }.getOrDefault(EBikeOwnership.UNANSWERED)
        set(v) {
            sp.edit().putString(KEY_EBIKE_OWNERSHIP, v.name).apply()
        }

    /** Debug: log every marker-`0x30` record on the proprietary eBike status
     *  stream whose object ID is not yet mapped in [EBikeStatusDecoder]. Off
     *  by default. Lives on the Debug screen because its only purpose is the
     *  one-off pinning exercise for the still-unmapped flags (lock, light,
     *  charger, light-reserve, diagnosis, wheel-at-rest, ambient brightness,
     *  time): turn on, capture a session that toggles each state, diff the
     *  resulting `ebike_unk obj=0x.... val=...` lines either side of each
     *  transition, then turn off again. */
    var eBikeUnknownObjectLogEnabled: Boolean
        get() = sp.getBoolean(KEY_EBIKE_UNKNOWN_OBJ_LOG, false)
        set(v) {
            sp.edit().putBoolean(KEY_EBIKE_UNKNOWN_OBJ_LOG, v).apply()
        }

    /** Debug-only: after the V2 handshake, subscribe the rear radar's
     *  control-service notify characteristics (6a4e2f14 / 6a4e2f12) and log
     *  every frame as `radar_2f14` / `radar_2f12` capture lines. Off by
     *  default. Its only purpose is the one-off bench exercise to pin the
     *  radar tail-light mode-state encoding: the radar hosts the same control
     *  service (6a4e2f00) as the front camera, but its light-mode command is
     *  unverified. Turn on, cycle the radar light modes via the button or the
     *  Varia app, diff the logged frames against each mode, then turn off.
     *  Subscribed only post-handshake so it cannot interfere with the V2
     *  enabling sequence, and gated so production rides never touch these
     *  CCCDs. */
    var radarSettingsProbeEnabled: Boolean
        get() = sp.getBoolean(KEY_RADAR_SETTINGS_PROBE, false)
        set(v) {
            sp.edit().putBoolean(KEY_RADAR_SETTINGS_PROBE, v).apply()
        }

    /** Master switch for the per-ride capture log. Off by default: the log
     *  records the exact timing of every radar packet, BLE notify and eBike
     *  snapshot to app-specific external storage - ride-tracking-grade data
     *  the app should not write unprompted. Enable it on the Debug screen to
     *  produce a log for bug reports or analysis; when off,
     *  [CaptureLogManager.open] is a no-op and no file is created. */
    var captureLoggingEnabled: Boolean
        get() = sp.getBoolean(KEY_CAPTURE_LOGGING, false)
        set(v) {
            sp.edit().putBoolean(KEY_CAPTURE_LOGGING, v).apply()
        }

    /** Extend capture logs back to the start of each radar connection: the
     *  connection states, the discovered services and every handshake step -
     *  including the abort, for a radar that never gets further - land in the
     *  file, and one file spans the whole reconnect loop instead of one per
     *  attempt. The debugging mode for "my radar never shows as connected".
     *  Off by default; does nothing unless [captureLoggingEnabled] is also on.
     *  The transcript carries the radar's hardware identifiers - its DIS
     *  serial number and the handshake's device-ID frame - which
     *  post-handshake logs do not; the toggle's subtitle discloses that.
     *  The file closes, and so becomes shareable, only when the reconnect
     *  loop exits, which for an always-failing radar means turning this
     *  back off. */
    var setupTranscriptEnabled: Boolean
        get() = sp.getBoolean(KEY_SETUP_TRANSCRIPT, false)
        set(v) {
            sp.edit().putBoolean(KEY_SETUP_TRANSCRIPT, v).apply()
        }

    /** The rider's own STREAM_ALARM level, persisted by the walk-away alarm
     *  just before it forces the stream to max, and cleared when the override
     *  is undone (clean stop or play-failure rollback). Null when no override
     *  is in effect. A non-null value at the NEXT service start means the
     *  process died mid-alarm and skipped the restore, leaving the phone's
     *  alarm stream pinned at max - the walk-away alarm repairs it from this
     *  slot on construction, and so does a walk-away notification button
     *  tapped while no service runs. Runtime state like [serviceRunningMarker], so
     *  deliberately not part of [snapshot] / [flow] / [dumpAll]. */
    var walkAwaySavedAlarmVolume: Int?
        get() = if (sp.contains(KEY_WALKAWAY_SAVED_ALARM_VOLUME)) {
            sp.getInt(KEY_WALKAWAY_SAVED_ALARM_VOLUME, 0)
        } else {
            null
        }
        set(v) {
            if (v == null) {
                sp.edit().remove(KEY_WALKAWAY_SAVED_ALARM_VOLUME).apply()
            } else {
                sp.edit().putInt(KEY_WALKAWAY_SAVED_ALARM_VOLUME, v).apply()
            }
        }

    /** The rider's own STREAM_ALARM level, persisted by [AlertBeeper]'s
     *  media-volume floor just before it lifts the alarm stream above the
     *  rider's media level for a cue burst, and cleared when the lift is undone.
     *  A SEPARATE slot from [walkAwaySavedAlarmVolume]: the two paths lift the
     *  same stream and CAN overlap (a cue burst's restore timer can straddle a
     *  walk-away start), so they coordinate through an explicit interlock -
     *  the walk-away captures the beeper's saved baseline instead of the
     *  lifted stream value, and the beeper hands its restore off while the
     *  walk-away override is active (see [AlertBeeper.alarmFloorBaseline]). A
     *  non-null value at the next start means a process death inside the
     *  sub-second lift window left the alarm raised; the ride service's
     *  [AlertBeeper] repairs it from this slot on construction. The sound
     *  demo's beeper writes this slot too but never repairs from it. Runtime
     *  state, not part of [snapshot] / [flow] / [dumpAll]. */
    var alertBeeperSavedAlarmVolume: Int?
        get() = if (sp.contains(KEY_BEEPER_SAVED_ALARM_VOLUME)) {
            sp.getInt(KEY_BEEPER_SAVED_ALARM_VOLUME, 0)
        } else {
            null
        }
        set(v) {
            if (v == null) {
                sp.edit().remove(KEY_BEEPER_SAVED_ALARM_VOLUME).apply()
            } else {
                sp.edit().putInt(KEY_BEEPER_SAVED_ALARM_VOLUME, v).apply()
            }
        }

    /** Diagnostic: set while [es.jjrh.bikeradar.BikeRadarService] is running,
     *  cleared by its onDestroy. A set marker at the NEXT onCreate means the
     *  previous service instance never shut down cleanly - a crash, a system
     *  kill, or a force-stop - and increments [dirtyRestartCount]. */
    var serviceRunningMarker: Boolean
        get() = sp.getBoolean(KEY_SERVICE_RUNNING_MARKER, false)
        set(v) {
            sp.edit().putBoolean(KEY_SERVICE_RUNNING_MARKER, v).apply()
        }

    /** The process the service last started in, written beside
     *  [serviceRunningMarker], so a start after an unclean death can ask
     *  Android how that process ended. In [learned]: a process id means
     *  nothing on another phone. Runtime state, not part of [snapshot] /
     *  [flow] / [dumpAll]. */
    var servicePid: Int?
        get() = if (learned.contains(KEY_SERVICE_PID)) learned.getInt(KEY_SERVICE_PID, 0) else null
        set(v) {
            if (v == null) {
                learned.edit().remove(KEY_SERVICE_PID).apply()
            } else {
                learned.edit().putInt(KEY_SERVICE_PID, v).apply()
            }
        }

    /** A mid-ride restart no notice or summary has reported yet, or null. In
     *  [learned]: a process id means nothing on another phone. All four keys
     *  in one edit. Stored with commit(), so it is on disk before the start
     *  goes on: the ride it comes from has left the checkpoint by then, unless
     *  the history refused it. A store that
     *  does not reach the disk is logged and one that does is not
     *  (`aStoreThatDoesNotReachTheDiskIsLogged`,
     *  `itIsKeptOutsideTheSettingsFileTheBackupCarries`); no unit test can tell
     *  a write on disk before the start goes on from a later one. A clear that
     *  is lost repeats the restart rather than losing it.
     *  Runtime state, not part of [snapshot] / [flow] / [dumpAll]. */
    var restartReportOwed: RestartDebt?
        get() {
            if (!learned.getBoolean(KEY_RESTART_REPORT_OWED, false)) return null
            val pid = if (learned.contains(KEY_RESTART_OWED_PID)) learned.getInt(KEY_RESTART_OWED_PID, 0) else null
            val lastSeenMs = learned.getLong(KEY_RESTART_OWED_LAST_SEEN_MS, 0L)
            return RestartDebt(pid, lastSeenMs, learned.getLong(KEY_RESTART_OWED_DIED_AT_MS, lastSeenMs))
        }

        @SuppressLint("ApplySharedPref")
        set(v) {
            val e = learned.edit().remove(KEY_RESTART_OWED_PID)
            if (v == null) {
                e.remove(KEY_RESTART_REPORT_OWED).remove(KEY_RESTART_OWED_LAST_SEEN_MS).remove(KEY_RESTART_OWED_DIED_AT_MS)
                e.writeFromThisThread()
            } else {
                e.putBoolean(KEY_RESTART_REPORT_OWED, true)
                    .putLong(KEY_RESTART_OWED_LAST_SEEN_MS, v.rideLastSeenMs)
                    .putLong(KEY_RESTART_OWED_DIED_AT_MS, v.diedAtWallMs)
                if (v.pid != null) e.putInt(KEY_RESTART_OWED_PID, v.pid)
                if (!e.commit()) Log.w(TAG, "a mid-ride restart still to report did not reach the disk")
            }
        }

    /** When the latest ride a start found in the checkpoint began, 0 before
     *  any. In [learned], as the checkpoint is this phone's. Runtime state,
     *  not part of [snapshot] / [flow] / [dumpAll]. */
    var recoveredRideStartMs: Long
        get() = learned.getLong(KEY_RECOVERED_RIDE_START_MS, 0L)
        set(v) {
            learned.edit().putLong(KEY_RECOVERED_RIDE_START_MS, v).apply()
        }

    /** Diagnostic counter of unclean service restarts (see
     *  [serviceRunningMarker]). Shown on the Debug screen and included in the
     *  diagnostic bundle; a climbing count is the tell for a silent
     *  crash/kill loop that the rider would otherwise never notice. */
    var dirtyRestartCount: Int
        get() = sp.getInt(KEY_DIRTY_RESTART_COUNT, 0)
        set(v) {
            sp.edit().putInt(KEY_DIRTY_RESTART_COUNT, v).apply()
        }

    val isPaused: Boolean get() = System.currentTimeMillis() < pausedUntilEpochMs

    fun snapshot(): PrefsSnapshot = PrefsSnapshot(
        serviceEnabled = serviceEnabled,
        alertVolume = alertVolume,
        alertMaxDistanceM = alertMaxDistanceM,
        urgentPassClearanceM = urgentPassClearanceM,
        closingSpeedCeilingMs = closingSpeedCeilingMs,
        visualMaxDistanceM = visualMaxDistanceM,
        overlayOpacity = overlayOpacity,
        overlayOnLeft = overlayOnLeft,
        overlayNarrow = overlayNarrow,
        overlayHeightPercent = overlayHeightPercent,
        overlayFadeDistant = overlayFadeDistant,
        radarLongOfflineThresholdMinutes = radarLongOfflineThresholdMinutes,
        radarLongOfflineCapSec = radarLongOfflineCapSec,
        pausedUntilEpochMs = pausedUntilEpochMs,
        devModeUnlocked = devModeUnlocked,
        haLastValidatedEpochMs = haLastValidatedEpochMs,
        batteryLowThresholdPct = batteryLowThresholdPct,
        batteryShowLabels = batteryShowLabels,
        dashcamOwnership = dashcamOwnership,
        dashcamMac = dashcamMac,
        dashcamDisplayName = dashcamDisplayName,
        dashcamWarnWhenOff = storedDashcamWarnWhenOff,
        haIntent = haIntent,
        walkAwayAlarmEnabled = walkAwayAlarmEnabled,
        walkAwayAlarmThresholdSec = walkAwayAlarmThresholdSec,
        adaptiveAlertsEnabled = adaptiveAlertsEnabled,
        urgentLowSpeedEnabled = urgentLowSpeedEnabled,
        urgentUnconfidentWaitEnabled = urgentUnconfidentWaitEnabled,
        precogEnabled = precogEnabled,
        radarDropTrackFallbackEnabled = radarDropTrackFallbackEnabled,
        radarDropTrackWindowSec = radarDropTrackWindowSec,
        turnAwareAlertsEnabled = turnAwareAlertsEnabled,
        closePassLoggingEnabled = closePassLoggingEnabled,
        closePassEmitMinRangeXM = closePassEmitMinRangeXM,
        closePassRiderSpeedFloorKmh = closePassRiderSpeedFloorKmh,
        closePassClosingSpeedFloorMs = closePassClosingSpeedFloorMs,
        autoLightModeEnabled = autoLightModeEnabled,
        cameraLightDayMode = cameraLightDayMode,
        cameraLightNightMode = cameraLightNightMode,
        radarLightAutoModeEnabled = radarLightAutoModeEnabled,
        radarLightDayMode = radarLightDayMode,
        radarLightNightMode = radarLightNightMode,
        radarMac = radarMac,
        radarDisplayName = radarDisplayName,
        radarLateralOffsetCm = radarLateralOffsetCm,
        radarFirmwareRev = radarFirmwareRev,
        eBikeDataEnabled = eBikeDataEnabled,
        eBikeOwnership = eBikeOwnership,
        eBikeUnknownObjectLogEnabled = eBikeUnknownObjectLogEnabled,
        radarSettingsProbeEnabled = radarSettingsProbeEnabled,
        captureLoggingEnabled = captureLoggingEnabled,
        setupTranscriptEnabled = setupTranscriptEnabled,
        radarLeftOnAlarmEnabled = radarLeftOnAlarmEnabled,
        rideEndAfterMinutes = rideEndAfterMinutes,
    )

    /** Snapshots are read in `map` on the collector, never in the producer or
     *  the listener, where a read can finish after a later write's and deliver
     *  the older values last. The listener is registered before the first
     *  read is signalled, so no write falls between them. Pinned by
     *  `PrefsTest.aWriteDuringTheFirstReadIsTheLastValueCollected` and
     *  `PrefsTest.aWriteBeforeTheListenerIsRegisteredIsStillCollected`. */
    val flow: Flow<PrefsSnapshot> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            trySend(Unit)
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        send(Unit)
        awaitClose { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { snapshot() }.distinctUntilChanged()

    fun dumpAll(): String = buildString {
        appendLine("# Some identifying fields are redacted (<redacted>);")
        appendLine("# others (timestamps, thresholds) are not. Review before pasting publicly.")
        appendLine("first_run_complete=$firstRunComplete")
        appendLine("service_enabled=$serviceEnabled")
        appendLine("alert_volume=$alertVolume")
        appendLine("alert_max_distance_m=$alertMaxDistanceM")
        appendLine("urgent_pass_clearance_m=$urgentPassClearanceM")
        appendLine("closing_speed_ceiling_ms=${closingSpeedCeilingMs ?: "none"}")
        appendLine("visual_max_distance_m=$visualMaxDistanceM")
        appendLine("overlay_opacity=$overlayOpacity")
        appendLine("overlay_on_left=$overlayOnLeft")
        appendLine("overlay_narrow=$overlayNarrow")
        appendLine("overlay_height_percent=$overlayHeightPercent")
        appendLine("overlay_fade_distant=${overlayFadeDistant ?: "follows_radar"}")
        appendLine("parked_after_min=$radarLongOfflineThresholdMinutes")
        appendLine("ride_end_after_min=$rideEndAfterMinutes")
        appendLine("radar_long_offline_cap_sec=$radarLongOfflineCapSec")
        appendLine("paused_until_epoch_ms=$pausedUntilEpochMs")
        appendLine("dev_mode_unlocked=$devModeUnlocked")
        appendLine("ha_last_validated_epoch_ms=$haLastValidatedEpochMs")
        appendLine("battery_low_threshold_pct=$batteryLowThresholdPct")
        appendLine("battery_show_labels=$batteryShowLabels")
        appendLine("dashcam_ownership=$dashcamOwnership")
        // Redacted: dashcam MAC + display name are user-identifying; bundle is meant for public issue trackers.
        appendLine("dashcam_mac=${redactPresence(dashcamMac)}")
        appendLine("dashcam_display_name=${redactPresence(dashcamDisplayName)}")
        appendLine("dashcam_warn_when_off=$storedDashcamWarnWhenOff")
        appendLine("ha_intent=$haIntent")
        appendLine("walk_away_alarm_enabled=$walkAwayAlarmEnabled")
        appendLine("walk_away_alarm_threshold_sec=$walkAwayAlarmThresholdSec")
        appendLine("radar_left_on_alarm_enabled=$radarLeftOnAlarmEnabled")
        // The count only, and 0 once a system update has reset it: the address
        // it belongs to stays out of the bundle, so another radar can still
        // read 0 where this shows a count.
        val calibrationCurrent = learned.getString(KEY_RADAR_LEFT_ON_CAL_BUILD, null) == android.os.Build.FINGERPRINT
        appendLine("radar_left_on_switch_offs=${if (calibrationCurrent) learned.getInt(KEY_RADAR_LEFT_ON_CAL_COUNT, 0) else 0}")
        appendLine("adaptive_alerts_enabled=$adaptiveAlertsEnabled")
        appendLine("urgent_low_speed_enabled=$urgentLowSpeedEnabled")
        appendLine("urgent_unconfident_wait_enabled=$urgentUnconfidentWaitEnabled")
        appendLine("precog_enabled=$precogEnabled")
        appendLine("no_radar_ride_warning_enabled=$noRadarRideWarningEnabled")
        appendLine("radar_drop_track_fallback_enabled=$radarDropTrackFallbackEnabled")
        appendLine("radar_drop_track_window_sec=$radarDropTrackWindowSec")
        appendLine("turn_aware_alerts_enabled=$turnAwareAlertsEnabled")
        appendLine("close_pass_logging_enabled=$closePassLoggingEnabled")
        appendLine("close_pass_emit_min_x_m=$closePassEmitMinRangeXM")
        appendLine("close_pass_rider_floor_kmh=$closePassRiderSpeedFloorKmh")
        appendLine("close_pass_closing_floor_ms=$closePassClosingSpeedFloorMs")
        appendLine("auto_light_mode_enabled=$autoLightModeEnabled")
        appendLine("camera_light_day_mode=$cameraLightDayMode")
        appendLine("camera_light_night_mode=$cameraLightNightMode")
        appendLine("radar_light_auto_mode_enabled=$radarLightAutoModeEnabled")
        appendLine("radar_light_day_mode=$radarLightDayMode")
        appendLine("radar_light_night_mode=$radarLightNightMode")
        // Presence only, never the coordinates - a manual location is the rider's home.
        appendLine("manual_location_set=${manualLocationLat != null && manualLocationLon != null}")
        appendLine("radar_lateral_offset_cm=$radarLateralOffsetCm")
        appendLine("radar_firmware_rev=${redactAddresses(radarFirmwareRev)}")
        // Kept readable - it is the whole diagnostic - so it goes through the
        // address strip rather than redactPresence.
        appendLine("radar_link_probe=${redactAddresses(radarLinkProbe)}")
        appendLine("camera_link_probe=${redactAddresses(cameraLinkProbe)}")
        // Counts only, no identifiers, so it needs no strip - but it goes
        // through the same one anyway rather than relying on that staying true.
        appendLine("radar_legacy_tally=${redactAddresses(radarLegacyTally)}")
        // Presence only: the value is a radar's address.
        appendLine("range_only_radar_mac=${redactPresence(rangeOnlyRadarMac)}")
        appendLine("ebike_data_enabled=$eBikeDataEnabled")
        appendLine("ebike_ownership=$eBikeOwnership")
        appendLine("ebike_unknown_object_log_enabled=$eBikeUnknownObjectLogEnabled")
        appendLine("radar_settings_probe_enabled=$radarSettingsProbeEnabled")
        appendLine("capture_logging_enabled=$captureLoggingEnabled")
        appendLine("capture_setup_transcript_enabled=$setupTranscriptEnabled")
        appendLine("dirty_restart_count=$dirtyRestartCount")
    }

    companion object {
        /** The low-battery threshold an untouched install runs at. The single
         *  source: the getter below and the Compose default both read it. */
        const val DEFAULT_BATTERY_LOW_THRESHOLD_PCT = 20

        /** The alert distance an untouched install runs at. */
        const val DEFAULT_ALERT_MAX_DISTANCE_M = 20

        /** The Debug scenario's camera while [demoDashcamLent]. */
        const val DEMO_DASHCAM_MAC = "AA:BB:CC:DD:EE:FF"
        const val DEMO_DASHCAM_NAME = "Vue Synthetic"

        /** Set by the Debug scenario for its run when no camera is picked:
         *  [activeDashcamMac] answers [DEMO_DASHCAM_MAC] and
         *  [dashcamWarnWhenOff] answers true. Never stored, so it ends with the
         *  process and a run the app dies in leaves the rider's settings as they
         *  were (`aRunTheAppDiesInLeavesTheRidersSettingsAsTheyWere`). */
        @Volatile var demoDashcamLent = false

        /** The alert distance slider's range, and the clamp on [alertMaxDistanceM]. */
        const val MIN_ALERT_MAX_DISTANCE_M = 10
        const val MAX_ALERT_MAX_DISTANCE_M = 40

        /** The overlay height slider's range, and the clamp on
         *  [overlayHeightPercent]. The maximum is also the default. */
        const val MIN_OVERLAY_HEIGHT_PERCENT = 70
        const val MAX_OVERLAY_HEIGHT_PERCENT = 100

        private const val TAG = "BikeRadar.Prefs"
        private const val FILE = "bike_radar_prefs"
        const val KEY_FIRST_RUN_COMPLETE = "first_run_complete"
        const val KEY_SETUP_SCREEN = "setup_screen"
        const val KEY_SAFETY_NOTICE_ACKNOWLEDGED = "safety_notice_acknowledged"
        const val KEY_SERVICE_ENABLED = "service_enabled"
        const val KEY_ALERT_VOLUME = "alert_volume"
        const val KEY_ALERT_MAX_DISTANCE_M = "alert_max_distance_m"
        const val KEY_URGENT_PASS_CLEARANCE_M = "urgent_pass_clearance_m"
        const val KEY_CLOSING_SPEED_CEILING_MS = "closing_speed_ceiling_ms"

        /** Storage form of [closingSpeedCeilingMs]: whole m/s, 0 = no limit. */
        const val CLOSING_CEILING_NO_LIMIT = 0
        const val CLOSING_CEILING_MIN = AlertDecider.MIN_CLOSING_CEILING_MS.toInt()
        const val CLOSING_CEILING_MAX = AlertDecider.MAX_CLOSING_CEILING_MS.toInt()
        const val CLOSING_CEILING_STEP = 5

        private fun snapClosingCeiling(v: Int): Int = ((v - CLOSING_CEILING_MIN + CLOSING_CEILING_STEP / 2) / CLOSING_CEILING_STEP * CLOSING_CEILING_STEP + CLOSING_CEILING_MIN)
            .coerceIn(CLOSING_CEILING_MIN, CLOSING_CEILING_MAX)
        const val KEY_VISUAL_MAX_DISTANCE_M = "visual_max_distance_m"
        const val KEY_OVERLAY_OPACITY = "overlay_opacity"
        const val KEY_OVERLAY_ON_LEFT = "overlay_on_left"
        const val KEY_OVERLAY_NARROW = "overlay_narrow"
        const val KEY_OVERLAY_HEIGHT_PERCENT = "overlay_height_percent"
        const val KEY_OVERLAY_FADE_DISTANT = "overlay_fade_distant"
        const val KEY_PARKED_AFTER_MIN = "parked_after_min"
        private const val PARKED_AFTER_DEFAULT_MIN = 5
        const val KEY_RIDE_END_AFTER_MIN = "ride_end_after_min"
        const val DEFAULT_RIDE_END_AFTER_MIN = 3

        /** The values [rideEndAfterMinutes] can take, smallest first. */
        val RIDE_END_AFTER_CHOICES_MIN = listOf(DEFAULT_RIDE_END_AFTER_MIN, 5, 10, 15)

        private fun snapRideEndAfter(v: Int): Int {
            val inRange = v.coerceIn(RIDE_END_AFTER_CHOICES_MIN.first(), RIDE_END_AFTER_CHOICES_MIN.last())
            return RIDE_END_AFTER_CHOICES_MIN.minBy { abs(it - inRange) }
        }

        /** Read-only: [radarLongOfflineThresholdMinutes] writes its own key. */
        private const val LEGACY_KEY_RADAR_LONG_OFFLINE_THRESHOLD_MIN = "radar_long_offline_threshold_min"
        const val KEY_RADAR_LONG_OFFLINE_CAP_SEC = "radar_long_offline_cap_sec"
        const val KEY_PAUSED_UNTIL_EPOCH_MS = "paused_until_epoch_ms"
        const val KEY_DEV_MODE_UNLOCKED = "dev_mode_unlocked"
        const val KEY_HA_LAST_VALIDATED_EPOCH_MS = "ha_last_validated_epoch_ms"
        const val KEY_BATTERY_LOW_THRESHOLD_PCT = "battery_low_threshold_pct"
        const val KEY_BATTERY_SHOW_LABELS = "battery_show_labels"
        const val KEY_DASHCAM_OWNERSHIP = "dashcam_ownership"
        const val KEY_DASHCAM_MAC = "dashcam_mac"
        const val KEY_DASHCAM_DISPLAY_NAME = "dashcam_display_name"
        const val KEY_DASHCAM_WARN_WHEN_OFF = "dashcam_warn_when_off"
        const val KEY_HA_INTENT = "ha_intent"
        const val KEY_WALKAWAY_ENABLED = "walk_away_alarm_enabled"
        const val KEY_WALKAWAY_THRESHOLD_SEC = "walk_away_alarm_threshold_sec"
        const val KEY_WALKAWAY_ALARMS_MIGRATED = "walk_away_alarms_migrated"
        const val KEY_RADAR_LEFT_ON_ALARM = "radar_left_on_alarm_enabled"
        const val KEY_RADAR_LEFT_ON_CAL_MAC = "radar_left_on_cal_mac"
        const val KEY_RADAR_LEFT_ON_CAL_BUILD = "radar_left_on_cal_build"
        const val KEY_RADAR_LEFT_ON_CAL_COUNT = "radar_left_on_cal_count"
        const val KEY_STORED_FILES_MASKED = "stored_files_masked"
        const val KEY_EBIKE_LOCK_HEARD_LOCKED = "ebike_lock_heard_locked"
        const val KEY_EBIKE_LOCK_HEARD_SINCE = "ebike_lock_heard_since"
        const val KEY_EBIKE_LOCK_DELIVERED = "ebike_lock_delivered"
        const val KEY_EBIKE_LOCK_RETIRE_PENDING = "ebike_lock_retire_pending"
        const val KEY_EBIKE_BATTERY_SENT = "ebike_battery_sent"

        /** The file of [learned]; `data_extraction_rules.xml` names it
         *  (`RadarLeftOnCalibrationPrefsTest.theBackupRulesLeaveItOutOfBoth`). */
        const val LEARNED_FILE = "bike_radar_learned"
        const val KEY_ADAPTIVE_ALERTS = "adaptive_alerts_enabled"
        const val KEY_URGENT_LOW_SPEED = "urgent_low_speed_enabled"
        const val KEY_URGENT_UNCONFIDENT_WAIT = "urgent_unconfident_wait_enabled"
        const val KEY_PRECOG = "precog_enabled"
        const val KEY_RADAR_DROP_TRACK_FALLBACK = "radar_drop_track_fallback_enabled"
        const val KEY_RADAR_DROP_TRACK_WINDOW_SEC = "radar_drop_track_window_sec"

        /** Bounds and default for [radarDropTrackWindowSec]. The ladder the
         *  Settings slider offers starts at the default and ends at the max, so
         *  every value the rider can reach is one the clamp already allows. */
        const val RADAR_DROP_TRACK_WINDOW_DEFAULT_SEC = 30
        const val RADAR_DROP_TRACK_WINDOW_MIN_SEC = 30
        const val RADAR_DROP_TRACK_WINDOW_MAX_SEC = 3600
        const val KEY_TURN_AWARE_ALERTS = "turn_aware_alerts_enabled"

        // Two keys are deliberately absent: `experimental_lateral_panning` and
        // `experimental_lateral_panning_invert_lr`, from the removed
        // directional-audio feature. Any value an existing install still holds
        // is inert - nothing reads them - so they are left in place rather than
        // migrated away, which would cost a one-shot edit on every start to
        // clean up two booleans nobody can observe. Do not reuse the names.
        const val KEY_CLOSE_PASS_ENABLED = "close_pass_logging_enabled"
        const val KEY_CLOSE_PASS_EMIT_MIN_X_M = "close_pass_emit_min_x_m"
        const val KEY_CLOSE_PASS_RIDER_FLOOR_KMH = "close_pass_rider_floor_kmh"
        const val KEY_CLOSE_PASS_CLOSING_FLOOR_MS = "close_pass_closing_floor_ms"
        const val KEY_CAPTURE_LOG_SHARE_WARNING_SEEN = "capture_log_share_warning_seen"
        const val KEY_CAPTURE_LOG_SHARE_WARNING_SEEN_V2 = "capture_log_share_warning_seen_v2"
        const val KEY_RECONNECT_BANNER_PERSISTENT = "reconnect_banner_persistent"
        const val KEY_NO_RADAR_RIDE_WARNING = "no_radar_ride_warning_enabled"
        const val KEY_FORGOT_TO_LOCK_ALERT = "forgot_to_lock_alert_enabled"
        const val KEY_AUTO_LIGHT_MODE = "auto_light_mode_enabled"
        const val KEY_CAMERA_LIGHT_DAY_MODE = "camera_light_day_mode"
        const val KEY_CAMERA_LIGHT_NIGHT_MODE = "camera_light_night_mode"
        const val KEY_RADAR_LIGHT_AUTO_MODE = "radar_light_auto_mode_enabled"
        const val KEY_RADAR_LIGHT_DAY_MODE = "radar_light_day_mode"
        const val KEY_RADAR_LIGHT_NIGHT_MODE = "radar_light_night_mode"
        const val KEY_MANUAL_LOCATION_LAT = "manual_location_lat"
        const val KEY_MANUAL_LOCATION_LON = "manual_location_lon"
        const val KEY_RADAR_MAC = "radar_mac"
        const val KEY_RADAR_DISPLAY_NAME = "radar_display_name"
        const val KEY_RADAR_LATERAL_OFFSET_CM = "radar_lateral_offset_cm"
        const val KEY_RADAR_FIRMWARE_REV = "radar_firmware_rev"
        const val KEY_RADAR_LINK_PROBE = "radar_link_probe"
        const val KEY_CAMERA_LINK_PROBE = "camera_link_probe"
        const val KEY_RADAR_LEGACY_TALLY = "radar_legacy_tally"
        const val KEY_RANGE_ONLY_RADAR_MAC = "range_only_radar_mac"

        /** Bounds for [radarLateralOffsetCm]. The Settings slider snaps to 0
         *  (centred), then jumps to +/-[RADAR_LATERAL_OFFSET_MIN_CM] and runs in
         *  1 cm steps out to +/-[RADAR_LATERAL_OFFSET_MAX_CM]: sub-5 cm offsets
         *  aren't worth setting, and a mount more than 20 cm off the bike
         *  centreline is implausible on a bicycle. */
        const val RADAR_LATERAL_OFFSET_MIN_CM = 5
        const val RADAR_LATERAL_OFFSET_MAX_CM = 20

        const val KEY_EBIKE_DATA_ENABLED = "ebike_data_enabled"
        const val KEY_EBIKE_OWNERSHIP = "ebike_ownership"
        const val KEY_EBIKE_UNKNOWN_OBJ_LOG = "ebike_unknown_object_log_enabled"
        const val KEY_RADAR_SETTINGS_PROBE = "radar_settings_probe_enabled"
        const val KEY_CAPTURE_LOGGING = "capture_logging_enabled"
        const val KEY_SETUP_TRANSCRIPT = "capture_setup_transcript_enabled"
        const val KEY_SERVICE_RUNNING_MARKER = "service_running_marker"
        const val KEY_DIRTY_RESTART_COUNT = "dirty_restart_count"
        const val KEY_SERVICE_PID = "service_pid"
        const val KEY_RESTART_REPORT_OWED = "restart_report_owed"
        const val KEY_RESTART_OWED_PID = "restart_owed_pid"
        const val KEY_RESTART_OWED_LAST_SEEN_MS = "restart_owed_last_seen_ms"
        const val KEY_RESTART_OWED_DIED_AT_MS = "restart_owed_died_at_ms"
        const val KEY_RECOVERED_RIDE_START_MS = "recovered_ride_start_ms"
        const val KEY_WALKAWAY_SAVED_ALARM_VOLUME = "walk_away_saved_alarm_volume"
        const val KEY_BEEPER_SAVED_ALARM_VOLUME = "beeper_saved_alarm_volume"

        // Legacy storage keys from when the feature was named after the
        // official Bosch LDI protocol. Read-only; cleared on first use of the
        // new key by the [eBikeDataEnabled] migration getter. Do not introduce
        // new readers / writers.
        private const val LEGACY_KEY_LDI_ENABLED = "ldi_enabled"
        private const val LEGACY_KEY_LDI_BONDED_ADDRESS = "ldi_bonded_address"
        private const val LEGACY_KEY_LDI_ONBOARDING_RESUME = "ldi_onboarding_resume_point"

        /**
         * Replace a sensitive identifier with a presence-only marker for use
         * in [dumpAll] (the diagnostic bundle gets pasted into public issue
         * trackers). Returns `<unset>` for null / blank values, `<redacted>`
         * for anything else. `<redacted>` is the standard term for "we had
         * a value here and chose not to show it" and won't be mistaken for
         * a literal stored value.
         */
        internal fun redactPresence(value: String?): String = if (value.isNullOrBlank()) "<unset>" else "<redacted>"

        /** No bound at either end and no upper count: an address can run into a
         *  digit, a letter or a label such as `mac:`. */
        private val ADDRESS_SHAPED = Regex("""(?:[0-9A-Fa-f]{2}:){5,}[0-9A-Fa-f]{2}""")

        /**
         * For a dumped field whose value must stay READABLE ([redactPresence]
         * would destroy the point of it) but which is assembled elsewhere and
         * so cannot be judged safe by reading this file.
         *
         * Strips Bluetooth addresses in the colon-separated form
         * `BluetoothDevice.getAddress()` returns, which is the form anything in
         * this app would have to hand. A compacted or hyphenated address passes
         * through, so this is a guard against the realistic producer mistake,
         * not a general identifier filter.
         *
         * Applied at the dump boundary rather than at the writer, so a later
         * change to whatever builds the value is covered without anyone
         * remembering to come back here. That placement follows
         * [es.jjrh.bikeradar.LinkEventJournal.sanitizeEvent], which sanitises at
         * its own boundary for the same reason - though it neutralises control
         * characters rather than redacting anything.
         */
        internal fun redactAddresses(value: String?): String = if (value.isNullOrBlank()) {
            "<unset>"
        } else {
            ADDRESS_SHAPED.replace(value, "<redacted>")
        }
    }
}
