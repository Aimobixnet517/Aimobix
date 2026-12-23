package io.aimobix.vpn.data

import android.content.Context
import android.content.SharedPreferences
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.AetherSettings
import io.aimobix.vpn.model.MozillaSettings
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.service.AppLog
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

    private fun readSettings(): AppSettings {
        val rawExcluded = prefs.getStringSet(KEY_EXCLUDED_PACKAGES, emptySet())?.toSet().orEmpty()
        val dns = DnsConfig(
            mode = DnsMode.fromKey(prefs.getString(KEY_DNS_MODE, DnsMode.AUTO.key)),
            presetId = prefs.getString(KEY_DNS_PRESET_ID, DnsConfigHelper.AUTO_ID) ?: DnsConfigHelper.AUTO_ID,
            customDot = prefs.getString(KEY_DNS_CUSTOM_DOT, "").orEmpty(),
            customDoh = prefs.getString(KEY_DNS_CUSTOM_DOH, "").orEmpty(),
            customIpv4Primary = prefs.getString(KEY_DNS_CUSTOM_V4_1, "").orEmpty(),
            customIpv4Secondary = prefs.getString(KEY_DNS_CUSTOM_V4_2, "").orEmpty(),
            customIpv6Primary = prefs.getString(KEY_DNS_CUSTOM_V6_1, "").orEmpty(),
            customIpv6Secondary = prefs.getString(KEY_DNS_CUSTOM_V6_2, "").orEmpty(),
        )
        val proton = ProtonSettings(
            preferOpenVpnExport = prefs.getBoolean(KEY_PRT_PREFER_OVPN, false),
            transportMode = prefs.getString(KEY_PRT_TRANSPORT, "auto") ?: "auto",
            ipMode = prefs.getString(KEY_PRT_IP_MODE, "auto") ?: "auto",
            mtuOverride = prefs.getInt(KEY_PRT_MTU, 0),
            allowLan = prefs.getBoolean(KEY_PRT_ALLOW_LAN, false),
            ipv6Only = prefs.getBoolean(KEY_PRT_IPV6_ONLY, false),
            netShieldLevel = prefs.getInt(KEY_PRT_NETSHIELD, 2).coerceIn(0, 2),
            moderateNat = prefs.getBoolean(KEY_PRT_MODERATE_NAT, true),
            vpnAccelerator = prefs.getBoolean(KEY_PRT_ACCEL, true),
            persistentKeepaliveSec = prefs.getInt(KEY_PRT_KEEPALIVE, 25),
            freeOnly = prefs.getBoolean(KEY_PRT_FREE_ONLY, false),
            hideHighLoad = prefs.getBoolean(KEY_PRT_HIDE_HIGH_LOAD, false),
            openvpnRelay = prefs.getBoolean(KEY_PRT_OVPN_RELAY, true),
        )
        val mozilla = MozillaSettings(
            relayEnabled = prefs.getBoolean(KEY_MOZ_RELAY_ON, false),
            relayUrl = prefs.getString(KEY_MOZ_RELAY_URL, "").orEmpty(),
            relayECH = prefs.getString(KEY_MOZ_RELAY_ECH, "on") ?: "on",
            helloSplit = prefs.getString(KEY_MOZ_HELLO_SPLIT, "auto") ?: "auto",
            dnsPreset = prefs.getString(KEY_MOZ_DNS_PRESET, "auto") ?: "auto",
            dnsCustom = prefs.getString(KEY_MOZ_DNS_CUSTOM, "").orEmpty(),
            transport = prefs.getString(KEY_MOZ_TRANSPORT, "auto") ?: "auto",
            ipVersion = prefs.getString(KEY_MOZ_IPVER, "auto") ?: "auto",
        )
        val aether = AetherSettings(
            protocol = prefs.getString(KEY_AET_PROTOCOL, "auto") ?: "auto",
            scanMode = prefs.getString(KEY_AET_SCAN, "balanced") ?: "balanced",
            ipVersion = prefs.getString(KEY_AET_IPVER, "4") ?: "4",
            noize = prefs.getString(KEY_AET_NOIZE, "off") ?: "off",
            fragment = prefs.getBoolean(KEY_AET_FRAGMENT, true),
            ech = prefs.getBoolean(KEY_AET_ECH, false),
            quickReconnect = prefs.getBoolean(KEY_AET_QUICK, true),
            masqueSni = prefs.getString(KEY_AET_SNI, "").orEmpty(),
            exitLoc = prefs.getString(KEY_AET_EXIT, "").orEmpty(),
            exitMode = prefs.getString(KEY_AET_EXIT_MODE, "warp").orEmpty().ifBlank { "warp" },
            echDomain = prefs.getString(KEY_AET_ECH_DOMAIN, "").orEmpty(),
            echDns = prefs.getString(KEY_AET_ECH_DNS, "").orEmpty(),
        )
        return AppSettings(
            language = AppLanguage.fromCode(prefs.getString(KEY_LANG, AppLanguage.FA.code)),
            smartRouting = prefs.getBoolean(KEY_SMART_ROUTING, true),
            appRoutingMode = AppRoutingMode.fromKey(prefs.getString(KEY_APP_ROUTING_MODE, AppRoutingMode.EXCLUDE_SELECTED.key)),
            excludedPackages = rawExcluded,
            blockAds = prefs.getBoolean(KEY_BLOCK_ADS, false),
            dnsConfig = dns,
            protonSettings = proton,
            mozillaSettings = mozilla,
            aetherSettings = aether,
            autoRefreshIp = prefs.getBoolean(KEY_AUTO_IP, true),
            dailyEngineSync = prefs.getBoolean(KEY_DAILY_SYNC, true),
            // Full auto is the default now; the two historical defaults (and a stored
            // pre-auto choice) migrate to it, deliberate Tor/Proton/Mozilla stays.
            selectedMethodId = when (val stored = prefs.getString(KEY_METHOD_ID, null)) {
                // The full-auto tab was removed (user request, 2026-12-23); its stored
                // selection falls back to the original default. Everything else is kept.
                null, "", "auto" -> "lantern"
                else -> stored
            },
            themeId = prefs.getString(KEY_THEME_ID, "amber") ?: "amber",
            customThemeMono = prefs.getBoolean(KEY_THEME_CUSTOM_MONO, false),
            customThemePrimaryArgb = prefs.getInt(KEY_THEME_CUSTOM_PRIMARY, 0xFFFF6D00.toInt()),
            customThemeSecondaryArgb = prefs.getInt(KEY_THEME_CUSTOM_SECONDARY, 0xFFFFE047.toInt()),
        )
    }

    fun setLanguage(language: AppLanguage) {
        prefs.edit().putString(KEY_LANG, language.code).apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.APP, "Language changed -> ${language.code}")
    }

    fun setSmartRouting(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_ROUTING, enabled).apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.VPN, "Smart routing -> $enabled")
    }

    fun setAppRoutingMode(mode: AppRoutingMode) {
        prefs.edit().putString(KEY_APP_ROUTING_MODE, mode.key).apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.VPN, "Split tunnel mode -> ${mode.key}")
    }

    fun setExcludedPackages(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_EXCLUDED_PACKAGES, packages.toSet()).apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.VPN, "Excluded apps updated -> count=${packages.size}")
    }

    fun setBlockAds(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BLOCK_ADS, enabled).apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.ADBLOCK, "Block ads toggle -> $enabled")
    }

    fun setDnsConfig(dns: DnsConfig) {
        prefs.edit()
            .putString(KEY_DNS_MODE, dns.mode.key)
            .putString(KEY_DNS_PRESET_ID, dns.presetId)
            .putString(KEY_DNS_CUSTOM_DOT, dns.customDot.trim())
            .putString(KEY_DNS_CUSTOM_DOH, dns.customDoh.trim())
            .putString(KEY_DNS_CUSTOM_V4_1, dns.customIpv4Primary.trim())
            .putString(KEY_DNS_CUSTOM_V4_2, dns.customIpv4Secondary.trim())
            .putString(KEY_DNS_CUSTOM_V6_1, dns.customIpv6Primary.trim())
            .putString(KEY_DNS_CUSTOM_V6_2, dns.customIpv6Secondary.trim())
            .apply()
        _settings.value = readSettings()
    }

    fun setProtonSettings(proton: ProtonSettings) {
        prefs.edit()
            .putBoolean(KEY_PRT_PREFER_OVPN, proton.preferOpenVpnExport)
            .putString(KEY_PRT_TRANSPORT, proton.transportMode)
            .putString(KEY_PRT_IP_MODE, proton.ipMode)
            .putInt(KEY_PRT_MTU, proton.mtuOverride)
            .putBoolean(KEY_PRT_ALLOW_LAN, proton.allowLan)
            .putBoolean(KEY_PRT_IPV6_ONLY, proton.ipv6Only)
            .putInt(KEY_PRT_NETSHIELD, proton.netShieldLevel.coerceIn(0, 2))
            .putBoolean(KEY_PRT_MODERATE_NAT, proton.moderateNat)
            .putBoolean(KEY_PRT_ACCEL, proton.vpnAccelerator)
            .putInt(KEY_PRT_KEEPALIVE, proton.persistentKeepaliveSec)
            .putBoolean(KEY_PRT_FREE_ONLY, proton.freeOnly)
            .putBoolean(KEY_PRT_HIDE_HIGH_LOAD, proton.hideHighLoad)
            .putBoolean(KEY_PRT_OVPN_RELAY, proton.openvpnRelay)
            .apply()
        _settings.value = readSettings()
        AppLog.info(
            LogCategory.PROTON,
            "Proton settings updated (transport=${proton.transportMode} ip=${proton.ipMode} mtu=${proton.mtuOverride} lan=${proton.allowLan} v6Only=${proton.ipv6Only} netShield=${proton.netShieldLevel} modNat=${proton.moderateNat} keepalive=${proton.persistentKeepaliveSec}s)"
        )
    }

    fun setAutoRefreshIp(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_IP, enabled).apply()
        _settings.value = readSettings()
    }

    fun setDailyEngineSync(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DAILY_SYNC, enabled).apply()
        _settings.value = readSettings()
    }

    fun setMozillaSettings(moz: MozillaSettings) {
        prefs.edit()
            .putBoolean(KEY_MOZ_RELAY_ON, moz.relayEnabled)
            .putString(KEY_MOZ_RELAY_URL, moz.relayUrl)
            .putString(KEY_MOZ_RELAY_ECH, moz.relayECH)
            .putString(KEY_MOZ_HELLO_SPLIT, moz.helloSplit)
            .putString(KEY_MOZ_DNS_PRESET, moz.dnsPreset)
            .putString(KEY_MOZ_DNS_CUSTOM, moz.dnsCustom)
            .putString(KEY_MOZ_TRANSPORT, moz.transport)
            .putString(KEY_MOZ_IPVER, moz.ipVersion)
            .apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.VPN, "Mozilla settings saved")
    }

    fun setAetherSettings(aether: AetherSettings) {
        prefs.edit()
            .putString(KEY_AET_PROTOCOL, aether.protocol)
            .putString(KEY_AET_SCAN, aether.scanMode)
            .putString(KEY_AET_IPVER, aether.ipVersion)
            .putString(KEY_AET_NOIZE, aether.noize)
            .putBoolean(KEY_AET_FRAGMENT, aether.fragment)
            .putBoolean(KEY_AET_ECH, aether.ech)
            .putBoolean(KEY_AET_QUICK, aether.quickReconnect)
            .putString(KEY_AET_SNI, aether.masqueSni.trim())
            .putString(KEY_AET_EXIT, aether.exitLoc.trim())
            .putString(KEY_AET_EXIT_MODE, aether.exitMode)
            .putString(KEY_AET_ECH_DOMAIN, aether.echDomain.trim())
            .putString(KEY_AET_ECH_DNS, aether.echDns.trim())
            .apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.AETHER, "Aether settings saved (proto=${aether.protocol} scan=${aether.scanMode} noize=${aether.noize} fragment=${aether.fragment})")
    }

    fun setSelectedMethod(methodId: String) {
        prefs.edit().putString(KEY_METHOD_ID, methodId).apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.APP, "Selected method -> $methodId")
    }

    /** Re-reads SharedPreferences into [_settings] so background services never observe stale state. */
    fun reloadFromDisk(): AppSettings = readSettings().also { _settings.value = it }

    fun setTheme(
        themeId: String,
        customMono: Boolean = _settings.value.customThemeMono,
        customPrimaryArgb: Int = _settings.value.customThemePrimaryArgb,
        customSecondaryArgb: Int = _settings.value.customThemeSecondaryArgb,
    ) {
        prefs.edit()
            .putString(KEY_THEME_ID, themeId)
            .putBoolean(KEY_THEME_CUSTOM_MONO, customMono)
            .putInt(KEY_THEME_CUSTOM_PRIMARY, customPrimaryArgb)
            .putInt(KEY_THEME_CUSTOM_SECONDARY, customSecondaryArgb)
            .remove(KEY_PENDING_THEME_ID)
            .remove(KEY_PENDING_THEME_MONO)
            .remove(KEY_PENDING_THEME_PRIMARY)
            .remove(KEY_PENDING_THEME_SECONDARY)
            .apply()
        _settings.value = readSettings()
        AppLog.info(LogCategory.APP, "Theme applied -> $themeId (mono=$customMono)")
    }

    /** Synchronously persists the confirmed theme using commit() right before closing the app. */
    fun setThemeImmediate(
        themeId: String,
        customMono: Boolean = _settings.value.customThemeMono,
        customPrimaryArgb: Int = _settings.value.customThemePrimaryArgb,
        customSecondaryArgb: Int = _settings.value.customThemeSecondaryArgb,
    ) {
        prefs.edit()
            .putString(KEY_THEME_ID, themeId)
            .putBoolean(KEY_THEME_CUSTOM_MONO, customMono)
            .putInt(KEY_THEME_CUSTOM_PRIMARY, customPrimaryArgb)
            .putInt(KEY_THEME_CUSTOM_SECONDARY, customSecondaryArgb)
            .remove(KEY_PENDING_THEME_ID)
            .remove(KEY_PENDING_THEME_MONO)
            .remove(KEY_PENDING_THEME_PRIMARY)
            .remove(KEY_PENDING_THEME_SECONDARY)
            .commit()
        _settings.value = readSettings()
        AppLog.info(LogCategory.APP, "Theme committed synchronously -> $themeId (mono=$customMono)")
    }

    /** Queues a theme choice to take effect ONLY on the next full cold app restart ("بعداً"). */
    fun setPendingTheme(
        themeId: String,
        customMono: Boolean = _settings.value.customThemeMono,
        customPrimaryArgb: Int = _settings.value.customThemePrimaryArgb,
        customSecondaryArgb: Int = _settings.value.customThemeSecondaryArgb,
    ) {
        prefs.edit()
            .putString(KEY_PENDING_THEME_ID, themeId)
            .putBoolean(KEY_PENDING_THEME_MONO, customMono)
            .putInt(KEY_PENDING_THEME_PRIMARY, customPrimaryArgb)
            .putInt(KEY_PENDING_THEME_SECONDARY, customSecondaryArgb)
            .apply()
        AppLog.info(LogCategory.APP, "Theme queued for next full restart -> $themeId (mono=$customMono)")
    }

    /** Promotes any pending theme on cold start; returns true if a queued theme was just activated. */
    fun consumePendingThemeIfAny(): Boolean {
        val pendingId = prefs.getString(KEY_PENDING_THEME_ID, null)?.takeIf { it.isNotBlank() } ?: return false
        val pMono = prefs.getBoolean(KEY_PENDING_THEME_MONO, _settings.value.customThemeMono)
        val p1 = prefs.getInt(KEY_PENDING_THEME_PRIMARY, _settings.value.customThemePrimaryArgb)
        val p2 = prefs.getInt(KEY_PENDING_THEME_SECONDARY, _settings.value.customThemeSecondaryArgb)
        setTheme(pendingId, pMono, p1, p2)
        return true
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
        private const val KEY_APP_ROUTING_MODE = "app_routing_mode"
        private const val KEY_EXCLUDED_PACKAGES = "excluded_packages"
        private const val KEY_BLOCK_ADS = "block_ads"
        private const val KEY_DNS_MODE = "dns_mode"
        private const val KEY_DNS_PRESET_ID = "dns_preset_id"
        private const val KEY_DNS_CUSTOM_DOT = "dns_custom_dot"
        private const val KEY_DNS_CUSTOM_DOH = "dns_custom_doh"
        private const val KEY_DNS_CUSTOM_V4_1 = "dns_custom_v4_1"
        private const val KEY_DNS_CUSTOM_V4_2 = "dns_custom_v4_2"
        private const val KEY_DNS_CUSTOM_V6_1 = "dns_custom_v6_1"
        private const val KEY_DNS_CUSTOM_V6_2 = "dns_custom_v6_2"
        private const val KEY_PRT_PREFER_OVPN = "prt_prefer_ovpn"
        private const val KEY_PRT_TRANSPORT = "prt_transport"
        private const val KEY_PRT_IP_MODE = "prt_ip_mode"
        private const val KEY_PRT_MTU = "prt_mtu_override"
        private const val KEY_PRT_ALLOW_LAN = "prt_allow_lan"
        private const val KEY_PRT_IPV6_ONLY = "prt_ipv6_only"
        private const val KEY_PRT_NETSHIELD = "prt_netshield"
        private const val KEY_PRT_MODERATE_NAT = "prt_moderate_nat"
        private const val KEY_PRT_ACCEL = "prt_accel"
        private const val KEY_PRT_KEEPALIVE = "prt_keepalive"
        private const val KEY_PRT_FREE_ONLY = "prt_free_only"
        private const val KEY_PRT_HIDE_HIGH_LOAD = "prt_hide_high_load"
        private const val KEY_PRT_OVPN_RELAY = "prt_ovpn_relay"
    private const val KEY_MOZ_RELAY_ON = "moz_relay_on"
    private const val KEY_MOZ_RELAY_URL = "moz_relay_url"
    private const val KEY_MOZ_RELAY_ECH = "moz_relay_ech"
    private const val KEY_MOZ_HELLO_SPLIT = "moz_hello_split"
    private const val KEY_MOZ_DNS_PRESET = "moz_dns_preset"
    private const val KEY_MOZ_DNS_CUSTOM = "moz_dns_custom"
    private const val KEY_MOZ_TRANSPORT = "moz_transport"
    private const val KEY_MOZ_IPVER = "moz_ipver"
        private const val KEY_AET_PROTOCOL = "aet_protocol"
        private const val KEY_AET_SCAN = "aet_scan"
        private const val KEY_AET_IPVER = "aet_ipver"
        private const val KEY_AET_NOIZE = "aet_noize"
        private const val KEY_AET_FRAGMENT = "aet_fragment"
        private const val KEY_AET_ECH = "aet_ech"
        private const val KEY_AET_QUICK = "aet_quick"
        private const val KEY_AET_SNI = "aet_sni"
        private const val KEY_AET_EXIT = "aet_exit"
        private const val KEY_AET_EXIT_MODE = "aet_exit_mode"
        private const val KEY_AET_ECH_DOMAIN = "aet_ech_domain"
        private const val KEY_AET_ECH_DNS = "aet_ech_dns"
        private const val KEY_AUTO_IP = "auto_ip"
        private const val KEY_DAILY_SYNC = "daily_sync"
        private const val KEY_METHOD_ID = "selected_method"
        private const val KEY_THEME_ID = "theme_id"
        private const val KEY_THEME_CUSTOM_MONO = "theme_custom_mono"
        private const val KEY_THEME_CUSTOM_PRIMARY = "theme_custom_primary"
        private const val KEY_THEME_CUSTOM_SECONDARY = "theme_custom_secondary"
        private const val KEY_PENDING_THEME_ID = "pending_theme_id"
        private const val KEY_PENDING_THEME_MONO = "pending_theme_mono"
        private const val KEY_PENDING_THEME_PRIMARY = "pending_theme_primary"
        private const val KEY_PENDING_THEME_SECONDARY = "pending_theme_secondary"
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
