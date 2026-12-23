package io.aimobix.vpn.model

enum class AppScreen {
    HOME,
    SETTINGS,
}

enum class AppLanguage(val code: String) {
    FA("fa"),
    EN("en"),
    ;

    val isRtl: Boolean get() = this == FA

    companion object {
        fun fromCode(code: String?): AppLanguage =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: FA
    }
}

enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR,
}

enum class ServerProbeStatus {
    UNTESTED,
    TESTING,
    ONLINE_FAST,
    ONLINE_SLOW,
    FAILED,
}

/**
 * Engine-agnostic server/config item so Lantern, Proton VPN, and any future method
 * plug straight into the same liquid-glass Configs tab and live latency tester.
 */
data class ServerConfigItem(
    val tag: String,
    val type: String = "",
    val country: String = "",
    val countryCode: String = "",
    val city: String = "",
    val serverHost: String = "",
    val serverPort: Int = 0,
    val delayMs: Int = 0,
    val consecutiveFailures: Int = 0,
    val isSelected: Boolean = false,
    val isAuto: Boolean = false,
    val isTesting: Boolean = false,
    val isLantern: Boolean = true,
    val loadPercent: Int = -1,
    val tier: Int = -1,
    val protocolBadge: String = "",
    val protocolKind: String = "",
    val logicalId: String = "",
    val serverName: String = "",
    val isConnectableInApp: Boolean = true,
    val canExportOvpn: Boolean = false,
) {
    val status: ServerProbeStatus
        get() = when {
            isTesting && delayMs <= 0 -> ServerProbeStatus.TESTING
            consecutiveFailures > 0 -> ServerProbeStatus.FAILED
            delayMs in 1..450 -> ServerProbeStatus.ONLINE_FAST
            delayMs > 450 -> ServerProbeStatus.ONLINE_SLOW
            isTesting -> ServerProbeStatus.TESTING
            else -> ServerProbeStatus.UNTESTED
        }
}

/**
 * Grouped location representation matching official Lantern (`available_servers.dart`):
 * one clean row per city/country backed by all underlying endpoints so nothing is dropped.
 */
data class ServerLocationGroup(
    val key: String,
    val country: String,
    val countryCode: String,
    val city: String,
    val bestServer: ServerConfigItem,
    val servers: List<ServerConfigItem>,
    val isLanternGroup: Boolean = true,
) {
    val isSelected: Boolean get() = servers.any { it.isSelected }
    val status: ServerProbeStatus get() = bestServer.status
    val bestDelayMs: Int get() = bestServer.delayMs
}

data class VpnRuntimeState(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val activeMethodId: String = "lantern",
    val connectedAtEpochMs: Long? = null,
    val serverLocation: String = "",
    val statusDetail: String = "",
    val activeConfigTag: String = "",
    val errorMessage: String? = null,
    val coreBundled: Boolean = false,
    val supportsServerConfigs: Boolean = true,
    val lastAutoMtu: Int = 0,
    val lastPingMs: Long = 0L,
) {
    val isActiveOrTransitioning: Boolean
        get() = phase == ConnectionPhase.CONNECTING ||
            phase == ConnectionPhase.CONNECTED ||
            phase == ConnectionPhase.DISCONNECTING
}

data class VpnMethodDescriptor(
    val id: String,
    val nameFa: String,
    val nameEn: String,
    val engineTag: String,
    val supportsConfigs: Boolean = false,
    val supportsMethodSettings: Boolean = true,
    val supportsAuthWebView: Boolean = false,
    val isAvailable: Boolean = true,
    val isComingSoon: Boolean = false,
) {
    /** Strictly returns ONLY the method name in the active language (no mixed scripts or extras). */
    fun localizedName(language: AppLanguage): String =
        if (language == AppLanguage.FA) nameFa else nameEn
}

data class IpInfo(
    val ip: String = "",
    val countryCode: String = "",
    val countryName: String = "",
    val city: String = "",
    // Dual-stack public endpoints (each resolved over its OWN address family
    // so both rows are real, independently verified addresses).
    val ipV4: String = "",
    val ipV6: String = "",
    val v4CountryCode: String = "",
    val v6CountryCode: String = "",
    val v4CountryName: String = "",
    val v6CountryName: String = "",
    val latencyMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
)

data class EngineManifest(
    val engineId: String = "lantern",
    val displayName: String = "Lantern",
    val upstreamRepo: String = "getlantern/lantern",
    val upstreamCommit: String = "",
    val upstreamCommitDate: String = "",
    val upstreamReleaseTag: String = "",
    val updatedAt: String = "",
    val latestReleaseUrl: String = "",
    val checksumSha256: String = "",
    val lastCheckedEpochMs: Long = 0L,
    val checksumVerified: Boolean = false,
    val hasNewerCommit: Boolean = false,
    val lastCheckError: String? = null,
)

