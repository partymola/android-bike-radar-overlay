// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.runtime.Composable
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the [DashcamPickerContent] leaf - the list +
 * footer surface of the dashcam picker. The modal Dialog chrome stays
 * in the body so isn't snapshot-tested.
 *
 * Variants:
 *  - empty: no bonded devices (only the "None" radio + pair-CTA)
 *  - likelyMatchesPresent: a device marked likely appears under "Likely
 *    matches"
 *  - otherPairedOnly: a paired device with no heuristic hit, under
 *    "Other paired devices"
 *  - rowSelected: same as likelyMatchesPresent but with the matching
 *    row selected so Save flips to enabled
 *  - nearbyDenied (and its Spanish twin): a route to Permissions in place
 *    of the banner and the refresh and pair rows
 *  - bluetoothOff: a route to Bluetooth settings in the same place
 *
 * Renders via Robolectric Native Graphics (runs in cold-cache CI). Verify
 * with `:app:verifyRoborazziDebug`; regenerate with `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class DashcamPickerSnapshotTest {

    private val cameraCandidate = DashcamCandidate(
        mac = "AA:BB:CC:DD:EE:01",
        name = "Front Cam 2",
        likely = true,
    )

    private val otherCandidate = DashcamCandidate(
        mac = "11:22:33:44:55:66",
        name = "Pixel Buds Pro",
        likely = false,
    )

    @Test
    fun empty() {
        captureRoboImage {
            OnAppBackground {
                DashcamPickerContent(
                    devices = emptyList(),
                    selectedMac = null,
                    saveEnabled = false,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    onCancel = {},
                    onSave = {},
                    onBack = {},
                )
            }
        }
    }

    @Test
    fun nearbyDenied() {
        captureRoboImage { NearbyDenied() }
    }

    @Test
    @Config(qualifiers = "es-w448dp-h997dp-xxhdpi")
    fun nearbyDeniedEs() {
        captureRoboImage { NearbyDenied() }
    }

    @Composable
    private fun NearbyDenied() {
        OnAppBackground {
            DashcamPickerContent(
                devices = emptyList(),
                selectedMac = null,
                saveEnabled = false,
                onSelect = {},
                onOpenBluetoothSettings = {},
                askForNearby = true,
                onCancel = {},
                onSave = {},
                onBack = {},
            )
        }
    }

    @Test
    fun bluetoothOff() {
        captureRoboImage {
            OnAppBackground {
                DashcamPickerContent(
                    devices = emptyList(),
                    selectedMac = "AA:BB:CC:DD:EE:01",
                    saveEnabled = false,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    bluetoothOff = true,
                    onCancel = {},
                    onSave = {},
                    onBack = {},
                )
            }
        }
    }

    @Test
    fun likelyMatchesPresent() {
        captureRoboImage {
            OnAppBackground {
                DashcamPickerContent(
                    devices = listOf(cameraCandidate),
                    selectedMac = null,
                    saveEnabled = false,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    onCancel = {},
                    onSave = {},
                    onBack = {},
                )
            }
        }
    }

    @Test
    fun otherPairedOnly() {
        captureRoboImage {
            OnAppBackground {
                DashcamPickerContent(
                    devices = listOf(otherCandidate),
                    selectedMac = null,
                    saveEnabled = false,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    onCancel = {},
                    onSave = {},
                    onBack = {},
                )
            }
        }
    }

    @Test
    fun rowSelected() {
        captureRoboImage {
            OnAppBackground {
                DashcamPickerContent(
                    devices = listOf(cameraCandidate),
                    selectedMac = cameraCandidate.mac,
                    saveEnabled = true,
                    onSelect = {},
                    onOpenBluetoothSettings = {},
                    onCancel = {},
                    onSave = {},
                    onBack = {},
                )
            }
        }
    }
}
