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
     * Chain modes keep the plain listener on [SOCKS_PORT] (the WARP exit) and serve the
     * chosen exit on their own second listener — the port hev-socks5-tunnel must dial:
     * `--tor-bind` defaults to 1820, `--psiphon-bind` to 1821 (see the engine's cli).
     */
    const val TOR_SOCKS_PORT = 1820
    const val PSIPHON_SOCKS_PORT = 1821

    /** The listener that carries the exit the user actually asked for. */
    fun socksPort(exitMode: String): Int = when (exitMode) {
        "psiphon" -> PSIPHON_SOCKS_PORT
        "tor" -> TOR_SOCKS_PORT
        else -> SOCKS_PORT
    }

    /**
     * Main-bind candidates in order: the standard port first, then neighbours.
     * A previous engine (or any app) may still hold 1819 — Android gives no
     * port→pid map, so the start path probes each candidate and binds the first
     * free one instead of failing every rung with "Address already in use".
     */
    val FALLBACK_PORTS = listOf(SOCKS_PORT, 1829, 1839, 1849, 1859)

    /** Chain-listener candidates for [TOR_SOCKS_PORT] / [PSIPHON_SOCKS_PORT], same idea. */
    val FALLBACK_CHAIN_PORTS = mapOf(
        "tor" to listOf(TOR_SOCKS_PORT, 1830, 1840, 1850),
        "psiphon" to listOf(PSIPHON_SOCKS_PORT, 1831, 1841, 1851),
    )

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
     * The ladder for these settings, tuned for the exit the user chose:
     *  - a WARP exit pinned to a real country wants `gool` first — its NAT64 hop is the
     *    one transport whose exit follows `--exit-loc` instead of staying anycast;
     *  - a Psiphon/Tor chain pays both hops' warm-up, so the UDP-only classic WireGuard
     *    rung (the weakest on Iranian mobile networks) is dropped to keep the ladder short.
     */
    fun ladder(settings: AetherSettings): List<List<String>> {
        val base = ladder(settings.protocol)
        if (base.size <= 1) return base
        val country = settings.exitLoc.trim()
        if (settings.exitMode == "warp" && country.matches(CC_REGEX)) {
            val gool = base.firstOrNull { "--gool" in it } ?: return base
            return listOf(gool) + base.filterNot { it === gool }
        }
        if (settings.exitMode != "warp") {
            val kept = base.filterNot { "--wg" in it }
            if (kept.isNotEmpty()) return kept
        }
        return base
    }

    /**
     * Full argv for one attempt. [dns] is plain IP resolvers only — the engine's
     * `--dns` accepts `ip` / `ip:port` entries and nothing else.
     * [scanOverride] replaces the saved scan mode for this attempt: the automatic
     * ladder runs its rungs on a fast `turbo` pass and keeps the user's own (deeper)
     * scan for the last rung, exactly as the Aether app's Smart Auto does.
     */
    fun build(
        settings: AetherSettings,
        protocol: List<String>,
        dns: List<String> = emptyList(),
        scanOverride: String? = null,
        bindPort: Int = SOCKS_PORT,
        chainPort: Int? = null,
    ): List<String> {
        val args = mutableListOf("--bind", "$SOCKS_HOST:$bindPort")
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
        if (settings.ech) {
            args += listOf("--ech", "auto")
            // A named domain pins the key to that site instead of asking the resolver.
            settings.echDomain.trim().takeIf { it.isNotEmpty() }?.let { args += listOf("--ech-domain", it) }
            // The resolver that answers with the key: the engine's udp://1.1.1.1
            // default is blocked on Iranian networks, which made every ECH connect
            // die pre-tunnel ("no key, neither goes ahead") until this was settable.
            settings.echDns.trim().takeIf { it.isNotEmpty() }?.let { args += listOf("--ech-dns", it) }
        }
        settings.masqueSni.trim().takeIf { it.isNotEmpty() }?.let { args += listOf("--masque-sni", it) }
        val country = settings.exitLoc.trim()
        when (settings.exitMode) {
            // The chain's own region filter: Psiphon treats it as a hard egress filter,
            // Tor's exit is held to it through the engine's --exit-loc policy.
            "psiphon" -> {
                args += "--psiphon"
                chainPort?.let { args += listOf("--psiphon-bind", "$SOCKS_HOST:$it") }
                country.takeIf { it.isNotEmpty() }?.let { args += listOf("--psiphon-region", it) }
            }
            "tor" -> {
                args += "--tor"
                chainPort?.let { args += listOf("--tor-bind", "$SOCKS_HOST:$it") }
                country.takeIf { it.isNotEmpty() }?.let { args += listOf("--exit-loc", it) }
            }
            else -> country.takeIf { it.isNotEmpty() }?.let { args += listOf("--exit-loc", it) }
        }
        dns.map { it.trim() }.filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }?.let { args += listOf("--dns", it.joinToString(",")) }
        return args
    }

    private val CC_REGEX = Regex("""^[A-Z]{2}$""")
}
