package io.aimobix.vpn.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.StringReader

/**
 * Second real connection method for Aimobix: **Proton VPN**.
 *  - **WireGuard** configs connect natively in-app via `com.wireguard.android:tunnel:1.0.20260102` (`GoBackend`).
 *  - **OpenVPN UDP** and **OpenVPN TCP** configs are synced from ALL countries with real Proton CA/TLS-crypt
 *    certs & credentials, testable individually & in bulk, and open/share cleanly as `.ovpn` files.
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

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var backend: GoBackend? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentPolicy: GlobalVpnPolicy = GlobalVpnPolicy()

    @Volatile
    private var activeLocation: String = ""

    @Volatile
    private var tunnelUp: Boolean = false

    @Volatile
    private var statsJob: Job? = null

    @Volatile
    private var activeServer: ProtonServer? = null

    private val wgTunnel = object : Tunnel {
        override fun getName(): String = "aimobix_proton"
        override fun onStateChange(newState: Tunnel.State) {
            tunnelUp = newState == Tunnel.State.UP
            AppLog.info(LogCategory.PROTON, "WireGuard tunnel state -> $newState")
        }
    }

    override suspend fun warmUp(context: Context) {
        appContext = context.applicationContext
        ProtonStore.init(context.applicationContext)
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
            ProtonStore.init(ctx)
            AppLog.setLowOverheadMode(policy.gamingMode)

            val session = ProtonStore.getSession()
            val servers = ProtonStore.getServers()
            val selectedTag = ProtonStore.getSelectedTag()

            val target = resolveTargetWgServer(servers, selectedTag)
                ?: throw IllegalStateException(
                    "No WireGuard config available — tap Sign In / Up on Home or import a .conf file"
                )

            if (!target.isCustomImported && !session.hasKeyPair) {
                throw IllegalStateException(
                    "Proton WireGuard keypair missing — complete WebView Sign In / Up first"
                )
            }

            val mtu = computeMtu(ctx, policy.gamingMode)
            VpnStateBus.updateAutoMtu(mtu)
            VpnStateBus.updateDetail("Connecting WireGuard (${target.city.ifBlank { target.name }})…")

            val confText = ProtonConfigBuilder.buildWireGuardConf(
                server = target,
                session = session,
                policy = policy,
                mtu = mtu,
                selfPackage = ctx.packageName,
            )
            val ovpnText = ProtonConfigBuilder.buildOpenVpnProfile(target, policy.protonSettings, session)
            ProtonStore.writeExportFiles(target, confText, ovpnText)

            val wgConfig = Config.parse(BufferedReader(StringReader(confText)))
            val goBackend = backend ?: GoBackend(ctx).also { backend = it }

            ConnectTrace.record(
                "Proton WG connect -> ${target.name} (${target.entryIp}) mtu=$mtu dns=${ProtonConfigBuilder.resolveDnsList(policy).joinToString(",")} gaming=${policy.gamingMode} ads=${policy.blockAds}"
            )
            goBackend.setState(wgTunnel, Tunnel.State.UP, wgConfig)
            activeServer = target
            tunnelUp = true
            activeLocation = "${LanternServers.countryFlag(target.countryCode)} ${target.city.ifBlank { target.name }}".trim()
            VpnStateBus.updateLocation(activeLocation)
            pushServersToBus(isTesting = false)

            startStatsMonitor(goBackend)
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            statsJob?.cancel()
            statsJob = null
            val b = backend
            if (b != null) {
                runCatching { b.setState(wgTunnel, Tunnel.State.DOWN, null) }
                    .onFailure { t -> AppLog.warn(LogCategory.PROTON, "WireGuard stop warn: ${t.message}") }
            }
            tunnelUp = false
            activeLocation = ""
            activeServer = null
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
            AppLog.setLowOverheadMode(policy.gamingMode)
            val ctx = appContext ?: return@withContext
            val srv = activeServer ?: return@withContext
            if (!tunnelUp || !restartIfNeeded) return@withContext
            val b = backend ?: return@withContext
            val session = ProtonStore.getSession()
            runCatching {
                val mtu = computeMtu(ctx, policy.gamingMode)
                VpnStateBus.updateAutoMtu(mtu)
                val confText = ProtonConfigBuilder.buildWireGuardConf(
                    server = srv,
                    session = session,
                    policy = policy,
                    mtu = mtu,
                    selfPackage = ctx.packageName,
                )
                val wgConfig = Config.parse(BufferedReader(StringReader(confText)))
                b.setState(wgTunnel, Tunnel.State.UP, wgConfig)
                AppLog.info(LogCategory.PROTON, "Re-applied GlobalVpnPolicy to active Proton WG tunnel (mtu=$mtu)")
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
            // Only persist WireGuard/auto tags as the native in-app connection selection.
            if (chosen != null && chosen.protocol != ProtonProtocol.WIREGUARD) {
                AppLog.info(LogCategory.PROTON, "OpenVPN profile ${chosen.name} [${chosen.protocol.badge}] ready to share/export")
                return@withContext
            }
            ProtonStore.setSelectedTag(clean)
            VpnStateBus.setSelectedConfigTag(clean)
            AppLog.info(LogCategory.PROTON, "Selected Proton WireGuard config -> $clean")
            val ctx = appContext ?: return@withContext
            if (tunnelUp) {
                val target = resolveTargetWgServer(ProtonStore.getServers(), clean) ?: return@withContext
                val b = backend ?: return@withContext
                val mtu = computeMtu(ctx, currentPolicy.gamingMode)
                runCatching {
                    val confText = ProtonConfigBuilder.buildWireGuardConf(
                        server = target,
                        session = ProtonStore.getSession(),
                        policy = currentPolicy,
                        mtu = mtu,
                        selfPackage = ctx.packageName,
                    )
                    b.setState(wgTunnel, Tunnel.State.UP, Config.parse(BufferedReader(StringReader(confText))))
                    activeServer = target
                    activeLocation = "${LanternServers.countryFlag(target.countryCode)} ${target.city.ifBlank { target.name }}".trim()
                    VpnStateBus.updateLocation(activeLocation)
                }.onFailure { t ->
                    AppLog.error(LogCategory.PROTON, "Switch Proton server failed: ${t.message}")
                }
            }
            pushServersToBus(isTesting = false)
        }
    }

    override fun selectedServerTag(): String = ProtonStore.getSelectedTag()

    override fun isRunning(): Boolean = tunnelUp

    override fun currentLocation(): String = activeLocation

    private fun resolveTargetWgServer(servers: List<ProtonServer>, selectedTag: String): ProtonServer? {
        val wgUsable = servers.filter {
            it.protocol == ProtonProtocol.WIREGUARD && (it.publicKey.isNotBlank() || it.customWgConf.isNotBlank())
        }
        if (wgUsable.isEmpty()) return null
        if (selectedTag.isNotBlank() && selectedTag != ProtonConfigBuilder.AUTO_TAG) {
            wgUsable.firstOrNull { it.tag == selectedTag }?.let { return it }
        }
        return wgUsable.firstOrNull { it.isCustomImported }
            ?: wgUsable.filter { it.delayMs > 0 && it.consecutiveFailures == 0 }.minByOrNull { it.delayMs }
            ?: wgUsable.first()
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

    private fun computeMtu(context: Context, gamingMode: Boolean): Int {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
        return SpeedConfigProfile.resolveAutoMtu(
            requestedMtu = 0,
            physicalLinkMtu = 1500,
            isCellular = isCellular,
            hasIpv6 = true,
            gamingMode = gamingMode,
        )
    }

    private fun startStatsMonitor(goBackend: GoBackend) {
        statsJob?.cancel()
        statsJob = scope.launch {
            var tick = 0
            while (isActive && tunnelUp) {
                delay(if (currentPolicy.gamingMode) 30_000L else 12_000L)
                runCatching {
                    val stats = goBackend.getStatistics(wgTunnel)
                    val rxKb = stats.totalRx() / 1024L
                    val txKb = stats.totalTx() / 1024L
                    tick++
                    if (tick <= 2 || tick % 3 == 0) {
                        AppLog.info(LogCategory.PROTON, "WireGuard stats: rx=${rxKb}KB tx=${txKb}KB")
                    }
                }
            }
        }
    }

    companion object {
        const val ID = "proton"
    }
}
