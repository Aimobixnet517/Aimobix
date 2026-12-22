package io.aimobix.vpn.engine.proton

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtonProbeFilterTest {

    private val wireGuard = server("wg", ProtonProtocol.WIREGUARD)
    private val openVpnUdp = server("udp", ProtonProtocol.OPENVPN_UDP)
    private val openVpnTcp = server("tcp", ProtonProtocol.OPENVPN_TCP)
    private val all = listOf(wireGuard, openVpnUdp, openVpnTcp)

    @Test
    fun `wireguard filter selects only wireguard targets`() {
        assertEquals(listOf(wireGuard), selectProtonProbeTargets(all, "wireguard"))
        assertEquals(listOf(wireGuard), selectProtonProbeTargets(all, "  WIREGUARD  "))
    }

    @Test
    fun `openvpn tab filters never include the other protocol`() {
        assertEquals(listOf(openVpnUdp), selectProtonProbeTargets(all, "openvpn_udp"))
        assertEquals(listOf(openVpnTcp), selectProtonProbeTargets(all, "openvpn_tcp"))
        assertTrue(matchesProtonProbeFilter(openVpnUdp, "openvpn_udp"))
        assertFalse(matchesProtonProbeFilter(wireGuard, "openvpn_udp"))
        assertFalse(matchesProtonProbeFilter(openVpnTcp, "openvpn_udp"))
    }

    @Test
    fun `all is explicit and blank filter safely defaults to wireguard`() {
        assertEquals(all, selectProtonProbeTargets(all, "all"))
        assertEquals(listOf(wireGuard), selectProtonProbeTargets(all, ""))
        assertEquals(listOf(wireGuard), selectProtonProbeTargets(all, "   "))
        assertTrue(selectProtonProbeTargets(all, "unknown_protocol").isEmpty())
    }

    @Test
    fun `auto ranking follows the chosen protocol set and compares all protocols by measured latency`() {
        val measuredWireGuard = wireGuard.copy(delayMs = 42)
        val measuredOpenVpnUdp = openVpnUdp.copy(delayMs = 18)
        val measuredOpenVpnTcp = openVpnTcp.copy(delayMs = 27)
        val measured = listOf(measuredWireGuard, measuredOpenVpnUdp, measuredOpenVpnTcp)

        assertEquals(
            listOf(measuredOpenVpnTcp),
            rankProtonServersForAuto(
                selectProtonProbeTargets(measured, "openvpn_tcp"),
                "openvpn_tcp",
                "auto",
                "",
                emptyList(),
            ),
        )
        assertEquals(
            listOf(measuredOpenVpnUdp, measuredOpenVpnTcp, measuredWireGuard),
            rankProtonServersForAuto(measured, "all", "auto", "", emptyList()),
        )
    }

    @Test
    fun `config item retains the exact Proton server name`() {
        val server = wireGuard.copy(name = "NL-FREE#129")
        assertEquals("NL-FREE#129", server.toConfigItem(selectedTag = "", isTesting = false).serverName)
    }

    private fun server(tag: String, protocol: ProtonProtocol) = ProtonServer(
        tag = tag,
        name = tag,
        countryCode = "NL",
        country = "Netherlands",
        city = "Amsterdam",
        entryIp = "192.0.2.1",
        exitIp = "192.0.2.2",
        publicKey = "test-key",
        protocol = protocol,
    )
}
