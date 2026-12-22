package io.aimobix.vpn.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import io.aimobix.vpn.model.LogCategory

/**
 * Watches only the physical Internet network below Aimobix's VPN. `activeNetwork` can be the
 * VPN itself, so callbacks are filtered with NOT_VPN. Physical identity and validation status are
 * tracked separately, avoiding both treating the TUN as its own uplink and reconnecting on captive links.
 */
internal object UnderlyingNetworkMonitor {

    private data class LinkIdentity(
        val network: Network?,
        val fingerprint: String,
        val validated: Boolean,
    )

    @Volatile private var connectivityManager: ConnectivityManager? = null
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var onChanged: ((online: Boolean, reason: String) -> Unit)? = null
    @Volatile private var currentIdentity = LinkIdentity(null, "", validated = false)

    fun start(context: Context, listener: (online: Boolean, reason: String) -> Unit) {
        stop()
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        onChanged = listener
        currentIdentity = resolveIdentity(cm)

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh("physical network available")

            override fun onLost(network: Network) = refresh("physical network lost")

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                refresh("physical network capabilities changed")
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                refresh("physical link properties changed")
            }
        }
        callback = networkCallback
        runCatching { cm.registerNetworkCallback(request, networkCallback) }
            .onFailure {
                callback = null
                AppLog.warn(LogCategory.NET, "Underlying-network callback registration failed: ${it.message}")
            }
    }

    /** Resolve a physical uplink even before monitoring starts or while a VPN is active. */
    fun bestPhysicalNetwork(context: Context): Network? {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return null
        return findBestPhysicalNetwork(cm)
    }

    /** The current physical (non-VPN) network, for VpnService.setUnderlyingNetworks. */
    fun currentPhysicalNetwork(): android.net.Network? = currentIdentity.network

    fun hasPhysicalNetwork(): Boolean {
        val cm = connectivityManager ?: return false
        val identity = resolveIdentity(cm)
        currentIdentity = identity
        return identity.network != null && identity.validated
    }

    fun stop() {
        val cm = connectivityManager
        val oldCallback = callback
        if (cm != null && oldCallback != null) {
            runCatching { cm.unregisterNetworkCallback(oldCallback) }
        }
        callback = null
        onChanged = null
        connectivityManager = null
        currentIdentity = LinkIdentity(null, "", validated = false)
    }

    private fun refresh(reason: String) {
        val cm = connectivityManager ?: return
        val next = resolveIdentity(cm)
        val previous = currentIdentity
        if (next == previous) return
        currentIdentity = next
        AppLog.info(
            LogCategory.NET,
            "Underlying link changed (${describe(previous)} -> ${describe(next)})",
        )
        runCatching { onChanged?.invoke(next.network != null && next.validated, reason) }
    }

    private fun resolveIdentity(cm: ConnectivityManager): LinkIdentity {
        val network = findBestPhysicalNetwork(cm) ?: return LinkIdentity(null, "", validated = false)
        val capabilities = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
            ?: return LinkIdentity(null, "", validated = false)
        val properties = runCatching { cm.getLinkProperties(network) }.getOrNull()
        val addresses = properties?.linkAddresses
            ?.mapNotNull { link -> link.address?.let(::stableAddressKey) }
            ?.distinct()
            ?.sorted()
            ?.joinToString(",")
            .orEmpty()
        val fingerprint = "${properties?.interfaceName.orEmpty()}|$addresses"
        return LinkIdentity(
            network = network,
            fingerprint = fingerprint,
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
    }

    /**
     * Mobile networks rotate temporary IPv6 addresses inside the same /64. That is not a
     * network change and must not restart a working tunnel.
     */
    private fun stableAddressKey(address: java.net.InetAddress): String? = when {
        address.isLinkLocalAddress -> null
        address is java.net.Inet6Address -> address.address.take(8).joinToString("") { "%02x".format(it) }
        else -> address.hostAddress
    }

    private fun describe(identity: LinkIdentity): String = when {
        identity.network == null -> "offline"
        !identity.validated -> "${identity.fingerprint.ifBlank { "physical link" }} (unvalidated)"
        else -> identity.fingerprint.ifBlank { "validated physical link" }
    }

    private fun findBestPhysicalNetwork(cm: ConnectivityManager): Network? = runCatching {
        val candidates = allNetworks(cm).mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!isUsablePhysical(caps)) return@mapNotNull null
            network to caps
        }
        val validated = candidates.filter { ( _, caps) ->
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.ifEmpty { candidates }

        val active = cm.activeNetwork
        validated.firstOrNull { it.first == active }?.first
            ?: validated.minByOrNull { (_, caps) -> transportRank(caps) }?.first
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun allNetworks(cm: ConnectivityManager): Array<Network> = cm.allNetworks

    private fun isUsablePhysical(caps: NetworkCapabilities): Boolean {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        ) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
    }

    private fun transportRank(caps: NetworkCapabilities): Int = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
        else -> 3
    }
}
