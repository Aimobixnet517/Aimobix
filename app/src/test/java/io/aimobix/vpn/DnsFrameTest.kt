package io.aimobix.vpn

import io.aimobix.vpn.engine.core.DnsFrame
import org.junit.Assert.*
import org.junit.Test

class DnsFrameTest {
    @Test fun onlyVirtualResolverGetsIntercepted() {
        val q = byteArrayOf(69,0,0,40,0,0,0,0,64,17,0,0,-84,19,0,1,-84,19,0,2,12,34,0,53,0,20,0,0) + ByteArray(12)
        assertTrue(DnsFrame.matches(q, q.size))
        val r = DnsFrame.reply(q, ByteArray(18))
        assertEquals(46, r.size)
        assertArrayEquals(byteArrayOf(-84,19,0,2,-84,19,0,1,0,53,12,34,0,26), r.copyOfRange(12,26))
        assertFalse(DnsFrame.matches(q, 39))
        q[19] = 3
        assertFalse(DnsFrame.matches(q, q.size))
    }
}
