package io.aimobix.vpn.engine.openvpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Unit tests for the TunnelBear OpenVPN method: .ovpn self-containment
 * parsing, zip bundle handling, and the credential-response classifier
 * (the network layer itself is exercised only through these pure functions).
 */
class TunnelBearOpenVpnTest {

    private val caPem = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
    private val keyPem = "-----BEGIN PRIVATE KEY-----\nMIIK\n-----END PRIVATE KEY-----"
    private val certPem = "-----BEGIN CERTIFICATE-----\nMIIC\n-----END CERTIFICATE-----"
    private val validCaPem = """
        -----BEGIN CERTIFICATE-----
        MIIDFTCCAf2gAwIBAgIUMDiXBMQ0S7RcsadfRAec8DSMrFEwDQYJKoZIhvcNAQEL
        BQAwGjEYMBYGA1UEAwwPQWltb2JpeCBUZXN0IENBMB4XDTI2MTIxODIzNDAyNFoX
        DTM2MTIxNTIzNDAyNFowGjEYMBYGA1UEAwwPQWltb2JpeCBUZXN0IENBMIIBIjAN
        BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA5RqUSG53l3pSFRyWcczqrWaNH3xg
        P6TF9wxg5OdJN5r3YA6K/PE7DW5G8w42fUD6LSdUCZSChrULlWDSPcJhGC5Tw/WO
        UBaei488ClS0OBhLtiNoBLow5Qgttoch/30TAUuHNNqaMrObJGh9BBoOeYbEreXS
        PwbYMkr8K/FJ1wFdxtG0ArLK766pZxgGg2pIS5oe+rVCqoMmu7BextGeKqeduelC
        Phls5/Bpyvri7ZOnWjZoWkt0lxR/BeJst648shH8q1YE5RWLYXYdSRgXD24DKQnT
        gHL2u5qleMoc7YeIhsoEKHg1leSTxJDoC7cs7azdW8txNMP9d9auJieJXwIDAQAB
        o1MwUTAdBgNVHQ4EFgQUwAIwkIIqbII2Qn82994eYjbLWUYwHwYDVR0jBBgwFoAU
        wAIwkIIqbII2Qn82994eYjbLWUYwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0B
        AQsFAAOCAQEAsWsDjoao/dX1/D8MIJisJUwyRtA9wLA5CRQ1iwjHp5j0sb810Rwb
        EkHzsdAycWtQz6VCMG2XWk5dn52tZTyzGjW9OC94yi/IHIL/ILrvLl4VcXSNjWgX
        pMK08p6jPodVsd69GojNCefFA8TT5BVphwfv6IGSxaU/9s5H6gmZJ0VP3uAic2jB
        a5IATifpCKnenBnQEl4FvmHtY3C/Y6eynj7OlDa+OS+9Vi4X4GGEQlR/oQ+tBn78
        TX96ZDOQcvm+9s/G+t5hAxq3rzilXyq08P4FhDzhDVsIP6nR6OlCOpHZ9/82M44q
        8T2XRl4XHoAG78lgDCDIepDGgTxU5s5SLw==
        -----END CERTIFICATE-----
    """.trimIndent()

    private fun sampleOvpn(): String = """
        client
        dev tun
        proto udp
        remote de.lazerpenguin.com 443
        remote-cert-tls server
        cipher AES-256-GCM
        auth SHA256
        auth-user-pass
        ca CACertificate.crt
        cert UserCertificate.crt
        key PrivateKey.key
        redirect-gateway def1
        """.trimIndent()

    private fun resource(path: String): String =
        javaClass.getResourceAsStream("/$path")
            ?.bufferedReader(Charsets.US_ASCII)
            ?.use { it.readText() }
            ?: error("Missing test resource: $path")

    // ------------------------------------------------------- inlining

