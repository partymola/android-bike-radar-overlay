// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import es.jjrh.bikeradar.BuildConfig
import es.jjrh.bikeradar.testutil.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Modifier

/**
 * Verifies [HaCredentials]' backup-transferable storage contract: values
 * round-trip through app-private SharedPreferences (deliberately unencrypted
 * so an Android backup restores usable credentials on a new phone - see the
 * class KDoc), `isConfigured` tracks save/clear, and an older build's
 * encrypted values are removed.
 */
@RunWith(RobolectricTestRunner::class)
class HaCredentialsTest {

    private val app: Application = ApplicationProvider.getApplicationContext()

    private fun rawPrefs() = app.applicationContext.getSharedPreferences(
        "ha_credentials_v2",
        Context.MODE_PRIVATE,
    )

    @Test
    fun isConfiguredFalseOnFreshInstall() {
        assertFalse(HaCredentials(app).isConfigured())
    }

    @Test
    fun saveRoundTripsAcrossInstances() {
        val creds = HaCredentials(app)
        creds.save("https://h.example", "tok-123")
        assertTrue(creds.isConfigured())
        // New instance simulates app restart.
        val reread = HaCredentials(app)
        assertEquals("https://h.example", reread.baseUrl)
        assertEquals("tok-123", reread.token)
    }

    @Test
    fun storedValuesAreBackupTransferable() {
        // The whole point of the storage format: what SharedPreferences
        // holds IS the value, so a platform backup restores working
        // credentials on a new phone. A regression that reintroduced a
        // device-bound cipher would restore undecryptable blobs.
        val creds = HaCredentials(app)
        creds.save("https://h.example", "tok-123")
        assertEquals("https://h.example", rawPrefs().getString("ha_base_url_v3", null))
        assertEquals("tok-123", rawPrefs().getString("ha_token_v3", null))
    }

    @Test
    fun clearMakesIsConfiguredFalse() {
        val creds = HaCredentials(app)
        creds.save("https://h.example", "tok-123")
        creds.clear()
        assertFalse(creds.isConfigured())
        assertEquals("", creds.baseUrl)
        assertEquals("", creds.token)
    }

    @Test
    fun changeListenerFiresOnSaveFromAnotherInstance() {
        // The service registers a listener and rebuilds its HaClient when
        // credentials change; Settings writes through a DIFFERENT
        // HaCredentials instance over the same prefs file, so the listener
        // must fire across instances. The listener reference is held by the
        // test for the registration's lifetime (SharedPreferences holds
        // listeners weakly).
        val serviceSide = HaCredentials(app)
        var fired = 0
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> fired++ }
        serviceSide.registerOnChangeListener(listener)
        HaCredentials(app).save("https://new.example", "tok-new")
        assertTrue("listener must fire on save", fired > 0)
        val before = fired
        serviceSide.unregisterOnChangeListener(listener)
        HaCredentials(app).clear()
        assertEquals("listener must not fire after unregister", before, fired)
    }

    @Test
    fun savingTheSameValuesAgainTellsNoListener() {
        // The service announces every device again when it is told, and
        // Settings saves on every press, edited or not.
        val creds = HaCredentials(app)
        creds.save("https://h.example", "tok-123")
        var fired = 0
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> fired++ }
        creds.registerOnChangeListener(listener)
        HaCredentials(app).save("https://h.example", "tok-123")
        assertEquals(0, fired)
        HaCredentials(app).save("https://h.example", "tok-456")
        assertEquals("the control: one changed value", 1, fired)
        creds.unregisterOnChangeListener(listener)
    }

    @Test
    fun anOlderBuildsEncryptedValuesAreRemovedAndTheStoredOnesKept() {
        rawPrefs().edit()
            .putString("ha_base_url_v3", "https://current.example")
            .putString("ha_token_v3", "tok-current")
            .putString("ha_base_url", "old-encrypted-url")
            .putString("ha_token", "old-encrypted-token")
            .apply()

        HaCredentials(app)

        assertEquals(
            mapOf("ha_base_url_v3" to "https://current.example", "ha_token_v3" to "tok-current"),
            rawPrefs().all,
        )
    }

    @Test
    fun noBuildCarriesHomeAssistantCredentials() {
        // Credentials come only from the rider. A build-time copy would sit in
        // every APK of that build type and its build output, and anything
        // written back from it would undo a rider's clear. Allow-lists, so a
        // value under any name fails: reflection sees the debug variant the
        // suite runs, and the build file's code covers every other build type.
        val fields = BuildConfig::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .toSet()
        assertEquals(
            "BuildConfig may carry only these fields",
            setOf("DEBUG", "APPLICATION_ID", "BUILD_TYPE", "VERSION_CODE", "VERSION_NAME", "GIT_COMMIT", "GIT_DIRTY"),
            fields,
        )

        val code = RepoFiles.moduleBuildFile().readLines()
            .map { it.substringBefore(" //") }
            .filterNot {
                val t = it.trim()
                t.startsWith("//") || t.startsWith("/*") || t.startsWith("*/") || t.startsWith("* ") || t == "*"
            }
            .joinToString("\n")
        val declared = Regex("""buildConfigField\(\s*"[^"]*",\s*"([^"]+)"""").findAll(code)
            .map { it.groupValues[1] }
            .toSet()
        assertEquals("the build may declare only these BuildConfig fields", setOf("GIT_COMMIT", "GIT_DIRTY"), declared)
        for (word in listOf("resValue", "manifestPlaceholders", "buildConfigFields", "gradleLocalProperties", "local.properties")) {
            assertFalse("the build may not use $word", code.contains(word))
        }
    }
}
