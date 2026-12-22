package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TorCommunityBridgesTest {
    @Test fun filtersBadAndPrivateLinesWithoutDiscardingValidEntries() {
        val valid = "obfs4 8.8.8.8:443 0123456789ABCDEF0123456789ABCDEF01234567 cert=abc iat-mode=0"
        val privateLine = "obfs4 127.0.0.1:443 0123456789ABCDEF0123456789ABCDEF01234567 cert=abc iat-mode=0"
        val result = TorBridgeCatalog.parseCommunity("$valid\nnot a bridge\n$privateLine\n$valid")
        assertEquals(1, result["obfs4"]?.size)
        assertTrue(result.getValue("obfs4").single().torrc.contains("8.8.8.8"))
    }
}
