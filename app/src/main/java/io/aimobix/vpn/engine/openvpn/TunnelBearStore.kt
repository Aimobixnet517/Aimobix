package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.content.SharedPreferences
import io.aimobix.vpn.security.SecureVault
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Non-secret account row exposed to account-management UI. */
data class TunnelBearAccountSummary(
    val id: String,
    val email: String,
)

private data class StoredTunnelBearAccount(
    val id: String,
    val email: String,
    val encryptedPassword: String,
)

/**
 * Persistent storage for TunnelBear accounts, the selected country tag, and
 * downloaded self-contained profiles. Each saved account's email/password
 * bundle is encrypted locally; the password is also encrypted as a field.
 */
class TunnelBearStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("tunnelbear", Context.MODE_PRIVATE)
    private val profileDir =
        appContext.filesDir.resolve("tunnelbear").apply { mkdirs() }
    private val pinnedTunnelBearCaPem: String? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        runCatching {
            appContext.assets.open(TUNNELBEAR_CA_ASSET).bufferedReader(Charsets.US_ASCII).use { it.readText() }
        }.getOrNull()
    }

    // ------------------------------------------------------------- accounts

    /** Ordered account list for display; secrets are never returned here. */
    fun accounts(): List<TunnelBearAccountSummary> = synchronized(prefs) {
        readAccountsLocked().map { TunnelBearAccountSummary(it.id, it.email) }
    }

    fun activeAccountId(): String = synchronized(prefs) {
        val accounts = readAccountsLocked()
        val saved = prefs.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
        val active = accounts.firstOrNull { it.id == saved }?.id
            ?: accounts.firstOrNull()?.id.orEmpty()
        if (active != saved) prefs.edit().putString(KEY_ACTIVE_ACCOUNT_ID, active).apply()
        active
    }

    fun selectAccount(id: String): Boolean = synchronized(prefs) {
        val exists = readAccountsLocked().any { it.id == id }
        if (exists) prefs.edit().putString(KEY_ACTIVE_ACCOUNT_ID, id).apply()
        exists
    }

    /** Add/update by email and make that account active. No network validation is performed. */
    fun saveCredentials(email: String, password: String): TunnelBearAccountSummary {
        val cleanEmail = email.trim()
        require(cleanEmail.isNotBlank() && password.isNotBlank()) { "Email and password are required." }
        return synchronized(prefs) {
            val accounts = readAccountsLocked().toMutableList()
            val existingIndex = accounts.indexOfFirst { it.email.equals(cleanEmail, ignoreCase = true) }
            val id = if (existingIndex >= 0) accounts[existingIndex].id else UUID.randomUUID().toString()
            val saved = StoredTunnelBearAccount(
                id = id,
                email = cleanEmail,
                encryptedPassword = SecureVault.encrypt(password),
            )
            if (existingIndex >= 0) accounts[existingIndex] = saved else accounts += saved
            writeAccountsLocked(accounts, id)
            TunnelBearAccountSummary(id, cleanEmail)
        }
    }

    /** Remove one local account. Profiles remain cached because the public bundle is shared. */
    fun removeAccount(id: String): List<TunnelBearAccountSummary> = synchronized(prefs) {
        val accounts = readAccountsLocked().filterNot { it.id == id }
        val oldActive = prefs.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
        val nextActive = if (oldActive == id) accounts.firstOrNull()?.id.orEmpty() else oldActive
        writeAccountsLocked(accounts, nextActive)
        accounts.map { TunnelBearAccountSummary(it.id, it.email) }
    }

    /** Active account credentials for the OpenVPN connection attempt. */
    fun credentials(): Pair<String, String>? = synchronized(prefs) {
        val accounts = readAccountsLocked()
        val activeId = prefs.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
        val account = accounts.firstOrNull { it.id == activeId } ?: accounts.firstOrNull()
            ?: return@synchronized null
        val password = SecureVault.decrypt(account.encryptedPassword)
        if (account.email.isBlank() || password.isBlank()) null else account.email to password
    }

    fun hasCredentials(): Boolean = credentials() != null

    fun savedEmail(): String = synchronized(prefs) {
        val accounts = readAccountsLocked()
        val activeId = prefs.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
        accounts.firstOrNull { it.id == activeId }?.email
            ?: accounts.firstOrNull()?.email.orEmpty()
    }

    fun clearCredentials() {
        synchronized(prefs) {
            writeAccountsLocked(emptyList(), "")
            prefs.edit().remove(KEY_EMAIL).remove(KEY_PASSWORD).apply()
        }
    }

    private fun readAccountsLocked(): List<StoredTunnelBearAccount> {
        val encoded = prefs.getString(KEY_ACCOUNTS, "").orEmpty()
        if (encoded.isNotBlank()) {
            val decoded = SecureVault.decrypt(encoded)
            if (decoded.isBlank()) return emptyList()
            val parsed = runCatching {
                val array = JSONArray(decoded)
                buildList {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val id = item.optString("id").orEmpty()
                        val email = item.optString("email").orEmpty()
                        val password = item.optString("password").orEmpty()
                        if (id.isNotBlank() && email.isNotBlank() && password.isNotBlank()) {
                            add(StoredTunnelBearAccount(id, email, password))
                        }
                    }
                }
            }.getOrNull()
            if (parsed != null) return parsed
            return emptyList()
        }

        // One-time migration from the single-account preferences used by older builds.
        val legacyEmail = prefs.getString(KEY_EMAIL, "").orEmpty().trim()
        val legacyPasswordValue = prefs.getString(KEY_PASSWORD, "").orEmpty()
        val legacyPassword = SecureVault.decrypt(legacyPasswordValue)
        if (legacyEmail.isBlank() || legacyPassword.isBlank()) return emptyList()
        val account = StoredTunnelBearAccount(
            id = UUID.randomUUID().toString(),
            email = legacyEmail,
            encryptedPassword = SecureVault.encrypt(legacyPassword),
        )
        writeAccountsLocked(listOf(account), account.id)
        prefs.edit().remove(KEY_EMAIL).remove(KEY_PASSWORD).apply()
        return listOf(account)
    }

    private fun writeAccountsLocked(accounts: List<StoredTunnelBearAccount>, activeId: String) {
        val array = JSONArray()
        accounts.forEach { account ->
            array.put(
                JSONObject()
                    .put("id", account.id)
                    .put("email", account.email)
                    .put("password", account.encryptedPassword),
            )
        }
        prefs.edit()
            .putString(KEY_ACCOUNTS, SecureVault.encrypt(array.toString()))
            .putString(KEY_ACTIVE_ACCOUNT_ID, activeId)
            .apply()
    }

    // ------------------------------------------------------------- selection

    fun selectedTag(): String = prefs.getString(KEY_TAG, "").orEmpty()

    fun selectTag(tag: String) {
        prefs.edit().putString(KEY_TAG, tag).apply()
    }

    // ------------------------------------------------------------- profiles

    /** Saves self-contained profiles to app-private storage; replaces any previous set. */
    fun saveProfiles(profiles: List<TunnelBearProfile>) {
        val normalizedProfiles = profiles.map(::upgradeKnownTunnelBearCa)
        profileDir.listFiles()?.forEach { it.delete() }
        for (profile in normalizedProfiles) {
            runCatching {
                profileDir.resolve("${profile.tag}.ovpn").writeText(profile.content, Charsets.UTF_8)
            }
        }
        prefs.edit()
            .putString(
                KEY_PROFILE_META,
                normalizedProfiles.joinToString("\n") { "${it.tag}\t${it.country}" },
            )
            .putInt(KEY_PROFILE_CACHE_VERSION, PROFILE_CACHE_VERSION)
            .putLong(KEY_DOWNLOADED_AT, System.currentTimeMillis())
            .apply()
    }

    fun downloadedAtMs(): Long = prefs.getLong(KEY_DOWNLOADED_AT, 0L)

    fun profiles(): List<TunnelBearProfile> {
        // Before archive paths were preserved, a macOS resource-fork companion could
        // overwrite the real CA while saving an apparently valid profile. Never reuse
        // those pre-fix cache files; refreshServerConfigs/start will fetch a clean bundle.
        if (prefs.getInt(KEY_PROFILE_CACHE_VERSION, 0) < PROFILE_CACHE_VERSION) return emptyList()
        val meta = prefs.getString(KEY_PROFILE_META, "").orEmpty()
        if (meta.isBlank()) return emptyList()
        return meta.lines().mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size != 2) return@mapNotNull null
            val file = profileDir.resolve("${parts[0]}.ovpn")
            if (!file.exists()) return@mapNotNull null
            runCatching {
                val content = TunnelBearProfileParser.normalizeForOpenVpn3(file.readText(Charsets.UTF_8))
                val cached = TunnelBearProfile(tag = parts[0], country = parts[1], content = content)
                val upgraded = upgradeKnownTunnelBearCa(cached)
                if (upgraded.content != content) {
                    // Migrate already-downloaded bundles offline; don't reset the bundle's age.
                    runCatching { file.writeText(upgraded.content, Charsets.UTF_8) }
                }
                upgraded
            }.getOrNull()
                // Old builds persisted macOS AppleDouble junk ("._TunnelBear X.ovpn");
                // never serve those profiles again — they crash the OpenVPN3 core.
                ?.takeIf { TunnelBearProfileParser.isValidProfileContent(it.content) }
        }
    }

    private fun upgradeKnownTunnelBearCa(profile: TunnelBearProfile): TunnelBearProfile =
        pinnedTunnelBearCaPem?.let { pem ->
            TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(profile, pem)
        } ?: profile

    fun profileFor(tag: String): TunnelBearProfile? = profiles().firstOrNull { it.tag == tag }

    fun hasProfiles(): Boolean = profiles().isNotEmpty()

    companion object {
        private const val TUNNELBEAR_CA_ASSET = "openvpn/tunnelbear-server-ca.crt"
        private const val KEY_EMAIL = "email"
        private const val KEY_PASSWORD = "password"
        private const val KEY_ACCOUNTS = "accounts_v2"
        private const val KEY_ACTIVE_ACCOUNT_ID = "active_account_id"
        private const val KEY_TAG = "selected_tag"
        private const val KEY_PROFILE_META = "profile_meta"
        private const val KEY_PROFILE_CACHE_VERSION = "profile_cache_version"
        private const val PROFILE_CACHE_VERSION = 1
        private const val KEY_DOWNLOADED_AT = "downloaded_at"
    }
}
