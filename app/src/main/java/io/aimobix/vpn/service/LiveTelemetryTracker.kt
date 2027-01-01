package io.aimobix.vpn.service

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class TelemetrySample(
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
    val pingMs: Long, // >0 = real RTT ms, 0 = not probed yet, -1 = timeout/failed
)

data class TelemetrySnapshot(
    val samples: List<TelemetrySample> = emptyList(),
    val currentRxBps: Long = 0L,
    val currentTxBps: Long = 0L,
    val peakRxBps: Long = 0L,
    val peakTxBps: Long = 0L,
    val currentPingMs: Long = 0L,
    val totalRxBytes: Long = 0L,
    val totalTxBytes: Long = 0L,
    val isActive: Boolean = false,
    val consecutivePingFailures: Int = 0,
) {
    val isStalled: Boolean get() = isActive && consecutivePingFailures >= 3
}

/** Outbound bytes alone do not prove that the VPN server is returning application data. */
internal fun hasInboundTraffic(inboundBytes: Long, minimumInboundBytes: Long): Boolean =
    inboundBytes >= minimumInboundBytes

/**
 * 100% REAL live traffic & latency sampler (ZERO simulated/fake numbers!).
 *  - Measures real byte deltas passing through Aimobix's own UID (`TrafficStats.getUidRxBytes`
 *    / `getUidTxBytes`), accurately reflecting every real spike, cruise, and drop to `0 KB/s`.
 *  - Measures real live RTT via HTTPS HEAD requests to independent connectivity-check providers.
 *    A bare TCP connect does not prove the tunnel can carry application data, so it never counts
 *    as a healthy probe (`-1` when every HTTPS canary fails).
 *  - Invokes [onStallDetected] when a connected method repeatedly fails live probes so the
 *    service can run method-specific recovery (Lantern DNS failover or a same-engine reconnect).
 */
object LiveTelemetryTracker {

    private const val MAX_SAMPLES = 36
    private const val SAMPLE_INTERVAL_MS = 1_000L
    // Gentle 12s fresh HTTPS ping; only real inbound app traffic suppresses a stall recovery.
    private const val PING_EVERY_TICKS = 12
    private const val STALL_THRESHOLD_FAILS = 5
    private const val ACTIVE_FLOW_BYTES_PER_SEC = 2_048L

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _snapshot = MutableStateFlow(TelemetrySnapshot())
    val snapshot: StateFlow<TelemetrySnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var job: Job? = null

    fun start(context: android.content.Context, probeAppRoute: Boolean = true, onStallDetected: (() -> Unit)? = null) {
        if (job?.isActive == true) return
        val uid = Process.myUid()
        job = scope.launch {
            val history = ArrayDeque<TelemetrySample>(MAX_SAMPLES)
            var prevRx = safeUidRx(uid)
            var prevTx = safeUidTx(uid)
            var prevAt = SystemClock.elapsedRealtime()
            val startRx = prevRx
            val startTx = prevTx
            var lastPingMs = 0L
            var peakRx = 0L
            var peakTx = 0L
            var tick = 0
            var pingFails = 0
            var stallNotified = false

            while (isActive) {
                delay(SAMPLE_INTERVAL_MS)
                val now = SystemClock.elapsedRealtime()
                val elapsedMs = (now - prevAt).coerceAtLeast(250L)
                val curRx = safeUidRx(uid)
                val curTx = safeUidTx(uid)

                val rxBps = (((curRx - prevRx).coerceAtLeast(0L)) * 1000L) / elapsedMs
                val txBps = (((curTx - prevTx).coerceAtLeast(0L)) * 1000L) / elapsedMs
                prevRx = curRx
                prevTx = curTx
                prevAt = now

                if (rxBps > peakRx) peakRx = rxBps
                if (txBps > peakTx) peakTx = txBps

                tick++
                // A large upload can be counted before the VPN server returns any packets.
                // Only inbound application data can suppress a failed-tunnel recovery.
                val activeFlow = hasInboundTraffic(rxBps, ACTIVE_FLOW_BYTES_PER_SEC)
                if (activeFlow && pingFails > 0) {
                    pingFails = 0
                    stallNotified = false
                }
                // Some engines must exclude this app's UID to prevent a routing loop.
                // Its direct-route RTT is not a measurement of the VPN tunnel.
                if (probeAppRoute && (tick == 1 || tick % PING_EVERY_TICKS == 0)) {
                    val measured = runCatching { VpnDataPathProbe.vpnLatency(context) }.getOrDefault(-1L)
                    if (!isActive) break
                    VpnStateBus.updatePingMs("proton", measured)
                    lastPingMs = measured
                    if (measured > 0L) {
                        pingFails = 0
                        stallNotified = false
                    } else if (!activeFlow) {
                        pingFails++
                        if (pingFails >= STALL_THRESHOLD_FAILS && !stallNotified) {
                            stallNotified = true
                            onStallDetected?.invoke()
                        }
                    }
                }

                if (!probeAppRoute) lastPingMs = VpnStateBus.state.value.lastPingMs
                if (history.size >= MAX_SAMPLES) history.removeFirst()
                history.addLast(TelemetrySample(rxBytesPerSec = rxBps, txBytesPerSec = txBps, pingMs = lastPingMs))

                _snapshot.value = TelemetrySnapshot(
                    samples = history.toList(),
                    currentRxBps = rxBps,
                    currentTxBps = txBps,
                    peakRxBps = peakRx,
                    peakTxBps = peakTx,
                    currentPingMs = lastPingMs,
                    totalRxBytes = (curRx - startRx).coerceAtLeast(0L),
                    totalTxBytes = (curTx - startTx).coerceAtLeast(0L),
                    isActive = true,
                    consecutivePingFailures = pingFails,
                )
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        _snapshot.value = _snapshot.value.copy(
            currentRxBps = 0L,
            currentTxBps = 0L,
            isActive = false,
            consecutivePingFailures = 0,
        )
    }

    private fun safeUidRx(uid: Int): Long {
        val v = runCatching { TrafficStats.getUidRxBytes(uid) }.getOrDefault(0L)
        return if (v == TrafficStats.UNSUPPORTED.toLong() || v < 0L) 0L else v
    }

    private fun safeUidTx(uid: Int): Long {
        val v = runCatching { TrafficStats.getUidTxBytes(uid) }.getOrDefault(0L)
        return if (v == TrafficStats.UNSUPPORTED.toLong() || v < 0L) 0L else v
    }

    /** Fresh HTTPS canary used before an automatic tunnel restart; TCP connect alone is not proof of data flow. */
    suspend fun probeTunnelDataPath(): Boolean = VpnDataPathProbe.verify(timeoutMs = 8_000L).isHealthy

    fun formatRate(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_048_576L -> String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSec / 1_048_576.0)
        bytesPerSec >= 1_024L -> String.format(java.util.Locale.US, "%.0f KB/s", bytesPerSec / 1_024.0)
        else -> "$bytesPerSec B/s"
    }
}
