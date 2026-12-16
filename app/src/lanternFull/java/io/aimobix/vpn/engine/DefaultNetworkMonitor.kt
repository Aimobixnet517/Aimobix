package io.aimobix.vpn.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.system.Os
import android.util.Log
import lantern.io.libbox.InterfaceUpdateListener
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Physical-first network monitor for Aimobix's Lantern/sing-box core.
 *
 * Key properties:
 *  - Filters strictly for `NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_NOT_VPN` so outbound
 *    control/proxy sockets never loop into our own tunnel or another active VPN app.
 *  - Keeps an immediate startup seed network until the OS callback fires.
 *  - Retries `getLinkProperties()?.interfaceName` on a single background executor with
 *    `Os.if_nametoindex` fallback for OEM ROMs that restrict `NetworkInterface.getByName`.
 *  - Uses monotonic generation stamps so fast Wi-Fi <-> cellular handovers never publish
 *    a stale interface over a newer one.
 */
object DefaultNetworkMonitor {

    private const val TAG = "DefaultNetworkMonitor"
    private const val RETRY_COUNT = 10
    private const val RETRY_DELAY_MS = 100L

    private data class ResolvedInterface(val name: String, val index: Int)

    private class ActiveSubscription(val listener: InterfaceUpdateListener) {
        val generation = AtomicLong(0L)
        @Volatile var reportedNetwork: Network? = null
    }

    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    @Volatile
    private var seedNetwork: Network? = null

    @Volatile
    private var callbackNetwork: Network? = null

    val defaultNetwork: Network?
        get() = callbackNetwork ?: seedNetwork

    @Volatile
    var boundInterfaceSummary: String = ""
        private set

