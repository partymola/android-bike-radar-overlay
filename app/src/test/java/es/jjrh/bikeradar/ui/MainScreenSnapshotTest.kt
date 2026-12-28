// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.AttentionItem
import es.jjrh.bikeradar.AttentionKind
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.HaStatus
import es.jjrh.bikeradar.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the home-screen leaf cards: [HeroStatusCard],
 * [SystemCard] and [AttentionCard]. Renders each leaf directly with stub
 * state so the test does not depend on Prefs, the radar/battery/HA buses, or
 * the lifecycle-driven pollers in [MainScreen].
 *
 * Variants picked to exercise the visually distinct states:
 *  - Hero: live-good (CheckCircle / Good), not-paired with the pick subtitle
 *    (Error) and the radar pinned to another paired device (Neutral) in both
 *    locales, permissions-missing in Spanish (Error) and connecting in
 *    Spanish beside its System row
 *  - System: empty (nothing paired, HA not configured), populated (radar +
 *    dashcam + eBike + HA all green with battery chips), eBike-waiting (the
 *    eBike row in its amber "Waiting for Flow" state with no stale battery
 *    chip), and the HA row's four states including both es variants
 *  - Attention: battery and audio items, and the longest of the Spanish
 *    restart lines
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class MainScreenSnapshotTest {

    /** Mirrors the parent column inside [MainScreen]'s portrait body so
     *  the leaf cards sit at the horizontal padding they would on the
     *  real screen. */
    @Composable
    private fun MainShell(content: @Composable () -> Unit) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            content()
        }
    }

    @Test
    fun heroLive() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    HeroStatusCard(
                        status = MainStatus(
                            icon = MainStatusIcon.CheckCircle,
                            tone = MainStatusTone.Good,
                            headline = "Radar live",
                            subtitle = "Dashcam on",
                        ),
                        cta = null,
                    )
                }
            }
        }
    }

    @Test
    fun heroNotPaired() {
        captureRoboImage { NotPairedPickHero() }
    }

    @Test
    @Config(qualifiers = "+es")
    fun heroNotPairedEs() {
        captureRoboImage { NotPairedPickHero() }
    }

    /** The not-paired card with the pick subtitle. */
    @Composable
    private fun NotPairedPickHero() {
        SnapshotTheme {
            MainShell {
                HeroStatusCard(
                    status = MainStatus(
                        icon = MainStatusIcon.BluetoothDisabled,
                        tone = MainStatusTone.Error,
                        headline = stringResource(R.string.main_status_not_paired_title),
                        subtitle = stringResource(R.string.main_status_not_paired_pick_sub),
                    ),
                    cta = StatusCta(label = stringResource(R.string.main_cta_pair), onClick = {}),
                )
            }
        }
    }

    @Test
    fun heroPinOffRadar() {
        captureRoboImage { PinOffRadarHero() }
    }

    @Test
    @Config(qualifiers = "+es")
    fun heroPinOffRadarEs() {
        captureRoboImage { PinOffRadarHero() }
    }

    /** The radar pinned to another paired device, with the longer subtitle. */
    @Composable
    private fun PinOffRadarHero() {
        SnapshotTheme {
            MainShell {
                HeroStatusCard(
                    status = MainStatus(
                        icon = MainStatusIcon.Sensors,
                        tone = MainStatusTone.Neutral,
                        headline = stringResource(R.string.main_status_wrong_pin_title),
                        subtitle = stringResource(R.string.main_status_wrong_pin_advice_sub, "Pixel Buds"),
                    ),
                    cta = StatusCta(label = stringResource(R.string.main_cta_choose_radar), onClick = {}),
                )
            }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun heroPermissionsEs() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    HeroStatusCard(
                        status = MainStatus(
                            icon = MainStatusIcon.Warning,
                            tone = MainStatusTone.Error,
                            headline = stringResource(R.string.main_status_permissions_title),
                            subtitle = stringResource(R.string.main_status_permissions_nearby_sub),
                        ),
                        cta = StatusCta(label = stringResource(R.string.main_cta_grant_permissions), onClick = {}),
                    )
                }
            }
        }
    }

    // The hero and the radar row together, so the two dots can be compared:
    // both amber for the same connecting radar.
    @Test
    @Config(qualifiers = "+es")
    fun heroConnectingEs() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    HeroStatusCard(
                        status = MainStatus(
                            icon = MainStatusIcon.Sensors,
                            tone = MainStatusTone.Warn,
                            headline = stringResource(R.string.main_status_connecting_title),
                            subtitle = stringResource(R.string.main_status_connecting_sub),
                        ),
                        cta = null,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    SystemCard(
                        scanning = true,
                        radarFresh = false,
                        radarConnecting = true,
                        hasBond = true,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = null,
                        dashcamBattery = null,
                        haStatus = HaStatus.NOT_CONFIGURED,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    fun systemEmpty() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = false,
                        hasBond = false,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = null,
                        dashcamBattery = null,
                        // A fresh install has never configured Home Assistant,
                        // so this is the state the shipped defect rendered as
                        // a green "MQTT ready". It is the whole point of this
                        // golden: nothing paired, nothing set up, nothing
                        // claiming to work.
                        haStatus = HaStatus.NOT_CONFIGURED,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    fun systemHaConfiguredNotYetPublished() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = true,
                        hasBond = true,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = null,
                        dashcamBattery = null,
                        // Credentials saved, nothing published yet: the resting
                        // state of a correct setup between app start and its
                        // first ride-edge publish. Must read as set up, never as
                        // a working connection and never as a failure.
                        haStatus = HaStatus.CONFIGURED,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun systemHaNotConfiguredEs() {
        // The es strings for the two NEW states, verified as rendered rather
        // than as translations: short labels expand worst in Spanish and this
        // is a tight mono value slot.
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = false,
                        hasBond = false,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = null,
                        dashcamBattery = null,
                        haStatus = HaStatus.NOT_CONFIGURED,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    @Config(qualifiers = "+es")
    fun systemHaConfiguredEs() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = true,
                        hasBond = true,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = null,
                        dashcamBattery = null,
                        haStatus = HaStatus.CONFIGURED,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    fun systemHaUnreachable() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = true,
                        hasBond = true,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = null,
                        dashcamBattery = null,
                        haStatus = HaStatus.UNREACHABLE,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    fun systemPopulated() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = true,
                        hasBond = true,
                        btEnabled = true,
                        dashcamOwned = true,
                        dashcamFresh = true,
                        dashcamPaired = true,
                        radarBattery = BatteryEntry(
                            slug = "tail_unit_8",
                            name = "Tail Unit 8",
                            pct = 78,
                            readAtMs = 0L,
                        ),
                        dashcamBattery = BatteryEntry(
                            slug = "front-cam",
                            name = "Front cam",
                            pct = 64,
                            readAtMs = 0L,
                        ),
                        haStatus = HaStatus.READY,
                        ebikeEnabled = true,
                        ebikeReceiving = true,
                        ebikeBatterySoc = 82,
                        onRowClick = {},
                    )
                }
            }
        }
    }

    @Test
    fun attentionCard() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    AttentionCard(
                        items = listOf(
                            AttentionItem(AttentionKind.RADAR_BATTERY, 12),
                            AttentionItem(AttentionKind.DASHCAM_BATTERY, 8),
                            AttentionItem(AttentionKind.AUDIO_FAILURES, 2),
                        ),
                        onDismiss = {},
                    )
                }
            }
        }
    }

    // A restart reported on its own after the last ride's items, with the
    // low-memory line: the longest of the Spanish restart lines, though the
    // Polish ones run longer still.
    @Test
    @Config(qualifiers = "+es")
    fun attentionCardRestartEs() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    AttentionCard(
                        items = listOf(
                            AttentionItem(AttentionKind.RADAR_BATTERY, 12),
                            AttentionItem(AttentionKind.UNCLEAN_RESTART, 1),
                        ),
                        onDismiss = {},
                    )
                }
            }
        }
    }

    @Test
    fun systemEbikeWaiting() {
        captureRoboImage {
            SnapshotTheme {
                MainShell {
                    SystemCard(
                        scanning = true,
                        radarFresh = true,
                        hasBond = true,
                        btEnabled = true,
                        dashcamOwned = false,
                        dashcamFresh = false,
                        dashcamPaired = false,
                        radarBattery = BatteryEntry(
                            slug = "tail_unit_8",
                            name = "Tail Unit 8",
                            pct = 78,
                            readAtMs = 0L,
                        ),
                        dashcamBattery = null,
                        haStatus = HaStatus.READY,
                        // Feature on but Flow not running: amber dot, "Waiting
                        // for Flow", and no battery chip (a stale SoC here would
                        // be a regression).
                        ebikeEnabled = true,
                        ebikeReceiving = false,
                        ebikeBatterySoc = 82,
                        onRowClick = {},
                    )
                }
            }
        }
    }
}
