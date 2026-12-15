package io.aimobix.vpn.engine

import android.content.Context
import io.aimobix.vpn.model.VpnMethodDescriptor

/**
 * Pluggable contract for every VPN connection method shown in Aimobix's glass popup ribbon.
 */
interface VpnMethodEngine {
    val descriptor: VpnMethodDescriptor
    val isCoreBundled: Boolean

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
    fun isRunning(): Boolean
    fun currentLocation(): String
}
