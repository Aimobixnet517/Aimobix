package io.aimobix.vpn.engine

/**
 * Pure policy & tuning constants for Aimobix's Lantern tunnel engine.
 * Distilled from real-world Android TUN + Go/sing-box proxy behavior:
 *  - Auto MTU respects physical link MTU minus encapsulation headroom (preventing PMTU
 *    blackholes on cellular networks that cause half-loaded pages & stalls).
 *  - Physical DNS resolvers are filtered to avoid link-local IPv6 zone-ID issues and
 *    prevent Go from falling back to 127.0.0.1:53 (blackhole on Android).
 *  - Tighter watchdog & DNS timeouts keep reconnects snappy across voice calls & drops.
 */
object SpeedConfigProfile {
    const val OPTIMAL_LOCAL_MTU = 1420
    const val CELLULAR_SAFE_MTU = 1380
    const val MIN_VALID_MTU = 1280
    const val MAX_VALID_MTU = 1500
    const val ENCAP_HEADROOM_V4 = 60
    const val ENCAP_HEADROOM_V6 = 80
    const val DEFAULT_ENGINE_CLIENT_VERSION = "11.0.0"

    const val CONNECT_TIMEOUT_MS = 95_000L
    const val CONFIG_WAIT_TIMEOUT_MS = 45_000L
    const val CONFIG_POLL_INTERVAL_MS = 1_000L
    const val UPGRADE_SETTLE_MS = 250L
    const val DATA_DIR_NAME = ".lantern"
    const val LOGS_DIR_NAME = "logs"
    const val PREFS_NAME = "aimobix_engine_runtime"
    const val KEY_LAST_RESET_UPDATE_TIME = "last_reset_apk_update_time"

    const val HEALTH_CHECK_INTERVAL_MS = 12_000L
    const val HEALTH_PROBE_TIMEOUT_MS = 4_000
    const val HEALTH_FAILURE_THRESHOLD = 2
    const val NETWORK_RESET_COOLDOWN_MS = 1_600L
    const val TUNNEL_RESTART_COOLDOWN_MS = 15_000L
    const val CONFIG_REFRESH_COOLDOWN_MS = 60_000L
    const val DNS_QUERY_TIMEOUT_MS = 4_500L

    val FALLBACK_DNS: List<String> = listOf("1.1.1.1", "8.8.8.8")
    val PROBE_HOSTS: List<String> = listOf("www.cloudflare.com", "1.1.1.1")
    const val HTTP_PROBE_URL = "https://www.gstatic.com/generate_204"
    const val HTTP_PROBE_FALLBACK_URL = "https://cp.cloudflare.com/generate_204"

    /**
     * Sanitizes OS-reported DNS addresses for a Go/sing-box runtime.
     * Drops blanks, loopback, and zone-scoped IPv6 link-local addresses (`fe80::...%wlan0`)
     * that fail to dial cleanly from Go without interface zone plumbing.
     */
    fun sanitizeDnsServers(raw: List<String>): List<String> {
        val cleaned = LinkedHashSet<String>()
        for (entry in raw) {
            val addr = entry.trim()
            if (addr.isEmpty()) continue
            if (addr.startsWith("127.") || addr == "::1") continue
            if (addr.contains('%')) continue
            if (addr.lowercase().startsWith("fe80:")) continue
            cleaned.add(addr)
        }
        return if (cleaned.isEmpty()) FALLBACK_DNS else cleaned.toList()
    }

    /** Backwards-compatible wrapper preferring safe auto MTU when unset. */
    fun resolveTunMtu(requested: Int): Int =
        if (requested >= MIN_VALID_MTU) requested else OPTIMAL_LOCAL_MTU

    /**
     * Truly automatic MTU calculation using actual underlying physical link MTU,
     * transport type (cellular vs Wi-Fi/Ethernet), IPv6 overhead, and core request.
     * Prevents PMTU blackholing on mobile carriers (MCI/Irancell/Rightel) where oversized
     * 1500-byte packets cause pages to load partially or stall mid-transfer.
     */
    fun resolveAutoMtu(
        requestedMtu: Int,
        physicalLinkMtu: Int,
        isCellular: Boolean,
        hasIpv6: Boolean,
    ): Int {
        val headroom = if (hasIpv6) ENCAP_HEADROOM_V6 else ENCAP_HEADROOM_V4
        val linkDerived = when {
            physicalLinkMtu in MIN_VALID_MTU..MAX_VALID_MTU -> (physicalLinkMtu - headroom).coerceIn(MIN_VALID_MTU, MAX_VALID_MTU)
            physicalLinkMtu > MAX_VALID_MTU -> OPTIMAL_LOCAL_MTU
            isCellular -> CELLULAR_SAFE_MTU
            else -> OPTIMAL_LOCAL_MTU
        }
        val cappedByCarrier = if (isCellular) linkDerived.coerceAtMost(CELLULAR_SAFE_MTU + 20) else linkDerived
        val candidate = if (requestedMtu in MIN_VALID_MTU..MAX_VALID_MTU) {
            minOf(requestedMtu, cappedByCarrier)
        } else {
            cappedByCarrier
        }
        return candidate.coerceIn(MIN_VALID_MTU, MAX_VALID_MTU)
    }

    /**
     * Maps device locale + timezone to Radiance's `opts.locale`.
     * When the device timezone is Asia/Tehran and the UI language is non-IR (e.g. en_US),
     * report `fa_IR` so Radiance selects its Iran DNS pool (1.1.1.1 no-SNI -> AliDNS ->
     * staggered Cloudflare edges) instead of SNI-blocked defaults.
     */
    fun resolveEngineLocale(language: String?, country: String?, timeZoneId: String?): String {
        val lang = language?.trim().orEmpty()
        val ctry = country?.trim().orEmpty()
        if (timeZoneId?.trim().equals("Asia/Tehran", ignoreCase = true) && !ctry.equals("IR", ignoreCase = true)) {
            return "fa_IR"
        }
        return when {
            lang.isNotEmpty() && ctry.isNotEmpty() -> "${lang}_${ctry}"
            lang.isNotEmpty() -> lang
            else -> "en_US"
        }
    }

    /** True only once after an APK upgrade (never on fresh initial install). */
    fun needsUpgradeReset(
        firstInstallTime: Long,
        lastUpdateTime: Long,
        storedLastResetTime: Long,
    ): Boolean {
        if (lastUpdateTime <= firstInstallTime) return false
        return lastUpdateTime != storedLastResetTime
    }

    /**
     * Normalizes the bundled Lantern core release tag (e.g. "v11.0.1-beta.4" -> "11.0.1-beta.4")
     * for Radiance's `opts.appVersion` / `X-Lantern-App-Version`.
     */
    fun resolveEngineClientVersion(rawTag: String?): String {
        val cleaned = rawTag?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        val semverMatch = Regex("^\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?$").matches(cleaned)
        return if (semverMatch) cleaned else DEFAULT_ENGINE_CLIENT_VERSION
    }
}
