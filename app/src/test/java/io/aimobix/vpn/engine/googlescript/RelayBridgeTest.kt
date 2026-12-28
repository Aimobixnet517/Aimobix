package io.aimobix.vpn.engine.googlescript

import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.InetAddress
import java.util.concurrent.FutureTask
import org.junit.Assert.*
import org.junit.Test

class RelayBridgeTest {
    private val bridge = RelayBridge()

    @Test fun hybridKeepsOriginalListenerAndAddsOnlyOneRelay() {
        val original = "socks5:\n  address: '127.0.0.1'\n  port: 19010\n  username: core\n"
        val merged = bridge.attachTo(original, 19020)
        assertTrue(merged.startsWith(original + "http-relay:\n  port: 19020\n"))
        assertTrue(merged.contains(bridge.token))
        assertTrue(runCatching { bridge.attachTo(merged, 19021) }.isFailure)
        assertTrue(runCatching { bridge.attachTo(original, 0) }.isFailure)
    }

    @Test fun unauthenticatedAndIncorrectClientsAreRejected() {
        val out = ByteArrayOutputStream()
        assertFalse(bridge.authenticate(byteArrayOf(5, 1, 0).inputStream(), out))
        assertArrayEquals(byteArrayOf(5, -1), out.toByteArray())
        out.reset()
        val attempt = byteArrayOf(5, 1, 2, 1, 5) + "relay".toByteArray() + byteArrayOf(1, 42)
        assertFalse(bridge.authenticate(attempt.inputStream(), out))
        assertArrayEquals(byteArrayOf(5, 2, 1, 1), out.toByteArray())
    }

    @Test fun localProbeNegotiatesAuthenticatedSocks() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 4000
            val task = FutureTask<Boolean> {
                server.accept().use { socket ->
                    socket.soTimeout = 4000
                    val input = java.io.DataInputStream(socket.getInputStream())
                    val out = socket.getOutputStream()
                    check(bridge.authenticate(input, out))
                    check(input.readInt() == 0x05010003)
                    input.readFully(ByteArray(input.readUnsignedByte()))
                    check(input.readUnsignedShort() == 80)
                    out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                    true
                }
            }
            Thread(task).start()
            bridge.verifyListener(server.localPort)
            assertTrue(task.get())
        }
    }
}
