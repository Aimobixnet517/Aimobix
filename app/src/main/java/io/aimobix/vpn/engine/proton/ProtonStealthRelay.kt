package io.aimobix.vpn.engine.proton

import io.aimobix.vpn.engine.sni.SniShield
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
import java.net.ServerSocket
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
 * Field measurements on censored IPv6 cellular lines (from open-source reference data)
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

    enum class Lane(
        val id: String,
        val isStealth: Boolean,
        val isIpv6: Boolean,
        val fragmentTls: Boolean = false,
        val tlsPort: Int = STEALTH_TLS_PORT,
    ) {
        V6("v6-stealth", true, true, fragmentTls = false, tlsPort = STEALTH_TLS_PORT),
        V6_FRAG("v6-frag", true, true, fragmentTls = true, tlsPort = STEALTH_TLS_PORT),
        U6("u6-udp", false, true),
        V4_FRAG("v4-frag", true, false, fragmentTls = true, tlsPort = STEALTH_TLS_PORT),
        V4("v4-stealth", true, false, fragmentTls = false, tlsPort = STEALTH_TLS_PORT),
        V4_ALT("v4-8443", true, false, fragmentTls = true, tlsPort = ALT_STEALTH_TLS_PORT),
        U4("u4-udp", false, false),
    }

    private abstract class Path(val lane: Lane, val setupMs: Long) {
        val openedAtMs: Long = SystemClock.elapsedRealtime()
        @Volatile var dropped = false
        @Volatile var retired = false
        @Volatile var dataPacketsDown = 0
        @Volatile var bytesDown = 0L
        @Volatile var bytesTotal = 0L
        @Volatile var lastRxMs = SystemClock.elapsedRealtime()
        @Volatile var lastInitSentMs = 0L
        @Volatile var waitingSinceMs = 0L

        fun markSent(packet: ByteArray, nowMs: Long) {
            bytesTotal += packet.size
            if (packet.isNotEmpty() && packet[0] == 1.toByte()) {
                lastInitSentMs = nowMs
            } else if (isPayload(packet) && waitingSinceMs == 0L) {
                waitingSinceMs = nowMs
            }
        }

        fun markReceived(packet: ByteArray, nowMs: Long) {
            lastRxMs = nowMs
            bytesTotal += packet.size
            if (packet.isNotEmpty() && packet[0] == 2.toByte()) {
                lastInitSentMs = 0L
            }
            if (isPayload(packet)) {
                waitingSinceMs = 0L
            }
        }

        fun isSilentSinceHandshake(nowMs: Long): Boolean =
            ProtonRelayRecoveryPolicy.isHandshakeSilent(lastInitSentMs, nowMs)

        fun isStalled(nowMs: Long): Boolean =
            waitingSinceMs > 0L && nowMs - waitingSinceMs >= STALL_MS

        fun needsRotation(nowMs: Long): Boolean =
            lane.isStealth && (bytesTotal >= ROTATE_BYTES || nowMs - openedAtMs >= ROTATE_AGE_MS)

        abstract fun offer(packet: ByteArray): Boolean
        abstract fun start()
        abstract fun close()
    }

    private inner class TlsStealthPath(
        lane: Lane,
        setupMs: Long,
        private val socket: Socket,
        private val extraClose: Closeable? = null,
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
            runCatching { extraClose?.close() }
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

    /** Refresh the cell/Wi-Fi Network before every dial. Android can invalidate a Network
     * handle during SIM handover; a cached handle then throws ENONET for every relay lane. */
    private fun currentPhysicalNetwork(): Network? = findPhysicalNetwork(appCtx) ?: physicalNet

    /** Whether the underlying (non-VPN) network currently has a usable IPv6 route. */
    val hasDeviceV6: Boolean = hasUsableIpv6(appCtx, physicalNet)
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

    /**
     * Set when the race narrows down to exactly ONE remaining racer; cleared whenever the
     * race has 2+ racers or a fresh wave starts. Used to log the solo transition exactly
     * once and to keep the solo-state consistent across drops/narrowing steps.
     */
    @Volatile private var soloStuckSinceMs = 0L

    /** First WG initiation offered to racers of the current wave (0 = none yet). */
    @Volatile private var raceInitOfferedMs = 0L
    @Volatile private var lastRaceAtMs = 0L

    /** Consecutive dial waves that ended with zero live paths (anti-storm backoff). */
    @Volatile private var emptyWaveStreak: Int = 0
    /** lastRaceAtMs value already counted into [emptyWaveStreak]. */
    @Volatile private var countedEmptyAtMs: Long = 0L
    @Volatile private var everWon = false

    @Volatile private var wgPeer: SocketAddress? = null
    @Volatile private var winner: Path? = null
    @Volatile private var spare: Path? = null
    @Volatile private var spareDialing: Boolean = false
    @Volatile private var lastSpareCheckMs: Long = 0L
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
            // Auto race, ordered for this network reality (measured 2026): raw WireGuard UDP
            // completes from Iran while TLS lanes to a blocked SNI are reset before the
            // certificate — so UDP grabs the first Noise_IK initiation, Stealth follows as
            // the fallback for networks that DO cut UDP. The remembered-winner route cache
            // above still promotes whichever lane actually won here last time.
            if (allowV6 && allowUdp) add(Lane.U6)
            if (allowV4 && allowUdp) add(Lane.U4)
            if (allowV6 && allowStealth) {
                add(Lane.V6_FRAG)
                add(Lane.V6)
            }
            if (allowV4 && allowStealth) {
                add(Lane.V4_FRAG)
                add(Lane.V4)
                add(Lane.V4_ALT)
            }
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
        // Independent liveness watchdog: detects dead racers & never-answered waves even when
        // no packets are flowing through pumpUp, forcing fresh dial waves to recover fast.
        thread(name = "prt-relay-watchdog", isDaemon = true) { pumpWatchdog() }
        // Start dialing immediately in parallel so TLS Stealth is warm when WG sends its first packet!
        startDialWave()
    }

    private fun startDialWave() {
        val now = SystemClock.elapsedRealtime()
        val avoided: Set<String>
        synchronized(lock) {
            if (closed.get() || winner != null) return
            // While every dial keeps failing (GFW blackhole episodes) stretch the gap
            // between waves exponentially so 4-lane × 2-attempt storms stop hammering
            // the network — one fresh wave per8s max until a racer comes alive.
            val gap = if (emptyWaveStreak > 0) {
                (RACE_GAP_MS shl emptyWaveStreak.coerceAtMost(3)).coerceAtMost(EMPTY_GAP_MAX_MS)
            } else {
                RACE_GAP_MS
            }
            if (lastRaceAtMs > 0L && now - lastRaceAtMs < gap) return
            lastRaceAtMs = now
            raceFirstSendMs = 0L
            raceInitOfferedMs = 0L
            raceAnswered = false
            raceAnsweredAtMs = 0L
            raceNarrowing = false
            stepSinceMs = now
            stepGotHandshake = false
            leftOut.clear()
            soloStuckSinceMs = 0L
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
                    } else if (lane == Lane.V4_ALT) {
                        Thread.sleep(ALT_PORT_DELAY_MS)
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
                            emptyWaveStreak = 0 // a live path proves the network works again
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
            val network = currentPhysicalNetwork()
            network?.bindSocket(s)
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
            var bridgeClose: Closeable? = null
            try {
                val t0 = SystemClock.elapsedRealtime()
                val network = currentPhysicalNetwork()
                val sock = network?.socketFactory?.createSocket() ?: Socket()
                raw = sock
                dialingSockets.add(sock)
                if (closed.get()) {
                    sock.close()
                    return null
                }
                sock.tcpNoDelay = true
                sock.keepAlive = true
                runCatching { sock.receiveBufferSize = HIGH_SPEED_SOCK_BUF }
                runCatching { sock.sendBufferSize = HIGH_SPEED_SOCK_BUF }
                runCatching { sock.trafficClass = 0xB8 } // DSCP EF low-latency hint
                val connectMs = if (lane.isIpv6) CONNECT_V6_MS else CONNECT_V4_MS
                sock.connect(InetSocketAddress(host, lane.tlsPort), connectMs)
                sock.soTimeout = TLS_HANDSHAKE_MS
                // With the SNI setting on, the first attempt sends the user's name once the test got
                // through with it, otherwise one of the suggested names; the second stays random.
                val shield = SniShield.load(appCtx).takeIf { it.enabled && attempt == 0 }
                val chosen = shield?.let {
                    if (SniShield.verified(appCtx, "proton", it.sni)) it.sni else SniShield.SUGGESTIONS.random().sni
                }
                val sni = chosen ?: randomServerName()
                val ssl: SSLSocket = if (lane.fragmentTls) {
                    val (fragSsl, closable) = wrapWithFragmentedTls(
                        remote = sock,
                        sni = sni,
                        port = lane.tlsPort,
                        splitOffset = FRAG_SPLIT_OFFSET,
                        gapMs = FRAG_GAP_MS,
                    )
                    bridgeClose = closable
                    fragSsl
                } else {
                    (TRUST_ALL_SSL.socketFactory.createSocket(sock, sni, lane.tlsPort, true) as SSLSocket).also {
                        it.sslParameters = it.sslParameters.apply {
                            serverNames = listOf(SNIHostName(sni))
                        }
                    }
                }
                ssl.soTimeout = TLS_HANDSHAKE_MS
                ssl.startHandshake()
                ssl.soTimeout = 0
                sock.soTimeout = 0
                // Match Proton's official Stealth client settle delay so server does not drop initial WG frame.
                Thread.sleep(100L)
                val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                onLog("Relay ${lane.id} TLS up in ${ms}ms", false)
                return TlsStealthPath(lane, ms, ssl, bridgeClose ?: raw, ssl.inputStream, ssl.outputStream)
            } catch (e: Throwable) {
                runCatching { bridgeClose?.close() }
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

            // Active stall, handshake-silence, and proactive warm-spare rotation watchdog:
            // rotates Stealth TCP streams seamlessly BEFORE WireGuard's 120s rekey or NAT/DPI throttling!
            winner?.let { w ->
                when {
                    isInit && w.isSilentSinceHandshake(now) -> dropPath(w, "silent-after-handshake", stalled = true)
                    w.isStalled(now) -> dropPath(w, "data-stall", stalled = true)
                    w.needsRotation(now) -> rotateToSpare(w)
                    else -> maintainSpare(w, now)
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
                if (isInit && raceInitOfferedMs == 0L) raceInitOfferedMs = now
                // Active race narrowing (from the reference race design):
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
        if (inRace.isEmpty()) return
        if (inRace.size == 1) {
            // ONE LANE LEFT — keep it as the sole racer. The old code cleared `leftOut` in
            // this branch, putting every eliminated lane straight back into the race: the wave
            // then oscillated forever (narrow -> reset -> narrow ...) and no winner was ever
            // declared while the tunnel stayed dead. Never reset a solo race; the watchdog
            // escalates to a fresh dial wave if the lone racer proves silent.
            if (soloStuckSinceMs == 0L) {
                soloStuckSinceMs = now
                onLog("Relay narrowed to single lane [${inRace.first().lane.id}] — awaiting data", false)
            }
            return
        }
        val quickest = inRace.minOfOrNull { it.setupMs } ?: return
        val out = inRace.filter { it.setupMs == quickest }
        if (out.size == inRace.size) {
            // Every remaining racer tied on setup time — nobody can be eliminated this step,
            // so restart the narrowing cycle (only happens with 2+ lanes, never a solo lane).
            leftOut.clear()
            soloStuckSinceMs = 0L
        } else {
            leftOut.addAll(out)
            soloStuckSinceMs = if (inRace.size - out.size == 1) now else 0L
        }
        stepSinceMs = now
        stepGotHandshake = false
        val remaining = activeRacers.filter { it !in leftOut }.joinToString(",") { it.lane.id }
        onLog("Relay narrowing stuck race -> trying [$remaining]", false)
    }

    /**
     * Liveness watchdog (Vc96). Runs on its own 1 Hz tick so recovery never depends on
     * packets still arriving through [pumpUp]:
     *
     *  1. A racer that sent real WireGuard data and got nothing back within [STALL_MS] is
     *     dropped as stalled (was previously only checked for a declared WINNER — dead
     *     racers could sit in the race forever).
     *  2. A racer that sent a WG initiation and saw no handshake reply within
     *     [ProtonRelayRecoveryPolicy.HANDSHAKE_SILENCE_TIMEOUT_MS] (long enough for WireGuard's
     *     first retransmission) is dropped as stalled if the TLS/UDP path never answers.
     *  3. A whole wave that is actively sending yet NEVER received any handshake answer
     *     within [UNANSWERED_RESTART_MS] is torn down and re-dialed from scratch — this is
     *     exactly the "narrowing stuck race" 7.5-minute freeze from the field log.
     */
    private fun pumpWatchdog() {
        while (!closed.get()) {
            try {
                Thread.sleep(WATCHDOG_TICK_MS)
            } catch (_: InterruptedException) {
                return
            }
            try {
                if (winner != null || closed.get()) continue
                val now = SystemClock.elapsedRealtime()
                var stalled: List<Path> = emptyList()
                var redialReason: String? = null
                var inspect = false
                synchronized(lock) {
                    if (!closed.get() && winner == null) {
                        inspect = true
                        stalled = activeRacers.filter { path ->
                            path !in leftOut && (path.isStalled(now) || path.isSilentSinceHandshake(now))
                        }
                        val initOffered = raceInitOfferedMs
                        if (
                            stalled.isEmpty() &&
                            raceAnsweredAtMs == 0L &&
                            initOffered > 0L &&
                            now - initOffered >= UNANSWERED_RESTART_MS
                        ) {
                            redialReason = "wave never answered (${now - initOffered}ms after first init)"
                        } else if (
                            activeRacers.isEmpty() && spare == null &&
                            lastRaceAtMs > 0L && raceAnsweredAtMs == 0L
                        ) {
                            // Every lane dial of the last wave failed (timeout/refused) —
                            // pumpUp only re-dials while WireGuard still pushes packets, so
                            // during WG backoff nothing would ever recover the relay.
                            // Count the dead wave once (feeds the gap backoff) and force a
                            // fresh wave after 12s of emptiness.
                            if (countedEmptyAtMs != lastRaceAtMs && now - lastRaceAtMs >= DIAL_SETTLE_MS) {
                                countedEmptyAtMs = lastRaceAtMs
                                emptyWaveStreak = (emptyWaveStreak + 1).coerceAtMost(4)
                            }
                            if (now - lastRaceAtMs >= DIAL_FAIL_REDIAL_MS) {
                                redialReason = "no live paths (${now - lastRaceAtMs}ms after wave) — re-dialing"
                            }
                        }
                    }
                }
                if (!inspect) continue
                stalled.forEach { path ->
                    // Re-check under the current clock right before acting: the path may have
                    // just delivered data (winner declared) in the gap since the snapshot.
                    val fresh = SystemClock.elapsedRealtime()
                    val stillDead = synchronized(lock) {
                        !path.dropped && path !== winner && path !in leftOut &&
                            (path.isStalled(fresh) || path.isSilentSinceHandshake(fresh))
                    }
                    if (stillDead) {
                        val why = if (path.isStalled(fresh)) "data-stall" else "silent-after-handshake"
                        onLog("Relay racer ${path.lane.id} dead ($why) — dropping for fresh dial", false)
                        dropPath(path, why, stalled = true)
                    }
                }
                redialReason?.let { forceFullRedial(it) }
            } catch (_: Throwable) {
                // Never let the watchdog die: any transient error just costs one tick.
            }
        }
    }

    /**
     * Tears down the entire current race wave and immediately dials a fresh one. Used when a
     * wave can no longer converge on its own (never answered, or stuck on a lone silent lane).
     */
    private fun forceFullRedial(reason: String) {
        val stale: List<Path>
        synchronized(lock) {
            if (closed.get() || winner != null) return
            stale = activeRacers.toList() + listOfNotNull(spare)
            activeRacers.clear()
            leftOut.clear()
            spare = null
            raceFirstSendMs = 0L
            raceInitOfferedMs = 0L
            raceAnswered = false
            raceAnsweredAtMs = 0L
            raceNarrowing = false
            stepSinceMs = 0L
            stepGotHandshake = false
            soloStuckSinceMs = 0L
            lastRaceAtMs = 0L
        }
        stale.forEach { it.dropped = true; it.close() }
        if (closed.get()) return
        onLog("Relay race restart ($reason) -> fresh dial wave", true)
        startDialWave()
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
            soloStuckSinceMs = 0L
        }
        losers.forEach { it.dropped = true; it.close() }
        val stamp = "${path.lane.id}|${System.currentTimeMillis()}"
        writeRouteCacheEntries(appCtx, serverRouteKey() to stamp, netRouteKey() to stamp)
        onLog("Relay WINNER -> ${path.lane.id} (real data rx=${path.bytesDown}B)", false)
        if (path.lane.isStealth) ensureSpare(path.lane)
    }

    private fun ensureSpare(lane: Lane) {
        if (closed.get() || !lane.isStealth || spare != null || spareDialing) return
        spareDialing = true
        thread(name = "prt-spare-${lane.id}", isDaemon = true) {
            try {
                val next = dialStealth(lane) ?: return@thread
                val keep = synchronized(lock) {
                    val cur = winner
                    if (!closed.get() && cur != null && cur.lane == lane && spare == null) {
                        spare = next
                        true
                    } else {
                        false
                    }
                }
                if (keep) next.start() else next.close()
            } finally {
                spareDialing = false
            }
        }
    }

    private fun maintainSpare(currentWinner: Path, nowMs: Long) {
        if (!currentWinner.lane.isStealth || nowMs - lastSpareCheckMs < 2_500L) return
        lastSpareCheckMs = nowMs
        val expired = synchronized(lock) {
            spare?.takeIf { nowMs - it.openedAtMs > SPARE_MAX_AGE_MS }?.also {
                spare = null
                it.retired = true
            }
        }
        expired?.close()
        ensureSpare(currentWinner.lane)
    }

    private fun rotateToSpare(oldWinner: Path) {
        val next = synchronized(lock) {
            val s = spare ?: run {
                ensureSpare(oldWinner.lane)
                return
            }
            if (s.dropped || s.lane != oldWinner.lane) {
                spare = null
                s.close()
                return
            }
            spare = null
            winner = s
            oldWinner.retired = true
            s
        }
        onLog("Relay rotated ${oldWinner.lane.id} seamlessly (bytes=${oldWinner.bytesTotal / 1024}KB)", false)
        thread(name = "prt-retire-${oldWinner.lane.id}", isDaemon = true) {
            try { Thread.sleep(RETIRE_GRACE_MS) } catch (_: InterruptedException) {}
            oldWinner.dropped = true
            oldWinner.close()
        }
        ensureSpare(next.lane)
    }

    private fun dropPath(path: Path, reason: String, stalled: Boolean = false) {
        if (path.retired) {
            path.dropped = true
            path.close()
            return
        }
        if (path.dropped) return
        path.dropped = true
        val wasWinner: Boolean
        val spareTakeover: Path?
        synchronized(lock) {
            wasWinner = (winner === path)
            if (wasWinner) {
                val s = spare?.takeIf { !it.dropped && it.lane == path.lane }
                spareTakeover = s
                if (s != null) {
                    spare = null
                    winner = s
                } else {
                    winner = null
                }
            } else {
                spareTakeover = null
            }
            if (spare === path) spare = null
            activeRacers.remove(path)
            leftOut.remove(path)
            if (winner == null) {
                // Keep the solo-racer timestamp invariant: set exactly when one racer
                // remains, cleared otherwise, so the watchdog's solo timing never goes stale.
                val remaining = activeRacers.count { it !in leftOut }
                soloStuckSinceMs = if (remaining == 1) {
                    if (soloStuckSinceMs == 0L) SystemClock.elapsedRealtime() else soloStuckSinceMs
                } else {
                    0L
                }
            }
            if (stalled && spareTakeover == null) {
                avoidUntil[path.lane.id] = SystemClock.elapsedRealtime() + AVOID_TTL_MS
            }
        }
        path.close()
        if (!closed.get()) {
            if (spareTakeover != null) {
                onLog("Relay ${path.lane.id} dropped ($reason) -> instant warm spare takeover!", false)
                ensureSpare(spareTakeover.lane)
            } else {
                onLog("Relay ${path.lane.id} dropped ($reason)", wasWinner)
                if (wasWinner && stalled) {
                    startDialWave()
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toClose: List<Path>
        synchronized(lock) {
            toClose = buildList {
                addAll(activeRacers)
                spare?.let { add(it) }
                winner?.let { add(it) }
            }.distinct()
            activeRacers.clear()
            leftOut.clear()
            soloStuckSinceMs = 0L
            winner = null
            spare = null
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
        private const val ALT_STEALTH_TLS_PORT = 8443
        private const val FRAG_SPLIT_OFFSET = 2
        private const val FRAG_GAP_MS = 15L
        private const val TYPE_NORMAL = 0
        private const val TYPE_DATA = 2
        private const val WG_DATA_HEADER = 16
        private const val WG_KEEPALIVE = 32
        private const val MAX_FRAME = 2048
        private const val SEND_QUEUE = 128
        private const val RECENT_MAX = 24
        private const val RECENT_MAX_AGE_MS = 8_000L
        private const val CONNECT_V6_MS = 3_800
        private const val CONNECT_V4_MS = 3_500
        private const val TLS_HANDSHAKE_MS = 4_200
        private const val UDP_DELAY_MS = 550L
        private const val ALT_PORT_DELAY_MS = 850L
        private const val AVOID_LATE_MS = 1_600L
        private const val AVOID_TTL_MS = 60_000L
        private const val RACE_GAP_MS = 1_200L
        private const val STUCK_MS = 2_400L
        private const val TURN_MS = 2_800L
        // Race-recovery escalation (Vc96): a wave that never gets a handshake answer, or a
        // racer carrying real data with nothing coming back, must be torn down and re-dialed
        // instead of oscillating forever (the old `narrowing stuck race` loop left the tunnel
        // dead for minutes while the UI still showed "connected").
        private const val UNANSWERED_RESTART_MS = 12_000L
        // Total-dial-failure recovery: a wave whose dials ALL failed must be re-driven
        // even when WireGuard backs off; stretched while the block persists.
        private const val DIAL_SETTLE_MS = 8_000L
        private const val DIAL_FAIL_REDIAL_MS = 12_000L
        private const val EMPTY_GAP_MAX_MS = 8_000L
        private const val WATCHDOG_TICK_MS = 1_000L
        private const val STALL_MS = 5_000L
        private const val ROTATE_BYTES = 4_000_000L
        private const val ROTATE_AGE_MS = 105_000L // Rotate proactively before WireGuard's 120s rekey!
        private const val SPARE_MAX_AGE_MS = 14_000L
        private const val RETIRE_GRACE_MS = 8_000L
        private const val HIGH_SPEED_SOCK_BUF = 256 * 1024

        /**
         * Splits a single TLS 1.2/1.3 ClientHello record into two RFC 8446 §5.1 compliant
         * TLS handshake records (`splitOffset` bytes in record 1, remainder in record 2).
         * Field-measured on MCI & Irancell (Sep 2026, PoriyaVali/mirage): emitting these
         * two records in two separate TCP writes defeats SNI-matching DPI without root.
         */
        fun fragmentClientHelloToTwoRecords(raw: ByteArray, splitOffset: Int = FRAG_SPLIT_OFFSET): Pair<ByteArray, ByteArray>? {
            if (raw.size <= 5) return null
            val type = raw[0].toInt() and 0xFF
            val major = raw[1].toInt() and 0xFF
            if (type != 0x16 || major != 0x03) return null
            val minor = raw[2].toInt() and 0xFF
            val payloadLen = ((raw[3].toInt() and 0xFF) shl 8) or (raw[4].toInt() and 0xFF)
            if (payloadLen <= splitOffset || splitOffset <= 0 || raw.size < 5 + payloadLen) return null
            val restLen = payloadLen - splitOffset

            val rec1 = ByteArray(5 + splitOffset)
            rec1[0] = 0x16
            rec1[1] = 0x03
            rec1[2] = minor.toByte()
            rec1[3] = ((splitOffset ushr 8) and 0xFF).toByte()
            rec1[4] = (splitOffset and 0xFF).toByte()
            System.arraycopy(raw, 5, rec1, 5, splitOffset)

            val rec2 = ByteArray(5 + restLen)
            rec2[0] = 0x16
            rec2[1] = 0x03
            rec2[2] = minor.toByte()
            rec2[3] = ((restLen ushr 8) and 0xFF).toByte()
            rec2[4] = (restLen and 0xFF).toByte()
            System.arraycopy(raw, 5 + splitOffset, rec2, 5, restLen)
            return rec1 to rec2
        }

        /**
         * Wraps an already-connected [remote] TCP socket in a loopback-only relay that splits
         * the very first TLS ClientHello record into two separate TCP writes before streaming
         * all subsequent bytes bidirectionally at full speed.
         */
        fun wrapWithFragmentedTls(
            remote: Socket,
            sni: String,
            port: Int,
            splitOffset: Int = FRAG_SPLIT_OFFSET,
            gapMs: Long = FRAG_GAP_MS,
        ): Pair<SSLSocket, Closeable> {
            val server = ServerSocket(0, 1, InetAddressHolder.LOOPBACK)
            server.soTimeout = TLS_HANDSHAKE_MS
            val client = Socket()
            client.tcpNoDelay = true
            client.connect(InetSocketAddress(InetAddressHolder.LOOPBACK, server.localPort), 1_500)
            val accepted = server.accept()
            accepted.tcpNoDelay = true
            runCatching { server.close() }

            val remoteIn = remote.inputStream
            val remoteOut = remote.outputStream
            val acceptedIn = accepted.inputStream
            val acceptedOut = accepted.outputStream

            val tx = thread(name = "prt-frag-tx", isDaemon = true) {
                try {
                    val hdr = ByteArray(5)
                    var hdrRead = 0
                    while (hdrRead < 5) {
                        val n = acceptedIn.read(hdr, hdrRead, 5 - hdrRead)
                        if (n <= 0) return@thread
                        hdrRead += n
                    }
                    val recLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
                    val firstBuf = if (hdr[0] == 0x16.toByte() && hdr[1] == 0x03.toByte() && recLen in 1..16384) {
                        val full = ByteArray(5 + recLen)
                        System.arraycopy(hdr, 0, full, 0, 5)
                        var off = 5
                        while (off < full.size) {
                            val n = acceptedIn.read(full, off, full.size - off)
                            if (n <= 0) break
                            off += n
                        }
                        if (off == full.size) full else full.copyOf(off)
                    } else {
                        hdr
                    }

                    val split = fragmentClientHelloToTwoRecords(firstBuf, splitOffset)
                    if (split != null) {
                        remoteOut.write(split.first)
                        remoteOut.flush()
                        if (gapMs > 0L) runCatching { Thread.sleep(gapMs) }
                        remoteOut.write(split.second)
                        remoteOut.flush()
                    } else {
                        remoteOut.write(firstBuf)
                        remoteOut.flush()
                    }

                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = acceptedIn.read(buf)
                        if (n <= 0) break
                        remoteOut.write(buf, 0, n)
                        remoteOut.flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { remote.shutdownOutput() }
                }
            }
            val rx = thread(name = "prt-frag-rx", isDaemon = true) {
                try {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = remoteIn.read(buf)
                        if (n <= 0) break
                        acceptedOut.write(buf, 0, n)
                        acceptedOut.flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { accepted.close() }
                }
            }

            val ssl = TRUST_ALL_SSL.socketFactory.createSocket(client, sni, port, true) as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply {
                serverNames = listOf(SNIHostName(sni))
            }
            val closer = Closeable {
                runCatching { ssl.close() }
                runCatching { client.close() }
                runCatching { accepted.close() }
                runCatching { remote.close() }
                runCatching { tx.interrupt() }
                runCatching { rx.interrupt() }
            }
            return ssl to closer
        }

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
