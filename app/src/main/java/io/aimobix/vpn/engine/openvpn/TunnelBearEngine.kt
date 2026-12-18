package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.net.VpnService
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

/**
 * OpenVPN (TunnelBear) connection method.
 *
 * Runs the official OpenVPN 3 C++ core through [OpenVpnNative] against a
 * self-contained TunnelBear profile, with credentials stored encrypted via
 * [io.aimobix.vpn.security.SecureVault]. The native core drives Android's
 * VpnService.Builder through [TunnelBearTunnelCallback] (address/route/DNS
 * accumulation → single establish()).
 */
class TunnelBearEngine : VpnMethodEngine {

    override val descriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "تونل‌بیر",
        nameEn = "TunnelBear",
        engineTag = "OpenVPN",
        supportsConfigs = true,
        supportsMethodSettings = true,
        supportsAuthWebView = false,
        isAvailable = true,
        isComingSoon = false,
    )

    override val capabilities = MethodCapabilities(
        supportsCustomAdBlockList = false, // no rule-set engine inside the OpenVPN data path
        supportsEncryptedDns = false,      // builder DNS accepts plain IPs only (like raw WireGuard)
        supportsIpv6Dns = true,
        supportsSplitTunnel = true,        // addDisallowedApplication applies to every VpnService TUN
        supportsAutoMtu = true,            // core-pushed tun-mtu honored by the builder callback
        hasBuiltInAdFilter = false,
        isVpnTunnel = true,
    )

    override val isCoreBundled: Boolean = true

    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastLocation: String = ""

    @Volatile
    private var lastNativeCode: Int? = null

    @Volatile
    private var lastCoreError: String = ""

    @Volatile
    private var stopping: Boolean = false

    @Volatile
    private var established: Boolean = false

    private var runJob: Job? = null
    private var sessionSignal: CompletableDeferred<Unit>? = null

    override suspend fun warmUp(context: Context) {
        appContext = context.applicationContext
        // Lightweight: only ensure storage is reachable; configs download on demand.
        TunnelBearStore(context.applicationContext)
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) {
        val ctx = vpnService.applicationContext
        appContext = ctx
        val store = TunnelBearStore(ctx)

        val (email, password) = store.credentials()
            ?: throw IllegalStateException("TunnelBear account is not saved. Enter your email and password first.")

        val profiles = store.profiles()
        if (profiles.isEmpty()) throw IllegalStateException("TunnelBear configs are not downloaded yet.")
        val tag = store.selectedTag().ifBlank { profiles.first().tag }
        val profile = store.profileFor(tag) ?: profiles.first()
        store.selectTag(profile.tag)

        val builder = createBuilder()
        val connected = CompletableDeferred<Unit>()
        sessionSignal = connected
        lastNativeCode = null
        lastCoreError = ""
        lastLocation = profile.country

        val callback = TunnelBearTunnelCallback(
            builder = builder,
            vpnService = vpnService,
            policy = policy,
            context = ctx,
            profileCountry = profile.country,
            onConnected = {
                established = true
                if (!connected.isCompleted) connected.complete(Unit)
            },
            onCoreError = { message ->
                lastCoreError = message
                if (!connected.isCompleted) connected.completeExceptionally(IllegalStateException(message))
            },
        )

        AppLog.info(LogCategory.VPN, "OpenVPN starting: country=${profile.country} (saved account)")
        stopping = false
        established = false
        runJob = engineScope.launch {
            val code = try {
                OpenVpnNative.nativeRun(profile.content, email, password, callback)
            } catch (t: Throwable) {
                AppLog.warn(LogCategory.VPN, "OpenVPN native failure: ${t.message}")
                -1
            }
            lastNativeCode = code
            AppLog.warn(LogCategory.VPN, "OpenVPN session ended code=$code error=$lastCoreError")
            val wasEstablished = established
            if (!connected.isCompleted) {
                connected.completeExceptionally(
                    IllegalStateException(
                        lastCoreError.ifBlank { "OpenVPN disconnected (code $code)" },
                    ),
                )
            } else if (!stopping && wasEstablished) {
                // Established session died on its own (server drop / core exit):
                // surface it so the service leaves the CONNECTED state.
                VpnStateBus.setError(
                    lastCoreError.ifBlank { "OpenVPN session ended unexpectedly (code $code)" },
                )
            }
        }

        // Suspend until the core reports CONNECTED (or fails). The service's
        // start deadline wraps this and forces stop() on timeout.
        connected.await()
        AppLog.info(LogCategory.VPN, "OpenVPN connected → ${profile.country}")
    }

    override suspend fun stop() {
        stopping = true
        runCatching { OpenVpnNative.nativeStop() }
        val job = runJob
        if (job != null) {
            withTimeoutOrNull(4_000) { job.cancelAndJoin() } ?: job.cancel()
        }
        runJob = null
        sessionSignal = null
        AppLog.info(LogCategory.VPN, "OpenVPN stopped")
    }

    override suspend fun refreshConfig() {}

    override fun isRunning(): Boolean = runJob?.isActive == true

    override fun currentLocation(): String = lastLocation

    override suspend fun refreshServerConfigs(
        fetchRemote: Boolean,
        protocolFilter: String,
    ): List<ServerConfigItem> {
        val ctx = appContext ?: return emptyList()
        val store = TunnelBearStore(ctx)
        if (fetchRemote || !store.hasProfiles()) {
            runCatching {
                val fresh = TunnelBearApiClient.downloadConfigs()
                store.saveProfiles(fresh)
                AppLog.info(LogCategory.VPN, "TunnelBear configs downloaded: ${fresh.size}")
            }.onFailure {
                AppLog.warn(LogCategory.VPN, "TunnelBear config download failed: ${it.message}")
            }
        }
        val selected = store.selectedTag()
        return store.profiles().map { profile ->
            ServerConfigItem(
                tag = profile.tag,
                type = "openvpn",
                country = profile.country,
                city = "",
                isSelected = profile.tag == selected,
                isLantern = false,
                isConnectableInApp = true,
            )
        }
    }

    override suspend fun selectServerConfig(tag: String) {
        val ctx = appContext ?: return
        TunnelBearStore(ctx).selectTag(tag)
    }

    companion object {
        const val ID = "tunnelbear"
    }
}

