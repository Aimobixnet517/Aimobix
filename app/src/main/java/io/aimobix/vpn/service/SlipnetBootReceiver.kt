package io.aimobix.vpn.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.aimobix.vpn.engine.slipnet.SlipnetEngine
import io.aimobix.vpn.engine.slipnet.SlipnetStore
import io.aimobix.vpn.model.LogCategory

/**
 * «Auto-connect on boot» for SlipNet (upstream parity). Starts the VPN service with
 * the SlipNet method after boot when the user enabled the toggle in SlipNet settings.
 *
 * Safety notes:
 *  - The VPN consent (VpnService.prepare) persists once the user granted it, so the
 *    TUN can be established without a UI. If consent is missing, the service fails
 *    cleanly with an error state instead of anything silent or destructive.
 *  - Nothing is started unless the user explicitly enabled the toggle; default is off.
 *  - If the device boots before networking is up, the existing engine start pipeline
 *    retries a failed first connect (MAX_START_RETRIES) and surfaces the error.
 */
class SlipnetBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val enabled = runCatching { SlipnetStore.loadSettings(context).autoConnectOnBoot }.getOrDefault(false)
        if (!enabled) {
            AppLog.info(LogCategory.SLIPNET, "Boot: SlipNet auto-connect disabled; not starting")
            return
        }
        AppLog.info(LogCategory.SLIPNET, "Boot: SlipNet auto-connect enabled; starting tunnel")
        runCatching { AimobixVpnService.start(context, SlipnetEngine.ID) }
            .onFailure { AppLog.warn(LogCategory.SLIPNET, "Boot auto-connect failed: ${it.message}") }
    }
}