    @Volatile
    private var activeSub: ActiveSubscription? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var onUnderlyingChanged: ((Network?) -> Unit)? = null

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aimobix-net-monitor").apply { isDaemon = true }
    }

    fun start(context: Context, onUnderlyingNetwork: ((Network?) -> Unit)? = null) {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        onUnderlyingChanged = onUnderlyingNetwork

        val physical = findPhysicalNetwork(cm)
        seedNetwork = physical
        runCatching { onUnderlyingNetwork?.invoke(defaultNetwork) }

        if (networkCallback != null) {
            publishInterfaceUpdate(defaultNetwork)
            return
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isPhysicalInternet(cm, network)) return
                seedNetwork = null
                callbackNetwork = network
                runCatching { onUnderlyingChanged?.invoke(network) }
                publishInterfaceUpdate(network)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val usable = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (!usable) return
                if (callbackNetwork == null || callbackNetwork == network) {
                    seedNetwork = null
                    callbackNetwork = network
                    publishInterfaceUpdate(network)
                }
            }

            override fun onLost(network: Network) {
                if (callbackNetwork == network || seedNetwork == network) {
                    val replacement = findPhysicalNetwork(cm)
                    seedNetwork = null
                    callbackNetwork = replacement
                    runCatching { onUnderlyingChanged?.invoke(replacement) }
                    publishInterfaceUpdate(replacement)
                }
            }
        }
        networkCallback = cb
        runCatching {
            // Explicitly request non-VPN physical networks on ALL API levels instead of
            // registerDefaultNetworkCallback(), which returns the active VPN network itself.
            cm.registerNetworkCallback(request, cb)
        }.onFailure { t ->
            Log.w(TAG, "registerNetworkCallback failed", t)
            networkCallback = null
        }
    }

    fun physicalNetwork(): Network? {
        val cm = connectivityManager ?: return defaultNetwork
        return defaultNetwork?.takeIf { isPhysicalInternet(cm, it) } ?: findPhysicalNetwork(cm)
    }

    fun physicalDnsServers(context: Context): List<String> {
        val cm = connectivityManager
            ?: context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return SpeedConfigProfile.FALLBACK_DNS
        val candidates = runCatching {
            @Suppress("DEPRECATION")
            val all = cm.allNetworks.toList()
            (listOfNotNull(physicalNetwork()) + all).distinct().filter { isPhysicalInternet(cm, it) }
        }.getOrDefault(emptyList())

        val raw = mutableListOf<String>()
        for (net in candidates) {
            val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
            for (addr in lp.dnsServers) {
                when (addr) {
                    is Inet4Address -> addr.hostAddress?.let(raw::add)
                    is Inet6Address -> if (!addr.isLinkLocalAddress && addr.scopeId == 0) {
                        addr.hostAddress?.let(raw::add)
                    }
                }
            }
            if (raw.isNotEmpty()) break
        }
        return SpeedConfigProfile.sanitizeDnsServers(raw)
    }

    fun startInterfaceMonitor(listener: InterfaceUpdateListener) {
        val sub = ActiveSubscription(listener)
        activeSub = sub
        publishInterfaceUpdate(physicalNetwork() ?: defaultNetwork)
    }

    fun stopInterfaceMonitor() {
        activeSub = null
    }

    fun stop() {
        activeSub = null
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        runCatching { onUnderlyingChanged?.invoke(null) }
        onUnderlyingChanged = null
        networkCallback = null
        callbackNetwork = null
        seedNetwork = null
    }

    private fun isPhysicalInternet(cm: ConnectivityManager, network: Network): Boolean {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    private fun isValidatedPhysical(cm: ConnectivityManager, network: Network): Boolean {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun findPhysicalNetwork(cm: ConnectivityManager): Network? = runCatching {
        val active = cm.activeNetwork
        if (active != null && isValidatedPhysical(cm, active)) return active

        @Suppress("DEPRECATION")
        val all = cm.allNetworks
        // Prefer validated Wi-Fi/Ethernet/cellular first (avoids aborted/stale interfaces
        // during Wi-Fi <-> 4.5G or competing-VPN handovers), then unvalidated physical links.
        all.firstOrNull { net ->
            isValidatedPhysical(cm, net) &&
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: all.firstOrNull { net ->
            isValidatedPhysical(cm, net) &&
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        } ?: all.firstOrNull { net ->
            isValidatedPhysical(cm, net)
        } ?: active?.takeIf { isPhysicalInternet(cm, it) }
            ?: all.firstOrNull { net ->
                isPhysicalInternet(cm, net) &&
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: all.firstOrNull { net ->
                isPhysicalInternet(cm, net) &&
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            } ?: all.firstOrNull { net ->
                isPhysicalInternet(cm, net)
            }
    }.getOrNull()

    private fun publishInterfaceUpdate(network: Network?) {
        val sub = activeSub ?: return
        val cm = connectivityManager ?: return
        val gen = sub.generation.incrementAndGet()

        worker.execute {
            if (activeSub !== sub || sub.generation.get() != gen) return@execute
            if (network == null) {
                sub.reportedNetwork = null
                runCatching { sub.listener.updateDefaultInterface("", -1, false, false) }
                return@execute
            }

            val resolved = resolveWithRetry(cm, network) {
                activeSub === sub && sub.generation.get() == gen
            }
            if (activeSub !== sub || sub.generation.get() != gen) return@execute

            if (resolved != null) {
                sub.reportedNetwork = network
                boundInterfaceSummary = "${resolved.name}#${resolved.index}"
                Log.i(TAG, "Bound default interface: ${resolved.name} (idx=${resolved.index})")
                runCatching { sub.listener.updateDefaultInterface(resolved.name, resolved.index, false, false) }
            } else if (network != sub.reportedNetwork) {
                sub.reportedNetwork = null
                boundInterfaceSummary = ""
                runCatching { sub.listener.updateDefaultInterface("", -1, false, false) }
            }
        }
    }

    private fun resolveWithRetry(
        cm: ConnectivityManager,
        network: Network,
        isStillCurrent: () -> Boolean,
    ): ResolvedInterface? {
        repeat(RETRY_COUNT) { attempt ->
            if (!isStillCurrent()) return null
            val name = runCatching { cm.getLinkProperties(network)?.interfaceName }.getOrNull()
            if (!name.isNullOrBlank()) {
                val idx = lookupInterfaceIndex(name)
                if (idx > 0) return ResolvedInterface(name, idx)
            }
            if (attempt < RETRY_COUNT - 1) {
                try {
                    Thread.sleep(RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        return null
    }

    private fun lookupInterfaceIndex(name: String): Int {
        val viaJava = runCatching { NetworkInterface.getByName(name)?.index }.getOrNull()
        if (viaJava != null && viaJava > 0) return viaJava
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { Os.if_nametoindex(name) }.getOrDefault(-1)
        } else {
            -1
        }
    }
}
