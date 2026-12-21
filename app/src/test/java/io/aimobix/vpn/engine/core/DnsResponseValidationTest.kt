package io.aimobix.vpn.engine.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsResponseValidationTest {
    @Test
    fun checksTransactionAndResponseFlags() {
        val query = DnsConfigHelper.buildQueryPacket("example.com", txId = 0x1234)
        val reply = query.copyOf().apply { this[2] = (this[2].toInt() or 0x80).toByte() }
        assertTrue(DnsConfigHelper.isMatchingResponse(query, reply))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, query))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, reply.copyOf().apply { this[1] = 0x35 }))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, reply.copyOf().apply { this[2] = 0x89.toByte() }))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, ByteArray(11)))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, reply.copyOf().apply { this[13] = 'z'.code.toByte() }))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, reply.copyOf().apply { this[this.size - 3] = 28 }))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, reply.copyOf().apply { this[12] = 0xc0.toByte(); this[13] = 12 }))
        assertFalse(DnsConfigHelper.isMatchingResponse(query, reply.copyOf(14)))
    }
}
