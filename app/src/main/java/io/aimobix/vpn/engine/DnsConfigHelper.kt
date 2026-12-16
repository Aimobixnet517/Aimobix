package io.aimobix.vpn.engine

import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.DnsPreset
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure-Kotlin DNS preset catalog, strict input validation (accepting single-entry custom
 * IPv4/IPv6 DNS!), and RFC 1035 wire query/response helpers shared by GlobalDnsResolver,
 * DnsTester, and JVM unit tests.
 */
object DnsConfigHelper {

    const val CUSTOM_ID_DOT = "custom_dot"
    const val CUSTOM_ID_DOH = "custom_doh"
    const val CUSTOM_ID_IPV4 = "custom_ipv4"
    const val CUSTOM_ID_IPV6 = "custom_ipv6"
    const val AUTO_ID = "auto"

    const val QTYPE_A = 1
    const val QTYPE_AAAA = 28
    const val RCODE_OK = 0
    const val RCODE_NXDOMAIN = 3

    private val IPV4_REGEX = Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
    private val DOT_HOST_REGEX = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+$")

    val PRESETS: List<DnsPreset> = listOf(
        DnsPreset(AUTO_ID, DnsMode.AUTO, "Auto (method default)", "خودکار (پیش‌فرض متود)", ""),
        // TLS / DoT
        DnsPreset("dot_cf", DnsMode.DOT, "Cloudflare TLS", "کلودفلر TLS", "one.one.one.one"),
        DnsPreset("dot_google", DnsMode.DOT, "Google TLS", "گوگل TLS", "dns.google"),
        DnsPreset("dot_quad9", DnsMode.DOT, "Quad9 TLS", "کواد۹ TLS", "dns.quad9.net"),
        DnsPreset("dot_adguard", DnsMode.DOT, "AdGuard TLS", "ادگارد TLS", "dns.adguard-dns.com"),
        // HTTPS / DoH
        DnsPreset("doh_cf", DnsMode.DOH, "Cloudflare DoH", "کلودفلر DoH", "https://1.1.1.1/dns-query"),
        DnsPreset("doh_google", DnsMode.DOH, "Google DoH", "گوگل DoH", "https://8.8.8.8/dns-query"),
        DnsPreset("doh_quad9", DnsMode.DOH, "Quad9 DoH", "کواد۹ DoH", "https://9.9.9.9/dns-query"),
        DnsPreset("doh_adguard", DnsMode.DOH, "AdGuard DoH", "ادگارد DoH", "https://dns.adguard-dns.com/dns-query"),
        // IPv4
        DnsPreset("v4_cf", DnsMode.IPV4, "Cloudflare", "کلودفلر", "1.1.1.1", "1.0.0.1"),
        DnsPreset("v4_google", DnsMode.IPV4, "Google", "گوگل", "8.8.8.8", "8.8.4.4"),
        DnsPreset("v4_quad9", DnsMode.IPV4, "Quad9", "کواد۹", "9.9.9.9", "149.112.112.112"),
        DnsPreset("v4_opendns", DnsMode.IPV4, "OpenDNS", "اوپن‌دی‌ان‌اس", "208.67.222.222", "208.67.220.220"),
        // IPv6
        DnsPreset("v6_cf", DnsMode.IPV6, "Cloudflare IPv6", "کلودفلر IPv6", "2606:4700:4700::1111", "2606:4700:4700::1001"),
        DnsPreset("v6_google", DnsMode.IPV6, "Google IPv6", "گوگل IPv6", "2001:4860:4860::8888", "2001:4860:4860::8844"),
        DnsPreset("v6_quad9", DnsMode.IPV6, "Quad9 IPv6", "کواد۹ IPv6", "2620:fe::fe", "2620:fe::9"),
    )

    fun presetsFor(mode: DnsMode): List<DnsPreset> = PRESETS.filter { it.mode == mode }

    fun presetById(id: String): DnsPreset? = PRESETS.firstOrNull { it.id == id }

    fun normalizeDotHost(raw: String): String {
        val stripped = raw.trim()
            .removePrefix("tls://")
            .removePrefix("TLS://")
            .removePrefix("dot://")
            .substringBefore('/')
            .substringBefore(':')
            .trim()
            .lowercase(Locale.US)
        return stripped
    }

    fun isValidDotHost(raw: String): Boolean {
        val host = normalizeDotHost(raw)
        if (host.isEmpty()) return false
        return DOT_HOST_REGEX.matches(host) || IPV4_REGEX.matches(host)
    }

    fun normalizeDohUrl(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        return if (t.startsWith("https://", ignoreCase = true)) t else "https://$t"
    }

