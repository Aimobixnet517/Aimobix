package io.aimobix.vpn.engine.lantern

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.util.Log
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import lantern.io.libbox.InterfaceUpdateListener
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import io.aimobix.vpn.engine.core.SpeedConfigProfile

/**
 * Physical-first network monitor aligned with official `getlantern/lantern` AND hardened
 * for real-world cellular voice-call handovers (LTE <-> 3G/2G/suspended <-> LTE), weak signal,
 * blocked-status transitions, and Wi-Fi swaps:
 *
 *  - Uses `registerBestMatchingNetworkCallback` (API 31+) or `requestNetwork` (API 28-30) with
 *    `NET_CAPABILITY_INTERNET + NOT_RESTRICTED + NOT_VPN`.
 *  - Deduplicates `(interfaceName, interfaceIndex)` before calling `updateDefaultInterface(...)`.
 *  - Watches `onLinkPropertiesChanged`, `onBlockedStatusChanged`, and API 28+
 *    `NET_CAPABILITY_NOT_SUSPENDED` transitions (fired during incoming phone calls on cellular!).
 *  - Reports live physical link MTU + cellular/IPv6 flags for truly automatic MTU calculation.
 */
object DefaultNetworkMonitor {

    private const val TAG = "DefaultNetworkMonitor"
    private const val RETRY_COUNT = 10
    private const val RETRY_DELAY_MS = 100L

    data class PhysicalLinkProfile(
        val interfaceName: String,
        val mtu: Int,
        val isCellular: Boolean,
        val hasGlobalIpv6: Boolean,
    )

    private data class ResolvedInterface(val name: String, val index: Int)

    private class ActiveSubscription(val listener: InterfaceUpdateListener) {
        val generation = AtomicLong(0L)
        @Volatile var reportedNetwork: Network? = null
        @Volatile var lastInterfaceName: String? = null
        @Volatile var lastInterfaceIndex: Int = -999
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    @Volatile
    private var seedNetwork: Network? = null

    @Volatile
    private var callbackNetwork: Network? = null

    @Volatile
    private var wasOffline: Boolean = false

    @Volatile
    private var lastSuspended: Boolean = false

    @Volatile
    private var lastBlocked: Boolean = false

    @Volatile
    private var lastLinkFingerprint: String = ""

    @Volatile
    private var recoveryArmed: Boolean = false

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

    @Volatile
    private var onRecoveryNeeded: ((String) -> Unit)? = null

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aimobix-net-monitor").apply { isDaemon = true }
    }

