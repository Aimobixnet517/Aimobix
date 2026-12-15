package io.aimobix.vpn.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Lightweight dual-mode tunnel health watchdog:
 *  1. Link presence: checks `NET_CAPABILITY_INTERNET` without requiring `VALIDATED`
 *     (congested mobile networks and OEM captive probes frequently drop VALIDATED while
 *     VPN traffic continues working normally).
 *  2. Uplink reachability recovery: because Aimobix excludes itself from the TUN, TCP probes
 *     observe the underlying physical carrier link; after consecutive failures on an apparently
 *     connected link, requests a fresh Lantern config fetch (with cooldown) so stale endpoints
 *     recover automatically without draining battery.
 */
internal class TunnelHealthWatchdog(
    context: Context,
    private val isTunnelActive: () -> Boolean,
    private val onRequestConfigRefresh: () -> Unit,
    private val onLinkStateChanged: (online: Boolean) -> Unit,
) {
    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    @Volatile
    private var lastRefreshAtMs: Long = 0L

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var lastReportedOnline: Boolean = true

    fun start() {
        stop()
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope
        consecutiveFailures = 0
        lastReportedOnline = hasInternetRoute()

        loopJob = newScope.launch {
            while (isActive) {
                delay(SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS)
                if (!isTunnelActive()) continue

                val online = hasInternetRoute()
                if (online != lastReportedOnline) {
                    lastReportedOnline = online
                    onLinkStateChanged(online)
                }
                if (!online) {
                    consecutiveFailures = 0
                    continue
                }

                if (probeAnyReachable()) {
                    consecutiveFailures = 0
                } else {
                    consecutiveFailures++
                    val now = SystemClock.elapsedRealtime()
                    val cooldownElapsed = now - lastRefreshAtMs >= SpeedConfigProfile.CONFIG_REFRESH_COOLDOWN_MS
                    if (consecutiveFailures >= SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD && cooldownElapsed) {
                        lastRefreshAtMs = now
                        consecutiveFailures = 0
                        Log.i(TAG, "Data path stalled across probes; requesting fresh config")
                        runCatching { onRequestConfigRefresh() }
                    }
                }
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        scope?.cancel()
        scope = null
        consecutiveFailures = 0
    }

    private fun hasInternetRoute(): Boolean {
        val manager = cm ?: return true
        return runCatching {
            val net = manager.activeNetwork ?: return false
            val caps = manager.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    private fun probeAnyReachable(): Boolean {
        for (host in SpeedConfigProfile.PROBE_HOSTS) {
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, 443), SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS)
                    true
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    companion object {
        private const val TAG = "TunnelHealthWatchdog"
    }
}
