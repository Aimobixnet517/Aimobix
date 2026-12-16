package io.aimobix.vpn.engine

import android.content.Context
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor

/**
 * Pluggable contract for every VPN connection method registered in Aimobix.
 * Adding a future method (e.g. Xray, WireGuard, Hysteria, Psiphon) only requires
 * implementing this interface and registering it in [MethodRegistry].
 */
interface VpnMethodEngine {
    val descriptor: VpnMethodDescriptor
    val isCoreBundled: Boolean

    /** True when this method exposes selectable & testable configs/servers under the IP. */
    val supportsServerConfigs: Boolean get() = descriptor.supportsConfigs

    /** Optional background pre-warm so tapping Connect is responsive. */
    suspend fun warmUp(context: Context) {}

    suspend fun start(
        vpnService: android.net.VpnService,
        createBuilder: () -> android.net.VpnService.Builder,
        smartRouting: Boolean,
    )
    suspend fun stop()
    suspend fun refreshConfig()
    suspend fun setSmartRouting(enabled: Boolean) {}

    /** Optional server/config listing & live latency probing for methods with [supportsServerConfigs]. */
    suspend fun refreshServerConfigs(): List<ServerConfigItem> = emptyList()
    suspend fun testServerConfigs() {}
    suspend fun selectServerConfig(tag: String) {}
    fun selectedServerTag(): String = LanternServers.AUTO_TAG

    fun isRunning(): Boolean
    fun currentLocation(): String
}