    fun start(
        context: Context,
        onUnderlyingNetwork: ((Network?) -> Unit)? = null,
        onRecovery: ((String) -> Unit)? = null,
    ) {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        if (onUnderlyingNetwork != null) onUnderlyingChanged = onUnderlyingNetwork
        if (onRecovery != null) onRecoveryNeeded = onRecovery

        val physical = findPhysicalNetwork(cm)
        seedNetwork = physical
        wasOffline = physical == null
        lastLinkFingerprint = physical?.let {
            runCatching { linkFingerprint(cm.getLinkProperties(it)) }.getOrDefault("")
        }.orEmpty()
        lastSuspended = physical?.let { isSuspended(cm, it) } ?: false
        lastBlocked = false
        runCatching { onUnderlyingChanged?.invoke(defaultNetwork) }

        if (networkCallback != null) {
            publishInterfaceUpdate(defaultNetwork, force = false)
            return
        }

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!isPhysicalInternet(cm, network)) return
                val previous = callbackNetwork ?: seedNetwork
                val cameBackFromOffline = wasOffline
                val switchedNetwork = previous != null && previous != network

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P &&
                    previous != null && previous != network &&
                    isValidatedPhysical(cm, previous) && !isValidatedPhysical(cm, network)
                ) {
                    return
                }

                seedNetwork = null
                callbackNetwork = network
                wasOffline = false
                lastSuspended = isSuspended(cm, network)
                val fp = runCatching { linkFingerprint(cm.getLinkProperties(network)) }.getOrDefault("")
                val fpChanged = fp.isNotEmpty() && lastLinkFingerprint.isNotEmpty() && fp != lastLinkFingerprint
                if (fp.isNotEmpty()) lastLinkFingerprint = fp

                AppLog.info(
                    LogCategory.NET,
                    "onAvailable net=$network (restored=$cameBackFromOffline switched=$switchedNetwork fpChanged=$fpChanged)"
                )
                runCatching { onUnderlyingChanged?.invoke(network) }
                publishInterfaceUpdate(network, force = false)

                if (recoveryArmed && (cameBackFromOffline || switchedNetwork || fpChanged)) {
                    val reason = when {
                        cameBackFromOffline -> "link restored after outage/call"
                        switchedNetwork -> "underlying network switched"
                        else -> "link address/interface changed"
                    }
                    runCatching { onRecoveryNeeded?.invoke(reason) }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val usable = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                if (!usable) return

                val current = callbackNetwork ?: seedNetwork
                val suspendedNow = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)

                if (current == null || current == network) {
                    val resumedFromSuspension = lastSuspended && !suspendedNow
                    if (suspendedNow && !lastSuspended) {
                        AppLog.warn(LogCategory.CALL, "Cellular network suspended (possible incoming call/handover)")
                    } else if (resumedFromSuspension) {
                        AppLog.info(LogCategory.CALL, "Cellular network resumed after call/suspension")
                    }
                    lastSuspended = suspendedNow
                    seedNetwork = null
                    callbackNetwork = network
                    wasOffline = false

                    publishInterfaceUpdate(network, force = false)

                    if (recoveryArmed && resumedFromSuspension) {
                        runCatching { onUnderlyingChanged?.invoke(network) }
                        runCatching { onRecoveryNeeded?.invoke("cellular resumed after call/suspension") }
                    }
                }
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                val current = callbackNetwork ?: seedNetwork
                if (current != null && current != network) return
                val wasBlocked = lastBlocked
                lastBlocked = blocked
                if (blocked && !wasBlocked) {
                    AppLog.warn(LogCategory.NET, "Underlying network blocked status=true")
                } else if (!blocked && wasBlocked) {
                    AppLog.info(LogCategory.NET, "Underlying network unblocked; recovering")
                    if (recoveryArmed) {
                        runCatching { onRecoveryNeeded?.invoke("network unblocked") }
                    }
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val current = callbackNetwork ?: seedNetwork
                if (current != null && current != network) return
                if (!isPhysicalInternet(cm, network)) return

                val fp = linkFingerprint(linkProperties)
                val changed = fp.isNotEmpty() && fp != lastLinkFingerprint
                if (!changed) return

                val hadPrev = lastLinkFingerprint.isNotEmpty()
                lastLinkFingerprint = fp
                seedNetwork = null
                callbackNetwork = network
                AppLog.info(LogCategory.NET, "Link properties changed: ${linkProperties.interfaceName} mtu=${linkProperties.mtu}")
                runCatching { onUnderlyingChanged?.invoke(network) }
                publishInterfaceUpdate(network, force = false)

                if (recoveryArmed && hadPrev) {
                    runCatching { onRecoveryNeeded?.invoke("link properties changed (carrier handover)") }
                }
            }

            override fun onLost(network: Network) {
                if (callbackNetwork == network || seedNetwork == network) {
                    val replacement = findPhysicalNetwork(cm)?.takeIf { it != network }
                    seedNetwork = null
                    callbackNetwork = replacement
                    wasOffline = replacement == null
                    lastSuspended = replacement?.let { isSuspended(cm, it) } ?: false
                    lastLinkFingerprint = replacement?.let {
                        runCatching { linkFingerprint(cm.getLinkProperties(it)) }.getOrDefault("")
                    }.orEmpty()
                    AppLog.warn(LogCategory.NET, "onLost net=$network -> replacement=${replacement != null}")
                    runCatching { onUnderlyingChanged?.invoke(replacement) }
                    publishInterfaceUpdate(replacement, force = false)
                    if (recoveryArmed && replacement != null) {
                        runCatching { onRecoveryNeeded?.invoke("network lost, switched to fallback") }
                    }
                }
            }
        }
        networkCallback = cb
        val registered = runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    cm.registerBestMatchingNetworkCallback(request, cb, mainHandler)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                    cm.requestNetwork(request, cb, mainHandler)
                }
                else -> {
                    cm.registerNetworkCallback(request, cb)
                }
            }
        }.onFailure { t ->
            Log.w(TAG, "Primary network callback registration failed; trying fallback", t)
            runCatching { cm.registerNetworkCallback(request, cb) }
                .onFailure { fallbackErr ->
                    Log.w(TAG, "Fallback registerNetworkCallback failed", fallbackErr)
                    networkCallback = null
                }
        }
        if (registered.isFailure && networkCallback == null) {
            seedNetwork = findPhysicalNetwork(cm)
        }
    }

    /** Arms post-connect network handover recovery (disabled before tunnel reaches CONNECTED). */
    fun setRecoveryArmed(armed: Boolean) {
        recoveryArmed = armed
    }

    fun physicalNetwork(): Network? {
        val cm = connectivityManager ?: return defaultNetwork
        return defaultNetwork?.takeIf { isPhysicalInternet(cm, it) } ?: findPhysicalNetwork(cm)
    }

    /** Returns live physical link metadata used by Auto MTU calculation. */
    fun inspectPhysicalLink(context: Context): PhysicalLinkProfile {
        val cm = connectivityManager
            ?: context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return PhysicalLinkProfile("", 0, false, false)
        val net = physicalNetwork() ?: return PhysicalLinkProfile("", 0, false, false)
        val lp = runCatching { cm.getLinkProperties(net) }.getOrNull()
        val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
        val ifName = lp?.interfaceName.orEmpty()
        val niMtu = if (ifName.isNotEmpty()) {
            runCatching { NetworkInterface.getByName(ifName)?.mtu ?: 0 }.getOrDefault(0)
        } else 0
        val linkMtu = when {
            lp != null && lp.mtu > 0 -> lp.mtu
            niMtu > 0 -> niMtu
            else -> 0
        }
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
        val hasGlobalIpv6 = lp?.linkAddresses?.any { la ->
            val a = la.address
            a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && !a.isSiteLocalAddress
        } ?: false
        return PhysicalLinkProfile(ifName, linkMtu, isCellular, hasGlobalIpv6)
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
        publishInterfaceUpdate(physicalNetwork() ?: defaultNetwork, force = true)
    }

    fun stopInterfaceMonitor() {
        activeSub = null
    }

    fun forceRepublishCurrentInterface() {
        publishInterfaceUpdate(physicalNetwork() ?: defaultNetwork, force = true)
    }

    fun stop() {
        recoveryArmed = false
        activeSub = null
        val cm = connectivityManager
        val cb = networkCallback
        if (cm != null && cb != null) {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        runCatching { onUnderlyingChanged?.invoke(null) }
        onUnderlyingChanged = null
        onRecoveryNeeded = null
        networkCallback = null
        callbackNetwork = null
        seedNetwork = null
        wasOffline = false
        lastSuspended = false
        lastBlocked = false
        lastLinkFingerprint = ""
    }

    private fun isPhysicalInternet(cm: ConnectivityManager, network: Network): Boolean {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    private fun isValidatedPhysical(cm: ConnectivityManager, network: Network): Boolean {
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return false
        val notSuspended = Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            notSuspended
    }

    private fun isSuspended(cm: ConnectivityManager, network: Network): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
    }

    private fun linkFingerprint(lp: LinkProperties?): String {
        if (lp == null) return ""
        val name = lp.interfaceName.orEmpty()
        // Only track interface name + IPv4 addresses so ephemeral cellular IPv6/DNS churn
        // on carriers (ccmni1/rmnet*) does NOT falsely tear down active samizdat/WG streams!
        val v4Addrs = lp.linkAddresses
            .mapNotNull { it.address }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .sorted()
            .joinToString(",")
        return "$name|$v4Addrs"
    }

    private fun findPhysicalNetwork(cm: ConnectivityManager): Network? = runCatching {
        val active = cm.activeNetwork
        if (active != null && isValidatedPhysical(cm, active)) return active

        @Suppress("DEPRECATION")
        val all = cm.allNetworks
        all.firstOrNull { net ->
            isValidatedPhysical(cm, net) &&
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: all.firstOrNull { net ->
            isValidatedPhysical(cm, net) &&
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        } ?: all.firstOrNull { net ->
            isValidatedPhysical(cm, net)
        } ?: active?.takeIf { isPhysicalInternet(cm, it) && !isSuspended(cm, it) }
            ?: all.firstOrNull { net ->
                isPhysicalInternet(cm, net) && !isSuspended(cm, net) &&
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: all.firstOrNull { net ->
                isPhysicalInternet(cm, net) && !isSuspended(cm, net) &&
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            } ?: all.firstOrNull { net ->
                isPhysicalInternet(cm, net) && !isSuspended(cm, net)
            } ?: active?.takeIf { isPhysicalInternet(cm, it) }
            ?: all.firstOrNull { net -> isPhysicalInternet(cm, net) }
    }.getOrNull()

    private fun publishInterfaceUpdate(network: Network?, force: Boolean) {
        val sub = activeSub ?: return
        val cm = connectivityManager ?: return
        val gen = sub.generation.incrementAndGet()

        worker.execute {
            if (activeSub !== sub || sub.generation.get() != gen) return@execute
            if (network == null) {
                if (!force && sub.lastInterfaceName == "" && sub.lastInterfaceIndex == -1) return@execute
                sub.reportedNetwork = null
                sub.lastInterfaceName = ""
                sub.lastInterfaceIndex = -1
                boundInterfaceSummary = ""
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
                if (!force &&
                    sub.lastInterfaceName == resolved.name &&
                    sub.lastInterfaceIndex == resolved.index
                ) {
                    return@execute
                }
                sub.lastInterfaceName = resolved.name
                sub.lastInterfaceIndex = resolved.index
                Log.i(TAG, "Bound default interface: ${resolved.name} (idx=${resolved.index})")
                AppLog.info(LogCategory.NET, "Bound interface -> ${resolved.name}#${resolved.index}")
                runCatching { sub.listener.updateDefaultInterface(resolved.name, resolved.index, false, false) }
            } else if (network != sub.reportedNetwork) {
                if (!force && sub.lastInterfaceName == "" && sub.lastInterfaceIndex == -1) return@execute
                sub.reportedNetwork = null
                sub.lastInterfaceName = ""
                sub.lastInterfaceIndex = -1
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
