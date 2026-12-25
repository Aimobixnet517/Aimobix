package io.aimobix.vpn.engine.googlescript

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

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
 * Candidates come from Google's published ranges (https://www.gstatic.com/ipranges/goog.json,
 * expanded with sampling) plus the well-known Google frontend anycast IPs. Each candidate is
 * probed with a real TCP connect, a TLS handshake using the cover SNI (certificate verified),
 * and an HTTP status-line read. Everything that passes is kept (fastest first).
 */
object GoogleIpScanner {

    private const val GOOG_JSON_URL = "https://www.gstatic.com/ipranges/goog.json"
    private const val PROBE_PATH = "/generate_204"
    private const val CONNECT_TIMEOUT_MS = 2500
    private const val READ_TIMEOUT_MS = 2500
    private const val MAX_CANDIDATES_V4 = 1536
    private const val MAX_CANDIDATES_V6 = 384
    private const val HOSTS_PER_V4_PREFIX = 48
    private const val CONCURRENCY = 48
    /** Once this many healthy Google IPs are known there is no reason to keep probing. */
    private const val MAX_FOUND = 32

    suspend fun scan(
        context: Context,
        frontDomain: String,
        onProgress: ((done: Int, total: Int, found: Int) -> Unit)? = null,
    ): IpScanReport = withContext(Dispatchers.IO) {
        val (candidates, source) = collectCandidates()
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
                        if (found.size >= MAX_FOUND) return@withPermit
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
        return try {
            // createSocket(host, port) can block FOREVER on blackholed IPs — always
            // dial with an explicit connect timeout, then layer TLS on the raw socket.
            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(ip, 443), CONNECT_TIMEOUT_MS)
            val factory = android.net.SSLCertificateSocketFactory.getDefault(READ_TIMEOUT_MS)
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
        }
    }

    // ── Candidate collection ─────────────────────────────────────────────

    /** Returns (candidateIps, sourceLabel). Always includes the known-frontend list. */
    private fun collectCandidates(): Pair<List<String>, String> {
        val v4 = LinkedHashSet<String>()
        val v6 = LinkedHashSet<String>()
        v4 += GoogleScriptStore.KNOWN_GOOGLE_FRONTEND_IPS
        var source = "آی‌پی‌های شناخته‌شدهٔ فرانت‌اند گوگل"
        val ranges = fetchGoogJson()
        if (ranges != null) {
            source = "goog.json + آی‌پی‌های شناخته‌شدهٔ گوگل"
            expandPrefixes(ranges.first, MAX_CANDIDATES_V4, v4, ::Ipv4Range)
            if (hasIpv6Connectivity()) {
                expandPrefixes(ranges.second, MAX_CANDIDATES_V6, v6, ::Ipv6Range)
            }
        }
        return (v4.toList() + v6.toList()) to source
    }

    /** Fetch + parse goog.json. Returns (ipv4 prefixes, ipv6 prefixes) as raw CIDR strings, or null. */
    private fun fetchGoogJson(): Pair<List<String>, List<String>>? {
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val request = okhttp3.Request.Builder().url(GOOG_JSON_URL)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val obj = JSONObject(body)
                val v4 = mutableListOf<String>()
                obj.optJSONArray("ipv4_prefixes")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optString("prefix")?.takeIf { it.isNotBlank() }?.let { v4 += it }
                    }
                }
                val v6 = mutableListOf<String>()
                obj.optJSONArray("ipv6_prefixes")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.optString("prefix")?.takeIf { it.isNotBlank() }?.let { v6 += it }
                    }
                }
                if (v4.isEmpty() && v6.isEmpty()) null else v4 to v6
            }
        } catch (e: Exception) {
            null
        }
    }

    private interface CidrRange {
        val base: ByteArray
        val prefixBits: Int
        fun hostAt(index: Long): String
        fun hostCount(): Long
    }

    private class Ipv4Range(cidr: String) : CidrRange {
        override val base: ByteArray
        override val prefixBits: Int
        private val maxHosts = 1L shl (32 - (cidr.substringAfter('/').toIntOrNull() ?: 32))

        init {
            val addr = InetAddress.getByName(cidr.substringBefore('/')).address
            require(addr.size == 4) { "not IPv4: $cidr" }
            base = addr
            prefixBits = cidr.substringAfter('/').toIntOrNull() ?: 32
        }

        override fun hostCount(): Long = maxHosts
        override fun hostAt(index: Long): String {
            var v = 0L
            for (b in base) v = (v shl 8) or (b.toLong() and 0xff)
            v += index
            return listOf((v ushr 24) and 0xff, (v ushr 16) and 0xff, (v ushr 8) and 0xff, v and 0xff)
                .joinToString(".")
        }
    }

    private class Ipv6Range(cidr: String) : CidrRange {
        override val base: ByteArray
        override val prefixBits: Int

        init {
            val addr = InetAddress.getByName(cidr.substringBefore('/')).address
            require(addr.size == 16) { "not IPv6: $cidr" }
            base = addr
            prefixBits = cidr.substringAfter('/').toIntOrNull() ?: 128
        }

        override fun hostCount(): Long = 1L shl minOf(63, 128 - prefixBits)

        override fun hostAt(index: Long): String {
            val bytes = base.copyOf()
            var idx = index
            for (i in bytes.size - 1 downTo maxOf(0, prefixBits / 8)) {
                val add = (idx and 0xff).toByte()
                bytes[i] = (bytes[i] + add).toByte()
                var carry = if ((bytes[i].toInt() and 0xff) < (add.toInt() and 0xff)) 1 else 0
                // We only sample host indices < 2^63; carry propagation stays within lower bytes.
                var j = i - 1
                while (carry != 0 && j >= 0) {
                    val nv = (bytes[j].toInt() and 0xff) + 1
                    bytes[j] = nv.toByte()
                    carry = if (nv > 255) 1 else 0
                    j--
                }
                idx = idx ushr 8
                if (idx == 0L) break
            }
            return InetAddress.getByAddress(bytes).hostAddress
        }
    }

    private fun <T : CidrRange> expandPrefixes(
        prefixes: List<String>,
        cap: Int,
        out: MutableSet<String>,
        factory: (String) -> T,
    ) {
        val parsed = prefixes.mapNotNull { runCatching { factory(it) }.getOrNull() }
        if (parsed.isEmpty()) return
        // Sample evenly: large prefixes contribute up to HOSTS_PER_V4_PREFIX hosts each,
        // small prefixes contribute all hosts; the pool is capped at `cap`.
        val perPrefix = maxOf(1, minOf(HOSTS_PER_V4_PREFIX, cap / parsed.size))
        val expanded = LinkedHashSet<String>()
        for (range in parsed) {
            val hosts = range.hostCount()
            val sample = if (hosts <= perPrefix) hosts.toInt() else perPrefix
            if (hosts <= perPrefix) {
                for (i in 1 until hosts - 1) expanded += range.hostAt(i) // skip network/broadcast
            } else {
                val stride = hosts / sample
                for (i in 0 until sample) expanded += range.hostAt(1 + i * stride)
            }
            if (expanded.size >= cap) break
        }
        expanded.take(cap).forEach { out += it }
    }

    private fun hasIpv6Connectivity(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList()?.any { ni ->
            ni.isUp && !ni.isLoopback && ni.inetAddresses.toList().any { it is Inet6Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        } == true
    }.getOrDefault(false)

}