    @Test
    fun `inlineCompanionFiles embeds ca cert and key as pem blocks`() {
        val out = TunnelBearProfileParser.inlineCompanionFiles(
            sampleOvpn(),
            mapOf(
                "CACertificate.crt" to caPem,
                "UserCertificate.crt" to certPem,
                "PrivateKey.key" to keyPem,
            ),
        )
        assertTrue(out.contains("<ca>\n$caPem\n</ca>"))
        assertTrue(out.contains("<cert>\n$certPem\n</cert>"))
        assertTrue(out.contains("<key>\n$keyPem\n</key>"))
        assertFalse(out.contains("ca CACertificate.crt"))
        assertFalse(out.contains("key PrivateKey.key"))
        // Untouched directives remain intact.
        assertTrue(out.contains("remote de.lazerpenguin.com 443"))
        assertTrue(out.contains("auth-user-pass"))
    }

    @Test
    fun `inlineCompanionFiles keeps profiles without companion directives untouched`() {
        val plain = "client\ndev tun\nremote x.example 443\nauth-user-pass\n"
        val out = TunnelBearProfileParser.inlineCompanionFiles(plain, emptyMap())
        assertEquals(plain, out)
    }

    @Test
    fun `inlineCompanionFiles fails loudly when a companion file is missing`() {
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            TunnelBearProfileParser.inlineCompanionFiles(sampleOvpn(), mapOf("CACertificate.crt" to caPem))
        }
        assertTrue(thrown.message!!.contains("UserCertificate.crt"))
        assertTrue(thrown.message!!.contains("PrivateKey.key"))
    }

    // ------------------------------------------------------- zip parsing

    @Test
    fun `parseZipEntries builds self-contained profiles and skips companions`() {
        val entries = mapOf(
            "TunnelBear Germany.ovpn" to sampleOvpn(),
            "TunnelBear France.ovpn" to sampleOvpn().replace("de.", "fr."),
            "CACertificate.crt" to caPem,
            "UserCertificate.crt" to certPem,
            "PrivateKey.key" to keyPem,
            "README.txt" to "ignore me",
        )
        val profiles = TunnelBearProfileParser.parseZipEntries(entries)
        assertEquals(2, profiles.size)
        // Sorted by country name.
        assertEquals("france", profiles[0].tag)
        assertEquals("France", profiles[0].country)
        assertEquals("germany", profiles[1].tag)
        assertEquals("Germany", profiles[1].country)
        assertEquals("DE", profiles[1].countryCode)
        assertTrue(profiles[1].content.contains("<ca>"))
        assertTrue(profiles[1].content.contains("fr.lazerpenguin.com").not())
        assertTrue(profiles[1].content.contains("de.lazerpenguin.com"))
    }

    @Test
    fun `parseZipEntries skips profiles with missing companions instead of shipping broken configs`() {
        val entries = mapOf(
            "TunnelBear Broken.ovpn" to sampleOvpn(),  // companions absent
            "TunnelBear Good.ovpn" to "client\nremote good.example 443\nauth-user-pass\n",
        )
        val profiles = TunnelBearProfileParser.parseZipEntries(entries)
        assertEquals(1, profiles.size)
        assertEquals("good", profiles[0].tag)
    }

    @Test
    fun `parseZipEntries skips macOS AppleDouble and __MACOSX junk entries`() {
        // The official macOS ZIP ships Finder junk whose names also end in .ovpn —
        // accepting them made the app select "._TunnelBear New Zealand" and the
        // OpenVPN3 core failed eval_config (code 2) on every connect attempt.
        val entries = mapOf(
            "._TunnelBear New Zealand.ovpn" to "\u0000\u0005\u0016\u0007binary-junk",
            "__MACOSX/TunnelBear Germany.ovpn" to "_resource-fork-comment",
            "TunnelBear Germany.ovpn" to sampleOvpn(),
            "TunnelBear New Zealand.ovpn" to sampleOvpn().replace("de.", "nz."),
            "CACertificate.crt" to caPem,
            "UserCertificate.crt" to certPem,
            "PrivateKey.key" to keyPem,
        )
        val profiles = TunnelBearProfileParser.parseZipEntries(entries)
        assertEquals(2, profiles.size)
        assertTrue(profiles.none { it.tag.startsWith("._") || it.country.startsWith("._") })
        assertTrue(profiles.all { TunnelBearProfileParser.isValidProfileContent(it.content) })
        // Deduped by tag: the junk twin must not shadow or duplicate the real profile.
        assertEquals(listOf("germany", "new-zealand"), profiles.map { it.tag })
    }

    @Test
    fun `parseZipEntries normalizes unsupported legacy options for OpenVPN3`() {
        val legacy = """
            client
            remote italy.example 443
            cipher AES-256-CBC
            keysize 256
            persist-key
            persist-tun
            persist-key,persist-tun
            ns-cert-type server
        """.trimIndent()
        val profile = TunnelBearProfileParser.parseZipEntries(
            mapOf("TunnelBear Italy.ovpn" to legacy),
        ).single()
        assertTrue(profile.content.contains("remote-cert-tls server"))
        assertTrue(profile.content.contains("cipher AES-256-CBC"))
        assertFalse(profile.content.lineSequence().any { line ->
            val directive = line.trim()
            directive.startsWith("ns-cert-type ") ||
                directive.startsWith("keysize ") ||
                directive.startsWith("persist-key") ||
                directive.startsWith("persist-tun")
        })

        // Previously saved profiles pass through the same compatibility upgrade when read.
        val cachedProfile = TunnelBearProfileParser.normalizeForOpenVpn3(legacy)
        assertTrue(cachedProfile.contains("remote-cert-tls server"))
        assertTrue(cachedProfile.contains("cipher AES-256-CBC"))
        assertFalse(cachedProfile.lineSequence().any { line ->
            val directive = line.trim()
            directive.startsWith("ns-cert-type ") ||
                directive.startsWith("keysize ") ||
                directive.startsWith("persist-key") ||
                directive.startsWith("persist-tun")
        })
        assertEquals(cachedProfile, TunnelBearProfileParser.normalizeForOpenVpn3(cachedProfile))

        // If a bundle contains both forms, preserve one modern peer check rather than duplicating it.
        val both = "$legacy\nremote-cert-tls server"
        val normalizedBoth = TunnelBearProfileParser.parseZipEntries(
            mapOf("TunnelBear Italy.ovpn" to both),
        ).single().content
        assertEquals(
            1,
            normalizedBoth.lineSequence().count { it.trim() == "remote-cert-tls server" },
        )
    }

    @Test
    fun `compression compatibility allows asymmetric mode only when profile requires it`() {
        assertEquals(
            "asym",
            TunnelBearProfileParser.compressionModeForOpenVpn3(
                """
                    client
                    remote de.lazerpenguin.com 443
                    comp-lzo
                """.trimIndent(),
            ),
        )
        assertEquals(
            "asym",
            TunnelBearProfileParser.compressionModeForOpenVpn3(
                """
                    client
                    remote vpn.example 443
                    compress lz4-v2
                """.trimIndent(),
            ),
        )
        assertEquals(
            "",
            TunnelBearProfileParser.compressionModeForOpenVpn3(
                """
                    client
                    remote vpn.example 443
                    compress stub-v2
                """.trimIndent(),
            ),
        )
        assertEquals(
            "",
            TunnelBearProfileParser.compressionModeForOpenVpn3(
                """
                    client
                    remote vpn.example 443
                    comp-lzo no
                """.trimIndent(),
            ),
        )
        assertEquals(
            "asym",
            TunnelBearProfileParser.compressionModeForOpenVpn3(
                """
                    client
                    remote DE.LAZERPENGUIN.COM 443
                """.trimIndent(),
            ),
        )
        assertEquals(
            "",
            TunnelBearProfileParser.compressionModeForOpenVpn3(
                """
                    client
                    remote de.lazerpenguin.com 443
                    comp-lzo no
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `isValidProfileContent rejects binary and remote-less profiles`() {
        assertTrue(TunnelBearProfileParser.isValidProfileContent(sampleOvpn()))
        assertFalse(TunnelBearProfileParser.isValidProfileContent("\u0000\u0005\u0016\u0007junk"))
        assertFalse(TunnelBearProfileParser.isValidProfileContent("client\ndev tun\n"))
        assertFalse(TunnelBearProfileParser.isValidProfileContent(""))
    }

    @Test
    fun `countryFromFileName handles ovpn and ovpn-txt suffixes`() {
        assertEquals("Taiwan", TunnelBearProfile.countryFromFileName("TunnelBear Taiwan.ovpn.txt"))
        assertEquals("Latvia", TunnelBearProfile.countryFromFileName("TunnelBear Latvia.ovpn"))
        assertEquals("germany", TunnelBearProfile.tagFromFileName("TunnelBear Germany.ovpn"))
        assertEquals("new-zealand", TunnelBearProfile.tagFromFileName("TunnelBear New Zealand.ovpn"))
    }

    @Test
    fun `countryCodeFromCountry supplies ISO flags for profile names`() {
        assertEquals("NZ", TunnelBearProfile.countryCodeFromCountry("New Zealand"))
        assertEquals("KR", TunnelBearProfile.countryCodeFromCountry("South Korea"))
        assertEquals("GB", TunnelBearProfile.countryCodeFromCountry("UK"))
        assertEquals("", TunnelBearProfile.countryCodeFromCountry("Unknown Region"))
    }

    @Test
    fun `readZip extracts text entries from a real zip archive`() {
        val bytes = ByteArrayOutputStream().use { buffer ->
            ZipOutputStream(buffer).use { zip ->
                zip.putNextEntry(ZipEntry("TunnelBear Test.ovpn"))
                zip.write("client\n".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("CACertificate.crt"))
                zip.write(caPem.toByteArray())
                zip.closeEntry()
            }
            buffer.toByteArray()
        }
        val entries = TunnelBearApiClient.readZip(bytes)
        assertEquals(setOf("TunnelBear Test.ovpn", "CACertificate.crt"), entries.keys)
        assertEquals("client\n", entries["TunnelBear Test.ovpn"])
        assertEquals(caPem, entries["CACertificate.crt"])
    }

    @Test
    fun `readZip preserves macOS archive paths so resource forks cannot replace the CA`() {
        val profile = "client\nremote de.example 443\nca CACertificate.crt\n"
        val badResourceFork = caPem.replace("MIIB", "NOT_THE_CA")
        val archiveEntries = linkedMapOf(
            "TunnelBear Germany.ovpn" to profile,
            "CACertificate.crt" to caPem,
            "__MACOSX/TunnelBear Germany.ovpn" to "resource-fork text without a remote",
            "__MACOSX/CACertificate.crt" to badResourceFork,
            "._TunnelBear Germany.ovpn" to "\u0000\u0005\u0016\u0007binary-junk",
        )
        val bytes = ByteArrayOutputStream().use { buffer ->
            ZipOutputStream(buffer).use { zip ->
                archiveEntries.forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
            buffer.toByteArray()
        }

        val entries = TunnelBearApiClient.readZip(bytes)
        assertTrue(entries.containsKey("__MACOSX/CACertificate.crt"))
        val profiles = TunnelBearProfileParser.parseZipEntries(entries)
        assertEquals(1, profiles.size)
        assertTrue(profiles.single().content.contains("<ca>\n$caPem\n</ca>"))
        assertFalse(profiles.single().content.contains("NOT_THE_CA"))
    }

    @Test
    fun `migrates only the known expired TunnelBear CA to the pinned community-mirror CA`() {
        val expiredCa = resource("tunnelbear/expired-google-ca.pem")
        val pinnedCa = resource("tunnelbear/pinned-mcafee-ca.pem")
        val oldProfile = TunnelBearProfile(
            tag = "germany",
            country = "Germany",
            content = """
                client
                remote de.lazerpenguin.com 443
                remote-cert-tls server
                <ca>
                $expiredCa
                </ca>
            """.trimIndent(),
        )

        val upgraded = TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(
            profile = oldProfile,
            replacementCaPem = pinnedCa,
            nowMs = 1_800_000_000_000L,
        )

        assertFalse(upgraded.content.contains(expiredCa.trim()))
        assertTrue(upgraded.content.contains(pinnedCa.trim()))
        val diagnostics = tunnelBearProfileTlsDiagnostics(upgraded, nowMs = 1_800_000_000_000L)
        assertTrue(diagnostics.contains("11ce915bfd11722069f116dfa587c03c7a219e29109ee4954d4b11de82f3b18b:valid:"))
        assertFalse(diagnostics.contains("6e7c12ddd3e7c73d5f5cf459d63636754177b7fd74c17eac706d3fc5f6d8ad35"))
    }

    @Test
    fun `CA migration refuses other hosts unknown CAs invalid replacement and invalid device date`() {
        val expiredCa = resource("tunnelbear/expired-google-ca.pem")
        val pinnedCa = resource("tunnelbear/pinned-mcafee-ca.pem")
        val providerProfile = TunnelBearProfile(
            tag = "germany",
            country = "Germany",
            content = "remote de.lazerpenguin.com 443\n<ca>\n$expiredCa\n</ca>",
        )

        val otherHost = providerProfile.copy(content = providerProfile.content.replace("de.lazerpenguin.com", "vpn.example.net"))
        assertEquals(
            otherHost,
            TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(otherHost, pinnedCa, 1_800_000_000_000L),
        )
        assertEquals(
            providerProfile,
            TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(
                providerProfile,
                pinnedCa.replace("MIICPT", "MIICPU"),
                1_800_000_000_000L,
            ),
        )
        assertEquals(
            providerProfile,
            TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(providerProfile, pinnedCa, 0L),
        )
        // Do not migrate before the legacy CA actually expires, even when the pinned CA is valid.
        assertEquals(
            providerProfile,
            TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(providerProfile, pinnedCa, 1_730_000_000_000L),
        )
        val unknownCa = providerProfile.copy(content = providerProfile.content.replace(expiredCa, validCaPem))
        assertEquals(
            unknownCa,
            TunnelBearProfileParser.replaceKnownExpiredTunnelBearCa(unknownCa, pinnedCa, 1_800_000_000_000L),
        )
    }

    @Test
    fun `TLS diagnostics report the configured endpoints and inline CA fingerprint`() {
        val profile = TunnelBearProfile(
            tag = "netherlands",
            country = "Netherlands",
            content = """
                client
                remote nl.example 443
                remote nl-backup.example
                <ca>
                $validCaPem
                </ca>
            """.trimIndent(),
        )

        val diagnostics = tunnelBearProfileTlsDiagnostics(profile, nowMs = 1_800_000_000_000L)
        assertTrue(diagnostics.contains("profile=netherlands"))
        assertTrue(diagnostics.contains("endpoint=nl.example:443,nl-backup.example:443"))
        assertTrue(diagnostics.contains("inline-ca=1["))
        assertTrue(Regex("[0-9a-f]{64}:valid:").containsMatchIn(diagnostics))
        assertTrue(tunnelBearProfileTlsDiagnostics(profile, nowMs = 0L).contains(":not-yet-valid:"))
        assertTrue(tunnelBearProfileTlsDiagnostics(profile, nowMs = 2_200_000_000_000L).contains(":expired:"))
    }

    @Test
    fun `TLS diagnostics flag a malformed inline CA without logging its contents`() {
        val profile = TunnelBearProfile(
            tag = "broken",
            country = "Broken",
            content = "remote broken.example 443\n<ca>\n$caPem\n</ca>",
        )
        val diagnostics = tunnelBearProfileTlsDiagnostics(profile, nowMs = 1_800_000_000_000L)
        assertTrue(diagnostics.contains("endpoint=broken.example:443"))
        assertTrue(diagnostics.contains("inline-ca=unparseable"))
        assertFalse(diagnostics.contains("MIIB"))
    }

    @Test
    fun `certificate failures explain the secure block without blaming account credentials`() {
        val message = formatTunnelBearOpenVpnFailure(
            "CERT_VERIFY_FAIL",
            "mbed TLS: SSL read error : X509 - Certificate verification failed",
        )
        assertTrue(isTunnelBearCertificateFailure("CERT_VERIFY_FAIL", "X509 - Certificate verification failed"))
        assertFalse(isTunnelBearCertificateFailure("AUTH_FAILED", "credentials rejected"))
        assertTrue(message.contains("server certificate could not be verified"))
        assertTrue(message.contains("device date/time"))
        assertTrue(message.contains("not an account-password failure"))
        assertFalse(message.contains("CERT_VERIFY_FAIL"))

        assertEquals(
            "OpenVPN: AUTH_FAILED — credentials rejected",
            formatTunnelBearOpenVpnFailure("AUTH_FAILED", "credentials rejected"),
        )
    }

    @Test
    fun `certificate failover keeps the preferred region first and caps alternatives`() {
        val profiles = listOf(
            TunnelBearProfile("germany", "Germany", "remote de.example 443"),
            TunnelBearProfile("netherlands", "Netherlands", "remote nl.example 443"),
            TunnelBearProfile("canada", "Canada", "remote ca.example 443"),
        )
        val candidates = tunnelBearConnectionCandidates(
            profiles = profiles,
            preferredTag = "netherlands",
            latencyOrder = listOf("canada", "germany", "missing", "netherlands"),
            maxCandidates = 3,
        )
        assertEquals(listOf("netherlands", "canada", "germany"), candidates.map { it.tag })
        assertEquals(1, tunnelBearConnectionCandidates(profiles, "missing", emptyList(), maxCandidates = 1).size)
    }

    // ------------------------------------------------------- credential classifier

    @Test
    fun `classifyLoginResponse detects success payload with user object`() {
        val response = """{"user":{"email":"a@b.c","uuid":"123"},"bearType":"free","fullVersionUntil":""}"""
        assertEquals(
            TunnelBearApiClient.CredentialResult.VALID,
            TunnelBearApiClient.classifyLoginResponse(response),
        )
    }

    @Test
    fun `classifyLoginResponse detects explicit rejection`() {
        assertEquals(
            TunnelBearApiClient.CredentialResult.INVALID,
            TunnelBearApiClient.classifyLoginResponse("""{"message":"Access denied"}"""),
        )
        assertEquals(
            TunnelBearApiClient.CredentialResult.INVALID,
            TunnelBearApiClient.classifyLoginResponse("Access denied"),
        )
    }

    @Test
    fun `classifyLoginResponse detects two-factor prompts as its own outcome`() {
        assertEquals(
            TunnelBearApiClient.CredentialResult.TWO_FACTOR,
            TunnelBearApiClient.classifyLoginResponse("""{"message":"Enter your verification code"}"""),
        )
        assertEquals(
            TunnelBearApiClient.CredentialResult.TWO_FACTOR,
            TunnelBearApiClient.classifyLoginResponse("""{"twoFactor":true}"""),
        )
    }

    @Test
    fun `classifyLoginResponse never guesses validity from unknown payloads`() {
        assertEquals(
            TunnelBearApiClient.CredentialResult.UNKNOWN,
            TunnelBearApiClient.classifyLoginResponse(""),
        )
        assertEquals(
            TunnelBearApiClient.CredentialResult.UNKNOWN,
            TunnelBearApiClient.classifyLoginResponse("<html>challenge page</html>"),
        )
        assertEquals(
            TunnelBearApiClient.CredentialResult.UNKNOWN,
            TunnelBearApiClient.classifyLoginResponse("""{"result":"PASS"}"""),
        )
        assertEquals(
            TunnelBearApiClient.CredentialResult.UNKNOWN,
            TunnelBearApiClient.classifyLoginResponse("""{"error":{"user":"not authenticated"}}"""),
        )
    }

    // ------------------------------------------------------- registry wiring

    @Test
    fun `TunnelBear method is registered as an available vpn tunnel`() {
        val descriptor = io.aimobix.vpn.engine.MethodRegistry.descriptorFor(
            io.aimobix.vpn.engine.openvpn.TunnelBearEngine.ID,
        )
        assertEquals("tunnelbear", descriptor.id)
        assertTrue(descriptor.isAvailable)
        assertFalse(descriptor.isComingSoon)

        val capabilities = io.aimobix.vpn.engine.MethodRegistry
            .engineFor(descriptor.id).capabilities
        assertTrue(capabilities.isVpnTunnel)
        assertFalse(capabilities.supportsEncryptedDns) // gated in Settings
        assertFalse(capabilities.supportsCustomAdBlockList) // unsupported for OpenVPN's data path
        assertFalse(capabilities.hasBuiltInAdFilter) // TunnelBear does not provide Proton NetShield
        assertTrue(capabilities.supportsSplitTunnel)
    }
}
