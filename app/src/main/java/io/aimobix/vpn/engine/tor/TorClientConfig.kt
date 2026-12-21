package io.aimobix.vpn.engine.tor

/**
 * Produces only the bridge-related subset of torrc. A running Tor instance, local transport
 * listeners and VPN routing are deliberately not implied by the existence of this config.
 */
internal object TorClientConfig {
    /**
     * Reject unavailable PT listeners instead of silently falling back to a direct connection.
     * [bridgeLines] must contain complete validated bridge lines, not arbitrary torrc directives.
     */
    fun bridgeConfig(bridgeLines: String, transportPorts: Map<String, Int>): List<String> {
        val bridges = TorBridgeLines.parse(bridgeLines)
        require(bridges.isNotEmpty()) { "No usable bridges" }
        val transports = bridges.mapNotNull { it.transport }.toSortedSet()
        val plugins = transports.map { name ->
            val port = transportPorts[name]
            require(port != null && port in 1..65535) { "Transport $name is not running" }
            "ClientTransportPlugin $name socks5 127.0.0.1:$port"
        }
        return listOf("UseBridges 1") + plugins + bridges.map { it.torrc }
    }

    /** Only use a listener reported by this Tor control connection, never a cached port. */
    fun loopbackSocksPort(info: String?): Int? = info.orEmpty().split(Regex("\\s+"))
        .asSequence()
        .map { it.trim('"') }
        .mapNotNull { endpoint ->
            if (!endpoint.startsWith("127.0.0.1:")) null
            else endpoint.removePrefix("127.0.0.1:").toIntOrNull()?.takeIf { it in 1..65535 }
        }.firstOrNull()

    /** A complete replacement section, not an incremental Tor control-port update. */
    fun directConfig(): List<String> = listOf("UseBridges 0")
}
