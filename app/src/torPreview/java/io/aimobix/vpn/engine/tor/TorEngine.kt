package io.aimobix.vpn.engine.tor

import android.net.VpnService
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.VpnMethodDescriptor

/** Unbundled preview must never advertise a VPN that cannot run. */
class TorEngine : VpnMethodEngine {
    override val descriptor = VpnMethodDescriptor(ID, "تور", "Tor", "Tor", supportsMethodSettings = true, isAvailable = false)
    override val capabilities = MethodCapabilities(false, false, false, true, false, supportsCustomIpDns = false)
    override val isCoreBundled = false
    override suspend fun start(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy): Unit = error("Tor core is not bundled")
    suspend fun startUpstream(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy): Int = error("Tor unavailable")
    override suspend fun stop() = Unit
    suspend fun readExitIp(): Result<io.aimobix.vpn.model.IpInfo> = Result.failure(IllegalStateException("Tor core is not bundled"))
    override suspend fun refreshConfig() = Unit
    override fun isRunning() = false
    override fun currentLocation() = ""
    companion object { const val ID = "tor" }
}
