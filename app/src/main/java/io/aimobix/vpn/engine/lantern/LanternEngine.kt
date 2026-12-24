package io.aimobix.vpn.engine.lantern

import android.net.VpnService
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.VpnStateBus

/**
 * First connection method for Aimobix: Lantern (powered by official getlantern/lantern Radiance core).
 */
class LanternEngine(
    private val bridge: LanternBridge = LanternBridgeProvider.create(),
) : VpnMethodEngine {

    override val descriptor: VpnMethodDescriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "لنترن",
        nameEn = "Lantern",
        engineTag = "Radiance",
        supportsConfigs = true,
        supportsMethodSettings = true,
        isAvailable = true,
        isComingSoon = false,
    )

    override val capabilities: MethodCapabilities = MethodCapabilities(
        supportsCustomAdBlockList = true,
        supportsEncryptedDns = true,
        supportsIpv6Dns = true,
        supportsSplitTunnel = true,
        supportsAutoMtu = true,
        hasBuiltInAdFilter = false,
    )

    override val isCoreBundled: Boolean
        get() = bridge.isBundled

    override suspend fun warmUp(context: android.content.Context) {
        bridge.warmUp(context)
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) {
        ConnectTrace.record("Lantern: starting core…")
        bridge.start(
            vpnService = vpnService,
            createBuilder = createBuilder,
            policy = policy,
            onStatus = { detail ->
                VpnStateBus.updateDetail(detail)
                if (detail.isNotBlank() && detail.length <= 120) {
                    ConnectTrace.record("Lantern: $detail")
                }
            },
            onLocation = { location -> VpnStateBus.updateLocation(location) },
        )
    }

    override suspend fun stop() {
        bridge.stop()
    }

    override suspend fun refreshConfig() {
        bridge.refreshConfig()
    }

    override suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean) {
        bridge.applyPolicy(policy, restartIfNeeded)
    }

    override suspend fun refreshServerConfigs(fetchRemote: Boolean, protocolFilter: String): List<ServerConfigItem> =
        bridge.refreshServerConfigs(fetchRemote)

    override suspend fun testServerConfigs(protocolFilter: String) {
        bridge.testServerConfigs()
    }

    override suspend fun selectServerConfig(tag: String, protocolFilter: String?) {
        bridge.selectServerConfig(tag)
    }

    override fun selectedServerTag(): String = bridge.selectedServerTag()

    override fun isRunning(): Boolean = bridge.isRunning()

    override fun currentLocation(): String = bridge.currentLocation()

    companion object {
        const val ID = "lantern"
    }
}
