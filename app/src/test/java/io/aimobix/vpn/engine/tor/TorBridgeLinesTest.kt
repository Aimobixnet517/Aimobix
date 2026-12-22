package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TorBridgeLinesTest {
    private val fingerprint = "0123456789abcdef0123456789abcdef01234567"

    @Test fun parsesAndDeduplicates() {
        val input = "Bridge obfs4 192.0.2.1:443 $fingerprint cert=abc+/ iat-mode=0"
        val result = TorBridgeLines.parse("$input\n$input\n[2001:db8::1]:9001 $fingerprint")
        assertEquals(2, result.size)
        assertEquals("obfs4", result[0].transport)
        assertEquals(null, result[1].transport)
    }

    @Test fun acceptsCrLfButRejectsBareCr() {
        val first = "snowflake 192.0.2.3:1 ice=stun:[2001:db8::1]:3478"
        val second = "meek_lite 192.0.2.2:1 url=https://example.org"
        assertEquals(2, TorBridgeLines.parse("$first\r\n$second").size)
        assertThrows(IllegalArgumentException::class.java) { TorBridgeLines.parse("$first\r$second") }
    }

    @Test fun supportsPublishedMeekAndDnsttWithoutFingerprint() {
        val meek = "meek_lite 192.0.2.20:80 url=https://example.org front=front.example"
        val dnstt = "dnstt 192.0.2.4:1 doh=https://dns.google/dns-query pubkey=abcdef domain=example.org"
        assertEquals(listOf("meek_lite", "dnstt"), TorBridgeLines.parse("$meek\n$dnstt").map { it.transport })
    }

    @Test fun rejectsDirectivesAndMalformedBridgeLines() {
        for (line in listOf("SocksPort 0", "obfs4 192.0.2.1:443", "example.org:443", "192.0.2.1:0", "192.0.2.1:65536", "192.0.2.1:443\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { TorBridgeLines.parse(line) }
        }
    }

    @Test fun everyShippedDnsttLineParses() {
        val file = listOf("src/main/assets/tor/builtin-bridges.json", "app/src/main/assets/tor/builtin-bridges.json")
            .map { java.io.File(it) }.firstOrNull { it.exists() }
            ?: error("builtin-bridges.json not found from ${java.io.File(".").absolutePath}")
        val lines = Regex("\"(dnstt [^\"]+)\"").findAll(file.readText())
            .map { it.groupValues[1] }.toList()
        assertTrue("the shipped dnstt servers", lines.size >= 4)
        val parsed = TorBridgeLines.parse(lines.joinToString("\n"))
        assertEquals(lines.size, parsed.size)
        assertTrue(parsed.all { it.transport == "dnstt" })
    }
}
