package io.aimobix.vpn.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTelemetryFlowTest {

    @Test
    fun `outbound-only bytes do not mask a dead tunnel`() {
        assertFalse(hasInboundTraffic(inboundBytes = 0L, minimumInboundBytes = 2_048L))
        assertFalse(hasInboundTraffic(inboundBytes = 2_047L, minimumInboundBytes = 2_048L))
    }

    @Test
    fun `inbound app data can suppress a false stall recovery`() {
        assertTrue(hasInboundTraffic(inboundBytes = 2_048L, minimumInboundBytes = 2_048L))
        assertTrue(hasInboundTraffic(inboundBytes = 60_000L, minimumInboundBytes = 2_048L))
    }
}
