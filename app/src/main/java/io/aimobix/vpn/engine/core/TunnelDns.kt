package io.aimobix.vpn.engine.core

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.*
import java.net.*
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Only custom DNS needs a packet bridge. AUTO keeps hev's domain mapping. */
internal class TunnelDns(private val tun: ParcelFileDescriptor, port: Int, config: DnsConfig) : Closeable {
    private val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
    private val http = OkHttpClient.Builder().proxy(proxy).followRedirects(false)
        .callTimeout(6, TimeUnit.SECONDS).build()
    private val endpoints = DnsConfigHelper.activeEndpoints(config)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(24)
    private val local = FileDescriptor()
    val native: ParcelFileDescriptor
    @Volatile private var closed = false

    init {
        require(endpoints.second.isNotEmpty()) { "Invalid DNS endpoint" }
        val peer = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, local, peer)
        Os.fcntlInt(local, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
        native = try { ParcelFileDescriptor.dup(peer) } finally { Os.close(peer) }
        scope.launch {
            val fds = arrayOf(tun.fileDescriptor, local).map {
                StructPollfd().apply { fd = it; events = OsConstants.POLLIN.toShort() }
            }.toTypedArray()
            val buf = ByteArray(65535)
            try {
                while (isActive && !closed) {
                    if (Os.poll(fds, 250) <= 0) continue
                    for ((i, item) in fds.withIndex()) {
                        if (item.revents.toInt() == 0) continue
                        if (item.revents.toInt() and OsConstants.POLLIN == 0) return@launch
                        val n = Os.read(item.fd, buf, 0, buf.size)
                        if (n <= 0) return@launch
                        if (i == 0 && DnsFrame.matches(buf, n)) {
                            if (!slots.tryAcquire()) continue
                            val packet = buf.copyOf(n)
                            scope.launch {
                                try {
                                    val query = packet.copyOfRange(28, n)
                                    val reply = endpoints.second.firstNotNullOfOrNull { address ->
                                        runCatching { exchange(address, query) }.getOrNull()
                                            ?.takeIf { DnsConfigHelper.isMatchingResponse(query, it) }
                                    } ?: DnsConfigHelper.buildSyntheticResponse(query, 2)
                                    val out = DnsFrame.reply(packet, reply)
                                    if (isActive) send(tun.fileDescriptor, out, out.size)
                                } finally { slots.release() }
                            }
                        } else send(fds[1-i].fd, buf, n)
                    }
                }
            } catch (_: android.system.ErrnoException) {
                // Descriptors can close during teardown.
            } finally { runCatching { Os.close(local) } }
        }
    }

    private fun send(fd: FileDescriptor, bytes: ByteArray, size: Int) {
        if (!closed) runCatching { Os.write(fd, bytes, 0, size) }
    }

    private fun exchange(host: String, query: ByteArray): ByteArray {
        if (endpoints.first == DnsMode.DOH) {
            val req = Request.Builder().url(host).header("Accept", "application/dns-message")
                .post(query.toRequestBody("application/dns-message".toMediaType())).build()
            return http.newCall(req).execute().use {
                check(it.isSuccessful)
                val src = checkNotNull(it.body).source()
                check(!src.request(65536L))
                src.readByteArray()
            }
        }
        val tls = endpoints.first == DnsMode.DOT
        val port = if (tls) 853 else 53
        return Socket(proxy).use { raw ->
            raw.soTimeout = 5000
            raw.connect(InetSocketAddress.createUnresolved(host, port), 5000)
            val client = if (!tls) raw else {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, host, port, true) as SSLSocket
                ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                ssl.startHandshake()
                ssl
            }
            client.use {
                val output = DataOutputStream(it.getOutputStream())
                output.writeShort(query.size)
                output.write(query)
                output.flush()
                val input = DataInputStream(it.getInputStream())
                ByteArray(input.readUnsignedShort()).also { bytes -> input.readFully(bytes) }
            }
        }
    }

    override fun close() {
        closed = true
        scope.cancel()
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
        native.close()
    }
}

internal object DnsFrame {
    private fun word(b: ByteArray, i: Int) = (b[i].toInt() and 255) * 256 + (b[i+1].toInt() and 255)
    fun matches(b: ByteArray, n: Int) = n >= 40 && b[0].toInt() == 69 && b[9].toInt() == 17 &&
        word(b, 16) == 0xac13 && word(b, 18) == 2 && word(b, 22) == 53 &&
        word(b, 6) and 0x3fff == 0 && word(b, 24) == n - 20 && word(b, 2) == n

    fun reply(packet: ByteArray, answer: ByteArray): ByteArray {
        val out = ByteArray(28 + answer.size)
        fun put(i: Int, v: Int) { out[i] = (v shr 8).toByte(); out[i+1] = v.toByte() }
        out[0] = 69
        out[8] = 64
        out[9] = 17
        put(2, out.size)
        packet.copyInto(out, 12, 16, 20)
        packet.copyInto(out, 16, 12, 16)
        put(20, 53)
        put(22, word(packet, 20))
        put(24, out.size - 20)
        answer.copyInto(out, 28)
        var sum = (0 until 20 step 2).sumOf { word(out, it) }
        while (sum > 65535) sum = (sum and 65535) + (sum shr 16)
        put(10, sum.inv())
        return out
    }
}
