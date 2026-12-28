package io.aimobix.vpn.engine.googlescript

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.InetAddress

/** Report from one scan pass (in-memory; the panel renders Persian copy). */
data class IpScanReport(
    val candidates: Int,
    val tried: Int,
    val working: List<Pair<String, Long>>,
    val source: String,
)

/**
 * Finds the Google edge addresses that answer TLS with a valid Google certificate on *this*
 * network — the addresses the Apps Script relay will be dialed through.
 *
 * Only consider current DNS results for the configured Google origin.
 */
object GoogleIpScanner {
    private const val PROBE_PATH = "/generate_204"
    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 2500
    private const val CONCURRENCY = 6

    suspend fun scan(
        context: Context,
        frontDomain: String,
        onProgress: ((done: Int, total: Int, found: Int) -> Unit)? = null,
    ): IpScanReport = withContext(Dispatchers.IO) {
        val source = "DNS"
        require(frontDomain.isNotBlank() && GoogleScriptStore.normalizeFrontDomain(frontDomain) == frontDomain)
        val candidates = runCatching { InetAddress.getAllByName(frontDomain).mapNotNull { it.hostAddress }.distinct() }
            .getOrDefault(emptyList())
        if (candidates.isEmpty()) {
            return@withContext IpScanReport(0, 0, emptyList(), source)
        }
        val sem = Semaphore(CONCURRENCY)
        var done = 0
        val found = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Long>>())
        coroutineScope {
            val jobs = candidates.map { ip ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val rtt = probe(ip, frontDomain)
                        synchronized(this@GoogleIpScanner) {
                            done++
                            if (rtt != null) found += ip to rtt
                            onProgress?.invoke(done, candidates.size, found.size)
                        }
                    }
                }
            }
            jobs.forEach { it.join() }
        }
        val working = found.sortedBy { it.second }.take(GoogleScriptStore.MAX_WORKING_IPS)
        if (working.isNotEmpty()) {
            GoogleScriptStore.setWorkingIps(context, working.map { it.first })
        }
        IpScanReport(
            candidates = candidates.size,
            tried = candidates.size,
            working = working,
            source = source,
        )
    }

    /**
     * TCP + verified TLS (cover SNI) + one HTTP status line. Returns round-trip ms or null.
     * Public so the "SNI test" button in settings can validate a front domain directly.
     */
    fun probe(ip: String, frontDomain: String): Long? {
        val start = System.nanoTime()
        var socket: javax.net.ssl.SSLSocket? = null
        val raw = java.net.Socket()
        return try {
            // createSocket(host, port) can block FOREVER on blackholed IPs — always
            // dial with an explicit connect timeout, then layer TLS on the raw socket.
            raw.connect(java.net.InetSocketAddress(ip, 443), CONNECT_TIMEOUT_MS)
            val factory = javax.net.ssl.SSLContext.getDefault().socketFactory
            socket = (factory.createSocket(raw, ip, 443, true) as javax.net.ssl.SSLSocket).apply {
                soTimeout = READ_TIMEOUT_MS
                val params = sslParameters
                params.serverNames = listOf(javax.net.ssl.SNIHostName(frontDomain))
                sslParameters = params
                startHandshake()
            }
            if (!javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                    .verify(frontDomain, socket.session)
            ) {
                return null
            }
            val out = socket.outputStream
            val req = "HEAD $PROBE_PATH HTTP/1.1\r\nHost: $frontDomain\r\nConnection: close\r\n\r\n"
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val statusLine = Http1.readLine(socket.inputStream) ?: return null
            if (!statusLine.startsWith("HTTP/1.")) return null
            val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: return null
            // Any well-formed answer (even 404) proves the front is alive and forwarded.
            if (status !in 100..599) return null
            (System.nanoTime() - start) / 1_000_000
        } catch (e: Exception) {
            null
        } finally {
            runCatching { socket?.close() }
            runCatching { raw.close() }
        }
    }

}
