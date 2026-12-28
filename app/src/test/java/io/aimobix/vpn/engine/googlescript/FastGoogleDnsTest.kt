package io.aimobix.vpn.engine.googlescript

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Test

class FastGoogleDnsTest {
    private val first = InetAddress.getByName("192.0.2.1")
    private val second = InetAddress.getByName("2001:db8::1")
    private val third = InetAddress.getByName("192.0.2.2")
    private val answers = listOf(first, second, first, third)

    @Test fun fastestWinsAndUnmeasuredRemainAvailable() {
        assertEquals(listOf(second,first,third),
            FastGoogleDns.rank(answers,mapOf(first to 240L, second to 80L)))
    }

    @Test fun keepDnsOrderOnTimeoutOrTie() {
        assertEquals(answers.distinct(), FastGoogleDns.rank(answers,emptyMap()))
        assertEquals(answers.distinct(), FastGoogleDns.rank(answers,mapOf(first to 20L, second to 20L)))
    }
}
