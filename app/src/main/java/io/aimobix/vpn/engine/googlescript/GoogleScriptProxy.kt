package io.aimobix.vpn.engine.googlescript

import android.content.Context
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.model.LogCategory
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.SSLSocket

/**
 * Loopback proxy the VPN's TUN bridge dials into (hev-socks5-tunnel → SOCKS5 here).
 *
 *   HTTP  (:80)  → relayed through the Apps Script deployment inside Google.
 *   HTTPS (:443) → terminated with a per-host leaf signed by the app's local CA
 *                  (the user installs it once), then relayed the same way.
 *   other        → raw direct TCP (Google Apps Script cannot carry non-HTTP).
 *
 * Everything the Apps Script relay fetches happens inside Google's network; our ISP
 * only ever sees TLS to a Google frontend.
 */
class GoogleScriptProxy(private val context: Context) : AutoCloseable {

    /** Notify the user about a broken Relay CA at most once per connection attempt cycle. */
    private val caFailureNotified = java.util.concurrent.atomic.AtomicBoolean(false)

    private var serverSocket: ServerSocket? = null
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "aimobix-gs-proxy").apply { isDaemon = true }
    }
    @Volatile private var running = false

    val port: Int get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        serverSocket = ss
        running = true
        executor.execute { acceptLoop(ss) }
        return ss.localPort
    }

    override fun close() {
        running = false
        runCatching { serverSocket?.close() }
        sockets.forEach { runCatching { it.close() } }
        executor.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                if (running) AppLog.warn(LogCategory.VPN, "GS proxy accept failed: ${e.message}")
                break
            }
            sockets += socket
            executor.execute {
                try {
                    handleConnection(socket)
                } catch (e: Exception) {
                    AppLog.info(LogCategory.VPN, "GS proxy connection ended: ${e.javaClass.simpleName}")
                } finally {
                    sockets.remove(socket)
                    runCatching { socket.close() }
                }
            }
        }
    }

    // ── SOCKS5 ───────────────────────────────────────────────────────────

    private fun handleConnection(socket: Socket) {
        socket.soTimeout = 60_000
        val input = socket.getInputStream()
        val output = socket.outputStream
        // Greeting: VER NMETHODS METHODS
        val ver = input.read(); if (ver != 5) return
        val nMethods = input.read(); if (nMethods < 0) return
        val methods = ByteArray(nMethods).also { readFully(input, it) }
        if (!methods.contains(0)) {
            output.write(byteArrayOf(5, 0xFF.toByte())); output.flush(); return
        }
        output.write(byteArrayOf(5, 0)); output.flush()
        // Request: VER CMD RSV ATYP ...
        val hdr = ByteArray(4); if (readFullyOrNull(input, hdr) == null) return
        if (hdr[0].toInt() != 5 || hdr[1].toInt() != 1) {
            // Only CONNECT is supported (command not supported).
            writeSocksReply(output, 0x07)
            return
        }
        val host: String = when (hdr[3].toInt()) {
            1 -> {
                val a = ByteArray(4); readFully(input, a)
                a.joinToString(".") { (it.toInt() and 0xff).toString() }
            }
            3 -> {
                val len = input.read(); if (len < 0) return
                val d = ByteArray(len); readFully(input, d); String(d, Charsets.US_ASCII)
            }
            4 -> {
                val a = ByteArray(16); readFully(input, a)
                java.net.InetAddress.getByAddress(a).hostAddress
            }
            else -> {
                writeSocksReply(output, 0x08) // address type not supported
                return
            }
        }
        val portHi = input.read(); val portLo = input.read()
        if (portHi < 0 || portLo < 0) return
        val port = (portHi shl 8) or portLo

        when {
            port == 80 || port == 443 -> {
                writeSocksReply(output, 0x00)
                if (port == 80) servePlainHttp(socket, host, port) else serveTls(socket, host, port)
            }
            else -> directPipe(socket, host, port, output)
        }
    }

    private fun writeSocksReply(out: OutputStream, code: Int) {
        out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun readFullyOrNull(input: InputStream, buf: ByteArray): ByteArray? =
        try {
            readFully(input, buf); buf
        } catch (e: EOFException) {
            null
        }

    /** Non-HTTP traffic: raw direct TCP (Apps Script cannot carry it). Two copy threads. */
    private fun directPipe(client: Socket, host: String, port: Int, output: OutputStream) {
        val target = Socket()
        try {
            target.connect(InetSocketAddress(host, port), 8_000)
        } catch (e: Exception) {
            writeSocksReply(output, 0x05) // connection refused
            return
        }
        writeSocksReply(output, 0x00)
        val t1 = executor.submit<Unit> { copy(client.getInputStream(), target.getOutputStream()) }
        val t2 = executor.submit<Unit> { copy(target.getInputStream(), client.getOutputStream()) }
        runCatching { t1.get(5, java.util.concurrent.TimeUnit.MINUTES) }
        runCatching { t2.get(5, java.util.concurrent.TimeUnit.MINUTES) }
        runCatching { target.close() }
    }

    private fun copy(input: InputStream, output: OutputStream) {
        try {
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
            // dead peer — the other direction will notice and finish too
        } finally {
            runCatching { output.flush() }
        }
    }

    // ── HTTP over the relay ──────────────────────────────────────────────

    private fun servePlainHttp(socket: Socket, host: String, port: Int) {
        serveRequests(socket, host, port, tls = false)
    }

    private fun serveTls(socket: Socket, host: String, port: Int) {
        val sslContext = try {
            GoogleCa.serverContext(context, host)
        } catch (e: Exception) {
            AppLog.warn(LogCategory.VPN, "GS CA failed for $host: ${e.message ?: e.javaClass.simpleName}")
            if (caFailureNotified.compareAndSet(false, true)) {
                VpnStateBus.setError("گواهی CA این برنامه کار نمی‌کند؛ از تنظیمات متد «گوگل اسکریپت» گواهی تازه بگیر و دوباره نصب کن")
            }
            return
        }
        val tls = sslContext.socketFactory.createSocket(socket as Socket, socket.inetAddress.hostAddress, socket.port, false) as SSLSocket
        try {
            tls.useClientMode = false
            tls.enabledProtocols = tls.enabledProtocols.filter { it.startsWith("TLSv1.2") || it.startsWith("TLSv1.3") }.toTypedArray()
            tls.sslParameters = tls.sslParameters.apply { applicationProtocols = arrayOf("http/1.1") }
            tls.startHandshake()
        } catch (e: Exception) {
            AppLog.info(LogCategory.VPN, "GS TLS handshake rejected by client for $host: ${e.message}")
            runCatching { tls.close() }
            return
        }
        serveRequests(tls, host, port, tls = true)
    }

    private fun serveRequests(socket: Socket, host: String, port: Int, tls: Boolean) {
        val input = java.io.BufferedInputStream(socket.getInputStream())
        val output = socket.outputStream
        socket.soTimeout = 120_000
        val scheme = if (tls) "https" else "http"
        val defaultPort = if (tls) 443 else 80
        var count = 0
        while (count++ < 200) {
            val request = try {
                Http1.readMessage(input)
            } catch (e: EOFException) {
                break
            } catch (e: SocketTimeoutException) {
                break
            } catch (e: Exception) {
                break
            }
            val parts = request.requestLine.split(' ', limit = 3)
            if (parts.size != 3) break
            val method = parts[0].uppercase()
            val target = parts[1]

            // WebSockets / Upgrades cannot pass through a request/response relay.
            if (request.headers.containsKey("upgrade") || request.headers.containsKey("proxy-authorization")) {
                val body = "وب‌سوکت از طریق گوگل اسکریپت عبور نمی‌کند.\n".toByteArray(Charsets.UTF_8)
                Http1.writeMessage(
                    output, "HTTP/1.1 501 Not Implemented",
                    mapOf("Content-Type" to "text/plain; charset=utf-8"), body, keepAlive = false,
                )
                break
            }

            val (url, _) = resolveTarget(scheme, host, port, defaultPort, target)
            val upstreamHeaders = cleanRequestHeaders(request.headers, host)
            // UrlFetchApp does not expose HEAD. Discard the GET body below.
            val relayed = relayWithFailover(if (method == "HEAD") "GET" else method, url, upstreamHeaders, request.body)

            val keepAlive = !request.headers["connection"].orEmpty().lowercase().contains("close")
            val responseHeaders = LinkedHashMap<String, String>()
            var status = 502
            var body = ByteArray(0)
            when (relayed) {
                is RelayOutcome.Ok -> {
                    status = relayed.status
                    body = relayed.body
                    for ((k, v) in relayed.headers) {
                        val key = k.lowercase()
                        if (key in HOP_BY_HOP_RESPONSE || key == "content-length") continue
                        responseHeaders[key] = v
                    }
                }
                is RelayOutcome.NoRelay -> {
                    status = 503
                    body = "هیچ رله‌ای تنظیم نشده. از تنظیمات متد «گوگل اسکریپت» یک رله اضافه کنید."
                        .toByteArray(Charsets.UTF_8)
                    responseHeaders["content-type"] = "text/plain; charset=utf-8"
                }
                is RelayOutcome.RelayFailed -> {
                    status = 502
                    body = "رله پاسخ نداد: ${relayed.detail}".toByteArray(Charsets.UTF_8)
                    responseHeaders["content-type"] = "text/plain; charset=utf-8"
                }
            }
            Http1.writeMessage(
                output,
                "HTTP/1.1 $status ${reasonPhrase(status)}",
                responseHeaders,
                if (method == "HEAD") ByteArray(0) else body,
                keepAlive,
            )
            if (!keepAlive) break
        }
        AppLog.info(LogCategory.VPN, "GS proxy served $count request(s) for $scheme://$host")
    }

    private sealed class RelayOutcome {
        data class Ok(val status: Int, val headers: Map<String, String>, val body: ByteArray) : RelayOutcome()
        data class NoRelay(val detail: String = "") : RelayOutcome()
        data class RelayFailed(val detail: String) : RelayOutcome()
    }

    /** Try up to 3 relays in round-robin; cool down the ones that fail with auth/quota. */
    private fun relayWithFailover(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): RelayOutcome {
        val relays = GoogleScriptStore.relays(context)
        if (relays.isEmpty()) return RelayOutcome.NoRelay()
        val now = System.currentTimeMillis()
        val healthy = relays.filter { it.cooldownUntilMs <= now }
        if (healthy.isEmpty()) return RelayOutcome.RelayFailed("همهٔ رله‌ها موقتاً غیرفعال‌اند")
        var lastDetail = "نامشخص"
        val sni = GoogleScriptStore.frontDomain(context)
        // A lost response does not mean the upstream write failed.
        val order = healthy.shuffled().take(if (method == "GET") 3 else 1)
        for (relay in order) {
            val ip = GoogleScriptStore.relayIp(context)
            when (val result = RelayClient.relay(relay, method, url, headers, body, ip, sni)) {
                is RelayResult.Success -> {
                    GoogleScriptStore.markRelayOk(context, relay)
                    return RelayOutcome.Ok(result.status, result.headers, result.body)
                }
                is RelayResult.AuthFailure -> {
                    GoogleScriptStore.cooldownRelay(context, relay, 60)
                    lastDetail = result.detail
                }
                is RelayResult.QuotaExhausted -> {
                    GoogleScriptStore.cooldownRelay(context, relay, 120)
                    lastDetail = result.detail
                }
                is RelayResult.Failure -> lastDetail = result.detail
            }
        }
        return RelayOutcome.RelayFailed(lastDetail)
    }

    private fun resolveTarget(
        scheme: String,
        host: String,
        port: Int,
        defaultPort: Int,
        target: String,
    ): Pair<String, String> {
        // Absolute-form (proxy-style) requests carry a full URL; otherwise origin-form.
        if (target.startsWith("http://") || target.startsWith("https://")) {
            val uri = runCatching { URI(target) }.getOrNull()
            val path = buildString {
                append(if (uri?.rawPath.isNullOrEmpty()) "/" else uri?.rawPath)
                if (!uri?.rawQuery.isNullOrEmpty()) append('?').append(uri?.rawQuery)
            }
            val targetPort = if (uri?.port != null && uri.port > 0) uri.port else (if (target.startsWith("https")) 443 else 80)
            val portSuffix = if ((scheme == "https" && targetPort != 443) || (scheme == "http" && targetPort != 80)) ":$targetPort" else ""
            return "$scheme://${uri?.host ?: host}$portSuffix$path" to path
        }
        val path = if (target.startsWith("/")) target else "/$target"
        val portSuffix = if (port != defaultPort) ":$port" else ""
        return "$scheme://$host$portSuffix$path" to path
    }

    private fun cleanRequestHeaders(headers: Map<String, String>, host: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in headers) {
            val key = k.lowercase()
            if (key in HOP_BY_HOP_REQUEST || key == "content-length" || key == "host") continue
            out[key] = v
        }
        return out
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"; 204 -> "No Content"; 206 -> "Partial Content"
        301 -> "Moved Permanently"; 302 -> "Found"; 304 -> "Not Modified"
        400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
        408 -> "Request Timeout"; 409 -> "Conflict"; 429 -> "Too Many Requests"
        500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"
        else -> "Status"
    }

    private companion object {
        val HOP_BY_HOP_REQUEST = setOf(
            "connection", "keep-alive", "proxy-authorization", "proxy-authenticate",
            "te", "trailer", "transfer-encoding", "upgrade", "via", "alt-svc", "proxy-connection",
        )
        val HOP_BY_HOP_RESPONSE = setOf(
            "connection", "keep-alive", "proxy-authenticate", "te", "trailer",
            "transfer-encoding", "upgrade", "via", "alt-svc",
        )
    }
}
