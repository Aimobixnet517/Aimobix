package io.aimobix.vpn.engine.core

import android.content.Context
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor

/**
 * Pluggable contract for every VPN connection method registered in Aimobix.
 * Core code depends ONLY on this contract and NEVER imports method-specific packages.
 * Global DNS, AdBlock, Split Tunnel app routing, and Auto MTU flow uniformly via [GlobalVpnPolicy].
 */
interface VpnMethodEngine {
    val descriptor: VpnMethodDescriptor
    val capabilities: MethodCapabilities
    val isCoreBundled: Boolean

    val supportsServerConfigs: Boolean get() = descriptor.supportsConfigs
    val supportsMethodSettings: Boolean get() = descriptor.supportsMethodSettings

    /** Optional background pre-warm so tapping Connect is responsive. */
    suspend fun warmUp(context: Context) {}

    suspend fun start(
        vpnService: android.net.VpnService,
        createBuilder: () -> android.net.VpnService.Builder,
        policy: GlobalVpnPolicy,
    )
    suspend fun stop()
    suspend fun refreshConfig()
    suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean = false) {}

    /** Physical uplink changed (Wi-Fi <-> H+/5G handover, loss, recovery). */
    fun onPhysicalNetworkChanged(online: Boolean) {}

    /** Server/config listing & manual refresh/update + live latency probing. */
    // A missing filter defaults to Proton's primary tab; a full scan must be explicit (`all`).
    suspend fun refreshServerConfigs(fetchRemote: Boolean = false, protocolFilter: String = "wireguard"): List<ServerConfigItem> = emptyList()
    suspend fun testServerConfigs(protocolFilter: String = "wireguard") {}
    suspend fun testSingleServerConfig(tag: String) {}
    suspend fun selectServerConfig(tag: String, protocolFilter: String? = null) {}
    fun selectedServerTag(): String = AUTO_SERVER_TAG

    fun isRunning(): Boolean
    fun currentLocation(): String

    companion object {
        const val AUTO_SERVER_TAG = "auto"
    }
}
