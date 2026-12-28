// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.data

import android.content.Context
import android.content.SharedPreferences
import es.jjrh.bikeradar.HaHealthBus

/**
 * Stores the Home Assistant base URL and long-lived bearer token at rest.
 *
 * Values live in the app's private SharedPreferences, readable by no other
 * app, and are deliberately included in Android's device backup and
 * phone-to-phone transfer so the rider's setup moves to a new phone without
 * re-entering the token. Backups are encrypted by the platform with a key
 * derived from the lockscreen secret, so the cloud copy is not readable by
 * the backup provider.
 *
 * Do not encrypt them with an Android Keystore key: it can never leave the
 * device, so a backup would restore values the new phone cannot read
 * (`HaCredentialsTest.storedValuesAreBackupTransferable`).
 *
 * Threat model: the app sandbox is the at-rest boundary. An attacker with code
 * execution as the app user can read the values, and could use a Keystore key
 * that needs no unlock too. A backup carries usable credentials, by explicit
 * choice, under the platform's end-to-end backup encryption.
 */
class HaCredentials(context: Context) {

    private val prefs = Prefs(context)

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    init {
        // Encrypted values from an older build. Nothing reads them, and the
        // Privacy screen says a clear leaves no stored credentials.
        sp.edit().remove("ha_base_url").remove("ha_token").apply()
    }

    val baseUrl: String
        get() = sp.getString(KEY_BASE_URL_V3, "") ?: ""

    val token: String
        get() = sp.getString(KEY_TOKEN_V3, "") ?: ""

    fun isConfigured(): Boolean = baseUrl.isNotBlank() && token.isNotBlank()

    /**
     * Store the rider's credentials, and forget what the old ones proved.
     *
     * The reset lives HERE, not at the four call sites, because a caller that
     * forgets it leaves the status surfaces asserting an outcome the current
     * credentials never earned: fix a mistyped host and the row keeps reading
     * UNREACHABLE, break a working one and it keeps reading READY, in both
     * cases until something happens to publish.
     *
     * Only on an actual change. Re-saving the same values - which the
     * Settings screen does whenever the rider presses save without editing -
     * is not new information about them, and wiping a good verdict for it
     * would put the row back to "nothing observed yet" for no reason.
     *
     * The last eBike lock state heard has not reached the new values either,
     * and with no service running to hear of them the next start sends it
     * (`EBikeLockServiceTest.credentialsSavedWithNoServiceRunningGetTheLockAtTheNextStart`).
     * Marked before they are stored: a running service sends as it hears of
     * them, and its own mark that the state landed must stand
     * (`HaCredentialsResetTest`).
     *
     * @return whether the values changed, for a caller keeping its own verdict
     *   on the old ones.
     */
    fun save(url: String, token: String): Boolean {
        val changed = url != baseUrl || token != this.token
        if (changed) prefs.ebikeLockDelivered = false
        sp.edit()
            .putString(KEY_BASE_URL_V3, url)
            .putString(KEY_TOKEN_V3, token)
            .apply()
        if (changed) HaHealthBus.reset()
        return changed
    }

    /** Remove the rider's stored credentials. */
    fun clear() {
        HaHealthBus.reset()
        sp.edit()
            .remove(KEY_BASE_URL_V3)
            .remove(KEY_TOKEN_V3)
            .apply()
    }

    /** Notify [listener] when the stored credentials change (any writer:
     *  Settings, onboarding, clear). Lets the service rebuild its
     *  long-lived HaClient mid-session instead of publishing with stale
     *  credentials until restart. SharedPreferences holds listeners
     *  weakly - the caller must keep a strong reference and pair this
     *  with [unregisterOnChangeListener]. */
    fun registerOnChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterOnChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sp.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private companion object {
        const val FILE = "ha_credentials_v2"
        const val KEY_BASE_URL_V3 = "ha_base_url_v3"
        const val KEY_TOKEN_V3 = "ha_token_v3"
    }
}
