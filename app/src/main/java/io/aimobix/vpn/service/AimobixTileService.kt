package io.aimobix.vpn.service

import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.model.ConnectionPhase

@RequiresApi(Build.VERSION_CODES.N)
class AimobixTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as? AimobixApp ?: return
        val phase = VpnStateBus.state.value.phase
        if (phase == ConnectionPhase.CONNECTED || phase == ConnectionPhase.CONNECTING) {
            runCatching { AimobixVpnService.stop(this) }.onFailure { VpnStateBus.setError("VPN stop failed") }
        } else {
            val prepare = VpnService.prepare(this)
            if (prepare == null) {
                val settings = app.preferencesStore.settings.value
                AimobixVpnService.start(this, settings.selectedMethodId, settings.smartRouting)
            } else {
                val openApp = packageManager.getLaunchIntentForPackage(packageName)
                if (openApp != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val pi = android.app.PendingIntent.getActivity(
                            this,
                            0,
                            openApp,
                            android.app.PendingIntent.FLAG_IMMUTABLE,
                        )
                        startActivityAndCollapse(pi)
                    } else {
                        @Suppress("DEPRECATION")
                        startActivityAndCollapse(openApp)
                    }
                }
            }
        }
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val phase = VpnStateBus.state.value.phase
        tile.state = when (phase) {
            ConnectionPhase.CONNECTED -> Tile.STATE_ACTIVE
            ConnectionPhase.CONNECTING, ConnectionPhase.DISCONNECTING -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = "Aimobix"
        tile.updateTile()
    }
}
