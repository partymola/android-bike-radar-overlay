// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import es.jjrh.bikeradar.access.PrefsRadarGrantStore
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ui.AlertVolumeScreen
import es.jjrh.bikeradar.ui.DashcamPickerSheet
import es.jjrh.bikeradar.ui.DebugScreen
import es.jjrh.bikeradar.ui.DevModeState
import es.jjrh.bikeradar.ui.MainScreen
import es.jjrh.bikeradar.ui.OnboardingScreen
import es.jjrh.bikeradar.ui.ReportProblemScreen
import es.jjrh.bikeradar.ui.RideHistoryScreen
import es.jjrh.bikeradar.ui.SCREEN_FADE_MS
import es.jjrh.bikeradar.ui.SafetyNoticeScreen
import es.jjrh.bikeradar.ui.SettingsAbout
import es.jjrh.bikeradar.ui.SettingsAdvanced
import es.jjrh.bikeradar.ui.SettingsAlertSounds
import es.jjrh.bikeradar.ui.SettingsClosePass
import es.jjrh.bikeradar.ui.SettingsDashcam
import es.jjrh.bikeradar.ui.SettingsEBike
import es.jjrh.bikeradar.ui.SettingsExperimental
import es.jjrh.bikeradar.ui.SettingsHa
import es.jjrh.bikeradar.ui.SettingsLicenses
import es.jjrh.bikeradar.ui.SettingsLights
import es.jjrh.bikeradar.ui.SettingsOverlay
import es.jjrh.bikeradar.ui.SettingsPermissions
import es.jjrh.bikeradar.ui.SettingsPrivacy
import es.jjrh.bikeradar.ui.SettingsRadar
import es.jjrh.bikeradar.ui.SettingsRadarAccessRoute
import es.jjrh.bikeradar.ui.SettingsRadarDevice
import es.jjrh.bikeradar.ui.SettingsScreen
import es.jjrh.bikeradar.ui.SoundDemoScreen
import es.jjrh.bikeradar.ui.UiTheme
import es.jjrh.bikeradar.ui.rememberArriving
import es.jjrh.bikeradar.ui.settledTapsOnly
import es.jjrh.bikeradar.ui.startDestination

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        DevModeState.loadFrom(prefs)

        // On every resume, the first included: re-launches the service after a
        // process kill (e.g. adb install -r), and a permission granted in the
        // system dialog or App info starts it without a relaunch. Boot is
        // covered by BootReceiver. The location read is here because a visible
        // screen is the only time Android allows it (LocationCache).
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    ServiceAutoStart.startIfAllowed(this, prefs)
                    LocationCache.refreshIfStale(this)
                }
            },
        )

        setContent {
            UiTheme {
                val navController = rememberNavController()
                // Chosen once: this scope recomposes on every navigation, and a
                // new start rebuilds the graph, replacing the screen just opened
                // (`theHomeScreenTheNoticeOpensIsNotReplaced`).
                val startDest = remember { startDestination(prefs.safetyNoticeAcknowledged, prefs.firstRunComplete) }

                val arriving = rememberArriving(navController)

                // SCREEN_FADE_MS fades, not navigation's default: no screen
                // takes a tap while one runs.
                NavHost(
                    navController = navController,
                    startDestination = startDest,
                    modifier = Modifier.settledTapsOnly(navController, arriving),
                    enterTransition = { fadeIn(tween(SCREEN_FADE_MS)) },
                    exitTransition = { fadeOut(tween(SCREEN_FADE_MS)) },
                    popEnterTransition = { fadeIn(tween(SCREEN_FADE_MS)) },
                    popExitTransition = { fadeOut(tween(SCREEN_FADE_MS)) },
                ) {
                    composable("safety-notice") {
                        SafetyNoticeScreen(
                            onAcknowledge = {
                                prefs.safetyNoticeAcknowledged = true
                                navController.navigate(startDestination(true, prefs.firstRunComplete)) {
                                    popUpTo("safety-notice") { inclusive = true }
                                }
                            },
                        )
                    }
                    composable("onboarding") {
                        val onFinished: () -> Unit = {
                            prefs.firstRunComplete = true
                            ServiceAutoStart.startIfAllowed(this@MainActivity, prefs)
                            navController.navigate("main") {
                                popUpTo("onboarding") { inclusive = true }
                            }
                        }
                        OnboardingScreen(
                            navController = navController,
                            prefs = prefs,
                            onFinished = onFinished,
                        )
                    }
                    composable("main") {
                        MainScreen(navController = navController, prefs = prefs)
                    }
                    composable("settings") {
                        SettingsScreen(navController = navController, prefs = prefs)
                    }
                    composable("debug") {
                        DebugScreen(navController = navController, prefs = prefs)
                    }
                    composable("ride-history") {
                        RideHistoryScreen(navController = navController)
                    }
                    composable("settings/lights") {
                        SettingsLights(navController = navController, prefs = prefs)
                    }
                    composable("settings/radar") {
                        SettingsRadar(navController = navController, prefs = prefs)
                    }
                    composable("settings/overlay") {
                        SettingsOverlay(navController = navController, prefs = prefs)
                    }
                    composable("settings/close-pass") {
                        SettingsClosePass(navController = navController, prefs = prefs)
                    }
                    composable("settings/advanced") {
                        SettingsAdvanced(navController = navController, prefs = prefs)
                    }
                    composable("settings/alert-sounds") {
                        SettingsAlertSounds(navController = navController, prefs = prefs)
                    }
                    composable("settings/sound-demo") {
                        SoundDemoScreen(
                            prefs = prefs,
                            mark = R.string.alert_sounds_title,
                            onDone = { navController.popBackStack() },
                            doneLabel = R.string.common_done,
                            followsAlertDistance = true,
                        )
                    }
                    composable("settings/alert-volume") {
                        AlertVolumeScreen(
                            prefs = prefs,
                            mark = R.string.alert_sounds_title,
                            onDone = { navController.popBackStack() },
                            doneLabel = R.string.common_done,
                        )
                    }
                    composable("settings/radar-device") {
                        SettingsRadarDevice(navController = navController, prefs = prefs)
                    }
                    composable("settings/dashcam") {
                        SettingsDashcam(navController = navController, prefs = prefs)
                    }
                    composable("settings/ebike") {
                        SettingsEBike(navController = navController, prefs = prefs)
                    }
                    composable("settings/ha") {
                        SettingsHa(navController = navController, prefs = prefs)
                    }
                    composable("settings/radar-access") {
                        val store = remember {
                            PrefsRadarGrantStore(
                                getSharedPreferences(PrefsRadarGrantStore.PREFS_NAME, MODE_PRIVATE),
                            )
                        }
                        SettingsRadarAccessRoute(
                            store = store,
                            onBack = { navController.popBackStack() },
                        )
                    }
                    composable("settings/permissions") {
                        SettingsPermissions(navController = navController, prefs = prefs)
                    }
                    composable("settings/experimental") {
                        SettingsExperimental(navController = navController, prefs = prefs)
                    }
                    composable("settings/about") {
                        SettingsAbout(navController = navController)
                    }
                    composable("settings/report-problem") {
                        ReportProblemScreen(navController = navController, prefs = prefs)
                    }
                    composable("settings/licenses") {
                        SettingsLicenses(navController = navController)
                    }
                    composable("settings/privacy") {
                        SettingsPrivacy(navController = navController)
                    }
                    composable("settings/safety") {
                        // The SAME screen, button and all. Re-reading it from
                        // About should not be a trimmed variant of what the
                        // rider saw at first launch. Here the button only
                        // closes the screen: the flag is already set, and
                        // setting it again would be a no-op.
                        SafetyNoticeScreen(onAcknowledge = { navController.popBackStack() })
                    }
                    composable(
                        route = "dashcam-picker?fromOnboarding={fromOnboarding}",
                        arguments = listOf(
                            navArgument("fromOnboarding") {
                                type = NavType.BoolType
                                defaultValue = false
                            },
                        ),
                    ) { entry ->
                        val fromOnboarding = entry.arguments?.getBoolean("fromOnboarding") ?: false
                        DashcamPickerSheet(
                            navController = navController,
                            prefs = prefs,
                            fromOnboarding = fromOnboarding,
                        )
                    }
                }
                HomeWhileAnAlarmCanBeStopped(navController)
            }
        }
    }

    /**
     * Opens the app on the home screen, where the walk-away alarm's button is,
     * rather than on the screen the rider left it on, while that alarm can be
     * stopped. Only as the app comes to the front: a rider already inside stays
     * put, through a dialog over the app or a rotation too, and setup has no
     * home screen beneath it to go back to (`AlarmReturnsHomeTest`,
     * `AlarmReturnsHomeDuringSetupTest`). Coming back to such an alarm leaves a
     * settings screen too, deliberately dropping what was typed there and not
     * saved. After the NavHost, whose graph this needs.
     */
    @Composable
    private fun HomeWhileAnAlarmCanBeStopped(navController: NavController) {
        // Saved, since a rotation's stop and start are on two activities.
        var rotating by rememberSaveable { mutableStateOf(false) }
        LifecycleStartEffect(navController) {
            val alarm = BikeRadarService.radarLinkStateForUi?.value?.walkAwayAlarmToStop(SystemClock.elapsedRealtime())
            if (!rotating && alarm != null) navController.popBackStack("main", inclusive = false)
            onStopOrDispose { rotating = isChangingConfigurations }
        }
    }
}
