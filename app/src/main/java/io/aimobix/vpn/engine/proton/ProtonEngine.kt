package io.aimobix.vpn.engine.proton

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
import io.aimobix.vpn.model.ProtonSettings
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
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.engine.core.VpnMethodEngine

/**
 * Second real connection method for Aimobix: **Proton VPN**.
 *
 * Complete end-to-end architecture matching the official Proton client & Lantern UX:
 *  - Runs WireGuard strictly inside `:proton` ([ProtonTunnelService]), zero Go signal collision.
 *  - Automatically verifies/registers an **Ed25519** certificate before connecting so Proton's
 *    servers accept the derived WireGuard X25519 keypair.
 *  - Builds ordered multi-port WireGuard candidates (`51820, 443, 4500, 1224, 500, 88`, plus up to
 *    2 distinct backup servers on Auto) and keeps the UI strictly in **Connecting…** until BOTH
 *    encrypted handshake (`totalRx > 0`) AND real HTTPS data flow (`generate_204`) succeed!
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
                    tunnelUp = false
                    activeLocation = ""
                    activeServerTag = ""
                    connectingServerTag = ""
                    activeServer = null
                    VpnStateBus.updateActiveConfigTag("")
                    val pending = pendingConnect
                    if (pending != null && !pending.isCompleted) {
                        pending.complete(Result.failure(IllegalStateException("Proton tunnel stopped")))
                    } else if (wasUp) {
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
            currentPolicy = policy
            ensureReceiver(ctx)
            ProtonStore.init(ctx)

            var session = ProtonStore.getSession()
            var servers = ProtonStore.getServers()
            val selectedTag = ProtonStore.getSelectedTag()

            // Upgrade path for pre-Stealth caches (`vc77` or earlier): auto-fetch `EntryIPv6` seamlessly!
            if (servers.isNotEmpty() && servers.none { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() } && session.isLoggedIn) {
                VpnStateBus.updateDetail("Fetching IPv6 Stealth endpoints…")
                val backfilled = runCatching { ProtonApiClient.ensureEntryIpv6Backfill(session, policy.protonSettings) }.getOrDefault(0)
                if (backfilled > 0) {
                    servers = ProtonStore.getServers()
                    pushServersToBus(isTesting = false)
                }
            }

            val target = resolveTargetServer(servers, selectedTag, policy.protonSettings)
                ?: throw IllegalStateException(
                    "No Proton config available — tap Sign In / Up on Home or import a .conf file"
                )

            // Guarantee a genuine Ed25519 certificate is registered BEFORE trying WireGuard handshake.
            if (!target.isCustomImported) {
                session = ProtonApiClient.ensureKeyPair(session, persist = true)
                if (!session.hasValidCert) {
                    VpnStateBus.updateDetail("Registering Proton WireGuard certificate…")
                    val (updated, err) = ProtonApiClient.registerCertificate(session, policy.protonSettings)
                    session = updated
                    if (!session.hasValidCert) {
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
        if (primary.isCustomImported && primary.customWgConf.isNotBlank()) {
            val label = primary.city.ifBlank { primary.name }
            val loc = "${SpeedConfigProfile.countryFlagEmoji(primary.countryCode)} $label".trim()
            val conf = ProtonConfigBuilder.buildWireGuardConf(primary, session, policy, mtu, selfPackage)
            return listOf(
                ProtonTunnelService.Candidate(
                    label = label,
                    location = loc,
                    port = primary.ports.firstOrNull() ?: 51820,
                    wgConf = conf,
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
                wgConf = conf,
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

        val preferredCountries = setOf("US", "DE", "CH", "SE", "NO", "PL", "RO", "NL", "JP")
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
        val rankedBackups = healthy
            .distinctBy { it.countryCode.ifBlank { it.entryIp } }
            .sortedWith(
                compareBy<ProtonServer>(
                    // Unified Auto Mode ranking: healthy pinged servers FIRST (lowest RTT -> highest),
                    // then untested, then failed — matching the exact sorted order shown in the sheet.
                    { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
                    { if (it.delayMs > 0 && it.consecutiveFailures == 0) it.delayMs else Int.MAX_VALUE },
                    { if (lastWorkingTag.isNotBlank() && it.tag == lastWorkingTag) 0 else 1 },
                    { if (it.entryIpv6.isNotBlank()) 0 else 1 },
                    { if (it.countryCode.uppercase() in preferredCountries) 0 else 1 },
                    { it.loadPercent },
                )
            )
            .take(if (isAuto) 9 else 7)
        for (srv in rankedBackups) {
            out.add(makeCandidate(srv))
        }
        return out
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            ProtonApiClient.cancelInFlightCalls()
            pendingConnect?.complete(Result.failure(IllegalStateException("Cancelled")))
            pendingConnect = null
            val wasUp = tunnelUp
            tunnelUp = false
            activeLocation = ""
            activeServerTag = ""
            connectingServerTag = ""
            activeServer = null
            VpnStateBus.updateActiveConfigTag("")
            appContext?.let { ctx ->
                ProtonTunnelService.stop(ctx)
                if (wasUp) delay(150L)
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
                AppLog.info(LogCategory.PROTON, "Testing $targetCount Proton configs [$filterKey] (multi-layer TLS+frag RTT)…")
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

    override suspend fun selectServerConfig(tag: String) {
        withContext(Dispatchers.IO) {
            val clean = tag.trim().ifBlank { ProtonConfigBuilder.AUTO_TAG }
            val chosen = ProtonStore.getServers().firstOrNull { it.tag == clean }
            ProtonStore.setSelectedTag(clean)
            VpnStateBus.setSelectedConfigTag(clean, ID)
            AppLog.info(
                LogCategory.PROTON,
                "Selected Proton config -> ${chosen?.name ?: clean} [${chosen?.protocol?.badge ?: "Auto"}]"
            )
            val ctx = appContext
            if (tunnelUp && ctx != null) {
                val target = resolveTargetServer(ProtonStore.getServers(), clean, currentPolicy.protonSettings)
                if (target != null) {
                    val mtu = computeMtu(ctx, currentPolicy.protonSettings)
                    val cands = buildCandidates(target, ProtonStore.getServers(), false, ProtonStore.getSession(), currentPolicy, mtu, ctx.packageName)
                    connectingServerTag = target.tag
                    activeServerTag = ""
                    VpnStateBus.updateActiveConfigTag("")
                    ProtonTunnelService.startWithCandidates(ctx, cands, cands.first().location, "Switching to ${cands.first().label}…", reload = true)
                    activeLocation = cands.first().location
                    VpnStateBus.updateLocation(cands.first().location)
                }
            }
            pushServersToBus(isTesting = false)
        }
    }

    override fun selectedServerTag(): String = ProtonStore.getSelectedTag()

    override fun isRunning(): Boolean = tunnelUp

    override fun currentLocation(): String = activeLocation

    private fun resolveTargetServer(servers: List<ProtonServer>, selectedTag: String, pSettings: ProtonSettings): ProtonServer? {
        if (servers.isEmpty()) return null
        if (selectedTag.isNotBlank() && selectedTag != ProtonConfigBuilder.AUTO_TAG) {
            val exact = servers.firstOrNull { it.tag == selectedTag }
            if (exact != null) {
                if (exact.publicKey.isNotBlank() || exact.customWgConf.isNotBlank()) return exact
                servers.firstOrNull {
                    it.countryCode.equals(exact.countryCode, ignoreCase = true) &&
                        it.protocol == ProtonProtocol.WIREGUARD &&
                        (it.publicKey.isNotBlank() || it.customWgConf.isNotBlank())
                }?.let { return it }
            }
        }
        val lastWorkingTag = ProtonStore.getLastWorkingWgTag()
        val anyCachedV6 = servers.any { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val wgUsable = servers.filter {
            it.protocol == ProtonProtocol.WIREGUARD &&
                (it.publicKey.isNotBlank() || it.customWgConf.isNotBlank()) &&
                (!pSettings.freeOnly || it.tier == 0 || it.isCustomImported) &&
                (!pSettings.hideHighLoad || it.loadPercent <= 80 || it.isCustomImported) &&
                (!pSettings.ipv6Only || !anyCachedV6 || it.entryIpv6.isNotBlank() || it.isCustomImported)
        }.ifEmpty {
            servers.filter { it.protocol == ProtonProtocol.WIREGUARD && (it.publicKey.isNotBlank() || it.customWgConf.isNotBlank()) }
        }
        val preferredCountries = listOf("US", "DE", "CH", "SE", "NO", "PL", "RO", "NL", "JP")
        return wgUsable.firstOrNull { it.isCustomImported }
            ?: wgUsable.sortedWith(
                compareBy<ProtonServer>(
                    // Unified Auto Mode ranking: healthy pinged servers FIRST (lowest RTT -> highest),
                    // then untested, then failed — matching the exact sorted list shown to the user.
                    { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
                    { if (it.delayMs > 0 && it.consecutiveFailures == 0) it.delayMs else Int.MAX_VALUE },
                    { if (lastWorkingTag.isNotBlank() && it.tag == lastWorkingTag) 0 else 1 },
                    { if (it.entryIpv6.isNotBlank()) 0 else 1 },
                    { val idx = preferredCountries.indexOf(it.countryCode.uppercase()); if (idx >= 0) idx else 99 },
                    { it.loadPercent },
                )
            ).firstOrNull()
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
        val activeNet = cm?.activeNetwork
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
