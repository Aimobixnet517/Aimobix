package io.aimobix.vpn.engine

import android.content.Context
import android.net.VpnService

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
        smartRouting: Boolean,
        onStatus: (String) -> Unit,
        onLocation: (String) -> Unit,
    )

    suspend fun stop()
    suspend fun refreshConfig()
    suspend fun setSmartRouting(enabled: Boolean) {}
    fun isRunning(): Boolean
    fun currentLocation(): String
}
