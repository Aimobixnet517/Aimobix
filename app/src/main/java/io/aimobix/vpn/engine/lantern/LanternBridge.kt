package io.aimobix.vpn.engine.lantern

import android.content.Context
import android.net.VpnService
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ServerConfigItem

/**
 * Clean source-set bridge between main Aimobix code and the optional gomobile Lantern AAR.
 * - `src/lanternFull` provides `LanternBridgeProvider` wired to `lantern.io.mobile.Mobile`.
 * - `src/lanternPreview` provides `LanternBridgeProvider` when `app/libs/liblantern.aar` is absent.
 */
interface LanternBridge {
    val isBundled: Boolean

    /** Optional background pre-warm of native library & Radiance config cache. */
    suspend fun warmUp(context: Context) {}

    suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    )

    suspend fun stop()
    suspend fun refreshConfig()
    suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean = false) {}
    suspend fun refreshServerConfigs(fetchRemote: Boolean = false): List<ServerConfigItem> = emptyList()
    suspend fun testServerConfigs() {}
    suspend fun selectServerConfig(tag: String) {}
    fun selectedServerTag(): String = LanternServers.AUTO_TAG
    fun isRunning(): Boolean
    fun currentLocation(): String
}
