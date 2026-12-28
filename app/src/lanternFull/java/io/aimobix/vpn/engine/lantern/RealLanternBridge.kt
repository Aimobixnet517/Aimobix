package io.aimobix.vpn.engine.lantern

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import go.Seq
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.engine.core.runAbandonable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import lantern.io.libbox.BridgeOptions
import lantern.io.libbox.BridgeSession
import lantern.io.libbox.ConnectionOwner
import lantern.io.libbox.InterfaceUpdateListener
import lantern.io.libbox.LocalDNSTransport
import lantern.io.libbox.NeighborUpdateListener
import lantern.io.libbox.NetworkInterfaceIterator
import lantern.io.libbox.Notification
import lantern.io.libbox.PlatformUser
import lantern.io.libbox.ShellSession
import lantern.io.libbox.StringIterator
import lantern.io.libbox.TunOptions
import lantern.io.libbox.WIFIState
import lantern.io.mobile.Mobile
import lantern.io.utils.FlutterEvent
import lantern.io.utils.FlutterEventEmitter
import lantern.io.utils.Opts
import lantern.io.utils.PlatformInterface
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import io.aimobix.vpn.engine.core.AdBlockRuleServer
import io.aimobix.vpn.engine.core.GlobalDnsResolver
import io.aimobix.vpn.engine.core.IranBypassProfile
import io.aimobix.vpn.engine.core.SpeedConfigProfile

/**
 * Production Lantern bridge engineered for Aimobix:
 *  - Hardened auto-reconnect across voice calls, weak signal, and carrier handovers (never drops
 *    recovery events during cooldown; queues deferred retries + exponential auto-reconnect!).
 *  - Full manual-only server refresh (`refreshServerConfigs(fetchRemote = true)` calls
 *    `Mobile.sendConfigRequest()` + `Mobile.getAvailableServers()` + `Mobile.runURLTests()`).
 *  - Shared `GlobalVpnPolicy` integration (Smart Routing, Split Tunnel app exclusions,
 *    Global DNS, Lantern native + DNS-layer multi-source AdBlock, Auto MTU).
 *  - Comprehensive live event logging into [AppLog].
 */
object LanternBridgeProvider {
    fun create(): LanternBridge = RealLanternBridge()
}

private class RealLanternBridge : LanternBridge {

    override val isBundled: Boolean = true

    private val nativeMutex = Mutex()
    private val setupMutex = Mutex()
    private val socketGuard = SocketGuard()
    private val bgScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val platformDelegate = MutablePlatformDelegate(socketGuard)

    @Volatile
    private var nativeReady: Boolean = false

    @Volatile
    private var loggingReady: Boolean = false

    @Volatile
    private var adapter: LanternPlatformAdapter? = null

    @Volatile
    private var watchdog: TunnelHealthWatchdog? = null

    @Volatile
    private var cachedLocation: String = ""

    @Volatile
    private var lastConfigNudgeMs: Long = 0L

    @Volatile
    private var permanentConfigError: String? = null

    @Volatile
    private var lastOptsSummary: String = ""

    @Volatile
    private var currentPolicy: GlobalVpnPolicy = GlobalVpnPolicy()

    @Volatile
    private var preferredServerTag: String = LanternServers.AUTO_TAG

    @Volatile
    private var activeVpnService: VpnService? = null

    @Volatile
    private var userWantsConnected: Boolean = false

    @Volatile
    private var recoveryJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var serverTestJob: Job? = null

    @Volatile
    private var lastNetworkResetMs: Long = 0L

    @Volatile
    private var lastTunnelRestartMs: Long = 0L

    @Volatile
    private var lastEventRefreshMs: Long = 0L

    @Volatile
    private var lastUrlTestMs: Long = 0L

    /** Last time a throughput-driven relay optimization ran (cooldown gate). */
    @Volatile
    private var lastSpeedOptAtMs: Long = 0L

    /** Last time the connect-time throughput probe ran (reconnect-flap gate). */
    @Volatile
    private var lastSpeedProbeAtMs: Long = 0L

    private val restartInFlight = AtomicBoolean(false)
    private val recoveryMutex = Mutex()
    private val startupProbeClient = OkHttpClient.Builder()
        .connectTimeout(3_500, TimeUnit.MILLISECONDS)
        .readTimeout(3_500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    /** Dedicated client for byte-throughput probes: generous per-read timeout, no retries. */
    private val throughputClient = OkHttpClient.Builder()
        .connectTimeout(5_000, TimeUnit.MILLISECONDS)
        .readTimeout(8_000, TimeUnit.MILLISECONDS)
        .writeTimeout(8_000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun resolveDataDir(context: Context): File {
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) context.dataDir else context.filesDir
        val dir = File(base, SpeedConfigProfile.DATA_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IllegalStateException("Cannot create dataDir: ${dir.absolutePath}")
        }
        return dir
    }

    private fun resolveLogDir(dataDir: File): File {
        val dir = File(dataDir, SpeedConfigProfile.LOGS_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw IllegalStateException("Cannot create logDir: ${dir.absolutePath}")
        }
        return dir
    }

    private suspend fun ensureNativeAndLogging(context: Context) {
        val appCtx = context.applicationContext
        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) appCtx.dataDir else appCtx.filesDir
        ConnectTrace.attachStorage(appCtx.filesDir, dataRoot)

        nativeMutex.withLock {
            if (!nativeReady) {
                val t0 = SystemClock.elapsedRealtime()
                ConnectTrace.record("loadLibrary(gojni)…")
                try {
                    System.loadLibrary("gojni")
                } catch (t: Throwable) {
                    throw IllegalStateException("Failed to load libgojni.so: ${describeChain(t)}", t)
                }
                ConnectTrace.record("loadLibrary(gojni) OK (${SystemClock.elapsedRealtime() - t0}ms)")

                val t1 = SystemClock.elapsedRealtime()
                ConnectTrace.record("go.Seq.setContext…")
                try {
                    Seq.setContext(appCtx)
                } catch (t: Throwable) {
                    throw IllegalStateException("Failed to initialize go.Seq: ${describeChain(t)}", t)
                }
                ConnectTrace.record("go.Seq.setContext OK (${SystemClock.elapsedRealtime() - t1}ms)")
                nativeReady = true
            }

            if (!loggingReady) {
                val dataDir = resolveDataDir(appCtx)
                val logDir = resolveLogDir(dataDir)
                // Cap bloated lantern.log (seen at 24 MB / 99k lines on device!) before Go opens it.
                AppLog.pruneOversizedLanternLogs(dataRoot)
                val level = if (BuildConfig.DEBUG) "debug" else ""
                val t2 = SystemClock.elapsedRealtime()
                ConnectTrace.record("Mobile.initLogging…")
                try {
                    Mobile.initLogging(dataDir.absolutePath, logDir.absolutePath, level)
                } catch (t: Throwable) {
                    throw IllegalStateException("Mobile.initLogging failed: ${describeChain(t)}", t)
                }
                ConnectTrace.record("Mobile.initLogging OK (${SystemClock.elapsedRealtime() - t2}ms)")
                loggingReady = true
            }
        }
    }

