package io.aimobix.vpn.engine.tor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.VpnService
import android.os.IBinder
import android.os.Parcel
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

/**
 * Embedded Tor + PTs + hev TUN. Tor carries no UDP: apart from the mapped DNS service, datagrams
 * are answered with "port unreachable" so apps fall back to TCP immediately.
 */
class TorEngine : VpnMethodEngine, TorCountryControl {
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
    private var maintenanceJob: Job? = null
    private var vpn: ParcelFileDescriptor? = null
    private var tunConfig: File? = null
    private var tor: TorService? = null
    private var pendingService: CompletableDeferred<TorService>? = null
    private var binding: ServiceConnection? = null
    private var bound = false
    private var transportBinding: ServiceConnection? = null
    private var transportBound = false
    private var transportBinder: IBinder? = null
    private var transportPending: CompletableDeferred<IBinder>? = null
    private val running = AtomicBoolean(false)
    @Volatile private var selectedMode = ""
    @Volatile private var activeSocksPort = 0
    @Volatile private var shutdownUnconfirmed = false

    override suspend fun start(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy) = withContext(Dispatchers.IO) {
        check(!shutdownUnconfirmed) { "Previous Tor shutdown was not confirmed; restart the app" }
        check(!running.get() && vpn == null && !bound) { "Tor is already running or stopping" }
        val context = vpnService.applicationContext
        val settings = TorSettingsStore.load(context)
        val automatic = settings.mode == TorSettingsStore.AUTO
        val prefs = context.getSharedPreferences(TorSettingsStore.PREFS, Context.MODE_PRIVATE)
        val modes = if (!automatic) listOf(settings.mode) else {
            // The transport that worked last time goes first: usually connects in one attempt.
            val winner = prefs.getString(KEY_WINNER, null)
            AUTO_ORDER.sortedBy { if (it == winner) 0 else 1 }
        }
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
                    else -> pickBridges(context, mode, catalog.byTransport[mode].orEmpty(), pinned = !automatic)
                        .also { require(it.isNotEmpty()) { "No $mode bridges available" } }
                }
                val ports = startTransports(context, bridges)
                val section = if (mode == TorSettingsStore.DIRECT) TorClientConfig.directConfig()
                    else TorClientConfig.bridgeConfig(bridges.joinToString("\n") { it.torrc }, ports)
                writeTorConfig(context, section)
                VpnStateBus.updateDetail("Tor · $mode · 0%")
                val service = bindTor(context)
                tor = service
                socksPort = awaitCircuit(service, mode, if (automatic) 90_000L else 160_000L, if (automatic) 30_000L else 90_000L)
                // Bootstrap alone does not prove the candidate can pass HTTPS.
                // A failed probe must advance auto mode to the next transport.
                TorSocksProbe.exitIp(socksPort, 20_000)
                selectedMode = mode
                if (automatic) prefs.edit().putString(KEY_WINNER, mode).apply()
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
        // The entry transport is chosen independently of the exit country, so the country is
        // applied to the working Tor instead of repeating the whole transport search.
        if (settings.exitCountry.isNotEmpty()) {
            VpnStateBus.updateDetail("Tor · exit ${settings.exitCountry}…")
            setExitNodes(settings.exitCountry)
            val ok = (1..2).any { runCatching { TorSocksProbe.exitIp(socksPort, 25_000) }.isSuccess }
            check(ok) { "No working Tor exit in ${settings.exitCountry}; choose another country" }
        }
        // App UID is excluded so Tor and pluggable transport sockets cannot loop into their own TUN.
        // That also means this app's own traffic is outside the Tor VPN.
        val config = File(context.noBackupFilesDir, "aimobix-tor-hev.yml")
        config.writeText(tunnelConfig(socksPort), Charsets.UTF_8)
        tunConfig = config
        val builder = createBuilder().setSession("Aimobix")
            .setMtu(8500).addAddress("172.19.0.1", 30).addRoute("0.0.0.0", 0)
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
        val latency = TorSocksProbe.measure(socksPort, 20_000)
        VpnStateBus.updatePingMs(latency)
        activeSocksPort = socksPort
        running.set(true)
        TorProgress.update(selectedMode, 100, "connected")
        maintenanceJob = scope.launch {
            // Through Tor itself, so the bridge sources never see the user's address.
            runCatching { TorBridgeCatalog.refresh(context, socksPort) }
                .onFailure { io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.NET, "Bridge refresh failed: ${it.message}") }
            runCatching { exitRelays(context) }
        }
        pingJob = scope.launch {
            while (isActive && running.get()) {
                delay(30_000)
                val measured = runCatching { TorSocksProbe.measure(socksPort, 20_000) }.getOrNull()
                VpnStateBus.updatePingMs(measured ?: -1L)
                // In the log, so "connected but nothing loads" can be told apart from a slow circuit.
                runCatching { Tun2Socks.stats }.getOrNull()?.takeIf { it.size >= 4 }?.let {
                    io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET,
                        "Tor traffic: sent ${it[1] / 1024} KB, received ${it[3] / 1024} KB, ping ${measured ?: -1} ms")
                }
            }
        }
    }

    /** The user's bridge if one is pinned, otherwise the fastest ones reachable from this network. */
    private suspend fun pickBridges(
        context: Context,
        mode: String,
        all: List<TorBridgeLines.Bridge>,
        pinned: Boolean,
    ): List<TorBridgeLines.Bridge> {
        if (pinned) TorSettingsStore.pinned(context, mode)?.let {
            io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET, "Tor using the pinned $mode bridge")
            return listOf(it)
        }
        val sample = TorBridgeRanking.order(context, all).take(36)
        VpnStateBus.updateDetail("Tor · checking bridges…")
        val reachable = TorBridgeTester.reachable(sample)
        io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET,
            "Tor $mode bridges reachable: ${reachable.size}/${sample.size}")
        // A few good bridges: Tor chooses one of them as guard, so slow spares only hurt.
        return reachable.take(6).map { it.first }.ifEmpty { sample }
    }

    override val isTorConnected: Boolean get() = running.get()
    override val torSocksPort: Int? get() = activeSocksPort.takeIf { running.get() && it > 0 }

    private fun control() = checkNotNull(tor?.torControlConnection) { "Tor is not connected" }

    private fun setExitNodes(code: String) {
        require(code.isEmpty() || code in java.util.Locale.getISOCountries()) { "Invalid Tor exit country" }
        if (code.isEmpty()) control().resetConf(listOf("ExitNodes"))
        else control().setConf("ExitNodes", "{${code.lowercase(java.util.Locale.ROOT)}}")
        control().signal("NEWNYM")
    }

    override suspend fun applyExitCountry(code: String) = withContext(Dispatchers.IO) {
        check(running.get()) { "Tor is not connected" }
        setExitNodes(code)
        VpnStateBus.requestIpRefresh()
    }

    /** Exit relays of the current consensus grouped by country; also refreshes the country list. */
    private fun exitRelays(context: Context): Map<String, List<TorRelayDirectory.Relay>> {
        val connection = control()
        val relays = TorRelayDirectory.parseStatus(connection.getInfo("ns/all"))
        val byCountry = relays.filter { it.isExit }.groupBy {
            connection.getInfo("ip-to-country/${it.ip}").trim().uppercase(java.util.Locale.ROOT)
        }.filterKeys { it.length == 2 && it != "??" }
        TorCountries.save(context, byCountry.mapValues { it.value.size })
        return byCountry
    }

    override suspend fun pingCountries(codes: List<String>, onResult: (String, Long?) -> Unit) = withContext(Dispatchers.IO) {
        check(running.get()) { "Tor is not connected" }
        val context = checkNotNull(io.aimobix.vpn.AimobixApp.appContextOrNull)
        val connection = control()
        val exits = exitRelays(context)
        val middles = TorRelayDirectory.parseStatus(connection.getInfo("ns/all")).filter { it.isMiddle }
        val guard = checkNotNull(TorRelayDirectory.guardOf(connection.getInfo("circuit-status"))) {
            "Tor has no established circuit yet; try again in a few seconds"
        }
        val limit = Semaphore(4)
        coroutineScope {
            codes.map { code ->
                async {
                    limit.withPermit {
                        var best: Long? = null
                        // Two of the fastest relays: one unreachable relay must not fail a country.
                        for (exit in exits[code].orEmpty().sortedByDescending { it.bandwidth }.take(2)) {
                            val middle = middles.filter { it.fingerprint != guard && it.ip != exit.ip }.randomOrNull() ?: break
                            val time = buildCircuit(listOf(guard, middle.fingerprint, exit.fingerprint))
                            if (time != null) best = minOf(best ?: time, time)
                        }
                        onResult(code, best)
                    }
                }
            }.awaitAll()
        }
        Unit
    }

    /** `purpose=controller` circuits never carry the user's streams and are closed right away. */
    private suspend fun buildCircuit(path: List<String>): Long? {
        val connection = control()
        val started = SystemClock.elapsedRealtime()
        val id = runCatching {
            connection.extendCircuit("0", path.joinToString(",") { "\$$it" } + " purpose=controller")
        }.getOrNull()?.trim() ?: return null
        try {
            return withTimeoutOrNull(12_000L) {
                var result: Long? = null
                while (result == null) {
                    when (TorRelayDirectory.circuitState(connection.getInfo("circuit-status"), id)) {
                        "BUILT" -> result = SystemClock.elapsedRealtime() - started
                        null, "FAILED", "CLOSED" -> break
                        else -> delay(100)
                    }
                }
                result
            }
        } finally {
            runCatching { connection.closeCircuit(id, false) }
        }
    }

    private suspend fun startTransports(context: Context, bridges: List<TorBridgeLines.Bridge>): Map<String, Int> {
        if (bridges.none { it.transport != null }) return emptyMap()
        val pending = CompletableDeferred<IBinder>()
        transportPending = pending
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                transportBinder = binder
                pending.complete(binder)
            }
            override fun onServiceDisconnected(name: ComponentName) {
                transportBinder = null
                pending.completeExceptionally(IllegalStateException("Tor transport process disconnected"))
            }
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        }
        transportBinding = connection
        withContext(Dispatchers.Main.immediate) {
            transportBound = context.bindService(Intent(context, TorTransportService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
        check(transportBound) { "Could not bind Tor transport process" }
        val binder = withTimeoutOrNull(15_000) { pending.await() } ?: error("Tor transport process timed out")
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            request.writeInterfaceToken(TorTransportService.DESCRIPTOR)
            request.writeString(bridges.joinToString("\n") { it.torrc })
            check(binder.transact(TorTransportService.START, request, response, 0)) { "Tor transport process refused request" }
            response.readException()
            val count = response.readInt()
            require(count in 0..10) { "Invalid transport response" }
            return buildMap {
                repeat(count) { put(requireNotNull(response.readString()), response.readInt()) }
            }
        } finally { request.recycle(); response.recycle() }
    }

    private suspend fun stopTransportProcess(context: Context) {
        val wasBound = transportBound
        val binder = transportBinder ?: if (wasBound) runCatching {
            withTimeoutOrNull(5_000) { transportPending?.await() }
        }.getOrNull() else null
        if (binder != null && binder.isBinderAlive) {
            val request = Parcel.obtain()
            val response = Parcel.obtain()
            try {
                request.writeInterfaceToken(TorTransportService.DESCRIPTOR)
                check(binder.transact(TorTransportService.STOP, request, response, 0)) { "Tor transport stop failed" }
                response.readException()
            } catch (e: Exception) {
                // A dead process cannot retain listeners; an alive one must stop cleanly.
                if (binder.isBinderAlive) shutdownUnconfirmed = true
            } finally { request.recycle(); response.recycle() }
        } else if (wasBound && binder == null) {
            shutdownUnconfirmed = true
        }
        val connection = transportBinding
        if (wasBound && connection != null) withContext(Dispatchers.Main.immediate) { context.unbindService(connection) }
        transportBound = false
        transportBinding = null
        transportBinder = null
        transportPending = null
    }

    private fun writeTorConfig(context: Context, section: List<String>) {
        // Always loaded: live country switching and the country list need GeoIP.
        val geoIp = run {
            val dir = File(context.noBackupFilesDir, "tor-geoip").apply { mkdirs() }
            for (name in listOf("geoip", "geoip6")) {
                val destination = File(dir, name)
                // The bundled databases are pinned to the Tor engine build. Refresh the
                // on-disk copy after app updates, but never do this on the UI thread.
                val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                val marker = File(dir, "$name.version")
                if (!destination.isFile || marker.takeIf { it.isFile }?.readText() != version.toString()) {
                    val tmp = File(dir, "$name.tmp")
                    context.assets.open("tor-geoip/$name").use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    check(tmp.renameTo(destination)) { "Could not install Tor GeoIP database" }
                    marker.writeText(version.toString())
                }
            }
            listOf("GeoIPFile ${File(dir, "geoip").absolutePath}",
                "GeoIPv6File ${File(dir, "geoip6").absolutePath}")
        }
        val target = TorService.getTorrc(context)
        val tmp = File(target.parentFile, "torrc.aimobix.tmp")
        tmp.writeText((listOf("ClientOnly 1", "AvoidDiskWrites 1") + geoIp + section).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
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

    /** Gives up early on a transport whose bootstrap percentage stops moving. */
    private suspend fun awaitCircuit(service: TorService, mode: String, timeoutMs: Long, stallMs: Long): Int = withTimeoutOrNull(timeoutMs) {
        var best = -1
        var changedAt = SystemClock.elapsedRealtime()
        var socks = 0
        while (socks == 0) {
            val phase = service.getInfo("status/bootstrap-phase").orEmpty()
            val percent = Regex("(?:^|\\s)PROGRESS=(\\d{1,3})(?:\\s|$)").find(phase)?.groupValues?.get(1)?.toIntOrNull()
            if (percent != null) {
                val actual = percent.coerceIn(0, 100)
                if (actual > best) {
                    best = actual
                    changedAt = SystemClock.elapsedRealtime()
                }
                TorProgress.update(mode, actual, "bootstrapping")
                VpnStateBus.updateDetail("Tor · $mode · $actual%")
            }
            val established = service.getInfo("status/circuit-established")?.trim()?.trim('"') == "1"
            socks = (if (established) TorClientConfig.loopbackSocksPort(service.getInfo("net/listeners/socks")) else null) ?: 0
            if (socks == 0) {
                check(SystemClock.elapsedRealtime() - changedAt < stallMs) { "Tor bootstrap stalled at ${best.coerceAtLeast(0)}%" }
                delay(300)
            }
        }
        socks
    } ?: error("Tor circuit bootstrap timed out")

    override suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
        running.set(false)
        activeSocksPort = 0
        maintenanceJob?.cancel()
        maintenanceJob = null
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
        stopTransportProcess(context)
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
        private const val KEY_WINNER = "winning_transport"
        private val AUTO_ORDER = listOf("obfs4", "snowflake", "webtunnel", "meek", "dnstt")
        private fun tunnelConfig(port: Int) = """
            tunnel:
              mtu: 8500
            socks5:
              address: '127.0.0.1'
              port: $port
              udp: 'reject'
            mapdns:
              address: 172.19.0.2
              port: 53
              network: 198.18.0.0
              netmask: 255.254.0.0
              cache-size: 10000
            misc:
              connect-timeout: 30000
              tcp-read-write-timeout: 300000
              udp-read-write-timeout: 30000
              max-session-count: 3000
        """.trimIndent() + "\n"
    }
}
