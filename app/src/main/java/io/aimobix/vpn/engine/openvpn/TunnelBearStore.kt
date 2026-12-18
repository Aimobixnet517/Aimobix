package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.content.SharedPreferences
import io.aimobix.vpn.security.SecureVault

/**
 * Persistent storage for the TunnelBear method: credentials (encrypted at rest
 * through [SecureVault]), the selected country tag, and the downloaded
 * self-contained profiles cached in app-private storage (excluded from backup).
 */
class TunnelBearStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("tunnelbear", Context.MODE_PRIVATE)
    private val profileDir =
        context.applicationContext.filesDir.resolve("tunnelbear").apply { mkdirs() }

    // ------------------------------------------------------------- credentials

    fun hasCredentials(): Boolean =
        !prefs.getString(KEY_EMAIL, "").isNullOrBlank() && !prefs.getString(KEY_PASSWORD, "").isNullOrBlank()

    fun credentials(): Pair<String, String>? {
        val email = prefs.getString(KEY_EMAIL, "").orEmpty()
        val stored = prefs.getString(KEY_PASSWORD, "").orEmpty()
        if (email.isBlank() || stored.isBlank()) return null
        val password = runCatching {
            if (SecureVault.isEncrypted(stored)) SecureVault.decrypt(stored) else stored
        }.getOrDefault("")
        if (password.isBlank()) return null
        return email to password
    }

    fun saveCredentials(email: String, password: String) {
        prefs.edit()
            .putString(KEY_EMAIL, email.trim())
            .putString(KEY_PASSWORD, SecureVault.encrypt(password))
            .apply()
    }

    fun clearCredentials() {
        prefs.edit().remove(KEY_EMAIL).remove(KEY_PASSWORD).apply()
    }

    fun savedEmail(): String = prefs.getString(KEY_EMAIL, "").orEmpty()

    // ------------------------------------------------------------- selection

    fun selectedTag(): String = prefs.getString(KEY_TAG, "").orEmpty()

    fun selectTag(tag: String) {
        prefs.edit().putString(KEY_TAG, tag).apply()
    }

    // ------------------------------------------------------------- profiles

    /** Saves self-contained profiles to app-private storage; replaces any previous set. */
    fun saveProfiles(profiles: List<TunnelBearProfile>) {
        profileDir.listFiles()?.forEach { it.delete() }
        for (profile in profiles) {
            runCatching {
                profileDir.resolve("${profile.tag}.ovpn").writeText(profile.content, Charsets.UTF_8)
            }
        }
        prefs.edit()
            .putString(
                KEY_PROFILE_META,
                profiles.joinToString("\n") { "${it.tag}\t${it.country}" },
            )
            .putLong(KEY_DOWNLOADED_AT, System.currentTimeMillis())
            .apply()
    }

    fun downloadedAtMs(): Long = prefs.getLong(KEY_DOWNLOADED_AT, 0L)

    fun profiles(): List<TunnelBearProfile> {
        val meta = prefs.getString(KEY_PROFILE_META, "").orEmpty()
        if (meta.isBlank()) return emptyList()
        return meta.lines().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 2) return@mapNotNull null
            val file = profileDir.resolve("${parts[0]}.ovpn")
            if (!file.exists()) return@mapNotNull null
            runCatching {
                val content = TunnelBearProfileParser.normalizeForOpenVpn3(file.readText(Charsets.UTF_8))
                TunnelBearProfile(tag = parts[0], country = parts[1], content = content)
            }.getOrNull()
                // Old builds persisted macOS AppleDouble junk ("._TunnelBear X.ovpn");
                // never serve those profiles again — they crash the OpenVPN3 core.
                ?.takeIf { TunnelBearProfileParser.isValidProfileContent(it.content) }
        }
    }

    fun profileFor(tag: String): TunnelBearProfile? = profiles().firstOrNull { it.tag == tag }

    fun hasProfiles(): Boolean = profiles().isNotEmpty()

    companion object {
        private const val KEY_EMAIL = "email"
        private const val KEY_PASSWORD = "password"
        private const val KEY_TAG = "selected_tag"
        private const val KEY_PROFILE_META = "profile_meta"
        private const val KEY_DOWNLOADED_AT = "downloaded_at"
    }
}
