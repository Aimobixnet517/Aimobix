package io.aimobix.vpn.data

import android.content.Context
import android.content.SharedPreferences
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight, local-only preference store (no cloud backup, no tracking SDKs).
 */
class PreferencesStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun readSettings(): AppSettings = AppSettings(
        language = AppLanguage.fromCode(prefs.getString(KEY_LANG, AppLanguage.FA.code)),
        smartRouting = prefs.getBoolean(KEY_SMART_ROUTING, true),
        autoRefreshIp = prefs.getBoolean(KEY_AUTO_IP, true),
        dailyEngineSync = prefs.getBoolean(KEY_DAILY_SYNC, true),
        selectedMethodId = prefs.getString(KEY_METHOD_ID, "lantern") ?: "lantern",
    )

    fun setLanguage(language: AppLanguage) {
        prefs.edit().putString(KEY_LANG, language.code).apply()
        _settings.value = readSettings()
    }

    fun setSmartRouting(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_ROUTING, enabled).apply()
        _settings.value = readSettings()
    }

    fun setAutoRefreshIp(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_IP, enabled).apply()
        _settings.value = readSettings()
    }

    fun setDailyEngineSync(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DAILY_SYNC, enabled).apply()
        _settings.value = readSettings()
    }

    fun setSelectedMethod(methodId: String) {
        prefs.edit().putString(KEY_METHOD_ID, methodId).apply()
        _settings.value = readSettings()
    }

    fun saveCachedManifest(json: String, lastCheckedMs: Long, hasNewer: Boolean, verified: Boolean) {
        prefs.edit()
            .putString(KEY_MANIFEST_JSON, json)
            .putLong(KEY_MANIFEST_CHECKED_MS, lastCheckedMs)
            .putBoolean(KEY_MANIFEST_HAS_NEWER, hasNewer)
            .putBoolean(KEY_MANIFEST_VERIFIED, verified)
            .apply()
    }

    fun getCachedManifestJson(): String? = prefs.getString(KEY_MANIFEST_JSON, null)
    fun getLastCheckedMs(): Long = prefs.getLong(KEY_MANIFEST_CHECKED_MS, 0L)
    fun getHasNewerCommit(): Boolean = prefs.getBoolean(KEY_MANIFEST_HAS_NEWER, false)
    fun getManifestVerified(): Boolean = prefs.getBoolean(KEY_MANIFEST_VERIFIED, false)

    fun saveLastIp(ip: String, countryCode: String, countryName: String, city: String) {
        prefs.edit()
            .putString(KEY_LAST_IP, ip)
            .putString(KEY_LAST_CC, countryCode)
            .putString(KEY_LAST_COUNTRY, countryName)
            .putString(KEY_LAST_CITY, city)
            .apply()
    }

    fun getLastIp(): Triple<String, String, String> = Triple(
        prefs.getString(KEY_LAST_IP, "") ?: "",
        prefs.getString(KEY_LAST_CC, "") ?: "",
        prefs.getString(KEY_LAST_COUNTRY, "") ?: "",
    )

    companion object {
        private const val PREFS_NAME = "aimobix_prefs_v1"
        private const val KEY_LANG = "lang"
        private const val KEY_SMART_ROUTING = "smart_routing"
        private const val KEY_AUTO_IP = "auto_ip"
        private const val KEY_DAILY_SYNC = "daily_sync"
        private const val KEY_METHOD_ID = "selected_method"
        private const val KEY_MANIFEST_JSON = "engine_manifest_json"
        private const val KEY_MANIFEST_CHECKED_MS = "engine_manifest_checked_ms"
        private const val KEY_MANIFEST_HAS_NEWER = "engine_manifest_has_newer"
        private const val KEY_MANIFEST_VERIFIED = "engine_manifest_verified"
        private const val KEY_LAST_IP = "last_ip"
        private const val KEY_LAST_CC = "last_cc"
        private const val KEY_LAST_COUNTRY = "last_country"
        private const val KEY_LAST_CITY = "last_city"
    }
}
