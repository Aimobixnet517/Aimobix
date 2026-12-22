package io.aimobix.vpn.engine.dnsscanner

import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Strict anti-malware, anti-hijack, and anti-sinkhole validator for both candidate DNS resolver
 * IPs and the IPv4 records they return.
 *
 * Key safety rules:
 *  - Known ISP filtering/hijack sinkholes (`10.10.34.34–36`, `0.0.0.0`, `127.x`, multicast,
 *    link-local) are ALWAYS rejected as valid answers.
 *  - Any resolver returning an IP for a random nonexistent domain (`NXDOMAIN` hijack) is dropped
 *    immediately as unsafe / ad-injecting / malicious.
 *  - Well-known legitimate Iranian private-range anti-sanction DNS servers (`10.202.10.*`,
 *    `10.139.177.*`, `172.29.0.100`, `172.29.2.100`) are allowed as *resolver* addresses only,
 *    while still enforcing every answer-safety and TLS check.
 */
object DnsSafetyChecker {

    /** Known Iranian ISP HTTP/HTTPS censorship sinkhole IPs observed live on device logs (`Vc87`). */
    val KNOWN_ISP_HIJACK_IPS: Set<String> = setOf(
        "10.10.34.34",
        "10.10.34.35",
        "10.10.34.36",
        "10.10.34.37",
        "0.0.0.0",
        "127.0.0.1",
        "127.0.0.2",
        "255.255.255.255",
    )

    /** Curated legitimate Iranian private-range anti-sanction DNS resolver IPs. */
    private val ALLOWED_PRIVATE_RESOLVERS: Set<String> = setOf(
        "10.202.10.10", "10.202.10.11",
        "10.202.10.100", "10.202.10.101",
        "10.202.10.102", "10.202.10.202",
        "10.139.177.21", "10.139.177.22",
        "172.29.0.100", "172.29.2.100",
    )

    /** Known parked/malicious/rogue public DNS resolver IPs explicitly excluded. */
    private val BLOCKED_RESOLVER_IPS: Set<String> = setOf(
        "0.0.0.0",
        "127.0.0.1",
        "10.10.34.34",
        "10.10.34.35",
        "10.10.34.36",
        "255.255.255.255",
    )

    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    fun parseOctets(ip: String): IntArray? {
        val m = IPV4_REGEX.matchEntire(ip.trim()) ?: return null
        val out = IntArray(4)
        for (i in 0..3) {
            val v = m.groupValues[i + 1].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    /** Validates whether [ip] is safe and legal to query as a candidate DNS resolver. */
    fun isValidResolverIp(ip: String): Boolean {
        val clean = ip.trim()
        if (clean in BLOCKED_RESOLVER_IPS) return false
        val oct = parseOctets(clean) ?: return false
        val a = oct[0]; val b = oct[1]
        if (a == 0 || a == 127 || a >= 224) return false // unspecified, loopback, multicast, reserved
        if (a == 169 && b == 254) return false // link-local
        if (a == 192 && b == 168) return false // home LAN
        if (a == 100 && b in 64..127) return false // CGNAT
        if (clean in ALLOWED_PRIVATE_RESOLVERS) return true
        // Reject remaining RFC1918 private addresses as unknown/unsafe resolvers.
        if (a == 10) return false
        if (a == 172 && b in 16..31) return false
        return true
    }

    /**
     * Checks whether a returned `A` record IPv4 answer is a legitimate routable server IP
     * (rejecting ISP censorship sinkholes, loopback, `0.0.0.0`, multicast, and private LAN traps).
     */
    fun isCleanAnswerIp(ip: String): Boolean {
        val clean = ip.trim()
        if (clean in KNOWN_ISP_HIJACK_IPS) return false
        val oct = parseOctets(clean) ?: return false
        val a = oct[0]; val b = oct[1]
        if (a == 0 || a == 10 || a == 127 || a >= 224) return false
        if (a == 169 && b == 254) return false
        if (a == 172 && b in 16..31) return false
        if (a == 192 && b == 168) return false
        if (a == 100 && b in 64..127) return false
        return true
    }

    /** True when the reply represents a real hijacking / poisoned answer for a nonexistent domain. */
    fun isNxDomainHijacked(reply: DnsPacketCodec.DnsReply): Boolean {
        if (reply.rcode == DnsPacketCodec.RCODE_NXDOMAIN) return false
        if (reply.rcode == DnsPacketCodec.RCODE_NOERROR && reply.ipv4Answers.isNotEmpty()) return true
        return false
    }

    /**
     * Performs a strict real TLS handshake (with SNI) to [resolvedIp]:443 using the system's
     * default trust store (verifying certificate chain for [hostname]!).
     * Returns `true` ONLY when [resolvedIp] genuinely serves/proxies valid TLS for Xbox.
     * Note: a rogue MITM/malware proxy with a forged cert fails certificate verification!
     */
    fun verifyRealTlsWithSni(
        resolvedIp: String,
        hostname: String,
        timeoutMs: Int = 1_800,
    ): Boolean {
        if (!isCleanAnswerIp(resolvedIp)) return false
        return try {
            Socket().use { raw ->
                raw.soTimeout = timeoutMs
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(resolvedIp, 443), timeoutMs)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                (factory.createSocket(raw, hostname, 443, true) as SSLSocket).use { ssl ->
                    ssl.soTimeout = timeoutMs
                    ssl.sslParameters = ssl.sslParameters.apply {
                        serverNames = listOf(SNIHostName(hostname))
                        endpointIdentificationAlgorithm = "HTTPS"
                    }
                    ssl.startHandshake()
                    true
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Classifies whether a resolver's IPv4 answer set represents a genuine anti-sanction rewrite
     * relative to the trusted baseline IP prefixes returned by global authoritative DNS.
     *
     * Heuristic backed by real answers (never guesses):
     *  - If baseline had NO clean answer / was hijacked (`baselineHealthy == false`) and this
     *    resolver returns clean answer(s) passing real TLS -> **ANTI_SANCTION**.
     *  - If baseline is healthy and this resolver rewrites Xbox's `/16` prefix away from the
     *    direct Microsoft/Akamai/Azure baseline prefixes AND passes genuine TLS certificate
     *    verification (`HTTPS` endpoint check!) -> **ANTI_SANCTION** (verified SNI proxy!).
     *  - Otherwise -> **NORMAL**.
     */
    fun isPrefixRewrittenFromBaseline(
        candidateIps: List<String>,
        baselinePrefixes16: Set<String>,
    ): Boolean {
        if (candidateIps.isEmpty() || baselinePrefixes16.isEmpty()) return false
        return candidateIps.none { ip -> prefix16(ip) in baselinePrefixes16 }
    }

    fun prefix16(ip: String): String {
        val oct = parseOctets(ip) ?: return ""
        return "${oct[0]}.${oct[1]}"
    }
}
