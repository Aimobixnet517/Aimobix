package io.aimobix.vpn.engine.openvpn

/**
 * What a stored profile becomes at connect time. The stored text is never changed; these are
 * the edits the bundled core and this network need, applied fresh on every connect — the
 * connection itself is always DIRECT to the config's server (loopback relay dialing out with
 * `protect()`, no second tunnel, no proxy, no remote middleman).
 *
 *  - **The data cipher.** Some profiles name their cipher only in `data-ciphers`, which the
 *    OpenVPN3 core ignores ("Unsupported option"). It then offers GCM alone and falls back to
 *    BF-CBC, which the servers refuse — so even a handshake that got through would have had no
 *    data channel. A plain `cipher` line carries the same choice in a form the core reads.
 *  - **TCP for the split relay.** From Iran the OpenVPN handshake is cut at TLS on UDP and TCP
 *    alike (the server answers the reset, then no TLS record ever comes back). A TCP stream is
 *    what [OpenVpnSplitRelay] can reshape into misaligned segments.
 *
 * Pattern adapted from mlmvpn's ProfileRuntime (GPL-3.0), used as a reference per the
 * project's policy; this is an independent implementation.
 */
object OpenVpnLinkRuntime {
    /** Measured from Iran: TunnelBear answers OpenVPN over TCP on this port. */
    const val TUNNELBEAR_TCP_PORT = 7011
    /** Proton's OpenVPN TCP entry port. */
    const val PROTON_TCP_PORT = 443

    fun isTunnelBear(content: String): Boolean =
        REMOTE_HOST.findAll(content).any { it.groupValues[1].endsWith(".lazerpenguin.com", ignoreCase = true) }

    /**
     * @param tcp move a TunnelBear profile to TCP [TUNNELBEAR_TCP_PORT].
     * @param relayPort the loopback port of an [OpenVpnSplitRelay] that dials the server itself.
     */
    fun effective(content: String, tcp: Boolean, relayPort: Int? = null): String {
        // The file's own credentials go to the core through its API; in the config they become
        // the bare directive that tells it the server wants them.
        val raw = content.replace("\r\n", "\n").split("\n")
        val lines = mutableListOf<String>()
        var inAuth = false
        for (l in raw) {
            val t = l.trim()
            if (t == "<auth-user-pass>") {
                inAuth = true
                lines += "auth-user-pass"
                continue
            }
            if (inAuth) {
                if (t == "</auth-user-pass>") inAuth = false
                continue
            }
            lines += l
        }
        val directive = { l: String -> l.trim().substringBefore(' ').lowercase() }

        if (lines.none { directive(it) == "cipher" }) {
            val first = lines.firstOrNull { directive(it) == "data-ciphers" }
                ?.trim()?.substringAfter(' ')?.split(':')?.firstOrNull()?.trim()
            if (!first.isNullOrBlank()) lines.add("cipher $first")
        }

        val moveToTcp = (tcp && isTunnelBear(content)) || relayPort != null
        if (moveToTcp) {
            val seenRemotes = mutableSetOf<String>()
            for (i in lines.indices) {
                val t = lines[i].trim()
                when (directive(t)) {
                    "proto" -> lines[i] = "proto tcp-client"
                    "remote" -> {
                        val parts = t.split(Regex("\\s+"))
                        if (parts.size >= 2) {
                            lines[i] = if (relayPort != null) {
                                "remote 127.0.0.1 $relayPort tcp-client"
                            } else {
                                "remote ${parts[1]} $TUNNELBEAR_TCP_PORT tcp-client"
                            }
                        }
                        // Collapse duplicates the rewrite may have produced.
                        if (!seenRemotes.add(lines[i].trim()) && lines[i].trim().startsWith("remote ")) {
                            lines[i] = ""
                        }
                    }
                    "explicit-exit-notify" -> lines[i] = ""
                }
            }
        }
        // Drop the blanked-out rewrite leftovers (and any cosmetic blank lines).
        return lines.filter { it.isNotBlank() }.joinToString("\n") + "\n"
    }

    private val REMOTE_HOST = Regex("""(?m)^\s*remote\s+(\S+)""")
}
