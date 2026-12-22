package io.aimobix.vpn.engine.tor

/** Pure parsers for Tor control-port answers (`ns/all` and `circuit-status`). */
internal object TorRelayDirectory {
    data class Relay(val fingerprint: String, val ip: String, val flags: Set<String>, val bandwidth: Long, val nickname: String = "") {
        val usable: Boolean get() = "Running" in flags && "Valid" in flags
        val isExit: Boolean get() = usable && "Exit" in flags && "BadExit" !in flags
        val isMiddle: Boolean get() = usable && "Fast" in flags && "Stable" in flags
    }

    private val ipv4 = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")

    fun parseStatus(text: String): List<Relay> {
        val out = ArrayList<Relay>()
        var fingerprint = ""
        var ip = ""
        var flags = emptySet<String>()
        var bandwidth = 0L
        var nickname = ""
        fun flush() {
            if (fingerprint.isNotEmpty() && ip.isNotEmpty()) out += Relay(fingerprint, ip, flags, bandwidth, nickname)
            fingerprint = ""; ip = ""; flags = emptySet(); bandwidth = 0L
        }
        text.lineSequence().forEach { line ->
            val parts = line.trim().split(' ')
            when (parts.firstOrNull()) {
                "r" -> {
                    flush()
                    // Full and microdescriptor entries differ in length; find the address by shape.
                    nickname = parts.getOrNull(1).orEmpty()
                    fingerprint = parts.getOrNull(2)?.let(::hexIdentity).orEmpty()
                    ip = parts.drop(3).firstOrNull { ipv4.matches(it) }.orEmpty()
                }
                "s" -> flags = parts.drop(1).toSet()
                "w" -> bandwidth = parts.firstOrNull { it.startsWith("Bandwidth=") }?.substringAfter('=')?.toLongOrNull() ?: 0L
            }
        }
        flush()
        return out
    }

    /** The unpadded base64 identity of a status entry, as upper-case hex. */
    private fun hexIdentity(base64: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        var buffer = 0
        var bits = 0
        val out = StringBuilder()
        for (c in base64.trimEnd('=')) {
            val value = alphabet.indexOf(c)
            if (value < 0) return null
            buffer = ((buffer shl 6) or value) and 0xFFFFFF
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.append("%02X".format((buffer shr bits) and 255))
            }
        }
        return out.toString().takeIf { it.length == 40 }
    }

    /** One relay of a circuit path, as `circuit-status` writes it. */
    data class Node(val fingerprint: String, val nickname: String)

    /** Paths of the built circuits that carry user streams (plain or Conflux). */
    fun userCircuits(circuitStatus: String): List<List<Node>> = circuitStatus.lineSequence()
        .map { it.trim().split(' ') }
        .filter { parts ->
            parts.size > 2 && parts[1] == "BUILT" && parts[2].startsWith("$") &&
                ("PURPOSE=GENERAL" in parts || "PURPOSE=CONFLUX_LINKED" in parts)
        }
        .map { parts ->
            parts[2].split(',').map { hop ->
                val body = hop.removePrefix("$")
                Node(body.take(40).uppercase(java.util.Locale.ROOT), body.drop(41))
            }
        }
        .toList()

    /** Entry relay of an existing circuit, so tests reuse Tor's own guard. */
    fun guardOf(circuitStatus: String): String? = userCircuits(circuitStatus).firstOrNull()?.first()?.fingerprint

    /** Status word of one circuit, or null once Tor has dropped it. */
    fun circuitState(circuitStatus: String, id: String): String? = circuitStatus.lineSequence()
        .map { it.trim().split(' ') }
        .firstOrNull { it.size > 1 && it[0] == id }
        ?.get(1)
}
