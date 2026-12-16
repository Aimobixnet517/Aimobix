package io.aimobix.vpn.engine

import android.content.Context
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
 * Lightweight self-healing tunnel watchdog tailored for cellular handovers & phone calls:
 *  1. Inspects `DefaultNetworkMonitor.physicalNetwork()` (NOT `cm.activeNetwork`, which points
 *     to our own VPN TUN once connected).
 *  2. Immediately invokes [onRecoverNetwork] when the physical link transitions offline -> online
 *     (e.g., right after a voice call finishes or signal returns).
 *  3. When TCP probes stall across consecutive checks on a live uplink, first calls
 *     [onRecoverNetwork] (fast socket reset on the new carrier bearer) and only refreshes remote
 *     config if stalls persist past cooldown.
 */
internal class TunnelHealthWatchdog(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val isTunnelActive: () -> Boolean,
    private val onRecoverNetwork: (reason: String) -> Unit,
    private val onRequestConfigRefresh: () -> Unit,
    private val onLinkStateChanged: (online: Boolean) -> Unit,
) {
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    @Volatile
    private var lastRefreshAtMs: Long = 0L

    @Volatile
    private var lastRecoveryAtMs: Long = 0L

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var lastReportedOnline: Boolean = true

    fun start() {
        stop()
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope
        consecutiveFailures = 0
        lastReportedOnline = hasPhysicalRoute()

        loopJob = newScope.launch {
            while (isActive) {
                delay(SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS)
                if (!isTunnelActive()) continue

                val online = hasPhysicalRoute()
                if (online != lastReportedOnline) {
                    lastReportedOnline = online
                    onLinkStateChanged(online)
                    if (online) {
                        consecutiveFailures = 0
                        lastRecoveryAtMs = SystemClock.elapsedRealtime()
                        Log.i(TAG, "Physical link restored; triggering tunnel network reset")
                        runCatching { onRecoverNetwork("watchdog link restored") }
                        continue
                    }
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
                    if (consecutiveFailures >= SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD) {
                        if (now - lastRecoveryAtMs >= SpeedConfigProfile.TUNNEL_RESTART_COOLDOWN_MS) {
                            lastRecoveryAtMs = now
                            consecutiveFailures = 0
                            Log.i(TAG, "Data path stalled across probes; resetting tunnel network")
                            runCatching { onRecoverNetwork("watchdog probe stall") }
                        } else if (now - lastRefreshAtMs >= SpeedConfigProfile.CONFIG_REFRESH_COOLDOWN_MS) {
                            lastRefreshAtMs = now
                            consecutiveFailures = 0
                            Log.i(TAG, "Data path still stalled; requesting fresh config")
                            runCatching { onRequestConfigRefresh() }
                        }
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

    private fun hasPhysicalRoute(): Boolean =
        DefaultNetworkMonitor.physicalNetwork() != null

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
