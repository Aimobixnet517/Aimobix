package io.aimobix.vpn.engine

/**
 * Pure policy & tuning constants for Aimobix's Lantern tunnel engine.
 * Distilled from real-world Android TUN + Go/sing-box proxy behavior:
 *  - Userspace-terminated TUN never puts raw inner IP frames onto the carrier wire,
 *    so a full 1500-byte local buffer maximizes throughput with minimal syscall overhead.
 *  - Physical DNS resolvers are filtered to avoid link-local IPv6 zone-ID issues and
 *    prevent Go from falling back to 127.0.0.1:53 (blackhole on Android).
 *  - Warm config caches stay intact across restarts; only stale tunnel state resets once
 *    after an APK upgrade.
 */
object SpeedConfigProfile {
    const val OPTIMAL_LOCAL_MTU = 1500
    const val MIN_VALID_MTU = 1280
    const val DEFAULT_ENGINE_CLIENT_VERSION = "11.0.0"
    // Cold first-run config fetches via kindling/domain-fronting on censored networks can exceed 45s.
    const val CONNECT_TIMEOUT_MS = 95_000L
    const val CONFIG_WAIT_TIMEOUT_MS = 45_000L
    const val CONFIG_POLL_INTERVAL_MS = 1_000L
    const val UPGRADE_SETTLE_MS = 250L
    const val DATA_DIR_NAME = ".lantern"
    const val LOGS_DIR_NAME = "logs"
    const val PREFS_NAME = "aimobix_engine_runtime"
    const val KEY_LAST_RESET_UPDATE_TIME = "last_reset_apk_update_time"

    const val HEALTH_CHECK_INTERVAL_MS = 20_000L
    const val HEALTH_PROBE_TIMEOUT_MS = 4_500
    const val HEALTH_FAILURE_THRESHOLD = 2
    const val NETWORK_RESET_COOLDOWN_MS = 1_800L
    const val TUNNEL_RESTART_COOLDOWN_MS = 22_000L
    const val CONFIG_REFRESH_COOLDOWN_MS = 90_000L
    const val DNS_QUERY_TIMEOUT_MS = 8_000L

    val FALLBACK_DNS: List<String> = listOf("1.1.1.1", "8.8.8.8")
    val PROBE_HOSTS: List<String> = listOf("www.cloudflare.com", "1.1.1.1")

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

    /**
     * Preserves upstream Lantern's requested TUN MTU (matching official LanternVpnService)
     * whenever it meets IPv6's minimum (1280), falling back to 1500 only if unset/too small.
     */
    fun resolveTunMtu(requested: Int): Int =
        if (requested >= MIN_VALID_MTU) requested else OPTIMAL_LOCAL_MTU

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
     * Rejects empty or non-semver strings so `/v1/config-new` never rejects client factors.
     */
    fun resolveEngineClientVersion(rawTag: String?): String {
        val cleaned = rawTag?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        val semverMatch = Regex("^\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?$").matches(cleaned)
        return if (semverMatch) cleaned else DEFAULT_ENGINE_CLIENT_VERSION
    }
}
