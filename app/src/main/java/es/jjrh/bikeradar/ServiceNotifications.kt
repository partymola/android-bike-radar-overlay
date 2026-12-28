// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarOverlayGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The title of the alarm's notification and of the home screen's card. */
@get:StringRes
internal val WalkAwayAlarmKind.titleRes: Int
    get() = when (this) {
        WalkAwayAlarmKind.DASHCAM -> R.string.svc_main_walkaway_notif_title
        WalkAwayAlarmKind.RADAR -> R.string.svc_main_walkaway_radar_notif_title
        WalkAwayAlarmKind.RADAR_AND_DASHCAM -> R.string.svc_main_walkaway_both_notif_title
    }

/** The text under [titleRes], in the same two places. */
@get:StringRes
internal val WalkAwayAlarmKind.textRes: Int
    get() = when (this) {
        WalkAwayAlarmKind.DASHCAM -> R.string.svc_main_walkaway_notif_text
        WalkAwayAlarmKind.RADAR -> R.string.svc_main_walkaway_radar_notif_text
        WalkAwayAlarmKind.RADAR_AND_DASHCAM -> R.string.svc_main_walkaway_both_notif_text
    }

/**
 * Notification-channel lifecycle and the persistent foreground-service
 * notification. Owns the channel identities (so a single place defines them,
 * including the immutable-channel migration that drops superseded walk-away
 * IDs) and the ongoing "active / paused until HH:mm" notification with its
 * pause/resume action.
 *
 * It also builds the feature notifications whose channels it owns: the
 * walk-away alarm ([postWalkAway]), the bond-lost alert ([postBondLost]), and
 * the light-switch-failed alerts ([postLightFail] / [postRadarLightFail]). The
 * service drives the walk-away alarm tone, and the two link controllers drive
 * the light-failure tones; this class owns every channel and builds every
 * notification they post.
 */
