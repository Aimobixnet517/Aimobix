package io.aimobix.vpn.engine.proton

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/**
 * Pure-Kotlin Proton Stealth + multi-lane race relay running inside `:proton`.
 *
 * Field measurements on censored IPv6 cellular lines (referencing `mlmvpn/mlmvpn_android`)
 * proved that Proton's IPv4 addresses often answer a single WireGuard handshake and then
 * blackhole all subsequent data packets, while the same servers' **IPv6** addresses wrapped
 * in **Proton Stealth** (WireGuard inside TLS on TCP 443 with TunSafe 2-byte framing) carry
 * full bidirectional data.
 *
 * WireGuard (`libwg-go.so`) points at `127.0.0.1:<localPort>`; this relay binds every
 * outbound socket strictly to the underlying physical (non-VPN) [Network] and races all
 * enabled lanes simultaneously:
 *  - `V6`: Proton Stealth (TLS/TCP 443) -> server `EntryIPv6`
 *  - `U6`: Plain WireGuard UDP -> server `EntryIPv6:<wgPort>`
 *  - `V4`: Proton Stealth (TLS/TCP 443) -> server `EntryIP`
 *  - `U4`: Plain WireGuard UDP -> server `EntryIP:<wgPort>`
 *
 * Only real WireGuard **data** packets (`type == 4 && size > 32`) declare a winning lane
 * (never a lone handshake reply).
 */
