package io.aimobix.vpn.engine.slipnet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SlipnetProfileTest {

    /** Builds a schema-v17 style pipe-delimited payload the way sources publish it. */
    private fun uri(fields: Map<Int, String>): String {
        val list = MutableList(60) { "" }
        fields.forEach { (index, value) -> list[index] = value }
        val raw = list.joinToString("|")
        return "slipnet://" + Base64.getEncoder().withoutPadding()
            .encodeToString(raw.toByteArray(Charsets.UTF_8))
    }

    @Test fun decodesTheDocumentedFieldMap() {
        val raw = uri(
            mapOf(
                0 to "17",
                1 to "vaydns_ssh",
                2 to "Iran Freedom 01",
                3 to "t.example.com",
                7 to "NL",
                8 to "443",
                11 to "pubkey",
            ),
        )
        val profile = requireNotNull(SlipnetProfile.parse(raw, "gh-test", nowMs = 1_000L))
        assertEquals("vaydns_ssh", profile.tunnelType)
        assertEquals("Iran Freedom 01", profile.name)
        assertEquals("t.example.com", profile.domain)
        assertEquals(443, profile.port)
        assertEquals("NL", profile.cc)
        assertEquals("gh-test", profile.source)
        assertEquals(1_000L, profile.addedMs)
        assertTrue(profile.isSupportedByCli)
        assertFalse(profile.isEncrypted)
    }

    @Test fun acceptsUrlSafeAlphabetAndMissingPadding() {
        val standard = uri(mapOf(1 to "dnstt", 2 to "n?>~", 3 to "d.example.com"))
        // '>' and '?' force '+'/'/' into the standard encoding; swap them for the
        // URL-safe variants and strip padding, exactly as some channels publish.
        val urlSafe = standard.removePrefix("slipnet://")
            .replace('+', '-')
            .replace('/', '_')
            .trimEnd('=')
        val profile = requireNotNull(SlipnetProfile.parse("slipnet://$urlSafe", "tg", 5L))
        assertEquals("dnstt", profile.tunnelType)
        assertEquals("d.example.com", profile.domain)
    }

    @Test fun encryptedUrisStayOpaqueButSupported() {
        val profile = requireNotNull(SlipnetProfile.parse("slipnet-enc://AbC-dEf_123", "tg", 7L))
        assertEquals(SlipnetProfile.TYPE_ENC, profile.tunnelType)
        assertTrue(profile.isEncrypted)
        assertTrue(profile.isSupportedByCli)
        assertEquals("", profile.domain)
    }

    @Test fun rejectsUnsupportedPlainTypes() {
        // The upstream CLI answers "Use the SlipNet app" for these; Aimobix must
        // refuse them before spawning the tunnel instead of failing mid-handshake.
        listOf("ss", "slipstream_ssh", "snowflake", "naive").forEach { unsupported ->
            val profile = requireNotNull(
                SlipnetProfile.parse(uri(mapOf(1 to unsupported, 3 to "x.example")), "tg", 1L),
            )
            assertFalse("$unsupported should not be CLI-supported", profile.isSupportedByCli)
        }
    }

    @Test fun acceptsEveryTypeTheCliSwitchKnows() {
        val cliTypes = listOf(
            "dnstt", "dnstt_ssh", "sayedns", "sayedns_ssh", "vaydns", "vaydns_ssh",
            "ssh", "direct_ssh", "socks5", "direct_socks", "vless", "doh",
        )
        cliTypes.forEach { type ->
            val profile = requireNotNull(
                SlipnetProfile.parse(uri(mapOf(1 to type, 3 to "h.example")), "gh", 1L),
            )
            assertTrue("$type must be supported", profile.isSupportedByCli)
        }
    }

    @Test fun ignoresForeignSchemes() {
        assertNull(SlipnetProfile.parse("vless://uuid@host:443", "tg", 1L))
        assertNull(SlipnetProfile.parse("https://example.com", "tg", 1L))
        assertNull(SlipnetProfile.parse("", "tg", 1L))
    }

    @Test fun undecodablePayloadFallsBackToOpaqueInsteadOfDropping() {
        // A newer schema than this build knows must still be handed to the CLI,
        // which understands it; dropping it would silently shrink the list.
        val profile = requireNotNull(SlipnetProfile.parse("slipnet://not-base64-at-all!!", "tg", 1L))
        assertEquals(SlipnetProfile.TYPE_ENC, profile.tunnelType)
        assertTrue(profile.isSupportedByCli)
    }

    @Test fun idIsStableAndUriDerived() {
        val raw = uri(mapOf(1 to "dnstt", 3 to "stable.example.com"))
        val first = requireNotNull(SlipnetProfile.parse(raw, "a", 1L))
        val second = requireNotNull(SlipnetProfile.parse(raw, "b", 999L))
        assertEquals(first.id, second.id)
        assertEquals(SlipnetProfile.idOf(raw), first.id)
        assertEquals(12, first.id.length)
        assertFalse(first.id == SlipnetProfile.idOf("slipnet://other"))
    }

    @Test fun missingOptionalFieldsStayBlankInsteadOfCrashing() {
        val profile = requireNotNull(SlipnetProfile.parse(uri(mapOf(1 to "doh")), "gh", 3L))
        assertEquals("", profile.name)
        assertEquals("", profile.domain)
        assertEquals(0, profile.port)
        assertEquals("", profile.cc)
        assertTrue(profile.isSupportedByCli)
    }
}
