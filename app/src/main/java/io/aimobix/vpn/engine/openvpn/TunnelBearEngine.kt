package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

/**
 * OpenVPN (TunnelBear) connection method.
 *
 * Runs the official OpenVPN 3 C++ core through [OpenVpnNative] against a
 * self-contained TunnelBear profile, with credentials stored encrypted via
 * [io.aimobix.vpn.security.SecureVault]. The native core drives Android's
 * VpnService.Builder through [OpenVpnTunnelCallbackAdapter] (address/route/DNS
 * accumulation → single establish()).
 */
internal fun isOpenVpnCertificateFailure(name: String, info: String): Boolean =
    name.contains("CERT_VERIFY_FAIL", ignoreCase = true) ||
        info.contains("X509 - Certificate verification failed", ignoreCase = true)

internal fun isTunnelBearCertificateFailure(name: String, info: String): Boolean =
    isOpenVpnCertificateFailure(name, info)

internal fun formatOpenVpnFailure(providerLabel: String, name: String, info: String): String {
    if (isOpenVpnCertificateFailure(name, info)) {
        return "$providerLabel server certificate could not be verified. Check the device date/time and refresh the VPN profiles. " +
            "TLS validation is never bypassed for an expired or untrusted certificate."
    }
    return "OpenVPN: $name${if (info.isNotBlank()) " — $info" else ""}"
}

internal fun formatTunnelBearOpenVpnFailure(name: String, info: String): String {
    if (isOpenVpnCertificateFailure(name, info)) {
        return "TunnelBear server certificate could not be verified. Check the device date/time and refresh the VPN profiles. " +
            "TLS validation is never bypassed for an expired or untrusted certificate; this is not an account-password failure."
    }
    return formatOpenVpnFailure("TunnelBear", name, info)
}

