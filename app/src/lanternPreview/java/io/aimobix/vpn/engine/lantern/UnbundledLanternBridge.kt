package io.aimobix.vpn.engine.lantern

import android.net.VpnService
import io.aimobix.vpn.model.GlobalVpnPolicy

/**
 * Compiled when `app/libs/liblantern.aar` has not yet been generated locally.
 * Intentionally refuses to simulate a fake tunnel so users are never misled about protection.
 */
object LanternBridgeProvider {
    fun create(): LanternBridge = UnbundledLanternBridge()
}

private class UnbundledLanternBridge : LanternBridge {

    override val isBundled: Boolean = false

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    ) {
        error(
            "Lantern core (liblantern.aar) is not bundled in this draft source build. " +
                "Run ./scripts/build-lantern-aar.sh or trigger the Daily Lantern Engine Sync GitHub Action."
        )
    }

    override suspend fun stop() {}

    override suspend fun refreshConfig() {}

    override fun isRunning(): Boolean = false

    override fun currentLocation(): String = ""
}
