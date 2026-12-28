package io.aimobix.vpn.engine.googlescript

import okhttp3.Dns
import java.net.*
import java.util.concurrent.*
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Rank only addresses currently published for the exact TLS origin. No request body is replayed. */
object FastGoogleDns : Dns {
    private val hosts = setOf("script.google.com", "script.googleusercontent.com")
    private val workers = Executors.newFixedThreadPool(6)
    private data class Entry(val time: Long, val addresses: List<InetAddress>)
    private val cache = ConcurrentHashMap<String,Entry>()

    internal fun rank(addresses: List<InetAddress>, times: Map<InetAddress,Long>) =
        addresses.distinct().sortedBy { times[it] ?: Long.MAX_VALUE }

    fun invalidate() = cache.clear()

    fun refresh(): Int {
        invalidate()
        return hosts.sumOf { runCatching { lookup(it).size }.getOrDefault(0) }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname).distinct()
        if (hostname !in hosts || addresses.size < 2) return addresses
        val now = System.nanoTime()
        cache[hostname]?.let {
            if (now-it.time < 180_000_000_000L && it.addresses.toSet()==addresses.toSet()) return it.addresses
        }
        val jobs = addresses.map { addr -> Callable {
            val start = System.nanoTime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(addr,443),1200)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (factory.createSocket(socket,hostname,443,true) as SSLSocket).use { tls ->
                    tls.soTimeout = 1400
                    tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm="HTTPS" }
                    tls.startHandshake()
                }
            }
            System.nanoTime()-start
        } }
        val results = workers.invokeAll(jobs, 2000, TimeUnit.MILLISECONDS)
        val times = addresses.zip(results.map { runCatching { it.get() }.getOrDefault(Long.MAX_VALUE) }).toMap()
        val ranked = rank(addresses, times)
        if (times.values.any { it != Long.MAX_VALUE }) cache[hostname] = Entry(now,ranked)
        return ranked
    }
}
