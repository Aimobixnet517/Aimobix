package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TorDnsAndRouteTest {
    private val fp = "0123456789ABCDEF0123456789ABCDEF01234567"

    @Test fun rewritesTheResolverOfADnsttBridge() {
        val bridge = TorBridgeLines.parse("dnstt 192.0.2.4:1 $fp doh=https://dns.google/dns-query pubkey=ab domain=t.example.net").single()
        val changed = TorDnstt.withResolver(bridge, TorDnstt.Resolver("udp", "178.22.122.100:53"))
        assertEquals("Bridge dnstt 192.0.2.4:1 $fp pubkey=ab domain=t.example.net udp=178.22.122.100:53", changed.torrc)
        assertEquals(TorDnstt.Resolver("udp", "178.22.122.100:53"), TorDnstt.resolverOf(changed))
    }

    @Test fun acceptsOnlyAnswersToItsOwnQuestion() {
        val query = TorDnstt.query(0x1234, "abc.t.example.net")
        assertFalse("a question is not an answer", TorDnstt.isAnswer(0x1234, query))
        val reply = query.copyOf().also { it[2] = 0x81.toByte(); it[3] = 0x80.toByte(); it[7] = 1 }
        assertTrue(TorDnstt.isAnswer(0x1234, reply))
        assertFalse(TorDnstt.isAnswer(0x1235, reply))
        val missing = reply.copyOf().also { it[3] = 0x83.toByte(); it[7] = 0 }
        assertFalse("a resolver's NXDOMAIN is not the tunnel", TorDnstt.isAnswer(0x1234, missing))
        assertTrue(TorDnstt.isAlive(0x1234, missing))
        assertFalse("refused", TorDnstt.isAlive(0x1234, reply.also { it[3] = 0x85.toByte() }))
    }

    @Test fun asksWhatAnIdleDnsttClientAsks() {
        val label = TorDnstt.pollName("t.example.net").substringBefore('.')
        // 8-byte client ID, one padding marker and 8 padding bytes: 17 bytes in base32.
        assertEquals(28, label.length)
        assertTrue(label.all { it in "abcdefghijklmnopqrstuvwxyz234567" })
    }

    @Test fun triesDifferentKindsOfResolverInTurn() {
        fun line(domain: String, resolver: String) =
            TorBridgeLines.parse("dnstt 192.0.2.4:1 $fp pubkey=ab domain=$domain $resolver").single()
        val batches = TorDnstt.batches(listOf(
            line("a.example.net", "udp=1.1.1.1:53"), line("a.example.net", "udp=8.8.8.8:53"),
            line("a.example.net", "doh=https://dns.google/dns-query"), line("b.example.net", "udp=9.9.9.9:53"),
        ))
        assertEquals(listOf(2, 1, 1), batches.map { it.size })
        assertEquals(listOf("udp", "doh", "udp"), batches.map { TorDnstt.resolverOf(it.first())?.type })
    }

    @Test fun findsCountriesInOnePass() {
        val lines = sequenceOf("# comment", "16777216,16777471,AU", "134744064,134744319,US")
        assertEquals(
            mapOf("8.8.8.8" to "US", "1.0.0.1" to "AU"),
            TorGeoIp.match(lines, listOf("8.8.8.8", "1.0.0.1", "203.0.113.1", "not an address")),
        )
    }

    @Test fun readsConfluxCircuitsAsUserCircuits() {
        val status = "3 BUILT \$${"A".repeat(40)}~entry,\$${"C".repeat(40)}~exit BUILD_FLAGS=NEED_CAPACITY PURPOSE=CONFLUX_LINKED\n" +
            "4 BUILT \$${"D".repeat(40)}~x PURPOSE=HS_CLIENT_INTRO"
        val path = TorRelayDirectory.userCircuits(status).single()
        assertEquals("entry", path.first().nickname)
        assertEquals("C".repeat(40), path.last().fingerprint)
    }

    @Test
    fun sprayLinesCoverEveryServerWithDistinctAddresses() {
        val servers = TorBridgeLines.parse(
            "dnstt 192.0.2.4:1 pubkey=aa domain=a.example doh=https://dns.google/dns-query\n" +
                "dnstt 192.0.2.4:2 pubkey=bb domain=b.example udp=9.9.9.9:53",
        )
        val lines = TorDnstt.sprayLines(servers, listOf(TorDnstt.Resolver("udp", "10.0.0.1:53"), TorDnstt.Resolver("udp", "10.0.0.2:53"), TorDnstt.Resolver("udp", "10.0.0.3:53")))
        assertEquals(30, lines.map { it.torrc.split(' ')[2] }.toSet().size)
        assertEquals(setOf("a.example", "b.example"), lines.map { TorDnstt.argument(it, "domain") }.toSet())
        assertEquals(6, lines.map { TorDnstt.argument(it, "domain") to TorDnstt.resolverOf(it) }.toSet().size)
    }
}