internal fun tunnelBearConnectionCandidates(
    profiles: List<TunnelBearProfile>,
    preferredTag: String,
    latencyOrder: List<String>,
    maxCandidates: Int = 3,
): List<TunnelBearProfile> {
    if (maxCandidates <= 0) return emptyList()
    val byTag = profiles.associateBy { it.tag }
    return buildList {
        byTag[preferredTag]?.let(::add)
        latencyOrder.forEach { tag -> byTag[tag]?.let(::add) }
        profiles.forEach(::add)
    }.distinctBy { it.tag }.take(maxCandidates)
}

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
    private var lastCertificateVerifyFailure: Boolean = false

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

        // Do not block every Connect tap on TunnelBear's web-login pre-check: it can
        // spend 8–15 seconds on a Cloudflare challenge and an UNKNOWN response does
        // not validate OpenVPN credentials. Start the real tunnel immediately; the
        // OpenVPN core reports AUTH_FAILED explicitly if the account is rejected.
        VpnStateBus.updateDetail("Starting TunnelBear tunnel…")
        AppLog.info(LogCategory.VPN, "TunnelBear starting OpenVPN directly (web credential pre-check skipped)")

        val profiles = store.profiles().ifEmpty {
            // A parser/cache version bump invalidates profiles decoded by the old ZIP
            // flattener (which could pick a macOS resource fork instead of the CA).
            // Refresh here as well as in the sheet so a first Connect cannot reuse it.
            VpnStateBus.updateDetail("Refreshing TunnelBear VPN profiles…")
            val downloaded = try {
                TunnelBearApiClient.downloadConfigs()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                throw IllegalStateException(
                    "TunnelBear profiles are missing or outdated; refresh the configs and check your connection. ${t.message.orEmpty()}",
                    t,
                )
            }
            store.saveProfiles(downloaded)
            store.profiles()
        }
        if (profiles.isEmpty()) {
            throw IllegalStateException("TunnelBear config bundle contains no usable OpenVPN profiles.")
        }
        // Explicit selection wins; otherwise connect to the FASTEST real-pinged
        // endpoint. A certificate failure may be endpoint-specific, so we can retry
        // a couple of other profiles without weakening certificate validation.
        val storedTag = store.selectedTag()
        val latencyOrder = VpnStateBus.configsSnapshot(ID)
            .filter { it.delayMs > 0 && it.consecutiveFailures == 0 }
            .sortedBy { it.delayMs }
            .map { it.tag }
        val preferredTag = profiles.firstOrNull { it.tag == storedTag }?.tag
            ?: latencyOrder.firstOrNull { candidate -> profiles.any { it.tag == candidate } }
            ?: profiles.first().tag
        val pendingProfiles = tunnelBearConnectionCandidates(
            profiles = profiles,
            preferredTag = preferredTag,
            latencyOrder = latencyOrder,
            maxCandidates = MAX_CERT_PROFILE_ATTEMPTS,
        ).toMutableList()
        val attemptedProfiles = mutableSetOf<TunnelBearProfile>()
        var profileRefreshAttempted = false
        var attempts = 0
        var lastCertificateFailure: Exception? = null

        stopping = false
        while (pendingProfiles.isNotEmpty() && attempts < MAX_CERT_PROFILE_ATTEMPTS) {
            if (stopping) throw kotlinx.coroutines.CancellationException("TunnelBear start was cancelled")
            val profile = pendingProfiles.removeAt(0)
            if (!attemptedProfiles.add(profile)) continue
            attempts++

            val builder = createBuilder()
            val connected = CompletableDeferred<Unit>()
            sessionSignal = connected
            lastNativeCode = null
            lastCoreError = ""
            lastCertificateVerifyFailure = false
            lastLocation = profile.country
            established = false

            val callback = OpenVpnTunnelCallbackAdapter(
                builder = builder,
                vpnService = vpnService,
                policy = policy,
                context = ctx,
                providerLabel = "TunnelBear",
                sessionLabel = profile.country,
                authFailureMessage = "TunnelBear rejected the saved credentials. Check the account email and password.",
                onConnected = {
                    established = true
                    if (!connected.isCompleted) connected.complete(Unit)
                },
                onCoreError = { message, certificateFailure ->
                    lastCoreError = message
                    lastCertificateVerifyFailure = certificateFailure
                    if (!connected.isCompleted) {
                        connected.completeExceptionally(IllegalStateException(message))
                    }
                },
            )

            AppLog.info(
                LogCategory.VPN,
                "OpenVPN starting: country=${profile.country} (attempt $attempts/$MAX_CERT_PROFILE_ATTEMPTS)",
            )
            val attemptJob = engineScope.launch {
                val code = try {
                    val compressionMode = TunnelBearProfileParser.compressionModeForOpenVpn3(profile.content)
                    AppLog.info(LogCategory.VPN, "OpenVPN3 compression compatibility=${compressionMode.ifBlank { "default-off" }}")
                    OpenVpnNative.nativeRun(profile.content, email, password, callback, compressionMode)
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
                    // Established session died on its own (server drop / core exit): notify the
                    // service so it can probe the data path and reconnect this same OpenVPN engine.
                    val reason = lastCoreError.ifBlank { "OpenVPN session ended unexpectedly (code $code)" }
                    VpnStateBus.setError(reason)
                    io.aimobix.vpn.service.AimobixVpnService.requestTunnelRecovery(
                        ctx,
                        ID,
                        "OpenVPN session ended unexpectedly",
                    )
                }
            }
            runJob = attemptJob

            try {
                // Suspend until the core reports CONNECTED (or fails). The service's
                // overall start deadline still bounds the retry sequence.
                connected.await()
                store.selectTag(profile.tag)
                VpnStateBus.setSelectedConfigTag(profile.tag, ID)
                if (profile.tag != preferredTag) {
                    AppLog.warn(
                        LogCategory.VPN,
                        "TunnelBear certificate failed on the preferred location; connected securely via ${profile.country}",
                    )
                }
                AppLog.info(LogCategory.VPN, "OpenVPN connected → ${profile.country}")
                return
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!lastCertificateVerifyFailure) throw failure
                lastCertificateFailure = failure
                AppLog.warn(
                    LogCategory.VPN,
                    "TLS certificate verification failed for TunnelBear ${profile.country}; refusing this connection",
                )
                val profileAgeMs = (System.currentTimeMillis() - store.downloadedAtMs()).coerceAtLeast(0L)
                AppLog.warn(
                    LogCategory.VPN,
                    "TunnelBear TLS profile diagnostics (cacheAgeMs=$profileAgeMs): ${tunnelBearProfileTlsDiagnostics(profile)}",
                )

                runCatching { OpenVpnNative.nativeStop() }
                val nativeStopped = withTimeoutOrNull(4_000L) {
                    attemptJob.join()
                    true
                } ?: false
                if (!nativeStopped) {
                    attemptJob.cancel()
                    throw failure
                }
                if (stopping) throw kotlinx.coroutines.CancellationException("TunnelBear start was cancelled")

                if (!profileRefreshAttempted && attempts < MAX_CERT_PROFILE_ATTEMPTS) {
                    profileRefreshAttempted = true
                    VpnStateBus.updateDetail("TunnelBear certificate rejected; refreshing VPN profiles…")
                    try {
                        val refreshedProfiles = TunnelBearApiClient.downloadConfigs()
                        if (refreshedProfiles.isEmpty()) {
                            throw IllegalStateException("TunnelBear returned no usable profiles during certificate recovery")
                        }
                        store.saveProfiles(refreshedProfiles)
                        val normalizedProfiles = store.profiles()
                        if (normalizedProfiles.isEmpty()) {
                            throw IllegalStateException("TunnelBear refreshed profiles could not be loaded")
                        }
                        val refreshedCandidates = tunnelBearConnectionCandidates(
                            profiles = normalizedProfiles,
                            preferredTag = preferredTag,
                            latencyOrder = latencyOrder,
                            maxCandidates = MAX_CERT_PROFILE_ATTEMPTS,
                        )
                        val newCandidates = refreshedCandidates.filterNot {
                            it in attemptedProfiles || it in pendingProfiles
                        }
                        pendingProfiles.addAll(0, newCandidates)
                        AppLog.info(
                            LogCategory.VPN,
                            "Refreshed TunnelBear profile bundle after certificate failure (${refreshedProfiles.size} profiles; ${newCandidates.size} new retry candidates)",
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (refreshError: Exception) {
                        AppLog.warn(
                            LogCategory.VPN,
                            "TunnelBear profile refresh after certificate failure failed: ${refreshError.message}",
                        )
                    }
                }

                val nextProfile = pendingProfiles.firstOrNull()
                if (nextProfile != null && attempts < MAX_CERT_PROFILE_ATTEMPTS) {
                    AppLog.warn(
                        LogCategory.VPN,
                        "Trying another TunnelBear location after certificate failure: ${nextProfile.country} (TLS validation unchanged)",
                    )
                    VpnStateBus.updateDetail(
                        "TunnelBear certificate failed on ${profile.country}; trying ${nextProfile.country} with normal TLS validation…",
                    )
                }
            }
        }
        throw lastCertificateFailure ?: IllegalStateException("No usable TunnelBear location could be connected.")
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
        val previousByTag = VpnStateBus.configsSnapshot(ID).associateBy { it.tag }
        val items = profiles.map { profile -> toItem(profile, selected, previousByTag[profile.tag]) }
        // Publish the usable list immediately. New/unmeasured rows show a spinner while
        // each real endpoint probe is running; completed rows are published one-by-one.
        VpnStateBus.updateServerConfigs(
            items.map { it.copy(isTesting = true) },
            selected.ifBlank { null },
            methodId = ID,
        )
        AppLog.info(LogCategory.SERVER, "TunnelBear configs published: ${items.size}")
        val probed = probeRealPings(items, profiles.associate { it.tag to it.content }) { result ->
            VpnStateBus.updateServerConfig(ID, result)
        }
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
        val previousByTag = VpnStateBus.configsSnapshot(ID).associateBy { it.tag }
        val items = profiles.map { profile -> toItem(profile, selected, previousByTag[profile.tag]) }
        VpnStateBus.setTestingConfigs(true, ID)
        VpnStateBus.updateServerConfigs(
            items.map { it.copy(isTesting = true) },
            selected.ifBlank { null },
            methodId = ID,
        )
        try {
            val probed = probeRealPings(items, profiles.associate { it.tag to it.content }) { result ->
                VpnStateBus.updateServerConfig(ID, result)
            }
            VpnStateBus.updateServerConfigs(probed, selected.ifBlank { null }, methodId = ID)
        } finally {
            VpnStateBus.setTestingConfigs(false, ID)
        }
    }

    override suspend fun testSingleServerConfig(tag: String) {
        val ctx = appContext ?: io.aimobix.vpn.AimobixApp.appContextOrNull ?: return
        appContext = ctx
        val store = TunnelBearStore(ctx)
        val profile = store.profileFor(tag) ?: return
        val selected = store.selectedTag()
        val previousByTag = VpnStateBus.configsSnapshot(ID).associateBy { it.tag }
        val items = store.profiles().map { item -> toItem(item, selected, previousByTag[item.tag]) }
        VpnStateBus.setSingleServerTesting(tag, true, ID)
        try {
            val probedOne = probeItem(items.firstOrNull { it.tag == tag } ?: return, profile.content)
            val merged = items.map { if (it.tag == tag) probedOne else it }
            VpnStateBus.updateServerConfigs(merged, selected.ifBlank { null }, methodId = ID)
        } finally {
            VpnStateBus.setSingleServerTesting(tag, false, ID)
        }
    }

    private fun toItem(
        profile: TunnelBearProfile,
        selectedTag: String,
        previous: ServerConfigItem? = null,
    ): ServerConfigItem {
        val remote = parseRemote(profile.content)
        return ServerConfigItem(
            tag = profile.tag,
            type = "openvpn",
            country = profile.country,
            countryCode = profile.countryCode,
            city = "",
            serverHost = remote?.first ?: "",
            delayMs = previous?.delayMs ?: 0,
            consecutiveFailures = previous?.consecutiveFailures ?: 0,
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
        onResult: (ServerConfigItem) -> Unit,
    ): List<ServerConfigItem> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val gate = kotlinx.coroutines.sync.Semaphore(24)
        items.map { item ->
            async {
                gate.withPermit {
                    val result = probeItem(item, contentByTag[item.tag].orEmpty())
                    // Publish from the individual worker as soon as its endpoint finishes;
                    // the UI does not wait for the slowest server in this batch.
                    onResult(result)
                    result
                }
            }
        }.awaitAll()
    }

    private fun probeItem(item: ServerConfigItem, content: String): ServerConfigItem {
        val remote = parseRemote(content)
            ?: return item.copy(delayMs = 0, consecutiveFailures = 1, isTesting = false)
        val (host, port) = remote
        return try {
            val t0 = System.nanoTime()
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(host, port), 1_500)
            }
            val rttMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceIn(1, 1_500)
            item.copy(delayMs = rttMs, consecutiveFailures = 0, isTesting = false)
        } catch (_: Exception) {
            item.copy(delayMs = 0, consecutiveFailures = 1, isTesting = false)
        }
    }

    override suspend fun selectServerConfig(tag: String, protocolFilter: String?) {
        val ctx = appContext ?: io.aimobix.vpn.AimobixApp.appContextOrNull ?: return
        appContext = ctx
        TunnelBearStore(ctx).selectTag(tag)
        VpnStateBus.setSelectedConfigTag(tag, ID)
    }

    companion object {
        const val ID = "tunnelbear"
        private const val MAX_CERT_PROFILE_ATTEMPTS = 3
        private val REMOTE_LINE = Regex("""(?m)^\s*remote\s+(\S+)(?:\s+(\d+))?""")
    }
}

