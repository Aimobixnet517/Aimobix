package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TorClientConfigTest {
    private val snowflake = "snowflake 192.0.2.3:1 url=https://example.org"
    private val meek = "meek_lite 192.0.2.2:1 url=https://example.org"

    @Test fun bridgeModeRequiresEveryUsedTransport() {
        assertThrows(IllegalArgumentException::class.java) {
            TorClientConfig.bridgeConfig("$snowflake\n$meek", mapOf("snowflake" to 4000))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TorClientConfig.bridgeConfig(snowflake, mapOf("snowflake" to 0))
        }
    }

    @Test fun bridgeModeBuildsOnlyLocalPluginsAndBridgeLines() {
        val config = TorClientConfig.bridgeConfig("$snowflake\n$meek\n$snowflake", mapOf("snowflake" to 4000, "meek_lite" to 4001))
        assertEquals(listOf("UseBridges 1", "ClientTransportPlugin meek_lite socks5 127.0.0.1:4001", "ClientTransportPlugin snowflake socks5 127.0.0.1:4000", "Bridge $snowflake", "Bridge $meek"), config)
    }

    @Test fun acceptsOnlyCurrentLoopbackSocksListener() {
        assertEquals(9050, TorClientConfig.loopbackSocksPort("\"127.0.0.1:9050\""))
        assertEquals(null, TorClientConfig.loopbackSocksPort("\"192.0.2.1:9050\""))
        assertEquals(null, TorClientConfig.loopbackSocksPort("\"127.0.0.1:65536\""))
        assertEquals(null, TorClientConfig.loopbackSocksPort(null))
    }

    @Test fun directModeIsExplicit() {
        assertEquals(listOf("UseBridges 0"), TorClientConfig.directConfig())
        assertThrows(IllegalArgumentException::class.java) { TorClientConfig.bridgeConfig("", emptyMap()) }
        assertThrows(IllegalArgumentException::class.java) { TorClientConfig.bridgeConfig("SocksPort 0", emptyMap()) }
    }
}
