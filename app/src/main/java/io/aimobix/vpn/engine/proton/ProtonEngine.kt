package io.aimobix.vpn.engine.proton

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.UnderlyingNetworkMonitor
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.ProtonTunnelService
import io.aimobix.vpn.service.VpnDataPathProbe
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.engine.openvpn.OpenVpnLinkRuntime
import io.aimobix.vpn.engine.openvpn.OpenVpnNative
import io.aimobix.vpn.engine.openvpn.OpenVpnSplitRelay
import io.aimobix.vpn.engine.openvpn.OpenVpnTunnelCallbackAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.engine.core.VpnMethodEngine

/**
 * Second real connection method for Aimobix: **Proton VPN**.
 *
 * Proton VPN supports both its isolated WireGuard/Stealth path and the bundled OpenVPN 3 core:
 *  - WireGuard runs in `:proton` to isolate its Go runtime from Lantern's Go runtime.
 *  - OpenVPN UDP/TCP uses Proton's stored OpenVPN credentials and TLS material through the native
 *    OpenVPN 3 bridge and Aimobix's VpnService TUN callback.
 *  - Auto carries the selected protocol filter through to server ranking and connection.
 *  - Both paths verify real encrypted tunnel data before reporting success.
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

    override val capabilities: MethodCapabilities = MethodCapabilities(
        supportsCustomAdBlockList = false, // WireGuard (:proton) has no sing-box rule-set engine; use NetShield instead
        supportsEncryptedDns = false,      // Raw WireGuard DNS field accepts IPv4/IPv6 addresses only, not DoT/DoH
        supportsIpv6Dns = true,
        supportsSplitTunnel = true,
        supportsAutoMtu = true,
        hasBuiltInAdFilter = true,         // Proton NetShield inside method settings
    )

    override val isCoreBundled: Boolean = true

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var vpnServiceRef: VpnService? = null

    @Volatile
    private var builderFactoryRef: (() -> VpnService.Builder)? = null

    @Volatile
    private var preserveConnectedStateOnWgStop: Boolean = false

    @Volatile
    private var currentPolicy: GlobalVpnPolicy = GlobalVpnPolicy()

    @Volatile
    private var activeLocation: String = ""

    @Volatile
    private var tunnelUp: Boolean = false

    @Volatile
    private var activeServer: ProtonServer? = null

    @Volatile
    private var activeServerTag: String = ""

    @Volatile
    private var connectingServerTag: String = ""

    @Volatile
    private var receiverRegistered: Boolean = false

    @Volatile
    private var pendingConnect: CompletableDeferred<Result<String>>? = null

    private val openVpnScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var openVpnJob: Job? = null

    @Volatile
    private var openVpnConnectSignal: CompletableDeferred<Unit>? = null

    @Volatile
    private var openVpnStopping: Boolean = false

    @Volatile
    private var openVpnCoreError: String = ""

    @Volatile
    private var activeProtocol: ProtonProtocol = ProtonProtocol.WIREGUARD

    @Volatile
    private var pendingWgStop: CompletableDeferred<Unit>? = null

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ProtonTunnelService.BROADCAST_STATE) return
            val state = intent.getStringExtra(ProtonTunnelService.EXTRA_STATE).orEmpty()
            val location = intent.getStringExtra(ProtonTunnelService.EXTRA_LOCATION).orEmpty()
            val detail = intent.getStringExtra(ProtonTunnelService.EXTRA_DETAIL).orEmpty()
            val error = intent.getStringExtra(ProtonTunnelService.EXTRA_ERROR).orEmpty()

            when (state) {
                ProtonTunnelService.STATE_CONNECTING -> {
                    if (location.isNotBlank()) activeLocation = location
                    if (detail.isNotBlank()) VpnStateBus.updateDetail(detail)
                }
                ProtonTunnelService.STATE_CONNECTED -> {
                    activeProtocol = ProtonProtocol.WIREGUARD
                    tunnelUp = true
                    val workingPort = intent.getIntExtra(ProtonTunnelService.EXTRA_WORKING_PORT, 0)
                    if (workingPort > 0) {
                        ProtonStore.setLastWorkingWgPort(workingPort)
                    }
                    val workingTag = intent.getStringExtra(ProtonTunnelService.EXTRA_WORKING_TAG)
                        .orEmpty()
                        .ifBlank { connectingServerTag }
                    if (workingTag.isNotBlank()) {
                        activeServerTag = workingTag
                        connectingServerTag = ""
                        activeServer = ProtonStore.getServers().firstOrNull { it.tag == workingTag } ?: activeServer
                        ProtonStore.setLastWorkingWgTag(workingTag)
                        VpnStateBus.updateActiveConfigTag(workingTag)
                    }
                    if (location.isNotBlank()) {
                        activeLocation = location
                        VpnStateBus.updateLocation(location)
                    }
                    if (detail.isNotBlank()) VpnStateBus.updateDetail(detail)
                    pendingConnect?.complete(Result.success(location))
                    AppLog.info(LogCategory.PROTON, "Proton tunnel VERIFIED UP ($detail)")
                }
                ProtonTunnelService.STATE_ERROR -> {
                    activeServerTag = ""
                    connectingServerTag = ""
                    activeServer = null
                    VpnStateBus.updateActiveConfigTag("")
                    val msg = error.ifBlank { "Proton WireGuard error" }
                    AppLog.error(LogCategory.PROTON, "Proton tunnel error: $msg")
                    val pending = pendingConnect
                    if (pending != null && !pending.isCompleted) {
                        pending.complete(Result.failure(IllegalStateException(msg)))
                    } else if (tunnelUp) {
                        tunnelUp = false
                        VpnStateBus.setError(msg)
                        appContext?.let { context ->
                            io.aimobix.vpn.service.AimobixVpnService.requestTunnelRecovery(
                                context,
                                ID,
                                "Proton tunnel exited unexpectedly",
                            )
                        }
                    }
                }
                ProtonTunnelService.STATE_LOG -> {
                    if (detail.isNotBlank()) {
                        if (error == "warn") AppLog.warn(LogCategory.PROTON, "[:proton] $detail")
                        else AppLog.info(LogCategory.PROTON, "[:proton] $detail")
                    }
                }
                ProtonTunnelService.STATE_DISCONNECTED -> {
                    val wasUp = tunnelUp
                    pendingWgStop?.complete(Unit)
                    tunnelUp = false
                    activeProtocol = ProtonProtocol.WIREGUARD
                    activeLocation = ""
                    activeServerTag = ""
                    connectingServerTag = ""
                    activeServer = null
                    VpnStateBus.updateActiveConfigTag("")
                    val pending = pendingConnect
                    if (pending != null && !pending.isCompleted) {
                        pending.complete(Result.failure(IllegalStateException("Proton tunnel stopped")))
                    } else if (wasUp && !preserveConnectedStateOnWgStop) {
                        VpnStateBus.setDisconnected()
                    }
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
            vpnServiceRef = vpnService
            builderFactoryRef = createBuilder
            currentPolicy = policy
            ensureReceiver(ctx)
            ProtonStore.init(ctx)

            var session = ProtonStore.getSession()
            var servers = ProtonStore.getServers()
            val selectedTag = ProtonStore.getSelectedTag()
            val protocolFilter = normalizeProtonProbeFilter(ProtonStore.getSelectedProtocolFilter())
            activeProtocol = ProtonProtocol.WIREGUARD
            AppLog.info(
                LogCategory.PROTON,
                "Proton connect selection: tag=$selectedTag filter=$protocolFilter",
            )

            // Upgrade path for pre-Stealth caches (`vc77` or earlier): auto-fetch `EntryIPv6` seamlessly!
            if (protocolFilter != ProtonProtocol.OPENVPN_UDP.key &&
                protocolFilter != ProtonProtocol.OPENVPN_TCP.key &&
                servers.isNotEmpty() &&
                servers.none { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() } &&
                session.isLoggedIn
            ) {
                VpnStateBus.updateDetail("Fetching IPv6 Stealth endpoints…")
                val backfilled = runCatching { ProtonApiClient.ensureEntryIpv6Backfill(session, policy.protonSettings) }.getOrDefault(0)
                if (backfilled > 0) {
                    servers = ProtonStore.getServers()
                    pushServersToBus(isTesting = false)
                }
            }

            val target = resolveTargetServer(
                servers = servers,
                selectedTag = selectedTag,
                pSettings = policy.protonSettings,
                protocolFilter = protocolFilter,
                session = session,
            ) ?: throw IllegalStateException(
                "No Proton config available for the selected protocol — sign in, sync servers, or import a matching config"
            )
            AppLog.info(
                LogCategory.PROTON,
                "Proton resolved selection: ${target.tag} (${target.protocol.badge})",
            )

            if (target.protocol != ProtonProtocol.WIREGUARD) {
                val ovpnCandidates = resolveOpenVpnCandidates(
                    target = target,
                    servers = servers,
                    selectedTag = selectedTag,
                    protocolFilter = protocolFilter,
                    pSettings = policy.protonSettings,
                    session = session,
                )
                connectProtonOpenVpn(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    policy = policy,
                    candidates = ovpnCandidates,
                    session = session,
                )
                return@withContext
            }

            // Guarantee a genuine Ed25519 certificate is registered BEFORE trying WireGuard handshake.
            if (!target.isCustomImported) {
                session = ProtonApiClient.ensureKeyPair(session, persist = true)
                if (session.needsCertificate(policy.protonSettings)) {
                    VpnStateBus.updateDetail("Registering Proton WireGuard certificate…")
                    val (updated, err) = ProtonApiClient.registerCertificate(session, policy.protonSettings)
                    session = updated
                    if (session.needsCertificate(policy.protonSettings)) {
                        throw IllegalStateException(
                            err ?: "Proton WireGuard certificate not registered — sign in again via Proton WebView"
                        )
                    }
                }
            }

            val mtu = computeMtu(ctx, policy.protonSettings)
            val (dnsMode, _) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
            val resolvedDns = ProtonConfigBuilder.resolveDnsList(policy)
            AppLog.info(
                LogCategory.PROTON,
                "Proton cfg: transport=${policy.protonSettings.transportMode} ip=${policy.protonSettings.ipMode} lan=${policy.protonSettings.allowLan} keepalive=${policy.protonSettings.persistentKeepaliveSec}s netShield=${policy.protonSettings.netShieldLevel} modNat=${policy.protonSettings.moderateNat} dns=${dnsMode.name}(${resolvedDns.joinToString(",")})"
            )
            VpnStateBus.updateAutoMtu(mtu)

            val isAuto = selectedTag.isBlank() || selectedTag == ProtonConfigBuilder.AUTO_TAG
            val candidates = buildCandidates(
                primary = target,
                allServers = servers,
                isAuto = isAuto,
                session = session,
                policy = policy,
                mtu = mtu,
                selfPackage = ctx.packageName,
            )
            // Keep export files fresh once session is ready
            val ovpnText = ProtonConfigBuilder.buildOpenVpnProfile(target, policy.protonSettings, session)
            ProtonStore.writeExportFiles(target, candidates.first().wgConf, ovpnText)

            val initialLoc = candidates.first().location
            val initialDetail = "Testing ${candidates.first().label}…"
            VpnStateBus.updateDetail(initialDetail)

            val deferred = CompletableDeferred<Result<String>>()
            pendingConnect = deferred
            connectingServerTag = target.tag
            activeServerTag = ""
            activeServer = null
            VpnStateBus.updateActiveConfigTag("")

            ConnectTrace.record(
                "Proton :proton verify start -> ${candidates.size} candidates (primary=${target.name} mtu=$mtu cert=${session.certRegistered})"
            )
            ProtonTunnelService.startWithCandidates(
                context = ctx,
                candidates = candidates,
                location = initialLoc,
                detail = initialDetail,
                reload = false,
            )

            // Generous budget matching multi-port handshake + HTTPS data-flow verification (under CONNECT_TIMEOUT_MS=95s).
            val outcome = withTimeoutOrNull(90_000L) { deferred.await() }
            pendingConnect = null

            when {
                outcome == null -> {
                    ProtonTunnelService.stop(ctx)
                    throw IllegalStateException("Proton verification timed out — no working WireGuard port responded")
                }
                outcome.isFailure -> {
                    throw outcome.exceptionOrNull() ?: IllegalStateException("Proton connection failed")
                }
                else -> {
                    activeServerTag = activeServerTag.ifBlank { target.tag }
                    activeServer = servers.firstOrNull { it.tag == activeServerTag } ?: target
                    VpnStateBus.updateActiveConfigTag(activeServerTag)
                    connectingServerTag = ""
                    tunnelUp = true
                    if (activeLocation.isBlank()) activeLocation = initialLoc
                    VpnStateBus.updateLocation(activeLocation)
                    pushServersToBus(isTesting = false)
                }
            }
        }
    }

    private fun buildCandidates(
        primary: ProtonServer,
        allServers: List<ProtonServer>,
        isAuto: Boolean,
        session: ProtonSession,
        policy: GlobalVpnPolicy,
        mtu: Int,
        selfPackage: String,
    ): List<ProtonTunnelService.Candidate> {
        fun routeConfig(conf: String) = if (policy.smartRouting)
            io.aimobix.vpn.engine.core.IranRoutes.wireGuard(checkNotNull(appContext), conf)
        else conf
        if (primary.isCustomImported && primary.customWgConf.isNotBlank()) {
            val label = primary.city.ifBlank { primary.name }
            val loc = "${SpeedConfigProfile.countryFlagEmoji(primary.countryCode)} $label".trim()
            val conf = ProtonConfigBuilder.buildWireGuardConf(primary, session, policy, mtu, selfPackage)
            return listOf(
                ProtonTunnelService.Candidate(
                    label = label,
                    location = loc,
                    port = primary.ports.firstOrNull() ?: 51820,
                    wgConf = routeConfig(conf),
                    useRelay = false,
                    tag = primary.tag,
                )
            )
        }

        val out = mutableListOf<ProtonTunnelService.Candidate>()
        val lastPort = ProtonStore.getLastWorkingWgPort().takeIf { it in ProtonSession.OFFICIAL_WG_PORTS } ?: 51820
        val lastWorkingTag = ProtonStore.getLastWorkingWgTag()
        val pSettings = policy.protonSettings
        val anyCachedV6 = allServers.any { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val effectiveIpMode = if (pSettings.ipMode == "ipv6" && !anyCachedV6) {
            AppLog.warn(LogCategory.PROTON, "ipMode=ipv6 set but 0 cached servers have EntryIPv6 yet — falling back to auto until Sync IPv6 completes")
            "auto"
        } else {
            pSettings.ipMode
        }

        fun makeCandidate(srv: ProtonServer): ProtonTunnelService.Candidate {
            val lbl = srv.country.ifBlank { srv.countryCode.ifBlank { srv.name } }
            val loc = "${SpeedConfigProfile.countryFlagEmoji(srv.countryCode)} $lbl".trim()
            val conf = ProtonConfigBuilder.buildWireGuardConf(
                server = srv,
                session = session,
                policy = policy,
                mtu = mtu,
                selfPackage = selfPackage,
                portOverride = lastPort,
            )
            return ProtonTunnelService.Candidate(
                label = lbl,
                location = loc,
                port = lastPort,
                wgConf = routeConfig(conf),
                entryIp = srv.entryIp,
                entryIpv6 = srv.entryIpv6,
                transportMode = pSettings.transportMode,
                ipMode = effectiveIpMode,
                useRelay = true,
                tag = srv.tag,
            )
        }

        // Primary server goes #1 (even when user picks a specific node like NL-FREE#106),
        // followed by up to 9 diverse backups so a single blocked free server NEVER kills Connect!
        out.add(makeCandidate(primary))

        val preferredCountries = listOf("US", "DE", "CH", "SE", "NO", "PL", "RO", "NL", "JP")
        val pool = allServers
            .filter {
                it.protocol == ProtonProtocol.WIREGUARD &&
                    !it.isCustomImported &&
                    it.entryIp != primary.entryIp &&
                    it.publicKey.isNotBlank() &&
                    (!pSettings.freeOnly || it.tier == 0) &&
                    (!pSettings.hideHighLoad || it.loadPercent <= 80) &&
                    (!pSettings.ipv6Only || !anyCachedV6 || it.entryIpv6.isNotBlank())
            }
        val healthy = pool.filter { it.consecutiveFailures == 0 }.ifEmpty { pool }
        val rankedBackups = rankProtonServersForConnection(
            servers = healthy,
            ipMode = effectiveIpMode,
            lastWorkingTag = lastWorkingTag,
            preferredCountries = preferredCountries,
        )
            .distinctBy { it.countryCode.ifBlank { it.entryIp } }
            .take(if (isAuto) 9 else 7)
        for (srv in rankedBackups) {
            out.add(makeCandidate(srv))
        }
        return out
    }

    /**
     * Uses the bundled OpenVPN 3 core for Proton's actual OpenVPN UDP/TCP profiles. The
     * CONNECTED event is not sufficient: before reporting success we also require a real
     * HTTPS response through the newly established TUN.
     */
    private suspend fun connectProtonOpenVpn(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
        candidates: List<ProtonServer>,
        session: ProtonSession,
        preserveConnectedStateOnStop: Boolean = false,
    ) {
        if (candidates.isEmpty()) throw IllegalStateException("No usable Proton OpenVPN endpoint is available")
        // Leave a little margin inside AimobixVpnService's 95-second connect deadline for
        // profile fetch, switching the active tunnel, and verifying HTTPS after OpenVPN connects.
        val operationDeadlineMs = SystemClock.elapsedRealtime() + 90_000L
        val target = candidates.first()
        if (!target.isCustomImported && !session.hasOpenVpnCreds) {
            throw IllegalStateException("Proton OpenVPN credentials are missing — sign in and refresh the Proton account data")
        }

        appContext = vpnService.applicationContext
        currentPolicy = policy
        ensureReceiver(vpnService.applicationContext)

        // Prepare the first server's profile while any previous tunnel is still intact:
        // built locally from the synced session when possible (direct, no API round-trip),
        // fetched from Proton only as a fallback before the certificates exist.
        VpnStateBus.updateDetail("Preparing Proton ${target.protocol.badge} profile…")
        val initialProfile = loadOpenVpnProfile(target, session, policy, vpnService.applicationContext)
        if (initialProfile.isBlank()) {
            throw IllegalStateException("Proton returned an empty OpenVPN profile for ${target.name}")
        }

        stopOpenVpnNativeSession(resetStopping = true)
        preserveConnectedStateOnWgStop = preserveConnectedStateOnStop
        try {
            stopProtonWireGuardService(vpnService.applicationContext)
        } finally {
            preserveConnectedStateOnWgStop = false
        }
        connectingServerTag = target.tag
        activeServerTag = ""
        activeServer = null
        VpnStateBus.updateActiveConfigTag("")

        var lastFailure: Throwable? = null
        for ((index, server) in candidates.withIndex()) {
            if (!server.isCustomImported && !session.hasOpenVpnCreds) {
                throw IllegalStateException("Proton OpenVPN credentials are missing — sign in and refresh the account data")
            }
            val fetchedProfile = if (server.tag == target.tag) {
                initialProfile
            } else {
                try {
                    loadOpenVpnProfile(server, session, policy, vpnService.applicationContext)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastFailure = t
                    AppLog.warn(
                        LogCategory.PROTON,
                        "Could not load official Proton ${server.protocol.badge} profile for ${server.name}: ${t.message?.take(120)}",
                    )
                    continue
                }
            }
            val profile = enhanceOpenVpnRemotes(fetchedProfile, server)
            if (profile.isBlank()) {
                lastFailure = IllegalStateException("Proton returned an empty OpenVPN profile for ${server.name}")
                continue
            }
            // Direct link, no middleman: the core dials loopback, the relay dials the
            // server's raw addresses directly (protect()ed), reshaping only the opening
            // bytes past the TLS filter — no second tunnel, no proxy, no API call.
            val relay: OpenVpnSplitRelay? = withContext(Dispatchers.IO) {
                if (policy.protonSettings.openvpnRelay && !server.isCustomImported) {
                    val relayHosts = listOf(server.entryIpv6, server.entryIp, server.domain)
                        .map { it.trim().removeSurrounding("[") }
                        .filter { it.isNotBlank() }
                        .distinct()
                    relayHosts.takeIf { it.isNotEmpty() }?.let { hosts ->
                        OpenVpnSplitRelay(vpnService, hosts, OpenVpnLinkRuntime.PROTON_TCP_PORT).also { it.start() }
                    }
                } else {
                    null
                }
            }
            val runProfile = relay?.let {
                OpenVpnLinkRuntime.effective(profile, relayPort = it.localPort)
            } ?: OpenVpnLinkRuntime.effective(profile)
            AppLog.info(
                LogCategory.PROTON,
                "Proton OpenVPN link=" + if (relay != null) {
                    "split-relay TCP ${OpenVpnLinkRuntime.PROTON_TCP_PORT} (direct to raw addresses)"
                } else {
                    "direct"
                },
            )
            val remoteCount = ProtonConfigBuilder.openVpnRemoteCount(runProfile)
            val desiredHandshakeTimeoutMs = (24_000L + remoteCount.coerceAtMost(10) * 5_000L)
                .coerceIn(34_000L, 70_000L)
            val attemptsRemaining = (candidates.size - index).coerceAtLeast(1)
            val sharedAttemptBudgetMs = (
                operationDeadlineMs - SystemClock.elapsedRealtime() - 8_000L
            ).coerceAtLeast(0L) / attemptsRemaining
            val handshakeTimeoutMs = minOf(desiredHandshakeTimeoutMs, sharedAttemptBudgetMs)
            if (handshakeTimeoutMs < 10_000L) {
                relay?.close()
                lastFailure = IllegalStateException("Not enough connect time remains to test ${server.name}")
                continue
            }
            ProtonStore.writeExportFiles(server, wgConf = "", ovpnConf = profile)
            val locationName = server.country.ifBlank { server.countryCode.ifBlank { server.name } }
            val location = "${SpeedConfigProfile.countryFlagEmoji(server.countryCode)} $locationName".trim()
            val connectSignal = CompletableDeferred<Unit>()
            openVpnConnectSignal = connectSignal
            openVpnCoreError = ""
            openVpnStopping = false
            VpnStateBus.updateDetail("Testing ${server.name} (${server.protocol.badge})…")
            AppLog.info(
                LogCategory.PROTON,
                "Starting Proton ${server.protocol.badge} on ${server.name} " +
                    "(candidate ${index + 1}/${candidates.size}, $remoteCount remote entries, handshake budget=${handshakeTimeoutMs / 1_000}s)",
            )

            val callback = OpenVpnTunnelCallbackAdapter(
                builder = createBuilder(),
                vpnService = vpnService,
                policy = policy,
                context = vpnService.applicationContext,
                providerLabel = "Proton VPN",
                sessionLabel = server.name,
                authFailureMessage = "Proton rejected the saved OpenVPN credentials. Refresh account data and check the OpenVPN username/password.",
                requireFullTunnelRoute = !server.isCustomImported,
                onConnected = {
                    if (!connectSignal.isCompleted) connectSignal.complete(Unit)
                },
                onCoreError = { message, _ ->
                    openVpnCoreError = message
                    if (!connectSignal.isCompleted) {
                        connectSignal.completeExceptionally(IllegalStateException(message))
                    }
                },
            )
            val nativeJob = openVpnScope.launch {
                try {
                val code = try {
                    val username = if (server.isCustomImported) {
                        session.openVpnUsername
                    } else {
                        ProtonConfigBuilder.openVpnUsername(session, policy.protonSettings)
                    }
                    OpenVpnNative.nativeRun(runProfile, username, session.openVpnPassword, callback, "")
                } catch (t: Throwable) {
                    openVpnCoreError = t.message ?: t::class.java.simpleName
                    -1
                }
                if (!connectSignal.isCompleted) {
                    connectSignal.completeExceptionally(
                        IllegalStateException(
                            openVpnCoreError.ifBlank { "Proton OpenVPN ended before connecting (code $code)" },
                        ),
                    )
                } else if (!openVpnStopping && tunnelUp) {
                    val reason = openVpnCoreError.ifBlank { "Proton OpenVPN session ended unexpectedly (code $code)" }
                    tunnelUp = false
                    VpnStateBus.setError(reason)
                    io.aimobix.vpn.service.AimobixVpnService.requestTunnelRecovery(
                        vpnService.applicationContext,
                        ID,
                        "Proton OpenVPN session ended unexpectedly",
                    )
                }
                } finally {
                    relay?.close()
                }
            }
            openVpnJob = nativeJob

            try {
                val connected = withTimeoutOrNull(handshakeTimeoutMs) {
                    connectSignal.await()
                    true
                } ?: false
                if (!connected) {
                    throw IllegalStateException(
                        "Timed out after ${handshakeTimeoutMs / 1_000}s waiting for Proton ${server.protocol.badge} handshake " +
                            "across $remoteCount remote entries",
                    )
                }
                if (!nativeJob.isActive) {
                    throw IllegalStateException(openVpnCoreError.ifBlank { "Proton OpenVPN stopped during handshake" })
                }
                VpnStateBus.updateDetail("Verifying Proton OpenVPN data path…")
                val dataPath = VpnDataPathProbe.verify(timeoutMs = 7_000L)
                if (!dataPath.isHealthy) {
                    AppLog.warn(
                        LogCategory.PROTON,
                        "Proton OpenVPN HTTPS verification failed after ${dataPath.attempts} probes " +
                            "(${dataPath.detail.ifBlank { "no response" }} at ${dataPath.endpoint.ifBlank { "all canaries" }})",
                    )
                    throw IllegalStateException("Proton OpenVPN connected but real HTTPS traffic did not pass through the tunnel")
                }
                if (!nativeJob.isActive) {
                    throw IllegalStateException(openVpnCoreError.ifBlank { "Proton OpenVPN stopped during data verification" })
                }

                activeProtocol = server.protocol
                activeServer = server
                activeServerTag = server.tag
                connectingServerTag = ""
                activeLocation = location
                tunnelUp = true
                VpnStateBus.updateActiveConfigTag(server.tag)
                VpnStateBus.updateLocation(location)
                VpnStateBus.updateDetail("Proton ${server.protocol.badge} verified — real HTTPS data passed")
                VpnStateBus.setConnected(ID, location)
                pushServersToBus(isTesting = false)
                io.aimobix.vpn.service.ConnectTrace.record("Proton: ${server.protocol.badge} verified on ${server.name} — real HTTPS passed")
                AppLog.info(LogCategory.PROTON, "Proton ${server.protocol.badge} verified on ${server.name} with real HTTPS traffic")
                return
            } catch (ce: CancellationException) {
                stopOpenVpnNativeSession(resetStopping = false)
                throw ce
            } catch (t: Throwable) {
                lastFailure = t
                relay?.close()
                val errorText = listOfNotNull(t.message, openVpnCoreError).joinToString(" ")
                AppLog.warn(LogCategory.PROTON, "Proton ${server.protocol.badge} failed on ${server.name}: ${errorText.take(180)}")
                stopOpenVpnNativeSession(resetStopping = true)
                if (errorText.contains("credential", ignoreCase = true) ||
                    errorText.contains("authentication", ignoreCase = true) ||
                    errorText.contains("certificate could not be verified", ignoreCase = true)
                ) {
                    throw t
                }
            }
        }
        activeProtocol = ProtonProtocol.WIREGUARD
        tunnelUp = false
        activeServer = null
        activeServerTag = ""
        connectingServerTag = ""
        VpnStateBus.updateActiveConfigTag("")
        throw lastFailure ?: IllegalStateException("No Proton OpenVPN endpoint could be verified")
    }

    private suspend fun stopProtonWireGuardService(context: Context) {
        val stopSignal = CompletableDeferred<Unit>()
        pendingWgStop = stopSignal
        ProtonTunnelService.stop(context)
        withTimeoutOrNull(4_000L) { stopSignal.await() }
        if (pendingWgStop === stopSignal) pendingWgStop = null
    }

    private suspend fun stopOpenVpnNativeSession(resetStopping: Boolean) {
        openVpnStopping = true
        val job = openVpnJob
        if (job != null) {
            runCatching { OpenVpnNative.nativeStop() }
            val stopped = withTimeoutOrNull(4_000L) {
                job.join()
                true
            } ?: false
            if (!stopped) {
                job.cancelAndJoin()
            }
        }
        openVpnJob = null
        openVpnConnectSignal?.cancel()
        openVpnConnectSignal = null
        if (resetStopping) openVpnStopping = false
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            ProtonApiClient.cancelInFlightCalls()
            pendingConnect?.complete(Result.failure(IllegalStateException("Cancelled")))
            pendingConnect = null
            val wasUp = tunnelUp
            tunnelUp = false
            activeProtocol = ProtonProtocol.WIREGUARD
            activeLocation = ""
            activeServerTag = ""
            connectingServerTag = ""
            activeServer = null
            VpnStateBus.updateActiveConfigTag("")
            stopOpenVpnNativeSession(resetStopping = false)
            appContext?.let { ctx ->
                pendingWgStop?.complete(Unit)
                ProtonTunnelService.stop(ctx)
                if (wasUp) delay(150L)
            }
            vpnServiceRef = null
            builderFactoryRef = null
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
            if (activeProtocol != ProtonProtocol.WIREGUARD) {
                val service = vpnServiceRef ?: return@withContext
                try {
                    connectProtonOpenVpn(
                        vpnService = service,
                        createBuilder = builderFactoryRef ?: { service.Builder() },
                        policy = policy,
                        candidates = listOf(srv),
                        session = ProtonStore.getSession(),
                        preserveConnectedStateOnStop = true,
                    )
                } catch (t: Throwable) {
                    AppLog.warn(LogCategory.PROTON, "Proton OpenVPN policy restart failed: ${t.message}")
                    VpnStateBus.setError(t.message ?: "Proton OpenVPN policy restart failed")
                }
                return@withContext
            }
            runCatching {
                val mtu = computeMtu(ctx, policy.protonSettings)
                VpnStateBus.updateAutoMtu(mtu)
                val cands = buildCandidates(srv, ProtonStore.getServers(), false, ProtonStore.getSession(), policy, mtu, ctx.packageName)
                ProtonTunnelService.startWithCandidates(ctx, cands, cands.first().location, "Reloading Proton…", reload = true)
                AppLog.info(LogCategory.PROTON, "Re-applied GlobalVpnPolicy to isolated :proton tunnel (mtu=$mtu)")
            }.onFailure { t ->
                AppLog.warn(LogCategory.PROTON, "Proton applyPolicy failed: ${t.message}")
            }
        }
    }

    private fun liveProtonSettings(): ProtonSettings {
        val fromApp = (appContext as? io.aimobix.vpn.AimobixApp)?.let { app ->
            runCatching { app.preferencesStore.settings.value.protonSettings }.getOrNull()
        }
        return fromApp ?: currentPolicy.protonSettings
    }

    override suspend fun refreshServerConfigs(fetchRemote: Boolean, protocolFilter: String): List<ServerConfigItem> =
        withContext(Dispatchers.IO) {
            appContext?.let { ProtonStore.init(it) }
            val live = liveProtonSettings()
            currentPolicy = currentPolicy.copy(protonSettings = live)
            if (fetchRemote) {
                // Keep the sheet's global activity indicator on during sync without
                // marking every protocol row as if it were being pinged.
                VpnStateBus.setTestingConfigs(true, ID, emptySet())
                try {
                    val session = ProtonStore.getSession()
                    if (session.isLoggedIn) {
                        ProtonApiClient.syncAccountConfigs(session, live)
                    } else {
                        AppLog.warn(LogCategory.PROTON, "Cannot sync Proton servers before signing in via WebView")
                    }
                    testServerConfigs(protocolFilter.ifBlank { ProtonProtocol.WIREGUARD.key })
                } finally {
                    VpnStateBus.setTestingConfigs(false, ID, emptySet())
                }
            }
            pushServersToBus(isTesting = VpnStateBus.testingConfigsByMethod.value[ID] == true)
        }

    override suspend fun testServerConfigs(protocolFilter: String) {
        withContext(Dispatchers.IO) {
            appContext?.let { ProtonStore.init(it) }
            var testingTags = emptySet<String>()
            try {
                val list = ProtonStore.getServers()
                val filterKey = normalizeProtonProbeFilter(protocolFilter)
                val targets = selectProtonProbeTargets(list, filterKey)
                testingTags = targets.mapTo(mutableSetOf()) { it.tag }
                VpnStateBus.setTestingConfigs(true, ID, testingTags)
                val targetCount = targets.size
                AppLog.info(LogCategory.PROTON, "Testing $targetCount Proton configs [$filterKey] (real TCP/TLS endpoint RTT; VPN handshake is verified only by Connect)…")
                fun visibleItems(servers: List<ProtonServer>, selectedTag: String): List<ServerConfigItem> {
                    val ps = liveProtonSettings()
                    val anyV6 = servers.any { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
                    return servers.filter { server ->
                        server.isCustomImported || (
                            (!ps.freeOnly || server.tier == 0) &&
                                (!ps.hideHighLoad || server.loadPercent <= 80) &&
                                (!ps.ipv6Only || !anyV6 || server.entryIpv6.isNotBlank())
                            )
                    }.map { server ->
                        server.toConfigItem(
                            selectedTag = selectedTag,
                            isTesting = matchesProtonProbeFilter(server, filterKey),
                        )
                    }
                }
                val initialSelected = ProtonStore.getSelectedTag()
                VpnStateBus.updateServerConfigs(visibleItems(list, initialSelected), initialSelected, methodId = ID)
                ProtonApiClient.probeServersLatency(list, filterKey, context = appContext) { updated ->
                    val selected = ProtonStore.getSelectedTag()
                    VpnStateBus.updateServerConfigs(visibleItems(updated, selected), selected, methodId = ID)
                }
            } finally {
                VpnStateBus.setTestingConfigs(false, ID, testingTags)
                pushServersToBus(isTesting = false)
            }
        }
    }

    override suspend fun testSingleServerConfig(tag: String) {
        withContext(Dispatchers.IO) {
            appContext?.let { ProtonStore.init(it) }
            val target = ProtonStore.getServers().firstOrNull { it.tag == tag } ?: return@withContext
            VpnStateBus.setSingleServerTesting(tag, true, ID)
            try {
                val (measured, reason) = ProtonApiClient.probeSingleServerLatency(target, context = appContext)
                ProtonStore.updateSingleServer(measured)
                AppLog.info(
                    LogCategory.PROTON,
                    "Test ${measured.name} [${measured.protocol.badge}] -> ${if (measured.delayMs > 0) "${measured.delayMs}ms" else "failed"} ($reason)"
                )
            } finally {
                VpnStateBus.setSingleServerTesting(tag, false, ID)
                pushServersToBus(isTesting = VpnStateBus.testingConfigsByMethod.value[ID] == true)
            }
        }
    }

    override suspend fun selectServerConfig(tag: String, protocolFilter: String?) {
        withContext(Dispatchers.IO) {
            val clean = tag.trim().ifBlank { ProtonConfigBuilder.AUTO_TAG }
            val servers = ProtonStore.getServers()
            val filter = ProtonStore.selectConfig(clean, protocolFilter)
            val chosen = servers.firstOrNull { it.tag == clean }
            VpnStateBus.setSelectedConfigTag(clean, ID)
            AppLog.info(
                LogCategory.PROTON,
                "Selected Proton config -> ${chosen?.name ?: clean} [${chosen?.protocol?.badge ?: filter}]"
            )
            val ctx = appContext
            if (tunnelUp && ctx != null) {
                val session = ProtonStore.getSession()
                val target = resolveTargetServer(
                    servers = servers,
                    selectedTag = clean,
                    pSettings = currentPolicy.protonSettings,
                    protocolFilter = filter,
                    session = session,
                )
                if (target != null) {
                    if (tunnelUp && target.tag == activeServerTag && target.protocol == activeProtocol) {
                        AppLog.info(
                            LogCategory.PROTON,
                            "Selected Proton config is already active (${target.protocol.badge}); skipping redundant reconnect",
                        )
                        pushServersToBus(isTesting = false)
                        return@withContext
                    }
                    if (target.protocol == ProtonProtocol.WIREGUARD) {
                        var wireGuardSession = session
                        if (!target.isCustomImported) {
                            wireGuardSession = ProtonApiClient.ensureKeyPair(wireGuardSession, persist = true)
                            if (wireGuardSession.needsCertificate(currentPolicy.protonSettings)) {
                                val (updated, error) = ProtonApiClient.registerCertificate(
                                    wireGuardSession,
                                    currentPolicy.protonSettings,
                                )
                                wireGuardSession = updated
                                if (wireGuardSession.needsCertificate(currentPolicy.protonSettings)) {
                                    throw IllegalStateException(error ?: "Proton WireGuard certificate is not registered")
                                }
                            }
                        }
                        val mtu = computeMtu(ctx, currentPolicy.protonSettings)
                        val cands = buildCandidates(target, servers, false, wireGuardSession, currentPolicy, mtu, ctx.packageName)
                        connectingServerTag = target.tag
                        activeServerTag = ""
                        VpnStateBus.updateActiveConfigTag("")
                        if (activeProtocol != ProtonProtocol.WIREGUARD) {
                            stopOpenVpnNativeSession(resetStopping = true)
                            tunnelUp = false
                            ProtonTunnelService.startWithCandidates(
                                ctx,
                                cands,
                                cands.first().location,
                                "Switching to ${cands.first().label}…",
                                reload = false,
                            )
                        } else {
                            ProtonTunnelService.startWithCandidates(
                                ctx,
                                cands,
                                cands.first().location,
                                "Switching to ${cands.first().label}…",
                                reload = true,
                            )
                        }
                        activeLocation = cands.first().location
                        VpnStateBus.updateLocation(cands.first().location)
                    } else {
                        val service = vpnServiceRef
                        if (service == null) {
                            throw IllegalStateException("Proton VPN service is no longer available; disconnect and reconnect")
                        }
                        val candidates = resolveOpenVpnCandidates(
                            target = target,
                            servers = servers,
                            selectedTag = clean,
                            protocolFilter = filter,
                            pSettings = currentPolicy.protonSettings,
                            session = session,
                        )
                        try {
                            connectProtonOpenVpn(
                                vpnService = service,
                                createBuilder = builderFactoryRef ?: { service.Builder() },
                                policy = currentPolicy,
                                candidates = candidates,
                                session = session,
                                preserveConnectedStateOnStop = true,
                            )
                        } catch (t: Throwable) {
                            VpnStateBus.setError(t.message ?: "Proton OpenVPN switch failed")
                            throw t
                        }
                    }
                }
            }
            pushServersToBus(isTesting = false)
        }
    }

    override fun selectedServerTag(): String = ProtonStore.getSelectedTag()

    override fun isRunning(): Boolean = tunnelUp

    override fun currentLocation(): String = activeLocation

    /**
     * IPv6-first extra remotes: the carrier black-holes Proton's v4 TCP endpoints while the
     * device's native IPv6 still reaches the internet. Raw addresses only — no DNS lookup,
     * no DoH, no middleman: the core (or the local split-relay) dials exactly what is
     * written here.
     */
    private fun enhanceOpenVpnRemotes(rawProfile: String, server: ProtonServer): String {
        // Imported profiles are the user's own file — never rewrite them.
        if (server.isCustomImported) return rawProfile
        var profile = rawProfile
        // Guarantee default routes on fetched templates too (see buildOpenVpnProfile).
        if (!Regex("(?m)^\\s*redirect-gateway\\b").containsMatchIn(profile)) {
            profile = "redirect-gateway def1\n" + profile
        }
        val v6 = server.entryIpv6.trim().removeSurrounding("[")
        if (v6.isNotBlank() && v6.contains(':')) {
            val remoteLine = Regex("(?m)^(\\s*remote\\s+)(\\S+)(\\s+\\d+.*)$")
            val existingV6 = remoteLine.findAll(profile).any { it.groupValues[2].contains(':') }
            if (!existingV6) {
                val v6Remotes = remoteLine.findAll(profile)
                    .filter { !it.groupValues[2].contains(':') }
                    .map { "remote [$v6] ${it.groupValues[3].trim()}" }
                    .distinct()
                    .joinToString("\n")
                val firstRemote = remoteLine.find(profile)
                if (v6Remotes.isNotBlank() && firstRemote != null) {
                    // IPv6-first: openvpn3 honours file order when remote-random is absent.
                    profile = profile.replaceRange(
                        firstRemote.range.first,
                        firstRemote.range.first,
                        "$v6Remotes\n",
                    )
                }
            }
        }
        return profile
    }

    /**
     * Direct-to-config loading: when the OpenVPN credentials and CA/tls-crypt blocks are
     * already synced into the session, the profile is built locally — no Proton API
     * round-trip, no intermediary at connect time. The API is only a fallback for sessions
     * that have not synced certificates yet (its response also fills the session for the
     * next connect).
     */
    private suspend fun loadOpenVpnProfile(
        server: ProtonServer,
        session: ProtonSession,
        policy: GlobalVpnPolicy,
        context: Context,
    ): String {
        if (server.isCustomImported) return server.customOvpnConf
        if (session.ovpnCaCertPem.isNotBlank() && session.hasOpenVpnCreds) {
            runCatching {
                val built = ProtonConfigBuilder.buildOpenVpnProfile(server, policy.protonSettings, session)
                ProtonConfigBuilder.prepareOfficialOpenVpnProfile(built, server.protocol)
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull()?.let { return it }
        }
        return ProtonApiClient.fetchOpenVpnProfile(server, session, context)
    }

    private fun resolveTargetServer(
        servers: List<ProtonServer>,
        selectedTag: String,
        pSettings: ProtonSettings,
        protocolFilter: String = ProtonStore.getSelectedProtocolFilter(),
        session: ProtonSession = ProtonStore.getSession(),
    ): ProtonServer? {
        if (servers.isEmpty()) return null
        val filter = normalizeProtonProbeFilter(protocolFilter)
        val isAuto = selectedTag.isBlank() || selectedTag == ProtonConfigBuilder.AUTO_TAG
        if (!isAuto) {
            val exact = servers.firstOrNull { it.tag == selectedTag }
            if (exact != null && isServerConfigUsable(exact, requireOpenVpnCredentials = false, session = session)) {
                return exact
            }
        }

        val anyCachedV6 = servers.any { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val protocolSet = selectProtonProbeTargets(servers, filter)
            .filter { isServerConfigUsable(it, requireOpenVpnCredentials = isAuto, session = session) }
        val constrained = protocolSet.filter { server ->
            server.isCustomImported || (
                (!pSettings.freeOnly || server.tier == 0) &&
                    (!pSettings.hideHighLoad || server.loadPercent <= 80) &&
                    (server.protocol != ProtonProtocol.WIREGUARD || !pSettings.ipv6Only || !anyCachedV6 || server.entryIpv6.isNotBlank())
                )
        }.ifEmpty { protocolSet }
        val preferredCountries = listOf("US", "DE", "CH", "SE", "NO", "PL", "RO", "NL", "JP")
        val ranked = rankProtonServersForAuto(
            servers = constrained,
            protocolFilter = filter,
            ipMode = pSettings.ipMode,
            lastWorkingTag = ProtonStore.getLastWorkingWgTag(),
            preferredCountries = preferredCountries,
        )
        val resolved = ranked.firstOrNull { it.isCustomImported } ?: ranked.firstOrNull()
        if (resolved == null &&
            (filter == ProtonProtocol.OPENVPN_UDP.key || filter == ProtonProtocol.OPENVPN_TCP.key) &&
            !session.hasOpenVpnCreds
        ) {
            // Surface the real blocker instead of the generic "no config" message: WireGuard
            // keeps working on this session while every OpenVPN candidate is dropped for the
            // missing account-scoped OpenVPN username/password.
            throw IllegalStateException(
                "Proton OpenVPN credentials are missing for this account — sign in again via the " +
                    "Proton account WebView so Aimobix can fetch the OpenVPN username/password, " +
                    "then retry the OpenVPN tab",
            )
        }
        return resolved
    }

    private fun resolveOpenVpnCandidates(
        target: ProtonServer,
        servers: List<ProtonServer>,
        selectedTag: String,
        protocolFilter: String,
        pSettings: ProtonSettings,
        session: ProtonSession,
    ): List<ProtonServer> {
        val isAuto = selectedTag.isBlank() || selectedTag == ProtonConfigBuilder.AUTO_TAG
        if (!isAuto) return listOf(target)

        val candidates = selectProtonProbeTargets(servers, protocolFilter)
            .filter { it.protocol != ProtonProtocol.WIREGUARD }
            .filter { isServerConfigUsable(it, requireOpenVpnCredentials = true, session = session) }
        val anyCachedV6 = servers.any { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val constrained = candidates.filter { server ->
            server.isCustomImported || (
                (!pSettings.freeOnly || server.tier == 0) &&
                    (!pSettings.hideHighLoad || server.loadPercent <= 80) &&
                    (!pSettings.ipv6Only || !anyCachedV6 || server.entryIpv6.isNotBlank())
                )
        }.ifEmpty { candidates }
        val ranked = rankProtonServersForAuto(
            servers = constrained,
            protocolFilter = protocolFilter,
            ipMode = pSettings.ipMode,
            lastWorkingTag = ProtonStore.getLastWorkingWgTag(),
            preferredCountries = listOf("US", "DE", "CH", "SE", "NO", "PL", "RO", "NL", "JP"),
        )
        return (listOf(target) + ranked).distinctBy { it.tag }.take(2)
    }

    private fun isServerConfigUsable(
        server: ProtonServer,
        requireOpenVpnCredentials: Boolean,
        session: ProtonSession,
    ): Boolean = when (server.protocol) {
        ProtonProtocol.WIREGUARD -> server.publicKey.isNotBlank() || server.customWgConf.isNotBlank()
        ProtonProtocol.OPENVPN_UDP, ProtonProtocol.OPENVPN_TCP -> {
            if (server.isCustomImported) {
                server.customOvpnConf.isNotBlank()
            } else {
                (server.entryIp.isNotBlank() || server.domain.isNotBlank()) &&
                    (!requireOpenVpnCredentials || session.hasOpenVpnCreds)
            }
        }
    }

    private fun pushServersToBus(isTesting: Boolean): List<ServerConfigItem> {
        val selected = ProtonStore.getSelectedTag()
        val singleBusy = VpnStateBus.testingServerTagsByMethod.value[ID].orEmpty()
        // The global testing flag is only an activity indicator; carry forward the
        // per-row filtered set rather than marking every protocol as under test.
        val testingTags = if (isTesting) {
            VpnStateBus.configsSnapshot(ID).filter { it.isTesting }.mapTo(mutableSetOf()) { it.tag }
        } else {
            emptySet()
        }
        val ps = liveProtonSettings()
        val all = ProtonStore.getServers()
        val anyV6 = all.any { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val filtered = all.filter { s ->
            s.isCustomImported || (
                (!ps.freeOnly || s.tier == 0) &&
                    (!ps.hideHighLoad || s.loadPercent <= 80) &&
                    (!ps.ipv6Only || !anyV6 || s.entryIpv6.isNotBlank())
                )
        }
        val items = filtered.map {
            it.toConfigItem(selected, it.tag in testingTags || it.tag in singleBusy)
        }
        VpnStateBus.updateServerConfigs(items, selected, methodId = ID)
        return items
    }

    private fun computeMtu(context: Context, pSettings: ProtonSettings): Int {
        if (pSettings.mtuOverride in SpeedConfigProfile.MIN_VALID_MTU..SpeedConfigProfile.MAX_VALID_MTU) {
            AppLog.info(LogCategory.PROTON, "Proton Manual MTU=${pSettings.mtuOverride}")
            return pSettings.mtuOverride
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        // activeNetwork may be the VPN itself during a reconnect or policy update.
        val activeNet = UnderlyingNetworkMonitor.bestPhysicalNetwork(context)
        val caps = activeNet?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val lp = activeNet?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
        val linkMtu = lp?.mtu?.takeIf { it in SpeedConfigProfile.MIN_VALID_MTU..9000 } ?: 1500
        val hasIpv6 = lp?.linkAddresses?.any {
            it.address is java.net.Inet6Address && !it.address.isLinkLocalAddress
        } ?: false
        val iface = lp?.interfaceName ?: "pending"
        // On IPv6-first cellular (464XLAT/CLAT), 1280 prevents TLS ServerHello blackholes after WG handshake!
        val mtu = if (isCellular && hasIpv6) {
            SpeedConfigProfile.MIN_VALID_MTU
        } else {
            SpeedConfigProfile.resolveAutoMtu(
                requestedMtu = 0,
                physicalLinkMtu = linkMtu,
                isCellular = isCellular,
                hasIpv6 = hasIpv6,
            )
        }
        AppLog.info(
            LogCategory.PROTON,
            "Proton Auto MTU=$mtu (linkMtu=$linkMtu cell=$isCellular v6=$hasIpv6 if=$iface)"
        )
        return mtu
    }

    companion object {
        const val ID = "proton"
    }
}
