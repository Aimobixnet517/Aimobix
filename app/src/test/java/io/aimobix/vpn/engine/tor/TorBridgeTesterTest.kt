package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TorBridgeTesterTest {
    private fun bridge(line: String) = TorBridgeLines.parse(line).single()
    private val fp = "0123456789ABCDEF0123456789ABCDEF01234567"

    @Test fun eachTransportIsReachedThroughItsOwnServer() {
        assertEquals(
            TorBridgeTester.Target.Tls("example.com", 443),
            TorBridgeTester.target(bridge("webtunnel [2001:db8::1]:443 $fp url=https://example.com/path")),
        )
        assertEquals(
            TorBridgeTester.Target.Tls("front.example", 443),
            TorBridgeTester.target(bridge("snowflake 192.0.2.3:80 $fp url=https://broker.example/ fronts=front.example,other.example")),
        )
        assertEquals(
            TorBridgeTester.Target.Tls("dns.google", 443),
            TorBridgeTester.target(bridge("dnstt 192.0.2.4:1 $fp doh=https://dns.google/dns-query domain=t.example.net")),
        )
        assertTrue(TorBridgeTester.target(bridge("obfs4 8.8.8.8:443 $fp cert=abc iat-mode=0")) is TorBridgeTester.Target.Tcp)
    }

    @Test fun labelsNameTheServer() {
        assertEquals("8.8.8.8:443 · 012345", TorBridgeTester.label(bridge("obfs4 8.8.8.8:443 $fp cert=abc iat-mode=0")))
    }
}
