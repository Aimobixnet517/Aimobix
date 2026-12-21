package io.aimobix.vpn.engine.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class TorSocksProbeTest {
    @Test fun sendsDomainNameToSocksWithoutLocalResolution() {
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { listener ->
            var destination = ""
            var destinationPort = 0
            val server = thread {
                listener.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    val greeting = ByteArray(3)
                    input.readFully(greeting)
                    output.write(byteArrayOf(5, 0))
                    val request = ByteArray(5)
                    input.readFully(request)
                    assertEquals(3, request[3].toInt())
                    val host = ByteArray(request[4].toInt() and 255)
                    input.readFully(host)
                    destination = host.toString(Charsets.US_ASCII)
                    destinationPort = input.readUnsignedShort()
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 1))
                    output.flush()
                }
            }
            TorSocksProbe.connect(listener.localPort, "does-not-resolve.invalid", 443, 2000).close()
            server.join(3000)
            assertEquals("does-not-resolve.invalid", destination)
            assertEquals(443, destinationPort)
        }
    }

    @Test fun refusesBadOrMissingSocksEndpoint() {
        assertThrows(IllegalArgumentException::class.java) { TorSocksProbe.connect(0, "example.com", 443, 500) }
        assertThrows(IllegalArgumentException::class.java) { TorSocksProbe.connect(1, "example.com\r\nX", 443, 500) }
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { listener ->
            val server = thread {
                listener.accept().use { socket ->
                    val data = ByteArray(3)
                    DataInputStream(socket.getInputStream()).readFully(data)
                    socket.getOutputStream().write(byteArrayOf(5, 0xff.toByte()))
                }
            }
            assertThrows(IOException::class.java) { TorSocksProbe.connect(listener.localPort, "example.com", 443, 2000) }
            server.join(3000)
        }
    }
    @Test fun authenticatesToLoopbackListenerWithoutLocalDns() {
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { listener ->
            var gotUser = ""
            var gotPass = ""
            var gotHost = ""
            val server = thread {
                listener.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val out = socket.getOutputStream()
                    val greeting = ByteArray(3); input.readFully(greeting)
                    out.write(byteArrayOf(5, 2)); out.flush()
                    input.readUnsignedByte()
                    gotUser = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.toString(Charsets.UTF_8)
                    gotPass = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }.toString(Charsets.UTF_8)
                    out.write(byteArrayOf(1, 0)); out.flush()
                    val header = ByteArray(5); input.readFully(header)
                    gotHost = ByteArray(header[4].toInt() and 255).also { input.readFully(it) }.toString(Charsets.US_ASCII)
                    input.readUnsignedShort()
                    out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 1)); out.flush()
                }
            }
            TorSocksProbe.connect(listener.localPort, "example.invalid", 443, 2000, "user", "pass").close()
            server.join(3000)
            assertEquals("user", gotUser)
            assertEquals("pass", gotPass)
            assertEquals("example.invalid", gotHost)
        }
    }

}