internal class ServiceNotifications(
    private val context: Context,
    private val prefs: () -> Prefs,
) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val audio: AudioManager = context.getSystemService(AudioManager::class.java)

    fun ensureChannels() {
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.svc_main_channel_name), NotificationManager.IMPORTANCE_MIN),
            )
        }
        // Drop legacy walk-away channels. Channel properties (sound,
        // vibration pattern, importance) are immutable post-creation,
        // so any code change has to migrate to a fresh ID and delete
        // the old one. The user's per-channel preferences (e.g. Override
        // Do Not Disturb) reset on this migration; the Do Not Disturb rows
        // on Settings -> Dashcam and -> Radar deeplink back to the new
        // channel for re-grant.
        WALKAWAY_CHANNEL_IDS_LEGACY.forEach { id ->
            if (nm.getNotificationChannel(id) != null) {
                nm.deleteNotificationChannel(id)
            }
        }
        // Left by an older build; nothing posts to it.
        nm.deleteNotificationChannel("bike_radar_screenshot")
        // Created on every call, like the walk-away channel below, so an
        // upgrader sees the current name and description
        // (`theLightFailChannelTakesTheCurrentNameInEachLocale`); that the
        // phone keeps the rider's importance and sound for an existing id is
        // the platform's documented behaviour, which no test here drives.
        nm.createNotificationChannel(
            NotificationChannel(
                LIGHT_FAIL_CHANNEL_ID,
                context.getString(R.string.svc_main_light_fail_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.svc_main_light_fail_channel_desc)
                enableVibration(true)
                vibrationPattern = LIGHT_FAIL_VIBRATE_PATTERN
            },
        )

        // Forgot-to-lock reminder. v2 migration: only the channel VIBRATION is
        // disabled, so the FIRE path can drive a single DND-piercing USAGE_ALARM
        // vibration explicitly ([DndVibration.vibrate] in postForgotToLock) -
        // channel vibration alone is silenced under DND, so a rider whose phone
        // is in Do Not Disturb would otherwise never feel the reminder. The
        // channel keeps its default notification SOUND (the same non-DND audible
        // cue the v1 channel made); only the buzz moves to the explicit path, so
        // there is no double-buzz off DND. Letting the NOTIFICATION (and its
        // mirrored watch buzz) pierce DND is the rider's call via the channel's
        // "Override Do Not Disturb" toggle, surfaced as a row in Settings -> eBike
        // (same pattern as the dashcam walk-away channel). Channel properties are
        // immutable post-creation, hence the v2 id + delete of the v1 channel.
        if (nm.getNotificationChannel(FORGOT_LOCK_CHANNEL_ID_LEGACY) != null) {
            nm.deleteNotificationChannel(FORGOT_LOCK_CHANNEL_ID_LEGACY)
        }
        if (nm.getNotificationChannel(FORGOT_LOCK_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    FORGOT_LOCK_CHANNEL_ID,
                    context.getString(R.string.svc_main_forgot_lock_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = context.getString(R.string.svc_main_forgot_lock_channel_desc)
                    enableVibration(false)
                },
            )
        }

        if (nm.getNotificationChannel(RIDE_SUMMARY_CHANNEL_ID) == null) {
            // LOW importance: appears in the shade without sound or heads-up.
            // Post-ride informational surface - never an in-ride channel. The
            // restart notice is about an earlier ride, and can post as the
            // next ride starts or a dwell after a restart whose radar never
            // streams.
            nm.createNotificationChannel(
                NotificationChannel(
                    RIDE_SUMMARY_CHANNEL_ID,
                    context.getString(R.string.notif_ride_summary_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.notif_ride_summary_channel_desc)
                },
            )
        }

        // Created on every call, not only when missing: for a channel that
        // exists Android takes only the new name and description and keeps the
        // rider's own settings, so an upgrader sees the current name
        // (`theWalkAwayChannelTakesTheCurrentName`). Keep the ID: a new one
        // would reset the rider's Do Not Disturb grant.
        // HIGH importance, no sound and no vibration on the channel.
        // Both modalities are driven explicitly from the FIRE path:
        // - audio: Ringtone with USAGE_ALARM (channel sound is
        //   normalised to USAGE_NOTIFICATION, which DND silences).
        // - haptics: Vibrator service (channel vibration is
        //   suppressed under DND when canBypassDnd is false, and
        //   the migration to v3 resets the user's bypass grant).
        // Driving both explicitly means the alarm fires through DND
        // regardless of the user's per-channel preferences.
        nm.createNotificationChannel(
            NotificationChannel(
                WALKAWAY_CHANNEL_ID,
                context.getString(R.string.svc_main_walkaway_channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.svc_main_walkaway_channel_desc)
                enableVibration(false)
                setSound(null, null)
            },
        )
    }

    fun buildForeground(): Notification {
        val paused = prefs().isPaused
        val contentText = if (paused) {
            val t = SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(Date(prefs().pausedUntilEpochMs))
            context.getString(R.string.svc_main_notif_paused_until, t)
        } else {
            context.getString(R.string.svc_main_notif_active)
        }
        val actionLabel = if (paused) context.getString(R.string.svc_main_notif_action_resume) else context.getString(R.string.svc_main_notif_action_pause)
        val actionBroadcast = if (paused) InternalControlReceiver.ACTION_RESUME else InternalControlReceiver.ACTION_PAUSE_1H
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val actionPi = PendingIntent.getBroadcast(
            context,
            NOTIF_ACTION_REQ,
            Intent(context, InternalControlReceiver::class.java).apply { action = actionBroadcast },
            piFlags,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.svc_main_notif_title))
            .setContentText(contentText)
            .setSubText(overlayHolderNote())
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .addAction(0, actionLabel, actionPi)
            .build()
    }

    /**
     * Who has taken the overlay away, or null while nobody has.
     *
     * A granted app can ask for our display to make way for its own, and the
     * rider then has a screen with no radar on it. Until this line, the only
     * record of why was a capture-log entry that is off by default, so the
     * answer to "where did my radar go" was not on the phone at all. The
     * ongoing notification is the surface a rider already looks at during a
     * ride, which is why the answer goes here rather than on a new screen.
     *
     * Named, not counted: "an app is using your screen" tells the rider
     * nothing they can act on. The label is preferred because it is what they
     * are most likely to recognise - though it is read live, so an app that
     * renames itself after consent shows its new name. The package is the
     * fallback and is also the part an impostor cannot duplicate on this
     * device, since a label is whatever its developer typed.
     *
     * ONE name, plus a count of any others. Android renders this in the
     * collapsed header beside the app name and the time, so a joined list is
     * truncated - and Spanish is a third longer again, where the truncation
     * would take the name and leave the prefix. Settings carries the full list.
     *
     * [setSubText] takes null as "no sub-text", so a lifted hold clears the
     * line on the next post without a second code path.
     *
     * Nothing during a call: the pipeline shows the overlay over the hold then,
     * while a radar is connected (`aCallSaysNothingBecauseTheOverlayIsShowing`;
     * the pipeline half is `aCallPutsAHeldOverlayBackAndTheHoldResumesAfter`).
     */
    private fun overlayHolderNote(): String? {
        if (AlertBeeper.isCallMode(audio.mode)) return null
        val holders = RadarOverlayGate.hiddenBy.value.sorted()
        val first = holders.firstOrNull() ?: return null
        val pm = context.packageManager
        val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(first, 0)).toString() }
            .getOrDefault(first)
        val shown = if (holders.size > 1) {
            context.getString(R.string.svc_main_notif_overlay_hidden_more, name, holders.size - 1)
        } else {
            name
        }
        return context.getString(R.string.svc_main_notif_overlay_hidden_by, shown)
    }

    /** Re-post the foreground notification in place (hold and call changes
     *  via [launchReposts], the pause/resume toggle, pause-expiry). The
     *  initial post is the service's startForeground. Main thread only: a post
     *  built from older state then cannot land after one built from newer, nor
     *  any after onDestroy's [cancelForeground]. */
    fun postForeground() = nm.notify(NOTIF_ID, buildForeground())

    /** Clear a [postForeground] that outlived the foreground service. */
    fun cancelForeground() = nm.cancel(NOTIF_ID)

    /**
     * Repost whenever the overlay holders or the call state change, since
     * [overlayHolderNote] reads both, until [scope] is cancelled.
     *
     * One collector, so a hold change and a call edge arriving together are
     * posted in turn and the last post reads both. It runs on the main thread
     * (`repostsAreBuiltOnTheMainThread`), and nothing is posted after the
     * service's onDestroy has cancelled the scope
     * (`aCancelledScopePostsNothingEvenForAnEdgeAlreadyQueued`). The first
     * value is posted too: a change landing between startForeground and this
     * subscription would otherwise never reach the rider. A failed post is
     * caught because it would end the collector, and the line with it, for the
     * rest of the ride (`aFailedRepostLeavesTheCollectorRunning`).
     */
    fun launchReposts(scope: CoroutineScope) {
        scope.launch(Dispatchers.Main) {
            combine(RadarOverlayGate.hiddenBy, AlertBeeper.callInProgress(audio, context.mainExecutor)) { _, _ -> }.collect {
                try {
                    postForeground()
                } catch (t: Throwable) {
                    Log.w(TAG, "could not repost the ride notification", t)
                }
            }
        }
    }

    /** Bond-lost alert: the radar's bond was removed in system settings, so the
     *  reconnect loop was stopped. Deep-links to Bluetooth settings so the rider
     *  can re-pair, and explains why the link went silent. Posted from the
     *  service's bond-lost path. */
    fun postBondLost() {
        ensureChannels()
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val openSettings = PendingIntent.getActivity(
            context,
            BOND_NOTIF_REQ,
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            piFlags,
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.svc_main_notif_title))
            .setContentText(context.getString(R.string.svc_main_bond_lost_text))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(openSettings)
            .build()
        nm.notify(NOTIF_BOND_LOST_ID, notif)
    }

    /** Clear the bond-lost notification: a radar was paired or connected, or
     *  the service stops. */
    fun cancelBondLost() = nm.cancel(NOTIF_BOND_LOST_ID)

    /** Walk-away alarm notification, worded for [kind]: a HIGH-priority
     *  reminder on the walk-away channel with Dismiss + Snooze actions
     *  (tapping or swiping the body counts as Dismiss). One ID for every
     *  kind, so the actions reach the alarm whichever one is sounding. The
     *  audible + haptic alarm tone is driven separately by the service. */
    fun postWalkAway(kind: WalkAwayAlarmKind) {
        val text = context.getString(kind.textRes)
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val dismissPi = PendingIntent.getBroadcast(
            context,
            NOTIF_WALKAWAY_DISMISS_REQ,
            InternalControlReceiver.walkAwayDismissIntent(context),
            piFlags,
        )
        val snoozePi = PendingIntent.getBroadcast(
            context,
            NOTIF_WALKAWAY_SNOOZE_REQ,
            InternalControlReceiver.walkAwaySnoozeIntent(context),
            piFlags,
        )
        val notif = NotificationCompat.Builder(context, WALKAWAY_CHANNEL_ID)
            .setContentTitle(context.getString(kind.titleRes))
            .setContentText(text)
            // The text is two sentences, so the collapsed line alone cuts it.
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(if (kind == WalkAwayAlarmKind.DASHCAM) R.drawable.ic_videocam_off else android.R.drawable.stat_sys_data_bluetooth)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setOngoing(false)
            .setVibrate(WALKAWAY_VIBRATE_PATTERN)
            .addAction(0, context.getString(R.string.svc_main_walkaway_action_dismiss), dismissPi)
            .addAction(0, context.getString(R.string.svc_main_walkaway_action_snooze), snoozePi)
            // Tapping the body or swipe-dismissing both mark the episode handled.
            .setContentIntent(dismissPi)
            .setDeleteIntent(dismissPi)
            .build()
        nm.notify(NOTIF_WALKAWAY_ID, notif)
    }

    /** Clear the walk-away alarm notification. */
    fun cancelWalkAway() = nm.cancel(NOTIF_WALKAWAY_ID)

    /** Front camera/dashcam light-mode-switch-failed alert: the BLE write to set
     *  the mode was not ACKed. [modeName] is the localized failed-mode label.
     *  Posted only on a link that has answered since the failure, so the text
     *  says to look at the light, expanding to both sentences
     *  (`theDashcamLightFailureSaysToLookAtTheLightAndShowsInFull`). [silent]
     *  sets the support library's silent marking; unmarked, it alerts as its
     *  channel is set to
     *  (`theDashcamLightFailureIsPostedSilentThenAlertingInPlace`).
     *  The NACK beep is played separately by the camera's link controller. */
    fun postLightFail(modeName: String, silent: Boolean) = nm.notify(
        NOTIF_LIGHT_FAIL_ID,
        lightFail(R.string.svc_main_dashcam_light_title, context.getString(R.string.svc_main_light_fail_text, modeName))
            .setSilent(silent)
            .build(),
    )

    /** Clear the dashcam light failure notification only
     *  (`theDashcamLightFailureIsCancelledAloneLeavingTheTailLights`). */
    fun cancelLightFail() = nm.cancel(NOTIF_LIGHT_FAIL_ID)

    /** Rear radar tail-light variant, with a distinct id so it and the dashcam
     *  light-fail notification never clobber each other. Its text says which
     *  light, and expands to both sentences
     *  (`theRadarLightFailureSaysToCheckTheLightAndShowsInFull`). [silent] sets
     *  the support library's silent marking; unmarked, it alerts as its channel
     *  is set to
     *  (`theRadarLightFailureIsPostedSilentThenAlertingInPlaceAndTheDashcamsAlerts`). */
    fun postRadarLightFail(modeName: String, silent: Boolean) = nm.notify(
        NOTIF_RADAR_LIGHT_FAIL_ID,
        lightFail(R.string.svc_main_radar_light_title, context.getString(R.string.svc_main_radar_light_fail_text, modeName))
            .setSilent(silent)
            .build(),
    )

    /** Clear the tail-light failure notification only
     *  (`theRadarLightFailureIsCancelledAloneLeavingTheDashcams`). */
    fun cancelRadarLightFail() = nm.cancel(NOTIF_RADAR_LIGHT_FAIL_ID)

    private fun lightFail(titleRes: Int, text: String): NotificationCompat.Builder {
        ensureChannels()
        return NotificationCompat.Builder(context, LIGHT_FAIL_CHANNEL_ID)
            .setContentTitle(context.getString(titleRes))
            .setContentText(text)
            // The text is two sentences, so the collapsed line alone cuts it.
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setVibrate(LIGHT_FAIL_VIBRATE_PATTERN)
    }

    /** Wrist-haptic reminder that the rider walked off with the eBike unlocked -
     *  a high-importance notification the Pixel Watch mirrors, plus an explicit
     *  DND-piercing vibration ([DndVibration]) so the phone buzzes even in Do Not
     *  Disturb. (The mirrored watch buzz pierces the watch's DND only once the
     *  rider allows this channel to override DND - the Settings -> eBike row.) No
     *  actions (the app is read-only on the bike and cannot lock it). Cancelled
     *  on radar reconnect (the rider came back). See [ForgotToLockDecider]. */
    fun postForgotToLock() {
        ensureChannels()
        val notif = NotificationCompat.Builder(context, FORGOT_LOCK_CHANNEL_ID)
            .setContentTitle(context.getString(R.string.svc_main_forgot_lock_title))
            .setContentText(context.getString(R.string.svc_main_forgot_lock_text))
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_FORGOT_LOCK_ID, notif)
        // Drive the haptic explicitly under USAGE_ALARM so it fires through DND;
        // the channel vibration is disabled (v2) precisely so this is the only
        // buzz. The phone vibrates even in DND; the mirrored watch buzz pierces
        // the watch's DND once the rider allows this channel to override DND
        // (the Settings -> eBike row).
        DndVibration.vibrate(context, FORGOT_LOCK_VIBRATE_PATTERN)
    }

    fun cancelForgotToLock() = nm.cancel(NOTIF_FORGOT_LOCK_ID)

    /**
     * Post (or replace) the post-ride summary notification. Silent
     * (LOW-importance channel); tapping opens the app. A fixed
     * notification ID means each ride's summary replaces the previous
     * one rather than stacking. Opt-out is the channel itself in the
     * system notification settings.
     *
     * It takes three forms in that one slot. When any [attention] items
     * exist the notification LEADS with them - a "Needs attention" title over
     * the benefit-framed lines ("Charge radar - 12%") - since a thing the
     * rider should act on beats the stats. The channel stays the same quiet
     * LOW-importance one: these are end-of-trip items, never a heads-up. With
     * no items it keeps the plain ride-stats recap unchanged. The third form
     * is [postRestartNotice].
     */
    fun postRideSummary(snap: RideStatsSnapshot, attention: List<AttentionItem> = emptyList()) {
        if (attention.isNotEmpty()) {
            postAttention(attention)
            return
        }
        val km = String.format(Locale.getDefault(), "%.1f", snap.distanceRiddenKm)
        // A ride with no distance measured has no close passes counted either:
        // counting needs the radar's speed.
        val contentText = when {
            !snap.distanceMeasured -> context.getString(R.string.notif_ride_summary_text_no_distance, snap.overtakesTotal)
            snap.closePassesCounted -> context.getString(R.string.notif_ride_summary_text, snap.overtakesTotal, snap.closePassCount, km)
            else -> context.getString(R.string.notif_ride_summary_text_uncounted, snap.overtakesTotal, km)
        }
        val detailLines = buildList {
            add(contentText)
            // On its own line, and only when the ride has the figure: the
            // collapsed line above stays the close passes and the vehicles
            // detected (`theRidePassedCountHasItsOwnExpandedLine`).
            snap.vehiclesPassed?.let {
                add(context.getString(R.string.notif_ride_summary_passed, it))
            }
            snap.alertsPerKm?.let {
                add(
                    context.getString(
                        R.string.notif_ride_summary_alerts,
                        String.format(Locale.getDefault(), "%.1f", it),
                    ),
                )
            }
            snap.tightestPass?.let {
                add(
                    context.getString(
                        R.string.notif_ride_summary_tightest,
                        String.format(Locale.getDefault(), "%.1f", it.clearanceM),
                        it.closingKmh,
                    ),
                )
            }
        }
        postToSummarySlot(context.getString(R.string.notif_ride_summary_title), contentText, detailLines)
    }

    /** The restart line alone, in the summary's slot, when the restart is
     *  reported outside a summary; no stats line
     *  (`theRestartNoticeCarriesOnlyTheRestartLineOnTheSummaryChannel`). */
    fun postRestartNotice(item: AttentionItem) = postAttention(listOf(item))

    private fun postAttention(items: List<AttentionItem>) {
        val lines = items.map { attentionLine(it) }
        postToSummarySlot(context.getString(R.string.attention_title), lines.first(), lines)
    }

    private fun postToSummarySlot(title: String, contentText: String, detailLines: List<String>) {
        ensureChannels()
        val piFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val openApp = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, NOTIF_RIDE_SUMMARY_REQ, it, piFlags)
        }
        val notif = NotificationCompat.Builder(context, RIDE_SUMMARY_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detailLines.joinToString("\n")))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .apply { openApp?.let { setContentIntent(it) } }
            .build()
        nm.notify(NOTIF_RIDE_SUMMARY_ID, notif)
    }

    /** Resolve one attention item to its display line via the shared
     *  [AttentionCopy] map, using the notification's [Resources]. */
    private fun attentionLine(item: AttentionItem): String = when (val line = AttentionCopy.lineFor(item)) {
        is AttentionCopy.Line.Simple ->
            if (line.arg != null) context.getString(line.res, line.arg) else context.getString(line.res)
        is AttentionCopy.Line.Plural ->
            context.resources.getQuantityString(line.res, line.count, line.count)
    }

    companion object {
        private const val TAG = "BikeRadar"
        const val CHANNEL_ID = "bike_radar_min"

        // v2 channel created with alarm-stream sound; the v1 legacy id
        // is deleted on channel-ensure so an upgrade picks up sound.
        const val WALKAWAY_CHANNEL_ID = "bike_radar_walkaway_v3"
        const val LIGHT_FAIL_CHANNEL_ID = "bike_radar_light_fail"

        // v2: channel vibration disabled so the FIRE path drives a DND-piercing
        // USAGE_ALARM vibration explicitly (sound kept); the v1 channel is
        // deleted on ensureChannels (see the forgot-to-lock channel block).
        const val FORGOT_LOCK_CHANNEL_ID = "bike_radar_forgot_lock_v2"
        private const val FORGOT_LOCK_CHANNEL_ID_LEGACY = "bike_radar_forgot_lock"
        const val RIDE_SUMMARY_CHANNEL_ID = "bike_radar_ride_summary"
        private val WALKAWAY_CHANNEL_IDS_LEGACY = listOf(
            "bike_radar_walkaway",
            "bike_radar_walkaway_v2",
        )
        val LIGHT_FAIL_VIBRATE_PATTERN = longArrayOf(0, 300, 150, 300)

        // Distinct from the light-fail pattern - two firmer 450ms pulses so the
        // forgot-to-lock reminder reads differently on the wrist.
        val FORGOT_LOCK_VIBRATE_PATTERN = longArrayOf(0, 450, 200, 450)

        const val NOTIF_ID = 1
        private const val NOTIF_BOND_LOST_ID = 2
        private const val NOTIF_WALKAWAY_ID = 3
        private const val NOTIF_LIGHT_FAIL_ID = 4
        private const val NOTIF_RADAR_LIGHT_FAIL_ID = 5
        private const val NOTIF_FORGOT_LOCK_ID = 6
        private const val NOTIF_RIDE_SUMMARY_ID = 7
        private const val NOTIF_ACTION_REQ = 0xB1CD
        private const val NOTIF_RIDE_SUMMARY_REQ = 0xB1D1
        private const val BOND_NOTIF_REQ = 0xB1CE
        private const val NOTIF_WALKAWAY_DISMISS_REQ = 0xB1CF
        private const val NOTIF_WALKAWAY_SNOOZE_REQ = 0xB1D0

        // Pixel native alarm cadence: three 1.5 s pulses with 0.8 s gaps, ~7 s
        // total - long enough to feel through fabric and recognisable as an
        // alarm, not a routine notification. Shared with the service's walk-away
        // alarm-tone path, which fires haptics explicitly through the Vibrator.
        val WALKAWAY_VIBRATE_PATTERN = longArrayOf(0, 1500, 800, 1500, 800, 1500)
    }
}