/**
 * Native-core → Android bridge for one OpenVPN session. Accumulates the
 * TunBuilder callbacks and applies them in a single [tunEstablish], honoring
 * the app's DNS settings (custom IPv4/IPv6 modes) with profile-pushed DNS as
 * the automatic fallback — plus split-tunnel exclusions from the policy.
 */
internal class OpenVpnTunnelCallbackAdapter(
    private val builder: VpnService.Builder,
    private val vpnService: VpnService,
    private val policy: GlobalVpnPolicy,
    private val context: Context,
    private val providerLabel: String,
    private val sessionLabel: String,
    private val authFailureMessage: String,
    private val onConnected: () -> Unit,
    private val onCoreError: (message: String, certificateFailure: Boolean) -> Unit,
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
        if (mtu in 576..9000) {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = cm?.activeNetwork
            val caps = network?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            val link = network?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
            val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
            val linkMtu = link?.mtu?.takeIf { it in SpeedConfigProfile.MIN_VALID_MTU..9000 } ?: 1500
            val hasIpv6 = link?.linkAddresses?.any {
                it.address is java.net.Inet6Address && !it.address.isLinkLocalAddress
            } ?: false
            val networkSafeMtu = SpeedConfigProfile.resolveAutoMtu(
                requestedMtu = mtu,
                physicalLinkMtu = linkMtu,
                isCellular = isCellular,
                hasIpv6 = hasIpv6,
            )
            state.mtu = minOf(mtu, networkSafeMtu).coerceIn(576, 9000)
            AppLog.info(
                LogCategory.MTU,
                "OpenVPN TUN MTU requested=$mtu effective=${state.mtu} cellular=$isCellular ipv6=$hasIpv6 link=$linkMtu",
            )
        }
        return true
    }

    override fun tunSetDns(servers: Array<String>, searchDomains: Array<String>): Boolean {
        state.dnsServers = servers.toList()
        state.searchDomains = searchDomains.toList()
        return true
    }

    override fun tunEstablish(): Int {
        return try {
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
        val event = name.uppercase(java.util.Locale.ROOT)
        val authRejected = event.contains("AUTH_FAILED") ||
            info.contains("AUTH_FAILED", ignoreCase = true) ||
            info.contains("authentication failed", ignoreCase = true)
        when {
            event == "CONNECTED" && !error -> {
                AppLog.info(LogCategory.VPN, "$providerLabel OpenVPN event CONNECTED ($sessionLabel)")
                VpnStateBus.updateDetail("$providerLabel connected; securing the tunnel…")
                onConnected()
            }
            authRejected -> {
                AppLog.warn(LogCategory.VPN, "OpenVPN authentication rejected by $providerLabel")
                VpnStateBus.updateDetail(authFailureMessage)
                onCoreError(authFailureMessage, false)
            }
            fatal -> {
                val technicalMessage = "OpenVPN: $name${if (info.isNotBlank()) " — $info" else ""}"
                val certificateFailure = isOpenVpnCertificateFailure(name, info)
                val message = formatOpenVpnFailure(providerLabel, name, info)
                AppLog.warn(LogCategory.VPN, technicalMessage)
                if (certificateFailure) {
                    AppLog.warn(LogCategory.VPN, "$providerLabel TLS validation remained enabled; refusing the untrusted server certificate")
                }
                VpnStateBus.updateDetail(message)
                onCoreError(message, certificateFailure)
            }
            error -> {
                AppLog.warn(LogCategory.VPN, "OpenVPN error event: $name $info")
            }
            else -> {
                val progress = when (event) {
                    "RESOLVE" -> "Resolving $providerLabel server…"
                    "WAIT", "CONNECTING", "RECONNECTING" -> "Connecting to $providerLabel server…"
                    "AUTH", "AUTH_PENDING" -> "Authenticating with $providerLabel…"
                    "GET_CONFIG", "ASSIGN_IP", "ADD_ROUTES" -> "Preparing $providerLabel tunnel…"
                    else -> ""
                }
                if (progress.isNotBlank()) VpnStateBus.updateDetail(progress)
                AppLog.info(LogCategory.VPN, "OpenVPN event: $name $info")
            }
        }
    }

    override fun onLog(line: String) {
        AppLog.info(LogCategory.VPN, "OVPN: $line")
    }
}
