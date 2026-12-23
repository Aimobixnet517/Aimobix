package io.aimobix.vpn.engine.slipnet

import java.security.MessageDigest

/**
 * One slipnet:// profile as published by SlipNet config sources (GitHub collectors
 * and Telegram channels). Plain URIs are base64 of pipe-delimited fields (schema
 * v17+); slipnet-enc:// payloads are encrypted by upstream and stay opaque here —
 * the bundled SlipNet CLI decrypts them itself at connect time.
 */
data class SlipnetProfile(
    val id: String,
    val uri: String,
    /** Field 1 for plain URIs, [TYPE_ENC] when the payload cannot be read. */
    val tunnelType: String,
    val name: String,
    val domain: String,
    val port: Int,
    /** Two-letter country code from field 7 when the source provides one. */
    val cc: String,
    /** Source id that last delivered this URI (for the settings list). */
    val source: String,
    val addedMs: Long,
    val lastSeenMs: Long,
) {
    val isEncrypted: Boolean get() = tunnelType == TYPE_ENC

    /** Types the bundled CLI accepts; everything else answers "Use the SlipNet app". */
    val isSupportedByCli: Boolean
        get() = isEncrypted || tunnelType in SUPPORTED_TYPES

    companion object {
        const val TYPE_ENC = "enc"

        /** Exactly the switch in SlipNet's cli/main.go — keep in sync when bumping the pin. */
        val SUPPORTED_TYPES = setOf(
            "dnstt", "dnstt_ssh",
            "sayedns", "sayedns_ssh",
            "vaydns", "vaydns_ssh",
            "ssh", "direct_ssh",
            "socks5", "direct_socks",
            "vless", "doh",
        )

        fun idOf(uri: String): String =
            MessageDigest.getInstance("SHA-1")
                .digest(uri.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(12)

        /**
         * Parses a raw URI pulled from a source. Returns null for anything that is
         * not a SlipNet scheme (vless:// and other app schemes are skipped on purpose:
         * their shape differs and a wrong guess would fail at connect anyway).
         */
        fun parse(uri: String, source: String, nowMs: Long = System.currentTimeMillis()): SlipnetProfile? {
            val clean = uri.trim()
            val id = idOf(clean)
            if (clean.startsWith("slipnet-enc://")) {
                return SlipnetProfile(
                    id = id, uri = clean, tunnelType = TYPE_ENC,
                    name = "", domain = "", port = 0, cc = "",
                    source = source, addedMs = nowMs, lastSeenMs = nowMs,
                )
            }
            if (!clean.startsWith("slipnet://")) return null
            val fields = decodeFields(clean.removePrefix("slipnet://"))
                ?: return SlipnetProfile(
                    id = id, uri = clean, tunnelType = TYPE_ENC,
                    name = "", domain = "", port = 0, cc = "",
                    source = source, addedMs = nowMs, lastSeenMs = nowMs,
                )
            fun field(index: Int): String = fields.getOrNull(index)?.trim().orEmpty()
            return SlipnetProfile(
                id = id,
                uri = clean,
                tunnelType = field(1).lowercase(),
                name = field(2),
                domain = field(3),
                port = field(8).toIntOrNull() ?: 0,
                cc = field(7).take(2),
                source = source,
                addedMs = nowMs,
                lastSeenMs = nowMs,
            )
        }

        /**
         * base64 of the field blob. Upstream mixes standard and URL-safe alphabets
         * in the wild; both spell the same values so one decoder accepts them, and
         * the CLI's own pad-fix behaviour is reproduced (trailing '=' optional).
         * Decoded by hand rather than via android.util.Base64 so the parser stays
         * pure Kotlin and unit-testable off-device.
         */
        private fun decodeFields(payload: String): List<String>? {
            val bytes = decodeBase64(payload) ?: return null
            val text = String(bytes, Charsets.UTF_8)
            if (!text.contains('|')) return null
            return text.split('|')
        }

        private fun decodeBase64(input: String): ByteArray? {
            if (input.isBlank()) return null
            val out = java.io.ByteArrayOutputStream(input.length * 3 / 4 + 3)
            var buffer = 0
            var bits = 0
            for (ch in input) {
                val value = when (ch) {
                    '+', '-' -> 62
                    '/', '_' -> 63
                    '=' -> continue
                    ' ', '\n', '\r', '\t' -> continue
                    in 'A'..'Z' -> ch - 'A'
                    in 'a'..'z' -> ch - 'a' + 26
                    in '0'..'9' -> ch - '0' + 52
                    else -> return null
                }
                buffer = (buffer shl 6) or value
                bits += 6
                if (bits >= 8) {
                    bits -= 8
                    out.write((buffer shr bits) and 0xFF)
                }
            }
            return out.toByteArray()
        }
    }
}
