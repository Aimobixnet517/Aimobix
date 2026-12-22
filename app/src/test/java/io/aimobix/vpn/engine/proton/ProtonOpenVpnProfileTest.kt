package io.aimobix.vpn.engine.proton

import io.aimobix.vpn.model.ProtonSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtonOpenVpnProfileTest {

    private fun profile(proto: String, extra: String = ""): String = """
        # Official server-specific Proton profile
        client
        proto $proto
        remote 198.51.100.21 1194
        remote [2001:db8::21] 1194
        $extra
        <ca>
        -----BEGIN CERTIFICATE-----
        MIIB
        -----END CERTIFICATE-----
        </ca>
    """.trimIndent()

    @Test
    fun `official UDP profile is validated and authentication directive is normalized`() {
        val raw = profile("udp", "auth-user-pass /private/path")
        val prepared = ProtonConfigBuilder.prepareOfficialOpenVpnProfile(raw, ProtonProtocol.OPENVPN_UDP)

        assertNotNull(prepared)
        val config = prepared!!
        assertTrue(config.contains("remote 198.51.100.21 1194"))
        assertTrue(config.contains("remote [2001:db8::21] 1194"))
        assertEquals(1, config.lineSequence().count { it.trim().equals("auth-user-pass", ignoreCase = true) })
        assertTrue(config.contains("remote-cert-tls server"))
        assertEquals(2, ProtonConfigBuilder.openVpnRemoteCount(config))
        // Blackholed remotes must rotate inside the connect budget (OpenVPN3 default is 10s).
        assertEquals(1, config.lineSequence().count { it.trim().startsWith("server-poll-timeout") })
        assertTrue(config.contains("server-poll-timeout 8"))
        assertTrue(config.endsWith(System.lineSeparator()))
    }

    @Test
    fun `existing server-poll-timeout in an official profile is preserved untouched`() {
        val raw = profile("udp", "server-poll-timeout 5")
        val prepared = ProtonConfigBuilder.prepareOfficialOpenVpnProfile(raw, ProtonProtocol.OPENVPN_UDP)!!
        assertEquals(1, prepared.lineSequence().count { it.trim().startsWith("server-poll-timeout") })
        assertTrue(prepared.contains("server-poll-timeout 5"))
    }

    @Test
    fun `official TCP profile accepts tcp client forms and keeps existing server name verification`() {
        val raw = profile(
            "tcp4-client",
            """auth-user-pass
                verify-x509-name vpn.proton.example name""".trimIndent(),
        )
        val prepared = ProtonConfigBuilder.prepareOfficialOpenVpnProfile(raw, ProtonProtocol.OPENVPN_TCP)

        assertNotNull(prepared)
        assertTrue(prepared!!.contains("proto tcp4-client"))
        assertTrue(prepared.contains("verify-x509-name vpn.proton.example name"))
        assertFalse(prepared.contains("remote-cert-tls server"))
        assertEquals(1, prepared.lineSequence().count { it.trim() == "auth-user-pass" })
    }

    @Test
    fun `official profile inserts authentication once after client when absent`() {
        val prepared = ProtonConfigBuilder.prepareOfficialOpenVpnProfile(
            profile("udp6"),
            ProtonProtocol.OPENVPN_UDP,
        )!!
        assertTrue(prepared.indexOf("client") < prepared.indexOf("auth-user-pass"))
        assertEquals(1, prepared.lineSequence().count { it.trim() == "auth-user-pass" })
    }

    @Test
    fun `profile validation rejects wrong protocol incomplete trust data and server mode`() {
        assertNull(ProtonConfigBuilder.prepareOfficialOpenVpnProfile(profile("udp"), ProtonProtocol.OPENVPN_TCP))
        assertNull(ProtonConfigBuilder.prepareOfficialOpenVpnProfile(profile("tcp-server"), ProtonProtocol.OPENVPN_TCP))
        assertNull(
            ProtonConfigBuilder.prepareOfficialOpenVpnProfile(
                profile("udp", "proto tcp-client"),
                ProtonProtocol.OPENVPN_UDP,
            ),
        )
        assertNull(
            ProtonConfigBuilder.prepareOfficialOpenVpnProfile(
                """
                    client
                    proto udp
                    remote vpn.example 1194
                    <ca>no certificate</ca>
                """.trimIndent(),
                ProtonProtocol.OPENVPN_UDP,
            ),
        )
        assertNull(ProtonConfigBuilder.prepareOfficialOpenVpnProfile(profile("udp"), ProtonProtocol.WIREGUARD))
    }

    @Test
    fun `Proton feature username suffixes are applied once`() {
        val session = ProtonSession(openVpnUsername = "account-user")
        assertEquals(
            "account-user+f1+nr",
            ProtonConfigBuilder.openVpnUsername(session, ProtonSettings(netShieldLevel = 1, moderateNat = true)),
        )
        assertEquals(
            "account-user+f2",
            ProtonConfigBuilder.openVpnUsername(session, ProtonSettings(netShieldLevel = 2, moderateNat = false)),
        )
        assertEquals(
            "account-user",
            ProtonConfigBuilder.openVpnUsername(session, ProtonSettings(netShieldLevel = 0, moderateNat = false)),
        )
        assertEquals(
            "account-user+f1",
            ProtonConfigBuilder.openVpnUsername(
                ProtonSession(openVpnUsername = "account-user+f1"),
                ProtonSettings(netShieldLevel = 2, moderateNat = true),
            ),
        )
    }
}
