package io.aimobix.vpn.engine.tor

import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/** Validated bridge lines only. This parser never supplies transport executables. */
internal object TorBridgeLines {
    private const val MAX_LINES = 100
    private const val MAX_LINE_LENGTH = 2048
    private val transports = setOf("obfs4", "snowflake", "webtunnel", "meek_lite", "dnstt")
    private val fingerprint = Regex("^[0-9A-Fa-f]{40}$")
    private val parameter = Regex("^[A-Za-z][A-Za-z0-9_-]{0,63}=[A-Za-z0-9._~:/+=,@%?&\\[\\]-]{1,1024}$")

    data class Bridge(val transport: String?, val torrc: String)

    /** Throws on malformed input; never accepts additional torrc directives. */
    fun parse(text: String): List<Bridge> {
        require(text.length <= MAX_LINES * MAX_LINE_LENGTH) { "Bridge input too long" }
        val result = LinkedHashMap<String, Bridge>()
        // Bridge files commonly use Windows CRLF. Bare CR remains invalid so it
        // cannot act as an injected torrc line separator on another platform.
        val normalized = text.replace("\r\n", "\n")
        require('\r' !in normalized) { "Bare carriage return in bridge input" }
        for ((index, raw) in normalized.lineSequence().withIndex()) {
            require(raw.length <= MAX_LINE_LENGTH && raw.all { it.code in 32..126 || it == '\t' }) {
                "Invalid bridge on line ${index + 1}"
            }
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith('#')) continue
            val parts = line.split(Regex("[ \\t]+"))
            val tokens = if (parts.first().equals("Bridge", ignoreCase = true)) parts.drop(1) else parts
            require(tokens.isNotEmpty()) { "Missing bridge on line ${index + 1}" }
            val name = tokens.first().lowercase(Locale.US)
            val transport = name.takeIf { it in transports }
            val addressIndex = if (transport == null) 0 else 1
            require(tokens.size > addressIndex && validEndpoint(tokens[addressIndex])) {
                "Invalid bridge endpoint on line ${index + 1}"
            }
            val remainder = tokens.drop(addressIndex + 1)
            val hasFingerprint = remainder.firstOrNull()?.matches(fingerprint) == true
            if (transport == "obfs4") require(hasFingerprint) { "Missing bridge fingerprint on line ${index + 1}" }
            val params = if (hasFingerprint) remainder.drop(1) else remainder
            require(params.all { it.matches(parameter) }) { "Invalid bridge options on line ${index + 1}" }
            val canonical = buildList {
                if (transport != null) add(transport)
                add(tokens[addressIndex])
                if (hasFingerprint) add(remainder.first().uppercase(Locale.US))
                addAll(params)
            }.joinToString(" ")
            result.putIfAbsent(canonical, Bridge(transport, "Bridge $canonical"))
            require(result.size <= MAX_LINES) { "Too many bridge lines" }
        }
        return result.values.toList()
    }

    private fun validEndpoint(value: String): Boolean {
        val host: String
        val port: String
        if (value.startsWith('[')) {
            val end = value.indexOf(']')
            if (end < 2 || end + 1 >= value.length || value[end + 1] != ':') return false
            host = value.substring(1, end)
            port = value.substring(end + 2)
            if (':' !in host || host.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' && it != '.' }) return false
            if (runCatching { InetAddress.getByName(host) }.getOrNull() !is Inet6Address) return false
        } else {
            val separator = value.lastIndexOf(':')
            if (separator <= 0) return false
            host = value.substring(0, separator)
            port = value.substring(separator + 1)
            val octets = host.split('.')
            if (octets.size != 4 || octets.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } || (it.toIntOrNull() ?: 256) > 255 }) return false
        }
        return port.isNotEmpty() && port.length <= 5 && port.all { it in '0'..'9' } && (port.toIntOrNull() ?: 0) in 1..65535
    }
}