/**
 * Native-core → Android bridge for one OpenVPN session. Accumulates the
 * TunBuilder callbacks and applies them in a single [tunEstablish], honoring
 * the app's DNS settings (custom IPv4/IPv6 modes) with profile-pushed DNS as
 * the automatic fallback — plus split-tunnel exclusions from the policy.
 */
private class TunnelBearTunnelCallback(
    private val builder: VpnService.Builder,
    private val vpnService: VpnService,
    private val policy: GlobalVpnPolicy,
    private val context: Context,
    private val profileCountry: String,
    private val onConnected: () -> Unit,
    private val onCoreError: (String) -> Unit,
) : OpenVpnTunnelCallback {

    private class TunState {
        val addresses = mutableListOf<Triple<String, Int, Boolean>>() // addr, prefix, ipv6
        val routes = mutableListOf<Triple<String, Int, Boolean>>()
        var mtu: Int = 0
        var dnsServers: List<String> = emptyList()
        var searchDomains: List<String> = emptyList()
    }

    private val state = TunState()

    override fun tunNew(): Boolean {
        state.addresses.clear()
        state.routes.clear()
        state.mtu = 0
        state.dnsServers = emptyList()
        state.searchDomains = emptyList()
        return true
    }

    override fun tunAddAddress(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
        state.addresses += Triple(address, prefixLength, ipv6)
        return true
    }

    override fun tunAddRoute(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
        state.routes += Triple(address, prefixLength, ipv6)
        return true
    }

    override fun tunRerouteGw(ipv4: Boolean, ipv6: Boolean): Boolean {
        if (ipv4) state.routes += Triple("0.0.0.0", 0, false)
        if (ipv6) state.routes += Triple("::", 0, true)
        return true
    }

    override fun tunSetMtu(mtu: Int): Boolean {
        if (mtu in 576..9000) state.mtu = mtu
        return true
    }

    override fun tunSetDns(servers: Array<String>, searchDomains: Array<String>): Boolean {
        state.dnsServers = servers.toList()
        state.searchDomains = searchDomains.toList()
        return true
    }

    override fun tunEstablish(): Int {
        return try {
            builder.setSessionName("Aimobix")

            for ((address, prefix, _) in state.addresses) {
                runCatching { builder.addAddress(InetAddress.getByName(address), prefix) }
            }
            for ((address, prefix, _) in state.routes) {
                runCatching { builder.addRoute(InetAddress.getByName(address), prefix) }
            }

            // DNS: honor the app's DNS settings when they resolve to plain IPs;
            // otherwise fall back to the servers the profile pushed through the
            // tunnel (same policy raw WireGuard uses — DoT/DoH stays disabled
            // for this method in Settings via supportsEncryptedDns=false).
            val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
            val dns = when (mode) {
                DnsMode.IPV4, DnsMode.IPV6 -> SpeedConfigProfile.sanitizeDnsServers(endpoints)
                else -> SpeedConfigProfile.sanitizeDnsServers(state.dnsServers)
            }
            for (server in dns) {
                runCatching { builder.addDnsServer(InetAddress.getByName(server)) }
            }
            AppLog.info(
                LogCategory.DNS,
                "OpenVPN TUN DNS: mode=${mode.name} servers=${dns.joinToString(",")} " +
                    "fallback=${state.dnsServers.joinToString(",")}",
            )

            for (domain in state.searchDomains) {
                runCatching { builder.addSearchDomain(domain) }
            }

            if (state.mtu > 0) runCatching { builder.setMtu(state.mtu) }

            // Split tunnel: apps the user excluded never enter this tunnel.
            for (pkg in policy.effectiveExcludedPackages(context.packageName)) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }

            val pfd = builder.establish() ?: return -1
            pfd.detachFd()
        } catch (t: Throwable) {
            AppLog.warn(LogCategory.VPN, "OpenVPN tun establish failed: ${t.message}")
            -1
        }
    }

    override fun tunTeardown(disconnect: Boolean) {
        if (disconnect) {
            AppLog.info(LogCategory.VPN, "OpenVPN tun teardown (final)")
        }
    }

    override fun socketProtect(fd: Int): Boolean = runCatching { vpnService.protect(fd) }.getOrDefault(false)

    override fun onEvent(name: String, error: Boolean, fatal: Boolean, info: String) {
        when {
            name.equals("CONNECTED", ignoreCase = true) && !error -> {
                AppLog.info(LogCategory.VPN, "OpenVPN event CONNECTED ($profileCountry)")
                onConnected()
            }
            fatal -> {
                val message = "OpenVPN: $name${if (info.isNotBlank()) " — $info" else ""}"
                AppLog.warn(LogCategory.VPN, message)
                onCoreError(message)
            }
            error -> {
                AppLog.warn(LogCategory.VPN, "OpenVPN error event: $name $info")
            }
            else -> AppLog.info(LogCategory.VPN, "OpenVPN event: $name $info")
        }
    }

    override fun onLog(line: String) {
        AppLog.info(LogCategory.VPN, "OVPN: $line")
    }
}
