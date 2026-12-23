package io.aimobix.vpn.engine.aether

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Pre-tunnel probe for `--ech auto`: does the resolver the engine will ask actually
 * answer with an `ech` parameter for the key domain? Mirrors the engine's own lookup
 * (aether dns.rs answer_ech), so a green test means the ECH connect can get its key -
 * the failure mode seen on Iranian networks (udp://1.1.1.1 blocked -> no key -> the
 * engine refuses to start the handshake at all).
 */
object EchTest {

    data class Result(val ok: Boolean, val detail: String, val ms: Long)

    /** Ready-made (label, key domain, resolver) combos; blank resolver = engine default. */
    val PRESETS: List<Triple<String, String, String>> = listOf(
        Triple("پیش‌فرض موتور", "cloudflare-ech.com", ""),
        Triple("DoH کلادفلر", "cloudflare-ech.com", "https://cloudflare-dns.com/dns-query"),
        Triple("DoH گوگل", "cloudflare-ech.com", "https://dns.google/dns-query"),
    )

    suspend fun test(domain: String, echDns: String): Result = withContext(Dispatchers.IO) {
        val host = domain.trim().ifEmpty { "cloudflare-ech.com" }
        val resolver = echDns.trim().ifEmpty { "udp://1.1.1.1" }
        val start = System.nanoTime()
        val outcome = runCatching {
            when {
                resolver.startsWith("https://") -> dohTest(resolver, host)
                resolver.startsWith("udp://") -> udpTest(resolver.removePrefix("udp://"), host)
                else -> error("unsupported resolver: $resolver")
            }
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        outcome.fold(
            onSuccess = { Result(true, it, ms) },
            onFailure = { Result(false, it.message ?: "lookup failed", ms) },
        )
    }

    /** DoH JSON: the public resolvers' application/dns-json flavour of an HTTPS query. */
    private fun dohTest(url: String, domain: String): String {
        val sep = if (url.contains('?')) '&' else '?'
        val conn = URL("$url${sep}name=$domain&type=HTTPS").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 4_000
        conn.readTimeout = 4_000
        conn.setRequestProperty("Accept", "application/dns-json")
        try {
            require(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            require(json.optInt("Status", -1) == 0) { "DNS status ${json.optInt("Status")}" }
            val answers = json.optJSONArray("Answer") ?: error("no HTTPS record for $domain")
            var found = false
            for (i in 0 until answers.length()) {
                val a = answers.getJSONObject(i)
                if (a.optInt("type") == 65 && a.optString("data").contains("ech=")) found = true
            }
            require(found) { "HTTPS record has no ech parameter" }
            return "ech key found"
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** Plain DNS type-65 over UDP - the exact shape the engine's udp:// default makes. */
    private fun udpTest(resolver: String, domain: String): String {
        val ip = resolver.substringBefore(':')
        val port = resolver.substringAfter(':', "53").toIntOrNull() ?: 53
        val query = buildQuery(domain)
        DatagramSocket().use { sock ->
            sock.soTimeout = 4_000
            sock.send(DatagramPacket(query, query.size, InetAddress.getByName(ip), port))
            val buf = ByteArray(2048)
            val reply = DatagramPacket(buf, buf.size)
            sock.receive(reply)
            return parseReply(buf, reply.length, domain)
        }
    }

    /** One question: IN HTTPS (type 65), RD set. */
    private fun buildQuery(domain: String): ByteArray {
        val qname = StringBuilder()
        domain.trim().trimEnd('.').split('.').forEach { label ->
            qname.append(label.length.toChar()).append(label)
        }
        qname.append('\u0000')
        val name = qname.toString().toByteArray(Charsets.US_ASCII)
        val out = ByteArray(12 + name.size + 4)
        out[0] = 0x12; out[1] = 0x34
        out[2] = 0x01; out[3] = 0x00
        out[5] = 0x01
        System.arraycopy(name, 0, out, 12, name.size)
        val t = 12 + name.size
        out[t] = 0x00; out[t + 1] = 0x41
        out[t + 2] = 0x00; out[t + 3] = 0x01
        return out
    }

    private fun parseReply(buf: ByteArray, len: Int, domain: String): String {
        require(len >= 12) { "short reply" }
        val rcode = buf[3].toInt() and 0x0F
        require(rcode == 0) { "DNS rcode $rcode" }
        var off = 12
        off = skipName(buf, off) + 4
        val ancount = ((buf[6].toInt() and 0xFF) shl 8) or (buf[7].toInt() and 0xFF)
        require(ancount > 0) { "no HTTPS record for $domain" }
        var found = false
        repeat(ancount) {
            require(off < len) { "truncated reply" }
            off = skipName(buf, off)
            val type = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
            off += 2
            off += 2
            off += 4
            val rdlen = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
            off += 2
            val end = off + rdlen
            if (type == 65 && end <= len) {
                var p = off + 2
                p = skipName(buf, p)
                while (p + 4 <= end) {
                    val key = ((buf[p].toInt() and 0xFF) shl 8) or (buf[p + 1].toInt() and 0xFF)
                    val vlen = ((buf[p + 2].toInt() and 0xFF) shl 8) or (buf[p + 3].toInt() and 0xFF)
                    if (key == 5 && vlen > 0 && p + 4 + vlen <= end) found = true
                    p += 4 + vlen
                }
            }
            off = end
        }
        require(found) { "HTTPS record has no ech parameter" }
        return "ech key found"
    }

    /** Skips a (possibly compressed) domain name; returns the offset after it. */
    private fun skipName(buf: ByteArray, start: Int): Int {
        var off = start
        while (off < buf.size) {
            val b = buf[off].toInt() and 0xFF
            when {
                b == 0 -> return off + 1
                b and 0xC0 == 0xC0 -> return off + 2
                else -> off += 1 + b
            }
        }
        return off
    }
}
