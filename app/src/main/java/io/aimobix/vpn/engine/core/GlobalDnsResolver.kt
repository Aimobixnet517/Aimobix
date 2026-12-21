package io.aimobix.vpn.engine.core

import android.net.Network
import android.os.SystemClock
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.DnsTestResult
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Shared real DNS resolver & live tester wired to ALL current and future VPN methods:
 *  - Supports AUTO (method default), DNS-over-TLS (RFC 7858 port 853),
 *    DNS-over-HTTPS (RFC 8484 POST application/dns-message), IPv4 (UDP/TCP 53),
 *    and IPv6 (UDP/TCP 53), including 1-or-2 custom IPv4/IPv6 fields.
 *  - Enforces global [AdBlockRepository] instantly at the DNS layer (RFC 1035 NXDOMAIN)
 *    with zero extra round-trip when ads are blocked.
 *  - Logs every DNS mode change, test result, error, and fallback live into [AppLog].
 */
object GlobalDnsResolver {

    private const val TEST_DOMAIN = "cloudflare.com"
    private val DNS_MEDIA_TYPE = "application/dns-message".toMediaType()

    @Volatile
    private var activeConfig: DnsConfig = DnsConfig()

    private val loggedQueries = AtomicInteger(0)
    private val blockedLogCount = AtomicInteger(0)

    fun updateConfig(config: DnsConfig) {
        val prev = DnsConfigHelper.summaryLabel(activeConfig)
        val next = DnsConfigHelper.summaryLabel(config)
        activeConfig = config
        if (prev != next) {
            clearCache()
            AppLog.info(LogCategory.DNS, "Global DNS changed: $prev -> $next")
        }
    }

    fun currentConfig(): DnsConfig = activeConfig

    fun clearCache() {
        // Answers are not cached: TTL, EDNS flags and network changes must not
        // make one client's DNS reply appear as the answer to another query.
    }

    /** Returns true if [domain] should be blocked by global AdBlock (and logs safely). */
    fun checkAdBlock(domain: String): Boolean {
        val blocked = AdBlockRepository.shouldBlock(domain)
        if (blocked) {
            val n = blockedLogCount.incrementAndGet()
            if (n <= 15 || n % 25 == 0) {
                AppLog.info(LogCategory.ADBLOCK, "Blocked ad domain: $domain (total=$n)")
            }
        }
        return blocked
    }

