// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import android.app.Application
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.data.AndroidKeyStoreCryptor
import es.jjrh.bikeradar.data.HaCredentials
import es.jjrh.bikeradar.data.Prefs
import es.jjrh.bikeradar.testutil.ComposeTeardownDrain
import es.jjrh.bikeradar.testutil.InMemoryCryptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Smoke tests for [MainActivity.onCreate]. Drives the activity through
 * Robolectric's controller so the synchronous portion of onCreate runs
 * end-to-end against a real merged AndroidManifest, the real Compose
 * setup, and the real navigation graph. Catches synchronous boot
 * failures (manifest activity declaration, NavHost wiring, immediate
 * Compose composition crash on the start destination).
 *
 * Does NOT exercise: post-RESUMED `LaunchedEffect` bodies that wait on
 * delays, lifecycle-aware flow collectors that only emit after RESUMED,
 * or anything past the first Compose recomposition.
 */
@RunWith(RobolectricTestRunner::class)
class MainActivitySmokeTest {

    @get:Rule
    val drain = ComposeTeardownDrain()

    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun installInMemoryCryptor() {
        HaCredentials.cryptorFactory = { InMemoryCryptor() }
    }

    @After
    fun restoreCryptorFactory() {
        HaCredentials.cryptorFactory = { AndroidKeyStoreCryptor() }
    }

    /**
     * The riding-aid notice is in front of every other destination, so a test
     * that leaves it unacknowledged composes THAT rather than the screen it
     * names. Each test below says which side of the gate it is on.
     */
    @Test
    fun onboardingStartFreshInstall() {
        // First-run install past the notice: Prefs otherwise default. The
        // activity must onCreate without throwing AND must not enqueue a
        // foreground-service start (no perms, not past onboarding).
        Prefs(app).safetyNoticeAcknowledged = true
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.create().start().resume()
            assertNull(
                "onboarding state must not start the FGS",
                shadowOf(app).peekNextStartedService(),
            )
        }
    }

    /**
     * Composing an unacknowledged install must not itself acknowledge it. The
     * ROUTE is pinned by `SafetyNoticeGateTest` and by the on-screen
     * assertions in `SafetyNoticeAcknowledgeTest`; this only holds the flag
     * still, which is what a rider's second launch depends on.
     */
    @Test
    fun composingTheNoticeDoesNotAcknowledgeIt() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.create().start().resume()
            assertFalse(Prefs(app).safetyNoticeAcknowledged)
        }
    }

    /**
     * An upgrading rider's first 1.6.0 launch: past onboarding, permissions
     * granted, notice not yet acknowledged. The radar service STILL starts.
     *
     * Deliberate, and worth a test in its own right because the opposite is
     * the tempting reading of a gate: withholding the service until the tap
     * would kill the radar of a rider who opens the app mid-ride, which is
     * exactly when they need it. The notice gates the UI, never the service.
     */
    @Test
    fun theServiceStillStartsWhileTheNoticeIsUp() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.create().start().resume()
            val started = shadowOf(app).peekNextStartedService()
            assertNotNull("the notice must not withhold the radar service", started)
            assertEquals(BikeRadarService::class.java.name, started?.component?.className)
            assertFalse("and it must still be unacknowledged", Prefs(app).safetyNoticeAcknowledged)
        }
    }

    @Test
    fun returningUserStartsServiceWhenAllGatesPass() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
            safetyNoticeAcknowledged = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.create().start().resume()
            val started = shadowOf(app).peekNextStartedService()
            assertNotNull("service should be enqueued when MainActivity resumes", started)
            assertEquals(BikeRadarService::class.java.name, started?.component?.className)
        }
    }

    /** Drives a launch and a later return, the two resumes the start rule runs on. */
    private fun assertNoStartAcrossLaunchAndReturn() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.create().start().resume()
            assertNull("launch", shadowOf(app).peekNextStartedService())
            controller.pause()
            controller.resume()
            assertNull("return", shadowOf(app).peekNextStartedService())
        }
    }

    /** Permissions granted, but onboarding unfinished: MainActivity does not start the service. */
    @Test
    fun aRiderWhoHasNotFinishedSetupDoesNotStartTheService() {
        Prefs(app).apply {
            firstRunComplete = false
            serviceEnabled = true
            safetyNoticeAcknowledged = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertNoStartAcrossLaunchAndReturn()
    }

    /** Permissions granted while the app was away (the system dialog, App
     *  info) start the service when the rider comes back, not at the next
     *  launch or reboot. The notice is left up so the home screen, which also
     *  asks the rule, is not composed: only the activity's resume hook can
     *  pass this. */
    @Test
    fun aPermissionGrantedWhileAwayStartsTheServiceOnReturn() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = true
            safetyNoticeAcknowledged = false
        }
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            controller.create().start().resume()
            assertNull("no permissions, no service", shadowOf(app).peekNextStartedService())

            controller.pause()
            shadowOf(app).grantPermissions(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT,
                android.Manifest.permission.POST_NOTIFICATIONS,
            )
            controller.resume()

            assertEquals(BikeRadarService::class.java.name, shadowOf(app).peekNextStartedService()?.component?.className)
        }
    }

    /** A visible screen is the only time Android allows the location read, so
     *  the resume hook is what saves the area a closed-app ride uses: a fix
     *  that arrives while the app is away is read when the rider comes back.
     *  The notice is left up so only that hook can pass this. */
    @Suppress("DEPRECATION") // ShadowLocationManager has no typed replacement for this seeding call
    @Test
    fun aScreenResumedAfterAFixArrivesSavesTheArea() {
        val slot = java.io.File(app.noBackupFilesDir, LocationCache.FILE_NAME)
        try {
            shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            Prefs(app).radarLightAutoModeEnabled = true
            Robolectric.buildActivity(MainActivity::class.java).use { controller ->
                controller.create().start().resume()
                assertFalse("no fix yet, nothing saved", slot.exists())

                controller.pause()
                val lm = app.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
                shadowOf(lm).setLastKnownLocation(
                    android.location.LocationManager.NETWORK_PROVIDER,
                    android.location.Location(android.location.LocationManager.NETWORK_PROVIDER).apply {
                        latitude = 51.5074
                        longitude = -0.1278
                        time = 1_000L
                    },
                )
                controller.resume()
                assertEquals("515 -1", slot.readText())
            }
        } finally {
            LocationCache.overrideForTest(null, null, 0L)
            slot.delete()
        }
    }

    /** On a phone set to its light theme, the status bar is the app's dark
     *  background with light icons. Android 12 to 14 draw that bar over the
     *  app; later versions ignore its colour. */
    @Suppress("DEPRECATION") // statusBarColor has no replacement on the versions that draw it
    @Test
    @Config(sdk = [31, 34], qualifiers = "notnight")
    fun theStatusBarIsTheAppsDarkBackground() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val window = controller.create().get().window
            assertEquals("ff0b0f14", Integer.toHexString(window.statusBarColor))
            assertFalse(WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars)
        }
    }

    /** "Stop scanning" stays stopped however often the rider opens the app. */
    @Test
    fun returningUserDoesNotStartServiceWhenServiceDisabled() {
        Prefs(app).apply {
            firstRunComplete = true
            serviceEnabled = false
            safetyNoticeAcknowledged = true
        }
        shadowOf(app).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,
            android.Manifest.permission.BLUETOOTH_CONNECT,
            android.Manifest.permission.POST_NOTIFICATIONS,
        )
        assertNoStartAcrossLaunchAndReturn()
    }
}
