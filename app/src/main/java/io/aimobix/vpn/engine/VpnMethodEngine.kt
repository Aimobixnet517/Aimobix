package io.aimobix.vpn.engine

import android.net.VpnService
import io.aimobix.vpn.model.VpnMethodDescriptor

/**
 * Pluggable contract for every VPN connection method shown in Aimobix's left-anchored ribbon.
 * Adding a new engine later only requires implementing this interface and registering it in [MethodRegistry].
 */
interface VpnMethodEngine {
    val descriptor: VpnMethodDescriptor
    val isCoreBundled: Boolean

    suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        smartRouting: Boolean,
    )
    suspend fun stop()
    suspend fun refreshConfig()
    fun isRunning(): Boolean
    fun currentLocation(): String
}
