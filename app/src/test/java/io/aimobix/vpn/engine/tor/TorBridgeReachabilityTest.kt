package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TorBridgeReachabilityTest {
    private val fp = "0123456789abcdef0123456789abcdef01234567"
    private fun bridge(line: String) = TorBridgeLines.parse(line).single()

    @Test fun probeSkipsPrivateAndDocumentationAddresses() {
        for (ip in listOf("127.0.0.1", "10.1.2.3", "169.254.1.2", "192.0.2.1", "198.51.100.1", "203.0.113.1")) {
            assertNull(TorBridgeReachability.publicEndpoint(bridge("obfs4 $ip:443 $fp")))
        }
    }

    @Test fun skipsRendezvousPlaceholdersAndAcceptsPublicTcpEndpoint() {
        assertNull(TorBridgeReachability.publicEndpoint(bridge("snowflake 192.0.2.3:1 url=https://example.org")))
        val endpoint = TorBridgeReachability.publicEndpoint(bridge("obfs4 8.8.8.8:443 $fp"))
        assertEquals("8.8.8.8", endpoint?.address?.hostAddress)
        assertEquals(443, endpoint?.port)
    }
}
