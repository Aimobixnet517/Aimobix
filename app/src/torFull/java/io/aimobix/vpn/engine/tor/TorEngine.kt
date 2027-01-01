package io.aimobix.vpn.engine.tor
import io.aimobix.vpn.engine.core.TunnelDns

import io.aimobix.vpn.engine.sni.SniShield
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.freehaven.tor.control.TorControlConnection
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
    private var dnsBridge: TunnelDns? = null
    override val capabilities = MethodCapabilities(
        supportsCustomAdBlockList = false, supportsEncryptedDns = true,
        supportsIpv6Dns = true, supportsSplitTunnel = true, supportsAutoMtu = false,
        supportsCustomIpDns = true,
    )
    override val isCoreBundled = true
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pingJob: Job? = null
    private var maintenanceJob: Job? = null
    private var vpn: ParcelFileDescriptor? = null
    private var tunConfig: File? = null
    @Volatile private var controlConnection: TorControlConnection? = null
    /** The exit relay all traffic is held to, so the public IP stays the same. */
    @Volatile private var pinnedExit: String? = null
    /** Bridges of the current attempt by fingerprint, for the route view. */
    @Volatile private var usedBridges: Map<String, TorBridgeLines.Bridge> = emptyMap()
    private var binding: ServiceConnection? = null
    private var bound = false
    private var transportBinding: ServiceConnection? = null
    private var transportBound = false
    private val running = AtomicBoolean(false)
    @Volatile private var selectedMode = ""
    @Volatile private var activeSocksPort = 0
    @Volatile private var shutdownUnconfirmed = false

    /** One try: a transport, its bridge lines (null: choose now) and whether the SNI proxy is used. */
    private data class Attempt(
        val mode: String,
        val batch: List<TorBridgeLines.Bridge>? = null,
        val sni: Boolean = false,
        val acceptSlow: Boolean = false,
    )

    override suspend fun start(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy) = startInternal(vpnService, createBuilder, policy, false)

    suspend fun startUpstream(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy): Int {
        startInternal(vpnService, createBuilder, policy, true)
        return activeSocksPort
    }

    private suspend fun startInternal(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy, upstream: Boolean) = withContext(Dispatchers.IO) {
        coroutineScope {
            val context = vpnService.applicationContext
            var finished = false
            // Disconnect during a connection attempt: ending the processes unblocks every socket
            // and control-port read at once instead of waiting for their timeouts.
            val canceller = launch {
                try { awaitCancellation() } finally { if (!finished) TorProcess.kill(context) }
            }
            try {
                connect(vpnService, createBuilder, policy, upstream)
                finished = true
            } finally {
                canceller.cancel()
            }
        }
    }

    private suspend fun connect(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy, upstream: Boolean) {
        check(!shutdownUnconfirmed) { "Previous Tor shutdown was not confirmed; restart the app" }
        check(!running.get() && vpn == null && !bound) { "Tor is already running or stopping" }
        val context = vpnService.applicationContext
        val settings = TorSettingsStore.load(context)
        val automatic = settings.mode == TorSettingsStore.AUTO
        val prefs = context.getSharedPreferences(TorSettingsStore.PREFS, Context.MODE_PRIVATE)
        // The transport that worked last time goes first: usually connects in one attempt.
        val winner = prefs.getString(KEY_WINNER, null)
        val modes = if (!automatic) listOf(settings.mode) else {
            AUTO_ORDER.sortedBy { if (it == winner) 0 else 1 }
        }
        val catalog = TorBridgeCatalog.load(context)
        var lastError: Throwable? = null
        var socksPort = 0
        TorProgress.reset()
        val sniOn = SniShield.load(context).enabled
        // Where the SNI setting applies, each transport is tried with it and, if that fails, without:
        // a transport that cannot work through the local proxy must not be lost because of it.
        fun variants(mode: String): List<Attempt> =
            if (sniOn && (mode == TorSettingsStore.DIRECT || mode == TorSettingsStore.CUSTOM || mode in SNI_MODES))
                listOf(Attempt(mode, sni = true), Attempt(mode)) else listOf(Attempt(mode))
        val attempts = ArrayDeque<Attempt>()
        for (mode in modes) {
            if (mode == "dnstt") {
                // Lines that already worked (or the user's pick) first, without waiting for a scan.
                val good = runCatching { TorBridgeLines.parse(prefs.getString(KEY_DNSTT_GOOD, "").orEmpty()) }
                    .getOrDefault(emptyList())
                if (good.isNotEmpty()) attempts.add(Attempt(mode, good))
                if (!automatic) TorSettingsStore.pinned(context, mode)?.let { attempts.add(Attempt(mode, listOf(it))) }
                // A second round of obfs4 with other bridges comes before the slow tunnel.
                if (automatic) attempts.add(Attempt("obfs4"))
                attempts.add(Attempt(mode))
            } else {
                attempts.addAll(variants(mode))
                // One chosen transport gets several rounds, each with other bridges.
                if (!automatic && mode != TorSettingsStore.DIRECT && mode != TorSettingsStore.CUSTOM) {
                    while (attempts.size < 3) attempts.addAll(variants(mode))
                }
            }
        }
        val tried = mutableSetOf<String>()
        var slowSkips = 0
        while (attempts.isNotEmpty()) {
            val attempt = attempts.removeFirst()
            val mode = attempt.mode
            val batch = attempt.batch
            try {
                if (mode == "dnstt" && batch == null) {
                    VpnStateBus.updateDetail("Tor · dnstt · searching DNS servers…")
                    val servers = catalog.byTransport[mode].orEmpty()
                    val found = TorDnstt.usable(context, servers, everyPair = true)
                    val batches = TorDnstt.batches(found.map { it.first }, limit = 4).toMutableList()
                    // Many lines at once, as Orbot does: second in line, or first when no probe got through.
                    val spray = TorDnstt.spray(context, servers)
                    if (spray.isNotEmpty()) batches.add(minOf(1, batches.size), spray)
                    require(batches.isNotEmpty()) { "No dnstt server is listed" }
                    batches.asReversed().forEach { attempts.addFirst(Attempt(mode, it)) }
                    continue
                }
                TorProgress.update(mode, 0, "starting")
                io.aimobix.vpn.service.ConnectTrace.record("Tor: trying transport $mode")
                io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET, "Tor trying transport: $mode")
                val bridges = when (mode) {
                    TorSettingsStore.DIRECT -> emptyList()
                    TorSettingsStore.CUSTOM -> TorBridgeLines.parse(settings.bridgeLines)
                    else -> batch ?: pickBridges(context, mode,
                        catalog.byTransport[mode].orEmpty().let { all -> all.filter { it.torrc !in tried }.ifEmpty { all } },
                        pinned = !automatic && tried.isEmpty())
                        .also { require(it.isNotEmpty()) { "No $mode bridges available" } }
                }
                if (mode != "dnstt") tried.addAll(bridges.map { it.torrc })
                usedBridges = bridges.mapNotNull { bridge -> fingerprintOf(bridge)?.let { it to bridge } }.toMap()
                // Only these speak TLS to a name a filter can read; the others do not use the SNI setting.
                val sniPort = if (attempt.sni && (mode == TorSettingsStore.DIRECT || bridges.any { it.transport in SNI_TRANSPORTS }))
                    SniShield.port(context) else null
                val ports = startTransports(context, bridges, sniPort)
                val section = if (mode == TorSettingsStore.DIRECT)
                        TorClientConfig.directConfig() + listOfNotNull(sniPort?.let { "Socks5Proxy 127.0.0.1:$it" })
                    else TorClientConfig.bridgeConfig(bridges.joinToString("\n") { it.torrc }, ports)
                // A DNS tunnel has one slow path: longer circuit timeouts, and no second (conflux) leg.
                writeTorConfig(context, if (mode != "dnstt") section else section + listOf(
                    "LearnCircuitBuildTimeout 0", "CircuitBuildTimeout 120", "SocksTimeout 120", "ConfluxEnabled 0"))
                if (mode == "dnstt") io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET,
                    "Tor dnstt trying" + bridges.joinToString("") {
                        " · ${TorDnstt.argument(it, "domain")} via ${TorDnstt.resolverOf(it)?.argument}" })
                VpnStateBus.updateDetail("Tor · $mode · 0%")
                bindTor(context)
                // DNS tunnels move a few kilobytes a second, so their bootstrap is given far longer.
                // The automatic ladder used to cap dnstt at 240 s, less than the directory fetch
                // alone needs over a working-but-slow tunnel, so a live dnstt died before finishing.
                val slow = mode == "dnstt"
                socksPort = awaitCircuit(mode,
                    if (slow) 600_000L else if (automatic) 90_000L else 160_000L,
                    if (slow) 150_000L else if (automatic) 30_000L else 90_000L)
                // Bootstrap alone does not prove the candidate can pass HTTPS.
                // A failed probe must advance auto mode to the next transport.
                TorSocksProbe.exitIp(socksPort, if (mode == "dnstt") 120_000 else 20_000)
                // Bootstrapped but carrying next to nothing: try other bridges first, keep this as a reserve.
                // The winner already passed this check when it earned the title — re-paying
                // its 15 s speed test on every connect is pure added latency.
                if (mode != "dnstt" && mode != winner && !attempt.acceptSlow && slowSkips < 2 && attempts.isNotEmpty()) {
                    VpnStateBus.updateDetail("Tor · $mode · checking speed…")
                    if ((TorSocksProbe.speed(socksPort, 15) ?: 0) < MIN_USABLE_KBPS) {
                        slowSkips++
                        attempts.add(attempt.copy(batch = bridges, acceptSlow = true))
                        throw java.io.IOException("Connected but too slow to load pages; trying other bridges")
                    }
                }
                selectedMode = mode
                if (mode == "dnstt") prefs.edit()
                    .putString(KEY_DNSTT_GOOD, bridges.joinToString("\n") { it.torrc.removePrefix("Bridge ") }).apply()
                if (automatic) prefs.edit().putString(KEY_WINNER, mode).apply()
                break
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A Disconnect kills the processes, which surfaces here as an ordinary failure.
                currentCoroutineContext().ensureActive()
                lastError = error
                socksPort = 0
                TorProgress.fail(mode, error.message.orEmpty())
                if (mode == "dnstt") {
                    if (batch != null) prefs.edit().remove(KEY_DNSTT_GOOD).apply()
                    logTransportTail(context)
                }
                io.aimobix.vpn.service.ConnectTrace.record("Tor: $mode failed — ${error.message?.take(140)}")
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
        }
        pinnedExit = null
        // Over a DNS tunnel the extra circuits and downloads would cost more than they give.
        val pinned = settings.stableIp && selectedMode != "dnstt" && pinExit(context, socksPort, settings.exitCountry)
        if (!pinned && settings.exitCountry.isNotEmpty()) {
            val ok = (1..2).any { runCatching { TorSocksProbe.exitIp(socksPort, 25_000) }.isSuccess }
            check(ok) { "No working Tor exit in ${settings.exitCountry}; choose another country" }
        }
        if (upstream) {
            activeSocksPort = socksPort
            running.set(true)
            return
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
        if (policy.dnsConfig.mode != io.aimobix.vpn.model.DnsMode.AUTO) dnsBridge = TunnelDns(descriptor, socksPort, policy.dnsConfig)
        val started = try { Tun2Socks.start(config.absolutePath, dnsBridge?.native ?: descriptor) } catch (failure: Throwable) {
            shutdownUnconfirmed = true
            throw failure
        }
        check(started) { "Tor TUN bridge did not start" }
        delay(250)
        check(Tun2Socks.running) { "Tor TUN bridge stopped during startup" }
        // Tor has already carried HTTPS above; a slow ping here must not throw the connection away.
        VpnStateBus.updatePingMs(runCatching { TorSocksProbe.measure(socksPort, 20_000) }.getOrDefault(-1L))
        activeSocksPort = socksPort
        running.set(true)
        TorProgress.update(selectedMode, 100, "connected")
        io.aimobix.vpn.service.ConnectTrace.record("Tor: circuit established ($selectedMode)")
        maintenanceJob = scope.launch {
            runCatching { exitRelays(context) }
            // The bridge lists are a few megabytes: not while the user's first pages are loading,
            // at most daily, and never through a DNS tunnel.
            val last = prefs.getLong(KEY_REFRESHED, 0L)
            if (selectedMode != "dnstt" && System.currentTimeMillis() - last !in 0..86_400_000L) {
                delay(180_000L)
                // Through Tor itself, so the bridge sources never see the user's address.
                runCatching { TorBridgeCatalog.refresh(context, socksPort) }
                    .onSuccess { if (it.updatedSources > 0) prefs.edit().putLong(KEY_REFRESHED, System.currentTimeMillis()).apply() }
                    .onFailure { io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.NET, "Bridge refresh failed: ${it.message}") }
            }
        }
        pingJob = scope.launch {
            var failures = 0
            while (isActive && running.get()) {
                delay(30_000)
                val measured = runCatching { TorSocksProbe.measure(socksPort, 20_000) }.getOrNull()
                if (!isActive || !running.get()) break
                VpnStateBus.updatePingMs(measured ?: -1L)
                failures = if (measured == null) failures + 1 else 0
                // A pinned exit that stopped working would otherwise block all traffic.
                if (failures >= 3 && pinnedExit != null) {
                    failures = 0
                    io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.NET,
                        "Tor exit stopped responding; moving to another one, the IP will change")
                    runCatching {
                        val current = TorSettingsStore.load(context)
                        if (pinExit(context, socksPort, current.exitCountry, exclude = pinnedExit)) VpnStateBus.requestIpRefresh()
                    }
                }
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
        VpnStateBus.updateDetail("Tor · checking bridges…")
        if (mode == "dnstt") {
            val lines = TorDnstt.usable(context, all)
            io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET,
                "Tor dnstt: ${lines.size} server(s) answer through a resolver" +
                    lines.joinToString("") { " · ${TorDnstt.resolverOf(it.first)?.argument} ${it.second} ms" })
            return lines.map { it.first }
        }
        val ranked = TorBridgeRanking.order(context, all)
        // Proven and unproven bridges both, so one stale favourite list cannot fill the sample.
        val sample = ranked.take(40) + ranked.drop(40).shuffled().take(20)
        val reachable = TorBridgeTester.reachable(sample)
        io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET,
            "Tor $mode bridges reachable: ${reachable.size}/${sample.size}")
        // The fastest, plus random ones: censors often let TCP through to the best-known bridges
        // and then stall the handshake, so Tor needs more than those to choose from.
        // obfs4 bridges with iat-mode 1 or 2 add delays on purpose, which costs much of the speed.
        val quick = reachable.filterNot { "iat-mode=1" in it.first.torrc || "iat-mode=2" in it.first.torrc }
        val usable = if (quick.size >= 4) quick else reachable
        val fastest = usable.take(5)
        return (fastest + usable.drop(5).shuffled().take(5)).map { it.first }.ifEmpty { sample.take(12) }
    }

    override val isTorConnected: Boolean get() = running.get()
    override val torSocksPort: Int? get() = activeSocksPort.takeIf { running.get() && it > 0 }

    private fun control() = checkNotNull(controlConnection) { "Tor is not connected" }

    private fun fingerprintOf(bridge: TorBridgeLines.Bridge) = bridge.torrc.split(' ')
        .firstOrNull { it.length == 40 && it.all { c -> c in "0123456789ABCDEF" } }

    private fun setExitNodes(code: String) {
        require(code.isEmpty() || code in java.util.Locale.getISOCountries()) { "Invalid Tor exit country" }
        if (code.isEmpty()) control().resetConf(listOf("ExitNodes"))
        else control().setConf("ExitNodes", "{${code.lowercase(java.util.Locale.ROOT)}}")
        control().signal("NEWNYM")
    }

    override suspend fun applyExitCountry(code: String) = withContext(Dispatchers.IO) {
        check(running.get()) { "Tor is not connected" }
        pinnedExit = null
        setExitNodes(code)
        val context = checkNotNull(io.aimobix.vpn.AimobixApp.appContextOrNull)
        if (TorSettingsStore.load(context).stableIp) {
            check(pinExit(context, activeSocksPort, code)) { "No exit relay there answered; try another country" }
        }
        VpnStateBus.requestIpRefresh()
    }

    override suspend fun newExit() = withContext(Dispatchers.IO) {
        check(running.get()) { "Tor is not connected" }
        val context = checkNotNull(io.aimobix.vpn.AimobixApp.appContextOrNull)
        val settings = TorSettingsStore.load(context)
        if (settings.stableIp) {
            check(pinExit(context, activeSocksPort, settings.exitCountry, exclude = pinnedExit)) { "No other exit relay answered" }
        } else {
            control().signal("NEWNYM")
        }
        VpnStateBus.requestIpRefresh()
    }

    /**
     * Holds every circuit to one exit relay. The saved relay is reused across reconnections; a new
     * one is the quickest of a few high-bandwidth candidates that really passes HTTPS.
     */
    private suspend fun pinExit(context: Context, socksPort: Int, country: String, exclude: String? = null): Boolean {
        val prefs = context.getSharedPreferences(TorSettingsStore.PREFS, Context.MODE_PRIVATE)
        val key = "exit_fp_$country"
        fun setExit(fingerprint: String) {
            control().setConf("ExitNodes", "$$fingerprint")
            control().signal("NEWNYM")
        }
        fun works() = runCatching { TorSocksProbe.exitIp(socksPort, 20_000) }.isSuccess
        return try {
            val exits = exitRelays(context)
            val pool = if (country.isEmpty()) exits.values.flatten() else exits[country].orEmpty()
            val saved = prefs.getString(key, null)?.takeIf { fp -> fp != exclude && pool.any { it.fingerprint == fp } }
            if (saved != null) {
                setExit(saved)
                // The same IP is kept only while that exit is still fast enough to be usable.
                if ((TorSocksProbe.speed(socksPort) ?: 0) >= MIN_EXIT_KBPS) { pinnedExit = saved; return true }
            }
            VpnStateBus.updateDetail("Tor · choosing a fast exit…")
            val candidates = pool.filter { it.fingerprint != exclude && it.fingerprint != saved }
                .sortedByDescending { it.bandwidth }.take(40).shuffled().take(6)
            val guard = TorRelayDirectory.guardOf(control().getInfo("circuit-status"))
            val middles = TorRelayDirectory.parseStatus(control().getInfo("ns/all")).filter { it.isMiddle }
            val timed = if (guard == null) candidates.map { it to 0L } else coroutineScope {
                candidates.map { exit ->
                    async {
                        val middle = middles.filter { it.fingerprint != guard && it.ip != exit.ip }.randomOrNull()
                        val time = middle?.let { buildCircuit(listOf(guard, it.fingerprint, exit.fingerprint)) }
                        time?.let { exit to it }
                    }
                }.awaitAll().filterNotNull().sortedBy { it.second }
            }
            VpnStateBus.updateDetail("Tor · measuring exit speed…")
            var best: Pair<TorRelayDirectory.Relay, Int>? = null
            for ((exit, _) in timed.take(3)) {
                setExit(exit.fingerprint)
                val speed = TorSocksProbe.speed(socksPort) ?: if (works()) 0 else null
                if (speed != null && speed > (best?.second ?: -1)) best = exit to speed
                if (speed != null && speed >= GOOD_EXIT_KBPS) break
            }
            best?.takeIf { it.second >= MIN_EXIT_KBPS / 2 }?.let { (exit, speed) ->
                setExit(exit.fingerprint)
                pinnedExit = exit.fingerprint
                prefs.edit().putString(key, exit.fingerprint).apply()
                io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET,
                    "Tor exit held to ${exit.nickname} (${exit.fingerprint.take(6)}) at $speed KB/s; the IP stays the same")
                return true
            }
            setExitNodes(country)
            false
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.NET, "Tor exit selection failed: ${e.message}")
            runCatching { setExitNodes(country) }
            false
        }
    }

    private fun countryOf(ip: String): String = runCatching {
        control().getInfo("ip-to-country/$ip").trim().uppercase(java.util.Locale.ROOT)
    }.getOrDefault("").takeIf { it.length == 2 && it != "??" }.orEmpty()

    override suspend fun route(): List<TorHop> = withContext(Dispatchers.IO) {
        check(running.get()) { "Tor is not connected" }
        val circuits = TorRelayDirectory.userCircuits(control().getInfo("circuit-status"))
        val path = circuits.lastOrNull { it.last().fingerprint == pinnedExit } ?: circuits.lastOrNull()
            ?: error("No circuit is open yet")
        path.map { node ->
            val bridge = usedBridges[node.fingerprint]
            if (bridge != null) {
                val address = TorBridgeReachability.tcpEndpoint(bridge)?.address?.hostAddress.orEmpty()
                TorHop(node.nickname.ifEmpty { node.fingerprint.take(8) }, address,
                    if (address.isEmpty()) "" else countryOf(address),
                    "${bridge.transport ?: "bridge"} · ${TorBridgeTester.label(bridge)}")
            } else {
                val ip = runCatching {
                    TorRelayDirectory.parseStatus(control().getInfo("ns/id/${node.fingerprint}")).firstOrNull()?.ip
                }.getOrNull().orEmpty()
                TorHop(node.nickname.ifEmpty { node.fingerprint.take(8) }, ip, if (ip.isEmpty()) "" else countryOf(ip))
            }
        }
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

    private suspend fun startTransports(context: Context, bridges: List<TorBridgeLines.Bridge>, sniPort: Int?): Map<String, Int> {
        if (bridges.none { it.transport != null }) return emptyMap()
        val pending = CompletableDeferred<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                pending.complete(binder)
            }
            override fun onServiceDisconnected(name: ComponentName) {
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
            request.writeString(sniPort?.let { "socks5://127.0.0.1:$it" }.orEmpty())
            check(binder.transact(TorTransportService.START, request, response, 0)) { "Tor transport process refused request" }
            response.readException()
            val count = response.readInt()
            require(count in 0..10) { "Invalid transport response" }
            return buildMap {
                repeat(count) { put(requireNotNull(response.readString()), response.readInt()) }
            }
        } finally { request.recycle(); response.recycle() }
    }

    /** The transports' own log: the only place a DNS tunnel says why it failed. */
    private fun logTransportTail(context: Context) {
        runCatching {
            File(context.noBackupFilesDir, "tor-pt").listFiles { file -> file.name.endsWith(".log") }.orEmpty()
                .flatMap { it.readLines().takeLast(12) }
                .forEach { io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET, "pt: ${it.take(220)}") }
        }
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
        tmp.writeText((listOf("ClientOnly 1", "AvoidDiskWrites 1", "ConfluxClientUX throughput") + geoIp + section).joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        check(tmp.renameTo(target)) { "Could not install Tor configuration" }
    }

    private suspend fun bindTor(context: Context) {
        TorProcess.removeStaleSocket(context)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) { running.set(false) }
        }
        binding = connection
        withContext(Dispatchers.Main.immediate) {
            bound = context.bindService(Intent(context, TorService::class.java), connection, Context.BIND_AUTO_CREATE)
        }
        check(bound) { "Could not bind Tor service" }
        controlConnection = TorProcess.connectControl(context)
    }

    /** Gives up early on a transport whose bootstrap percentage stops moving. */
    private suspend fun awaitCircuit(mode: String, timeoutMs: Long, stallMs: Long): Int = withTimeoutOrNull(timeoutMs) {
        var best = -1
        var changedAt = SystemClock.elapsedRealtime()
        var socks = 0
        var logged = -1
        while (socks == 0) {
            val phase = control().getInfo("status/bootstrap-phase").orEmpty()
            val percent = Regex("(?:^|\\s)PROGRESS=(\\d{1,3})(?:\\s|$)").find(phase)?.groupValues?.get(1)?.toIntOrNull()
            if (percent != null) {
                val actual = percent.coerceIn(0, 100)
                if (actual > best) {
                    best = actual
                    changedAt = SystemClock.elapsedRealtime()
                }
                TorProgress.update(mode, actual, "bootstrapping")
                if (actual != logged) {
                    logged = actual
                    val step = Regex("SUMMARY=\"([^\"]*)\"").find(phase)?.groupValues?.get(1).orEmpty()
                    io.aimobix.vpn.service.AppLog.info(io.aimobix.vpn.model.LogCategory.NET, "Tor $mode bootstrap $actual% $step")
                }
                VpnStateBus.updateDetail("Tor · $mode · $actual%")
            }
            val established = control().getInfo("status/circuit-established")?.trim()?.trim('"') == "1"
            socks = (if (established) TorClientConfig.loopbackSocksPort(control().getInfo("net/listeners/socks")) else null) ?: 0
            if (socks == 0) {
                // Past the TLS handshake a DNS tunnel does work; the directory just takes minutes.
                // Before 14% the consensus download sits at one percentage for a long time over a
                // slow tunnel — 60 s of no movement killed working dnstt connections mid-fetch.
                val limit = if (mode == "dnstt") (if (best >= 14) 240_000L else 150_000L) else stallMs
                check(SystemClock.elapsedRealtime() - changedAt < limit) { "Tor bootstrap stalled at ${best.coerceAtLeast(0)}%" }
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
        pingJob?.cancel()
        // End Tor first: traffic fails closed while the TUN is still up, and every socket closes.
        io.aimobix.vpn.AimobixApp.appContextOrNull?.let { stopTorAndTransports(it) }
        pingJob?.join()
        pingJob = null
        if (vpn != null && !shutdownUnconfirmed) {
            val stopped = runCatching { Tun2Socks.stop() }.getOrDefault(false)
            if (!stopped) shutdownUnconfirmed = true
            else { dnsBridge?.close(); dnsBridge = null; vpn?.close(); vpn = null; tunConfig?.delete(); tunConfig = null }
        }
        check(!shutdownUnconfirmed) { "Tor TUN shutdown could not be confirmed; restart app" }
    }

    private suspend fun stopTorAndTransports(context: Context) {
        val used = bound || transportBound
        controlConnection = null
        val tor = binding.takeIf { bound }
        val transport = transportBinding.takeIf { transportBound }
        withContext(Dispatchers.Main.immediate) {
            tor?.let { runCatching { context.unbindService(it) } }
            transport?.let { runCatching { context.unbindService(it) } }
        }
        bound = false; binding = null
        transportBound = false; transportBinding = null
        // A moment for Tor to save its state, then make sure both processes are gone.
        if (used) delay(400)
        if (!TorProcess.kill(context)) {
            io.aimobix.vpn.service.AppLog.warn(io.aimobix.vpn.model.LogCategory.NET, "A Tor process did not exit in time")
        }
    }

    suspend fun readExitIp(): Result<io.aimobix.vpn.model.IpInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val port = activeSocksPort
            check(running.get() && port in 1..65535) { "Tor is not connected" }
            val info = TorSocksProbe.exitIp(port)
            val code = countryOf(info.ip)
            if (code.isEmpty()) return@runCatching info
            val name = java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH)
            if (info.ipV6.isNotEmpty()) info.copy(countryCode = code, countryName = name, v6CountryCode = code, v6CountryName = name)
            else info.copy(countryCode = code, countryName = name, v4CountryCode = code, v4CountryName = name)
        }
    }

    override suspend fun refreshConfig() = Unit
    override fun isRunning(): Boolean = running.get() && runCatching { Tun2Socks.running }.getOrDefault(false)
    override fun currentLocation(): String = if (running.get()) "Tor · $selectedMode" else ""

    companion object {
        const val ID = "tor"
        private const val KEY_WINNER = "winning_transport"
        private const val KEY_REFRESHED = "catalog_refreshed"
        private const val MIN_USABLE_KBPS = 12
        private val SNI_MODES = setOf("webtunnel", "meek", "snowflake")
        private val SNI_TRANSPORTS = setOf("webtunnel", "meek_lite", "snowflake")
        private const val KEY_DNSTT_GOOD = "dnstt_good"
        private const val MIN_EXIT_KBPS = 60
        private const val GOOD_EXIT_KBPS = 250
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
