package io.aimobix.vpn.engine.tor

import IPtProxy.Controller
import IPtProxy.OnTransportEvents
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.torproject.jni.TorService
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Embedded Tor + PTs + hev TUN. UDP other than the mapped DNS service cannot be carried by Tor. */
class TorEngine : VpnMethodEngine {
    override val descriptor = VpnMethodDescriptor(
        id = ID, nameFa = "تور", nameEn = "Tor", engineTag = "Tor",
        supportsConfigs = false, supportsMethodSettings = true, isAvailable = true,
    )
    override val capabilities = MethodCapabilities(
        supportsCustomAdBlockList = false, supportsEncryptedDns = false,
        supportsIpv6Dns = false, supportsSplitTunnel = true, supportsAutoMtu = false,
        supportsCustomIpDns = false,
    )
    override val isCoreBundled = true
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pingJob: Job? = null
    private var vpn: ParcelFileDescriptor? = null
    private var tunConfig: File? = null
    private var tor: TorService? = null
    private var pendingService: CompletableDeferred<TorService>? = null
    private var binding: ServiceConnection? = null
    private var bound = false
    private var controller: Controller? = null
    private val activeTransports = mutableListOf<String>()
    private val running = AtomicBoolean(false)
    @Volatile private var selectedMode = ""
    @Volatile private var activeSocksPort = 0
    @Volatile private var shutdownUnconfirmed = false

