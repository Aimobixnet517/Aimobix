package io.aimobix.vpn.engine.tor

import java.io.DataInputStream
import java.io.IOException
import java.net.IDN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * End-to-end HTTPS reachability through a local SOCKS endpoint. This does not
 * establish Tor identity: the caller must own and verify the Tor process.
 */
internal object TorSocksProbe {
    private const val HOST = "check.torproject.org"
    private const val MAX_STATUS_BYTES = 1024

    /** HTTPS response latency in ms; never falls back to a direct socket or local DNS. */
    fun measure(socksPort: Int, timeoutMs: Int = 15_000): Long {
        val started = System.nanoTime()
        val plain = connect(socksPort, HOST, 443, timeoutMs)
        try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(plain, HOST, 443, true) as SSLSocket
            tls.use {
                it.soTimeout = timeoutMs
                val params = it.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                it.sslParameters = params
                it.startHandshake()
                val request = "HEAD /api/ip HTTP/1.1\r\nHost: $HOST\r\nConnection: close\r\n\r\n"
                it.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                it.outputStream.flush()
                val status = readStatusLine(DataInputStream(it.inputStream))
                val parts = status.split(' ', limit = 3)
                if (parts.size < 2 || (parts[0] != "HTTP/1.1" && parts[0] != "HTTP/1.0") ||
                    parts[1].length != 3 || (parts[1].toIntOrNull() ?: 0) !in 200..299) {
                    throw IOException("HTTPS probe returned a non-success status")
                }
                return ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            }
        } finally {
            runCatching { plain.close() }
        }
    }

    /** SOCKS5 domain-name request; destination DNS resolution happens at the proxy. */
    internal fun connect(socksPort: Int, hostname: String, port: Int, timeoutMs: Int): Socket {
        require(socksPort in 1..65535 && port in 1..65535 && timeoutMs in 1..120_000)
        require(hostname.none { it == '\r' || it == '\n' || it == '\u0000' })
        val name = IDN.toASCII(hostname, IDN.USE_STD3_ASCII_RULES).toByteArray(Charsets.US_ASCII)
        require(name.isNotEmpty() && name.size <= 255)
        val socket = Socket()
        try {
            socket.soTimeout = timeoutMs
            // Numeric loopback only; it cannot resolve an attacker-selected proxy host.
            socket.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), socksPort), timeoutMs)
            val output = socket.getOutputStream()
            val input = DataInputStream(socket.getInputStream())
            output.write(byteArrayOf(5, 1, 0))
            output.flush()
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0) throw IOException("SOCKS authentication rejected")
            output.write(byteArrayOf(5, 1, 0, 3, name.size.toByte()))
            output.write(name)
            output.write((port ushr 8) and 255)
            output.write(port and 255)
            output.flush()
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0 || input.readUnsignedByte() != 0) {
                throw IOException("SOCKS connect rejected")
            }
            val addressLength = when (input.readUnsignedByte()) {
                1 -> 4
                3 -> input.readUnsignedByte()
                4 -> 16
                else -> throw IOException("Invalid SOCKS response address")
            }
            if (addressLength == 0) throw IOException("Empty SOCKS response address")
            input.readFully(ByteArray(addressLength + 2))
            return socket
        } catch (failure: Throwable) {
            runCatching { socket.close() }
            throw failure
        }
    }

    private fun readStatusLine(input: DataInputStream): String {
        val bytes = ArrayList<Byte>()
        while (bytes.size < MAX_STATUS_BYTES) {
            val b = input.readUnsignedByte()
            if (b == '\n'.code) {
                if (bytes.isEmpty() || bytes.last() != '\r'.code.toByte()) throw IOException("Malformed HTTP status")
                return bytes.dropLast(1).toByteArray().toString(Charsets.US_ASCII)
            }
            if (b < 32 && b != '\r'.code || b > 126) throw IOException("Malformed HTTP status")
            bytes.add(b.toByte())
        }
        throw IOException("HTTP status too long")
    }
}
