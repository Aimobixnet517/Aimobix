package io.aimobix.vpn.engine.core

/**
 * Pure policy & tuning constants for Aimobix's tunnel engines (Lantern, Proton VPN, future methods).
 * Tuned from real on-device Iranian mobile logs (`ccmni1` dual-stack 4G/5G):
 *  - Calm watchdog prevents tearing down working multiplexed streams during 2-4s latency spikes.
 *  - Auto MTU uses conservative cellular headroom (1340) for reliable mobile throughput.
 */
object SpeedConfigProfile {
    const val OPTIMAL_LOCAL_MTU = 1420
    const val CELLULAR_SAFE_MTU = 1340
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

    // Calmer watchdog thresholds + real TrafficStats activity guard so mobile spikes NEVER trigger false resetNetwork storms!
    const val HEALTH_CHECK_INTERVAL_MS = 25_000L
    const val HEALTH_PROBE_TIMEOUT_MS = 6_500
    const val HEALTH_FAILURE_THRESHOLD = 4
    const val DNS_FAILOVER_COOLDOWN_MS = 90_000L
    const val NETWORK_RESET_COOLDOWN_MS = 18_000L
    const val TUNNEL_RESTART_COOLDOWN_MS = 30_000L
    const val CONFIG_REFRESH_COOLDOWN_MS = 90_000L
    const val DNS_QUERY_TIMEOUT_MS = 2_500L
    const val FAST_STARTUP_RTT_THRESHOLD_MS = 850L
    const val RELATIVE_SWITCH_MIN_GAIN_MS = 250L
    const val PROTON_MOBILE_SAFE_MTU = 1280

    // ── Throughput-aware relay optimization (Vc96) ──────────────────────────────────────
    // Good RTT does NOT imply good speed: a congested free relay can answer pings in 80ms
    // while delivering well under 1Mbps. These thresholds drive real byte probes + the
    // sustained-slow-traffic guardian so Lantern auto-switches to a genuinely faster relay.
    const val THROUGHPUT_PROBE_BYTES = 3_000_000          // connect-time down probe (3MB)
    const val THROUGHPUT_TRIAL_BYTES = 1_500_000          // per-candidate down probe (1.5MB)
    const val UPLOAD_PROBE_BYTES = 768_000                // connect-time up probe (768KB)
    const val THROUGHPUT_PROBE_MAX_MS = 6_000L            // hard cap per probe (slow link = partial read still yields a rate)
    const val MIN_GOOD_DOWN_BPS = 2_500_000L              // 2.5 Mbps down — below this we optimize
    const val MIN_GOOD_UP_BPS = 800_000L                  // 800 kbps up — below this we optimize
    const val SPEED_OPT_MIN_COOLDOWN_MS = 120_000L        // ≥2 min between connect-driven optimizations
    const val SPEED_OPT_GUARDIAN_COOLDOWN_MS = 1_800_000L // ≥30 min between guardian-driven optimizations
    const val SPEED_PROBE_MIN_INTERVAL_MS = 60_000L       // ≥60 s between connect-time throughput probes (reconnect flaps)
    const val SPEED_TRIAL_CANDIDATES = 3                  // top-N latency candidates to trial per optimization
    const val SPEED_TRIAL_EXCELLENT_BPS = 10_000_000L     // stop trialing early at ≥10 Mbps
    // Guardian sampling (observes the USER'S OWN traffic — zero extra bytes):
    // a 25s window with real-but-frustrating traffic counts as one "slow" sample.
    const val SLOW_SAMPLE_MIN_BYTES = 64_000L             // ≥2.6KB/s = actual usage, not idle
    const val SLOW_SAMPLE_MAX_BYTES = 2_500_000L          // ≤100KB/s (≈800kbps) = frustratingly slow
    const val SLOW_SAMPLE_TRIGGER = 8                     // 8 consecutive windows ≈ 3.3 min of slow-but-active

    val FALLBACK_DNS: List<String> = listOf("1.1.1.1", "8.8.8.8")
    val ADGUARD_DNS_IPV4: List<String> = listOf("94.140.14.14", "94.140.15.15")
    val PROBE_HOSTS: List<String> = listOf("www.cloudflare.com", "1.1.1.1")
    const val HTTP_PROBE_URL = "https://www.gstatic.com/generate_204"
    const val HTTP_PROBE_FALLBACK_URL = "https://cp.cloudflare.com/generate_204"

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

    fun resolveTunMtu(requested: Int): Int =
        if (requested >= MIN_VALID_MTU) requested else OPTIMAL_LOCAL_MTU

    /**
     * Truly automatic MTU calculation using physical link MTU, carrier type, and IPv6 overhead.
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
        val cappedByCarrier = if (isCellular) {
            linkDerived.coerceAtMost(CELLULAR_SAFE_MTU)
        } else {
            linkDerived
        }
        val candidate = if (requestedMtu in MIN_VALID_MTU..MAX_VALID_MTU) {
            minOf(requestedMtu, cappedByCarrier)
        } else {
            cappedByCarrier
        }
        return candidate.coerceIn(MIN_VALID_MTU, MAX_VALID_MTU)
    }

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

    fun needsUpgradeReset(
        firstInstallTime: Long,
        lastUpdateTime: Long,
        storedLastResetTime: Long,
    ): Boolean {
        if (lastUpdateTime <= firstInstallTime) return false
        return lastUpdateTime != storedLastResetTime
    }

    fun resolveEngineClientVersion(rawTag: String?): String {
        val cleaned = rawTag?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        val semverMatch = Regex("^\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?$").matches(cleaned)
        return if (semverMatch) cleaned else DEFAULT_ENGINE_CLIENT_VERSION
    }

    /** Converts a 2-letter ISO country code (e.g. "DE", "NL", "US") to a flag emoji (shared across all methods). */
    fun countryFlagEmoji(countryCode: String?): String {
        val code = countryCode?.trim()?.uppercase(java.util.Locale.US).orEmpty()
        if (code.length != 2 || !code[0].isLetter() || !code[1].isLetter()) return "🌐"
        val first = Character.codePointAt(code, 0) - 'A'.code + 0x1F1E6
        val second = Character.codePointAt(code, 1) - 'A'.code + 0x1F1E6
        return String(Character.toChars(first)) + String(Character.toChars(second))
    }
}
