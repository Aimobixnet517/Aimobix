package io.aimobix.vpn.engine

import android.net.VpnService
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
        subtitleFa = if (bridge.isBundled) "هسته اصلی Lantern • آپدیت روزانه" else "نیاز به بیلد liblantern.aar در CI",
        subtitleEn = if (bridge.isBundled) "Native Lantern Core • Daily Sync" else "Requires liblantern.aar CI build",
        engineTag = "Radiance",
        isAvailable = true,
        isComingSoon = false,
    )

    override val isCoreBundled: Boolean
        get() = bridge.isBundled

    override suspend fun warmUp(context: android.content.Context) {
        bridge.warmUp(context)
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        smartRouting: Boolean,
    ) {
        bridge.start(
            vpnService = vpnService,
            createBuilder = createBuilder,
            smartRouting = smartRouting,
            onStatus = { detail -> VpnStateBus.updateDetail(detail) },
            onLocation = { location -> VpnStateBus.updateLocation(location) },
        )
    }

    override suspend fun stop() {
        bridge.stop()
    }

    override suspend fun refreshConfig() {
        bridge.refreshConfig()
    }

    override suspend fun setSmartRouting(enabled: Boolean) {
        bridge.setSmartRouting(enabled)
    }

    override fun isRunning(): Boolean = bridge.isRunning()

    override fun currentLocation(): String = bridge.currentLocation()

    companion object {
        const val ID = "lantern"
    }
}
