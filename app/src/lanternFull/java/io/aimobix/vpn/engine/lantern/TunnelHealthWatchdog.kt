package io.aimobix.vpn.engine.lantern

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
import io.aimobix.vpn.engine.core.SpeedConfigProfile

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
    private val onRecoverNetwork: (reason: String) -> Unit,
    private val onStallDnsFailover: () -> Unit = {},
    private val onUnexpectedDisconnect: (reason: String) -> Unit,
    private val onRequestConfigRefresh: () -> Unit,
    private val onLinkStateChanged: (online: Boolean) -> Unit,
    private val onSlowThroughput: () -> Unit = {},
) {
    private var scope: CoroutineScope? = null
    private var loopJob: Job? = null

    private val httpClient = OkHttpClient.Builder()
        .connectionPool(okhttp3.ConnectionPool(2, 45, TimeUnit.SECONDS))
        .connectTimeout(SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val appUid: Int = android.os.Process.myUid()
    @Volatile private var lastTotalBytes: Long = -1L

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

    /** Consecutive 25s windows with real-but-slow traffic (see SLOW_SAMPLE_* constants). */
    @Volatile
    private var slowSampleCount: Int = 0

    /** Consecutive probes whose RTT exceeded [PING_CRITICAL_MS]. */
    @Volatile
    private var highPingCount: Int = 0

    fun start() {
        stop()
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope
        consecutiveFailures = 0
        slowSampleCount = 0
        lastReportedOnline = hasPhysicalRoute()

        loopJob = newScope.launch {
            AppLog.info(LogCategory.VPN, "Watchdog started (interval=${SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS}ms threshold=${SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD})")
            while (isActive) {
                delay(SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS)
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

                val currentBytes = currentUidTrafficBytes()
                val byteDelta = if (lastTotalBytes >= 0L && currentBytes >= lastTotalBytes) {
                    currentBytes - lastTotalBytes
                } else {
                    0L
                }
                if (currentBytes >= 0L) lastTotalBytes = currentBytes

                // Sustained-but-slow throughput guardian (Vc96): observes the user's OWN
                // traffic rate (zero extra bytes) — real activity at a frustrating rate for
                // minutes on end means the picked relay is congested, not idle or stalled.
                if (byteDelta in SpeedConfigProfile.SLOW_SAMPLE_MIN_BYTES..SpeedConfigProfile.SLOW_SAMPLE_MAX_BYTES) {
                    slowSampleCount++
                    if (slowSampleCount >= SpeedConfigProfile.SLOW_SAMPLE_TRIGGER) {
                        slowSampleCount = 0
                        val kbps = byteDelta * 8 / (SpeedConfigProfile.HEALTH_CHECK_INTERVAL_MS / 1000L) / 1000L
                        AppLog.warn(LogCategory.SPEED, "Sustained slow throughput (~${kbps}kbps) — requesting relay optimization")
                        runCatching { onSlowThroughput() }
                    }
                } else {
                    slowSampleCount = 0
                }

                val rttMs = probeTunnelRttMs()
                if (rttMs >= 0L) {
                    consecutiveFailures = 0
                    VpnStateBus.updatePingMs(rttMs)
                    probeCounter++
                    val quality = when {
                        rttMs <= PING_FAST_MS -> "fast"
                        rttMs <= PING_SLOW_MS -> "slow"
                        else -> "critical"
                    }
                    if (probeCounter <= 3 || probeCounter % 4 == 0 || rttMs > PING_SLOW_MS) {
                        AppLog.info(LogCategory.SPEED, "Tunnel ping: ${rttMs}ms ($quality)")
                    }
                    // A "successful" probe at multi-second RTT is NOT healthy: after two
                    // consecutive critical samples ask the bridge to re-optimize the relay
                    // (its own cooldown gate prevents flapping).
                    if (rttMs > PING_CRITICAL_MS) {
                        highPingCount++
                        if (highPingCount >= HIGH_PING_TRIGGER_COUNT) {
                            highPingCount = 0
                            AppLog.warn(
                                LogCategory.SPEED,
                                "Tunnel ping critical (${rttMs}ms) — requesting relay optimization",
                            )
                            runCatching { onSlowThroughput() }
                        }
                    } else {
                        highPingCount = 0
                    }
                } else if (byteDelta >= ACTIVE_TRAFFIC_BYPASS_BYTES) {
                    // Heavy download/upload saturated the probe socket — real bytes ARE flowing, do NOT restart!
                    consecutiveFailures = 0
                    AppLog.info(LogCategory.SPEED, "Probe busy but tunnel active (+${byteDelta / 1024}KB) — keeping stable")
                } else {
                    consecutiveFailures++
                    AppLog.warn(LogCategory.SPEED, "Tunnel probe failed ($consecutiveFailures/${SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD})")
                    val now = SystemClock.elapsedRealtime()
                    if (consecutiveFailures >= SpeedConfigProfile.HEALTH_FAILURE_THRESHOLD) {
                        if (now - lastRecoveryAtMs >= SpeedConfigProfile.TUNNEL_RESTART_COOLDOWN_MS) {
                            lastRecoveryAtMs = now
                            consecutiveFailures = 0
                            Log.i(TAG, "Data path stalled across probes; triggering DNS check & failover")
                            AppLog.warn(LogCategory.NET, "Watchdog stall -> checking active DNS & failover")
                            // Do NOT race onRecoverNetwork() simultaneously with DNS failover teardown
                            runCatching { onStallDnsFailover() }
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

    private fun currentUidTrafficBytes(): Long {
        val rx = android.net.TrafficStats.getUidRxBytes(appUid)
        val tx = android.net.TrafficStats.getUidTxBytes(appUid)
        return if (rx >= 0L && tx >= 0L) rx + tx else -1L
    }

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
        private const val ACTIVE_TRAFFIC_BYPASS_BYTES = 4_096L

        /** RTT quality bands for reporting + action (real values, no "healthy" on 5s pings). */
        private const val PING_FAST_MS = 300L
        private const val PING_SLOW_MS = 800L
        private const val PING_CRITICAL_MS = 1_500L
        private const val HIGH_PING_TRIGGER_COUNT = 2
    }
}