    /**
     * Resolves a raw RFC 1035 DNS packet using the configured custom DNS mode (DoT/DoH/IPv4/IPv6).
     * Returns `null` when mode is [DnsMode.AUTO] so caller delegates to the method/OS default.
     */
    fun exchangeIfCustom(message: ByteArray, network: Network?): ByteArray? {
        val config = activeConfig
        val (mode, endpoints) = DnsConfigHelper.activeEndpoints(config)
        if (mode == DnsMode.AUTO || endpoints.isEmpty()) return null

        val domain = DnsConfigHelper.extractQueryDomain(message).orEmpty()
        val timeoutMs = SpeedConfigProfile.DNS_QUERY_TIMEOUT_MS.toInt()
        val t0 = SystemClock.elapsedRealtime()
        var lastError: String? = null

        for (endpoint in endpoints) {
            try {
                val reply = when (mode) {
                    DnsMode.DOT -> queryDoT(endpoint, message, network, timeoutMs)
                    DnsMode.DOH -> queryDoH(endpoint, message, network, timeoutMs)
                    DnsMode.IPV4, DnsMode.IPV6 -> queryUdpWithTcpFallback(endpoint, message, network, timeoutMs)
                    DnsMode.AUTO -> null
                }
                if (reply != null && DnsConfigHelper.isMatchingResponse(message, reply)) {
                    val n = loggedQueries.incrementAndGet()
                    if (n <= 12 || n % 20 == 0) {
                        val ms = SystemClock.elapsedRealtime() - t0
                        val (rcode, ips) = DnsConfigHelper.parseResponseAddresses(reply)
                        AppLog.info(
                            LogCategory.DNS,
                            "Resolved $domain via ${mode.name}($endpoint) rc=$rcode ${ms}ms ${ips.take(2).joinToString(",")}"
                        )
                    }
                    return reply
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t::class.java.simpleName
                AppLog.warn(LogCategory.DNS, "${mode.name}($endpoint) failed for $domain: $lastError")
            }
        }
        if (lastError != null) {
            AppLog.error(LogCategory.DNS, "All ${mode.name} endpoints failed for $domain")
        }
        return null
    }

    /**
     * Runs a REAL live DNS test against the user's actual current internet connection.
     * Works for Auto (system resolver), DoT (TLS:853), DoH (HTTPS POST), IPv4 (UDP:53), and IPv6 (UDP:53).
     */
    suspend fun testDns(
        targetId: String,
        mode: DnsMode,
        primary: String,
        secondary: String = "",
        network: Network? = null,
    ): DnsTestResult = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        val label = when (mode) {
            DnsMode.AUTO -> "AUTO"
            DnsMode.DOT -> "DoT ${DnsConfigHelper.normalizeDotHost(primary)}"
            DnsMode.DOH -> "DoH ${DnsConfigHelper.normalizeDohUrl(primary)}"
            DnsMode.IPV4, DnsMode.IPV6 -> listOf(primary.trim(), secondary.trim()).filter { it.isNotEmpty() }.joinToString(", ")
        }
        AppLog.info(LogCategory.DNS, "Testing DNS [$label]…")
        try {
            val timeoutMs = 4_500
            val query = DnsConfigHelper.buildQueryPacket(TEST_DOMAIN, DnsConfigHelper.QTYPE_A)
            val result = when (mode) {
                DnsMode.AUTO -> {
                    val addrs = if (network != null) {
                        network.getAllByName(TEST_DOMAIN)
                    } else {
                        InetAddress.getAllByName(TEST_DOMAIN)
                    }
                    val first = addrs.firstOrNull()?.hostAddress.orEmpty()
                    val ms = SystemClock.elapsedRealtime() - t0
                    if (first.isNotEmpty()) {
                        DnsTestResult(targetId, ok = true, latencyMs = ms, resolvedIp = first)
                    } else {
                        DnsTestResult(targetId, ok = false, latencyMs = ms, error = "Empty answer")
                    }
                }
                DnsMode.DOT -> {
                    val host = DnsConfigHelper.normalizeDotHost(primary)
                    if (!DnsConfigHelper.isValidDotHost(host)) {
                        DnsTestResult(targetId, ok = false, error = "Invalid DoT hostname")
                    } else {
                        val reply = queryDoT(host, query, network, timeoutMs)
                        parseTestReply(targetId, reply, SystemClock.elapsedRealtime() - t0)
                    }
                }
                DnsMode.DOH -> {
                    val url = DnsConfigHelper.normalizeDohUrl(primary)
                    if (!DnsConfigHelper.isValidDohUrl(url)) {
                        DnsTestResult(targetId, ok = false, error = "Invalid DoH URL")
                    } else {
                        val reply = queryDoH(url, query, network, timeoutMs)
                        parseTestReply(targetId, reply, SystemClock.elapsedRealtime() - t0)
                    }
                }
                DnsMode.IPV4 -> {
                    val list = listOf(primary.trim(), secondary.trim()).filter { it.isNotEmpty() }
                    if (list.isEmpty() || !DnsConfigHelper.isValidIpv4(list.first()) ||
                        (list.size > 1 && !DnsConfigHelper.isValidIpv4(list[1]))
                    ) {
                        DnsTestResult(targetId, ok = false, error = "Invalid IPv4 DNS")
                    } else {
                        testIpList(targetId, list, query, network, timeoutMs, t0)
                    }
                }
                DnsMode.IPV6 -> {
                    val list = listOf(primary.trim(), secondary.trim()).filter { it.isNotEmpty() }
                    if (list.isEmpty() || !DnsConfigHelper.isValidIpv6(list.first()) ||
                        (list.size > 1 && !DnsConfigHelper.isValidIpv6(list[1]))
                    ) {
                        DnsTestResult(targetId, ok = false, error = "Invalid IPv6 DNS")
                    } else {
                        testIpList(targetId, list, query, network, timeoutMs, t0)
                    }
                }
            }
            if (result.ok) {
                AppLog.info(LogCategory.DNS, "DNS Test OK [$label]: ${result.latencyMs}ms -> ${result.resolvedIp}")
            } else {
                AppLog.warn(LogCategory.DNS, "DNS Test FAIL [$label]: ${result.error}")
            }
            result
        } catch (t: Throwable) {
            val ms = SystemClock.elapsedRealtime() - t0
            val err = t.message ?: t::class.java.simpleName
            AppLog.warn(LogCategory.DNS, "DNS Test FAIL [$label] (${ms}ms): $err")
            DnsTestResult(targetId, ok = false, latencyMs = ms, error = err)
        }
    }

    private fun testIpList(
        targetId: String,
        endpoints: List<String>,
        query: ByteArray,
        network: Network?,
        timeoutMs: Int,
        t0: Long,
    ): DnsTestResult {
        var lastErr = "Unreachable"
        for (ip in endpoints) {
            try {
                val reply = queryUdpWithTcpFallback(ip, query, network, timeoutMs)
                val parsed = parseTestReply(targetId, reply, SystemClock.elapsedRealtime() - t0)
                if (parsed.ok) return parsed
                lastErr = parsed.error ?: lastErr
            } catch (t: Throwable) {
                lastErr = t.message ?: t::class.java.simpleName
            }
        }
        return DnsTestResult(targetId, ok = false, latencyMs = SystemClock.elapsedRealtime() - t0, error = lastErr)
    }

