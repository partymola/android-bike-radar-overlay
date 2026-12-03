// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.access

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import es.jjrh.bikeradar.ui.UiTheme
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Roborazzi goldens for the radar consent screen, the one surface where a
 * rider decides what another app may do with their radar.
 *
 * Variants:
 *  - firstAsk (and Es): no existing grant, both switches off
 *  - alreadyReading (and Es): an app that was granted read only, so the
 *    screen opens on what the rider last said rather than on nothing
 *  - notSetUp (and Es): a first ask from a rider who has not finished
 *    setting Bike Radar up
 *  - revoking (and Es): both switches off over a grant
 *
 * Verify with `:app:verifyRoborazziDebug`; regenerate with
 * `:app:recordRoborazziDebug`.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w448dp-h997dp-xxhdpi")
class RadarConsentSnapshotTest {

    private fun ask(current: RadarGrant? = null) = ConsentRequest.Ask("com.example.trailbuddy", "Trail Buddy", current)

    private fun capture(current: RadarGrant? = null, setUp: Boolean = true) {
        captureRoboImage {
            UiTheme { RadarConsentAsk(request = ask(current), bikeRadarSetUp = setUp, onCancel = {}, onSave = { _, _ -> }) }
        }
    }

    @Test
    fun firstAsk() = capture()

    private val readOnly = RadarGrant(
        packageName = "com.example.trailbuddy",
        certDigest = "aa11",
        label = "Trail Buddy",
        grantedAtMs = 0L,
        lastUsedAtMs = 0L,
        read = true,
        control = false,
    )

    @Test
    fun alreadyReading() = capture(readOnly)

    /** Records the stop-sharing hint in Spanish, the longest line the slot above the buttons shows. */
    @Test
    @Config(qualifiers = "+es")
    fun alreadyReadingEs() = capture(readOnly)

    /**
     * Spanish, where every string on this screen is longer than its English
     * original and the two toggle subtitles are the longest text the app puts
     * inside a row. This is the decision screen for handing another app the
     * rider's radar, so a subtitle that clips here costs them the sentence
     * saying what they are agreeing to.
     */
    @Test
    @Config(qualifiers = "+es")
    fun firstAskEs() = capture()

    @Test
    fun notSetUp() = capture(setUp = false)

    @Test
    @Config(qualifiers = "+es")
    fun notSetUpEs() = capture(setUp = false)

    // Both switches off over a grant: the primary button is Stop sharing and
    // the line above it says what that does. A stored grant never has both
    // off; this is the screen after the rider has turned them off.
    private val bothOff = readOnly.copy(read = false)

    @Test
    fun revoking() = capture(bothOff)

    @Test
    @Config(qualifiers = "+es")
    fun revokingEs() = capture(bothOff)
}
