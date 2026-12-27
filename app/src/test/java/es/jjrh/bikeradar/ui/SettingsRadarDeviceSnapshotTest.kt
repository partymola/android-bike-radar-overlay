// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.RadarSelection
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the Radar device-link screen, via the stateless
 * [SettingsRadarDeviceContent] leaf: the link states, the pair prompt and the
 * Bluetooth-off card that stands in for it, the multi-radar selection list, and
 * the whole screen down to the walk-away alarm and Stop scanning.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class SettingsRadarDeviceSnapshotTest {

    private val radarA = RadarSelection.BondedRadar("AA:AA:AA:AA:AA:AA", "Tail Unit 8")
    private val radarB = RadarSelection.BondedRadar("BB:BB:BB:BB:BB:BB", "Tail Unit 9 (spare)")

    @Test
    fun connected() {
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.LIVE,
                    batteryPct = 78,
                    offerChooser = false,
                )
            }
        }
    }

    @Test
    fun limitedSourceNote() {
        // The only visible state this screen gained, and the one whose LAYOUT
        // is the risk rather than its presence: the note is several wrapped
        // lines of caption inside the name column, beside a vertically-centred
        // icon. A presence assertion proves it composes; only a golden shows
        // whether the card still reads as a card.
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.LIMITED,
                    batteryPct = 78,
                    offerChooser = false,
                )
            }
        }
    }

    @Test
    fun mountOffsetRight() {
        // Non-zero mount offset: exercises the worded "N cm right" readout and
        // the off-centre slider thumb (every other snapshot sits at Centred).
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.LIVE,
                    batteryPct = 78,
                    offerChooser = false,
                    offsetCm = 15,
                )
            }
        }
    }

    @Test
    fun firmwareRevisionDisplayed() {
        // Firmware known: the device card grows the software line. Every
        // other snapshot passes firmwareRev = null.
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.LIVE,
                    batteryPct = 78,
                    offerChooser = false,
                    firmwareRev = "6.70",
                )
            }
        }
    }

    @Test
    fun connecting() {
        // The link is up but the setup has not produced data yet - the state
        // that used to render as the false "Not in range".
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.CONNECTING,
                    batteryPct = null,
                    offerChooser = false,
                )
            }
        }
    }

    @Test
    fun offline() {
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.NO_SIGNAL,
                    batteryPct = null,
                    offerChooser = false,
                )
            }
        }
    }

    @Test
    fun neverPaired() {
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = emptyList(),
                    chosenMac = null,
                    activeName = null,
                    link = DeviceLinkState.NOT_PAIRED,
                    batteryPct = null,
                    offerChooser = false,
                )
            }
        }
    }

    @Test
    fun bluetoothOff() {
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = emptyList(),
                    chosenMac = null,
                    activeName = null,
                    link = DeviceLinkState.NOT_PAIRED,
                    batteryPct = null,
                    offerChooser = false,
                    bluetoothOff = true,
                )
            }
        }
    }

    // Tall enough to reach the alarm and the danger zone under a paired radar.
    @Test
    @Config(qualifiers = "w448dp-h1700dp-xxhdpi")
    fun walkAwayNotificationsOff() {
        captureRoboImage {
            UiTheme { WholeScreen(walkAwayNotificationShows = false) }
        }
    }

    @Test
    @Config(qualifiers = "w448dp-h1700dp-xxhdpi")
    fun wholeScreen() {
        captureRoboImage {
            UiTheme { WholeScreen() }
        }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h1800dp-xxhdpi")
    fun wholeScreenEs() {
        captureRoboImage {
            UiTheme { WholeScreen() }
        }
    }

    @Test
    @Config(qualifiers = "w448dp-h1700dp-xxhdpi")
    fun scanningStopped() {
        captureRoboImage {
            UiTheme { WholeScreen(serviceEnabled = false) }
        }
    }

    // With the alarm off its switch ends the card, with no divider under it.
    @Test
    @Config(qualifiers = "w448dp-h1700dp-xxhdpi")
    fun walkAwayAlarmOff() {
        captureRoboImage {
            UiTheme { WholeScreen(radarLeftOnAlarm = false) }
        }
    }

    @Composable
    private fun WholeScreen(
        walkAwayNotificationShows: Boolean = true,
        serviceEnabled: Boolean = true,
        radarLeftOnAlarm: Boolean = true,
    ) {
        SettingsRadarDeviceContent(
            onBack = {},
            bonded = listOf(radarA),
            chosenMac = null,
            activeName = radarA.name,
            // A stopped service leaves the radar with no signal.
            link = if (serviceEnabled) DeviceLinkState.LIVE else DeviceLinkState.NO_SIGNAL,
            batteryPct = if (serviceEnabled) 78 else null,
            offerChooser = false,
            walkAwayNotificationShows = walkAwayNotificationShows,
            serviceEnabled = serviceEnabled,
            radarLeftOnAlarm = radarLeftOnAlarm,
        )
    }

    @Test
    fun othersEscapeHatch() {
        // The collapsed "My radar isn't listed" row, shown when bonded
        // devices exist that the radar name heuristic doesn't recognise.
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA),
                    chosenMac = null,
                    activeName = radarA.name,
                    link = DeviceLinkState.NO_SIGNAL,
                    batteryPct = null,
                    offerChooser = false,
                    others = listOf(
                        RadarSelection.BondedRadar("CC:CC:CC:CC:CC:CC", "Pixel Watch"),
                        RadarSelection.BondedRadar("DD:DD:DD:DD:DD:DD", "OffBrandRadar"),
                    ),
                )
            }
        }
    }

    @Test
    fun twoRadarsNonePinned() {
        // The genuinely ambiguous case, which `ambiguousTwoRadars` below does
        // NOT render (it pins one). The app streams from a name-matched radar
        // while no name can be resolved, so the title falls to "Not selected"
        // over a live status line. That pair is the visible result of asking
        // "is there a radar" separately from "which radar", and it appeared
        // in no golden.
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA, radarB),
                    chosenMac = null,
                    activeName = null,
                    link = DeviceLinkState.LIVE,
                    batteryPct = 82,
                    offerChooser = true,
                )
            }
        }
    }

    @Test
    fun ambiguousTwoRadars() {
        captureRoboImage {
            UiTheme {
                SettingsRadarDeviceContent(
                    onBack = {},
                    bonded = listOf(radarA, radarB),
                    chosenMac = radarA.mac,
                    activeName = radarA.name,
                    link = DeviceLinkState.LIVE,
                    batteryPct = 82,
                    offerChooser = true,
                )
            }
        }
    }
}
