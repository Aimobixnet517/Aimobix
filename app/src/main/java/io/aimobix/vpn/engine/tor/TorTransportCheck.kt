package io.aimobix.vpn.engine.tor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/** What the "test" button beside each Tor protocol does: can its servers be reached from here? */
object TorTransportCheck {
    data class Result(val reachable: Int, val tried: Int, val fastestMs: Long)

    /** Relay ports of directory authorities: what a direct connection has to reach first. */
    private val AUTHORITIES = listOf(
        "128.31.0.39" to 9201, "45.66.35.11" to 443, "131.188.40.189" to 443,
        "193.23.244.244" to 443, "217.196.147.77" to 443,
    )

    suspend fun run(context: Context, mode: String): Result = withContext(Dispatchers.IO) {
        if (mode == TorSettingsStore.DIRECT) {
            val times = coroutineScope {
                AUTHORITIES.map { (host, port) ->
                    async {
                        runCatching {
                            val started = System.nanoTime()
                            Socket().use { it.connect(InetSocketAddress(host, port), 6_000) }
                            (System.nanoTime() - started) / 1_000_000L
                        }.getOrNull()
                    }
                }.awaitAll().filterNotNull()
            }
            return@withContext Result(times.size, AUTHORITIES.size, times.minOrNull() ?: 0)
        }
        val bridges = TorBridgeCatalog.load(context).byTransport[mode].orEmpty()
        if (mode == "dnstt") {
            // Only lines whose tunnel server answered count as working.
            val found = TorDnstt.usable(context, bridges, everyPair = true, verifiedOnly = true)
            val servers = bridges.distinctBy { TorDnstt.argument(it, "domain") }.size
            val reached = found.distinctBy { TorDnstt.argument(it.first, "domain") }.size
            return@withContext Result(reached, servers, found.minOfOrNull { it.second } ?: 0)
        }
        val sample = bridges.shuffled().take(30)
        val found = TorBridgeTester.reachable(sample)
        Result(found.size, sample.size, found.firstOrNull()?.second ?: 0)
    }
}
