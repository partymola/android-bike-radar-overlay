// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BatteryEntry
import es.jjrh.bikeradar.BatteryStateBus
import es.jjrh.bikeradar.BikeRadarService
import es.jjrh.bikeradar.DataSource
import es.jjrh.bikeradar.EmptyPairedList
import es.jjrh.bikeradar.RadarLinkState
import es.jjrh.bikeradar.RadarState
import es.jjrh.bikeradar.RadarStateBus
import es.jjrh.bikeradar.Vehicle
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Composes the real [SettingsRadarDevice] wrapper against a shadow-bonded
 * radar - the goldens render only the stateless leaf, so only this test
 * exercises the wiring from the service's published link state to the card.
 * The claim under test: a radar the service holds a live GATT link to reads
 * "Connecting…", never the blanket "No signal", and with the service down
 * "No signal" is what renders, because then it is true.
 *
 * The words are the shared device vocabulary, so these literals are also
 * what the home System row says about the same radar.
 */
@RunWith(RobolectricTestRunner::class)
class SettingsRadarDeviceStatusTest {

    @get:Rule val composeRule = createComposeRule()

    /** The disclosure, spelled out rather than read from the resource: a test
     *  asserting a string against itself stays green when the copy is gutted. */
    private val limitedSourceFacts =
        "This radar reports distance only. You get approach beeps and the " +
            "all-clear, and the overlay colours show distance rather than " +
            "speed. No urgent warning, no close-pass logging, no count of " +
            "vehicles that passed you, no ride distance without eBike data, no " +
            "tail light auto-switch and no alarm for a radar left on. "

    private val limitedSourceNote = limitedSourceFacts +
        "If the radar stays disconnected for a minute during a ride, you hear a warning when eBike data is on " +
        "and Bosch Flow is running. If the app has had no eBike data since it started, you hear it only if " +
        "the radar was seeing traffic behind you shortly before."

