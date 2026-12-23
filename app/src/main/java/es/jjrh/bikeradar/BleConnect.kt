// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Opens a GATT connection pinned to the LE transport.
 *
 * The explicit-transport `connectGatt(context, autoConnect, callback, transport)`
 * overload is flagged deprecated on the current compileSdk, but the app keeps it
 * deliberately: every link here is BLE, and pinning [BluetoothDevice.TRANSPORT_LE]
 * stops the stack from probing BR/EDR on dual-mode peers. Centralised so the
 * deprecation suppression lives in exactly one place, shared by the radar,
 * front camera and eBike links and the battery read.
 *
 * A connect that throws is taken as having opened nothing, and returns null;
 * [onThrew] hears it, so a caller can tell it from a real null
 * (`ConnectGattLeTest`).
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal fun connectGattLe(
    context: Context,
    device: BluetoothDevice,
    autoConnect: Boolean,
    callback: BluetoothGattCallback,
    onThrew: (Throwable) -> Unit,
): BluetoothGatt? = try {
    device.connectGatt(context, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
} catch (e: Exception) {
    onThrew(e)
    null
}

/**
 * Closes a client exactly once, whichever comes first: the close, or the
 * client being known. A close asked for before [attach] closes the client as
 * it is attached, so a link ended before `connectGatt` returned does not leak
 * it (`CloseOnceTest`). The radar, front camera and eBike links and the
 * battery read each close their GATT client through one, from [gattCloser].
 */
internal class CloseOnce<T : Any>(private val closeFn: (T) -> Unit) {
    private var target: T? = null
    private var closed = false

    fun attach(t: T) {
        val closeNow = synchronized(this) {
            target = t
            closed
        }
        if (closeNow) closeFn(t)
    }

    fun close() {
        val t = synchronized(this) {
            if (closed) return
            closed = true
            target
        } ?: return
        closeFn(t)
    }
}

/** Disconnects and closes a client exactly once, even when the link or read
 *  ends before the opener returns it (`aDisconnectBeforeTheOpenerReturnsStillClosesTheGatt`
 *  in `RadarLinkConnectingTest` and the camera and eBike harnesses,
 *  `aLinkThatDropsBeforeConnectGattReturnsStillClosesTheClient`).
 *  A throw from either call goes no further; one from `close()`, which may
 *  leave the client registered, reaches [onCloseThrew], which each user says
 *  (`aCloseThatThrowsIsJournalledByItsClass` in `RadarLinkConnectingTest` and
 *  the camera harness, `aCloseThatThrowsIsLoggedByItsClass` in the eBike
 *  reader's and the battery read's). */
@SuppressLint("MissingPermission")
internal fun gattCloser(onCloseThrew: (Throwable) -> Unit): CloseOnce<BluetoothGatt> = CloseOnce { g ->
    try {
        g.disconnect()
    } catch (_: Throwable) {}
    try {
        g.close()
    } catch (t: Throwable) {
        onCloseThrew(t)
    }
}

/** A throwable's class as a journal line names it: the simple name, or the
 *  full one for a class with none, such as an anonymous one
 *  (`aDisconnectThrowingAnAnonymousClassIsJournalledByItsFullName`). */
internal fun Throwable.className(): String = javaClass.simpleName.ifBlank { javaClass.name }

private const val TAG = "BikeRadar"

/** How long a link waits for the answer to one service-discovery request,
 *  shared by the radar, the front camera and the eBike reader. */
internal const val SERVICES_DISCOVERY_BOUND_MS = 60_000L

/**
 * One connection's service discovery, with a bound on each request.
 *
 * The bound starts when a request goes out, from STATE_CONNECTED or the
 * radar's re-discovery after a cache refresh, so a link opened with
 * autoConnect waits for its connection as long as it takes
 * (`ServiceDiscoveryTest`). A request `discoverServices()` refuses or throws
 * on fails at once. An answer that comes before any request still counts, and
 * the first result stands.
 */
internal class ServiceDiscovery {
    enum class Outcome { DISCOVERED, FAILED, NOT_ANSWERED }

    private sealed interface State

    private object Waiting : State

    /** One request; compared by identity, so each arms a fresh bound. */
    private class Requested : State

    private data class Done(val ok: Boolean) : State

    private val state = MutableStateFlow<State>(Waiting)

    /** Arms a fresh bound, then asks [gatt] to discover. */
    @SuppressLint("MissingPermission")
    fun request(gatt: BluetoothGatt) {
        state.update { if (it is Done) it else Requested() }
        val sent = try {
            gatt.discoverServices()
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices threw ${e.className()}")
            false
        }
        if (!sent) finish(false)
    }

    /** The answer, or the link's end with false. */
    fun finish(ok: Boolean) = state.update { if (it is Done) it else Done(ok) }

    suspend fun await(): Outcome {
        while (true) {
            val s = state.first { it != Waiting }
            if (s is Done) return if (s.ok) Outcome.DISCOVERED else Outcome.FAILED
            withTimeoutOrNull(SERVICES_DISCOVERY_BOUND_MS) { state.first { it !== s } } ?: return Outcome.NOT_ANSWERED
        }
    }
}
