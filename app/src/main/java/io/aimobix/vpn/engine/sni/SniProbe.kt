package io.aimobix.vpn.engine.sni

import android.content.Context
import io.aimobix.vpn.engine.tor.TorBridgeCatalog
import io.aimobix.vpn.engine.tor.TorSocksProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Tests what the SNI setting changes for each method: a TLS handshake with that method's servers,
 * once without it and once with it. It is not a full VPN connection. The app is outside its own
 * VPN, so this measures the bare network.
 */
object SniProbe {
    private const val TIMEOUT_MS = 7_000

    /** Milliseconds, or null when it failed. */
    data class Result(val method: String, val without: Long?, val with: Long?)
    /** [name] is the time to reach the chosen name's own site, null when it is blocked here. */
    data class Report(val results: List<Result>, val strategy: SniShield.Strategy?, val name: Long?)

    enum class Step { DIRECT, TECHNIQUES }

    private class Target(val method: String, val urls: List<String>)

    private suspend fun targets(context: Context): List<Target> {
        val webtunnel = runCatching {
            TorBridgeCatalog.load(context).byTransport["webtunnel"].orEmpty().shuffled()
                .mapNotNull { bridge -> bridge.torrc.split(' ').firstOrNull { it.startsWith("url=https://") }?.substringAfter('=') }
                .take(3)
        }.getOrDefault(emptyList())
        return listOf(
            Target("mozilla", listOf("https://vpn.mozilla.org/", "https://api.accounts.firefox.com/")),
            Target("tor", webtunnel + "https://www.phpmyadmin.net/"),
        )
    }

    /** A TLS handshake with [url]'s host, certificate checked, through the SOCKS5 port if given. */
    private fun handshake(url: String, socksPort: Int?): Long? = runCatching {
        val parsed = URL(url)
        val port = if (parsed.port > 0) parsed.port else 443
        val started = System.nanoTime()
        val raw = if (socksPort == null) {
            Socket().apply { connect(InetSocketAddress(parsed.host, port), TIMEOUT_MS) }
        } else {
            TorSocksProbe.connect(socksPort, parsed.host, port, TIMEOUT_MS)
        }
        raw.use {
            raw.soTimeout = TIMEOUT_MS
            (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, parsed.host, port, true).use { socket ->
                val tls = socket as SSLSocket
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                // Some filters let the handshake pass and cut the first data.
                tls.outputStream.write("HEAD / HTTP/1.1\r\nHost: ${parsed.host}\r\nConnection: close\r\n\r\n".toByteArray())
                check(DataInputStream(tls.inputStream).read() >= 0)
            }
        }
        ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
    }.getOrNull()

    private suspend fun best(urls: List<String>, socksPort: Int?): Long? = coroutineScope {
        urls.map { async { handshake(it, socksPort) } }.awaitAll().filterNotNull().minOrNull()
    }

    /** Proton's stealth transport sends any name, so it is tested by sending the chosen one itself. */
    private fun namedHandshake(address: String, sni: String): Long? = runCatching {
        val trustAll = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
            }), null)
        }
        val started = System.nanoTime()
        Socket().use { raw ->
            raw.connect(InetSocketAddress(address, 443), TIMEOUT_MS)
            raw.soTimeout = TIMEOUT_MS
            (trustAll.socketFactory.createSocket(raw, sni, 443, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply { serverNames = listOf(SNIHostName(sni)) }
                tls.startHandshake()
            }
        }
        ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
    }.getOrNull()

    /**
     * Tries the strategies side by side and keeps the one that reaches the most methods, then the
     * fastest. [protonServers] are entry addresses from the saved Proton list; empty when there is
     * none. [onStep] says which part is running.
     */
    suspend fun run(
        context: Context,
        sni: String,
        protonServers: List<String>,
        strategies: List<SniShield.Strategy> = SniShield.Strategy.entries,
        onStep: (Step) -> Unit = {},
    ): Report = withContext(Dispatchers.IO) {
        onStep(Step.DIRECT)
        val targets = targets(context)
        val addresses = protonServers.shuffled().take(4)
        suspend fun reach(name: () -> String) = coroutineScope {
            addresses.map { async { namedHandshake(it, name()) } }.awaitAll().filterNotNull().minOrNull()
        }
        val random = { (1..9).map { ('a'..'z').random() }.joinToString("") + ".com" }
        val name: Long?
        val plain: List<Long?>
        val proton: Result?
        coroutineScope {
            val nameTime = async { handshake("https://$sni/", null) }
            val plainTimes = targets.map { async { best(it.urls, null) } }
            val protonResult = async {
                if (addresses.isEmpty()) null else Result("proton", reach(random), reach { sni })
            }
            name = nameTime.await()
            plain = plainTimes.awaitAll()
            proton = protonResult.await()
        }
        onStep(Step.TECHNIQUES)
        var startFailure: Throwable? = null
        val tried = coroutineScope {
            strategies.map { strategy ->
                async {
                    val (child, port) = runCatching { SniShield.launch(context, sni, strategy, fallback = false) }
                        .onFailure { startFailure = it }.getOrNull() ?: return@async null
                    try {
                        strategy to coroutineScope { targets.map { async { best(it.urls, port) } }.awaitAll() }
                    } finally {
                        child.destroy()
                    }
                }
            }.awaitAll().filterNotNull()
        }
        if (tried.isEmpty()) throw startFailure ?: IllegalStateException("The SNI proxy did not start")
        val winner = tried.filter { (_, times) -> times.any { it != null } }.minWithOrNull(
            compareByDescending<Pair<SniShield.Strategy, List<Long?>>> { (_, times) -> times.count { it != null } }
                .thenBy { (_, times) -> times.filterNotNull().sum() },
        )
        val results = targets.mapIndexed { index, target -> Result(target.method, plain[index], winner?.second?.get(index)) } +
            listOfNotNull(proton)
        SniShield.setVerified(context, "name", sni, name != null)
        proton?.let { SniShield.setVerified(context, "proton", sni, it.with != null) }
        Report(results, winner?.first, name)
    }
}
