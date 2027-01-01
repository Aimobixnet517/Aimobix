package io.aimobix.vpn.engine.tor

import java.io.DataInputStream
import java.io.IOException
import java.net.IDN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import org.json.JSONObject
import io.aimobix.vpn.model.IpInfo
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
    fun measure(socksPort: Int, timeoutMs: Int = 15_000, username: String? = null, password: String? = null): Long {
        val budget = (timeoutMs / 2).coerceAtLeast(1)
        return try {
            measureHost(socksPort, budget, username, password, "www.gstatic.com", "/generate_204")
        } catch (_: IOException) {
            measureHost(socksPort, budget, username, password, "cp.cloudflare.com", "/generate_204")
        }
    }

    private fun measureHost(socksPort: Int, timeoutMs: Int, username: String?, password: String?, host: String, path: String): Long {
        val started = System.nanoTime()
        val plain = connect(socksPort, host, 443, timeoutMs, username, password)
        try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(plain, host, 443, true) as SSLSocket
            tls.use {
                it.soTimeout = timeoutMs
                val params = it.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                it.sslParameters = params
                it.startHandshake()
                val request = "HEAD $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
                it.outputStream.write(request.toByteArray(Charsets.US_ASCII))
                it.outputStream.flush()
                val status = readStatusLine(DataInputStream(it.inputStream))
                val parts = status.split(' ', limit = 3)
                if (parts.size < 2 || (parts[0] != "HTTP/1.1" && parts[0] != "HTTP/1.0") ||
                    parts[1].length != 3 || parts[1] != "204") {
                    throw IOException("HTTPS probe returned a non-success status")
                }
                return ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
            }
        } finally {
            runCatching { plain.close() }
        }
    }

    /** Read the exit address only via the verified TLS endpoint and the Tor SOCKS listener. */
    fun exitIp(socksPort: Int, timeoutMs: Int = 20_000, requireTor: Boolean = true): IpInfo {
        val plain = connect(socksPort, HOST, 443, timeoutMs)
        try {
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(plain, HOST, 443, true) as SSLSocket
            tls.use { socket ->
                socket.soTimeout = timeoutMs
                socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                socket.startHandshake()
                socket.outputStream.write("GET /api/ip HTTP/1.0\r\nHost: $HOST\r\nAccept: application/json\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                socket.outputStream.flush()
                val input = DataInputStream(socket.inputStream)
                val status = readStatusLine(input).split(' ', limit = 3)
                if (status.size < 2 || status[1] != "200") throw IOException("Tor exit IP service failed")
                var total = 0
                while (true) {
                    val line = readStatusLine(input)
                    total += line.length + 2
                    if (total > 8192) throw IOException("HTTP headers too large")
                    if (line.isEmpty()) break
                    if (line.startsWith("Transfer-Encoding:", ignoreCase = true)) throw IOException("Unexpected transfer encoding")
                }
                val body = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (body.size() + count > 8192) throw IOException("HTTP body too large")
                    body.write(buffer, 0, count)
                }
                val json = JSONObject(body.toString(Charsets.UTF_8.name()))
                if (requireTor && !json.optBoolean("IsTor", false)) throw IOException("Exit IP was not identified as Tor")
                val address = json.optString("IP").trim()
                // Numeric-only parsing avoids any app-side DNS lookup.
                if (address.isEmpty() || address.any { it !in "0123456789abcdefABCDEF:." }) throw IOException("Invalid exit IP")
                val family = if (address.contains(':')) android.system.OsConstants.AF_INET6 else android.system.OsConstants.AF_INET
                val parsed = android.system.Os.inet_pton(family, address) ?: throw IOException("Invalid exit IP")
                if (parsed.isAnyLocalAddress || parsed.isLoopbackAddress || parsed.isLinkLocalAddress || parsed.isSiteLocalAddress) throw IOException("Invalid exit IP")
                return if (address.contains(':')) IpInfo(ip = address, ipV6 = address) else IpInfo(ip = address, ipV4 = address)
            }
        } finally { runCatching { plain.close() } }
    }

    /** SOCKS5 domain-name request; destination DNS resolution happens at the proxy. */
    internal fun connect(socksPort: Int, hostname: String, port: Int, timeoutMs: Int, username: String? = null, password: String? = null): Socket {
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
            require((username == null) == (password == null))
            val method = if (username == null) 0 else 2
            output.write(byteArrayOf(5, 1, method.toByte()))
            output.flush()
            if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != method) throw IOException("SOCKS authentication rejected")
            if (username != null && password != null) {
                val userBytes = username.toByteArray(Charsets.UTF_8)
                val passBytes = password.toByteArray(Charsets.UTF_8)
                require(userBytes.size in 1..255 && passBytes.size in 1..255)
                output.write(byteArrayOf(1, userBytes.size.toByte()))
                output.write(userBytes)
                output.write(passBytes.size)
                output.write(passBytes)
                output.flush()
                if (input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0) throw IOException("SOCKS credentials rejected")
            }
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

    /** Download speed through the Tor SOCKS port in KB/s, or null when nothing arrived. */
    fun speed(socksPort: Int, seconds: Int = 12): Int? {
        val client = okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", socksPort)))
            .connectTimeout(seconds.toLong(), java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(seconds.toLong(), java.util.concurrent.TimeUnit.SECONDS)
            .build()
        var received = 0L
        var started = 0L
        try {
            client.newCall(okhttp3.Request.Builder().url("https://speed.cloudflare.com/__down?bytes=393216").build())
                .execute().use { response ->
                    if (!response.isSuccessful) return null
                    started = System.nanoTime()
                    val input = response.body?.byteStream() ?: return null
                    val buffer = ByteArray(16384)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        received += read
                    }
                }
        } catch (_: java.io.IOException) {
            // A slow exit hits the time limit; what did arrive is still its speed.
        }
        if (received < 8192) return null
        val millis = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
        return (received * 1000L / millis / 1024L).toInt()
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
