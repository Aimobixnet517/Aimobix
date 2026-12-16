package io.aimobix.vpn.engine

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
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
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
import java.util.concurrent.atomic.AtomicBoolean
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

/**
 * Production Lantern bridge engineered for Aimobix:
 *  - Pre-starts Radiance IPC + config bootstrap during app launch warm-up (matching official
 *    getlantern/lantern) via [MutablePlatformDelegate], so `kindling` / `user-create` /
 *    `POST /config-new` run in the background before the user even taps Connect.
 *  - Separate `nativeMutex` vs `setupMutex` so warm-up never blocks native init unnecessarily.
 *  - Explicit `gojni` load + `go.Seq.setContext` + `Mobile.initLogging` with step-by-step tracing.
 *  - Persistent `.lantern` cache in `dataDir` (API 24+) so warm connects reuse cached servers.
 *  - Polls for initial server config with live status updates & attaches `.lantern/logs`
 *    highlights automatically when bootstrap cannot reach Lantern's config servers.
 *  - Physical-first `DefaultNetworkMonitor` + `SocketGuard` pre-consent socket protection.
 *  - Unconditional `Mobile.stopVPN()` when Radiance is up (avoids Restarting-state deadlock).
 *  - Background `TunnelHealthWatchdog` requests fresh server lists on uplink/path stalls.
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
    private var currentSmartRouting: Boolean = true

    @Volatile
    private var preferredServerTag: String = LanternServers.AUTO_TAG

    @Volatile
    private var activeVpnService: VpnService? = null

    @Volatile
    private var recoveryJob: Job? = null

    @Volatile
    private var serverTestJob: Job? = null

    @Volatile
    private var lastNetworkResetMs: Long = 0L

    @Volatile
    private var lastTunnelRestartMs: Long = 0L

    private val restartInFlight = AtomicBoolean(false)
    private val recoveryMutex = Mutex()

    private fun resolveDataDir(context: Context): File {
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.dataDir
        } else {
            context.filesDir
        }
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

        // Pre-seed offline Iranian split-tunnel rules in a single atomic file write before
        // Radiance reads `split-tunnel.json` into memory (zero GitHub downloads, zero churn).
        preSeedSplitTunnelFile(context)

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
        Mobile.setupRadiance(
            buildOpts(context, platformDelegate),
            object : FlutterEventEmitter {
                override fun sendEvent(event: FlutterEvent?) {
                    val type = event?.type.orEmpty()
                    if (type.isNotBlank() &&
                        type != "peer-connection" &&
                        type != "data-cap-event" &&
                        type != "unbounded-snapshot" &&
                        type != "peer-snapshot"
                    ) {
                        ConnectTrace.record("event: $type")
                    }
                    if (type == "vpn-connected" || type == "server-changed" || type == "server-location") {
                        val rawLoc = if (type == "server-location" && !event?.message.isNullOrBlank()) {
                            event?.message
                        } else {
                            runCatching { Mobile.getAutoLocation() }.getOrNull()
                        }
                        val formatted = LanternServers.formatLocationText(rawLoc)
                        if (formatted.isNotBlank()) {
                            cachedLocation = formatted
                            onLocation?.invoke(formatted)
                            VpnStateBus.updateLocation(formatted)
                        }
                        bgScope.launch { refreshServerConfigs() }
                    } else if (type == "config") {
                        bgScope.launch { refreshServerConfigs() }
                    }
                }
            },
        )
        // Ensure persisted settings.json never triggers blocked GitHub rule-set downloads at boot.
        runCatching { Mobile.setSmartRoutingEnabled(false) }
        ConnectTrace.record("Mobile.setupRadiance OK (${SystemClock.elapsedRealtime() - tRad}ms)")
    }

    private fun serverCount(): Int {
        if (!nativeReady) return 0
        val raw = runCatching { Mobile.getAvailableServers() }.getOrNull().orEmpty().trim()
        if (raw.isEmpty() || raw == "[]" || raw == "null" || raw == "{}") return 0
        // Count JSON object tags cheaply without adding a JSON library dependency.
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
                    ConnectTrace.record("SendConfigRequest finished")
                }
            }.onFailure { t ->
                val msg = describeChain(t)
                ConnectTrace.record("SendConfigRequest err: $msg")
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
                    // Kick off immediate bootstrap fetch so config lands while user is on Home.
                    nudgeConfigFetchAsync("warmUp")
                } else {
                    refreshServerConfigs()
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
        smartRouting: Boolean,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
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
                ConnectTrace.record("netMonitor phys=${physNet != null} if=$boundIf dns=${dns.joinToString(",")}")

                val liveAdapter = LanternPlatformAdapter(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    socketGuard = socketGuard,
                    isSmartRoutingEnabled = { currentSmartRouting },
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
                        watchdog?.stop()
                    },
                )
                adapter = liveAdapter
                platformDelegate.attach(liveAdapter)

                onStatus("Connecting to Radiance…")
                ensureRadianceReady(vpnService, onStatus, onLocation)

                // Wait explicitly for the first server config before burning startVPN()'s 60s timeout.
                awaitInitialConfig(vpnService, onStatus)
                val types = serverTypeSummary()
                if (types.isNotBlank()) {
                    ConnectTrace.record("Server types: $types")
                }

                if (consumeUpgradeResetIfNeeded(vpnService)) {
                    onStatus("Resetting stale state…")
                    ConnectTrace.record("Upgrade reset: stopVPN + settle")
                    runCatching {
                        if (Mobile.isRadianceConnected()) Mobile.stopVPN()
                    }
                    delay(SpeedConfigProfile.UPGRADE_SETTLE_MS)
                }

                currentSmartRouting = smartRouting
                // Always keep Lantern's server-side smart_routing OFF: in Iran it attempts to
                // download geosite-ir & geosite-apple* from raw.githubusercontent.com / jsdelivr,
                // which time out on Iranian DNS and stall startup/proxyless-hedge. Aimobix's own
                // Smart Routing toggle drives offline split-tunnel (*.ir + Iranian domains) AND
                // OS-level Iranian app exclusions instead — fast, deterministic, zero downloads.
                runCatching { Mobile.setSmartRoutingEnabled(false) }
                applyIranBypassRules(smartRouting)
                onStatus("Establishing tunnel…")
                val targetTag = preferredServerTag.ifBlank { LanternServers.AUTO_TAG }
                val tVpn = SystemClock.elapsedRealtime()
                if (targetTag != LanternServers.AUTO_TAG) {
                    ConnectTrace.record("Mobile.connectToServer($targetTag)…")
                    Mobile.connectToServer(targetTag)
                    ConnectTrace.record("Mobile.connectToServer returned (${SystemClock.elapsedRealtime() - tVpn}ms)")
                } else {
                    ConnectTrace.record("Mobile.startVPN()…")
                    Mobile.startVPN()
                    ConnectTrace.record("Mobile.startVPN() returned (${SystemClock.elapsedRealtime() - tVpn}ms)")
                }

                // Poll briefly in case core state flips a tick after startVPN() returns.
                onStatus("Verifying tunnel…")
                var connected = false
                repeat(CONNECTED_POLL_ATTEMPTS) { attempt ->
                    connected = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                    if (connected) return@repeat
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

                // Arm post-connect cellular/call-handover recovery only after the tunnel is live.
                DefaultNetworkMonitor.setRecoveryArmed(true)
                bgScope.launch { refreshServerConfigs() }
                startWatchdog(vpnService, onStatus)
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            ConnectTrace.record("bridge.stop()")
            DefaultNetworkMonitor.setRecoveryArmed(false)
            recoveryJob?.cancel()
            recoveryJob = null
            serverTestJob?.cancel()
            serverTestJob = null
            VpnStateBus.setTestingConfigs(false)
            watchdog?.stop()
            watchdog = null
            adapter?.closeTun()
            platformDelegate.detach()
            socketGuard.clear()
            // Never gate stopVPN() on isVPNConnected(): a tunnel stuck mid-restart must still stop.
            if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching { Mobile.stopVPN() }
                    .onFailure { t ->
                        Log.w(TAG, "Mobile.stopVPN failed", t)
                        ConnectTrace.record("Mobile.stopVPN warn: ${describeChain(t)}")
                    }
            }
            DefaultNetworkMonitor.stop()
            activeVpnService = null
            adapter = null
            cachedLocation = ""
        }
    }

    override suspend fun refreshConfig() {
        withContext(Dispatchers.IO) {
            if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching { Mobile.sendConfigRequest() }
            }
        }
    }

    override suspend fun setSmartRouting(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            currentSmartRouting = enabled
            if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching {
                    // Keep core remote smart_routing OFF (blocked GitHub rule-sets); apply
                    // Aimobix's offline Iran split-tunnel + OS-level app exclusions cleanly.
                    runCatching { Mobile.setSmartRoutingEnabled(false) }
                    applyIranBypassRules(enabled)
                    if (runCatching { Mobile.isVPNConnected() }.getOrDefault(false)) {
                        Mobile.restartVPN()
                    }
                    ConnectTrace.record("Applied offline IranSmartRouting=$enabled live")
                }.onFailure { t ->
                    ConnectTrace.record("setSmartRouting($enabled) err: ${describeChain(t)}")
                }
            }
        }
    }

    private fun preSeedSplitTunnelFile(context: Context) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences("aimobix_prefs_v1", Context.MODE_PRIVATE)
            val smartOn = prefs.getBoolean("smart_routing", true)
            currentSmartRouting = smartOn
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

    override suspend fun refreshServerConfigs(): List<ServerConfigItem> = withContext(Dispatchers.IO) {
        if (!nativeReady || !runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
            return@withContext emptyList()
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
            isTesting = VpnStateBus.isTestingConfigs.value,
        )
        VpnStateBus.updateServerConfigs(parsed, activeSelected)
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
                    VpnStateBus.setTestingConfigs(true)
                    refreshServerConfigs()
                    ConnectTrace.record("Running Lantern URL tests…")
                    runCatching { Mobile.runURLTests() }
                        .onFailure { t ->
                            ConnectTrace.record("runURLTests warn: ${describeChain(t)}")
                        }
                    // Poll live server latencies like official Lantern while probes complete.
                    repeat(SERVER_TEST_POLL_COUNT) {
                        delay(SERVER_TEST_POLL_INTERVAL_MS)
                        refreshServerConfigs()
                    }
                } finally {
                    VpnStateBus.setTestingConfigs(false)
                    refreshServerConfigs()
                }
            }
        }
    }

    override suspend fun selectServerConfig(tag: String) {
        withContext(Dispatchers.IO) {
            val clean = tag.trim().ifBlank { LanternServers.AUTO_TAG }
            preferredServerTag = clean
            VpnStateBus.setSelectedConfigTag(clean)
            if (nativeReady &&
                runCatching { Mobile.isRadianceConnected() }.getOrDefault(false) &&
                runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
            ) {
                runCatching {
                    Mobile.connectToServer(clean)
                    ConnectTrace.record("Switched server -> $clean")
                    delay(350L)
                    val loc = runCatching { Mobile.getAutoLocation() }.getOrNull()
                        ?.let { LanternServers.formatLocationText(it) }
                        .orEmpty()
                    if (loc.isNotBlank()) {
                        cachedLocation = loc
                        VpnStateBus.updateLocation(loc)
                    }
                    refreshServerConfigs()
                }.onFailure { t ->
                    ConnectTrace.record("selectServer($clean) err: ${describeChain(t)}")
                }
            } else {
                refreshServerConfigs()
            }
        }
    }

    override fun selectedServerTag(): String = preferredServerTag

    private fun scheduleNetworkRecovery(vpnService: VpnService, reason: String) {
        if (!nativeReady || activeVpnService !== vpnService) return
        recoveryJob?.cancel()
        recoveryJob = bgScope.launch {
            // Short settle debounce so LTE <-> 3G <-> Wi-Fi handover bursts collapse into one clean reset.
            delay(600L)
            recoveryMutex.withLock {
                if (!nativeReady || activeVpnService !== vpnService) return@withLock
                if (!runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) return@withLock
                val now = SystemClock.elapsedRealtime()
                if (now - lastNetworkResetMs < SpeedConfigProfile.NETWORK_RESET_COOLDOWN_MS) return@withLock
                lastNetworkResetMs = now

                val phys = DefaultNetworkMonitor.physicalNetwork()
                runCatching {
                    vpnService.setUnderlyingNetworks(if (phys != null) arrayOf(phys) else null)
                }
                if (phys == null) {
                    ConnectTrace.record("NetRecovery($reason): waiting for physical link")
                    return@withLock
                }

                DefaultNetworkMonitor.forceRepublishCurrentInterface()
                ConnectTrace.record("NetRecovery($reason): Mobile.resetNetwork()")
                runCatching { Mobile.resetNetwork() }
                    .onFailure { t ->
                        ConnectTrace.record("resetNetwork warn: ${describeChain(t)}")
                    }

                // Verify tunnel stayed responsive after hard voice-call bearer swaps; restart once if dead.
                delay(3_500L)
                if (activeVpnService !== vpnService) return@withLock
                val stillUp = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                val restartNow = SystemClock.elapsedRealtime()
                if (!stillUp &&
                    restartNow - lastTunnelRestartMs >= SpeedConfigProfile.TUNNEL_RESTART_COOLDOWN_MS &&
                    restartInFlight.compareAndSet(false, true)
                ) {
                    lastTunnelRestartMs = restartNow
                    try {
                        ConnectTrace.record("NetRecovery: tunnel dropped after handover; restarting")
                        Mobile.restartVPN()
                    } catch (t: Throwable) {
                        ConnectTrace.record("NetRecovery restart warn: ${describeChain(t)}")
                    } finally {
                        restartInFlight.set(false)
                    }
                }
            }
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
            onRequestConfigRefresh = {
                if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                    Mobile.sendConfigRequest()
                }
            },
            onLinkStateChanged = { online ->
                onStatus(if (online) "Connected" else "Waiting for network…")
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

    /**
     * Long-lived delegate passed once to `Mobile.startIPCServer(...)` so Radiance can
     * start fetching server configs during app launch warm-up and seamlessly bind to
     * whichever live `LanternPlatformAdapter` / `VpnService` runs each tunnel session.
     */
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

        // Always expose LocalResolver & real OS interfaces even during warmUp() before VpnService attaches,
        // matching official getlantern/lantern PlatformInterfaceWrapper parity.
        override fun localDNSTransport(): LocalDNSTransport = AimobixLocalResolver

        override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

        override fun useProcFS(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q

        override fun autoDetectInterfaceControl(fd: Int) {
            val live = current
            if (live != null) {
                live.autoDetectInterfaceControl(fd)
            } else {
                // Bind warm-up sockets to the physical uplink and track them so openTun()
                // protects every still-open socket before StrictRoute activates.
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
        override fun clearDNSCache() { current?.clearDNSCache() }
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
        private const val SERVER_TEST_POLL_COUNT = 10
        private const val SERVER_TEST_POLL_INTERVAL_MS = 1_200L
    }
}
