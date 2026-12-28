// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens for Report a problem in each locale, with the report itself in
 * English as it always is, and one landscape frame. Each is captured once the
 * report has been read and shown, never while it reads "Reading…".
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReportProblemSnapshotTest {

    private val report = """
        Bike Radar problem report
        app version=1.16.0 code=116 build=release
        Android 16 (SDK 36), Google Pixel 9
        Setup done: yes. Alerts: on, not paused
        Permissions: nearby devices yes, notifications yes, walk-away alarm notification yes, overlay yes, location no
        Radar chosen in Settings: no. Stream: full or none yet. Firmware: 4.20
        Last radar connection: svc=1800[2a00,2a01] 3200[3203,3204] out=handshake-ok (first seen 3 d before this report)
        Last camera connection: none
        Last range-only stream: none
        Front camera: set up, paired yes, light auto-switch off. eBike data: off
        Alert volume 50, alert distance 20 m, ride ends after 3 min
        Experimental: urgent hold off, lookahead off, reduce burn-in off, drop alert without speed off
        Home Assistant: not set up
        Capture logs on phone: 3. Crash reports on phone: 1. Unclean restarts: 2

        --- Connection log (newest 3, times before the newest line) ---
        -14m31s service started (unclean restarts=2 notifications=on)
        -14m29s radar link start [radar]
        0s radar conn state status=0 newState=2

        --- Newest crash (2 d before this report) ---
        java.lang.IllegalStateException
            at es.jjrh.bikeradar.RadarLinkController.run(RadarLinkController.kt:1249)
    """.trimIndent()

    @get:Rule val compose = createComposeRule()

    private fun capture() {
        compose.setContent { UiTheme { ReportProblemBody(onBack = {}, onOpenUrl = {}, readReport = { report }) } }
        compose.onAllNodesWithTag(REPORT_TEXT_TAG, useUnmergedTree = true).onFirst().assertExists()
        compose.onRoot().captureRoboImage()
    }

    @Test
    @Config(qualifiers = "w448dp-h997dp-xxhdpi")
    fun english() = capture()

    @Test
    @Config(qualifiers = "es-w448dp-h997dp-xxhdpi")
    fun spanish() = capture()

    @Test
    @Config(qualifiers = "pl-w448dp-h997dp-xxhdpi")
    fun polish() = capture()

    @Test
    @Config(qualifiers = "w915dp-h369dp-land-xxhdpi")
    fun landscape() = capture()
}