    fun isValidDohUrl(raw: String): Boolean {
        val url = normalizeDohUrl(raw)
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val rest = url.removePrefix("https://").removePrefix("HTTPS://")
        val host = rest.substringBefore('/').substringBefore(':').trim()
        return host.isNotEmpty() && (DOT_HOST_REGEX.matches(host) || IPV4_REGEX.matches(host) || host.startsWith("["))
    }

    fun isValidIpv4(raw: String): Boolean = IPV4_REGEX.matches(raw.trim())

    fun isValidIpv6(raw: String): Boolean {
        val s = raw.trim().removePrefix("[").removeSuffix("]")
        if (s.isEmpty() || !s.contains(':') || s.contains('%') || s.contains(' ')) return false
        if (s.length > 45) return false
        val parts = s.split("::")
        if (parts.size > 2) return false
        val left = if (parts[0].isEmpty()) emptyList() else parts[0].split(":")
        val right = if (parts.size == 2 && parts[1].isNotEmpty()) parts[1].split(":") else emptyList()
        val all = left + right
        if (parts.size == 1 && all.size != 8) return false
        if (parts.size == 2 && all.size > 7) return false
        val hexRegex = Regex("^[0-9a-fA-F]{1,4}$")
        return all.all { hexRegex.matches(it) }
    }

    /** Returns the active DNS endpoints for a config (1 entry allowed for custom IPv4/IPv6!). */
    fun activeEndpoints(config: DnsConfig): Pair<DnsMode, List<String>> = when (config.mode) {
        DnsMode.AUTO -> DnsMode.AUTO to emptyList()
        DnsMode.DOT -> {
            val raw = if (config.presetId == CUSTOM_ID_DOT) config.customDot
            else presetById(config.presetId)?.primary.orEmpty()
            val clean = normalizeDotHost(raw)
            if (isValidDotHost(clean)) DnsMode.DOT to listOf(clean) else DnsMode.AUTO to emptyList()
        }
        DnsMode.DOH -> {
            val raw = if (config.presetId == CUSTOM_ID_DOH) config.customDoh
            else presetById(config.presetId)?.primary.orEmpty()
            val clean = normalizeDohUrl(raw)
            if (isValidDohUrl(clean)) DnsMode.DOH to listOf(clean) else DnsMode.AUTO to emptyList()
        }
        DnsMode.IPV4 -> {
            val pair = if (config.presetId == CUSTOM_ID_IPV4) {
                listOf(config.customIpv4Primary.trim(), config.customIpv4Secondary.trim())
            } else {
                val p = presetById(config.presetId)
                listOf(p?.primary.orEmpty(), p?.secondary.orEmpty())
            }
            val valid = pair.filter { isValidIpv4(it) }.distinct()
            if (valid.isNotEmpty()) DnsMode.IPV4 to valid else DnsMode.AUTO to emptyList()
        }
        DnsMode.IPV6 -> {
            val pair = if (config.presetId == CUSTOM_ID_IPV6) {
                listOf(config.customIpv6Primary.trim(), config.customIpv6Secondary.trim())
            } else {
                val p = presetById(config.presetId)
                listOf(p?.primary.orEmpty(), p?.secondary.orEmpty())
            }
            val valid = pair.filter { isValidIpv6(it) }.distinct()
            if (valid.isNotEmpty()) DnsMode.IPV6 to valid else DnsMode.AUTO to emptyList()
        }
    }

    fun summaryLabel(config: DnsConfig): String {
        val (mode, endpoints) = activeEndpoints(config)
        if (mode == DnsMode.AUTO || endpoints.isEmpty()) return "AUTO"
        return "${mode.name}: ${endpoints.joinToString(", ")}"
    }

    /** Builds a minimal RFC 1035 DNS query wire message with RD=1. */
    fun buildQueryPacket(domain: String, qtype: Int = QTYPE_A, txId: Int = 0x1A2B): ByteArray {
        val out = ByteArrayOutputStream(64)
        out.write((txId shr 8) and 0xFF)
        out.write(txId and 0xFF)
        // Flags: RD = 1
        out.write(0x01)
        out.write(0x00)
        // QDCOUNT = 1, ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
        out.write(0x00); out.write(0x01)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)

