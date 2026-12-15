package io.aimobix.vpn.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.system.Os
import lantern.io.libbox.InterfaceUpdateListener
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Tracks the device's physical default network, updates VpnService.setUnderlyingNetworks,
 * and reports interface changes to Lantern's sing-box core.
 */
object DefaultNetworkMonitor {

    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    @Volatile
    var defaultNetwork: Network? = null
        private set

    @Volatile
    private var interfaceListener: InterfaceUpdateListener? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var onNetworkChanged: ((Network?) -> Unit)? = null

    private val updateExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aimobix-net-monitor").apply { isDaemon = true }
    }

    fun start(context: Context, onUnderlyingNetwork: ((Network?) -> Unit)? = null) {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        onNetworkChanged = onUnderlyingNetwork
        defaultNetwork = runCatching { cm.activeNetwork }.getOrNull()
        runCatching { onUnderlyingNetwork?.invoke(defaultNetwork) }
        if (networkCallback != null) return

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                defaultNetwork = network
                runCatching { onNetworkChanged?.invoke(network) }
                publishInterfaceUpdate(network)
            }

            override fun onLost(network: Network) {
                if (defaultNetwork == network) {
                    val next = runCatching { cm.activeNetwork }.getOrNull()
                    defaultNetwork = next
                    runCatching { onNetworkChanged?.invoke(next) }
                    publishInterfaceUpdate(next)
                }
            }
        }
        networkCallback = callback
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                cm.registerDefaultNetworkCallback(callback)
            } else {
                cm.registerNetworkCallback(request, callback)
            }
        }
    }

    fun startInterfaceMonitor(listener: InterfaceUpdateListener) {
        interfaceListener = listener
        publishInterfaceUpdate(defaultNetwork)
    }

    fun stopInterfaceMonitor() {
        interfaceListener = null
    }

    fun stop() {
        interfaceListener = null
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        runCatching { onNetworkChanged?.invoke(null) }
        onNetworkChanged = null
        networkCallback = null
        defaultNetwork = null
    }

    private fun publishInterfaceUpdate(network: Network?) {
        val listener = interfaceListener ?: return
        val cm = connectivityManager ?: return
        updateExecutor.execute {
            if (network == null) {
                runCatching { listener.updateDefaultInterface("", -1, false, false) }
                return@execute
            }
            val ifName = runCatching { cm.getLinkProperties(network)?.interfaceName }.getOrNull()
                ?: return@execute
            val ifIndex = runCatching {
                NetworkInterface.getByName(ifName)?.index ?: Os.if_nametoindex(ifName)
            }.getOrDefault(-1)
            if (ifIndex > 0) {
                runCatching { listener.updateDefaultInterface(ifName, ifIndex, false, false) }
            }
        }
    }
}
