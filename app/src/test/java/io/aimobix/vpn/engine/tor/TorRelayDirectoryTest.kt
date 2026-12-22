package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TorRelayDirectoryTest {
    @Test fun parsesStatusEntries() {
        val relays = TorRelayDirectory.parseStatus(
            "r one AAAAAAAAAAAAAAAAAAAAAAAAAAA BBBBBBBBBBBBBBBBBBBBBBBBBBB 2026-01-01 00:00:00 1.2.3.4 443 0\n" +
                "s Exit Fast Running Stable Valid\nw Bandwidth=900\n" +
                "r two //////////////////////////8 2026-01-01 00:00:00 5.6.7.8 9001 0\ns Running Valid BadExit Exit\n",
        )
        assertEquals("0".repeat(40), relays[0].fingerprint)
        assertEquals("1.2.3.4", relays[0].ip)
        assertEquals(900L, relays[0].bandwidth)
        assertEquals(true, relays[0].isExit)
        assertEquals("F".repeat(40), relays[1].fingerprint)
        assertEquals(false, relays[1].isExit)
    }

    @Test fun readsCircuitStatus() {
        val status = "7 BUILT \$${"A".repeat(40)}~g,\$${"B".repeat(40)}~m PURPOSE=GENERAL\n8 EXTENDED"
        assertEquals("A".repeat(40), TorRelayDirectory.guardOf(status))
        assertEquals("EXTENDED", TorRelayDirectory.circuitState(status, "8"))
        assertNull(TorRelayDirectory.circuitState(status, "9"))
    }
}
