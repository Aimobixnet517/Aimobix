package io.aimobix.vpn.engine.tor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Tests a bridge the way its transport first reaches it from this network. Only the obfs4 and
 * vanilla address is really dialled by Tor; the other transports carry placeholder addresses and
 * start with TLS to the server named in their options. A pass means "reachable", not that Tor will
 * bootstrap through it.
 */
internal object TorBridgeTester {
    private const val TIMEOUT_MS = 5_000

    sealed interface Target {
        data class Tcp(val address: InetSocketAddress) : Target
        data class Tls(val host: String, val port: Int) : Target
    }

    private fun option(bridge: TorBridgeLines.Bridge, name: String): String? = bridge.torrc.split(' ')
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    private fun front(bridge: TorBridgeLines.Bridge) =
        (option(bridge, "fronts") ?: option(bridge, "front"))?.substringBefore(',')

    private fun url(value: String): Target.Tls? = runCatching {
        val uri = URI(value)
        uri.host?.let { Target.Tls(it, if (uri.port > 0) uri.port else 443) }
    }.getOrNull()

    fun target(bridge: TorBridgeLines.Bridge): Target? = when (bridge.transport) {
        "webtunnel" -> option(bridge, "url")?.let(::url)
        "snowflake", "meek_lite" -> front(bridge)?.let { Target.Tls(it, 443) } ?: option(bridge, "url")?.let(::url)
        "dnstt" -> option(bridge, "doh")?.let(::url)
            ?: option(bridge, "dot")?.let { url("tls://$it")?.let { t -> if (':' in it) t else t.copy(port = 853) } }
        else -> TorBridgeReachability.tcpEndpoint(bridge)?.let { Target.Tcp(it) }
    }

    /** Short name of what is being reached, for lists. */
    fun label(bridge: TorBridgeLines.Bridge): String {
        val name = when (bridge.transport) {
            "dnstt" -> option(bridge, "domain")?.let { domain ->
                TorDnstt.resolverOf(bridge)?.let { "$domain ← ${it.type} ${it.address.removePrefix("https://").removeSuffix("/dns-query")}" } ?: domain
            }
            else -> when (val target = target(bridge)) {
                is Target.Tls -> target.host
                is Target.Tcp -> bridge.torrc.split(' ').getOrNull(if (bridge.transport == null) 1 else 2)
                null -> null
            }
        } ?: bridge.transport.orEmpty()
        val fingerprint = bridge.torrc.split(' ').firstOrNull { it.length == 40 && it.all { c -> c in "0123456789ABCDEF" } }
        return if (fingerprint == null) name else "$name · ${fingerprint.take(6)}"
    }

    /** Milliseconds to reach the bridge, or null when this network cannot. */
    fun test(bridge: TorBridgeLines.Bridge): Long? {
        if (bridge.transport == "dnstt") {
            val domain = TorDnstt.argument(bridge, "domain") ?: return null
            return TorDnstt.resolverOf(bridge)?.let { TorDnstt.probe(it, domain)?.takeIf { probe -> probe.tunnel }?.millis }
        }
        val target = target(bridge) ?: return null
        val started = System.nanoTime()
        fun elapsed() = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        return runCatching {
            Socket().use { raw ->
                when (target) {
                    is Target.Tcp -> {
                        raw.connect(target.address, TIMEOUT_MS)
                        elapsed()
                    }
                    is Target.Tls -> {
                        val address = InetAddress.getByName(target.host)
                        // A filtered name often resolves into a private block-page range.
                        check(!address.isSiteLocalAddress && !address.isLoopbackAddress && !address.isAnyLocalAddress)
                        raw.connect(InetSocketAddress(address, target.port), TIMEOUT_MS)
                        raw.soTimeout = TIMEOUT_MS
                        val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                            .createSocket(raw, target.host, target.port, true) as SSLSocket
                        tls.startHandshake()
                        check(HttpsURLConnection.getDefaultHostnameVerifier().verify(target.host, tls.session))
                        elapsed()
                    }
                }
            }
        }.getOrNull()
    }

    /** Reachable bridges only, fastest first. */
    suspend fun reachable(bridges: List<TorBridgeLines.Bridge>): List<Pair<TorBridgeLines.Bridge, Long>> =
        withContext(Dispatchers.IO) {
            val gate = Semaphore(12)
            coroutineScope {
                bridges.distinctBy { it.torrc }
                    .map { bridge -> async { gate.withPermit { test(bridge)?.let { bridge to it } } } }
                    .awaitAll()
            }.filterNotNull().sortedBy { it.second }
        }
}
