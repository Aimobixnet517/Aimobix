package io.aimobix.vpn.engine.aether

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.AetherSettings
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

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
    @Volatile private var fatalLine: String? = null
    @Volatile private var lastProtocol: String = ""
    @Volatile private var started: Boolean = false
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

    /** Reads the engine's own words: the serving marker, fatal errors, a short tail. */
    private fun ingest(line: String) {
        if (line.contains(SERVING_MARKER) && servingAtMs == 0L) {
            servingAtMs = SystemClock.elapsedRealtime()
        }
        val trimmed = line.trimStart()
        if (trimmed.startsWith("Error:")) {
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
    private suspend fun waitServing(proc: Process, deadlineMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + deadlineMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (servingAtMs > 0L) return true
            if (fatalLine != null) return false
            if (!proc.isAlive) return false
            delay(200)
        }
        return servingAtMs > 0L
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
        fatalLine = null
        lastProtocol = ""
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

    /** TUN-side DNS: the user's plain resolvers when set, else the public pair. */
    private fun tunDns(policy: GlobalVpnPolicy): List<String> =
        plainDns(policy).ifEmpty { listOf("1.1.1.1", "8.8.8.8") }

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
    private fun writeHevConfig(context: Context, mtu: Int): File {
        val file = File(workDir(context), "hev.yaml")
        file.writeText(
            """
            tunnel:
              mtu: $mtu
              ipv4: $TUN_IPV4
              ipv6: '$TUN_IPV6'
            socks5:
              address: ${AetherArgs.SOCKS_HOST}
              port: ${AetherArgs.SOCKS_PORT}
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

        val settings: AetherSettings = policy.aetherSettings
        val dns = plainDns(policy)
        val attempts = AetherArgs.ladder(settings.protocol)
        val perAttemptMs = if (attempts.size == 1) SINGLE_ATTEMPT_MS else LADDER_ATTEMPT_MS
        var lastError = "no attempt ran"

        for ((index, protocol) in attempts.withIndex()) {
            val args = AetherArgs.build(settings, protocol, dns)
            servingAtMs = 0L
            fatalLine = null
            synchronized(tail) { tail.clear() }
            ConnectTrace.record("Aether attempt ${index + 1}/${attempts.size}: ${args.joinToString(" ")}")
            val proc = runCatching { spawn(context, args) }.getOrElse { throw it }
            val serving = waitServing(proc, perAttemptMs)
            if (serving) {
                process = proc
                lastProtocol = AetherArgs.label(protocol)
                ConnectTrace.record("Aether tunnel serving (proto=$lastProtocol)")
                break
            }
            lastError = fatalLine
                ?: if (!proc.isAlive) {
                    "engine exited (code ${runCatching { proc.exitValue() }.getOrDefault(-1)})"
                } else {
                    "no tunnel within ${perAttemptMs / 1000}s"
                }
            AppLog.warn(LogCategory.AETHER, "attempt ${index + 1} failed: $lastError")
            stopProcess(proc)
            if (index == attempts.lastIndex) {
                throw IllegalStateException("Aether: $lastError")
            }
        }
        check(process != null) { "Aether: $lastError" }

        try {
            val mtu = MTU
            val configPath = writeHevConfig(context, mtu).absolutePath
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

        /** What `socks::serve` logs the moment the engine starts answering SOCKS5. */
        private const val SERVING_MARKER = "socks5 server listening on"
        private const val TAIL_LINES = 80
        private const val GRACEFUL_EXIT_MS = 250L

        /** One pinned protocol gets a long, patient run; the auto ladder shares the budget. */
        private const val SINGLE_ATTEMPT_MS = 420_000L
        private const val LADDER_ATTEMPT_MS = 110_000L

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
