package io.aimobix.vpn.engine.tor

import android.content.Context

/** Local-only configuration. Refreshing bridge defaults requires explicit user action. */
internal object TorSettingsStore {
    const val PREFS = "aimobix_tor_v1"
    const val AUTO = "auto"
    const val DIRECT = "direct"
    const val CUSTOM = "custom"
    val modes = listOf(AUTO, DIRECT, "obfs4", "snowflake", "meek", "dnstt", "webtunnel", CUSTOM)

    data class Settings(
        val mode: String,
        val bridgeLines: String,
        val exitCountry: String = "",
        val stableIp: Boolean = true,
    )

    fun load(context: Context): Settings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString("mode", AUTO).orEmpty()
        return Settings(stored.takeIf { it in modes } ?: AUTO, prefs.getString("bridges", "").orEmpty(),
            prefs.getString("exit_country", "").orEmpty().takeIf { it.isEmpty() || it in java.util.Locale.getISOCountries() }.orEmpty(),
            prefs.getBoolean("stable_ip", true))
    }

    /** The bridge the user picked for one transport, used instead of the automatic choice. */
    fun pinned(context: Context, mode: String): TorBridgeLines.Bridge? {
        val line = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("pin_$mode", null) ?: return null
        return runCatching { TorBridgeLines.parse(line).singleOrNull() }.getOrNull()
    }

    fun setPinned(context: Context, mode: String, bridge: TorBridgeLines.Bridge?) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .apply { if (bridge == null) remove("pin_$mode") else putString("pin_$mode", bridge.torrc) }
            .apply()
    }

    /** Reject malformed custom data before saving; no network activity is performed. */
    fun save(context: Context, settings: Settings) {
        require(settings.exitCountry.isEmpty() || settings.exitCountry in java.util.Locale.getISOCountries()) { "Invalid exit country" }
        require(settings.mode in modes) { "Unsupported Tor mode" }
        require(settings.bridgeLines.length <= 100_000) { "Bridge list is too large" }
        if (settings.mode == CUSTOM) require(TorBridgeLines.parse(settings.bridgeLines).isNotEmpty()) { "No valid bridges" }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("mode", settings.mode).putString("bridges", settings.bridgeLines).putString("exit_country", settings.exitCountry).putBoolean("stable_ip", settings.stableIp).apply()
    }
}
