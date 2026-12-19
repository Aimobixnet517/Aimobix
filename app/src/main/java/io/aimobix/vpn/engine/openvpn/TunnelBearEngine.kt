package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.net.VpnService
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * OpenVPN (TunnelBear) connection method.
 *
 * Runs the official OpenVPN 3 C++ core through [OpenVpnNative] against a
 * self-contained TunnelBear profile, with credentials stored encrypted via
 * [io.aimobix.vpn.security.SecureVault]. The native core drives Android's
 * VpnService.Builder through [OpenVpnTunnelBridge] (address/route/DNS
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
        // Explicit selection wins; otherwise connect to the FASTEST real-pinged
        // endpoint (refreshServerConfigs fills delayMs with measured TCP latency).
        val storedTag = store.selectedTag()
        val tag = if (storedTag.isNotBlank() && store.profileFor(storedTag) != null) {
            storedTag
        } else {
            val fastestTag = VpnStateBus.configsSnapshot(ID)
                .filter { it.delayMs > 0 && it.consecutiveFailures == 0 }
                .minByOrNull { it.delayMs }
                ?.tag
            fastestTag?.let { fast -> profiles.firstOrNull { it.tag == fast } }?.tag
                ?: profiles.first().tag
        }
        val profile = store.profileFor(tag) ?: profiles.first()
        store.selectTag(profile.tag)

        val builder = createBuilder()
        val connected = CompletableDeferred<Unit>()
        sessionSignal = connected
        lastNativeCode = null
        lastCoreError = ""
        lastLocation = profile.country

        val callback = OpenVpnTunnelBridge(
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
                OpenVpnNative.nativeRun(withTransportFallbacks(profile.content), email, password, callback)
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
        // warmUp()/start() may never have run for this method (service dispatches
        // refresh straight to the engine) — fall back to the process-wide context
        // so the sheet still gets THIS method's configs instead of stale data.
        val ctx = appContext ?: io.aimobix.vpn.AimobixApp.appContextOrNull
        if (ctx == null) {
            VpnStateBus.updateServerConfigs(emptyList(), methodId = ID)
            return emptyList()
        }
        appContext = ctx
        val store = TunnelBearStore(ctx)
        if (!store.hasCredentials()) {
            // UX contract: before the account is registered/saved inside the app,
            // the configs sheet must show NOTHING (never another method's list).
            VpnStateBus.updateServerConfigs(emptyList(), methodId = ID)
            return emptyList()
        }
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
        val profiles = store.profiles()
        val items = profiles.map { profile -> toItem(profile, selected) }
        // Publish immediately (list is usable at once), then fill in REAL pings.
        VpnStateBus.updateServerConfigs(items, selected.ifBlank { null }, methodId = ID)
        AppLog.info(LogCategory.SERVER, "TunnelBear configs published: ${items.size}")
        val probed = probeRealPings(items, profiles.associate { it.tag to it.content })
        VpnStateBus.updateServerConfigs(probed, selected.ifBlank { null }, methodId = ID)
        return probed
    }

    override suspend fun testServerConfigs(protocolFilter: String) {
        val ctx = appContext ?: io.aimobix.vpn.AimobixApp.appContextOrNull ?: return
        appContext = ctx
        val store = TunnelBearStore(ctx)
        if (!store.hasCredentials()) return
        val selected = store.selectedTag()
        val profiles = store.profiles()
        if (profiles.isEmpty()) return
        val items = profiles.map { profile -> toItem(profile, selected) }
        VpnStateBus.setTestingConfigs(true)
        try {
            val probed = probeRealPings(items, profiles.associate { it.tag to it.content })
            VpnStateBus.updateServerConfigs(probed, selected.ifBlank { null }, methodId = ID)
        } finally {
            VpnStateBus.setTestingConfigs(false)
        }
    }

    override suspend fun testSingleServerConfig(tag: String) {
        val ctx = appContext ?: io.aimobix.vpn.AimobixApp.appContextOrNull ?: return
        appContext = ctx
        val store = TunnelBearStore(ctx)
        val profile = store.profileFor(tag) ?: return
        val selected = store.selectedTag()
        val items = store.profiles().map { item -> toItem(item, selected) }
        VpnStateBus.setSingleServerTesting(tag, true)
        try {
            val probedOne = probeItem(items.firstOrNull { it.tag == tag } ?: return, profile.content)
            val merged = items.map { if (it.tag == tag) probedOne else it }
            VpnStateBus.updateServerConfigs(merged, selected.ifBlank { null }, methodId = ID)
        } finally {
            VpnStateBus.setSingleServerTesting(tag, false)
        }
    }

    private fun toItem(profile: TunnelBearProfile, selectedTag: String): ServerConfigItem {
        val remote = parseRemote(profile.content)
        return ServerConfigItem(
            tag = profile.tag,
            type = "openvpn",
            country = profile.country,
            city = "",
            serverHost = remote?.first ?: "",
            isSelected = profile.tag == selectedTag,
            isLantern = false,
            isConnectableInApp = true,
            canExportOvpn = true,
            protocolBadge = "OpenVPN",
        )
    }

    /** First `remote <host> [port]` of a profile; TunnelBear bundles use port 443. */
    private fun parseRemote(content: String): Pair<String, Int>? {
        val match = REMOTE_LINE.find(content) ?: return null
        val host = match.groupValues[1]
        val port = match.groupValues[2].toIntOrNull() ?: 443
        return host to port
    }

    /**
     * REAL latency: opens an actual TCP connection to each profile's endpoint and
     * measures the handshake — the same thing a user-facing ping shows. Failures
     * mark the row FAILED so the sheet reflects reality (no fake values).
     */
    private suspend fun probeRealPings(
        items: List<ServerConfigItem>,
        contentByTag: Map<String, String>,
    ): List<ServerConfigItem> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val gate = kotlinx.coroutines.sync.Semaphore(24)
        items.map { item ->
            async {
                gate.acquire()
                try {
                    probeItem(item, contentByTag[item.tag].orEmpty())
                } finally {
                    gate.release()
                }
            }
        }.awaitAll()
    }

    private fun probeItem(item: ServerConfigItem, content: String): ServerConfigItem {
        val remote = parseRemote(content)
            ?: return item.copy(delayMs = 0, consecutiveFailures = 1)
        val (host, port) = remote
        return try {
            val t0 = System.nanoTime()
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(host, port), 1_500)
            }
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceIn(1, 1_500)
            item.copy(delayMs = rttMs, consecutiveFailures = 0)
        } catch (_: Exception) {
            item.copy(delayMs = 0, consecutiveFailures = 1)
        }
    }

    override suspend fun selectServerConfig(tag: String) {
        val ctx = appContext ?: io.aimobix.vpn.AimobixApp.appContextOrNull ?: return
        appContext = ctx
        TunnelBearStore(ctx).selectTag(tag)
        VpnStateBus.setSelectedConfigTag(tag)
    }


    /**
     * Ordered transport candidates for ONE profile (TunnelBear help: the official
     * app tries 443 first, then 7011). Restrictive networks drop UDP entirely
     * while TCP/443 still answers — the core walks this list until a handshake
     * completes, so a blocked UDP path no longer stalls the connect forever.
     */
    private fun withTransportFallbacks(content: String): String {
        val match = REMOTE_LINE.find(content) ?: return content
        val host = match.groupValues[1]
        val basePort = match.groupValues[2].ifBlank { "443" }
        val block = buildString {
            appendLine("remote $host $basePort udp")
            if (basePort != "7011") appendLine("remote $host 7011 udp")
            appendLine("remote $host 443 tcp-client")
            appendLine("remote $host 7011 tcp-client")
        }.trimEnd()
        return content.replaceRange(match.range, block)
    }

    companion object {
        const val ID = "tunnelbear"
        private val REMOTE_LINE = Regex("""(?m)^\s*remote\s+(\S+)(?:\s+(\d+))?""")
    }
}