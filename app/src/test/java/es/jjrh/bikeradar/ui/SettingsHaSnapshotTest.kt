// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.HaFailure
import es.jjrh.bikeradar.HaFailureException
import es.jjrh.bikeradar.HaHealth
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the [SettingsHaContent] leaf. The body owns
 * the saved-creds slot and the test/save coroutines; this leaf only
 * renders the resolved state, so snapshot variants are the visually
 * distinct combinations of (fields populated?) × (HA health).
 *
 * Variants:
 *  - empty: no fields filled, never tested
 *  - populated: fields filled, no test result yet
 *  - savedNotYetPublished: saved, nothing published yet (en + es)
 *  - savedHealthOk: fields populated + healthy MQTT discovery
 *  - savedHealthError: fields populated + recent HA error
 *  - mqttMissingEs: a passing ping and a failed MQTT check, in Spanish
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsHaSnapshotTest {

    @Test
    fun empty() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState(""),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = null,
                    mqttResult = null,
                    pinging = false,
                    haHealth = HaHealth.Unknown,
                    haConfigured = false,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }

    @Test
    fun populated() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "https://homeassistant.local:8123",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState("eyJ0eXAiOiJKV1QiLCJh.fake.token"),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = null,
                    mqttResult = null,
                    pinging = false,
                    haHealth = HaHealth.Unknown,
                    haConfigured = false,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }

    /**
     * Saved, nothing published yet: the resting state of every correct setup
     * between saving credentials and the first ride-edge publish, and the only
     * home of the "nothing published yet" subtitle.
     */
    @Test
    fun savedNotYetPublished() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "https://homeassistant.local:8123",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState("eyJ0eXAiOiJKV1QiLCJh.fake.token"),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = null,
                    mqttResult = null,
                    pinging = false,
                    haHealth = HaHealth.Unknown,
                    haConfigured = true,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }

    /** The es subtitle for the same state: the longest new string on this
     *  screen, in a subtitle slot, where Spanish expands worst. */
    @Test
    @Config(qualifiers = "+es")
    fun savedNotYetPublishedEs() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "https://homeassistant.local:8123",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState("eyJ0eXAiOiJKV1QiLCJh.fake.token"),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = null,
                    mqttResult = null,
                    pinging = false,
                    haHealth = HaHealth.Unknown,
                    haConfigured = true,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }

    @Test
    fun savedHealthOk() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "https://homeassistant.local:8123",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState("eyJ0eXAiOiJKV1QiLCJh.fake.token"),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = Result.success("ok"),
                    mqttResult = Result.success("ready"),
                    pinging = false,
                    haHealth = HaHealth.Ok,
                    haConfigured = true,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }

    @Test
    fun savedHealthError() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "https://homeassistant.local:8123",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState("eyJ0eXAiOiJKV1QiLCJh.fake.token"),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = Result.failure(
                        HaFailureException(HaFailure.HOST_UNREACHABLE, "ConnectException", "connection refused"),
                    ),
                    mqttResult = null,
                    pinging = false,
                    haHealth = HaHealth.Error("connection refused", atMs = 0L, cause = HaFailure.HOST_UNREACHABLE),
                    haConfigured = true,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }

    /** The widest pair of chips with the line under them, in Spanish, where
     *  both run longest. */
    @Test
    @Config(qualifiers = "+es")
    fun mqttMissingEs() {
        captureRoboImage {
            UiTheme {
                SettingsHaContent(
                    urlField = "https://homeassistant.local:8123",
                    onUrlChange = {},
                    tokenState = rememberTextFieldState("eyJ0eXAiOiJKV1QiLCJh.fake.token"),
                    tokenVisible = false,
                    onToggleTokenVisible = {},
                    pingResult = Result.success("OK (200)"),
                    mqttResult = Result.failure(HaFailureException(HaFailure.MQTT_MISSING, "404", "not enabled")),
                    pinging = false,
                    haHealth = HaHealth.Unknown,
                    haConfigured = true,
                    onBack = {},
                    onTestAndSave = {},
                    onSaveWithoutTesting = {},
                    onClear = {},
                )
            }
        }
    }
}
