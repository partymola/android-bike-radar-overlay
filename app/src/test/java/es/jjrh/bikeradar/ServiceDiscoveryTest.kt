// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt

/** A GATT whose `discoverServices()` does what [mode] says, throwing
 *  [exception] in [Mode.THROWS]. */
@Implements(BluetoothGatt::class)
class ScriptedDiscovery : ShadowBluetoothGatt() {
    enum class Mode { ANSWERED, UNANSWERED, REFUSED, THROWS }

    @Implementation
    override fun discoverServices(): Boolean = when (mode) {
        Mode.ANSWERED -> super.discoverServices()
        Mode.UNANSWERED -> true
        Mode.REFUSED -> false
        Mode.THROWS -> throw exception()
    }

    companion object {
        @Volatile var mode = Mode.ANSWERED

        @Volatile var exception: () -> Exception = { SecurityException("needs BLUETOOTH_CONNECT") }

        fun reset() {
            mode = Mode.ANSWERED
            exception = { SecurityException("needs BLUETOOTH_CONNECT") }
        }
    }
}

/** [ServiceDiscovery]: each request is answered, refused or bounded. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ScriptedDiscovery::class])
class ServiceDiscoveryTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val discovery = ServiceDiscovery()

    @After fun tearDown() = ScriptedDiscovery.reset()

    /** A GATT with one service, whose answers reach [discovery]. */
    @Suppress("DEPRECATION") // 3-arg connectGatt: Robolectric harness setup
    private fun gatt(): BluetoothGatt {
        val device = app.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val g = device.connectGatt(
            app,
            false,
            object : BluetoothGattCallback() {
                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = discovery.finish(status == BluetoothGatt.GATT_SUCCESS)
            },
        )
        shadowOf(g).addDiscoverableService(BluetoothGattService(Uuids.SVC_CONFIG, BluetoothGattService.SERVICE_TYPE_PRIMARY))
        return g
    }

    private fun TestScope.awaiting() = async { discovery.await() }

    @Test fun anAnsweredRequestIsDiscovered() = runTest {
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.DISCOVERED, result.await())
    }

    @Test fun anAnswerBeforeAnyRequestCountsAndALaterRequestLeavesIt() = runTest {
        // As a hand-driven harness answers inside the opener.
        val g = gatt()
        discovery.finish(true)
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.REFUSED
        discovery.request(g)
        assertEquals(ServiceDiscovery.Outcome.DISCOVERED, awaiting().await())
    }

    @Test fun aRequestNotAnsweredEndsAtTheBoundAndNotBefore() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        advanceTimeBy(59_999)
        runCurrent()
        assertFalse("still waiting at 59 999 ms", result.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(result.isCompleted)
        assertEquals(ServiceDiscovery.Outcome.NOT_ANSWERED, result.await())
        assertEquals(60_000L, testScheduler.currentTime)
    }

    @Test fun anAnswerSecondsAfterTheRequestIsDiscovered() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        advanceTimeBy(30_000)
        discovery.finish(true)
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.DISCOVERED, result.await())
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test fun aWaitBeforeAnyRequestHasNoBound() = runTest {
        // An autoConnect link waits for its connection as long as it takes.
        val result = awaiting()
        advanceTimeBy(600_000)
        runCurrent()
        assertFalse(result.isCompleted)
        result.cancel()
    }

    @Test fun aSecondRequestGetsAFreshBound() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        val g = gatt()
        val result = awaiting()
        discovery.request(g)
        runCurrent()
        advanceTimeBy(50_000)
        runCurrent()
        discovery.request(g)
        runCurrent()
        advanceTimeBy(59_999)
        runCurrent()
        assertFalse("the second request's bound runs from 50 000 ms", result.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.NOT_ANSWERED, result.await())
        assertEquals(110_000L, testScheduler.currentTime)
    }

    @Test fun aRequestTheStackRefusesFailsAtOnce() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.REFUSED
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.FAILED, result.await())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun aRequestThatThrowsFailsAtOnce() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.THROWS
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.FAILED, result.await())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun aRequestThatThrowsAnythingElseFailsAtOnceToo() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.THROWS
        ScriptedDiscovery.exception = { IllegalStateException("binder gone") }
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.FAILED, result.await())
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun theLinksEndFailsAWaitingRequest() = runTest {
        ScriptedDiscovery.mode = ScriptedDiscovery.Mode.UNANSWERED
        val result = awaiting()
        discovery.request(gatt())
        runCurrent()
        discovery.finish(false)
        runCurrent()
        assertEquals(ServiceDiscovery.Outcome.FAILED, result.await())
    }
}
