package io.aimobix.vpn.service

import io.aimobix.vpn.service.ProtonTunnelService.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtonTunnelServiceRecoveryTest {

    private fun candidate(
        tag: String = "nl-free-1",
        port: Int = 51820,
        entryIp: String = "185.159.156.1",
        entryIpv6: String = "2a07:b944::106",
        transportMode: String = "auto",
        ipMode: String = "auto",
        useRelay: Boolean = true,
    ) = Candidate(
        label = "Netherlands",
        location = "🇳🇱 Netherlands",
        port = port,
        wgConf = "[Interface]\n[Peer]\nEndpoint = 127.0.0.1:12345",
        entryIp = entryIp,
        entryIpv6 = entryIpv6,
        transportMode = transportMode,
        ipMode = ipMode,
        useRelay = useRelay,
        tag = tag,
    )

    @Test
    fun alternatePortRecoveryKeepsServerAndSelectedTransportAndPrefers443() {
        val original = candidate()
        val retry = ProtonTunnelService.alternateUdpPortRecoveryCandidate(listOf(original))

        assertEquals(443, retry?.port)
        assertEquals(original.tag, retry?.tag)
        assertEquals(original.entryIp, retry?.entryIp)
        assertEquals(original.entryIpv6, retry?.entryIpv6)
        assertEquals(original.transportMode, retry?.transportMode)
        assertEquals(original.ipMode, retry?.ipMode)
        assertTrue(retry?.label.orEmpty().contains("UDP 443 retry"))
    }

    @Test
    fun alternatePortRecoverySkipsUnsupportedModesAndIpv6OnlyServersWithoutEntryIpv6() {
        assertNull(
            ProtonTunnelService.alternateUdpPortRecoveryCandidate(
                listOf(candidate(transportMode = "stealth")),
            ),
        )
        assertNull(
            ProtonTunnelService.alternateUdpPortRecoveryCandidate(
                listOf(candidate(entryIpv6 = "", ipMode = "ipv6")),
            ),
        )
        val next = candidate(tag = "de-v6", ipMode = "ipv6", port = 443)
        val retry = ProtonTunnelService.alternateUdpPortRecoveryCandidate(
            listOf(candidate(entryIpv6 = "", ipMode = "ipv6"), next),
        )
        assertEquals("de-v6", retry?.tag)
        assertEquals(4500, retry?.port)
    }

    @Test
    fun failureMessageOnlyRecommendsIpv6SyncWhenTestedConfigsLackEntryIpv6() {
        val noV6 = ProtonTunnelService.protonConnectionFailureMessage(
            candidates = listOf(candidate(entryIpv6 = "")),
            sawAnyRx = false,
            sawAnyData = false,
            physicalIpv6Available = true,
            alternateUdpPortRetried = false,
            lastFailureMsg = "No WireGuard reply",
        )
        assertTrue(noV6.contains("Sync IPv6"))

        val cachedV6ButForcedIpv4 = ProtonTunnelService.protonConnectionFailureMessage(
            candidates = listOf(candidate(ipMode = "ipv4")),
            sawAnyRx = false,
            sawAnyData = false,
            physicalIpv6Available = true,
            alternateUdpPortRetried = false,
            lastFailureMsg = "No WireGuard reply",
        )
        assertTrue(cachedV6ButForcedIpv4.contains("selected IP mode excluded"))
        assertFalse(cachedV6ButForcedIpv4.contains("Sync IPv6"))

        val importedConfig = ProtonTunnelService.protonConnectionFailureMessage(
            candidates = listOf(candidate(entryIpv6 = "", useRelay = false)),
            sawAnyRx = false,
            sawAnyData = false,
            physicalIpv6Available = null,
            alternateUdpPortRetried = false,
            lastFailureMsg = "No WireGuard reply",
        )
        assertTrue(importedConfig.contains("imported Proton config"))
        assertFalse(importedConfig.contains("Sync IPv6"))
    }

    @Test
    fun failureMessageDistinguishesNoPhysicalIpv6HandshakeOnlyAndHttpsFailure() {
        val noPhysicalV6 = ProtonTunnelService.protonConnectionFailureMessage(
            candidates = listOf(candidate()),
            sawAnyRx = false,
            sawAnyData = false,
            physicalIpv6Available = false,
            alternateUdpPortRetried = true,
            lastFailureMsg = "No WireGuard reply",
        )
        assertTrue(noPhysicalV6.contains("no usable IPv6 route"))

        val handshakeOnly = ProtonTunnelService.protonConnectionFailureMessage(
            candidates = listOf(candidate()),
            sawAnyRx = true,
            sawAnyData = false,
            physicalIpv6Available = true,
            alternateUdpPortRetried = true,
            lastFailureMsg = "Handshake reply only",
        )
        assertTrue(handshakeOnly.contains("answered the WireGuard handshake"))

        val httpsFailed = ProtonTunnelService.protonConnectionFailureMessage(
            candidates = listOf(candidate()),
            sawAnyRx = true,
            sawAnyData = true,
            physicalIpv6Available = true,
            alternateUdpPortRetried = true,
            lastFailureMsg = "HTTPS data probe failed",
        )
        assertTrue(httpsFailed.contains("HTTPS verification timed out"))
    }
}
