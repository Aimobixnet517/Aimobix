package io.aimobix.vpn.engine.psiphon

import android.util.Base64
import java.io.*
import java.net.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Translate the SDK's authenticated SOCKS5 CONNECT to a verified TLS proxy. */
internal class SecureProxy(private val endpoint: URI) : Closeable {
    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val token = UUID.randomUUID().toString()
    val url = "socks5://aim:$token@127.0.0.1:${listener.localPort}"
    private val pool = Executors.newCachedThreadPool()
    private val permits = Semaphore(32)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()

    init {
        pool.execute {
            while (!listener.isClosed) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                if (!permits.tryAcquire()) { client.close(); continue }
                sockets.add(client)
                runCatching {
                    pool.execute {
                        val remote = Socket()
                        sockets.add(remote)
                        try {
                            if (!listener.isClosed) runCatching { client.use { remote.use { bridge(client, remote) } } }
                        } finally {
                            runCatching { client.close() }
                            runCatching { remote.close() }
                            sockets.remove(client)
                            sockets.remove(remote)
                            permits.release()
                        }
                    }
                }.onFailure { client.close(); sockets.remove(client); permits.release() }
            }
        }
    }

    private fun bridge(client: Socket, remote: Socket) {
        client.soTimeout = 10000
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        fun byte() = input.readUnsignedByte()
        fun block(n: Int = byte()) = ByteArray(n).also { input.readFully(it) }
        check(byte() == 5 && 2.toByte() in block())
        output.write(byteArrayOf(5,2))
        check(byte() == 1 && String(block()) == "aim" && String(block()) == token)
        output.write(byteArrayOf(1,0))
        check(byte() == 5 && byte() == 1 && byte() == 0)
        val host = when (byte()) {
            1 -> InetAddress.getByAddress(block(4)).hostAddress
            4 -> "[" + InetAddress.getByAddress(block(16)).hostAddress + "]"
            3 -> String(block(), Charsets.US_ASCII).also { check(it.matches(Regex("[a-zA-Z0-9._-]+"))) }
            else -> error("Invalid address")
        }
        val target = "$host:${input.readUnsignedShort()}"
        remote.connect(InetSocketAddress(endpoint.host,endpoint.port),10000)
        remote.soTimeout = 15000
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val tls = factory.createSocket(remote, endpoint.host, endpoint.port, true) as SSLSocket
        tls.use {
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            val auth = endpoint.userInfo?.let {
                "Proxy-Authorization: Basic " + Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP) + "\r\n"
            }.orEmpty()
            tls.outputStream.write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n$auth\r\n".toByteArray())
            val incoming = tls.inputStream.buffered()
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                val ch = incoming.read()
                check(ch >= 0 && header.length < 16384)
                header.append(ch.toChar())
            }
            check(header.startsWith("HTTP/1.1 200 ") || header.startsWith("HTTP/1.0 200 "))
            output.write(byteArrayOf(5,0,0,1,0,0,0,0,0,0))
            client.soTimeout = 0
            tls.soTimeout = 0
            pool.execute { runCatching { input.copyTo(tls.outputStream) }; runCatching { remote.close() } }
            incoming.copyTo(output)
        }
    }

    override fun close() {
        listener.close()
        sockets.forEach { runCatching { it.close() } }
        pool.shutdownNow()
    }
}