        val clean = domain.trim().trimEnd('.')
        if (clean.isNotEmpty()) {
            for (label in clean.split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                val len = bytes.size.coerceAtMost(63)
                out.write(len)
                out.write(bytes, 0, len)
            }
        }
        out.write(0x00)
        // QTYPE
        out.write((qtype shr 8) and 0xFF)
        out.write(qtype and 0xFF)
        // QCLASS = IN (1)
        out.write(0x00); out.write(0x01)
        return out.toByteArray()
    }

    /** Extracts the first QNAME domain from a raw RFC 1035 DNS packet (safe bounds checks). */
    fun extractQueryDomain(packet: ByteArray): String? {
        if (packet.size < 13) return null
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        if (qdCount <= 0) return null
        val labels = mutableListOf<String>()
        var idx = 12
        var guard = 0
        while (idx < packet.size && guard < 128) {
            guard++
            val len = packet[idx].toInt() and 0xFF
            if (len == 0) break
            // Reject compression pointers in question section
            if ((len and 0xC0) != 0) return null
            idx++
            if (idx + len > packet.size) return null
            labels.add(String(packet, idx, len, Charsets.US_ASCII))
            idx += len
        }
        return if (labels.isEmpty()) null else labels.joinToString(".").lowercase(Locale.US)
    }

    /** Synthesizes a valid RFC 1035 NXDOMAIN/NOERROR response copying the original question section. */
    fun buildSyntheticResponse(query: ByteArray, rcode: Int): ByteArray {
        if (query.size < 12) return ByteArray(0)
        // Locate end of QNAME + QTYPE + QCLASS
        var idx = 12
        while (idx < query.size) {
            val len = query[idx].toInt() and 0xFF
            if (len == 0) {
                idx += 5 // null byte + QTYPE(2) + QCLASS(2)
                break
            }
            if ((len and 0xC0) != 0) {
                idx += 6 // pointer(2) + QTYPE(2) + QCLASS(2)
                break
            }
            idx += 1 + len
        }
        val copyLen = idx.coerceIn(12, query.size)
        val resp = query.copyOf(copyLen)
        // QR=1, Opcode=0, AA=0, TC=0, RD=original RD
        val rd = query[2].toInt() and 0x01
        resp[2] = (0x80 or rd).toByte()
        // RA=1, Z=0, RCODE
        resp[3] = (0x80 or (rcode and 0x0F)).toByte()
        // ANCOUNT=0, NSCOUNT=0, ARCOUNT=0
        resp[6] = 0; resp[7] = 0
        resp[8] = 0; resp[9] = 0
        resp[10] = 0; resp[11] = 0
        return resp
    }

    /** Parses RCODE and IPv4/IPv6 answer addresses from an RFC 1035 response packet. */
    fun parseResponseAddresses(packet: ByteArray): Pair<Int, List<String>> {
        if (packet.size < 12) return 2 to emptyList()
        val rcode = packet[3].toInt() and 0x0F
        val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
        var idx = 12

        fun skipName(): Boolean {
            var guard = 0
            while (idx < packet.size && guard < 128) {
                guard++
                val len = packet[idx].toInt() and 0xFF
                if (len == 0) {
                    idx++
                    return true
                }
                if ((len and 0xC0) == 0xC0) {
                    idx += 2
                    return idx <= packet.size
                }
                idx += 1 + len
            }
            return false
        }

        repeat(qdCount) {
            if (!skipName()) return rcode to emptyList()
            idx += 4
            if (idx > packet.size) return rcode to emptyList()
        }

        val addrs = mutableListOf<String>()
        repeat(anCount) {
            if (!skipName() || idx + 10 > packet.size) return rcode to addrs
            val type = ((packet[idx].toInt() and 0xFF) shl 8) or (packet[idx + 1].toInt() and 0xFF)
            val rdLen = ((packet[idx + 8].toInt() and 0xFF) shl 8) or (packet[idx + 9].toInt() and 0xFF)
            idx += 10
            if (idx + rdLen > packet.size) return rcode to addrs
            if (type == QTYPE_A && rdLen == 4) {
                val ip = "${packet[idx].toInt() and 0xFF}.${packet[idx + 1].toInt() and 0xFF}." +
                    "${packet[idx + 2].toInt() and 0xFF}.${packet[idx + 3].toInt() and 0xFF}"
                addrs.add(ip)
            } else if (type == QTYPE_AAAA && rdLen == 16) {
                val parts = (0 until 8).map { g ->
                    val off = idx + g * 2
                    val v = ((packet[off].toInt() and 0xFF) shl 8) or (packet[off + 1].toInt() and 0xFF)
                    v.toString(16)
                }
                addrs.add(parts.joinToString(":"))
            }
            idx += rdLen
        }
        return rcode to addrs
    }

    /** True when response header TC (truncated) bit is set, signaling TCP retry. */
    fun isTruncated(packet: ByteArray): Boolean =
        packet.size >= 4 && (packet[2].toInt() and 0x02) != 0
}
