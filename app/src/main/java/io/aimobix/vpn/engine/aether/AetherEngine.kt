package io.aimobix.vpn.engine.aether

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.telephony.TelephonyManager
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.engine.tor.TorSocksProbe
import io.aimobix.vpn.model.AetherSettings
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Aether method: the Aether engine (Cloudflare WARP over MASQUE/WireGuard, with
 * obfuscation, TLS fragmentation and ECH) runs as a child process from
 * `libaether.so`, answers on a local SOCKS5 port, and hev-socks5-tunnel — the
 * same bridge the Mozilla method uses — carries every flow from our TUN into it.
 *
 * Integration shape follows the Aether app itself (QW-AI-Code/Aether):
 *   device apps → TUN → hev-socks5-tunnel → 127.0.0.1:1819 → libaether.so → WARP → internet
 *
 * With protocol `auto` the engine is spawned on a ladder (masque → masque·h2 →
 * wg → gool) and the first attempt whose tunnel really serves wins, so a network
 * that cuts UDP still connects over TCP.
 */
class AetherEngine : VpnMethodEngine {
    override val descriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "اتر",
        nameEn = "Aether",
        engineTag = "WARP",
        supportsConfigs = false,
        supportsMethodSettings = true,
        supportsAuthWebView = false,
        isAvailable = runCatching {
            val ctx = io.aimobix.vpn.AimobixApp.appContextOrNull
            ctx == null || File(ctx.applicationInfo.nativeLibraryDir, ENGINE_BINARY).exists()
        }.getOrDefault(true),
        isComingSoon = false,
    )

    override val capabilities: MethodCapabilities = MethodCapabilities(
        supportsCustomAdBlockList = false, // engine --route-block takes inline rules, not the 140k list
        supportsEncryptedDns = false,      // --dns accepts plain ip / ip:port resolvers only
        supportsIpv6Dns = true,
        supportsSplitTunnel = true,        // enforced on our TUN builder via addDisallowedApplication
        supportsAutoMtu = false,           // fixed 1280 — the value that works on Iranian mobile networks
        hasBuiltInAdFilter = false,
        isVpnTunnel = true,
        supportsCustomIpDns = true,
    )

    override val isCoreBundled: Boolean = true

    @Volatile private var process: Process? = null
    @Volatile private var servingAtMs: Long = 0L
    /** Which listener answered "listening on" — chain modes serve the exit on 1820/1821. */
    @Volatile private var servingPort: Int = 0
    @Volatile private var fatalLine: String? = null
    @Volatile private var lastProtocol: String = ""
    @Volatile private var started: Boolean = false
    /** The exit listener hev-socks5-tunnel dials (1819, or the chain's own port). */
    @Volatile private var activePort: Int = AetherArgs.SOCKS_PORT
    /** Set when a chosen exit country refused every tunnel and the ladder retried with any exit. */
    @Volatile var droppedExitCountry: Boolean = false
        private set
    private val tail = ArrayDeque<String>()
    private var tunDescriptor: ParcelFileDescriptor? = null
    private var latestPolicy: GlobalVpnPolicy? = null

    // ------------------------------------------------------------------ engine process

    private fun engineBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, ENGINE_BINARY)

    private fun workDir(context: Context): File =
        File(context.filesDir, "aether").apply { mkdirs() }

    private fun spawn(context: Context, args: List<String>): Process {
        val bin = engineBinary(context)
        check(bin.exists()) { "Aether engine binary missing: $ENGINE_BINARY (run scripts/prepare-aether-engine.sh)" }
        // The extracted library is a program here, not just something to dlopen: without the
        // exec bit ProcessBuilder fails with EACCES and every protocol option "errors out".
        if (!bin.canExecute()) {
            runCatching { bin.setExecutable(true) }
                .onFailure { AppLog.warn(LogCategory.AETHER, "could not set the exec bit on $ENGINE_BINARY: ${it.message}") }
        }
        val dir = workDir(context)
        val builder = ProcessBuilder(listOf(bin.absolutePath) + args)
            .directory(dir)
            .redirectErrorStream(true)
        builder.environment().apply {
            // The engine is an EXECUTABLE: its dynamic linker only searches system paths
            // and LD_LIBRARY_PATH, so libc++_shared.so (BoringSSL's C++ runtime) must be
            // pointed at explicitly or it dies before main().
            put("LD_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir)
            put("HOME", dir.absolutePath)
            put("TMPDIR", dir.absolutePath)
        }
        val proc = builder.start()
        Thread({
            try {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { ingest(it) }
                }
            } catch (_: Exception) {
            } finally {
                AppLog.info(LogCategory.AETHER, "engine output stream closed")
            }
        }, "aether-log").apply { isDaemon = true }.start()
        return proc
    }

    /**
     * Kills any live process running this app's engine binaries. Android exposes no
     * port-to-pid map to apps, but /proc/<pid>/cmdline of our OWN uid is readable: a
     * leaked libaether.so / libpsiphon-tunnel-core.so (including grandchildren the
     * engine forked) shows its full binary path, which no other app shares.
     */
    private fun killStaleEngines(context: Context) {
        val needles = listOf(
            File(context.applicationInfo.nativeLibraryDir, ENGINE_BINARY).absolutePath,
            File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY).absolutePath,
        )
        val self = android.os.Process.myPid()
        File("/proc").listFiles().orEmpty().forEach { dir ->
            if (!dir.name.all { it in '0'..'9' }) return@forEach
            val pid = dir.name.toIntOrNull() ?: return@forEach
            if (pid == self) return@forEach
            val cmdline = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@forEach
            val text = String(cmdline, Charsets.UTF_8).replace(0.toChar(), ' ')
            if (needles.none { text.contains(it) }) return@forEach
            AppLog.warn(LogCategory.AETHER, "killing stale engine pid=$pid (${text.take(120)})")
            // android.os.Process works from API 1 (ProcessHandle needs API 26, our
            // minSdk is 24) and SIGKILL is exactly right for a stale engine — the
            // port frees at once, or choosePort falls back to a neighbour.
            runCatching { android.os.Process.killProcess(pid) }
        }
    }

    /** First candidate that accepts a bind, else the first (the engine then says why). */
    private fun choosePort(candidates: List<Int>): Int =
        candidates.firstOrNull { portFree(it) } ?: candidates.first()

    private fun portFree(port: Int): Boolean = runCatching {
        java.net.ServerSocket().use { sock ->
            sock.reuseAddress = true
            sock.bind(java.net.InetSocketAddress(AetherArgs.SOCKS_HOST, port))
        }
    }.isSuccess

    /** Reads the engine's own words: the serving marker, fatal errors, a short tail. */
    private fun ingest(line: String) {
        // Every listener announces itself as "[+] … listening on 127.0.0.1:PORT" — the
        // main one as "socks5 server", the chain listeners as "tor socks5" / "psiphon
        // socks5". Match the family, then remember WHICH listener came up.
        if (line.contains("listening on") && line.contains("socks")) {
            if (servingAtMs == 0L) servingAtMs = SystemClock.elapsedRealtime()
            line.substringAfterLast(':', "").trim().toIntOrNull()?.let { servingPort = it }
        }
        val trimmed = line.trimStart()
        // A fatal engine line aborts the attempt; "panicked" catches Rust panics that
        // never print the "Error:" prefix (they were invisible as "no tunnel in …s").
        if (trimmed.startsWith("Error") || trimmed.contains("panicked")) {
            fatalLine = trimmed.take(400)
            AppLog.warn(LogCategory.AETHER, trimmed.take(200))
        }
        synchronized(tail) {
            tail.addLast(line.take(300))
            while (tail.size > TAIL_LINES) tail.removeFirst()
        }
    }

    /**
     * Waits until the engine really ANSWERS on its SOCKS port — the engine only
     * starts serving once its tunnel is up, which is exactly what we must wait for
     * (a bound-but-not-serving port proves nothing; see Aether 1.7.0 notes).
     */
    private suspend fun waitServing(proc: Process, deadlineMs: Long, port: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + deadlineMs
        while (SystemClock.elapsedRealtime() < deadline) {
            // The listener that matters is the one carrying the chosen exit, not just any.
            if (servingAtMs > 0L && servingPort == port) return true
            if (fatalLine != null) return false
            if (!proc.isAlive) return false
            delay(200)
        }
        return servingAtMs > 0L && servingPort == port
    }

    private fun stopProcess(proc: Process?) {
        proc ?: return
        runCatching {
            proc.destroy()
            if (!proc.waitFor(GRACEFUL_EXIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
            }
        }
    }

    private fun stopInternals() {
        started = false
        runCatching { Tun2Socks.stop() }
        runCatching { tunDescriptor?.close() }
        tunDescriptor = null
        stopProcess(process)
        process = null
        servingAtMs = 0L
        servingPort = 0
        fatalLine = null
        lastProtocol = ""
        activePort = AetherArgs.SOCKS_PORT
        droppedExitCountry = false
        synchronized(tail) { tail.clear() }
    }

    // ------------------------------------------------------------------ argv helpers

    /** Plain IP resolvers from the global DNS policy; the engine rejects anything else. */
    private fun plainDns(policy: GlobalVpnPolicy): List<String> = runCatching {
        val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
        if (mode != DnsMode.IPV4 && mode != DnsMode.IPV6) return@runCatching emptyList<String>()
        endpoints.map { it.trim() }.filter { isNumericAddress(it) }.distinct().take(4)
    }.getOrDefault(emptyList())

    private fun isNumericAddress(value: String): Boolean = when {
        value.matches(IPV4_REGEX) -> true
        // ip:port (or a bare v6) — but never a URL such as https://dns.example/dns-query
        value.contains(':') -> !value.contains('/') && !value.contains(' ')
        else -> false
    }

    /**
     * TUN-side DNS: foreign resolvers FIRST (see the [TUNNEL_DNS] rationale at the
     * engine argv); the user's own plain resolvers remain as fallback.
     */
    private fun tunDns(policy: GlobalVpnPolicy): List<String> =
        (TUNNEL_DNS + plainDns(policy)).distinct().take(4)

    private fun applyApps(builder: VpnService.Builder, policy: GlobalVpnPolicy, context: Context) {
        val self = context.packageName
        // The engine's own outbound sockets must never loop back into our TUN.
        builder.addDisallowedApplication(self)
        for (pkg in policy.effectiveExcludedPackages(self)) {
            runCatching { builder.addDisallowedApplication(pkg) }
                .onFailure { AppLog.warn(LogCategory.AETHER, "excluded app $pkg missing") }
        }
    }

    /** The hev-socks5-tunnel config, in the exact shape the Aether app ships. */
    private fun writeHevConfig(context: Context, mtu: Int, socksPort: Int): File {
        val file = File(workDir(context), "hev.yaml")
        file.writeText(
            """
            tunnel:
              mtu: $mtu
              ipv4: $TUN_IPV4
              ipv6: '$TUN_IPV6'
            socks5:
              address: ${AetherArgs.SOCKS_HOST}
              port: $socksPort
              udp: 'udp'
            misc:
              task-stack-size: 86016
              connect-timeout: 12000
              tcp-read-write-timeout: 300000
              udp-read-write-timeout: 120000
              limit-nofile: 65535
              log-level: warn
            """.trimIndent(),
        )
        return file
    }

    /**
     * A SOCKS that accepts connections proves nothing about the exit: the handshake can
     * stay alive while the actual flow is black-holed. Ask for a real TCP round-trip to
     * the IP-echo host through the engine's own proxy; only then is the rung a winner.
     */
    private fun probeExit(port: Int): Boolean = runCatching {
        TorSocksProbe.connect(port, IP_ECHO_HOST, 443, EXIT_PROBE_MS).close()
    }.onFailure {
        AppLog.warn(LogCategory.AETHER, "exit probe failed: ${it.message}")
    }.isSuccess

    // ------------------------------------------------------------------ smart automatic

    /** What the raw network looks like before the engine launches (Smart Auto's fingerprint, subset). */
    private data class Fingerprint(
        val udpOk: Boolean,
        val quicOk: Boolean,
        val preferH2: Boolean,
        /** Coarse network identity for the per-network protocol memory (no permissions needed). */
        val operatorKey: String,
    )

    /**
     * Probes the network DIRECTLY — this app's sockets are excluded from its own TUN, so these
     * measurements always see the real operator path. All probes run in parallel; the whole
     * stage costs one timeout at worst (~2 s).
     *
     *  - udp: a real DNS answer over UDP/53 — is UDP round-tripping at all?
     *  - quic: a Version-Negotiation packet to the MASQUE gateways on UDP/443 — can QUIC work?
     *  - cellular + MCC 432: an Iranian SIM, where QUIC is routinely throttled and the
     *    MASQUE-over-HTTP/2 line is the one that passes (the reference app's `preferTcp`).
     */
    private suspend fun fingerprint(context: Context): Fingerprint = withContext(Dispatchers.IO) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val cellular = runCatching {
            val network = cm?.activeNetwork
            cm != null && network != null &&
                cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }.getOrDefault(false)
        val mcc = runCatching { context.getSystemService(TelephonyManager::class.java)?.networkOperator?.take(3) }
            .getOrNull().orEmpty()
        val iranCellular = cellular && mcc == "432"
        val (udpOk, quicOk) = coroutineScope {
            val u1 = async { udpDnsOk("1.1.1.1") }
            val u2 = async { udpDnsOk("8.8.8.8") }
            val q1 = async { quicVersionOk("162.159.198.1") }
            val q2 = async { quicVersionOk("162.159.198.2") }
            (u1.await() || u2.await()) to (q1.await() || q2.await())
        }
        val preferH2 = iranCellular || !udpOk || !quicOk
        val operatorKey = (if (cellular) "cell:${mcc.ifBlank { "?" }}" else "wifi") + if (iranCellular) ":ir" else ""
        AppLog.info(
            LogCategory.AETHER,
            "fingerprint: udp=$udpOk quic=$quicOk iranCellular=$iranCellular → preferH2=$preferH2 ($operatorKey)",
        )
        Fingerprint(udpOk, quicOk, preferH2, operatorKey)
    }

    /** A real A-record DNS query over UDP; any well-formed answer proves UDP survives. */
    private fun udpDnsOk(server: String, timeoutMs: Int = 2_000): Boolean = runCatching {
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            val query = byteArrayOf(
                0x1A, 0x2B, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(),
                'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
                3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                0, 0x00, 0x01, 0x00, 0x01,
            )
            sock.send(DatagramPacket(query, query.size, InetAddress.getByName(server), 53))
            val buf = ByteArray(512)
            sock.receive(DatagramPacket(buf, buf.size))
            buf[0] == 0x1A.toByte() && buf[1] == 0x2B.toByte()
        }
    }.getOrDefault(false)

    /**
     * A QUIC long-header packet with a reserved version to the MASQUE gateway: a Version
     * Negotiation answer proves UDP/443 round-trips — the precondition for MASQUE over HTTP/3.
     */
    private fun quicVersionOk(ip: String, timeoutMs: Int = 1_500): Boolean = runCatching {
        DatagramSocket().use { sock ->
            sock.soTimeout = timeoutMs
            val packet = ByteArray(1200)
            java.security.SecureRandom().nextBytes(packet)
            packet[0] = (0xC0 or (packet[0].toInt() and 0x0F)).toByte()
            packet[1] = 0x1a; packet[2] = 0x2a; packet[3] = 0x3a; packet[4] = 0x4a
            packet[5] = 8 // destination connection id length (8 random bytes follow)
            sock.send(DatagramPacket(packet, packet.size, InetAddress.getByName(ip), 443))
            val buf = ByteArray(1500)
            val reply = DatagramPacket(buf, buf.size)
            sock.receive(reply)
            reply.length >= 7 && (buf[0].toInt() and 0x80) != 0 &&
                buf[1].toInt() == 0 && buf[2].toInt() == 0 && buf[3].toInt() == 0 && buf[4].toInt() == 0
        }
    }.getOrDefault(false)

    /**
     * The ladder for THIS network: HTTP/2 first when UDP/QUIC is unhealthy or the SIM is
     * Iranian (the reference app's rule — h2 is the line that passed in Tehran), and the
     * protocol that worked last time on this kind of network moved to the front, so a
     * reconnect usually connects on the first rung.
     */
    private fun autoAttempts(
        context: Context,
        base: List<List<String>>,
        preferH2: Boolean,
        operatorKey: String,
    ): List<List<String>> {
        val ordered = if (preferH2) {
            base.sortedByDescending { AetherArgs.label(it) == "masque·h2" }
        } else {
            base
        }
        val winner = context.getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
            .getString(operatorKey, null)
            ?.takeIf { w -> ordered.any { AetherArgs.label(it) == w } }
            ?: return ordered
        val won = ordered.first { AetherArgs.label(it) == winner }
        return listOf(won) + ordered.filterNot { AetherArgs.label(it) == winner }
    }

    /** What the exit transport adds to the protocol label ("masque·h2+tor"). */
    private fun chainSuffix(exitMode: String): String = when (exitMode) {
        "psiphon" -> "+psiphon"
        "tor" -> "+tor"
        else -> ""
    }

    // ------------------------------------------------------------------ exit IP

    /**
     * The exit address through the engine's own SOCKS listener: the app is excluded from our
     * TUN, so a direct HTTPS lookup would read the physical line, not the tunnel (and the
     * generic service reports nothing at all for that reason).
     */
    suspend fun readExitIp(timeoutMs: Int = 15_000): Result<IpInfo> = withContext(Dispatchers.IO) {
        runCatching {
            check(isRunning()) { "Aether is not connected" }
            val plain = TorSocksProbe.connect(activePort, IP_ECHO_HOST, 443, timeoutMs)
            try {
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, IP_ECHO_HOST, 443, true) as SSLSocket
                tls.use { socket ->
                    socket.soTimeout = timeoutMs
                    socket.sslParameters = socket.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                    socket.startHandshake()
                    socket.outputStream.write(
                        "GET / HTTP/1.1\r\nHost: $IP_ECHO_HOST\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII),
                    )
                    socket.outputStream.flush()
                    val input = DataInputStream(socket.inputStream)
                    val head = StringBuilder()
                    while (head.indexOf("\r\n\r\n") < 0) {
                        val b = input.read()
                        if (b < 0) break
                        require(head.length < 8_192) { "IP echo headers too large" }
                        head.append(b.toChar())
                    }
                    val body = StringBuilder()
                    while (body.length < 4_096) {
                        val b = input.read()
                        if (b < 0) break
                        body.append(b.toChar())
                    }
                    val address = body.toString().trim()
                    require(address.isNotEmpty() && address.all { it in "0123456789abcdefABCDEF:." }) {
                        "Invalid exit IP"
                    }
                    val family = if (address.contains(':')) android.system.OsConstants.AF_INET6
                    else android.system.OsConstants.AF_INET
                    val parsed = android.system.Os.inet_pton(family, address) ?: error("Invalid exit IP")
                    require(!parsed.isAnyLocalAddress && !parsed.isLoopbackAddress &&
                        !parsed.isLinkLocalAddress && !parsed.isSiteLocalAddress) { "Invalid exit IP" }
                    if (address.contains(':')) IpInfo(ip = address, ipV6 = address)
                    else IpInfo(ip = address, ipV4 = address)
                }
            } finally {
                runCatching { plain.close() }
            }
        }
    }

    // ------------------------------------------------------------------ engine contract

    override suspend fun warmUp(context: Context) = withContext(Dispatchers.IO) {
        val ok = runCatching { engineBinary(context).exists() }.getOrDefault(false)
        ConnectTrace.record(if (ok) "Aether warmUp: engine binary present" else "Aether warmUp: $ENGINE_BINARY missing")
        workDir(context)
        Unit
    }

    override suspend fun refreshConfig() {
        // The engine discovers its own gateways; there is no server list to refresh.
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) = withContext(Dispatchers.IO) {
        val context = vpnService.applicationContext
        latestPolicy = policy
        // Recovery path: never stack a second engine or bridge on a live TUN.
        stopInternals()
        // A previous run's engine (or its psiphon helper) can outlive the service and
        // keep 1819 bound — every new rung then dies with "Address already in use"
        // (seen in the field: four rungs × three retries, all EADDRINUSE). Kill any
        // process running OUR binaries first, then bind the first free port.
        killStaleEngines(context)

        val settings: AetherSettings = policy.aetherSettings
        val bindPort = choosePort(AetherArgs.FALLBACK_PORTS)
        val chainPort = when (settings.exitMode) {
            "tor", "psiphon" -> choosePort(AetherArgs.FALLBACK_CHAIN_PORTS.getValue(settings.exitMode))
            else -> null
        }
        activePort = chainPort ?: bindPort
        if (bindPort != AetherArgs.SOCKS_PORT || (chainPort != null && chainPort != AetherArgs.socksPort(settings.exitMode))) {
            val note = "local ports were busy → bind=$bindPort${chainPort?.let { " chain=$it" } ?: ""}"
            AppLog.warn(LogCategory.AETHER, note)
            VpnStateBus.updateDetail("Aether · $note")
        }
        // Foreign resolvers first: every one of these queries rides the tunnel, so a
        // clean answer is reachable — while Iranian resolvers (Shecan & co) keep
        // poisoning blocked names like instagram.com even through a working tunnel.
        val dns = (TUNNEL_DNS + plainDns(policy)).distinct().take(4)

        // The Psiphon helper ships as libpsiphon-tunnel-core.so (jniLibs only keeps lib*.so);
        // the engine spawns it as a program, so it needs the exec bit like libaether.so.
        if (settings.exitMode == "psiphon") {
            runCatching {
                File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY).setExecutable(true)
            }.onFailure {
                AppLog.warn(LogCategory.AETHER, "could not set the exec bit on $PSIPHON_BINARY: ${it.message}")
            }
        }

        var lastError = "no attempt ran"

        /** Walks one ladder; returns the serving process, or null with [lastError] set. */
        val runLadder: suspend (AetherSettings) -> Process? = { effective ->
            val baseAttempts = AetherArgs.ladder(effective)
            // A single pinned protocol is the user's own choice; `auto` gets fingerprinted first.
            val automatic = baseAttempts.size > 1
            var netFingerprint: Fingerprint? = null
            val attempts = if (automatic) {
                VpnStateBus.updateDetail("Aether · scanning the network…")
                val fp = fingerprint(context)
                netFingerprint = fp
                autoAttempts(context, baseAttempts, fp.preferH2, fp.operatorKey)
            } else {
                baseAttempts
            }
            if (automatic) {
                ConnectTrace.record(
                    "Aether auto order: " + attempts.joinToString(" → ") { AetherArgs.label(it) },
                )
            }
            val chain = effective.exitMode != "warp"
            var outcome: Process? = null
            for ((index, protocol) in attempts.withIndex()) {
                // Rungs run on a fast turbo scan; the final rung gets the user's own (deeper)
                // pass — the reference app's ladder-then-deep-scan shape.
                val scanOverride = if (automatic && index != attempts.lastIndex) "turbo" else null
                val args = AetherArgs.build(effective, protocol, dns, scanOverride, bindPort, chainPort)
                val budget = when {
                    attempts.size == 1 -> SINGLE_ATTEMPT_MS
                    // A chain pays both hops' warm-up (Psiphon alone allows 180 s to come up).
                    chain -> if (index == attempts.lastIndex) CHAIN_LAST_MS else CHAIN_ATTEMPT_MS
                    index == attempts.lastIndex -> LADDER_LAST_MS
                    else -> LADDER_ATTEMPT_MS
                }
                servingAtMs = 0L
                servingPort = 0
                fatalLine = null
                synchronized(tail) { tail.clear() }
                val protoLabel = AetherArgs.label(protocol) + chainSuffix(effective.exitMode)
                ConnectTrace.record("Aether attempt ${index + 1}/${attempts.size}: ${args.joinToString(" ")}")
                VpnStateBus.updateDetail(
                    "Aether · trying $protoLabel (${index + 1}/${attempts.size})…",
                )
                val proc = runCatching { spawn(context, args) }.getOrElse { throw it }
                val serving = waitServing(proc, budget, activePort)
                // The serving marker only proves the LOCAL listener is up. Verify a real
                // round-trip leaves through the exit before trusting this rung — a
                // black-holed handshake must fall through to the next protocol.
                val exitOk = serving && withContext(Dispatchers.IO) { probeExit(activePort) }
                if (exitOk) {
                    lastProtocol = protoLabel
                    if (automatic) {
                        netFingerprint?.let { fp ->
                            context.getSharedPreferences(PREFS_AUTO, Context.MODE_PRIVATE)
                                .edit().putString(fp.operatorKey, AetherArgs.label(protocol)).apply()
                        }
                    }
                    ConnectTrace.record("Aether tunnel serving (proto=$lastProtocol)")
                    outcome = proc
                    break
                }
                lastError = fatalLine
                    ?: if (serving) {
                        "SOCKS serves but the exit is unreachable (traffic black-holed)"
                    } else if (!proc.isAlive) {
                        "engine exited (code ${runCatching { proc.exitValue() }.getOrDefault(-1)})"
                    } else {
                        "no tunnel within ${budget / 1000}s"
                    }
                AppLog.warn(LogCategory.AETHER, "attempt ${index + 1} failed: $lastError")
                // The engine's own last words: without them every failure looks identical.
                synchronized(tail) { tail.toList().takeLast(12) }.forEach {
                    AppLog.info(LogCategory.AETHER, "engine| $it")
                }
                stopProcess(proc)
            }
            outcome
        }

        var proc = runLadder(settings)
        // A chosen exit country the engine cannot satisfy would refuse EVERY tunnel forever.
        // Drop the filter, say so on screen, and let the service revert the saved choice —
        // a limited setting must return to its original state so the user can choose again.
        if (proc == null && settings.exitLoc.isNotBlank()) {
            droppedExitCountry = true
            val note = "exit country ${settings.exitLoc} unavailable — trying any exit"
            ConnectTrace.record("Aether: $note")
            VpnStateBus.updateDetail("Aether · $note…")
            AppLog.warn(LogCategory.AETHER, note)
            proc = runLadder(settings.copy(exitLoc = ""))
        }
        if (proc == null) throw IllegalStateException("Aether: $lastError")
        process = proc

        try {
            val mtu = MTU
            val configPath = writeHevConfig(context, mtu, activePort).absolutePath
            VpnStateBus.updateDetail("Aether · starting the tunnel…")
            val builder = createBuilder()
                .setSession("Aimobix")
                .setMtu(mtu)
                .addAddress(TUN_IPV4, TUN_IPV4_PREFIX)
                .addRoute("0.0.0.0", 0)
                .addAddress(TUN_IPV6, TUN_IPV6_PREFIX)
                .addRoute("::", 0)
            tunDns(policy).forEach { builder.addDnsServer(it) }
            applyApps(builder, policy, context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }
            val tun = builder.establish()
                ?: throw IllegalStateException("VPN permission was revoked before TUN establishment")
            try {
                if (!Tun2Socks.start(configPath, tun)) {
                    throw IllegalStateException("Aether TUN bridge (hev-socks5-tunnel) did not start")
                }
                tunDescriptor = tun
            } catch (t: Throwable) {
                runCatching { tun.close() }
                throw t
            }
            started = true
            ConnectTrace.record("Aether TUN up (mtu=$mtu, proto=$lastProtocol)")
        } catch (t: Throwable) {
            stopInternals()
            throw t
        }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        stopInternals()
        ConnectTrace.record("Aether stopped")
        Unit
    }

    override suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean) {
        // The engine reads its flags only at spawn; the complete policy is applied
        // on the next connect (the sheet says so when it saves).
        latestPolicy = policy
        AppLog.info(LogCategory.AETHER, "policy stored; applies on next connect (restart=$restartIfNeeded)")
    }

    override fun onPhysicalNetworkChanged(online: Boolean) {
        // The engine re-scans and reconnects on its own; a killed process would be
        // restarted by the user's next connect, not from here.
        AppLog.info(LogCategory.AETHER, "physical network online=$online")
    }

    override fun isRunning(): Boolean =
        started &&
            runCatching { process?.isAlive == true }.getOrDefault(false) &&
            runCatching { Tun2Socks.running }.getOrDefault(false)

    override fun currentLocation(): String =
        if (isRunning() && lastProtocol.isNotEmpty()) "Aether · $lastProtocol" else ""

    override suspend fun refreshServerConfigs(
        fetchRemote: Boolean,
        protocolFilter: String,
    ): List<io.aimobix.vpn.model.ServerConfigItem> = emptyList()

    companion object {
        const val ID = "aether"
        private const val ENGINE_BINARY = "libaether.so"

        /** Clean foreign pair every in-tunnel query prefers (rides the tunnel, uncensored). */
        private val TUNNEL_DNS = listOf("1.1.1.1", "8.8.8.8")

        /** Budget for the post-serving exit round-trip before a rung counts as working. */
        private const val EXIT_PROBE_MS = 10_000L

        private const val TAIL_LINES = 80
        private const val GRACEFUL_EXIT_MS = 250L

        /** One pinned protocol gets a long, patient run; the auto ladder shares the budget. */
        private const val SINGLE_ATTEMPT_MS = 420_000L
        private const val LADDER_ATTEMPT_MS = 110_000L
        /** The final rung scans deeply (the user's own scan mode), so it gets more time. */
        private const val LADDER_LAST_MS = 150_000L
        /** Chain rungs (Psiphon/Tor inside the tunnel) need both hops' warm-up time. */
        private const val CHAIN_ATTEMPT_MS = 240_000L
        private const val CHAIN_LAST_MS = 260_000L

        /** The Psiphon helper, packaged as a lib*.so so jniLibs keeps it. */
        private const val PSIPHON_BINARY = "libpsiphon-tunnel-core.so"

        /** Per-network protocol memory: operator key → the label that connected here. */
        private const val PREFS_AUTO = "aether_auto"
        /** Plain-IP echo over TLS; the body IS the address, no JSON or DNS involved. */
        private const val IP_ECHO_HOST = "api.ipify.org"

        /** Must equal the VpnService addAddress values (hev's tunnel.ipv4/ipv6). */
        private const val TUN_IPV4 = "10.10.14.1"
        private const val TUN_IPV4_PREFIX = 30
        private const val TUN_IPV6 = "fc00::10:10:14:1"
        private const val TUN_IPV6_PREFIX = 126

        /** 1280 — larger MTUs caused path-MTU failures on Iranian mobile networks. */
        private const val MTU = 1280

        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    }
}
