package io.aimobix.vpn.engine.tor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.coroutines.coroutineContext

/** A TCP reachability check only. It is NOT a Tor bootstrap or a transport test. */
internal object TorBridgeReachability {
    data class Counts(val reachable: Int, val tested: Int, val skipped: Int)

    data class Measurement(val tested: Boolean, val latencyMs: Long? = null)

    suspend fun checkDetailed(catalog: TorBridgeCatalog.Catalog): Map<String, Measurement> = withContext(Dispatchers.IO) {
        val limit = Semaphore(12)
        coroutineScope {
            catalog.byTransport.values.flatten().distinctBy { it.torrc }.map { bridge ->
                async {
                    limit.withPermit {
                        coroutineContext.ensureActive()
                        val endpoint = publicEndpoint(bridge)
                            ?: return@withPermit bridge.torrc to Measurement(false)
                        val started = System.nanoTime()
                        val elapsed = try {
                            Socket().use { it.connect(endpoint, 2500) }
                            ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                        } catch (_: java.io.IOException) { null }
                        bridge.torrc to Measurement(true, elapsed)
                    }
                }
            }.awaitAll().toMap()
        }
    }

    suspend fun check(catalog: TorBridgeCatalog.Catalog): Map<String, Counts> {
        val results = checkDetailed(catalog)
        return catalog.byTransport.mapValues { (_, bridges) ->
            val measured = bridges.mapNotNull { results[it.torrc] }
            Counts(measured.count { it.latencyMs != null }, measured.count { it.tested }, measured.count { !it.tested })
        }
    }

    internal fun publicEndpoint(bridge: TorBridgeLines.Bridge): InetSocketAddress? {
        // These transports use protocol-specific rendezvous and their bridge IPs
        // are deliberately documentation-range placeholders, not TCP servers.
        if (bridge.transport !in setOf("obfs4", "webtunnel")) return null
        return tcpEndpoint(bridge)
    }

    /** The numeric address in an obfs4 or vanilla line, when it is a public one. */
    internal fun tcpEndpoint(bridge: TorBridgeLines.Bridge): InetSocketAddress? {
        val tokens = bridge.torrc.split(' ')
        val endpoint = tokens.getOrNull(if (bridge.transport == null) 1 else 2) ?: return null
        val host = if (endpoint.startsWith('[')) endpoint.substringAfter('[').substringBefore(']') else endpoint.substringBeforeLast(':')
        val port = endpoint.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        // BridgeLines already accepts only numeric IPs, so this does not resolve DNS.
        val ip = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress || ip.isMulticastAddress) return null
        val b = ip.address.map { it.toInt() and 255 }
        if (b.size == 4 && (b[0] == 0 || b[0] >= 224 || b[0] == 100 && b[1] in 64..127 ||
                    b[0] == 192 && b[1] == 0 && b[2] == 2 || b[0] == 198 && b[1] == 51 && b[2] == 100 ||
                    b[0] == 203 && b[1] == 0 && b[2] == 113 || b[0] == 198 && b[1] in 18..19)) return null
        if (b.size == 16 && (b[0] and 0xfe) == 0xfc) return null
        return InetSocketAddress(ip, port)
    }
}