    private val limitedSourceNoteWithoutTraffic = limitedSourceFacts +
        "If the radar stays disconnected for a minute during a ride, you hear a warning only when eBike data " +
        "is on and Bosch Flow is running."

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
        prefs = Prefs(app)
        // A readable paired list means Bluetooth on and Nearby devices granted,
        // as on Android; the screen reads the radio before the list.
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(true)
        val radar = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(radar).setName("RearVue8")
        shadowOf(adapter).setBondedDevices(setOf(radar))
    }

    @After
    fun tearDown() {
        BikeRadarService.radarLinkStateForUi = null
        BatteryStateBus.clearForTest()
        RadarStateBus.clear()
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    private fun showScreen() {
        composeRule.setContent {
            val nav = rememberNavController()
            SettingsRadarDevice(navController = nav, prefs = prefs)
        }
        composeRule.waitForIdle()
    }

    @Test
    fun twoBondedRadarsAndNoPinStillReadsTheLiveState() {
        // Every other test here bonds exactly ONE radar, which makes "is there
        // a radar" and "which radar" the same question and lets a wiring that
        // asks the wrong one pass. They are not the same: with two bonded and
        // none pinned, RadarSelection.shouldLinkRadar falls back to name-match
        // and streams from one, while no name can be resolved. A card asking
        // "which" reads "Not paired" over that live stream, and the rider is
        // sent to re-pair a radar that is beeping at traffic.
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val second = adapter.getRemoteDevice("AA:BB:CC:DD:EE:22")
        shadowOf(second).setName("RearVue8 spare")
        val first = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(adapter).setBondedDevices(setOf(first, second))

        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        RadarStateBus.publish(
            RadarState(
                vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = -4f)),
                timestamp = System.currentTimeMillis(),
                source = DataSource.V2,
            ),
        )

        showScreen()

        composeRule.onNodeWithText("Live").assertIsDisplayed()
        composeRule.onNodeWithText("Not paired").assertDoesNotExist()
    }

    @Test
    fun liveLinkWithoutDataYetReadsConnecting() {
        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))

        showScreen()

        composeRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    fun serviceDownReadsNoSignal() {
        BikeRadarService.radarLinkStateForUi = null

        showScreen()

        composeRule.onNodeWithText("No signal").assertIsDisplayed()
    }

    @Test
    fun aRecentDropReadsConnectingThroughTheBridge() {
        // Pins the link-closed wiring AND the clock choice: the deriver takes
        // elapsedRealtime, and under Robolectric that is small, so a mutant
        // passing the wall-clock tick here computes a huge age and goes red.
        // The off-episode began long before, as it does for a radar failing
        // every attempt, so a wiring that read it instead goes red too.
        val nowMs = android.os.SystemClock.elapsedRealtime()
        BikeRadarService.radarLinkStateForUi = MutableStateFlow(
            RadarLinkState(
                radarGattActive = false,
                radarOffSinceMs = nowMs - 60_000,
                radarLinkClosedAtMs = nowMs - 1_000,
            ),
        )

        showScreen()

        composeRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    fun aDropOlderThanTheBridgeReadsNoSignal() {
        // The exit from CONNECTING, which the entry tests above cannot see. A
        // widened bridge window, or a wiring that ignores the stamp entirely
        // and treats any published state as "connecting", leaves the card
        // saying "Connecting…" for a radar that was switched off - the same
        // class of lie the tri-state exists to remove, pointed the other way.
        val nowMs = android.os.SystemClock.elapsedRealtime()
        BikeRadarService.radarLinkStateForUi = MutableStateFlow(
            RadarLinkState(
                radarGattActive = false,
                radarOffSinceMs = nowMs - 6_000,
                radarLinkClosedAtMs = nowMs - 6_000,
            ),
        )

        showScreen()

        composeRule.onNodeWithText("No signal").assertIsDisplayed()
    }

    @Test
    fun aServiceStartAfterCompositionIsPickedUpByTheTick() {
        // The static is not Compose state, so nothing invalidates on the swap
        // itself; the 5 s tick is the only thing that re-reads it, and the
        // hoisted tick read is what keeps that true when no battery entry
        // exists. This is the freeze-forever mutant's grave: revert the hoist
        // and the screen never notices the service appearing.
        BikeRadarService.radarLinkStateForUi = null

        showScreen()
        composeRule.onNodeWithText("No signal").assertIsDisplayed()

        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        composeRule.mainClock.advanceTimeBy(6_000)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    fun aFreshBatteryAloneDoesNotReadConnected() {
        // A battery reading is not evidence that data is flowing. The setup
        // sequence publishes one on every attempt that reaches its battery
        // step, so a radar aborting and retrying every 1.5 s keeps a reading
        // permanently fresh while sending no targets at all. Scoring
        // Connected off the battery would call that radar Connected, which is
        // a worse lie than either state the tri-state exists to choose
        // between.
        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        BatteryStateBus.update(BatteryEntry(slug = "rearvue8", name = "RearVue8", pct = 78))

        showScreen()

        composeRule.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    fun aRangeOnlyRadarSaysWhatItCannotDo() {
        // A rider whose radar streams range and nothing else gets a working
        // overlay and working beeps, and silently loses speed colours,
        // close-pass logging and the dropout warning. Without this line the
        // card reads Connected and the missing half looks like a bug in the
        // app rather than the limit of the hardware.
        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        RadarStateBus.publish(
            RadarState(
                vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = 0f, lateralUnknown = true)),
                timestamp = System.currentTimeMillis(),
                source = DataSource.V1,
            ),
        )

        showScreen()

        // "Limited", not "Live": green is the app's "you are covered" signal
        // and this link cannot raise the urgent cue. Same word the home row
        // uses for the same radar.
        composeRule.onNodeWithText("Limited").assertIsDisplayed()
        composeRule
            .onNodeWithText(limitedSourceNote)
            .assertIsDisplayed()
        // Its stream has no lateral position, so the mount offset does nothing,
        // and the walk-away alarm does not run either.
        composeRule.onAllNodesWithText("No effect on this radar: it reports distance only.").assertCountEquals(2)
        composeRule.onNodeWithText("Slide toward the side your radar is mounted.").assertDoesNotExist()
    }

    @Test
    fun aFullRadarDoesNotCarryTheRangeOnlyNote() {
        // The other half of the claim: the note is about the source, not
        // decoration on every connected card.
        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        RadarStateBus.publish(
            RadarState(
                vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = -4f)),
                timestamp = System.currentTimeMillis(),
                source = DataSource.V2,
            ),
        )

        showScreen()

        composeRule
            .onNodeWithText(limitedSourceNote)
            .assertDoesNotExist()
        composeRule.onNodeWithText("Slide toward the side your radar is mounted.").assertExists()
        composeRule.onNodeWithText("No effect on this radar: it reports distance only.").assertDoesNotExist()
    }

    private fun assertSaysDistanceOnly() {
        composeRule.onNodeWithText(limitedSourceNote).assertIsDisplayed()
        composeRule.onAllNodesWithText("No effect on this radar: it reports distance only.").assertCountEquals(2)
        composeRule.onNodeWithText("Slide toward the side your radar is mounted.").assertDoesNotExist()
    }

    private fun assertSaysNothingAboutDistanceOnly() {
        composeRule.onNodeWithText(limitedSourceNote).assertDoesNotExist()
        composeRule.onNodeWithText("No effect on this radar: it reports distance only.").assertDoesNotExist()
        composeRule.onNodeWithText("Slide toward the side your radar is mounted.").assertExists()
    }

    private fun bondTwoRadars() {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val first = adapter.getRemoteDevice("AA:BB:CC:DD:EE:11")
        val second = adapter.getRemoteDevice("AA:BB:CC:DD:EE:22")
        shadowOf(second).setName("RearVue8 spare")
        shadowOf(adapter).setBondedDevices(setOf(first, second))
    }

    @Test
    fun aRememberedDistanceOnlyRadarKeepsItsNoteWithNoRadarStreaming() {
        prefs.rangeOnlyRadarMac = "aa:bb:cc:dd:ee:11"

        showScreen()

        // The label still describes the link, which is down.
        composeRule.onNodeWithText("No signal").assertIsDisplayed()
        composeRule.onNodeWithText("Limited").assertDoesNotExist()
        assertSaysDistanceOnly()
    }

    /** A screen reader meets a slider's text before the slider's name. */
    @Test
    fun theMountOffsetWithoutEffectSpeaksItsTitleBeforeSayingSo() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"

        showScreen()

        composeRule
            .onNode(hasContentDescription("Mount offset\nNo effect on this radar: it reports distance only."))
            .assertExists()
    }

    @Test
    fun withNoRadarRememberedAndNoneStreamingNeitherShows() {
        showScreen()

        assertSaysNothingAboutDistanceOnly()
    }

    @Test
    fun aRememberedRadarIsIgnoredWhileAFullRadarStreams() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"
        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        RadarStateBus.publish(
            RadarState(
                vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = -4f)),
                timestamp = System.currentTimeMillis(),
                source = DataSource.V2,
            ),
        )

        showScreen()

        composeRule.onNodeWithText("Live").assertIsDisplayed()
        assertSaysNothingAboutDistanceOnly()
    }

    @Test
    fun aRememberedRadarNoLongerPairedShowsNeither() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:22"

        showScreen()

        assertSaysNothingAboutDistanceOnly()
    }

    /** A list that was read and holds nothing is not a failed read. */
    @Test
    fun withBluetoothOnAndNothingPairedNeitherShows() {
        pairNothing()
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"

        showScreen()

        composeRule.onNodeWithText("Sounds once if you walk away with the radar still on.").assertExists()
        composeRule.onNodeWithText("No effect on this radar: it reports distance only.").assertDoesNotExist()
    }

    /** Without Nearby devices the list reads empty, which says nothing about
     *  pairing. */
    @Test
    fun withNearbyDevicesDeniedARememberedRadarStillReadsDistanceOnly() {
        pairNothing()
        shadowOf(app).denyPermissions(android.Manifest.permission.BLUETOOTH_CONNECT)
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"

        showScreen()

        composeRule.onNodeWithText("No effect on this radar: it reports distance only.").assertExists()
    }

    /** The empty list was read with Bluetooth off, so it says nothing. Held
     *  short of RESUMED, where the clock does not tick and read it again. */
    @Test
    fun bluetoothComingOnAsTheListIsReadKeepsTheRememberedRadar() {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setEnabled(false)
        shadowOf(adapter).setBondedDevices(EmptyPairedList { shadowOf(adapter).setEnabled(true) })
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"

        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides StartedOwner()) {
                SettingsRadarDevice(navController = rememberNavController(), prefs = prefs)
            }
        }
        composeRule.waitForIdle()

        assertTrue("the list was read", adapter.isEnabled)
        composeRule.onNodeWithText("No effect on this radar: it reports distance only.").assertExists()
    }

    private class StartedOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
        override val lifecycle: Lifecycle get() = registry
    }

    private fun pairNothing() {
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setBondedDevices(emptySet())
    }

    @Test
    fun aRememberedRadarOtherThanThePinnedOneShowsNeither() {
        bondTwoRadars()
        prefs.radarMac = "AA:BB:CC:DD:EE:11"
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:22"

        showScreen()

        assertSaysNothingAboutDistanceOnly()
    }

    @Test
    fun aRememberedRadarThatIsThePinnedOneKeepsItsNote() {
        bondTwoRadars()
        prefs.radarMac = "AA:BB:CC:DD:EE:22"
        prefs.rangeOnlyRadarMac = "aa:bb:cc:dd:ee:22"

        showScreen()

        assertSaysDistanceOnly()
    }

    /** With the drop alert without a speed reading switched off, traffic never
     *  stands in for riding, so the note must not promise it. */
    @Test
    fun withTheTrafficFallbackOffTheNotePromisesTheDropWarningFromTheEBikeAlone() {
        prefs.rangeOnlyRadarMac = "AA:BB:CC:DD:EE:11"
        prefs.radarDropTrackFallbackEnabled = false

        showScreen()

        composeRule.onNodeWithText(limitedSourceNoteWithoutTraffic).assertIsDisplayed()
        composeRule.onNodeWithText(limitedSourceNote).assertDoesNotExist()
    }

    @Test
    fun freshDecodedFramesReadLive() {
        // The positive half: what "Live" means is that the radar is
        // delivering targets, which is the question the rider is asking.
        BikeRadarService.radarLinkStateForUi =
            MutableStateFlow(RadarLinkState(radarGattActive = true))
        RadarStateBus.publish(
            RadarState(
                vehicles = listOf(Vehicle(id = 1, distanceM = 20, speedMs = -4f)),
                timestamp = System.currentTimeMillis(),
                source = DataSource.V2,
            ),
        )
        BatteryStateBus.update(BatteryEntry(slug = "rearvue8", name = "RearVue8", pct = 78))

        showScreen()

        composeRule.onNodeWithText("Live").assertIsDisplayed()
        // The chip's wiring from the battery bus through this screen is pinned
        // nowhere else - the goldens render the stateless leaf with a literal
        // percentage passed in, so dropping the body's lookup leaves every
        // other test green and the rider with a blank chip. It is asserted in
        // THIS test because the chip only renders while Connected.
        composeRule.onNodeWithText("78%").assertIsDisplayed()
    }
}
