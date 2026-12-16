package io.aimobix.vpn.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Self-healing tunnel watchdog tailored for cellular handovers, weak signal, and voice calls:
 *  1. Inspects `DefaultNetworkMonitor.physicalNetwork()` (NOT `cm.activeNetwork`, which points
 *     to our own VPN TUN once connected).
 *  2. Performs a real lightweight HTTPS 204 probe through the active tunnel so half-broken/stalled
 *     proxies (where TCP handshake succeeds but data freezes!) are caught immediately, AND logs
 *     live RTT ping ms to [AppLog] and [VpnStateBus].
 *  3. Triggers [onRecoverNetwork] on link restore or consecutive stalls, and invokes
 *     [onUnexpectedDisconnect] if the tunnel unexpectedly dropped while the user still wanted it up.
 */
internal class TunnelHealthWatchdog(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val isTunnelActive: () -> Boolean,
    private val isGamingMode: () -> Boolean = { false },
    private val onRecoverNetwork: (reason: String) -> Unit,
    private val onUnexpectedDisconnect: (reason: String) -> Unit,
    private val onRequestConfigRefresh: () -> Unit,
    private val onLinkStateChanged: (online: Boolean) -> Unit,
) {
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile
    private var lastRefreshAtMs: Long = 0L

    @Volatile
    private var lastRecoveryAtMs: Long = 0L

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var lastReportedOnline: Boolean = true

    @Volatile
    private var probeCounter: Int = 0

    fun start() {
        stop()
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope
        consecutiveFailures = 0
        lastReportedOnline = hasPhysicalRoute()

        loopJob = newScope.launch {
            AppLog.info(LogCategory.VPN, "Watchdog started (interval=${SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS}ms threshold=${SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD})")
            while (isActive) {
                val interval = if (isGamingMode()) {
                    SpeedConfigProfile.GAMING_HEALTH_CHECK_INTERVAL_MS
                } else {
                    SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS
                }
                delay(interval)
                val online = hasPhysicalRoute()
                if (online != lastReportedOnline) {
                    lastReportedOnline = online
                    onLinkStateChanged(online)
                    AppLog.info(LogCategory.NET, "Watchdog physical link -> ${if (online) "ONLINE" else "OFFLINE"}")
                    if (online) {
                        consecutiveFailures = 0
                        lastRecoveryAtMs = SystemClock.elapsedRealtime()
                        if (isTunnelActive()) {
                            runCatching { onRecoverNetwork("watchdog link restored") }
                        } else {
                            runCatching { onUnexpectedDisconnect("link returned while tunnel down") }
                        }
                        continue
                    }
                }
                if (!online) {
                    consecutiveFailures = 0
                    continue
                }

                if (!isTunnelActive()) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastRecoveryAtMs >= SpeedConfigProfile.TUNNEL_RESTART_COOLDOWN_MS) {
                        lastRecoveryAtMs = now
                        AppLog.warn(LogCategory.VPN, "Watchdog detected tunnel down on live uplink; triggering reconnect")
                        runCatching { onUnexpectedDisconnect("watchdog detected tunnel down") }
                    }
                    continue
                }

                val rttMs = probeTunnelRttMs()
                if (rttMs >= 0L) {
                    consecutiveFailures = 0
                    VpnStateBus.updatePingMs(rttMs)
                    probeCounter++
                    if (probeCounter <= 3 || probeCounter % 4 == 0) {
                        AppLog.info(LogCategory.SPEED, "Tunnel ping: ${rttMs}ms (healthy)")
                    }
                } else {
                    consecutiveFailures++
                    AppLog.warn(LogCategory.SPEED, "Tunnel probe failed ($consecutiveFailures/${SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD})")
                    val now = SystemClock.elapsedRealtime()
                    if (consecutiveFailures >= SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD) {
                        if (now - lastRecoveryAtMs >= SpeedConfigProfile.TUNNEL_RESTART_COOLDOWN_MS) {
                            lastRecoveryAtMs = now
                            consecutiveFailures = 0
                            Log.i(TAG, "Data path stalled across probes; resetting tunnel network")
                            AppLog.warn(LogCategory.NET, "Watchdog stall -> triggering network reset/recovery")
                            runCatching { onRecoverNetwork("watchdog probe stall") }
                        } else if (now - lastRefreshAtMs >= SpeedConfigProfile.CONFIG_REFRESH_COOLDOWN_MS) {
                            lastRefreshAtMs = now
                            consecutiveFailures = 0
                            AppLog.warn(LogCategory.SERVER, "Watchdog persistent stall -> refreshing Lantern config")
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

    /** Measures real HTTPS 204 round-trip latency through the active tunnel; falls back to TCP:443. */
    private fun probeTunnelRttMs(): Long {
        val urls = listOf(SpeedConfigProfile.HTTP_PROBE_URL, SpeedConfigProfile.HTTP_PROBE_FALLBACK_URL)
        for (url in urls) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .head()
                    .header("Cache-Control", "no-cache")
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    resp.code in 200..399
                }
            }.getOrDefault(false)
            if (ok) {
                return (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            }
        }
        for (host in SpeedConfigProfile.PROBE_HOSTS) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, 443), SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS)
                    true
                }
            }.getOrDefault(false)
            if (ok) {
                return (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            }
        }
        return -1L
    }

    companion object {
        private const val TAG = "TunnelHealthWatchdog"
    }
}
