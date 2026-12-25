// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * BootReceiver.onReceive starts the service only when every gate passes, and
 * survives Android refusing that start. The receiver runs after a phone
 * reboot, an APK update and, from Android 15, as a force-stopped app's process
 * starts: moments that everyday use of the app rarely reaches.
 */
@RunWith(RobolectricTestRunner::class)
class BootReceiverTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val receiver = BootReceiver()

    @Test
    fun ignoresUnrelatedAction() {
        receiver.onReceive(app, Intent("some.other.action"))
        assertNull(shadowOf(app).peekNextStartedService())
    }

    @Test
    fun bootCompletedDoesNotStartServiceWhenFirstRunIncomplete() {
        Prefs(app).firstRunComplete = false
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app).peekNextStartedService())
    }

    @Test
    fun bootCompletedDoesNotStartServiceWhenServiceDisabled() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = false
        }
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app).peekNextStartedService())
    }

    @Test
    fun bootCompletedDoesNotStartServiceWhenPermissionsMissing() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
        }
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowOf(app).peekNextStartedService())
    }

    @Test
    fun bootCompletedStartsServiceWithoutNotifications() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
        )
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(BikeRadarService::class.java.name, shadowOf(app).peekNextStartedService()?.component?.className)
    }

    @Test
    fun bootCompletedStartsServiceWhenAllGatesPass() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        val started = shadowOf(app).peekNextStartedService()
        assertEquals(BikeRadarService::class.java.name, started?.component?.className)
    }

    @Test
    fun packageReplacedStartsServiceWhenAllGatesPass() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        receiver.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        val started = shadowOf(app).peekNextStartedService()
        assertEquals(BikeRadarService::class.java.name, started?.component?.className)
    }

    /** Every gate passed, and a start that throws [thrown]. */
    private inner class ThrowingStartContext(private val thrown: RuntimeException) : ContextWrapper(app) {
        var asked = 0

        init {
            Prefs(app).apply {
                firstRunComplete = true
                serviceEnabled = true
            }
            shadowOf(app).grantPermissions(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT,
            )
        }

        override fun startForegroundService(service: Intent): ComponentName? {
            asked++
            throw thrown
        }
    }

    @Test
    fun aRefusedStartDoesNotCrashTheAppBeingOpened() {
        val ctx = ThrowingStartContext(ForegroundServiceStartNotAllowedException("startForegroundService() not allowed"))
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, ctx.asked)
    }

    @Test
    fun anyOtherFailureToStartStillPropagates() {
        val ctx = ThrowingStartContext(SecurityException("not a refusal"))
        assertThrows(SecurityException::class.java) { receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED)) }
    }
}
