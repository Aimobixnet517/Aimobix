package io.aimobix.vpn.engine.tor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * dnstt only works through a DNS resolver that this network lets reach the tunnel's domain. Each
 * candidate is asked for a random name under that domain, and the bridge line is rewritten to use
 * one that answers.
 */
internal object TorDnstt {
    private const val TIMEOUT_MS = 4_000

    /** [type] is the dnstt argument: `udp`, `dot` or `doh`. */
    data class Resolver(val type: String, val address: String) {
        val argument: String get() = "$type=$address"
    }

    private val PUBLIC = listOf(
        // Resolvers inside Iran often stay reachable when foreign ones are blocked.
        Resolver("udp", "178.22.122.100:53"), Resolver("udp", "10.202.10.202:53"),
        Resolver("udp", "78.157.42.100:53"), Resolver("udp", "217.218.127.127:53"),
        Resolver("udp", "1.1.1.1:53"), Resolver("udp", "8.8.8.8:53"), Resolver("udp", "9.9.9.9:53"),
        Resolver("doh", "https://cloudflare-dns.com/dns-query"), Resolver("doh", "https://dns.google/dns-query"),
        Resolver("doh", "https://dns.quad9.net/dns-query"),
        Resolver("dot", "1.1.1.1:853"), Resolver("dot", "8.8.8.8:853"),
    )

    /** The network's own DNS servers first: they are the ones least likely to be cut off. */
    fun resolvers(context: Context): List<Resolver> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val system = runCatching {
            @Suppress("DEPRECATION")
            manager?.allNetworks.orEmpty()
                .filter { manager?.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true }
                .flatMap { manager?.getLinkProperties(it)?.dnsServers.orEmpty() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .map { Resolver("udp", "$it:53") }
        }.getOrDefault(emptyList())
        return (system + PUBLIC).distinct()
    }

    fun argument(bridge: TorBridgeLines.Bridge, name: String): String? = bridge.torrc.split(' ')
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    fun resolverOf(bridge: TorBridgeLines.Bridge): Resolver? =
        listOf("doh", "dot", "udp").firstNotNullOfOrNull { type -> argument(bridge, type)?.let { Resolver(type, it) } }

    fun withResolver(bridge: TorBridgeLines.Bridge, resolver: Resolver): TorBridgeLines.Bridge {
        val tokens = bridge.torrc.removePrefix("Bridge ").split(' ')
            .filterNot { it.startsWith("doh=") || it.startsWith("dot=") || it.startsWith("udp=") }
        return TorBridgeLines.parse((tokens + resolver.argument).joinToString(" ")).single()
    }

    /** A TXT question for [name], with [id] as its transaction number. */
    fun query(id: Int, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        DataOutputStream(out).apply {
            writeShort(id); writeShort(0x0100); writeShort(1); writeShort(0); writeShort(0); writeShort(0)
            name.trimEnd('.').split('.').forEach { label ->
                require(label.length in 1..63)
                writeByte(label.length); writeBytes(label)
            }
            writeByte(0); writeShort(16); writeShort(1)
        }
        return out.toByteArray()
    }

    /** NOERROR or NXDOMAIN to our own question; refusals and server failures do not count. */
    fun isAnswer(id: Int, reply: ByteArray, length: Int = reply.size): Boolean {
        if (length < 12) return false
        val replyId = ((reply[0].toInt() and 255) shl 8) or (reply[1].toInt() and 255)
        val code = reply[3].toInt() and 15
        return replyId == id && reply[2].toInt() and 0x80 != 0 && (code == 0 || code == 3)
    }

    private fun endpoint(address: String, defaultPort: Int): Pair<String, Int> =
        address.substringBeforeLast(':', address) to (address.substringAfterLast(':', "").toIntOrNull() ?: defaultPort)

    /** Milliseconds until the resolver answers for the tunnel domain, or null. */
    fun probe(resolver: Resolver, domain: String): Long? = runCatching {
        val id = Random.nextInt(1, 0xFFFF)
        val label = (1..12).map { "abcdefghijklmnopqrstuvwxyz234567".random() }.joinToString("")
        val question = query(id, "$label.$domain")
        val started = System.nanoTime()
        val answered = when (resolver.type) {
            "udp" -> DatagramSocket().use { socket ->
                val (host, port) = endpoint(resolver.address, 53)
                socket.soTimeout = TIMEOUT_MS
                socket.send(DatagramPacket(question, question.size, InetAddress.getByName(host), port))
                val reply = DatagramPacket(ByteArray(4096), 4096)
                socket.receive(reply)
                isAnswer(id, reply.data, reply.length)
            }
            "dot" -> Socket().use { raw ->
                val (host, port) = endpoint(resolver.address, 853)
                raw.connect(InetSocketAddress(host, port), TIMEOUT_MS)
                raw.soTimeout = TIMEOUT_MS
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                DataOutputStream(tls.outputStream).apply { writeShort(question.size); write(question); flush() }
                val input = DataInputStream(tls.inputStream)
                val reply = ByteArray(input.readUnsignedShort())
                input.readFully(reply)
                isAnswer(id, reply)
            }
            else -> (URL(resolver.address).openConnection() as HttpsURLConnection).let { connection ->
                try {
                    connection.connectTimeout = TIMEOUT_MS
                    connection.readTimeout = TIMEOUT_MS
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/dns-message")
                    connection.setRequestProperty("Accept", "application/dns-message")
                    connection.outputStream.use { it.write(question) }
                    val reply = connection.inputStream.use { stream ->
                        val buffer = ByteArray(4096)
                        var size = 0
                        while (size < buffer.size) {
                            val read = stream.read(buffer, size, buffer.size - size)
                            if (read < 0) break
                            size += read
                        }
                        buffer.copyOf(size)
                    }
                    isAnswer(id, reply)
                } finally {
                    connection.disconnect()
                }
            }
        }
        if (answered) ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L) else null
    }.getOrNull()

    /**
     * Working (bridge, resolver) lines, fastest resolver first. Each bridge is paired with a
     * different resolver where possible; with [everyPair] all combinations are returned.
     */
    suspend fun usable(
        context: Context,
        bridges: List<TorBridgeLines.Bridge>,
        everyPair: Boolean = false,
    ): List<Pair<TorBridgeLines.Bridge, Long>> = withContext(Dispatchers.IO) {
        val candidates = (bridges.mapNotNull { resolverOf(it) } + resolvers(context)).distinct()
        val servers = bridges.distinctBy { argument(it, "domain") }
        val perServer = coroutineScope {
            servers.map { bridge ->
                async {
                    val domain = argument(bridge, "domain") ?: return@async emptyList()
                    val working = candidates.map { resolver -> async { probe(resolver, domain)?.let { resolver to it } } }
                        .awaitAll().filterNotNull().sortedBy { it.second }
                    working.map { withResolver(bridge, it.first) to it.second }
                }
            }.awaitAll()
        }
        if (everyPair) perServer.flatten().sortedBy { it.second }
        // Tor treats two lines with one fingerprint as the same bridge, so one line per server.
        else perServer.mapIndexedNotNull { index, list -> list.getOrNull(index % maxOf(1, minOf(2, list.size))) }
    }
}