enum class AppRoutingMode(val key: String) {
    ALL_APPS("all"),
    EXCLUDE_SELECTED("exclude"),
    ;

    companion object {
        fun fromKey(key: String?): AppRoutingMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: EXCLUDE_SELECTED
    }
}

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val isIranian: Boolean,
)

enum class DnsMode(val key: String) {
    AUTO("auto"),
    DOT("dot"),
    DOH("doh"),
    IPV4("ipv4"),
    IPV6("ipv6"),
    ;

    companion object {
        fun fromKey(key: String?): DnsMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: AUTO
    }
}

data class DnsPreset(
    val id: String,
    val mode: DnsMode,
    val labelEn: String,
    val labelFa: String,
    val primary: String,
    val secondary: String = "",
)

data class DnsConfig(
    val mode: DnsMode = DnsMode.AUTO,
    val presetId: String = "auto",
    val customDot: String = "",
    val customDoh: String = "",
    val customIpv4Primary: String = "",
    val customIpv4Secondary: String = "",
    val customIpv6Primary: String = "",
    val customIpv6Secondary: String = "",
)

data class DnsTestResult(
    val targetId: String,
    val isTesting: Boolean = false,
    val ok: Boolean = false,
    val latencyMs: Long = 0L,
    val resolvedIp: String = "",
    val error: String? = null,
)

data class AdBlockStatus(
    val enabled: Boolean = false,
    val isUpdating: Boolean = false,
    val totalDomains: Int = 0,
    val activeSources: Int = 0,
    val totalSources: Int = 5,
    val blockedHits: Long = 0L,
    val lastUpdatedEpochMs: Long = 0L,
    val lastError: String? = null,
    val isBaselineOnly: Boolean = true,
)

/** Method-specific settings for Proton VPN (WireGuard/Stealth plus in-app OpenVPN UDP/TCP). */
data class ProtonSettings(
    val preferOpenVpnExport: Boolean = false,
    val transportMode: String = "auto", // "auto" | "stealth" | "udp"
    val ipMode: String = "auto",        // "auto" (IPv6 first) | "ipv6" | "ipv4"
    val mtuOverride: Int = 0,           // 0 = Auto (LinkProperties / 464XLAT), else 1280/1340/1420
    val allowLan: Boolean = false,      // Exclude RFC1918 LAN ranges while keeping 10.2.0.1/32
    val ipv6Only: Boolean = false,      // Filter server list to nodes that advertise EntryIPv6
    val netShieldLevel: Int = 2,        // 0=off, 1=malware, 2=ads+trackers+malware (sent in WG cert Features & .ovpn)
    val moderateNat: Boolean = true,    // Sent in WG cert Features (randomized-nat) & .ovpn (+nr)
    val vpnAccelerator: Boolean = true, // Kept for compatibility; hidden from UI unless server-side toggled
    val persistentKeepaliveSec: Int = 25, // 0=off, 15, 25, 30
    val freeOnly: Boolean = false,
    val hideHighLoad: Boolean = false,
    /** OpenVPN connects through the local split-relay (direct TCP, uncuttable opening bytes). */
    val openvpnRelay: Boolean = true,
)

/**
 * Mozilla method settings, persisted locally and pushed to the bundled core's
 * `network.*` config (PUT /api/settings) on connect and on change — the same
 * fields the core's own dashboard exposes ("If Mozilla is blocked" + "TLS
 * fragmentation"). Nothing here is cosmetic.
 */
data class MozillaSettings(
    /** Route control-plane requests (FxA, server list) through a personal relay. */
    val relayEnabled: Boolean = false,
    /** https:// relay URL that takes the target in its `url` parameter. */
    val relayUrl: String = "",
    /** ECH for the relay's own name: "on" | "require" | "off". */
    val relayECH: String = "on",
    /** TLS ClientHello splitting: "auto" | "off" | "first-byte" | "sni" | "record". */
    val helloSplit: String = "auto",
    /** Core DNS preset: "auto" (global AdBlock policy decides) | "adguard" | "custom". */
    val dnsPreset: String = "auto",
    /** Resolver used when dnsPreset == "custom" (https:// DoH, tls:// DoT, or IP). */
    val dnsCustom: String = "",
    /** Transport to Mozilla: "auto" | "h1" | "h2" | "h3" (QUIC). */
    val transport: String = "auto",
    /** IP strategy: "auto" | "dual" | "ipv6_first" | "ipv4" | "ipv6". */
    val ipVersion: String = "auto",
)

/**
 * Aether method settings (engine flags). Every option maps 1:1 onto the engine's own
 * CLI, so what the sheet shows is what the process actually runs.
 */