    private fun parseTestReply(targetId: String, reply: ByteArray, ms: Long): DnsTestResult {
        val (rcode, ips) = DnsConfigHelper.parseResponseAddresses(reply)
        if (rcode == DnsConfigHelper.RCODE_OK && ips.isNotEmpty()) {
            val ip = ips.first()
            if (ip.startsWith("198.18.") || ip.startsWith("198.19.")) {
                return DnsTestResult(
                    targetId = targetId,
                    ok = false,
                    latencyMs = ms,
                    resolvedIp = ip,
                    error = "Fake-IP (VPN active)",
                )
            }
            return DnsTestResult(targetId, ok = true, latencyMs = ms, resolvedIp = ip)
        }
        return DnsTestResult(targetId, ok = false, latencyMs = ms, error = "RCODE=$rcode")
    }

    private fun queryUdpWithTcpFallback(
        serverIp: String,
        query: ByteArray,
        network: Network?,
        timeoutMs: Int,
    ): ByteArray {
        val addr = InetAddress.getByName(serverIp.removePrefix("[").removeSuffix("]"))
        val udpReply = DatagramSocket().use { socket ->
            socket.soTimeout = timeoutMs
            network?.bindSocket(socket)
            socket.connect(addr, 53)
            socket.send(DatagramPacket(query, query.size))
            // Keep full EDNS UDP answers instead of silently truncating them.
            val buf = ByteArray(65535)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)
            resp.data.copyOf(resp.length)
        }
        if (!DnsConfigHelper.isMatchingResponse(query, udpReply)) error("Mismatched DNS response")
        if (!DnsConfigHelper.isTruncated(udpReply)) return udpReply

        // Retry over TCP:53 if truncated
        val tcpSocket = network?.socketFactory?.createSocket() ?: java.net.Socket()
        return tcpSocket.use { sock ->
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(addr, 53), timeoutMs)
            val out = DataOutputStream(sock.getOutputStream())
            val input = DataInputStream(sock.getInputStream())
            out.writeShort(query.size)
            out.write(query)
            out.flush()
            val len = input.readUnsignedShort()
            val buf = ByteArray(len)
            input.readFully(buf)
            if (!DnsConfigHelper.isMatchingResponse(query, buf)) error("Mismatched DNS response")
            buf
        }
    }

    private fun queryDoT(
        hostname: String,
        query: ByteArray,
        network: Network?,
        timeoutMs: Int,
    ): ByteArray {
        val resolvedAddr = if (network != null) {
            network.getByName(hostname)
        } else {
            InetAddress.getByName(hostname)
        }
        val rawSocket = network?.socketFactory?.createSocket() ?: java.net.Socket()
        try {
            rawSocket.soTimeout = timeoutMs
            rawSocket.connect(InetSocketAddress(resolvedAddr, 853), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val sslSocket = factory.createSocket(rawSocket, hostname, 853, true) as SSLSocket
            return sslSocket.use { tls ->
                tls.soTimeout = timeoutMs
                val params: SSLParameters = tls.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                tls.sslParameters = params
                tls.startHandshake()
                val out = DataOutputStream(tls.getOutputStream())
                val input = DataInputStream(tls.getInputStream())
                out.writeShort(query.size)
                out.write(query)
                out.flush()
                val len = input.readUnsignedShort()
                val buf = ByteArray(len)
                input.readFully(buf)
                if (!DnsConfigHelper.isMatchingResponse(query, buf)) error("Mismatched DNS response")
                buf
            }
        } finally {
            // Also close if connect() or TLS wrapping failed before use{} was entered.
            runCatching { rawSocket.close() }
        }
    }

    private fun queryDoH(
        url: String,
        query: ByteArray,
        network: Network?,
        timeoutMs: Int,
    ): ByteArray {
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            // A redirect must not send private DNS questions to another host.
            .followRedirects(false)
            .followSslRedirects(false)
        if (network != null) {
            builder.socketFactory(network.socketFactory)
            builder.dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).toList()
            })
        }
        val client = builder.build()
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-message")
            .header("Content-Type", "application/dns-message")
            .post(query.toRequestBody(DNS_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val body = resp.body ?: error("Empty DoH body")
            if (body.contentLength() > 65535) error("DoH response too large")
            val bytes = body.byteStream().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (output.size() + count > 65535) error("DoH response too large")
                    output.write(chunk, 0, count)
                }
                output.toByteArray()
            }
            if (!DnsConfigHelper.isMatchingResponse(query, bytes)) error("Mismatched DNS response")
            return bytes
        }
    }
}
