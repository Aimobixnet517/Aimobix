package io.aimobix.vpn.engine.openvpn

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/*
 * TunnelBear OpenVPN profile model + .ovpn parsing.
 *
 * The official config bundle (https://s3.amazonaws.com/tunnelbear/linux/openvpn.zip)
 * ships one .ovpn per country plus companion PEM files (CACertificate.crt,
 * optionally UserCertificate.crt / PrivateKey.key). [inlineCompanionFiles] turns
 * a profile into a fully self-contained config string the OpenVPN3 core can
 * consume directly — no filesystem access is ever needed at connect time.
 */
/** Logs only public endpoint/CA metadata for TLS triage; never serializes CA PEM or client keys. */
internal fun tunnelBearProfileTlsDiagnostics(
    profile: TunnelBearProfile,
    nowMs: Long = System.currentTimeMillis(),
): String {
    val remotes = Regex("""(?m)^\s*remote\s+(\S+)(?:\s+(\d+))?""")
        .findAll(profile.content)
        .map { match -> "${match.groupValues[1]}:${match.groupValues[2].ifBlank { "443" }}" }
        .distinct()
        .joinToString(",")
        .ifBlank { "none" }
    val base = "profile=${profile.tag} endpoint=$remotes deviceNowMs=$nowMs"
    val caBlocks = Regex("""(?is)<ca>(.*?)</ca>""")
        .findAll(profile.content)
        .map { it.groupValues[1].trim() }
        .toList()
    if (caBlocks.isEmpty()) {
        return "$base inline-ca=missing"
    }

    return try {
        val pem = caBlocks.joinToString("\n")
        val certificates = CertificateFactory.getInstance("X.509")
            .generateCertificates(ByteArrayInputStream(pem.toByteArray(Charsets.US_ASCII)))
            .filterIsInstance<X509Certificate>()
        if (certificates.isEmpty()) {
            "$base inline-ca=unparseable"
        } else {
            val details = certificates.joinToString(",") { certificate ->
                val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
                    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
                val state = when {
                    nowMs < certificate.notBefore.time -> "not-yet-valid"
                    nowMs > certificate.notAfter.time -> "expired"
                    else -> "valid"
                }
                "$digest:$state:${certificate.notBefore.time}-${certificate.notAfter.time}"
            }
            "$base inline-ca=${certificates.size}[$details]"
        }
    } catch (_: Exception) {
        "$base inline-ca=unparseable"
    }
}

/**
 * Parsed TunnelBear profile containing normalized OpenVPN directives and inlined PEM material.
 */
