// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.media.ToneGenerator
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.ipc.RadarControlBridge
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowToneGenerator
import java.util.Collections

/** What the tail-light tests share over [RadarLinkHarness]: a light that
 *  refuses or leaves unanswered its writes, and what the rider is told. */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class RadarLinkTailLightHarness : RadarLinkHarness() {

    @Before fun clearPosts() {
        RecordingNotifications.posts.clear()
    }

    /** Each auto-mode set away from its default and from the other: the phase
     *  depends on the real clock, so a line must name the mode of its phase.
     *  Not paused, since a pause holds the failure tone back. */
    internal fun autoLightPrefs() = prefs(radarLightAutoMode = true, paused = false).apply {
        radarLightDayMode = RadarLightMode.SOLID
        radarLightNightMode = RadarLightMode.PELOTON
    }

    internal fun autoLightLine(applied: Boolean) = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) applied=$applied""")

    internal fun autoLightLines() = journal.toList().filter { it.startsWith("radar light ") && " applied=" in it && "another app" !in it }

    /** A connect under a held mode that is not set again. */
    internal val heldLine = "radar light left alone: the held mode is not one the app sets again"

    /** The held mode, set again at a connect. */
    internal fun heldSetLine(mode: String) = "radar light HELD mode=$mode applied=true"

    /** The full radar table, with a control characteristic that refuses writes. */
    internal fun setUpRadarRefusingLightWrites(gatt: BluetoothGatt) {
        addService(
            gatt,
            Uuids.SVC_CONFIG,
            char(Uuids.HANDSHAKE_TX, propWriteNoResp or propWrite),
            char(Uuids.HANDSHAKE_RX, propNotify, cccd = true),
        )
        addService(
            gatt,
            Uuids.SVC_CONTROL,
            char(Uuids.SETTINGS_ACK, propIndicate, cccd = true),
            char(Uuids.SETTINGS_14, propNotify, cccd = true),
        )
        addService(gatt, Uuids.SVC_BATTERY, char(Uuids.CHAR_BATTERY, propRead or propNotify, cccd = true))
        addService(gatt, Uuids.SVC_RADAR, char(Uuids.RADAR_V2, propNotify, cccd = true))
        addService(
            gatt,
            Uuids.SVC_DIS,
            char(Uuids.DIS_MODEL_NUMBER, propRead),
            char(Uuids.DIS_FIRMWARE_REV, propRead),
            char(Uuids.DIS_SERIAL_NUMBER, propRead),
        )
        gatt.discoverServices()
    }

    /** The controller's logcat line for a finished auto-mode set, written
     *  whatever the journal then says about it. */
    internal fun lightSetLogged(applied: Boolean) = ShadowLog.getLogsForTag("BikeRadar.Radar").any {
        it.msg.startsWith("radar light ") && it.msg.endsWith(" applied=$applied")
    }

    internal fun endedLines() = journal.toList().filter { it.startsWith("radar light ") && it.endsWith(" ended with the link") }

    /** A set whose tries all failed on a link that then ended before the
     *  radar streamed again. */
    internal fun failedThenEndedLines() = journal.toList().filter { it.startsWith("radar light ") && it.endsWith(" failed before the link ended") }

    internal val failedThenEndedLine = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) failed before the link ended""")

    internal val endedLine = Regex("""radar light (DAY mode=SOLID|NIGHT mode=PELOTON) ended with the link""")

    /** A link whose light refused all three tries, waiting for the frame that
     *  shows the radar still streaming. A connection for which [refusesOn]
     *  (counted from 1) returns false accepts every light write. */
    internal suspend fun TestScope.aRefusedSet(
        prefs: Prefs = autoLightPrefs(),
        wallClock: () -> Long = { System.currentTimeMillis() },
        gateway: RadarLinkStateGateway = FakeGateway(),
        clock: () -> Long = { 0L },
        refusesOn: (connection: Int) -> Boolean = { true },
    ): Pair<Link, RadarLinkController> {
        ShadowLog.clear()
        val link = Link()
        val setUp: (BluetoothGatt) -> Unit = { g -> if (refusesOn(link.openCount)) setUpRadarRefusingLightWrites(g) else setUpRadarServices(g) }
        val controller = controller(link, prefs = prefs, gateway = gateway, setUp = setUp, wallClock = wallClock, clock = clock)
        startDriver(link)
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { lightSetLogged(applied = false) })
        return link to controller
    }

    /** A status frame: the radar streaming, with no car for a cue to sound for. */
    internal fun streams(link: Link) = notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, "0100")

    /** Records each post of the tail-light failure notification, as silent or
     *  alerting, with how many failure tones had played before it. The shadow
     *  keeps only the latest post per id, so this is what shows how many posts
     *  a report made and whether its alerting post came before its tone. */
    @Implements(android.app.NotificationManager::class)
    class RecordingNotifications : ShadowNotificationManager() {
        @Implementation
        override fun notify(tag: String?, id: Int, notification: android.app.Notification) {
            if (notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Tail light") {
                val kind = if (notification.group == "silent") "silent" else "alerting"
                val tones = ShadowToneGenerator.getPlayedTones().count { it.type() == ToneGenerator.TONE_PROP_NACK }
                posts += "$kind after $tones tones"
            }
            super.notify(tag, id, notification)
        }

        companion object {
            val posts: MutableList<String> = Collections.synchronizedList(mutableListOf())
        }
    }

    internal fun posts() = RecordingNotifications.posts.toList()

    /** The tail-light failure notification as last posted. */
    internal fun radarLightFail(): android.app.Notification {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        return shadowOf(nm).allNotifications.single {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Tail light"
        }
    }

    /** Tail-light sets that failed, the connect-time ones and the switches, as
     *  logcat records them whether or not a report follows. */
    internal fun failedSetsLogged() = ShadowLog.getLogsForTag("BikeRadar.Radar").count {
        it.msg.startsWith("radar light ") && it.msg.endsWith(" applied=false")
    }

    internal fun radarLightFailNotified(): Boolean {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        return shadowOf(nm).allNotifications.any {
            it.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Tail light"
        }
    }

    internal fun nackTones() = ShadowToneGenerator.getPlayedTones().count { it.type() == ToneGenerator.TONE_PROP_NACK }

    /** Forwards every callback the controller handles, except the [swallow]
     *  write answers on the tail-light characteristic that follow its first
     *  [answerFirst], so each of those writes runs to the queue's op timeout,
     *  and with [swallow2f14] the light-state subscribe's answer. The shadow
     *  answers a write inside the call that submits it, so [ops] lists the
     *  descriptor and tail-light writes in the order they went out, and
     *  [lightAt] when each tail-light write did by [now]. */
    private class SwallowingLightWrites(
        private val inner: BluetoothGattCallback,
        private var swallow: Int,
        private val ops: MutableList<String>,
        private val swallow2f14: Boolean,
        private val lightAt: MutableList<Long>,
        private var answerFirst: Int,
        private val now: () -> Long,
    ) : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = inner.onConnectionStateChange(g, status, newState)
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = inner.onServicesDiscovered(g, status)
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ops += "cccd " + d.characteristic.uuid.toString().substring(4, 8)
            if (swallow2f14 && d.characteristic.uuid == Uuids.SETTINGS_14) return
            inner.onDescriptorWrite(g, d, status)
        }

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) = inner.onCharacteristicRead(g, ch, status)
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) = inner.onCharacteristicRead(g, ch, value, status)
        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION")
            if (ch.uuid == Uuids.SETTINGS_ACK) {
                ops += "light " + ch.value.toHex()
                lightAt += now()
                if (answerFirst > 0) {
                    answerFirst--
                    inner.onCharacteristicWrite(g, ch, status)
                    return
                }
            }
            if (ch.uuid == Uuids.SETTINGS_ACK && swallow > 0) {
                swallow--
                return
            }
            inner.onCharacteristicWrite(g, ch, status)
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = inner.onMtuChanged(g, mtu, status)

        @Deprecated("API < 33 compat")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) = inner.onCharacteristicChanged(g, ch)
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) = inner.onCharacteristicChanged(g, ch, value)
    }

    /** The full radar table on every connection, each of which answers its
     *  first [answeredFirst] tail-light writes, leaves the next
     *  [swallowedWrites] unanswered, and with [swallow2f14] its light-state
     *  subscribe too. */
    internal fun TestScope.slowLightRadar(
        swallowedWrites: Int,
        swallow2f14: Boolean = false,
        with2f12: Boolean = false,
        answeredFirst: Int = 0,
    ): (BluetoothGatt) -> Unit = { g ->
        shadowOf(g).setGattCallback(
            SwallowingLightWrites(shadowOf(g).gattCallback, swallowedWrites, gattOps, swallow2f14, lightWriteAt, answeredFirst) { testScheduler.currentTime },
        )
        setUpRadarServices(g, with2f12)
    }

    /** What every [slowLightRadar] connection wrote, in order. */
    internal val gattOps: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The virtual time of each tail-light write, in order. */
    internal val lightWriteAt: MutableList<Long> = Collections.synchronizedList(mutableListOf())

    internal fun lightWrites() = gattOps.toList().filter { it.startsWith("light ") }

    /** A V2 target frame every 100 ms until cancelled. */
    internal fun TestScope.feedV2(link: Link) = backgroundScope.launch {
        while (isActive) {
            notify(link, Uuids.SVC_RADAR, Uuids.RADAR_V2, v2TargetFrame)
            delay(100)
        }
    }

    /** A radar past its handshake whose auto-mode light set, by default,
     *  takes two op timeouts, and whose light-state subscribe, with
     *  [answer2f14] false, one. */
    internal suspend fun TestScope.slowLightLink(
        swallowedWrites: Int = 2,
        gateway: FakeGateway = FakeGateway(),
        prefs: Prefs = autoLightPrefs(),
        wallClock: () -> Long = { System.currentTimeMillis() },
        answer2f14: Boolean = true,
        with2f12: Boolean = false,
        answeredFirst: Int = 0,
    ): Pair<Link, RadarLinkController> {
        val link = Link()
        val controller = controller(
            link,
            prefs = prefs,
            gateway = gateway,
            setUp = slowLightRadar(swallowedWrites, swallow2f14 = !answer2f14, with2f12 = with2f12, answeredFirst = answeredFirst),
            clock = { 1_000L + testScheduler.currentTime },
            wallClock = wallClock,
        )
        startDriver(link, answer2f14 = { answer2f14 })
        controller.start("TestRadar", mac)
        assertTrue(pumpUntil { link.cb != null })
        bootstrap(link)
        feedHandshakeReplies(link)
        assertTrue("journal=$journal", pumpUntil { journalHas("radar handshake complete") })
        return link to controller
    }

    /** Runs [block] in London on midsummer's day, with manual coordinates and
     *  a wall clock reading 9 s before sunset, so the sunset switch falls due
     *  9 s into the link. */
    internal suspend fun TestScope.nineSecondsBeforeSunset(block: suspend (prefs: Prefs, wallClock: () -> Long) -> Unit) {
        val zone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
        try {
            val p = autoLightPrefs().apply { setManualLocation(51.5074, -0.1278) }
            val sunset = requireNotNull(SunsetCalculator.sunsetEpochMs(java.time.LocalDate.of(2026, 6, 21), 51.5074, -0.1278))
            block(p) { sunset - 9_000L + testScheduler.currentTime }
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    /** Answers the tail-light write in flight, as the radar's write response. */
    internal fun answerTheLightWrite(link: Link) {
        val gatt = requireNotNull(link.gatt)
        val ack = gatt.getService(Uuids.SVC_CONTROL).getCharacteristic(Uuids.SETTINGS_ACK)
        requireNotNull(link.cb).onCharacteristicWrite(gatt, ack, BluetoothGatt.GATT_SUCCESS)
    }

    /** A granted app asks for [mode] and the call returns, with virtual time
     *  advancing for the queue while the binder thread waits. */
    internal fun TestScope.aGrantedAppSetsTheLight(mode: RadarLightMode = RadarLightMode.DAY_FLASH) {
        val binder = Thread { RadarControlBridge.set(mode) }
        binder.start()
        val end = System.nanoTime() + 10_000_000_000L
        while (binder.isAlive && System.nanoTime() < end) {
            testScheduler.advanceTimeBy(10)
            runCurrent()
            Thread.sleep(1)
        }
        assertFalse("the app's request never returned", binder.isAlive)
    }

    /** The rider moves the light from slot 0 to slot 1, and the loop has read it. */
    internal suspend fun TestScope.aPressIsSeen(link: Link) {
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0100ff14") // baseline
        notify(link, Uuids.SVC_CONTROL, Uuids.SETTINGS_14, "0101ff13") // the press
        assertTrue("journal=$journal", pumpUntil(timeoutMs = 1_000) { journalHas("radar light slot changed on the radar: auto-mode holds off") })
    }
}
