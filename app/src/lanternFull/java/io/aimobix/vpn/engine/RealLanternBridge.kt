package io.aimobix.vpn.engine

import android.net.VpnService
import android.provider.Settings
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
 * Uses official getlantern/lantern Radiance + sing-box core directly in-process.
 */
object LanternBridgeProvider {
    fun create(): LanternBridge = RealLanternBridge()
}

private class RealLanternBridge : LanternBridge {

    override val isBundled: Boolean = true

    private val mutex = Mutex()

    @Volatile
    private var adapter: LanternPlatformAdapter? = null

    @Volatile
    private var cachedLocation: String = ""

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        smartRouting: Boolean,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                DefaultNetworkMonitor.start(vpnService)
                onStatus("Initializing Lantern core…")

                val platform = LanternPlatformAdapter(
                    vpnService = vpnService,
                    createBuilder = createBuilder,
                    onRestartRequested = {
                        runCatching {
                            Mobile.stopVPN()
                            Mobile.startVPN()
                        }
                    },
                    onClosedByCore = {},
                )
                adapter = platform

                val dataDir = File(vpnService.filesDir, ".lantern").apply { mkdirs() }
                val logDir = File(dataDir, "logs").apply { mkdirs() }
                val deviceId = runCatching {
                    Settings.Secure.getString(vpnService.contentResolver, Settings.Secure.ANDROID_ID)
                }.getOrNull().orEmpty().ifBlank { "aimobix-device" }

                val opts = Opts().apply {
                    this.dataDir = dataDir.absolutePath
                    this.logDir = logDir.absolutePath
                    this.logLevel = if (BuildConfig.DEBUG) "debug" else ""
                    this.deviceid = deviceId
                    this.appVersion = BuildConfig.VERSION_NAME
                    this.locale = Locale.getDefault().language
                    this.timeZone = TimeZone.getDefault().id
                    this.env = "prod"
                    this.platform = platform
                }

                if (!Mobile.isRadianceConnected()) {
                    Mobile.startIPCServer(platform, opts)
                    Mobile.setupRadiance(
                        opts,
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
                if (runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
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
            if (runCatching { Mobile.isRadianceConnected() }.getOrDefault(false)) {
                runCatching { Mobile.sendConfigRequest() }
            }
        }
    }

    override fun isRunning(): Boolean =
        runCatching { Mobile.isVPNConnected() }.getOrDefault(false)

    override fun currentLocation(): String = cachedLocation
}
