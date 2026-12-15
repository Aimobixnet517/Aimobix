package io.aimobix.vpn.engine

import android.net.VpnService
import android.os.Build
import android.provider.Settings
import android.util.Log
import go.Seq
import io.aimobix.vpn.BuildConfig
import kotlinx.coroutines.Dispatchers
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
 * Full Lantern engine bridge compiled automatically when `app/libs/liblantern.aar` exists.
 * Explicitly initializes native library + go.Seq context first so any failure surfaces its
 * real root cause instead of a masked NoClassDefFoundError.
 */
object LanternBridgeProvider {
    fun create(): LanternBridge = RealLanternBridge()
}

private class RealLanternBridge : LanternBridge {

    override val isBundled: Boolean = true

    private val mutex = Mutex()

    @Volatile
    private var nativeReady: Boolean = false

    @Volatile
    private var adapter: LanternPlatformAdapter? = null

    @Volatile
    private var cachedLocation: String = ""

    private fun ensureNativeInitialized(vpnService: VpnService) {
        if (nativeReady) return
        try {
            System.loadLibrary("gojni")
        } catch (t: Throwable) {
            throw IllegalStateException("Failed to load libgojni.so: ${chain(t)}", t)
        }
        try {
            Seq.setContext(vpnService.applicationContext)
        } catch (t: Throwable) {
            throw IllegalStateException("Failed to initialize go.Seq: ${chain(t)}", t)
        }
        nativeReady = true
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        smartRouting: Boolean,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureNativeInitialized(vpnService)

                DefaultNetworkMonitor.start(vpnService) { network ->
                    runCatching {
                        vpnService.setUnderlyingNetworks(
                            if (network != null) arrayOf(network) else null
                        )
                    }
                }
                onStatus("Initializing Lantern core…")

                val platform = LanternPlatformAdapter(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    onRestartRequested = {
                        runCatching {
                            Mobile.stopVPN()
                            Mobile.startVPN()
                        }.onFailure { t ->
                            Log.e(TAG, "restartService failed", t)
                        }
                    },
                    onClosedByCore = {},
                )
                adapter = platform

                val dataDir = File(vpnService.filesDir, ".lantern").apply { mkdirs() }
                val logDir = File(dataDir, "logs").apply { mkdirs() }
                val logLevel = if (BuildConfig.DEBUG) "debug" else ""
                val deviceId = runCatching {
                    Settings.Secure.getString(vpnService.contentResolver, Settings.Secure.ANDROID_ID)
                }.getOrNull().orEmpty().ifBlank { "aimobix-device" }
                val currentLocale = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    vpnService.resources.configuration.locales[0] ?: Locale.getDefault()
                } else {
                    @Suppress("DEPRECATION")
                    vpnService.resources.configuration.locale ?: Locale.getDefault()
                }
                val localeCode = "${currentLocale.language}_${currentLocale.country}"

                fun newOpts(): Opts = Opts().apply {
                    this.dataDir = dataDir.absolutePath
                    this.logDir = logDir.absolutePath
                    this.logLevel = logLevel
                    this.deviceid = deviceId
                    this.appVersion = BuildConfig.VERSION_NAME
                    this.locale = localeCode
                    this.timeZone = TimeZone.getDefault().id
                    this.env = "prod"
                    this.platform = platform
                }

                // Wire Go slog before IPC/Radiance without swallowing fatal linkage errors.
                Mobile.initLogging(dataDir.absolutePath, logDir.absolutePath, logLevel)

                if (!Mobile.isRadianceConnected()) {
                    Mobile.startIPCServer(platform, newOpts())
                    Mobile.setupRadiance(
                        newOpts(),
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

                runCatching { Mobile.setSmartRoutingEnabled(smartRouting) }
                onStatus("Establishing tunnel…")
                Mobile.startVPN()

                runCatching { Mobile.getAutoLocation() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { loc ->
                        cachedLocation = loc
                        onLocation(loc)
                    }
            }
        }
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                adapter?.closeTun()
                if (nativeReady && runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                    runCatching { Mobile.stopVPN() }
                }
                DefaultNetworkMonitor.stop()
                adapter = null
                cachedLocation = ""
            }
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

    private fun chain(t: Throwable): String {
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
        return parts.joinToString(" <- ")
    }

    companion object {
        private const val TAG = "RealLanternBridge"
    }
}
