package io.aimobix.vpn.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

/**
 * Holds a lightweight partial CPU wake lock and low-latency Wi-Fi lock strictly while a VPN
 * tunnel is active so Android 14–16 Doze & radio power-save coalescing do NOT periodically
 * throttle throughput/ping every few minutes.
 *
 * Always call [release] on disconnect, revoke, error, and `onDestroy`.
 */
class TunnelPowerLock(private val tag: String) {

    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var wifiLock: WifiManager.WifiLock? = null

    fun acquire(context: Context) {
        val appCtx = context.applicationContext
        synchronized(this) {
            if (wakeLock?.isHeld != true) {
                runCatching {
                    val pm = appCtx.getSystemService(PowerManager::class.java)
                    val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aimobix:$tag")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    wakeLock = wl
                }
            }
            if (wifiLock?.isHeld != true) {
                runCatching {
                    val wm = appCtx.getSystemService(WifiManager::class.java)
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    val wl = wm?.createWifiLock(mode, "aimobix:$tag")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    wifiLock = wl
                }
            }
        }
    }

    fun release() {
        synchronized(this) {
            runCatching {
                wakeLock?.let { if (it.isHeld) it.release() }
            }
            wakeLock = null
            runCatching {
                wifiLock?.let { if (it.isHeld) it.release() }
            }
            wifiLock = null
        }
    }
}
