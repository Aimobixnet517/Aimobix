package io.aimobix.vpn.engine.tor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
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
    private const val TIMEOUT_MS = 5_000

    /** [type] is the dnstt argument: `udp`, `dot` or `doh`. */
    data class Resolver(val type: String, val address: String) {
        val argument: String get() = "$type=$address"
    }

    private val PUBLIC = listOf(
        // Resolvers inside Iran often stay reachable when foreign ones are blocked.
        Resolver("udp", "178.22.122.100:53"), Resolver("udp", "10.202.10.202:53"),
        Resolver("udp", "78.157.42.100:53"), Resolver("udp", "217.218.127.127:53"),
        Resolver("udp", "185.51.200.2:53"), Resolver("udp", "10.202.10.10:53"),
        Resolver("udp", "85.15.1.14:53"), Resolver("udp", "5.200.200.200:53"),
        // DoH on the bare IP: on Iranian networks the hostname forms (cloudflare-dns.com,
        // dns.google over SNI) time out while the same services answer on their IPs.
        Resolver("doh", "https://8.8.8.8/dns-query"), Resolver("doh", "https://8.8.4.4/dns-query"),
        Resolver("doh", "https://9.9.9.9/dns-query"),
        Resolver("udp", "4.2.2.4:53"), Resolver("udp", "208.67.222.222:53"),
        Resolver("udp", "94.140.14.14:53"), Resolver("udp", "77.88.8.8:53"),
        Resolver("udp", "1.1.1.1:53"), Resolver("udp", "8.8.8.8:53"), Resolver("udp", "9.9.9.9:53"),
        Resolver("doh", "https://cloudflare-dns.com/dns-query"), Resolver("doh", "https://dns.google/dns-query"),
        Resolver("doh", "https://dns.quad9.net/dns-query"),
        // Published with the r.f14 tunnel server's bridge lines.
        Resolver("udp", "2.176.225.123:53"), Resolver("udp", "185.129.168.241:53"),
        Resolver("udp", "188.121.110.163:53"), Resolver("udp", "195.114.8.10:53"),
        // DoT on :853 does not answer from inside Iran (measured); kept for other networks.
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

    /**
     * A sample of the DNS servers inside Iran that Orbot ships for dnstt. Public resolvers are often
     * cut off there while some provider's own server still forwards the tunnel's queries.
     */
    private fun regional(context: Context, count: Int): List<Resolver> = runCatching {
        context.assets.open("tor/dns-ir.txt").bufferedReader().use { it.readLines() }
            .filter { it.isNotBlank() }.shuffled().take(count).map { Resolver("udp", "${it.trim()}:53") }
    }.getOrDefault(emptyList())

    fun argument(bridge: TorBridgeLines.Bridge, name: String): String? = bridge.torrc.split(' ')
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    fun resolverOf(bridge: TorBridgeLines.Bridge): Resolver? =
        listOf("doh", "dot", "udp").firstNotNullOfOrNull { type -> argument(bridge, type)?.let { Resolver(type, it) } }

    fun withResolver(bridge: TorBridgeLines.Bridge, resolver: Resolver): TorBridgeLines.Bridge {
        val tokens = bridge.torrc.removePrefix("Bridge ").split(' ')
            .filterNot { it.startsWith("doh=") || it.startsWith("dot=") || it.startsWith("udp=") }
        return TorBridgeLines.parse((tokens + resolver.argument).joinToString(" ")).single()
    }

    private const val TXT = 16

    /** A TXT question for [name], with [id] as its transaction number and EDNS(0) as dnstt sends it. */
    fun query(id: Int, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        DataOutputStream(out).apply {
            writeShort(id); writeShort(0x0100); writeShort(1); writeShort(0); writeShort(0); writeShort(1)
            name.trimEnd('.').split('.').forEach { label ->
                require(label.length in 1..63)
                writeByte(label.length); writeBytes(label)
            }
            writeByte(0); writeShort(TXT); writeShort(1)
            // OPT record: the server refuses clients that cannot take 1232-byte replies.
            writeByte(0); writeShort(41); writeShort(4096); writeInt(0); writeShort(0)
        }
        return out.toByteArray()
    }

    private fun base32(data: ByteArray): String {
        val result = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in data) {
            buffer = (buffer shl 8) or (byte.toInt() and 255)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                result.append("abcdefghijklmnopqrstuvwxyz234567"[(buffer shr bits) and 31])
            }
        }
        if (bits > 0) result.append("abcdefghijklmnopqrstuvwxyz234567"[(buffer shl (5 - bits)) and 31])
        return result.toString()
    }

    /**
     * What an idle dnstt client sends: an 8-byte client ID and 8 bytes of padding. The real tunnel
     * server answers it with a TXT record; a resolver that fakes or blocks the domain cannot.
     */
    fun pollName(domain: String): String {
        val payload = Random.nextBytes(8) + byteArrayOf((224 + 8).toByte()) + Random.nextBytes(8)
        return "${base32(payload)}.$domain"
    }

    /** A successful reply to our own question that carries an answer record. */
    fun isAnswer(id: Int, reply: ByteArray, length: Int = reply.size): Boolean {
        if (length < 12) return false
        val replyId = ((reply[0].toInt() and 255) shl 8) or (reply[1].toInt() and 255)
        val code = reply[3].toInt() and 15
        val answers = ((reply[6].toInt() and 255) shl 8) or (reply[7].toInt() and 255)
        return replyId == id && reply[2].toInt() and 0x80 != 0 && code == 0 && answers > 0
    }

    /** NOERROR or NXDOMAIN: the resolver is alive, whether or not the tunnel answered. */
    fun isAlive(id: Int, reply: ByteArray, length: Int = reply.size): Boolean {
        if (length < 12) return false
        val replyId = ((reply[0].toInt() and 255) shl 8) or (reply[1].toInt() and 255)
        val code = reply[3].toInt() and 15
        return replyId == id && reply[2].toInt() and 0x80 != 0 && (code == 0 || code == 3)
    }

    private fun endpoint(address: String, defaultPort: Int): Pair<String, Int> =
        address.substringBeforeLast(':', address) to (address.substringAfterLast(':', "").toIntOrNull() ?: defaultPort)

    /** [tunnel] is true when the tunnel server itself answered, not just the resolver. */
    data class Probe(val millis: Long, val tunnel: Boolean)

    fun probe(resolver: Resolver, domain: String): Probe? = runCatching {
        val id = Random.nextInt(1, 0xFFFF)
        val question = query(id, pollName(domain))
        var tunnel = false
        val started = System.nanoTime()
        val answered = when (resolver.type) {
            "udp" -> DatagramSocket().use { socket ->
                val (host, port) = endpoint(resolver.address, 53)
                socket.soTimeout = TIMEOUT_MS
                socket.send(DatagramPacket(question, question.size, InetAddress.getByName(host), port))
                val reply = DatagramPacket(ByteArray(4096), 4096)
                socket.receive(reply)
                tunnel = isAnswer(id, reply.data, reply.length)
                isAlive(id, reply.data, reply.length)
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
                tunnel = isAnswer(id, reply)
                isAlive(id, reply)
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
                    tunnel = isAnswer(id, reply)
                    isAlive(id, reply)
                } finally {
                    connection.disconnect()
                }
            }
        }
        if (answered) Probe(((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L), tunnel) else null
    }.getOrNull()

    /**
     * Working (bridge, resolver) lines, fastest resolver first. Each bridge is paired with a
     * different resolver where possible; with [everyPair] all combinations are returned. Only
     * resolvers that reach the tunnel server count; if none does, the merely reachable ones are
     * still tried, because a single lost datagram can hide a working one.
     */
    suspend fun usable(
        context: Context,
        bridges: List<TorBridgeLines.Bridge>,
        everyPair: Boolean = false,
        verifiedOnly: Boolean = false,
    ): List<Pair<TorBridgeLines.Bridge, Long>> = withContext(Dispatchers.IO.limitedParallelism(96)) {
        val preferred = (bridges.mapNotNull { resolverOf(it) } + resolvers(context)).distinct()
        val candidates = (preferred + regional(context, 90)).distinct()
        val servers = bridges.distinctBy { argument(it, "domain") }
        val perServer = coroutineScope {
            servers.map { bridge ->
                async {
                    val domain = argument(bridge, "domain") ?: return@async emptyList<Pair<Resolver, Probe>>() to bridge
                    val answered = candidates.map { resolver ->
                        async {
                            val first = probe(resolver, domain)
                            // A second try for the likely ones: one lost datagram must not drop them.
                            val result = if (first?.tunnel == true || resolver !in preferred) first
                                else probe(resolver, domain) ?: first
                            result?.let { resolver to it }
                        }
                    }.awaitAll().filterNotNull()
                    AppLog.info(LogCategory.NET, "dnstt $domain: ${answered.count { it.second.tunnel }} resolver(s) " +
                        "reach the tunnel, ${answered.size} answer at all, ${candidates.size} tried")
                    answered to bridge
                }
            }.awaitAll()
        }
        // A server nothing reaches is left out as long as another one is reached.
        val anyVerified = perServer.any { (answered, _) -> answered.any { it.second.tunnel } }
        val lines = perServer.map { (answered, bridge) ->
            answered.filter { it.second.tunnel || (!anyVerified && !verifiedOnly) }.sortedBy { it.second.millis }
                .map { withResolver(bridge, it.first) to it.second.millis }
        }
        if (everyPair) lines.flatten().sortedBy { it.second }
        // Tor treats two lines with one fingerprint as the same bridge, so one line per server.
        else lines.mapNotNull { it.firstOrNull() }
    }

    /** Tor opens at most about 32 connections to a transport at once. */
    private const val SPRAY_LINES = 30

    /**
     * What Orbot does: many lines at once, every server through many DNS servers, and Tor keeps
     * whichever carries data. It needs no probe to succeed first, so it still works where the
     * probe's small questions are lost. Each line gets its own placeholder address.
     *
     * The resolvers proven to work on this network (all DoH candidates, which are few) are always
     * in the pool — a random sample of ten out of forty used to drop them, and with them the only
     * path that carried the tunnel. They lead the pool so every spray round uses them.
     */
    fun spray(context: Context, bridges: List<TorBridgeLines.Bridge>): List<TorBridgeLines.Bridge> {
        val own = resolvers(context)
        val guaranteed = own.filter { it.type == "doh" }
        val rest = (own.filter { it !in guaranteed }.shuffled().take(8) + regional(context, SPRAY_LINES))
            .distinct().shuffled()
        return sprayLines(bridges, (guaranteed + rest))
    }

    fun sprayLines(bridges: List<TorBridgeLines.Bridge>, pool: List<Resolver>): List<TorBridgeLines.Bridge> {
        val servers = bridges.distinctBy { argument(it, "domain") }.filter { argument(it, "domain") != null }
        if (servers.isEmpty() || pool.isEmpty()) return emptyList()
        return (0 until SPRAY_LINES).map { index ->
            val line = withResolver(servers[index % servers.size], pool[index % pool.size]).torrc
            val tokens = line.split(' ').toMutableList()
            tokens[2] = "192.0.2.4:${index + 1}" // "Bridge dnstt <address> …"
            TorBridgeLines.parse(tokens.joinToString(" ")).single()
        }
    }

    /**
     * Sets of bridge lines to try one after another. A resolver that passes the small probe may
     * still drop large replies, so only a bootstrap shows which one really carries Tor. Each set
     * holds one line per server, and consecutive sets alternate udp, DoH and DoT.
     */
    fun batches(lines: List<TorBridgeLines.Bridge>, limit: Int = 6): List<List<TorBridgeLines.Bridge>> {
        val perServer = lines.groupBy { argument(it, "domain") }.values.map { list ->
            val kinds = list.groupBy { resolverOf(it)?.type }.values.toList()
            (0 until (kinds.maxOfOrNull { it.size } ?: 0)).flatMap { index -> kinds.mapNotNull { it.getOrNull(index) } }
        }
        return (0 until limit).map { index -> perServer.mapNotNull { it.getOrNull(index) } }.filter { it.isNotEmpty() }
    }
}
