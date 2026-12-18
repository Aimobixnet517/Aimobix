package io.aimobix.vpn.engine.openvpn

/**
 * TunnelBear OpenVPN profile model + .ovpn parsing.
 *
 * The official config bundle (https://s3.amazonaws.com/tunnelbear/linux/openvpn.zip)
 * ships one .ovpn per country plus companion PEM files (CACertificate.crt,
 * optionally UserCertificate.crt / PrivateKey.key). [inlineCompanionFiles] turns
 * a profile into a fully self-contained config string the OpenVPN3 core can
 * consume directly — no filesystem access is ever needed at connect time.
 */
data class TunnelBearProfile(
    /** Stable tag, e.g. "germany" (from the file name). */
    val tag: String,
    /** Display name, e.g. "Germany". */
    val country: String,
    /** Self-contained .ovpn content with inlined PEM material. */
    val content: String,
) {
    companion object {
        /** Extracts a display country from a profile file name. */
        fun countryFromFileName(fileName: String): String {
            val base = fileName
                .removeSuffix(".ovpn.txt")
                .removeSuffix(".ovpn")
                .removeSuffix(".txt")
            val withoutPrefix = base.removePrefix("TunnelBear ").trim()
            return withoutPrefix.ifBlank { base }
        }

        fun tagFromFileName(fileName: String): String =
            countryFromFileName(fileName).lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
    }
}

object TunnelBearProfileParser {

    /**
     * Inlines `ca`/`cert`/`key` companion-file directives into PEM blocks.
     * Returns the original content untouched when every referenced file is
     * already inline or the profile has no companion directives.
     *
     * @param content raw .ovpn text
     * @param companionFiles map of file name -> file bytes (text) found next to the profile
     */
    fun inlineCompanionFiles(content: String, companionFiles: Map<String, String>): String {
        val directive = Regex("""(?im)^(ca|cert|key)\s+(\S+)\s*$""")
        val missing = mutableSetOf<String>()
        val inlined = directive.replace(content) { match ->
            val kind = match.groupValues[1].lowercase()
            val fileName = match.groupValues[2]
            val pem = companionFiles[fileName]?.trim()
            if (pem == null || !pem.contains("-----BEGIN")) {
                missing += fileName
                match.value
            } else {
                "<$kind>\n$pem\n</$kind>"
            }
        }
        // Fail loudly instead of handing the core a dangling relative path.
        if (missing.isNotEmpty()) {
            throw IllegalArgumentException("Missing companion files: ${missing.joinToString()}")
        }
        return inlined
    }

    /**
     * Parses the zip bundle into profiles: every .ovpn/.ovpn.txt entry becomes a
     * self-contained [TunnelBearProfile]; PEM companions are kept for inlining.
     */
    fun parseZipEntries(entries: Map<String, ByteArray>): List<TunnelBearProfile> {
        val textEntries = entries.mapValues { (_, bytes) -> bytes.toString(Charsets.UTF_8) }
        val profiles = mutableListOf<TunnelBearProfile>()
        for ((name, raw) in textEntries) {
            val lower = name.lowercase()
            if (!lower.endsWith(".ovpn") && !lower.endsWith(".ovpn.txt")) continue
            val baseName = name.substringAfterLast('/')
            val content = try {
                inlineCompanionFiles(raw, textEntries)
            } catch (_: IllegalArgumentException) {
                continue  // incomplete bundle entry — skip, never ship a broken profile
            }
            profiles += TunnelBearProfile(
                tag = TunnelBearProfile.tagFromFileName(baseName),
                country = TunnelBearProfile.countryFromFileName(baseName),
                content = content,
            )
        }
        return profiles.sortedBy { it.country.lowercase() }
    }
}
