package io.aimobix.vpn.engine

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import go.Seq
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.service.ConnectTrace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import lantern.io.mobile.Mobile
import lantern.io.utils.FlutterEvent
import lantern.io.utils.FlutterEventEmitter
import lantern.io.utils.Opts
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * Production Lantern bridge engineered for Aimobix:
 *  - Separate `nativeMutex` vs `setupMutex` so warm-up never blocks tunnel startup unnecessarily.
 *  - Explicit `gojni` load + `go.Seq.setContext` + `Mobile.initLogging` with step-by-step tracing.
 *  - Persistent `.lantern` cache in `dataDir` (API 24+) so warm connects reuse cached servers.
 *  - Physical-first `DefaultNetworkMonitor` + `SocketGuard` pre-consent socket protection.
 *  - One-time APK upgrade tunnel reset so stale OS/native state never wedges connections.
 *  - Polled `Mobile.isVPNConnected()` confirmation after `Mobile.startVPN()`.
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
        platform: LanternPlatformAdapter?,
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
        return Opts().apply {
            this.dataDir = dataDir.absolutePath
            this.logDir = logDir.absolutePath
            this.logLevel = logLevel
            this.deviceid = deviceId
            this.appVersion = BuildConfig.VERSION_NAME
            this.locale = "${localeObj.language}_${localeObj.country}"
            this.timeZone = TimeZone.getDefault().id
            this.env = "prod"
            this.platform = platform
        }
    }

    private fun ensureRadianceReady(
        context: Context,
        platform: LanternPlatformAdapter,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    ) {
        val alreadyReady = runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)
        ConnectTrace.record("Mobile.isRadianceConnected() -> $alreadyReady")
        if (alreadyReady) return

        onStatus("Starting IPC server…")
        val tIpc = SystemClock.elapsedRealtime()
        ConnectTrace.record("Mobile.startIPCServer…")
        Mobile.startIPCServer(platform, buildOpts(context, platform))
        ConnectTrace.record("Mobile.startIPCServer OK (${SystemClock.elapsedRealtime() - tIpc}ms)")

        onStatus("Initializing Radiance…")
        val tRad = SystemClock.elapsedRealtime()
        ConnectTrace.record("Mobile.setupRadiance…")
        Mobile.setupRadiance(
            buildOpts(context, platform),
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
                    if (type == "vpn-connected" || type == "server-changed") {
                        runCatching { Mobile.getAutoLocation() }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                            ?.let { loc ->
                                cachedLocation = loc
                                onLocation(loc)
                            }
                    }
                }
            },
        )
        ConnectTrace.record("Mobile.setupRadiance OK (${SystemClock.elapsedRealtime() - tRad}ms)")
    }

    override suspend fun warmUp(context: Context) {
        withContext(Dispatchers.IO) {
            ConnectTrace.record("warmUp started")
            runCatching {
                ensureNativeAndLogging(context)
            }.onSuccess {
                ConnectTrace.record("warmUp complete")
            }.onFailure { t ->
                val msg = describeChain(t)
                Log.w(TAG, "Warm-up deferred: $msg")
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

                DefaultNetworkMonitor.start(vpnService) { network ->
                    runCatching {
                        vpnService.setUnderlyingNetworks(
                            if (network != null) arrayOf(network) else null
                        )
                    }
                }
                val physNet = DefaultNetworkMonitor.physicalNetwork()
                val dns = runCatching { DefaultNetworkMonitor.physicalDnsServers(vpnService) }
                    .getOrDefault(emptyList())
                ConnectTrace.record("netMonitor phys=${physNet != null} dns=${dns.joinToString(",")}")

                val platform = LanternPlatformAdapter(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    socketGuard = socketGuard,
                    onRestartRequested = {
                        ConnectTrace.record("platform.restartService()")
                        runCatching {
                            if (Mobile.isRadianceConnected()) {
                                Mobile.stopVPN()
                            }
                            Mobile.startVPN()
                        }.onFailure { t ->
                            Log.e(TAG, "restartService failed", t)
                            ConnectTrace.record("restartService failed: ${describeChain(t)}")
                            throw t
                        }
                    },
                    onClosedByCore = {
                        ConnectTrace.record("platform.postServiceClose()")
                        watchdog?.stop()
                    },
                )
                adapter = platform

                onStatus("Connecting to Radiance…")
                ensureRadianceReady(vpnService, platform, onStatus, onLocation)

                if (consumeUpgradeResetIfNeeded(vpnService)) {
                    onStatus("Resetting stale state…")
                    ConnectTrace.record("Upgrade reset: stopVPN + settle")
                    runCatching {
                        if (Mobile.isRadianceConnected()) Mobile.stopVPN()
                    }
                    delay(SpeedConfigProfile.UPGRADE_SETTLE_MS)
                }

                runCatching { Mobile.setSmartRoutingEnabled(smartRouting) }
                onStatus("Establishing tunnel…")
                val tVpn = SystemClock.elapsedRealtime()
                ConnectTrace.record("Mobile.startVPN()…")
                Mobile.startVPN()
                ConnectTrace.record("Mobile.startVPN() returned (${SystemClock.elapsedRealtime() - tVpn}ms)")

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
                    ?.takeIf { it.isNotBlank() }
                    ?.let { loc ->
                        cachedLocation = loc
                        onLocation(loc)
                        ConnectTrace.record("Location: $loc")
                    }

                startWatchdog(vpnService, onStatus)
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            ConnectTrace.record("bridge.stop()")
            watchdog?.stop()
            watchdog = null
            adapter?.closeTun()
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

    override fun isRunning(): Boolean =
        nativeReady && runCatching { Mobile.isVPNConnected() }.getOrDefault(false)

    override fun currentLocation(): String = cachedLocation

    private fun startWatchdog(context: Context, onStatus: (String) -> Unit) {
        watchdog?.stop()
        val wd = TunnelHealthWatchdog(
            context = context,
            isTunnelActive = { isRunning() },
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

    companion object {
        private const val TAG = "RealLanternBridge"
        private const val CONNECTED_POLL_ATTEMPTS = 12
        private const val CONNECTED_POLL_INTERVAL_MS = 250L
    }
}