    override suspend fun start(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy) = withContext(Dispatchers.IO) {
        check(!shutdownUnconfirmed) { "Previous Tor shutdown was not confirmed; restart the app" }
        check(!running.get() && vpn == null && !bound) { "Tor is already running or stopping" }
        val context = vpnService.applicationContext
        val settings = TorSettingsStore.load(context)
        val modes = if (settings.mode == TorSettingsStore.AUTO) listOf("obfs4", "snowflake", "webtunnel", "meek", "dnstt") else listOf(settings.mode)
        val catalog = TorBridgeCatalog.load(context)
        var lastError: Throwable? = null
        var socksPort = 0
        TorProgress.reset()
        for (mode in modes) {
            try {
                TorProgress.update(mode, 0, "starting")
                io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET, "Tor trying transport: $mode")
                val bridges = when (mode) {
                    TorSettingsStore.DIRECT -> emptyList()
                    TorSettingsStore.CUSTOM -> TorBridgeLines.parse(settings.bridgeLines)
                    else -> catalog.byTransport[mode].orEmpty().also { require(it.isNotEmpty()) { "No $mode bridges available" } }
                }
                val ports = startTransports(context, bridges)
                val section = if (mode == TorSettingsStore.DIRECT) TorClientConfig.directConfig()
                    else TorClientConfig.bridgeConfig(bridges.joinToString("\n") { it.torrc }, ports)
                writeTorConfig(context, section)
                VpnStateBus.updateDetail("Tor · $mode · 0%")
                val service = bindTor(context)
                tor = service
                socksPort = awaitCircuit(service, mode, if (settings.mode == TorSettingsStore.AUTO) 48_000L else 160_000L)
                // Bootstrap alone does not prove the candidate can pass HTTPS.
                // A failed probe must advance auto mode to the next transport.
                TorSocksProbe.exitIp(socksPort, 20_000)
                selectedMode = mode
                break
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                socksPort = 0
                TorProgress.fail(mode, error.message.orEmpty())
                io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.NET, "Tor $mode failed: ${error.message}")
                stopTorAndTransports(context)
                check(!shutdownUnconfirmed) { "Tor native shutdown could not be confirmed; restart the app" }
            }
        }
        check(socksPort in 1..65535) { "Tor could not establish a circuit: ${lastError?.message.orEmpty()}" }
        // App UID is excluded so Tor and pluggable transport sockets cannot loop into their own TUN.
        // That also means this app's own traffic is outside the Tor VPN.
        val config = File(context.noBackupFilesDir, "aimobix-tor-hev.yml")
        config.writeText(tunnelConfig(socksPort), Charsets.UTF_8)
        tunConfig = config
        val builder = createBuilder().setSession("Aimobix")
            .setMtu(1400).addAddress("172.19.0.1", 30).addRoute("0.0.0.0", 0)
            .addDnsServer("172.19.0.2").addAddress("fdfe:dcba:9876::1", 126).addRoute("::", 0)
        builder.addDisallowedApplication(context.packageName)
        for (pkg in policy.effectiveExcludedPackages(context.packageName)) runCatching { builder.addDisallowedApplication(pkg) }
        if (android.os.Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        val descriptor = builder.establish() ?: error("VPN permission revoked")
        // Own the descriptor before entering JNI; a thrown native call leaves state uncertain.
        vpn = descriptor
        val started = try { Tun2Socks.start(config.absolutePath, descriptor) } catch (failure: Throwable) {
            shutdownUnconfirmed = true
            throw failure
        }
        check(started) { "Tor TUN bridge did not start" }
        delay(250)
        check(Tun2Socks.running) { "Tor TUN bridge stopped during startup" }
        // A real HTTPS request over Tor SOCKS; this is not proof of device-wide no-leak routing.
        // The check endpoint confirms the current listener exits via Tor, not merely
        // that some unrelated local SOCKS proxy accepted the request.
        TorSocksProbe.exitIp(socksPort, 20_000)
        val latency = TorSocksProbe.measure(socksPort, 20_000)
        VpnStateBus.updatePingMs(latency)
        activeSocksPort = socksPort
        running.set(true)
        TorProgress.update(selectedMode, 100, "connected")
        pingJob = scope.launch {
            while (isActive && running.get()) {
                delay(30_000)
                val measured = runCatching { TorSocksProbe.measure(socksPort, 20_000) }.getOrNull()
                VpnStateBus.updatePingMs(measured ?: -1L)
            }
        }
    }

    private fun startTransports(context: Context, bridges: List<TorBridgeLines.Bridge>): Map<String, Int> {
        val names = bridges.mapNotNull { it.transport }.distinct()
        if (names.isEmpty()) return emptyMap()
        val events = object : OnTransportEvents {
            override fun connected(name: String?) = Unit
            override fun error(name: String?, error: Exception?) = Unit
            override fun stopped(name: String?, error: Exception?) = Unit
        }
        val state = File(context.noBackupFilesDir, "tor-pt").apply { mkdirs() }
        // IPtProxy initializes process-global transport registrations. Recreating the
        // controller between auto attempts can return a nil Go pointer (refnum 41).
        // Keep one controller for the lifetime of this process; stop its listeners
        // between attempts, but do not re-run its process-global initialization.
        val pt = controller ?: try {
            Controller(state.absolutePath, false, false, "ERROR", events).also { controller = it }
        } catch (error: RuntimeException) {
            throw IllegalStateException("Could not initialize Tor transports; restart Aimobix", error)
        }
        val snowflake = bridges.firstOrNull { it.transport == "snowflake" }
        if (snowflake != null) {
            val args = snowflake.torrc.split(' ').mapNotNull { token ->
                val at = token.indexOf('='); if (at > 0) token.substring(0, at) to token.substring(at + 1) else null
            }.toMap()
            pt.snowflakeIceServers = args["ice"].orEmpty()
            pt.snowflakeBrokerUrl = args["url"].orEmpty()
            pt.snowflakeFrontDomains = args["fronts"] ?: args["front"].orEmpty()
            pt.snowflakeAmpCacheUrl = ""
            pt.snowflakeSqsUrl = ""
            pt.snowflakeSqsCreds = ""
        }
        val ports = mutableMapOf<String, Int>()
        for (name in names) {
            pt.start(name, "")
            activeTransports.add(name)
            ports[name] = pt.port(name).toInt().also { require(it in 1..65535) { "$name transport failed to listen" } }
        }
        return ports
    }

    private fun writeTorConfig(context: Context, section: List<String>) {
        val target = TorService.getTorrc(context)
        val tmp = File(target.parentFile, "torrc.aimobix.tmp")
        tmp.writeText((listOf("ClientOnly 1", "AvoidDiskWrites 1") + section).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        check(tmp.renameTo(target)) { "Could not install Tor configuration" }
    }

    private suspend fun bindTor(context: Context): TorService {
        val pending = CompletableDeferred<TorService>()
        pendingService = pending
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                val service = (binder as? TorService.LocalBinder)?.service
                if (service == null) pending.completeExceptionally(IllegalStateException("Tor service binder unavailable"))
                else { tor = service; pending.complete(service) }
            }
            override fun onServiceDisconnected(name: ComponentName) { running.set(false) }
            override fun onBindingDied(name: ComponentName) { running.set(false); pending.completeExceptionally(IllegalStateException("Tor binding died")) }
            override fun onNullBinding(name: ComponentName) { pending.completeExceptionally(IllegalStateException("Tor binding unavailable")) }
        }
        binding = connection
        withContext(Dispatchers.Main.immediate) {
            bound = context.bindService(Intent(context, TorService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
        check(bound) { "Could not bind Tor service" }
        return withTimeoutOrNull(15_000) { pending.await() } ?: error("Tor service binding timed out")
    }

    private suspend fun awaitCircuit(service: TorService, mode: String, timeoutMs: Long): Int = withTimeoutOrNull(timeoutMs) {
        while (true) {
            val phase = service.getInfo("status/bootstrap-phase").orEmpty()
            val percent = Regex("(?:^|\\s)PROGRESS=(\\d{1,3})(?:\\s|$)").find(phase)?.groupValues?.get(1)?.toIntOrNull()
            if (percent != null) {
                val actual = percent.coerceIn(0, 100)
                TorProgress.update(mode, actual, "bootstrapping")
                VpnStateBus.updateDetail("Tor · $mode · $actual%")
            }
            val established = service.getInfo("status/circuit-established")?.trim()?.trim('"') == "1"
            val port = if (established) TorClientConfig.loopbackSocksPort(service.getInfo("net/listeners/socks")) else null
            if (port != null) return@withTimeoutOrNull port
            delay(500)
        }
        @Suppress("UNREACHABLE_CODE") 0
    } ?: error("Tor circuit bootstrap timed out")

    override suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
        running.set(false)
        activeSocksPort = 0
        pingJob?.cancelAndJoin()
        pingJob = null
        if (vpn != null && !shutdownUnconfirmed) {
            val stopped = runCatching { Tun2Socks.stop() }.getOrDefault(false)
            if (!stopped) shutdownUnconfirmed = true
            else { vpn?.close(); vpn = null; tunConfig?.delete(); tunConfig = null }
        }
        val context = io.aimobix.vpn.AimobixApp.appContextOrNull
        if (context != null) stopTorAndTransports(context)
        check(!shutdownUnconfirmed) { "Tor TUN shutdown could not be confirmed; restart app" }
    }

    private suspend fun stopTorAndTransports(context: Context) {
        val wasBound = bound
        val service = tor ?: if (bound) runCatching { withTimeoutOrNull(5_000) { pendingService?.await() } }.getOrNull() else null
        val conn = binding
        if (bound && conn != null) withContext(Dispatchers.Main.immediate) { context.unbindService(conn) }
        bound = false; binding = null; pendingService = null
        if (service != null) service.awaitNativeExit() else if (wasBound) shutdownUnconfirmed = true
        tor = null
        for (name in activeTransports.asReversed()) runCatching { controller?.stop(name) }
        activeTransports.clear()
    }

    suspend fun readExitIp(): Result<io.aimobix.vpn.model.IpInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val port = activeSocksPort
            check(running.get() && port in 1..65535) { "Tor is not connected" }
            TorSocksProbe.exitIp(port)
        }
    }

    override suspend fun refreshConfig() = Unit
    override fun isRunning(): Boolean = running.get() && runCatching { Tun2Socks.running }.getOrDefault(false)
    override fun currentLocation(): String = if (running.get()) "Tor · $selectedMode" else ""

    companion object {
        const val ID = "tor"
        private fun tunnelConfig(port: Int) = """
            tunnel:
              mtu: 1400
            socks5:
              address: '127.0.0.1'
              port: $port
              udp: 'udp'
            mapdns:
              address: 172.19.0.2
              port: 53
              network: 198.18.0.0
              netmask: 255.254.0.0
              cache-size: 10000
            misc:
              connect-timeout: 15000
              tcp-read-write-timeout: 300000
              udp-read-write-timeout: 30000
              max-session-count: 3000
        """.trimIndent() + "\n"
    }
}
