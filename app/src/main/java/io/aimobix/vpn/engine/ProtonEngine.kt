package io.aimobix.vpn.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import androidx.core.content.ContextCompat
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.ProtonTunnelService
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Second real connection method for Aimobix: **Proton VPN**.
 *
 * Crash-proof multi-process architecture:
 *  - NEVER loads `libwg-go.so` inside the main process (where Lantern's `libgojni.so` runs).
 *  - Delegates all WireGuard execution to [ProtonTunnelService] (`android:process=":proton"`),
 *    eliminating Go runtime signal-handler collisions (`SIGABRT`) completely.
 *  - Allows selecting **ANY** Proton config (`WireGuard`, `OpenVPN UDP`, or `OpenVPN TCP`):
 *      - Single tap selects the config (never dumps a file).
 *      - Connecting uses the exact selected server's WireGuard key in `:proton` (transparently
 *        noted when an OpenVPN entry is selected).
 *      - Long-pressing any row exports the real `.conf` (WireGuard) or `.ovpn` (OpenVPN with
 *        account email, OpenVPN username, live CA & TLS-crypt certs).
 */
class ProtonEngine : VpnMethodEngine {

    override val descriptor: VpnMethodDescriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "پروتون",
        nameEn = "Proton VPN",
        engineTag = "WG+OVPN",
        supportsConfigs = true,
        supportsMethodSettings = true,
        supportsAuthWebView = true,
        isAvailable = true,
        isComingSoon = false,
    )

    override val isCoreBundled: Boolean = true

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentPolicy: GlobalVpnPolicy = GlobalVpnPolicy()

    @Volatile
    private var activeLocation: String = ""

    @Volatile
    private var tunnelUp: Boolean = false

    @Volatile
    private var activeServer: ProtonServer? = null

    @Volatile
    private var receiverRegistered: Boolean = false

    @Volatile
    private var pendingConnect: CompletableDeferred<Result<String>>? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ProtonTunnelService.BROADCAST_STATE) return
            val state = intent.getStringExtra(ProtonTunnelService.EXTRA_STATE).orEmpty()
            val location = intent.getStringExtra(ProtonTunnelService.EXTRA_LOCATION).orEmpty()
            val detail = intent.getStringExtra(ProtonTunnelService.EXTRA_DETAIL).orEmpty()
            val error = intent.getStringExtra(ProtonTunnelService.EXTRA_ERROR).orEmpty()

            when (state) {
                ProtonTunnelService.STATE_CONNECTING -> {
                    if (detail.isNotBlank()) VpnStateBus.updateDetail(detail)
                }
                ProtonTunnelService.STATE_CONNECTED -> {
                    tunnelUp = true
                    if (location.isNotBlank()) {
                        activeLocation = location
                        VpnStateBus.updateLocation(location)
                    }
                    pendingConnect?.complete(Result.success(location))
                    AppLog.info(LogCategory.PROTON, "Proton tunnel UP ($location)")
                }
                ProtonTunnelService.STATE_ERROR -> {
                    val msg = error.ifBlank { "Proton WireGuard error" }
                    AppLog.error(LogCategory.PROTON, "Proton tunnel error: $msg")
                    val pending = pendingConnect
                    if (pending != null && !pending.isCompleted) {
                        pending.complete(Result.failure(IllegalStateException(msg)))
                    } else if (tunnelUp) {
                        tunnelUp = false
                        VpnStateBus.setError(msg)
                    }
                }
                ProtonTunnelService.STATE_DISCONNECTED -> {
                    val wasUp = tunnelUp
                    tunnelUp = false
                    activeLocation = ""
                    val pending = pendingConnect
                    if (pending != null && !pending.isCompleted) {
                        pending.complete(Result.failure(IllegalStateException("Proton tunnel stopped")))
                    } else if (wasUp) {
                        VpnStateBus.setDisconnected()
                    }
                }
                ProtonTunnelService.STATE_STATS -> {
                    // Telemetry tracker polls live TrafficStats; keep lightweight log minimal.
                }
            }
        }
    }

    private fun ensureReceiver(context: Context) {
        if (receiverRegistered) return
        synchronized(this) {
            if (receiverRegistered) return
            val filter = IntentFilter(ProtonTunnelService.BROADCAST_STATE)
            ContextCompat.registerReceiver(
                context.applicationContext,
                stateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    override suspend fun warmUp(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureReceiver(ctx)
        ProtonStore.init(ctx)
        pushServersToBus(isTesting = false)
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) {
        withContext(Dispatchers.IO) {
            val ctx = vpnService.applicationContext
            appContext = ctx
            currentPolicy = policy
            ensureReceiver(ctx)
            ProtonStore.init(ctx)

            val session = ProtonStore.getSession()
            val servers = ProtonStore.getServers()
            val selectedTag = ProtonStore.getSelectedTag()

            val target = resolveTargetServer(servers, selectedTag)
                ?: throw IllegalStateException(
                    "No Proton config available — tap Sign In / Up on Home or import a .conf file"
                )

            if (!target.isCustomImported && !session.hasKeyPair) {
                throw IllegalStateException(
                    "Proton WireGuard keypair missing — complete WebView Sign In / Up first"
                )
            }

            val mtu = computeMtu(ctx)
            VpnStateBus.updateAutoMtu(mtu)
            val labelCity = target.city.ifBlank { target.name }
            val detail = if (target.protocol == ProtonProtocol.WIREGUARD) {
                "Connecting WireGuard ($labelCity)…"
            } else {
                "Connecting ${target.protocol.badge} via WireGuard ($labelCity)…"
            }
            VpnStateBus.updateDetail(detail)

            val confText = ProtonConfigBuilder.buildWireGuardConf(
                server = target,
                session = session,
                policy = policy,
                mtu = mtu,
                selfPackage = ctx.packageName,
            )
            // Keep credentials/certs fresh inside the encrypted store when connecting
            val ovpnText = ProtonConfigBuilder.buildOpenVpnProfile(target, policy.protonSettings, session)
            ProtonStore.writeExportFiles(target, confText, ovpnText)

            val location = "${LanternServers.countryFlag(target.countryCode)} $labelCity".trim()
            val deferred = CompletableDeferred<Result<String>>()
            pendingConnect = deferred

            ConnectTrace.record(
                "Proton :proton start -> ${target.name} [${target.protocol.badge}] (${target.entryIp}) mtu=$mtu dns=${ProtonConfigBuilder.resolveDnsList(policy).joinToString(",")} ads=${policy.blockAds}"
            )
            ProtonTunnelService.start(
                context = ctx,
                wgConf = confText,
                location = location,
                detail = detail,
                reload = false,
            )

            val outcome = withTimeoutOrNull(22_000L) { deferred.await() }
            pendingConnect = null

            when {
                outcome == null -> {
                    ProtonTunnelService.stop(ctx)
                    throw IllegalStateException("Proton tunnel timed out — try another server or refresh configs")
                }
                outcome.isFailure -> {
                    throw outcome.exceptionOrNull() ?: IllegalStateException("Proton connection failed")
                }
                else -> {
                    activeServer = target
                    tunnelUp = true
                    activeLocation = location
                    VpnStateBus.updateLocation(location)
                    pushServersToBus(isTesting = false)
                }
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            pendingConnect?.complete(Result.failure(IllegalStateException("Cancelled")))
            pendingConnect = null
            val wasUp = tunnelUp
            tunnelUp = false
            activeLocation = ""
            activeServer = null
            appContext?.let { ctx ->
                ProtonTunnelService.stop(ctx)
                if (wasUp) delay(250L)
            }
        }
    }

    override suspend fun refreshConfig() {
        val ctx = appContext ?: return
        ProtonStore.init(ctx)
        val session = ProtonStore.getSession()
        if (session.isLoggedIn) {
            ProtonApiClient.syncAccountConfigs(session, currentPolicy.protonSettings)
            pushServersToBus(isTesting = false)
        }
    }

    override suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean) {
        withContext(Dispatchers.IO) {
            currentPolicy = policy
            val ctx = appContext ?: return@withContext
            val srv = activeServer ?: return@withContext
            if (!tunnelUp || !restartIfNeeded) return@withContext
            runCatching {
                val mtu = computeMtu(ctx)
                VpnStateBus.updateAutoMtu(mtu)
                val confText = ProtonConfigBuilder.buildWireGuardConf(
                    server = srv,
                    session = ProtonStore.getSession(),
                    policy = policy,
                    mtu = mtu,
                    selfPackage = ctx.packageName,
                )
                val loc = "${LanternServers.countryFlag(srv.countryCode)} ${srv.city.ifBlank { srv.name }}".trim()
                ProtonTunnelService.start(ctx, confText, loc, "Reloading Proton…", reload = true)
                AppLog.info(LogCategory.PROTON, "Re-applied GlobalVpnPolicy to isolated :proton tunnel (mtu=$mtu)")
            }.onFailure { t ->
                AppLog.warn(LogCategory.PROTON, "Proton applyPolicy failed: ${t.message}")
            }
        }
    }

    override suspend fun refreshServerConfigs(fetchRemote: Boolean): List<ServerConfigItem> =
        withContext(Dispatchers.IO) {
            appContext?.let { ProtonStore.init(it) }
            if (fetchRemote) {
                VpnStateBus.setTestingConfigs(true)
                val session = ProtonStore.getSession()
                if (session.isLoggedIn) {
                    ProtonApiClient.syncAccountConfigs(session, currentPolicy.protonSettings)
                } else {
                    AppLog.warn(LogCategory.PROTON, "Cannot sync Proton servers before signing in via WebView")
                }
                testServerConfigs()
            }
            pushServersToBus(isTesting = VpnStateBus.isTestingConfigs.value)
        }

    override suspend fun testServerConfigs() {
        withContext(Dispatchers.IO) {
            appContext?.let { ProtonStore.init(it) }
            VpnStateBus.setTestingConfigs(true)
            try {
                val list = ProtonStore.getServers()
                AppLog.info(LogCategory.PROTON, "Testing ALL ${list.size} Proton configs (deduped by host+protocol)…")
                ProtonApiClient.probeServersLatency(list) { updated ->
                    val selected = ProtonStore.getSelectedTag()
                    val items = updated.map { it.toConfigItem(selected, isTesting = true) }
                    VpnStateBus.updateServerConfigs(items, selected)
                }
            } finally {
                VpnStateBus.setTestingConfigs(false)
                pushServersToBus(isTesting = false)
            }
        }
    }

    override suspend fun testSingleServerConfig(tag: String) {
        withContext(Dispatchers.IO) {
            appContext?.let { ProtonStore.init(it) }
            val target = ProtonStore.getServers().firstOrNull { it.tag == tag } ?: return@withContext
            VpnStateBus.setSingleServerTesting(tag, true)
            try {
                val measured = ProtonApiClient.probeSingleServerLatency(target)
                ProtonStore.updateSingleServer(measured)
                AppLog.info(
                    LogCategory.PROTON,
                    "Test ${measured.name} [${measured.protocol.badge}] -> ${if (measured.delayMs > 0) "${measured.delayMs}ms" else "failed"}"
                )
            } finally {
                VpnStateBus.setSingleServerTesting(tag, false)
                pushServersToBus(isTesting = VpnStateBus.isTestingConfigs.value)
            }
        }
    }

    override suspend fun selectServerConfig(tag: String) {
        withContext(Dispatchers.IO) {
            val clean = tag.trim().ifBlank { ProtonConfigBuilder.AUTO_TAG }
            val chosen = ProtonStore.getServers().firstOrNull { it.tag == clean }
            ProtonStore.setSelectedTag(clean)
            VpnStateBus.setSelectedConfigTag(clean)
            AppLog.info(
                LogCategory.PROTON,
                "Selected Proton config -> ${chosen?.name ?: clean} [${chosen?.protocol?.badge ?: "Auto"}]"
            )
            val ctx = appContext
            if (tunnelUp && ctx != null) {
                val target = resolveTargetServer(ProtonStore.getServers(), clean)
                if (target != null) {
                    val mtu = computeMtu(ctx)
                    val confText = ProtonConfigBuilder.buildWireGuardConf(
                        server = target,
                        session = ProtonStore.getSession(),
                        policy = currentPolicy,
                        mtu = mtu,
                        selfPackage = ctx.packageName,
                    )
                    val loc = "${LanternServers.countryFlag(target.countryCode)} ${target.city.ifBlank { target.name }}".trim()
                    ProtonTunnelService.start(ctx, confText, loc, "Switching to ${target.city.ifBlank { target.name }}…", reload = true)
                    activeServer = target
                    activeLocation = loc
                    VpnStateBus.updateLocation(loc)
                }
            }
            pushServersToBus(isTesting = false)
        }
    }

    override fun selectedServerTag(): String = ProtonStore.getSelectedTag()

    override fun isRunning(): Boolean = tunnelUp

    override fun currentLocation(): String = activeLocation

    private fun resolveTargetServer(servers: List<ProtonServer>, selectedTag: String): ProtonServer? {
        if (servers.isEmpty()) return null
        if (selectedTag.isNotBlank() && selectedTag != ProtonConfigBuilder.AUTO_TAG) {
            val exact = servers.firstOrNull { it.tag == selectedTag }
            if (exact != null) {
                if (exact.publicKey.isNotBlank() || exact.customWgConf.isNotBlank()) return exact
                // If an imported `.ovpn` has no WG public key, fall back cleanly to same country WG node.
                servers.firstOrNull {
                    it.countryCode.equals(exact.countryCode, ignoreCase = true) &&
                        it.protocol == ProtonProtocol.WIREGUARD &&
                        (it.publicKey.isNotBlank() || it.customWgConf.isNotBlank())
                }?.let { return it }
            }
        }
        val wgUsable = servers.filter {
            it.protocol == ProtonProtocol.WIREGUARD && (it.publicKey.isNotBlank() || it.customWgConf.isNotBlank())
        }
        return wgUsable.firstOrNull { it.isCustomImported }
            ?: wgUsable.filter { it.delayMs > 0 && it.consecutiveFailures == 0 }.minByOrNull { it.delayMs }
            ?: wgUsable.firstOrNull()
    }

    private fun pushServersToBus(isTesting: Boolean): List<ServerConfigItem> {
        val selected = ProtonStore.getSelectedTag()
        val singleBusy = VpnStateBus.testingServerTags.value
        val items = ProtonStore.getServers().map {
            it.toConfigItem(selected, isTesting || it.tag in singleBusy)
        }
        VpnStateBus.updateServerConfigs(items, selected)
        return items
    }

    private fun computeMtu(context: Context): Int {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
        return SpeedConfigProfile.resolveAutoMtu(
            requestedMtu = 0,
            physicalLinkMtu = 1500,
            isCellular = isCellular,
            hasIpv6 = true,
        )
    }

    companion object {
        const val ID = "proton"
    }
}
