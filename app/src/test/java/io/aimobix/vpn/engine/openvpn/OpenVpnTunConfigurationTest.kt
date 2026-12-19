package io.aimobix.vpn.engine.openvpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenVpnTunConfigurationTest {

    @Test
    fun `TUN parsing accepts numeric IPv4 and IPv6 without resolving hostnames`() {
        assertTrue(isValidOpenVpnTunAddress("10.8.0.2", 32, ipv6 = false))
        assertTrue(isValidOpenVpnTunAddress("2001:db8::2", 128, ipv6 = true))
        assertNull(parseOpenVpnIpLiteral("vpn.example.test"))
        assertNull(parseOpenVpnIpLiteral("256.1.1.1"))
        assertNull(parseOpenVpnIpLiteral("fe80::1%wlan0"))
    }

    @Test
    fun `TUN parser rejects address family and prefix mismatches`() {
        assertFalse(isValidOpenVpnTunAddress("10.8.0.2", 33, ipv6 = false))
        assertFalse(isValidOpenVpnTunAddress("2001:db8::2", 129, ipv6 = true))
        assertFalse(isValidOpenVpnTunAddress("10.8.0.2", 32, ipv6 = true))
        assertFalse(isValidOpenVpnTunAddress("2001:db8::2", 64, ipv6 = false))
    }

    @Test
    fun `full tunnel accepts default route or OpenVPN def1 halves only`() {
        val v4Default = listOf(Triple("0.0.0.0", 0, false))
        val v4Def1 = listOf(Triple("0.0.0.0", 1, false), Triple("128.0.0.0", 1, false))
        val v4HalfOnly = listOf(Triple("0.0.0.0", 1, false))
        val v6Default = listOf(Triple("::", 0, true))

        assertTrue(hasOpenVpnInternetRoute(v4Default, ipv6 = false))
        assertTrue(hasOpenVpnInternetRoute(v4Def1, ipv6 = false))
        assertFalse(hasOpenVpnInternetRoute(v4HalfOnly, ipv6 = false))
        assertTrue(hasOpenVpnInternetRoute(v6Default, ipv6 = true))
        assertFalse(hasOpenVpnInternetRoute(v6Default, ipv6 = false))
    }

    @Test
    fun `full tunnel TUN setup requires address routes and route for assigned family`() {
        val v4Address = listOf(Triple("10.8.0.2", 32, false))
        val v4Default = listOf(Triple("0.0.0.0", 0, false))
        val partialRoute = listOf(Triple("10.8.0.0", 24, false))

        assertEquals(
            "OpenVPN did not provide a TUN address",
            openVpnTunConfigurationError(emptyList(), v4Default, requireFullTunnelRoute = true),
        )
        assertEquals(
            "OpenVPN did not provide any TUN routes",
            openVpnTunConfigurationError(v4Address, emptyList(), requireFullTunnelRoute = true),
        )
        assertEquals(
            "OpenVPN did not install a full-tunnel IPv4 route",
            openVpnTunConfigurationError(v4Address, partialRoute, requireFullTunnelRoute = true),
        )
        assertNull(openVpnTunConfigurationError(v4Address, partialRoute, requireFullTunnelRoute = false))
        assertNull(openVpnTunConfigurationError(v4Address, v4Default, requireFullTunnelRoute = true))
    }
}
