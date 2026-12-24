package io.aimobix.vpn.engine.dnsscanner

import java.io.ByteArrayOutputStream

/**
 * Zero-dependency RFC 1035 binary DNS packet encoder/decoder for ultra-fast UDP/53 probing.
 * Includes strict bounds checks and compression-pointer jump limits so malformed or malicious
 * DNS replies can never crash or infinite-loop the scanner.
 */
object DnsPacketCodec {

    const val QTYPE_A = 1
    const val QTYPE_NS = 2
    const val QTYPE_AAAA = 28
    const val QCLASS_IN = 1
    const val RCODE_NOERROR = 0
    const val RCODE_SERVFAIL = 2
    const val RCODE_NXDOMAIN = 3
    const val RCODE_REFUSED = 5
    private const val MAX_COMPRESSION_JUMPS = 16
    private const val MAX_PACKET_BYTES = 1500

    data class DnsReply(
        val transactionId: Int,
        val rcode: Int,
        val ipv4Answers: List<String>,
        val hasAnswerRecords: Boolean,
        val isTruncated: Boolean,
    )

    /** Encodes a minimal standard recursion-desired (`RD=1`) IPv4 `A` query packet. */
    fun buildQueryA(domain: String, transactionId: Int): ByteArray =
        buildQuery(domain, QTYPE_A, transactionId)

    /** Encodes a minimal standard recursion-desired (`RD=1`) query packet for any `qtype`. */
    fun buildQuery(domain: String, qtype: Int, transactionId: Int): ByteArray {
        val out = ByteArrayOutputStream(64)
        // Header (12 bytes)
        out.write((transactionId ushr 8) and 0xFF)
        out.write(transactionId and 0xFF)
        out.write(0x01) // Flags hi: RD=1
        out.write(0x00) // Flags lo
        out.write(0x00); out.write(0x01) // QDCOUNT = 1
        out.write(0x00); out.write(0x00) // ANCOUNT = 0
        out.write(0x00); out.write(0x00) // NSCOUNT = 0
        out.write(0x00); out.write(0x00) // ARCOUNT = 0

        val labels = domain.trim().trimEnd('.').split('.')
        for (rawLabel in labels) {
            if (rawLabel.isEmpty() || rawLabel.length > 63) continue
            val bytes = rawLabel.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        out.write(0x00) // Root terminator
        out.write(0x00); out.write(qtype and 0xFF)
        out.write(0x00); out.write(QCLASS_IN)
        return out.toByteArray()
    }

    /** Parses a raw UDP/53 response safely; returns `null` if truncated/corrupted. */
    fun parseReply(raw: ByteArray, length: Int = raw.size): DnsReply? {
        if (length < 12 || length > MAX_PACKET_BYTES || length > raw.size) return null
        val txId = u16(raw, 0)
        val flags = u16(raw, 2)
        val isResponse = (flags and 0x8000) != 0
        if (!isResponse) return null
        val truncated = (flags and 0x0200) != 0
        val rcode = flags and 0x000F
        val qdCount = u16(raw, 4)
        val anCount = u16(raw, 6)

        var off = 12
        repeat(qdCount) {
            off = skipName(raw, off, length) ?: return null
            if (off + 4 > length) return null
            off += 4 // QTYPE + QCLASS
        }

        val ips = mutableListOf<String>()
        var parsedAnswers = 0
        repeat(anCount) {
            off = skipName(raw, off, length) ?: return@repeat
            if (off + 10 > length) return@repeat
            val rtype = u16(raw, off)
            val rclass = u16(raw, off + 2)
            val rdLen = u16(raw, off + 8)
            off += 10
            if (off + rdLen > length) return@repeat
            parsedAnswers++
            if (rtype == QTYPE_A && rclass == QCLASS_IN && rdLen == 4) {
                val ip = "${raw[off].toInt() and 0xFF}.${raw[off + 1].toInt() and 0xFF}." +
                    "${raw[off + 2].toInt() and 0xFF}.${raw[off + 3].toInt() and 0xFF}"
                ips.add(ip)
            }
            off += rdLen
        }

        return DnsReply(
            transactionId = txId,
            rcode = rcode,
            ipv4Answers = ips,
            hasAnswerRecords = parsedAnswers > 0,
            isTruncated = truncated,
        )
    }

    private fun skipName(buf: ByteArray, startOffset: Int, limit: Int): Int? {
        var off = startOffset
        var jumps = 0
        while (off < limit) {
            val len = buf[off].toInt() and 0xFF
            if (len == 0) return off + 1
            if ((len and 0xC0) == 0xC0) {
                if (off + 1 >= limit) return null
                jumps++
                if (jumps > MAX_COMPRESSION_JUMPS) return null
                return off + 2
            }
            if ((len and 0xC0) != 0) return null
            off += 1 + len
            if (off > limit) return null
        }
        return null
    }

    private fun u16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
}