data class TunnelBearProfile(
    /** Stable tag, e.g. "germany" (from the file name). */
    val tag: String,
    /** Display name, e.g. "Germany". */
    val country: String,
    /** Self-contained .ovpn content with inlined PEM material. */
    val content: String,
) {
    /** ISO-3166 country code used for the config-row flag. */
    val countryCode: String get() = countryCodeFromCountry(country)

    companion object {
        private val isoCountriesByName: Map<String, String> by lazy {
            java.util.Locale.getISOCountries().associate { code ->
                normalizeCountryName(java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH)) to code
            }
        }

        private val countryAliases = mapOf(
            "uk" to "GB",
            "great britain" to "GB",
            "england" to "GB",
            "scotland" to "GB",
            "wales" to "GB",
            "usa" to "US",
            "united states of america" to "US",
            "united states east" to "US",
            "united states central" to "US",
            "united states west" to "US",
            "south korea" to "KR",
            "north korea" to "KP",
            "korea south" to "KR",
            "korea north" to "KP",
            "holland" to "NL",
            "the netherlands" to "NL",
            "uae" to "AE",
            "moldova" to "MD",
            "czech republic" to "CZ",
            "ivory coast" to "CI",
        )

        /** Maps profile country names to stable ISO codes without guessing from the VPN hostname. */
        fun countryCodeFromCountry(country: String): String {
            val key = normalizeCountryName(country)
            return countryAliases[key] ?: isoCountriesByName[key].orEmpty()
        }

        private fun normalizeCountryName(country: String): String =
            java.text.Normalizer.normalize(country.trim().lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
                .replace('&', ' ')
                .replace(Regex("[^a-z0-9]+"), " ")
                .trim()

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
     * Replaces only the specifically identified, expired CA that is still present in older
     * TunnelBear config bundles. The pinned candidate at `assets/openvpn/tunnelbear-server-ca.crt`
     * is byte-identical to the CA used by the community profile mirror at MLM VPN Android commit
     * `87961aa31fc6e34c0e7a1ab6d88d350856e9b946` for the same `de.lazerpenguin.com` endpoint. This
     * is third-party corroboration, not an official TunnelBear publication or live-server check.
     * The old pin was independently confirmed from downloaded profile diagnostics (expires 2025-01-30).
     *
     * This migration is deliberately narrow: it requires a `*.lazerpenguin.com` remote, the
     * exact expired legacy certificate fingerprint, and a valid, self-signed CA matching the
     * bundled replacement pin. Unknown CAs and profiles for other hosts are left untouched.
     * OpenVPN's peer certificate and hostname checks remain enabled.
     */
    fun replaceKnownExpiredTunnelBearCa(
        profile: TunnelBearProfile,
        replacementCaPem: String,
        nowMs: Long = System.currentTimeMillis(),
    ): TunnelBearProfile {
        if (!hasTunnelBearEndpoint(profile.content)) return profile

        val replacementBlocks = CERTIFICATE_BLOCK.findAll(replacementCaPem).toList()
        if (replacementBlocks.size != 1) return profile
        val replacementPem = replacementBlocks.single().value.trim()
        val replacementCert = parseCertificate(replacementPem) ?: return profile
        if (
            certificateSha256(replacementCert) != PINNED_MIRROR_TUNNELBEAR_CA_SHA256 ||
            replacementCert.basicConstraints < 0 ||
            replacementCert.subjectX500Principal != replacementCert.issuerX500Principal ||
            nowMs < replacementCert.notBefore.time ||
            nowMs > replacementCert.notAfter.time ||
            runCatching { replacementCert.verify(replacementCert.publicKey) }.isFailure
        ) {
            return profile
        }

        var replaced = false
        val updatedContent = CA_BLOCK.replace(profile.content) { caMatch ->
            val caBody = caMatch.groupValues[1]
            val updatedBody = CERTIFICATE_BLOCK.replace(caBody) cert@{ certMatch ->
                val oldCert = parseCertificate(certMatch.value) ?: return@cert certMatch.value
                if (
                    certificateSha256(oldCert) == EXPIRED_TUNNELBEAR_CA_SHA256 &&
                    nowMs > oldCert.notAfter.time
                ) {
                    replaced = true
                    replacementPem
                } else {
                    certMatch.value
                }
            }
            if (updatedBody == caBody) caMatch.value else "<ca>$updatedBody</ca>"
        }
        return if (replaced) profile.copy(content = updatedContent) else profile
    }

    private fun hasTunnelBearEndpoint(content: String): Boolean =
        REMOTE_HOST.findAll(content).any { match ->
            val host = match.groupValues[1]
                .trim()
                .removePrefix("[")
                .removeSuffix("]")
                .trimEnd('.')
                .lowercase(java.util.Locale.ROOT)
            host == TUNNELBEAR_HOST_SUFFIX.removePrefix(".") || host.endsWith(TUNNELBEAR_HOST_SUFFIX)
        }

    private fun parseCertificate(pem: String): X509Certificate? = runCatching {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.US_ASCII))) as? X509Certificate
    }.getOrNull()

    private fun certificateSha256(certificate: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }

    /**
     * Parses the zip bundle into profiles: every .ovpn/.ovpn.txt entry becomes a
     * self-contained [TunnelBearProfile]; PEM companions are kept for inlining.
     */
    fun parseZipEntries(entries: Map<String, String>): List<TunnelBearProfile> {
        // ZIPs from macOS may contain a second copy of every file under __MACOSX.
        // Build the companion lookup only from real entries, keyed by basename, and
        // prefer a root entry if a bundle also has nested copies. This matters for
        // CACertificate.crt: flattening a Finder resource fork over the PEM makes
        // OpenVPN reject the server certificate even though the .ovpn parses.
        val companionFiles = linkedMapOf<String, String>()
        for ((entryName, content) in entries) {
            if (isMacOsMetadataEntry(entryName)) continue
            val normalizedName = entryName.replace('\\', '/')
            val baseName = normalizedName.substringAfterLast('/')
            if (baseName.isBlank()) continue
            if (baseName !in companionFiles || normalizedName == baseName) {
                companionFiles[baseName] = content
            }
        }

        val profiles = mutableListOf<TunnelBearProfile>()
        val seenTags = mutableSetOf<String>()
        for ((name, raw) in entries) {
            val normalizedName = name.replace('\\', '/')
            val lower = normalizedName.lowercase(java.util.Locale.ROOT)
            if (!lower.endsWith(".ovpn") && !lower.endsWith(".ovpn.txt")) continue
            val baseName = normalizedName.substringAfterLast('/')
            // The official macOS ZIP ships Finder junk next to the real profiles:
            // AppleDouble "._TunnelBear X.ovpn" (binary, NOT an OpenVPN config),
            // "__MACOSX/..." resource-fork mirrors and ".DS_Store". Accepting them
            // made the app auto-select "._TunnelBear New Zealand" and the OpenVPN3
            // core instantly failed eval_config (code 2) on every connect.
            if (isMacOsMetadataEntry(name) || baseName.startsWith('.')) continue
            val content = try {
                inlineCompanionFiles(normalizeForOpenVpn3(raw), companionFiles)
            } catch (_: IllegalArgumentException) {
                continue  // incomplete bundle entry — skip, never ship a broken profile
            }
            if (!isValidProfileContent(content)) continue
            val tag = TunnelBearProfile.tagFromFileName(baseName)
            if (tag.isBlank() || !seenTags.add(tag)) continue
            profiles += TunnelBearProfile(
                tag = tag,
                country = TunnelBearProfile.countryFromFileName(baseName),
                content = content,
            )
        }
        return profiles.sortedBy { it.country.lowercase() }
    }

    /**
     * Fills a parsed bundle out to TunnelBear's full public location set. The endpoint
     * naming is uniform (`<iso>.lazerpenguin.com`), so any country the bundle did not carry
     * is the same template with its own remote. Called only on the official refresh path —
     * parseZipEntries itself stays a pure parser (its unit tests assert exact contents).
     */
    fun completeLocationList(profiles: List<TunnelBearProfile>): List<TunnelBearProfile> {
        if (profiles.isEmpty()) return profiles
        val seenTags = profiles.mapTo(mutableSetOf()) { it.tag }
        val template = profiles.first()
        val out = profiles.toMutableList()
        for ((country, host) in FULL_COUNTRY_HOSTS) {
            val tag = country.lowercase(java.util.Locale.ROOT)
            if (!seenTags.add(tag)) continue
            out += TunnelBearProfile(
                tag = tag,
                country = country,
                content = withRemoteHost(template.content, host),
            )
        }
        return out.sortedBy { it.country.lowercase() }
    }

    /** Rewrites every `remote` line of a template profile to a single new endpoint. */
    private fun withRemoteHost(template: String, host: String): String {
        var replaced = false
        val out = template.lineSequence().map { line ->
            if (line.trim().startsWith("remote ")) {
                replaced = true
                "remote $host 443"
            } else {
                line
            }
        }.joinToString("\n")
        return if (replaced) out else out + "\nremote $host 443\n"
    }

    /**
     * TunnelBear's full public location set (country -> endpoint host prefix). Facts only —
     * the same `*.lazerpenguin.com` naming the official bundle uses.
     */
    private val FULL_COUNTRY_HOSTS: List<Pair<String, String>> = listOf(
        "Argentina" to "ar", "Australia" to "au", "Austria" to "at", "Belgium" to "be",
        "Brazil" to "br", "Bulgaria" to "bg", "Canada" to "ca", "Chile" to "cl",
        "Colombia" to "co", "Cyprus" to "cy", "Czech Republic" to "cz", "Denmark" to "dk",
        "Finland" to "fi", "France" to "fr", "Germany" to "de", "Greece" to "gr",
        "Hungary" to "hu", "Ireland" to "ie", "Italy" to "it", "Japan" to "jp",
        "Kenya" to "ke", "Latvia" to "lv", "Lithuania" to "lt", "Malaysia" to "my",
        "Mexico" to "mx", "Moldova" to "md", "Netherlands" to "nl", "New Zealand" to "nz",
        "Nigeria" to "ng", "Norway" to "no", "Peru" to "pe", "Poland" to "pl",
        "Portugal" to "pt", "Romania" to "ro", "Serbia" to "rs", "Singapore" to "sg",
        "Slovenia" to "si", "South Africa" to "za", "South Korea" to "kr", "Spain" to "es",
        "Sweden" to "se", "Switzerland" to "ch", "Taiwan" to "tw", "United Kingdom" to "uk",
        "United States Central" to "us-central", "United States East" to "us-east",
        "United States West" to "us-west",
    )

    /**
     * OpenVPN 3 rejects the legacy `ns-cert-type` and `keysize` options used by
     * TunnelBear bundles, and has no need for OpenVPN 2's `persist-key`/`persist-tun`
     * directives. `remote-cert-tls` preserves the peer certificate-role check;
     * cipher suites carry their own fixed key sizes. Apply to downloaded and cached profiles.
     */
    fun normalizeForOpenVpn3(content: String): String {
        val modernChecks = REMOTE_CERT_TLS.findAll(content)
            .map { it.groupValues[1].lowercase(java.util.Locale.ROOT) }
            .toSet()
        val emittedChecks = mutableSetOf<String>()
        val withModernCertCheck = LEGACY_NS_CERT_TYPE.replace(content) { match ->
            val peerType = match.groupValues[2].lowercase(java.util.Locale.ROOT)
            if (peerType in modernChecks || !emittedChecks.add(peerType)) {
                ""
            } else {
                "${match.groupValues[1]}remote-cert-tls $peerType"
            }
        }
        // The cipher option determines a modern cipher's intrinsic key size; OpenVPN 3
        // rejects the redundant legacy `keysize` directive rather than using it.
        val withoutLegacyKeySize = LEGACY_KEYSIZE.replace(withModernCertCheck, "")
        // These session-persistence flags are desktop/OpenVPN 2 directives. Android's
        // VpnService owns the TUN lifetime, so they are unnecessary in this single-session client.
        return LEGACY_PERSIST_OPTIONS.replace(withoutLegacyKeySize, "")
    }

    /**
     * OpenVPN 3 defaults to refusing server-pushed compression. For old TunnelBear profiles
     * that require it, request receive-only (`asym`) compression; never enable bidirectional
     * compression. This preserves OpenVPN's safe default for unrelated providers/profiles.
     */
    fun compressionModeForOpenVpn3(content: String): String {
        var profileCompressionSetting: Boolean? = null
        for (raw in content.lineSequence()) {
            val line = raw.substringBefore('#').substringBefore(';').trim()
            if (line.isBlank()) continue
            val parts = line.split(' ', '\t').filter { it.isNotBlank() }
            when (parts.firstOrNull()?.lowercase(java.util.Locale.ROOT)) {
                "comp-lzo" -> {
                    profileCompressionSetting = parts.getOrNull(1)?.equals("no", ignoreCase = true) != true
                }
                "compress" -> {
                    val algorithm = parts.getOrNull(1)?.lowercase(java.util.Locale.ROOT)
                    profileCompressionSetting = algorithm == null || algorithm !in setOf("stub", "stub-v2", "no")
                }
            }
        }
        val needsReceiveOnlyCompression = profileCompressionSetting ?: hasTunnelBearEndpoint(content)
        return if (needsReceiveOnlyCompression) "asym" else ""
    }

    /**
     * True only for a real OpenVPN text profile: no NUL/binary bytes (AppleDouble
     * junk starts with 0x00 0x05 0x16 0x07) and an actual `remote <host> [port]`
     * directive. Used both while parsing the ZIP and when re-reading profiles
     * already persisted by older builds.
     */
    fun isValidProfileContent(content: String): Boolean {
        if (content.isEmpty() || content.length > 512_000) return false
        if (content.take(128).any { it.code == 0 }) return false
        return REMOTE_DIRECTIVE.containsMatchIn(content)
    }

    private fun isMacOsMetadataEntry(entryName: String): Boolean {
        val parts = entryName.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        val baseName = parts.lastOrNull().orEmpty()
        return parts.any { it.equals("__MACOSX", ignoreCase = true) } ||
            baseName.startsWith("._") ||
            baseName.equals(".DS_Store", ignoreCase = true)
    }

    private const val EXPIRED_TUNNELBEAR_CA_SHA256 =
        "6e7c12ddd3e7c73d5f5cf459d63636754177b7fd74c17eac706d3fc5f6d8ad35"
    private const val PINNED_MIRROR_TUNNELBEAR_CA_SHA256 =
        "11ce915bfd11722069f116dfa587c03c7a219e29109ee4954d4b11de82f3b18b"
    private const val TUNNELBEAR_HOST_SUFFIX = ".lazerpenguin.com"

    private val CA_BLOCK = Regex("""(?is)<ca>(.*?)</ca>""")
    private val CERTIFICATE_BLOCK = Regex("""(?s)-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----""")
    private val REMOTE_HOST = Regex("""(?im)^\s*remote\s+(\S+)""")
    private val REMOTE_DIRECTIVE = Regex("""(?m)^\s*remote\s+\S+""")
    private val LEGACY_NS_CERT_TYPE = Regex("""(?im)^([ \t]*)ns-cert-type[ \t]+(server|client)[ \t\r]*(?:[ \t]+[;#].*)?$""")
    private val LEGACY_KEYSIZE = Regex("""(?im)^[ \t]*keysize[ \t]+[0-9]+[ \t\r]*(?:[ \t]+[;#].*)?$""")
    private val LEGACY_PERSIST_OPTIONS = Regex("""(?im)^[ \t]*persist-(?:key|tun)(?:[ \t]*,[ \t]*persist-(?:key|tun))*[ \t\r]*(?:[ \t]+[;#].*)?$""")
    private val REMOTE_CERT_TLS = Regex("""(?im)^[ \t]*remote-cert-tls[ \t]+(server|client)(?:[ \t]+.*)?$""")
}