class ProtonStealthRelay(
    context: Context,
    private val entryIpv4: String,
    private val entryIpv6: String,
    private val wgPort: Int,
    private val transportMode: String, // "auto" | "stealth" | "udp"
    private val ipMode: String,        // "auto" | "ipv6" | "ipv4"
    private val onLog: (String, Boolean) -> Unit = { _, _ -> },
) : Closeable {

    enum class Lane(val id: String, val isStealth: Boolean, val isIpv6: Boolean) {
        V6("v6-stealth", true, true),
        U6("u6-udp", false, true),
        V4("v4-stealth", true, false),
        U4("u4-udp", false, false),
    }

    private abstract class Path(val lane: Lane, val setupMs: Long) {
        @Volatile var dropped = false
        @Volatile var dataPacketsDown = 0
        @Volatile var bytesDown = 0L
        @Volatile var lastRxMs = SystemClock.elapsedRealtime()
        @Volatile var lastInitSentMs = 0L
        @Volatile var waitingSinceMs = 0L

        fun markSent(packet: ByteArray, nowMs: Long) {
            if (packet.isNotEmpty() && packet[0] == 1.toByte()) {
                lastInitSentMs = nowMs
            } else if (isPayload(packet) && waitingSinceMs == 0L) {
                waitingSinceMs = nowMs
            }
        }

        fun markReceived(packet: ByteArray, nowMs: Long) {
            lastRxMs = nowMs
            if (packet.isNotEmpty() && packet[0] == 2.toByte()) {
                lastInitSentMs = 0L
            }
            if (isPayload(packet)) {
                waitingSinceMs = 0L
            }
        }

        fun isSilentSinceHandshake(nowMs: Long): Boolean =
            lastInitSentMs > 0L && nowMs - lastInitSentMs >= STALE_MS

        fun isStalled(nowMs: Long): Boolean =
            waitingSinceMs > 0L && nowMs - waitingSinceMs >= STALL_MS

        abstract fun offer(packet: ByteArray): Boolean
        abstract fun start()
        abstract fun close()
    }

    private inner class TlsStealthPath(
        lane: Lane,
        setupMs: Long,
        private val socket: Socket,
        private val input: InputStream,
        output: OutputStream,
    ) : Path(lane, setupMs) {
        private val out = BufferedOutputStream(output, 16 * 1024)
        private val queue = ArrayBlockingQueue<ByteArray>(SEND_QUEUE)
        @Volatile private var writer: Thread? = null

        override fun offer(packet: ByteArray): Boolean {
            if (dropped || closed.get()) return false
            val frame = ByteArray(packet.size + 2)
            frame[0] = ((packet.size ushr 8) and 0x3F).toByte()
            frame[1] = packet.size.toByte()
            System.arraycopy(packet, 0, frame, 2, packet.size)
            return queue.offer(frame)
        }

        override fun start() {
            writer = thread(name = "prt-stealth-tx-${lane.id}", isDaemon = true) {
                try {
                    while (!closed.get() && !dropped) {
                        out.write(queue.take())
                        while (true) {
                            val next = queue.poll() ?: break
                            out.write(next)
                        }
                        out.flush()
                    }
                } catch (_: InterruptedException) {
                } catch (e: Throwable) {
                    if (!closed.get()) dropPath(this, "tx:${e.javaClass.simpleName}")
                }
            }
            thread(name = "prt-stealth-rx-${lane.id}", isDaemon = true) {
                pumpTlsDown(this, input)
            }
        }

        override fun close() {
            runCatching { socket.close() }
            writer?.interrupt()
        }
    }

    private inner class UdpPath(
        lane: Lane,
        setupMs: Long,
        private val socket: DatagramSocket,
    ) : Path(lane, setupMs) {
        override fun offer(packet: ByteArray): Boolean {
            if (dropped || closed.get()) return false
            return runCatching {
                socket.send(DatagramPacket(packet, packet.size))
                true
            }.getOrDefault(false)
        }

        override fun start() {
            thread(name = "prt-udp-rx-${lane.id}", isDaemon = true) {
                val buf = ByteArray(65_535)
                try {
                    while (!closed.get() && !dropped) {
                        val p = DatagramPacket(buf, buf.size)
                        socket.receive(p)
                        if (p.length > 0) {
                            deliverDown(this, buf.copyOfRange(p.offset, p.offset + p.length))
                        }
                    }
                } catch (e: Throwable) {
                    if (!closed.get()) dropPath(this, "rx:${e.javaClass.simpleName}")
                }
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    private val appCtx = context.applicationContext
    private val physicalNet: Network? = findPhysicalNetwork(appCtx)
    private val hasDeviceV6: Boolean = hasUsableIpv6(appCtx, physicalNet)
    private val localUdp = DatagramSocket(0, InetAddressHolder.LOOPBACK)
    val localPort: Int = localUdp.localPort

    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val dialingSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val recentUp = ArrayDeque<Pair<Long, ByteArray>>()
    private val activeRacers = ArrayList<Path>()
    private val leftOut = HashSet<Path>()
    private val avoidUntil = HashMap<String, Long>()

    @Volatile private var raceFirstSendMs = 0L
    @Volatile private var raceAnswered = false
    @Volatile private var raceAnsweredAtMs = 0L
    @Volatile private var raceNarrowing = false
    @Volatile private var stepSinceMs = 0L
    @Volatile private var stepGotHandshake = false
    @Volatile private var lastRaceAtMs = 0L
    @Volatile private var everWon = false

    @Volatile private var wgPeer: SocketAddress? = null
    @Volatile private var winner: Path? = null
    @Volatile var winningLaneId: String = ""
        private set
    @Volatile var handshakeSeen: Boolean = false
        private set
    @Volatile var dataSeen: Boolean = false
        private set
    @Volatile var totalUpPackets: Int = 0
        private set
    @Volatile var totalDownPackets: Int = 0
        private set
    @Volatile var lastNote: String = ""
        private set
    @Volatile private var dialStarted = false

    val enabledLanes: List<Lane> = computeEnabledLanes()

    private fun computeEnabledLanes(): List<Lane> {
        val allowV6 = entryIpv6.isNotBlank() && hasDeviceV6 && ipMode != "ipv4"
        val allowV4 = entryIpv4.isNotBlank() && ipMode != "ipv6"
        val allowStealth = transportMode != "udp"
        val allowUdp = transportMode != "stealth"

        val base = buildList {
            if (allowV6 && allowStealth) add(Lane.V6)
            if (allowV6 && allowUdp) add(Lane.U6)
            if (allowV4 && allowStealth) add(Lane.V4)
            if (allowV4 && allowUdp) add(Lane.U4)
        }
        if (base.isEmpty()) return base

        // Promote remembered winning lane on this server/network to the front (cross-process safe JSON file).
        val now = SystemClock.elapsedRealtime()
        val avoided = synchronized(lock) { avoidUntil.filterValues { it > now }.keys }
        val cache = readRouteCache(appCtx)
        val rememberId = cache.optString(serverRouteKey()).ifBlank { cache.optString(netRouteKey()) }
            .substringBefore('|')
            .takeIf { it.isNotBlank() && it !in avoided }
        return base.sortedBy {
            when {
                it.id in avoided -> 2
                rememberId != null && it.id == rememberId -> 0
                else -> 1
            }
        }
    }

    private fun serverRouteKey(): String = "srv|$entryIpv4|$entryIpv6|$hasDeviceV6|$transportMode|$ipMode"
    private fun netRouteKey(): String = "net|${physicalNet?.networkHandle ?: 0}|$hasDeviceV6|$transportMode|$ipMode"

    fun start() {
        if (enabledLanes.isEmpty()) {
            lastNote = "no-usable-lanes (v6=$hasDeviceV6 entryV6=${entryIpv6.isNotBlank()} ipMode=$ipMode transport=$transportMode)"
            onLog("Relay: $lastNote", true)
            return
        }
        val cm = appCtx.getSystemService(ConnectivityManager::class.java)
        val physIf = physicalNet?.let { runCatching { cm?.getLinkProperties(it)?.interfaceName }.getOrNull() } ?: "none"
        val activeIf = cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it)?.interfaceName }.getOrNull() } ?: "none"
        onLog(
            "Relay listening 127.0.0.1:$localPort lanes=${enabledLanes.joinToString(",") { it.id }} physIf=$physIf activeIf=$activeIf physV6=$hasDeviceV6",
            false,
        )
        thread(name = "prt-relay-up", isDaemon = true) { pumpUp() }
        // Start dialing immediately in parallel so TLS Stealth is warm when WG sends its first packet!
        startDialWave()
    }

    private fun startDialWave() {
        val now = SystemClock.elapsedRealtime()
        val avoided: Set<String>
        synchronized(lock) {
            if (closed.get() || winner != null) return
            if (lastRaceAtMs > 0L && now - lastRaceAtMs < RACE_GAP_MS) return
            lastRaceAtMs = now
            raceFirstSendMs = 0L
            raceAnswered = false
            raceAnsweredAtMs = 0L
            raceNarrowing = false
            stepSinceMs = now
            stepGotHandshake = false
            leftOut.clear()
            dialStarted = true
            avoided = avoidUntil.filterValues { it > now }.keys
        }
        val wave = enabledLanes.sortedBy { if (it.id in avoided) 1 else 0 }
        val hasStealth = wave.any { it.isStealth }
        for (lane in wave) {
            thread(name = "prt-dial-${lane.id}", isDaemon = true) {
                try {
                    // Delay raw UDP slightly when racing alongside TLS Stealth so an IPv4 UDP
                    // handshake-blackhole does not consume WireGuard's first Noise_IK initiation.
                    if (lane.id in avoided) {
                        Thread.sleep(AVOID_LATE_MS)
                    } else if (!lane.isStealth && hasStealth && lane.id != wave.first().id) {
                        Thread.sleep(UDP_DELAY_MS)
                    }
                    if (closed.get() || winner != null) return@thread
                    val path = if (lane.isStealth) dialStealth(lane) else openUdp(lane)
                    if (path == null || closed.get()) {
                        path?.close()
                        return@thread
                    }
                    val replay: List<ByteArray>
                    val accepted: Boolean
                    synchronized(lock) {
                        if (closed.get() || winner != null) {
                            accepted = false
                            replay = emptyList()
                        } else {
                            activeRacers.add(path)
                            accepted = true
                            val t = SystemClock.elapsedRealtime()
                            replay = recentUp.filter { t - it.first <= RECENT_MAX_AGE_MS }.map { it.second }
                        }
                    }
                    if (!accepted) {
                        path.close()
                        return@thread
                    }
                    path.start()
                    val tReplay = SystemClock.elapsedRealtime()
                    replay.forEach {
                        path.markSent(it, tReplay)
                        path.offer(it)
                    }
                } catch (_: InterruptedException) {
                } catch (t: Throwable) {
                    onLog("Relay dial ${lane.id} err: ${t.javaClass.simpleName}", true)
                }
            }
        }
    }

    private fun openUdp(lane: Lane): Path? {
        val rawHost = if (lane.isIpv6) entryIpv6 else entryIpv4
        val host = rawHost.trim().removePrefix("[").removeSuffix("]")
        if (host.isBlank()) return null
        return try {
            val t0 = SystemClock.elapsedRealtime()
            val s = DatagramSocket()
            physicalNet?.bindSocket(s)
            s.connect(InetSocketAddress(host, wgPort))
            val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(0L)
            onLog("Relay ${lane.id} UDP ready (port=$wgPort)", false)
            UdpPath(lane, ms, s)
        } catch (e: Throwable) {
            onLog("Relay ${lane.id} UDP fail: ${e.javaClass.simpleName}", true)
            null
        }
    }

    private fun dialStealth(lane: Lane): Path? {
        val rawHost = if (lane.isIpv6) entryIpv6 else entryIpv4
        val host = rawHost.trim().removePrefix("[").removeSuffix("]")
        if (host.isBlank()) return null
        // Two fast attempts with distinct SNIs improve DPI evasion on filtered cellular lines.
        repeat(2) { attempt ->
            if (closed.get() || winner != null) return null
            var raw: Socket? = null
            try {
                val t0 = SystemClock.elapsedRealtime()
                val sock = physicalNet?.socketFactory?.createSocket() ?: Socket()
                raw = sock
                dialingSockets.add(sock)
                if (closed.get()) {
                    sock.close()
                    return null
                }
                sock.tcpNoDelay = true
                val connectMs = if (lane.isIpv6) CONNECT_V6_MS else CONNECT_V4_MS
                sock.connect(InetSocketAddress(host, STEALTH_TLS_PORT), connectMs)
                sock.soTimeout = TLS_HANDSHAKE_MS
                val sni = randomServerName()
                val ssl = TRUST_ALL_SSL.socketFactory.createSocket(sock, sni, STEALTH_TLS_PORT, true) as SSLSocket
                ssl.sslParameters = ssl.sslParameters.apply {
                    serverNames = listOf(SNIHostName(sni))
                }
                ssl.startHandshake()
                ssl.soTimeout = 0
                // Match Proton's official Stealth client settle delay so server does not drop initial WG frame.
                Thread.sleep(100L)
                val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                onLog("Relay ${lane.id} TLS up in ${ms}ms", false)
                return TlsStealthPath(lane, ms, ssl, ssl.inputStream, ssl.outputStream)
            } catch (e: Throwable) {
                runCatching { raw?.close() }
                if (attempt == 1 || closed.get()) {
                    val msg = e.message?.replace(IP_SCRUB, "…")?.take(72).orEmpty()
                    onLog("Relay ${lane.id} Stealth fail: ${e.javaClass.simpleName}: $msg", true)
                }
            } finally {
                raw?.let { dialingSockets.remove(it) }
            }
        }
        return null
    }

    private fun pumpUp() {
        val buf = ByteArray(65_535)
        while (!closed.get()) {
            val p = DatagramPacket(buf, buf.size)
            try {
                localUdp.receive(p)
            } catch (_: Throwable) {
                if (closed.get()) return
                continue
            }
            wgPeer = p.socketAddress
            val len = p.length
            if (len <= 0 || len > MAX_FRAME) continue
            val pkt = buf.copyOfRange(p.offset, p.offset + len)
            val now = SystemClock.elapsedRealtime()
            totalUpPackets++
            val isInit = pkt[0] == 1.toByte()

            // Active stall & handshake-silence watchdog on the winning lane: auto-re-race on DPI freeze!
            winner?.let { w ->
                when {
                    isInit && w.isSilentSinceHandshake(now) -> dropPath(w, "silent-after-handshake", stalled = true)
                    w.isStalled(now) -> dropPath(w, "data-stall", stalled = true)
                }
            }

            var needReRace = false
            val targets: List<Path> = synchronized(lock) {
                if (closed.get()) return@synchronized emptyList()
                winner?.let { return@synchronized listOf(it) }
                recentUp.addLast(now to pkt)
                while (recentUp.size > RECENT_MAX || (recentUp.isNotEmpty() && now - recentUp.first().first > RECENT_MAX_AGE_MS)) {
                    recentUp.removeFirst()
                }
                if (activeRacers.isEmpty()) {
                    needReRace = true
                    return@synchronized emptyList()
                }
                if (raceFirstSendMs == 0L) raceFirstSendMs = now
                // Active race narrowing (ported from mlmvpn ProtonStealth):
                // drop the quickest lane when it carries no real data back (one-way filter blackhole)
                // so slower TLS/IPv6 Stealth lanes receive the next initiation & answer!
                if (!raceNarrowing) {
                    if (activeRacers.size >= 2 && now - raceFirstSendMs >= STUCK_MS) {
                        raceNarrowing = true
                        leaveOutQuickestLocked(now)
                    }
                } else {
                    val advance = if (raceAnswered || everWon) {
                        now - maxOf(stepSinceMs, raceAnsweredAtMs) >= TURN_MS
                    } else {
                        isInit && stepGotHandshake
                    }
                    if (advance) leaveOutQuickestLocked(now)
                }
                if (isInit) stepGotHandshake = true
                activeRacers.filter { it !in leftOut }
            }
            if (needReRace) {
                startDialWave()
                continue
            }
            targets.forEach {
                it.markSent(pkt, now)
                it.offer(pkt)
            }
        }
    }

    /** Under [lock]. Drops the quickest remaining lane(s) from the current race wave. */
    private fun leaveOutQuickestLocked(now: Long) {
        val inRace = activeRacers.filter { it !in leftOut }
        val quickest = inRace.minOfOrNull { it.setupMs } ?: return
        val out = inRace.filter { it.setupMs == quickest }
        if (out.isEmpty() || out.size == inRace.size) {
            leftOut.clear()
        } else {
            leftOut.addAll(out)
        }
        stepSinceMs = now
        stepGotHandshake = false
        val remaining = activeRacers.filter { it !in leftOut }.joinToString(",") { it.lane.id }
        onLog("Relay narrowing stuck race -> trying [$remaining]", false)
    }

    private fun pumpTlsDown(path: Path, stream: InputStream) {
        var prefix = ByteArray(8)
        var counter = 0L
        var hasDataHeader = false
        try {
            val input = DataInputStream(BufferedInputStream(stream))
            val header = ByteArray(2)
            while (!closed.get() && !path.dropped) {
                input.readFully(header)
                val type = (header[0].toInt() and 0xFF) ushr 6
                val size = ((header[0].toInt() and 0x3F) shl 8) or (header[1].toInt() and 0xFF)
                val packet = when (type) {
                    TYPE_NORMAL -> ByteArray(size).also { input.readFully(it) }
                    TYPE_DATA -> ByteArray(size + WG_DATA_HEADER).also { p ->
                        if (!hasDataHeader || size + WG_DATA_HEADER > MAX_FRAME) {
                            throw IOException("invalid compressed frame")
                        }
                        System.arraycopy(prefix, 0, p, 0, 8)
                        putLongLe(p, 8, counter)
                        input.readFully(p, WG_DATA_HEADER, size)
                    }
                    else -> throw IOException("unknown frame type $type")
                }
                if (type == TYPE_NORMAL && isWgData(packet)) {
                    prefix = packet.copyOfRange(0, 8)
                    counter = getLongLe(packet, 8)
                    hasDataHeader = true
                }
                if (isWgData(packet)) counter++
                deliverDown(path, packet)
            }
        } catch (e: Throwable) {
            if (!closed.get()) dropPath(path, "rx:${e.javaClass.simpleName}")
        }
    }

    private fun deliverDown(path: Path, packet: ByteArray) {
        if (closed.get() || path.dropped) return
        val now = SystemClock.elapsedRealtime()
        path.markReceived(packet, now)
        totalDownPackets++
        path.bytesDown += packet.size.toLong()
        if (packet.isNotEmpty() && packet[0] == 2.toByte()) {
            synchronized(lock) {
                if (!raceAnswered) {
                    raceAnswered = true
                    raceAnsweredAtMs = now
                }
            }
            if (!handshakeSeen) {
                handshakeSeen = true
                onLog("Relay ${path.lane.id}: WG handshake reply!", false)
            }
        }
        if (isPayload(packet)) {
            path.dataPacketsDown++
            if (!dataSeen && path.dataPacketsDown >= 1) {
                declareWinner(path)
            }
        }
        wgPeer?.let { peer ->
            runCatching {
                localUdp.send(DatagramPacket(packet, packet.size, peer))
            }
        }
    }

    private fun declareWinner(path: Path) {
        val losers: List<Path>
        synchronized(lock) {
            if (winner != null || closed.get()) return
            winner = path
            everWon = true
            dataSeen = true
            winningLaneId = path.lane.id
            losers = activeRacers.filter { it !== path }
            activeRacers.clear()
            activeRacers.add(path)
            leftOut.clear()
        }
        losers.forEach { it.dropped = true; it.close() }
        val stamp = "${path.lane.id}|${System.currentTimeMillis()}"
        writeRouteCacheEntries(appCtx, serverRouteKey() to stamp, netRouteKey() to stamp)
        onLog("Relay WINNER -> ${path.lane.id} (real data rx=${path.bytesDown}B)", false)
    }

    private fun dropPath(path: Path, reason: String, stalled: Boolean = false) {
        if (path.dropped) return
        path.dropped = true
        val wasWinner: Boolean
        synchronized(lock) {
            wasWinner = (winner === path)
            if (wasWinner) winner = null
            activeRacers.remove(path)
            leftOut.remove(path)
            if (stalled) {
                avoidUntil[path.lane.id] = SystemClock.elapsedRealtime() + AVOID_TTL_MS
            }
        }
        path.close()
        if (!closed.get()) {
            onLog("Relay ${path.lane.id} dropped ($reason)", wasWinner)
            if (wasWinner && stalled) {
                startDialWave()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toClose: List<Path>
        synchronized(lock) {
            toClose = activeRacers.toList()
            activeRacers.clear()
            leftOut.clear()
            winner = null
            recentUp.clear()
        }
        toClose.forEach { it.dropped = true; it.close() }
        dialingSockets.forEach { runCatching { it.close() } }
        dialingSockets.clear()
        runCatching { localUdp.close() }
    }

    private object InetAddressHolder {
        val LOOPBACK: java.net.InetAddress = java.net.InetAddress.getByName("127.0.0.1")
    }

    companion object {
        const val PREFS_ROUTES = "proton_routes"
        private const val STEALTH_TLS_PORT = 443
        private const val TYPE_NORMAL = 0
        private const val TYPE_DATA = 2
        private const val WG_DATA_HEADER = 16
        private const val WG_KEEPALIVE = 32
        private const val MAX_FRAME = 2048
        private const val SEND_QUEUE = 128
        private const val RECENT_MAX = 24
        private const val RECENT_MAX_AGE_MS = 8_000L
        private const val CONNECT_V6_MS = 3_500
        private const val CONNECT_V4_MS = 3_000
        private const val TLS_HANDSHAKE_MS = 3_500
        private const val UDP_DELAY_MS = 550L
        private const val AVOID_LATE_MS = 1_600L
        private const val AVOID_TTL_MS = 90_000L
        private const val RACE_GAP_MS = 1_500L
        private const val STUCK_MS = 2_800L
        private const val TURN_MS = 3_200L
        private const val STALE_MS = 8_000L
        private const val STALL_MS = 9_000L

        private val IP_SCRUB = Regex("/?\\[?[0-9a-fA-F]*[:.][0-9a-fA-F:.]{5,}\\]?(\\s*\\(port \\d+\\))?")
        private val RNG = SecureRandom()
        private val TLDS = listOf("com", "net", "org", "it", "fr", "me", "es", "tr", "info", "xyz")

        fun clearRouteCache(context: Context) {
            runCatching { routeCacheFile(context).delete() }
            runCatching {
                context.applicationContext.getSharedPreferences(PREFS_ROUTES, Context.MODE_PRIVATE)
                    .edit().clear().apply()
            }
        }

        private fun routeCacheFile(context: Context): java.io.File =
            java.io.File(java.io.File(context.applicationContext.filesDir, "proton").apply { mkdirs() }, "route_cache.json")

        private fun readRouteCache(context: Context): org.json.JSONObject =
            runCatching {
                val f = routeCacheFile(context)
                if (!f.exists() || f.length() < 2L) org.json.JSONObject()
                else org.json.JSONObject(f.readText(Charsets.UTF_8))
            }.getOrDefault(org.json.JSONObject())

        private fun writeRouteCacheEntries(context: Context, vararg entries: Pair<String, String>) {
            runCatching {
                val obj = readRouteCache(context)
                entries.forEach { (k, v) -> obj.put(k, v) }
                // Bound cache size gently
                if (obj.length() > 160) {
                    val keys = obj.keys().asSequence().toList().take(40)
                    keys.forEach { obj.remove(it) }
                }
                val f = routeCacheFile(context)
                val tmp = java.io.File(f.parentFile, "route_cache.json.tmp")
                tmp.writeText(obj.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(f)) {
                    f.writeText(obj.toString(), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }

        fun findPhysicalNetwork(context: Context): Network? {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = cm.activeNetwork
            val candidates = cm.allNetworks.mapNotNull { net ->
                val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                val score = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 3
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                    else -> 1
                } + (if (net == active) 6 else 0) + (if (hasUsableIpv6(context, net)) 1 else 0)
                net to score
            }
            return candidates.maxByOrNull { it.second }?.first
        }

        fun hasUsableIpv6(context: Context, network: Network?): Boolean {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val target = network ?: return false
            val lp = runCatching { cm.getLinkProperties(target) }.getOrNull() ?: return false
            return lp.linkAddresses.any {
                val addr = it.address
                addr is Inet6Address && !addr.isLinkLocalAddress && !addr.isLoopbackAddress
            }
        }

        private fun isWgData(p: ByteArray) =
            p.size >= WG_DATA_HEADER && p[0] == 4.toByte() && p[1] == 0.toByte() && p[2] == 0.toByte() && p[3] == 0.toByte()

        private fun isPayload(p: ByteArray) =
            p.size > WG_KEEPALIVE && p[0] == 4.toByte() && p[1] == 0.toByte() && p[2] == 0.toByte() && p[3] == 0.toByte()

        private fun putLongLe(b: ByteArray, at: Int, v: Long) {
            for (i in 0 until 8) b[at + i] = (v ushr (8 * i)).toByte()
        }

        private fun getLongLe(b: ByteArray, at: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = v or ((b[at + i].toLong() and 0xFF) shl (8 * i))
            return v
        }

        private fun randomServerName(): String {
            val n = 4 + RNG.nextInt(9)
            val label = CharArray(n) { 'a' + RNG.nextInt(26) }
            return String(label) + "." + TLDS[RNG.nextInt(TLDS.size)]
        }

        // Inner TLS wrapper only obscures WireGuard traffic; WireGuard authenticates the peer via X25519.
        private val TRUST_ALL_SSL: SSLContext by lazy {
            SSLContext.getInstance("TLS").apply {
                init(
                    null,
                    arrayOf<TrustManager>(object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }),
                    RNG,
                )
            }
        }
    }
}