    private fun buildOpts(
        context: Context,
        platform: PlatformInterface,
    ): Opts {
        val dataDir = resolveDataDir(context)
        val logDir = resolveLogDir(dataDir)
        val logLevel = if (BuildConfig.DEBUG) "debug" else ""
        val deviceId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().ifBlank { "aimobix-device" }
        val localeObj = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.resources.configuration.locales[0] ?: Locale.getDefault()
        } else {
            @Suppress("DEPRECATION")
            context.resources.configuration.locale ?: Locale.getDefault()
        }
        val tzId = TimeZone.getDefault().id
        val engineLocale = SpeedConfigProfile.resolveEngineLocale(localeObj.language, localeObj.country, tzId)
        val engineVersion = SpeedConfigProfile.resolveEngineClientVersion(BuildConfig.LANTERN_CORE_VERSION)
        return Opts().apply {
            this.dataDir = dataDir.absolutePath
            this.logDir = logDir.absolutePath
            this.logLevel = logLevel
            this.deviceid = deviceId
            this.appVersion = engineVersion
            this.locale = engineLocale
            this.timeZone = tzId
            this.env = "prod"
            this.platform = platform
        }
    }

    private fun ensureRadianceReady(
        context: Context,
        onStatus: ((String) -> Unit)?,
        onLocation: ((String) -> Unit)?,
    ) {
        platformDelegate.setContext(context.applicationContext)
        val alreadyReady = runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)
        ConnectTrace.record("Mobile.isRadianceConnected() -> $alreadyReady")
        if (alreadyReady) return

        preSeedSplitTunnelFile(context)
        val prefs = context.applicationContext.getSharedPreferences("aimobix_prefs_v1", Context.MODE_PRIVATE)
        val adsInitiallyOn = currentPolicy.blockAds || prefs.getBoolean("block_ads", false)
        ensureAdBlockRuleServer(resolveDataDir(context), adsInitiallyOn)

        val optsForIpc = buildOpts(context, platformDelegate)
        lastOptsSummary = "ver=${optsForIpc.appVersion} loc=${optsForIpc.locale} tz=${optsForIpc.timeZone}"
        ConnectTrace.record("opts $lastOptsSummary env=${optsForIpc.env}")
        onStatus?.invoke("Starting IPC server…")
        val tIpc = SystemClock.elapsedRealtime()
        ConnectTrace.record("Mobile.startIPCServer…")
        Mobile.startIPCServer(platformDelegate, optsForIpc)
        ConnectTrace.record("Mobile.startIPCServer OK (${SystemClock.elapsedRealtime() - tIpc}ms)")

        onStatus?.invoke("Initializing Radiance…")
        val tRad = SystemClock.elapsedRealtime()
        ConnectTrace.record("Mobile.setupRadiance…")
        val dataRootDir = resolveDataDir(context)
        Mobile.setupRadiance(
            buildOpts(context, platformDelegate),
            object : FlutterEventEmitter {
                override fun sendEvent(event: FlutterEvent?) {
                    val type = event?.type.orEmpty()
                    val msg = event?.message.orEmpty().take(180)
                    if (type.isNotBlank() &&
                        type != "peer-connection" &&
                        type != "data-cap-event" &&
                        type != "unbounded-snapshot" &&
                        type != "peer-snapshot" &&
                        type != "server-location"
                    ) {
                        AppLog.info(
                            if (type.contains("err", ignoreCase = true) || type.contains("fail", ignoreCase = true)) {
                                LogCategory.CORE
                            } else {
                                LogCategory.VPN
                            },
                            "Lantern event: $type${if (msg.isNotBlank()) " ($msg)" else ""}"
                        )
                    }
                    when (type) {
                        "vpn-connected", "server-changed", "server-location" -> {
                            val rawLoc = if (type == "server-location" && msg.isNotBlank()) {
                                event?.message
                            } else {
                                runCatching { Mobile.getAutoLocation() }.getOrNull()
                            }
                            val formatted = LanternServers.formatLocationText(rawLoc)
                            if (formatted.isNotBlank() && formatted != cachedLocation) {
                                cachedLocation = formatted
                                onLocation?.invoke(formatted)
                                VpnStateBus.updateLocation(formatted)
                            }
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastEventRefreshMs >= 3_000L) {
                                lastEventRefreshMs = now
                                bgScope.launch { refreshServerConfigs(fetchRemote = false) }
                            }
                        }
                        "vpn-disconnected" -> {
                            val svc = activeVpnService
                            if (userWantsConnected && svc != null) {
                                AppLog.warn(LogCategory.VPN, "Unexpected vpn-disconnected event; scheduling auto-reconnect")
                                scheduleAutoReconnect(svc, "core emitted vpn-disconnected")
                            }
                        }
                        "config" -> {
                            // Keep our local sing-box ad_block rule-set injected whenever Lantern refreshes config.json!
                            bgScope.launch {
                                runCatching {
                                    ensureAdBlockRuleServer(dataRootDir, currentPolicy.blockAds)
                                }
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEventRefreshMs >= 3_000L) {
                                    lastEventRefreshMs = now
                                    refreshServerConfigs(fetchRemote = false)
                                }
                            }
                        }
                    }
                }
            },
        )
        runCatching { Mobile.setSmartRoutingEnabled(false) }
        runCatching { Mobile.setBlockAdsEnabled(currentPolicy.blockAds) }
        ConnectTrace.record("Mobile.setupRadiance OK (${SystemClock.elapsedRealtime() - tRad}ms)")
    }

    private fun serverCount(): Int {
        if (!nativeReady) return 0
        val raw = runCatching { Mobile.getAvailableServers() }.getOrNull().orEmpty().trim()
        if (raw.isEmpty() || raw == "[]" || raw == "null" || raw == "{}") return 0
        val tagMatches = Regex("\"tag\"\\s*:").findAll(raw).count()
        return if (tagMatches > 0) tagMatches else 1
    }

    private fun serverTypeSummary(): String {
        if (!nativeReady) return ""
        val raw = runCatching { Mobile.getAvailableServers() }.getOrNull().orEmpty().trim()
        if (raw.isEmpty() || raw == "[]" || raw == "null" || raw == "{}") return "none"
        val counts = linkedMapOf<String, Int>()
        Regex("\"(?:type|protocol)\"\\s*:\\s*\"([a-zA-Z0-9_-]+)\"").findAll(raw).forEach { m ->
            val key = m.groupValues[1].lowercase(Locale.US)
            counts[key] = (counts[key] ?: 0) + 1
        }
        return if (counts.isEmpty()) "unknown" else counts.entries.joinToString(",") { "${it.key}=${it.value}" }
    }

    private fun hasCachedConfigFile(context: Context): Boolean {
        val cfg = File(resolveDataDir(context), "config.json")
        return cfg.exists() && cfg.length() > 16L
    }

    private fun hasUsableConfig(context: Context): Boolean =
        hasCachedConfigFile(context) || serverCount() > 0

    private fun nudgeConfigFetchAsync(reason: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastConfigNudgeMs < CONFIG_NUDGE_COOLDOWN_MS) return
        lastConfigNudgeMs = now
        ConnectTrace.record("Triggering SendConfigRequest ($reason)")
        bgScope.launch {
            runCatching {
                if (nativeReady && Mobile.isRadianceConnected()) {
                    Mobile.sendConfigRequest()
                    permanentConfigError = null
                    AppLog.info(LogCategory.SERVER, "SendConfigRequest finished ($reason)")
                    refreshServerConfigs(fetchRemote = false)
                }
            }.onFailure { t ->
                val msg = describeChain(t)
                AppLog.warn(LogCategory.SERVER, "SendConfigRequest err: $msg")
                if (msg.contains("bad client factors", ignoreCase = true) ||
                    msg.contains("status code: 400", ignoreCase = true) ||
                    msg.contains("too old", ignoreCase = true)
                ) {
                    permanentConfigError = msg
                }
            }
        }
    }

    private suspend fun awaitInitialConfig(
        context: Context,
        onStatus: (String) -> Unit,
    ) {
        permanentConfigError = null
        if (hasUsableConfig(context)) {
            ConnectTrace.record("Config ready (cached=${hasCachedConfigFile(context)}, servers=${serverCount()})")
            return
        }

        ConnectTrace.record("No cached config.json yet; waiting for Lantern bootstrap…")
        onStatus("Fetching server list (first run)…")
        nudgeConfigFetchAsync("cold start")

        val startMs = SystemClock.elapsedRealtime()
        val deadlineMs = startMs + SpeedConfigProfile.CONFIG_WAIT_TIMEOUT_MS
        var lastLogBeat = 0L
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            currentCoroutineContext().ensureActive()
            if (hasUsableConfig(context)) {
                val waited = SystemClock.elapsedRealtime() - startMs
                ConnectTrace.record("Config arrived after ${waited}ms (servers=${serverCount()})")
                return
            }
            permanentConfigError?.let { fatal ->
                ConnectTrace.refreshErrorDiagnostics()
                throw IllegalStateException(fatal)
            }
            val elapsed = SystemClock.elapsedRealtime() - startMs
            if (elapsed - lastLogBeat >= 8_000L) {
                lastLogBeat = elapsed
                val s = elapsed / 1000L
                ConnectTrace.record("Still waiting for config (${s}s)…")
                onStatus("Fetching server list (${s}s)…")
                if (s >= 20L) {
                    nudgeConfigFetchAsync("retry @${s}s")
                }
            }
            delay(SpeedConfigProfile.CONFIG_POLL_INTERVAL_MS)
        }

        val diag = ConnectTrace.refreshErrorDiagnostics()
        ConnectTrace.record("Config did not arrive in ${SpeedConfigProfile.CONFIG_WAIT_TIMEOUT_MS / 1000}s")
        if (diag.isNotBlank()) {
            Log.w(TAG, "Bootstrap log highlights:\n$diag")
        }
        throw IllegalStateException(
            "no config to connect with: timed out waiting for Lantern server list (${SpeedConfigProfile.CONFIG_WAIT_TIMEOUT_MS / 1000}s)"
        )
    }

    override suspend fun warmUp(context: Context) {
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            ConnectTrace.record("warmUp started")
            runCatching {
                ensureNativeAndLogging(appCtx)
                DefaultNetworkMonitor.start(appCtx)
                setupMutex.withLock {
                    ensureRadianceReady(appCtx, onStatus = null, onLocation = null)
                }
                val cached = hasCachedConfigFile(appCtx)
                val count = serverCount()
                val summary = "radiance=ready $lastOptsSummary cached=$cached servers=$count".trim()
                ConnectTrace.setWarmUpSummary(summary)
                ConnectTrace.record("warmUp complete ($summary)")
                if (!cached && count == 0) {
                    nudgeConfigFetchAsync("warmUp")
                } else {
                    refreshServerConfigs(fetchRemote = false)
                    // Pre-warm Lantern URL latency measurements before the user even taps Connect
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUrlTestMs >= 15_000L) {
                        lastUrlTestMs = now
                        bgScope.launch {
                            runCatching { Mobile.runURLTests() }
                        }
                    }
                }
            }.onFailure { t ->
                val msg = describeChain(t)
                Log.w(TAG, "Warm-up deferred: $msg")
                ConnectTrace.setWarmUpSummary("deferred: $msg")
                ConnectTrace.record("warmUp deferred: $msg")
            }
        }
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            currentPolicy = policy
            GlobalDnsResolver.updateConfig(policy.dnsConfig)
            userWantsConnected = true
            reconnectJob?.cancel()
            reconnectJob = null

            ConnectTrace.record("bridge.start waiting for setupMutex")
            setupMutex.withLock {
                onStatus("Loading Lantern core…")
                ensureNativeAndLogging(vpnService)

                activeVpnService = vpnService
                DefaultNetworkMonitor.setRecoveryArmed(false)
                DefaultNetworkMonitor.start(
                    context = vpnService,
                    onUnderlyingNetwork = { network ->
                        runCatching {
                            vpnService.setUnderlyingNetworks(
                                if (network != null) arrayOf(network) else null
                            )
                        }
                    },
                    onRecovery = { reason ->
                        scheduleNetworkRecovery(vpnService, reason)
                    },
                )
                val physNet = DefaultNetworkMonitor.physicalNetwork()
                val dns = runCatching { DefaultNetworkMonitor.physicalDnsServers(vpnService) }
                    .getOrDefault(emptyList())
                val boundIf = DefaultNetworkMonitor.boundInterfaceSummary.ifBlank { "pending" }
                val link = DefaultNetworkMonitor.inspectPhysicalLink(vpnService)
                ConnectTrace.record("netMonitor phys=${physNet != null} if=$boundIf linkMtu=${link.mtu} cell=${link.isCellular} dns=${dns.joinToString(",")}")

                val liveAdapter = LanternPlatformAdapter(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    socketGuard = socketGuard,
                    getPolicy = { currentPolicy },
                    onRestartRequested = {
                        if (!restartInFlight.compareAndSet(false, true)) {
                            ConnectTrace.record("platform.restartService() skipped (already running)")
                            return@LanternPlatformAdapter
                        }
                        try {
                            ConnectTrace.record("platform.restartService()")
                            if (Mobile.isRadianceConnected()) {
                                val restarted = runCatching { Mobile.restartVPN() }.isSuccess
                                if (!restarted) {
                                    runCatching { Mobile.stopVPN() }
                                    Mobile.startVPN()
                                }
                            } else {
                                Mobile.startVPN()
                            }
                            val ok = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                            if (!ok) {
                                throw IllegalStateException("restartService completed without active tunnel")
                            }
                            DefaultNetworkMonitor.forceRepublishCurrentInterface()
                        } catch (t: Throwable) {
                            Log.e(TAG, "restartService failed", t)
                            ConnectTrace.record("restartService failed: ${describeChain(t)}")
                            throw t
                        } finally {
                            restartInFlight.set(false)
                        }
                    },
                    onClosedByCore = {
                        ConnectTrace.record("platform.postServiceClose()")
                        DefaultNetworkMonitor.setRecoveryArmed(false)
                        if (userWantsConnected && activeVpnService === vpnService) {
                            scheduleAutoReconnect(vpnService, "postServiceClose")
                        } else {
                            watchdog?.stop()
                        }
                    },
                )
                adapter = liveAdapter
                platformDelegate.attach(liveAdapter)

                onStatus("Connecting to Radiance…")
                ensureRadianceReady(vpnService, onStatus, onLocation)

                awaitInitialConfig(vpnService, onStatus)
                val types = serverTypeSummary()
                if (types.isNotBlank()) {
                    ConnectTrace.record("Server types: $types")
                }

                if (consumeUpgradeResetIfNeeded(vpnService)) {
                    onStatus("Resetting stale state…")
                    ConnectTrace.record("Upgrade reset: stopVPN + settle")
                    // Only a running tunnel needs stopping; calling stopVPN otherwise can hang the core.
                    if (runCatching { Mobile.isVPNConnected() }.getOrDefault(false)) {
                        runAbandonable(4_000L) { runCatching { Mobile.stopVPN() } }
                    }
                    delay(SpeedConfigProfile.UPGRADE_SETTLE_MS)
                }

                // Keep remote GitHub smart_routing OFF (blocked in Iran -> stalls); apply offline
                // Iran domain bypass + REAL sing-box local AdBlock rule-set via AdBlockRuleServer!
                val dataDirForRules = resolveDataDir(vpnService)
                ensureAdBlockRuleServer(dataDirForRules, policy.blockAds)
                runCatching { Mobile.setSmartRoutingEnabled(false) }
                Mobile.setBlockAdsEnabled(policy.blockAds)
                applyIranBypassRules(policy.smartRouting)

                onStatus("Establishing tunnel…")
                val targetTag = preferredServerTag.ifBlank { LanternServers.AUTO_TAG }
                val tVpn = SystemClock.elapsedRealtime()
                if (targetTag != LanternServers.AUTO_TAG) {
                    ConnectTrace.record("Mobile.connectToServer($targetTag)…")
                    val pinnedResult = runCatching { Mobile.connectToServer(targetTag) }
                    if (pinnedResult.isFailure) {
                        AppLog.warn(
                            LogCategory.SERVER,
                            "Pinned server $targetTag failed (${describeChain(pinnedResult.exceptionOrNull()!!)}); falling back to auto"
                        )
                        preferredServerTag = LanternServers.AUTO_TAG
                        VpnStateBus.setSelectedConfigTag(LanternServers.AUTO_TAG, LanternEngine.ID)
                        Mobile.startVPN()
                    }
                    ConnectTrace.record("Tunnel dial returned (${SystemClock.elapsedRealtime() - tVpn}ms)")
                } else {
                    ConnectTrace.record("Mobile.startVPN()…")
                    Mobile.startVPN()
                    ConnectTrace.record("Mobile.startVPN() returned (${SystemClock.elapsedRealtime() - tVpn}ms)")
                }

                currentCoroutineContext().ensureActive()
                onStatus("Verifying tunnel…")
                var connected = false
                for (attempt in 0 until CONNECTED_POLL_ATTEMPTS) {
                    currentCoroutineContext().ensureActive()
                    connected = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                    if (connected) break
                    if (attempt < CONNECTED_POLL_ATTEMPTS - 1) {
                        delay(CONNECTED_POLL_INTERVAL_MS)
                    }
                }
                ConnectTrace.record("Mobile.isVPNConnected() -> $connected")
                if (!connected) {
                    throw IllegalStateException("Lantern core returned without an active VPN tunnel")
                }

                runCatching { Mobile.getAutoLocation() }
                    .getOrNull()
                    ?.let { LanternServers.formatLocationText(it) }
                    ?.takeIf { it.isNotBlank() }
                    ?.let { loc ->
                        cachedLocation = loc
                        onLocation(loc)
                        ConnectTrace.record("Location: $loc")
                    }

                currentCoroutineContext().ensureActive()
                DefaultNetworkMonitor.setRecoveryArmed(true)
                // Bind sing-box immediately to the live physical interface on Connect #1
                // (prevents stale interface routing that previously required disconnect + reconnect!)
                DefaultNetworkMonitor.forceRepublishCurrentInterface()
                bgScope.launch {
                    // Do not switch relays on a single slow startup probe: doing so
                    // interrupts fresh connections and can cause repeated flapping.
                    refreshServerConfigs(fetchRemote = false)
                }
                startWatchdog(vpnService, onStatus)
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            userWantsConnected = false
            ConnectTrace.record("bridge.stop()")
            DefaultNetworkMonitor.setRecoveryArmed(false)
            recoveryJob?.cancel()
            recoveryJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            serverTestJob?.cancel()
            serverTestJob = null
            VpnStateBus.setTestingConfigs(false, LanternEngine.ID)
            watchdog?.stop()
            watchdog = null
            ConnectTrace.record("Lantern stop: closing TUN")
            val hadVpn = activeVpnService != null || adapter != null
            adapter?.closeTun()
            platformDelegate.detach()
            socketGuard.clear()
            val wasRunningNative = nativeReady && hadVpn
            // Cleared before the native call: it can hang, and a late return must not undo a new session.
            DefaultNetworkMonitor.stop()
            activeVpnService = null
            adapter = null
            cachedLocation = ""
            // Warm-up alone does not create a VPN. Calling into Lantern while setup
            // is still starting can block indefinitely and stall a method switch.
            if (wasRunningNative) {
                ConnectTrace.record("Lantern stop: calling native stopVPN")
                runCatching { Mobile.stopVPN() }
                    .onFailure { t ->
                        Log.w(TAG, "Mobile.stopVPN failed", t)
                        ConnectTrace.record("Mobile.stopVPN warn: ${describeChain(t)}")
                    }
            }
            ConnectTrace.record("Lantern stop: native teardown returned")
        }
    }

    override suspend fun refreshConfig() {
        withContext(Dispatchers.IO) {
            if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching { Mobile.sendConfigRequest() }
                    .onSuccess { AppLog.info(LogCategory.SERVER, "Manual SendConfigRequest succeeded") }
                    .onFailure { t -> AppLog.warn(LogCategory.SERVER, "SendConfigRequest failed: ${describeChain(t)}") }
            }
        }
    }

    @Synchronized
    private fun ensureAdBlockRuleServer(dataDir: File, blockAdsEnabled: Boolean) {
        val locator = File(dataDir, "aimobix-adblock-url")
        if (blockAdsEnabled) {
            AdBlockRuleServer.start { AdBlockRepository.readRuleSetBytes() }
            val url = "${AdBlockRuleServer.rulesetUrl()}?v=${AdBlockRepository.ruleSetVersion()}"
            val tmp = File(dataDir, "aimobix-adblock-url.tmp")
            tmp.writeText(url, Charsets.UTF_8)
            check(tmp.renameTo(locator)) { "Could not install local ad-block rule locator" }
        } else if (locator.exists()) {
            check(locator.delete()) { "Could not remove local ad-block rule locator" }
        }
        // Remove the old disk-only injection. Radiance may already have loaded
        // the config into memory; the pinned patch reads the locator at restart.
        AdBlockRuleServer.injectIntoLanternConfig(File(dataDir, "config.json"), false)
    }

    override suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean) {
        withContext(Dispatchers.IO) {
            val prev = currentPolicy
            currentPolicy = policy
            GlobalDnsResolver.updateConfig(policy.dnsConfig)

            val svc = activeVpnService
            if (svc != null) {
                ensureAdBlockRuleServer(resolveDataDir(svc), policy.blockAds)
            }

            if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching {
                    runCatching { Mobile.setSmartRoutingEnabled(false) }
                    if (prev.blockAds != policy.blockAds) {
                        Mobile.setBlockAdsEnabled(policy.blockAds)
                        AppLog.info(LogCategory.ADBLOCK, "Lantern core BlockAds + sing-box ruleset -> ${policy.blockAds}")
                    } else if (policy.blockAds && !restartIfNeeded) {
                        // Reload the versioned ruleset with one controlled restart.
                        // Two sequential toggle operations would restart twice.
                        if (runCatching { Mobile.isVPNConnected() }.getOrDefault(false)) {
                            Mobile.restartVPN()
                            AppLog.info(LogCategory.ADBLOCK, "Lantern restarted to reload the updated rule set")
                        }
                    }
                    if (prev.smartRouting != policy.smartRouting) {
                        applyIranBypassRules(policy.smartRouting)
                    }
                    val tunnelUp = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                    if (tunnelUp && restartIfNeeded) {
                        GlobalDnsResolver.clearCache()
                        AppLog.info(LogCategory.VPN, "Rebuilding tunnel to apply updated policy")
                        Mobile.restartVPN()
                    }
                }.onFailure { t ->
                    AppLog.warn(LogCategory.VPN, "applyPolicy err: ${describeChain(t)}")
                }
            }
        }
    }

    private fun preSeedSplitTunnelFile(context: Context) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences("aimobix_prefs_v1", Context.MODE_PRIVATE)
            val smartOn = prefs.getBoolean("smart_routing", true)
            val file = File(resolveDataDir(context), "split-tunnel.json")
            val existing = if (file.exists()) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null
            if (!IranBypassProfile.hasAllCanonicalSuffixes(existing)) {
                val json = IranBypassProfile.buildSplitTunnelJson(enabled = smartOn)
                val tmp = File(file.parentFile, "split-tunnel.json.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(json, Charsets.UTF_8)
                    tmp.delete()
                }
                ConnectTrace.record("Pre-seeded split-tunnel.json (${json.length}B enabled=$smartOn)")
            }
        }.onFailure { t ->
            ConnectTrace.record("preSeed split-tunnel warn: ${describeChain(t)}")
        }
    }

    private fun applyIranBypassRules(enabled: Boolean) {
        if (!nativeReady || !runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) return
        var added = 0
        var failed = 0
        runCatching {
            if (enabled) {
                runCatching { Mobile.switchSplitTunnelPolicy("exclude") }
                val existing = runCatching { Mobile.getSplitTunnelItems("domainSuffix") }.getOrNull()
                val missing = IranBypassProfile.missingSuffixes(existing)
                for (suffix in missing) {
                    runCatching {
                        Mobile.addSplitTunnelItem("domainSuffix", suffix)
                        added++
                    }.onFailure {
                        failed++
                    }
                }
            }
            Mobile.setSplitTunnelingEnabled(enabled)
            val splitOn = runCatching { Mobile.isSplitTunnelingEnabled() }.getOrDefault(false)
            val coreSmart = runCatching { Mobile.isSmartRoutingEnabled() }.getOrDefault(false)
            ConnectTrace.record(
                "IranBypass(on=$enabled split=$splitOn coreSmart=$coreSmart added=$added fail=$failed total=${IranBypassProfile.DOMAIN_SUFFIXES.size})"
            )
        }.onFailure { t ->
            ConnectTrace.record("IranBypass err: ${describeChain(t)}")
        }
    }

    override suspend fun refreshServerConfigs(fetchRemote: Boolean): List<ServerConfigItem> = withContext(Dispatchers.IO) {
        if (!nativeReady || !runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
            return@withContext emptyList()
        }
        if (fetchRemote) {
            VpnStateBus.setTestingConfigs(true, LanternEngine.ID)
            AppLog.info(LogCategory.SERVER, "Manual Lantern config refresh requested…")
            runCatching { Mobile.sendConfigRequest() }
                .onFailure { t ->
                    AppLog.warn(LogCategory.SERVER, "Manual SendConfigRequest warn: ${describeChain(t)}")
                }
            delay(800L)
        }
        val raw = runCatching { Mobile.getAvailableServers() }.getOrNull().orEmpty()
        val liveSelected = runCatching { Mobile.getSelectedServer() }.getOrNull().orEmpty().trim()
        val activeSelected = when {
            preferredServerTag != LanternServers.AUTO_TAG && liveSelected.isNotBlank() -> liveSelected
            preferredServerTag != LanternServers.AUTO_TAG -> preferredServerTag
            else -> LanternServers.AUTO_TAG
        }
        val parsed = LanternServers.parseServersJson(
            rawJson = raw,
            selectedTag = activeSelected,
            isTesting = VpnStateBus.testingConfigsByMethod.value[LanternEngine.ID] == true,
        )
        VpnStateBus.updateServerConfigs(parsed, activeSelected, methodId = LanternEngine.ID)
        if (fetchRemote) {
            val locations = LanternServers.groupByLocation(parsed).size
            AppLog.info(LogCategory.SERVER, "Loaded $locations location(s), ${parsed.size} total server(s) from Lantern")
            // Also trigger URL tests right after manual update so latencies populate cleanly.
            runCatching { testServerConfigs() }
        }
        parsed
    }

    override suspend fun testServerConfigs() {
        withContext(Dispatchers.IO) {
            if (!nativeReady || !runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                return@withContext
            }
            serverTestJob?.cancel()
            serverTestJob = bgScope.launch {
                try {
                    VpnStateBus.setTestingConfigs(true, LanternEngine.ID)
                    refreshServerConfigs(fetchRemote = false)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUrlTestMs >= 10_000L) {
                        lastUrlTestMs = now
                        AppLog.info(LogCategory.SERVER, "Running Lantern URL tests…")
                        runCatching { Mobile.runURLTests() }
                            .onFailure { t ->
                                val msg = describeChain(t)
                                if (!msg.contains("already running", ignoreCase = true)) {
                                    AppLog.warn(LogCategory.SERVER, "runURLTests warn: $msg")
                                }
                            }
                    } else {
                        AppLog.info(LogCategory.SERVER, "URL test already in progress; polling latest latencies")
                    }
                    repeat(SERVER_TEST_POLL_COUNT) {
                        delay(SERVER_TEST_POLL_INTERVAL_MS)
                        refreshServerConfigs(fetchRemote = false)
                    }
                    val snap = VpnStateBus.configsSnapshot(LanternEngine.ID)
                    val online = snap.count { it.delayMs > 0 && it.consecutiveFailures == 0 }
                    val best = snap.filter { it.delayMs > 0 && it.consecutiveFailures == 0 }.minByOrNull { it.delayMs }
                    AppLog.info(
                        LogCategory.SPEED,
                        "Server test finished: $online/${snap.size} reachable${if (best != null) " best=${best.city.ifBlank { best.tag }} ${best.delayMs}ms" else ""}"
                    )
                } finally {
                    VpnStateBus.setTestingConfigs(false, LanternEngine.ID)
                    refreshServerConfigs(fetchRemote = false)
                }
            }
        }
    }

    override suspend fun selectServerConfig(tag: String) {
        withContext(Dispatchers.IO) {
            val clean = tag.trim().ifBlank { LanternServers.AUTO_TAG }
            preferredServerTag = clean
            VpnStateBus.setSelectedConfigTag(clean, LanternEngine.ID)
            AppLog.info(LogCategory.SERVER, "Selected server -> $clean")
            if (nativeReady &&
                runCatching { Mobile.isRadianceConnected() }.getOrDefault(false) &&
                runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
            ) {
                runCatching {
                    Mobile.connectToServer(clean)
                    delay(350L)
                    val loc = runCatching { Mobile.getAutoLocation() }.getOrNull()
                        ?.let { LanternServers.formatLocationText(it) }
                        .orEmpty()
                    if (loc.isNotBlank()) {
                        cachedLocation = loc
                        VpnStateBus.updateLocation(loc)
                    }
                    refreshServerConfigs(fetchRemote = false)
                }.onFailure { t ->
                    AppLog.error(LogCategory.SERVER, "selectServer($clean) err: ${describeChain(t)}")
                }
            } else {
                refreshServerConfigs(fetchRemote = false)
            }
        }
    }

    override fun selectedServerTag(): String = preferredServerTag

    /**
     * Downloads up to [bytes] from a fast CDN through the ACTIVE tunnel and returns the
     * observed throughput in bits/second (0 = probe failed). Tries a second endpoint so one
     * blocked CDN never blinds the speed logic; a hard time cap keeps slow links from
     * hanging the probe (a partial read still yields a correct average rate).
     */
    private suspend fun probeDownloadThroughputBps(bytes: Int): Long = withContext(Dispatchers.IO) {
        val urls = listOf(
            "https://speed.cloudflare.com/__down?bytes=$bytes",
            "https://proof.ovh.net/files/10Mb.dat",
        )
        for (url in urls) {
            val t0 = SystemClock.elapsedRealtime()
            var read = 0L
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                throughputClient.newCall(req).execute().use { resp ->
                    if (resp.code !in 200..299) return@use false
                    val stream = resp.body?.byteStream() ?: return@use false
                    val buf = ByteArray(32 * 1024)
                    while (read < bytes) {
                        if (SystemClock.elapsedRealtime() - t0 >= SpeedConfigProfile.THROUGHPUT_PROBE_MAX_MS) break
                        val n = stream.read(buf)
                        if (n <= 0) break
                        read += n
                    }
                    true
                }
            }.getOrDefault(false)
            if (ok && read > 0L) {
                val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                return@withContext read * 8_000L / elapsed
            }
        }
        0L
    }

    /** Uploads [bytes] through the ACTIVE tunnel and returns observed bits/second (0 = failed). */
    private suspend fun probeUploadThroughputBps(bytes: Int): Long = withContext(Dispatchers.IO) {
        val payload = ByteArray(bytes) { 0x5A }
        val t0 = SystemClock.elapsedRealtime()
        val ok = runCatching {
            val req = Request.Builder()
                .url("https://speed.cloudflare.com/__up")
                .post(payload.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            throughputClient.newCall(req).execute().use { resp -> resp.code in 200..299 }
        }.getOrDefault(false)
        if (!ok) return@withContext 0L
        val elapsed = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        bytes * 8_000L / elapsed
    }

    /**
     * Throughput-driven relay re-optimization (Vc96): trials the top latency candidates with
     * REAL byte probes and keeps whichever relay actually delivers the most speed. The old
     * RTT-only logic happily kept a congested free node that pinged in 80ms while downloading
     * at a crawl — this measures what the user actually feels. Respects pinned (non-AUTO)
     * server choices and enforces [minCooldownMs] between runs.
     */
    private suspend fun optimizeSpeedRelay(
        vpnService: VpnService,
        reason: String,
        minCooldownMs: Long,
        baselineDownBps: Long = -1L,
    ) {
        if (preferredServerTag != LanternServers.AUTO_TAG) return
        if (!userWantsConnected || activeVpnService !== vpnService) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSpeedOptAtMs < minCooldownMs) return
        lastSpeedOptAtMs = now

        val currentTag = runCatching { Mobile.getSelectedServer() }.getOrNull().orEmpty().trim()
        if (currentTag.isBlank() || currentTag == LanternServers.AUTO_TAG) return

        val baseDown = if (baselineDownBps >= 0L) {
            baselineDownBps
        } else {
            probeDownloadThroughputBps(SpeedConfigProfile.THROUGHPUT_TRIAL_BYTES)
        }
        if (baseDown >= SpeedConfigProfile.MIN_GOOD_DOWN_BPS) {
            AppLog.info(LogCategory.SPEED, "Relay already fast (${baseDown / 1000}kbps) — skip optimize ($reason)")
            return
        }

        val candidates = refreshServerConfigs(fetchRemote = false)
            .filter {
                // delayMs == 0 means "never tested yet" — those are valid trials
                // (excluding them left the list empty and optimization never ran).
                it.consecutiveFailures == 0 && it.delayMs <= 1_500 &&
                    it.tag != currentTag && it.tag != LanternServers.AUTO_TAG
            }
            .sortedWith(
                compareBy<ServerConfigItem>(
                    { if (it.delayMs in 1..1_500) 0 else 1 }, // known-good first
                    { if (it.delayMs in 1..1_500) it.delayMs else Int.MAX_VALUE },
                ),
            )
            .take(SpeedConfigProfile.SPEED_TRIAL_CANDIDATES)
        if (candidates.isEmpty()) {
            AppLog.warn(LogCategory.SPEED, "No speed candidates to trial ($reason)")
            return
        }

        AppLog.info(
            LogCategory.SPEED,
            "Speed optimizing ($reason): base=${baseDown / 1000}kbps, trialing ${candidates.size} relay(s)…",
        )
        var bestTag = currentTag
        var bestBps = baseDown
        for (c in candidates) {
            if (!userWantsConnected || activeVpnService !== vpnService) return
            if (!runCatching { Mobile.connectToServer(c.tag) }.isSuccess) continue
            delay(450L)
            if (!userWantsConnected || activeVpnService !== vpnService) return
            val bps = probeDownloadThroughputBps(SpeedConfigProfile.THROUGHPUT_TRIAL_BYTES)
            AppLog.info(
                LogCategory.SPEED,
                "  trial ${c.city.ifBlank { c.country.ifBlank { c.tag } }} -> ${bps / 1000}kbps",
            )
            if (bps > bestBps) {
                bestBps = bps
                bestTag = c.tag
            }
            if (bestBps >= SpeedConfigProfile.SPEED_TRIAL_EXCELLENT_BPS) break
        }

        // Land on the winner (≥30% gain required) — otherwise revert to the original relay.
        val target = if (bestBps >= baseDown * 13 / 10) bestTag else currentTag
        val live = runCatching { Mobile.getSelectedServer() }.getOrNull().orEmpty().trim()
        if (target != live) {
            runCatching { Mobile.connectToServer(target) }
            delay(350L)
            runCatching { DefaultNetworkMonitor.forceRepublishCurrentInterface() }
            val loc = runCatching { Mobile.getAutoLocation() }.getOrNull()
                ?.let { LanternServers.formatLocationText(it) }
                .orEmpty()
            if (loc.isNotBlank()) {
                cachedLocation = loc
                VpnStateBus.updateLocation(loc)
            }
        }
        val finalBps = if (target == bestTag && bestTag != currentTag) bestBps else baseDown
        AppLog.info(
            LogCategory.SPEED,
            "Speed optimize done ($reason): ${if (target != currentTag) "switched relay" else "kept current"} " +
                "down≈${finalBps / 1000}kbps (base ${baseDown / 1000}kbps)",
        )
    }

    /**
     * Stabilizes Connect #1 automatically so the user never has to disconnect & reconnect
     * just to get fast, low-delay voice/video performance:
     *  - Probes real HTTPS 204 RTT through the brand-new tunnel.
     *  - If RTT is dead or >650ms (the ~3s call lag!), refreshes Lantern URL tests and switches
     *    directly to the lowest-latency reachable server when running in Auto mode.
     */
    private suspend fun stabilizeFirstConnect(vpnService: VpnService) {
        if (!userWantsConnected || activeVpnService !== vpnService) return
        if (preferredServerTag != LanternServers.AUTO_TAG) return
        delay(600L)
        if (!userWantsConnected || activeVpnService !== vpnService) return
        if (!runCatching { Mobile.isVPNConnected() }.getOrDefault(false)) return

        val initialRtt = probeStartupRttMs()

        // THROUGHPUT check first (Vc96): a fast ping on a congested relay still downloads at
        // a crawl. Probe REAL bytes once per connect (reconnect-flap gated) and re-optimize
        // when either direction is below the good threshold. Failed probes (0) gracefully
        // fall through to the original RTT-only logic below.
        val probeNow = SystemClock.elapsedRealtime()
        if (probeNow - lastSpeedProbeAtMs >= SpeedConfigProfile.SPEED_PROBE_MIN_INTERVAL_MS) {
            lastSpeedProbeAtMs = probeNow
            val downBps = probeDownloadThroughputBps(SpeedConfigProfile.THROUGHPUT_PROBE_BYTES)
            val upBps = probeUploadThroughputBps(SpeedConfigProfile.UPLOAD_PROBE_BYTES)
            AppLog.info(
                LogCategory.SPEED,
                "Connect #1 throughput: down=${downBps / 1000}kbps up=${upBps / 1000}kbps rtt=${initialRtt}ms",
            )
            val downSlow = downBps in 1L until SpeedConfigProfile.MIN_GOOD_DOWN_BPS
            val upSlow = upBps in 1L until SpeedConfigProfile.MIN_GOOD_UP_BPS
            if (downSlow || upSlow) {
                optimizeSpeedRelay(
                    vpnService = vpnService,
                    reason = "connect-throughput",
                    minCooldownMs = SpeedConfigProfile.SPEED_OPT_MIN_COOLDOWN_MS,
                    baselineDownBps = downBps,
                )
                return
            }
        }

        if (initialRtt in 1..SpeedConfigProfile.FAST_STARTUP_RTT_THRESHOLD_MS) {
            AppLog.info(LogCategory.SPEED, "Connect #1 fast & healthy (${initialRtt}ms)")
            return
        }

        AppLog.warn(
            LogCategory.SPEED,
            "Connect #1 high delay (${if (initialRtt < 0) "timeout" else "${initialRtt}ms"}); optimizing relay automatically…"
        )
        val now = SystemClock.elapsedRealtime()
        if (now - lastUrlTestMs >= 8_000L) {
            lastUrlTestMs = now
            runCatching { Mobile.runURLTests() }
        }
        repeat(4) {
            delay(1_400L)
            if (!userWantsConnected || activeVpnService !== vpnService) return
            val list = refreshServerConfigs(fetchRemote = false)
            val best = list
                .filter { it.delayMs in 1..1_500 && it.consecutiveFailures == 0 && it.tag != LanternServers.AUTO_TAG }
                .minByOrNull { it.delayMs }
            val significantlyFaster = best != null && (
                initialRtt < 0 ||
                    (initialRtt - best.delayMs >= SpeedConfigProfile.RELATIVE_SWITCH_MIN_GAIN_MS &&
                        best.delayMs * 10 <= initialRtt * 7)
                )
            if (best != null && significantlyFaster && preferredServerTag == LanternServers.AUTO_TAG) {
                val liveSelected = runCatching { Mobile.getSelectedServer() }.getOrNull().orEmpty().trim()
                if (best.tag != liveSelected) {
                    AppLog.info(
                        LogCategory.SPEED,
                        "Auto-switched initial slow relay -> ${best.city.ifBlank { best.country }.ifBlank { best.tag }} (${best.delayMs}ms)"
                    )
                    runCatching {
                        Mobile.connectToServer(best.tag)
                        delay(300L)
                        DefaultNetworkMonitor.forceRepublishCurrentInterface()
                        val loc = runCatching { Mobile.getAutoLocation() }.getOrNull()
                            ?.let { LanternServers.formatLocationText(it) }
                            .orEmpty()
                        if (loc.isNotBlank()) {
                            cachedLocation = loc
                            VpnStateBus.updateLocation(loc)
                        }
                    }
                    return
                }
            }
        }
    }

    private fun probeStartupRttMs(): Long {
        for (url in listOf(SpeedConfigProfile.HTTP_PROBE_URL, SpeedConfigProfile.HTTP_PROBE_FALLBACK_URL)) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .head()
                    .header("Cache-Control", "no-cache")
                    .build()
                startupProbeClient.newCall(req).execute().use { resp -> resp.code in 200..399 }
            }.getOrDefault(false)
            if (ok) return (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        }
        return -1L
    }

    /**
     * Hardened network recovery: NEVER drops an event during cooldown; instead sleeps the
     * remaining cooldown so the final state after LTE <-> 3G <-> call handover ALWAYS recovers.
     */
    private fun scheduleNetworkRecovery(vpnService: VpnService, reason: String) {
        if (!nativeReady || !userWantsConnected || activeVpnService !== vpnService) return
        recoveryJob?.cancel()
        recoveryJob = bgScope.launch {
            delay(500L)
            recoveryMutex.withLock {
                if (!nativeReady || !userWantsConnected || activeVpnService !== vpnService) return@withLock
                if (!runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) return@withLock

                val elapsedSinceLast = SystemClock.elapsedRealtime() - lastNetworkResetMs
                if (elapsedSinceLast < SpeedConfigProfile.NETWORK_RESET_COOLDOWN_MS) {
                    delay(SpeedConfigProfile.NETWORK_RESET_COOLDOWN_MS - elapsedSinceLast)
                    if (!nativeReady || !userWantsConnected || activeVpnService !== vpnService) return@withLock
                }
                lastNetworkResetMs = SystemClock.elapsedRealtime()

                val phys = DefaultNetworkMonitor.physicalNetwork()
                runCatching {
                    vpnService.setUnderlyingNetworks(if (phys != null) arrayOf(phys) else null)
                }
                if (phys == null) {
                    AppLog.warn(LogCategory.NET, "NetRecovery($reason): waiting for physical link")
                    return@withLock
                }

                GlobalDnsResolver.clearCache()
                DefaultNetworkMonitor.forceRepublishCurrentInterface()
                ConnectTrace.record("NetRecovery($reason): Mobile.resetNetwork()")
                runCatching { Mobile.resetNetwork() }
                    .onFailure { t ->
                        AppLog.warn(LogCategory.NET, "resetNetwork warn: ${describeChain(t)}")
                    }

                delay(3_200L)
                if (!userWantsConnected || activeVpnService !== vpnService) return@withLock
                val stillUp = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                if (!stillUp) {
                    scheduleAutoReconnect(vpnService, "tunnel dropped after $reason")
                }
            }
        }
    }

    /** Automatic exponential-backoff reconnect when the tunnel drops unexpectedly. */
    private fun scheduleAutoReconnect(vpnService: VpnService, reason: String) {
        if (!userWantsConnected || activeVpnService !== vpnService) return
        if (reconnectJob?.isActive == true) return
        reconnectJob = bgScope.launch {
            val backoffs = listOf(1_500L, 3_500L, 7_000L, 14_000L)
            for ((idx, waitMs) in backoffs.withIndex()) {
                if (!userWantsConnected || activeVpnService !== vpnService) return@launch
                val now = SystemClock.elapsedRealtime()
                if (now - lastTunnelRestartMs < 2_000L) delay(2_000L)
                AppLog.warn(LogCategory.VPN, "Auto-reconnect attempt ${idx + 1}/${backoffs.size} ($reason)")
                VpnStateBus.updateDetail("Reconnecting (${idx + 1})…")

                if (DefaultNetworkMonitor.physicalNetwork() == null) {
                    delay(waitMs)
                    continue
                }
                if (runCatching { Mobile.isVPNConnected() }.getOrDefault(false)) {
                    AppLog.info(LogCategory.VPN, "Auto-reconnect skipped — tunnel already back up")
                    return@launch
                }
                if (!restartInFlight.compareAndSet(false, true)) {
                    delay(waitMs)
                    continue
                }
                lastTunnelRestartMs = SystemClock.elapsedRealtime()
                val ok = try {
                    GlobalDnsResolver.clearCache()
                    val restarted = runCatching { Mobile.restartVPN() }.isSuccess
                    if (!restarted) {
                        runCatching { Mobile.stopVPN() }
                        runCatching { Mobile.setSmartRoutingEnabled(false) }
                        runCatching { Mobile.setBlockAdsEnabled(currentPolicy.blockAds) }
                        applyIranBypassRules(currentPolicy.smartRouting)
                        Mobile.startVPN()
                    }
                    delay(1_200L)
                    runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                } catch (t: Throwable) {
                    AppLog.warn(LogCategory.VPN, "Auto-reconnect attempt ${idx + 1} failed: ${describeChain(t)}")
                    false
                } finally {
                    restartInFlight.set(false)
                }
                if (ok) {
                    AppLog.info(LogCategory.VPN, "Auto-reconnect SUCCEEDED on attempt ${idx + 1}")
                    VpnStateBus.setConnected(LanternEngine.ID, cachedLocation)
                    return@launch
                }
                delay(waitMs)
            }
            AppLog.error(LogCategory.VPN, "Auto-reconnect exhausted; waiting for next network restore")
        }
    }

    override fun isRunning(): Boolean =
        nativeReady && runCatching { Mobile.isVPNConnected() }.getOrDefault(false)

    override fun currentLocation(): String = cachedLocation

    private fun startWatchdog(vpnService: VpnService, onStatus: (String) -> Unit) {
        watchdog?.stop()
        val wd = TunnelHealthWatchdog(
            context = vpnService,
            isTunnelActive = { isRunning() },
            onRecoverNetwork = { reason ->
                scheduleNetworkRecovery(vpnService, reason)
            },
            onStallDnsFailover = {
                io.aimobix.vpn.service.AimobixVpnService.requestDnsFailover(vpnService)
            },
            onUnexpectedDisconnect = { reason ->
                scheduleAutoReconnect(vpnService, reason)
            },
            onRequestConfigRefresh = {
                if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                    Mobile.sendConfigRequest()
                }
            },
            onLinkStateChanged = { online ->
                onStatus(if (online) "Connected" else "Waiting for network…")
            },
            onSlowThroughput = {
                // Rotating through candidates tears down active streams and can make
                // an already-slow link flap. Keep the current session stable.
                AppLog.warn(LogCategory.SPEED, "Sustained slow traffic; keeping the current relay")
            },
        )
        watchdog = wd
        wd.start()
    }

    private fun consumeUpgradeResetIfNeeded(context: Context): Boolean {
        val pkgInfo: PackageInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull() ?: return false

        val prefs = context.getSharedPreferences(SpeedConfigProfile.PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getLong(SpeedConfigProfile.KEY_LAST_RESET_UPDATE_TIME, Long.MIN_VALUE)
        val shouldReset = SpeedConfigProfile.needsUpgradeReset(
            firstInstallTime = pkgInfo.firstInstallTime,
            lastUpdateTime = pkgInfo.lastUpdateTime,
            storedLastResetTime = stored,
        )
        if (stored != pkgInfo.lastUpdateTime) {
            prefs.edit().putLong(SpeedConfigProfile.KEY_LAST_RESET_UPDATE_TIME, pkgInfo.lastUpdateTime).apply()
        }
        return shouldReset
    }

    private fun describeChain(t: Throwable): String {
        val parts = mutableListOf<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 3) {
            val name = cur::class.java.simpleName.ifBlank { "Error" }
            val msg = cur.message?.takeIf { it.isNotBlank() }
            parts.add(if (msg != null) "$name: $msg" else name)
            cur = cur.cause
            depth++
        }
        return parts.joinToString(" ← ")
    }

    private class MutablePlatformDelegate(
        private val socketGuard: SocketGuard,
    ) : PlatformInterface {

        @Volatile
        private var current: LanternPlatformAdapter? = null

        @Volatile
        private var connectivity: ConnectivityManager? = null

        @Volatile
        private var savedListener: InterfaceUpdateListener? = null

        fun setContext(context: Context) {
            if (connectivity == null) {
                connectivity = runCatching {
                    context.applicationContext.getSystemService(ConnectivityManager::class.java)
                }.getOrNull()
            }
        }

        fun attach(adapter: LanternPlatformAdapter) {
            val wasDetached = current == null
            current = adapter
            val listener = savedListener
            if (wasDetached && listener != null) {
                runCatching { adapter.startDefaultInterfaceMonitor(listener) }
            }
        }

        fun detach() {
            current = null
        }

        override fun localDNSTransport(): LocalDNSTransport = AimobixLocalResolver

        override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

        override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

        override fun autoDetectInterfaceControl(fd: Int) {
            val live = current
            if (live != null) {
                live.autoDetectInterfaceControl(fd)
            } else {
                runCatching {
                    socketGuard.protectOrBind(
                        fd = fd,
                        protectFd = { false },
                        physicalNetwork = { DefaultNetworkMonitor.physicalNetwork() },
                    )
                }.onFailure { t ->
                    Log.w(TAG, "warmUp socket bind($fd) deferred", t)
                }
            }
        }

        override fun openTun(tunOptions: TunOptions): Int =
            current?.openTun(tunOptions) ?: error("VPN service not attached")

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): ConnectionOwner {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                error("findConnectionOwner requires API 29+")
            }
            return current?.findConnectionOwner(
                ipProtocol,
                sourceAddress,
                sourcePort,
                destinationAddress,
                destinationPort,
            ) ?: error("VPN service not attached")
        }

        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
            savedListener = listener
            val live = current
            if (live != null) {
                live.startDefaultInterfaceMonitor(listener)
            } else {
                runCatching { DefaultNetworkMonitor.startInterfaceMonitor(listener) }
            }
        }

        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
            savedListener = null
            val live = current
            if (live != null) {
                live.closeDefaultInterfaceMonitor(listener)
            } else {
                runCatching { DefaultNetworkMonitor.stopInterfaceMonitor() }
            }
        }

        override fun getInterfaces(): NetworkInterfaceIterator =
            current?.getInterfaces() ?: collectNetworkInterfaces(connectivity)

        override fun underNetworkExtension(): Boolean = false
        override fun includeAllNetworks(): Boolean = false
        override fun clearDNSCache() { GlobalDnsResolver.clearCache() }
        override fun readWIFIState(): WIFIState? = null
        override fun registerMyInterface(name: String?) { current?.registerMyInterface(name) }
        override fun sendNotification(notification: Notification?) {}
        override fun cancelNotification(identifier: String?, typeID: Int) {}
        override fun restartService() { current?.restartService() }
        override fun postServiceClose() { current?.postServiceClose() }

        override fun startNeighborMonitor(listener: NeighborUpdateListener?) {
            throw UnsupportedOperationException("neighbor monitor not supported")
        }
        override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
        override fun usePlatformShell(): Boolean = false
        override fun checkPlatformShell() {
            throw UnsupportedOperationException("platform shell not supported")
        }
        override fun openShellSession(
            user: PlatformUser?,
            command: String?,
            environ: StringIterator?,
            term: String?,
            rows: Int,
            cols: Int,
        ): ShellSession = throw UnsupportedOperationException("platform shell not supported")
        override fun lookupUser(username: String?): PlatformUser =
            throw UnsupportedOperationException("user lookup not supported")
        override fun lookupSFTPServer(): String =
            throw UnsupportedOperationException("SFTP server not supported")
        override fun readSystemSSHHostKey(): String =
            throw UnsupportedOperationException("SSH host key not supported")
        override fun tailscaleHostname(): String = ""
        override fun usePlatformBridge(): Boolean = false
        override fun createBridge(options: BridgeOptions?): BridgeSession =
            throw UnsupportedOperationException("platform bridge not supported")
    }

    companion object {
        private const val TAG = "RealLanternBridge"
        private const val CONNECTED_POLL_ATTEMPTS = 12
        private const val CONNECTED_POLL_INTERVAL_MS = 250L
        private const val CONFIG_NUDGE_COOLDOWN_MS = 12_000L
        // Poll the native URL-test history frequently enough to publish each server shortly
        // after it completes, while keeping the same 12-second overall observation window.
        private const val SERVER_TEST_POLL_COUNT = 40
        private const val SERVER_TEST_POLL_INTERVAL_MS = 300L
    }
}