data class AetherSettings(
    /** "auto" walks masque → masque(h2) → wireguard → gool until one tunnel serves. */
    val protocol: String = "auto",
    /** turbo | balanced | thorough | verified | ironclad. */
    val scanMode: String = "balanced",
    /** 4 | 6 | dual. */
    val ipVersion: String = "4",
    /** off | light | firewall | balanced | gfw | aggressive. */
    val noize: String = "off",
    /** TLS ClientHello fragmentation — the option that matters most on Iranian ISPs. */
    val fragment: Boolean = true,
    /** Encrypted Client Hello on MASQUE/WARP handshakes. */
    val ech: Boolean = false,
    /** Re-use the last working gateway instead of rescanning on every connect. */
    val quickReconnect: Boolean = true,
    /** MASQUE server names (comma list); blank = the engine's own list. */
    val masqueSni: String = "",
    /** Exit-country filter ("DE,SE" or "!IR"); blank = any exit. */
    val exitLoc: String = "",
    /** Which transport carries the exit: warp (engine direct), psiphon or tor. */
    val exitMode: String = "warp",
    /**
     * ECH key source when [ech] is on: blank = `--ech auto` (ask the resolver),
     * otherwise the domain named with `--ech-domain`.
     */
    val echDomain: String = "",
    /**
     * Resolver `--ech auto` asks for the key (`--ech-dns`): blank = the engine's
     * udp://1.1.1.1 default, which Iranian networks usually block — the presets
     * ship reachable DoH endpoints for that reason.
     */
    val echDns: String = "",
)

/**
 * Shared global policy injected into Lantern, Proton VPN, AND every future VPN method so
 * AdBlock, DNS, Split Tunnel app routing, and Auto MTU work uniformly with zero drift.
 */
data class GlobalVpnPolicy(
    val smartRouting: Boolean = true,
    val appRoutingMode: AppRoutingMode = AppRoutingMode.EXCLUDE_SELECTED,
    val excludedPackages: Set<String> = emptySet(),
    val blockAds: Boolean = false,
    val dnsConfig: DnsConfig = DnsConfig(),
    val protonSettings: ProtonSettings = ProtonSettings(),
    val mozillaSettings: MozillaSettings = MozillaSettings(),
    val aetherSettings: AetherSettings = AetherSettings(),
) {
    /** Effective excluded packages for VpnService.Builder. */
    fun effectiveExcludedPackages(selfPackage: String): Set<String> {
        val merged = LinkedHashSet<String>()
        if (appRoutingMode == AppRoutingMode.EXCLUDE_SELECTED) {
            merged.addAll(excludedPackages)
        }
        merged.remove(selfPackage)
        return merged
    }
}

enum class LogLevel {
    INFO,
    WARN,
    ERROR,
}

enum class LogCategory(val tag: String) {
    APP("APP"),
    VPN("VPN"),
    NET("NET"),
    CALL("CALL"),
    SPEED("SPEED"),
    SERVER("SRV"),
    DNS("DNS"),
    ADBLOCK("ADS"),
    MTU("MTU"),
    CORE("CORE"),
    PROTON("PRT"),
    MOZILLA("MZA"),
    AETHER("AET"),
}

data class LogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val category: LogCategory,
    val message: String,
    val rawTimestamp: String? = null,
)

data class AppSettings(
    val language: AppLanguage = AppLanguage.FA,
    val smartRouting: Boolean = true,
    val appRoutingMode: AppRoutingMode = AppRoutingMode.EXCLUDE_SELECTED,
    val excludedPackages: Set<String> = emptySet(),
    val blockAds: Boolean = false,
    val dnsConfig: DnsConfig = DnsConfig(),
    val protonSettings: ProtonSettings = ProtonSettings(),
    val mozillaSettings: MozillaSettings = MozillaSettings(),
    val aetherSettings: AetherSettings = AetherSettings(),
    val autoRefreshIp: Boolean = true,
    val dailyEngineSync: Boolean = true,
    val selectedMethodId: String = "lantern",
    val themeId: String = "amber",
    val customThemeMono: Boolean = false,
    val customThemePrimaryArgb: Int = 0xFFFF6D00.toInt(),
    val customThemeSecondaryArgb: Int = 0xFFFFE047.toInt(),
) {
    fun toPolicy(): GlobalVpnPolicy = GlobalVpnPolicy(
        smartRouting = smartRouting,
        appRoutingMode = appRoutingMode,
        excludedPackages = excludedPackages,
        blockAds = blockAds,
        dnsConfig = dnsConfig,
        protonSettings = protonSettings,
        mozillaSettings = mozillaSettings,
        aetherSettings = aetherSettings,
    )
}
