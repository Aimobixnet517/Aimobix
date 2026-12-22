package io.aimobix.vpn.engine.aether

import io.aimobix.vpn.model.AetherSettings

/**
 * Pure argument builder for the Aether engine process. Kept free of Android types so the
 * exact argv handed to `libaether.so` is unit-testable: what these functions return is
 * what the engine runs, and the engine validates every flag itself.
 */
object AetherArgs {

    /** Local SOCKS5 listener the engine serves and hev-socks5-tunnel dials. */
    const val SOCKS_HOST = "127.0.0.1"
    const val SOCKS_PORT = 1819

    /**
     * One argv per attempt, in order. `auto` walks a ladder until a tunnel actually
     * serves: MASQUE over HTTP/3 first (fastest on a clean path), then MASQUE over
     * HTTP/2 (TCP — what gets through when the ISP throttles or cuts UDP), then
     * classic WireGuard, then gool. A pinned protocol runs exactly one attempt.
     */
    fun ladder(protocol: String): List<List<String>> = when (protocol) {
        "masque" -> listOf(listOf("--masque"))
        "wg" -> listOf(listOf("--wg"))
        "gool" -> listOf(listOf("--gool"))
        "mim" -> listOf(listOf("--mim"))
        else -> listOf(
            listOf("--masque"),
            listOf("--masque", "--h2"),
            listOf("--wg"),
            listOf("--gool"),
        )
    }

    /** Human label for one attempt's argv (used in logs and the location row). */
    fun label(protocol: List<String>): String = when {
        "--gool" in protocol -> "gool"
        "--wg" in protocol -> "wg"
        "--mim" in protocol -> "mim"
        "--h2" in protocol -> "masque·h2"
        "--masque" in protocol -> "masque"
        else -> "aether"
    }

    /**
     * Full argv for one attempt. [dns] is plain IP resolvers only — the engine's
     * `--dns` accepts `ip` / `ip:port` entries and nothing else.
     * [scanOverride] replaces the saved scan mode for this attempt: the automatic
     * ladder runs its rungs on a fast `turbo` pass and keeps the user's own (deeper)
     * scan for the last rung, exactly as the Aether app's Smart Auto does.
     */
    fun build(settings: AetherSettings, protocol: List<String>, dns: List<String> = emptyList(), scanOverride: String? = null): List<String> {
        val args = mutableListOf("--bind", "$SOCKS_HOST:$SOCKS_PORT")
        args += protocol
        val scan = scanOverride ?: settings.scanMode
        args += when (scan) {
            "turbo", "thorough", "verified", "ironclad" -> "--$scan"
            else -> "--balanced"
        }
        args += when (settings.ipVersion) {
            "6" -> "-6"
            "dual" -> "--dual"
            else -> "-4"
        }
        args += if (settings.quickReconnect) "--quick-reconnect" else "--no-quick-reconnect"
        if (settings.noize != "off") args += listOf("--noize", settings.noize)
        if (settings.fragment) args += "--fragment"
        if (settings.ech) args += listOf("--ech", "auto")
        settings.masqueSni.trim().takeIf { it.isNotEmpty() }?.let { args += listOf("--masque-sni", it) }
        settings.exitLoc.trim().takeIf { it.isNotEmpty() }?.let { args += listOf("--exit-loc", it) }
        dns.map { it.trim() }.filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }?.let { args += listOf("--dns", it.joinToString(",")) }
        return args
    }
}
