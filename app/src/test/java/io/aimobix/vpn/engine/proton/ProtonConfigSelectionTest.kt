package io.aimobix.vpn.engine.proton

import org.junit.Assert.assertEquals
import org.junit.Test

class ProtonConfigSelectionTest {

    private fun server(tag: String, protocol: ProtonProtocol) = ProtonServer(
        tag = tag,
        name = "NL-FREE#34",
        countryCode = "NL",
        country = "Netherlands",
        city = "Amsterdam",
        entryIp = "198.51.100.34",
        exitIp = "203.0.113.34",
        publicKey = if (protocol == ProtonProtocol.WIREGUARD) "wireguard-key" else "",
        protocol = protocol,
    )

    @Test
    fun `concrete OpenVPN TCP row overrides stale WireGuard tab`() {
        val tcp = server("ovpn_tcp_NL-FREE-34", ProtonProtocol.OPENVPN_TCP)
        val selection = resolveProtonConfigSelection(
            servers = listOf(tcp),
            requestedTag = tcp.tag,
            requestedProtocolFilter = null,
            currentProtocolFilter = ProtonProtocol.WIREGUARD.key,
        )

        assertEquals(tcp.tag, selection.tag)
        assertEquals(ProtonProtocol.OPENVPN_TCP.key, selection.protocolFilter)
    }

    @Test
    fun `Auto row preserves selected OpenVPN UDP tab`() {
        val selection = resolveProtonConfigSelection(
            servers = emptyList(),
            requestedTag = ProtonConfigBuilder.AUTO_TAG,
            requestedProtocolFilter = ProtonProtocol.OPENVPN_UDP.key,
            currentProtocolFilter = ProtonProtocol.WIREGUARD.key,
        )

        assertEquals(ProtonConfigBuilder.AUTO_TAG, selection.tag)
        assertEquals(ProtonProtocol.OPENVPN_UDP.key, selection.protocolFilter)
    }

    @Test
    fun `invalid protocol filter falls back to valid current filter`() {
        val selection = resolveProtonConfigSelection(
            servers = emptyList(),
            requestedTag = ProtonConfigBuilder.AUTO_TAG,
            requestedProtocolFilter = "not-a-protocol",
            currentProtocolFilter = ProtonProtocol.OPENVPN_TCP.key,
        )

        assertEquals(ProtonProtocol.OPENVPN_TCP.key, selection.protocolFilter)
    }
}
