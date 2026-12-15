package io.aimobix.vpn.engine

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.provider.Settings
import android.util.Log
import go.Seq
import io.aimobix.vpn.BuildConfig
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
 *  - Explicit `gojni` load + `go.Seq.setContext` + full exception cause chaining.
 *  - Persistent `.lantern` cache in `dataDir` (API 24+) so warm connects reuse cached servers.
 *  - Physical-first `DefaultNetworkMonitor` + `SocketGuard` pre-consent socket protection.
 *  - One-time APK upgrade tunnel reset so stale OS/native state never wedges connections.
 *  - Unconditional `Mobile.stopVPN()` when Radiance is up (avoids Restarting-state deadlock).
 *  - Background `TunnelHealthWatchdog` requests fresh server lists on uplink/path stalls.
 */
object LanternBridgeProvider {
    fun create(): LanternBridge = RealLanternBridge()
}

private class RealLanternBridge : LanternBridge {

    override val isBundled: Boolean = true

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
        return File(base, SpeedConfigProfile.DATA_DIR_NAME).apply { mkdirs() }
    }

    private fun ensureNativeAndLogging(context: Context) {
        val appCtx = context.applicationContext
        if (!nativeReady) {
            try {
                System.loadLibrary("gojni")
            } catch (t: Throwable) {
                throw IllegalStateException("Failed to load libgojni.so: ${describeChain(t)}", t)
            }
            try {
                Seq.setContext(appCtx)
            } catch (t: Throwable) {
                throw IllegalStateException("Failed to initialize go.Seq: ${describeChain(t)}", t)
            }
            nativeReady = true
        }
        if (!loggingReady) {
            val dataDir = resolveDataDir(appCtx)
            val logDir = File(dataDir, SpeedConfigProfile.LOGS_DIR_NAME).apply { mkdirs() }
            val level = if (BuildConfig.DEBUG) "debug" else ""
            Mobile.initLogging(dataDir.absolutePath, logDir.absolutePath, level)
            loggingReady = true
        }
    }

    private fun buildOpts(
        context: Context,
        platform: LanternPlatformAdapter?,
    ): Opts {
        val dataDir = resolveDataDir(context)
        val logDir = File(dataDir, SpeedConfigProfile.LOGS_DIR_NAME).apply { mkdirs() }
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
        onLocation: (String) -> Unit,
    ) {
        if (Mobile.isRadianceConnected()) return

        Mobile.startIPCServer(platform, buildOpts(context, platform))
        Mobile.setupRadiance(
            buildOpts(context, platform),
            object : FlutterEventEmitter {
                override fun sendEvent(event: FlutterEvent?) {
                    val type = event?.type.orEmpty()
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
    }

    override suspend fun warmUp(context: Context) {
        withContext(Dispatchers.IO) {
            runCatching {
                setupMutex.withLock {
                    ensureNativeAndLogging(context)
                }
            }.onFailure { t ->
                Log.w(TAG, "Warm-up deferred: ${describeChain(t)}")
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

                val platform = LanternPlatformAdapter(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    socketGuard = socketGuard,
                    onRestartRequested = {
                        runCatching {
                            if (Mobile.isRadianceConnected()) {
                                Mobile.stopVPN()
                            }
                            Mobile.startVPN()
                        }.onFailure { t ->
                            Log.e(TAG, "restartService failed", t)
                            throw t
                        }
                    },
                    onClosedByCore = {
                        watchdog?.stop()
                    },
                )
                adapter = platform

                onStatus("Connecting to Radiance…")
                ensureRadianceReady(vpnService, platform, onLocation)

                if (consumeUpgradeResetIfNeeded(vpnService)) {
                    onStatus("Resetting stale state…")
                    runCatching {
                        if (Mobile.isRadianceConnected()) Mobile.stopVPN()
                    }
                    delay(SpeedConfigProfile.UPGRADE_SETTLE_MS)
                }

                runCatching { Mobile.setSmartRoutingEnabled(smartRouting) }
                onStatus("Establishing tunnel…")
                Mobile.startVPN()

                // Verify core actually brought the tunnel up rather than returning silently.
                val connected = runCatching { Mobile.isVPNConnected() }.getOrDefault(false)
                if (!connected) {
                    throw IllegalStateException("Lantern core returned without an active VPN tunnel")
                }

                runCatching { Mobile.getAutoLocation() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { loc ->
                        cachedLocation = loc
                        onLocation(loc)
                    }

                startWatchdog(vpnService, onStatus)
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            watchdog?.stop()
            watchdog = null
            adapter?.closeTun()
            socketGuard.clear()
            // Never gate stopVPN() on isVPNConnected(): a tunnel stuck mid-restart must still stop.
            if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching { Mobile.stopVPN() }
                    .onFailure { t -> Log.w(TAG, "Mobile.stopVPN failed", t) }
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
    }
}
