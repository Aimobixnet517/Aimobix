package io.aimobix.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import io.aimobix.vpn.MainActivity
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.proton.ProtonRelayRecoveryPolicy
import io.aimobix.vpn.engine.proton.ProtonSession
import io.aimobix.vpn.engine.proton.ProtonStealthRelay
import io.aimobix.vpn.security.SecureVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.util.concurrent.TimeUnit

/**
 * Isolated OS-process (`android:process=":proton"`) host for Proton VPN's WireGuard + Stealth engine.
 *
 * Key guarantees:
 *  - Isolates `libwg-go.so` strictly away from Lantern's `libgojni.so` (zero Go signal collisions).
 *  - Uses [ProtonStealthRelay] to bind outbound sockets to the real non-VPN physical [android.net.Network]
 *    and race Proton Stealth (`TLS/TCP 443` with TunSafe 2-byte framing) over IPv6 (`EntryIPv6`) and IPv4
 *    alongside plain WireGuard UDP — defeating Iran's IPv4 handshake-reply blackhole.
 *  - Stays strictly in `STATE_CONNECTING` until real WireGuard data AND HTTPS `204`/`trace` pass.
 *  - Cancels active OkHttp calls and closes the relay immediately on Disconnect (zero post-stop zombies).
 */
class ProtonTunnelService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val opMutex = Mutex()

    private val probeClient = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(2_500, TimeUnit.MILLISECONDS)
        .readTimeout(2_500, TimeUnit.MILLISECONDS)
        .writeTimeout(2_500, TimeUnit.MILLISECONDS)
        .callTimeout(3_500, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile private var backend: GoBackend? = null
    @Volatile private var activeRelay: ProtonStealthRelay? = null
    @Volatile private var activeProbeCall: Call? = null
    @Volatile private var tunnelUp: Boolean = false
    @Volatile private var statsJob: Job? = null
    @Volatile private var cancelAttempt: Boolean = false
    @Volatile private var activeLocation: String = ""
    @Volatile private var activeDetail: String = ""
    private val powerLock = TunnelPowerLock("proton_wakelock")

    private val wgTunnel = object : Tunnel {
        override fun getName(): String = "aimobix_proton"
        override fun onStateChange(newState: Tunnel.State) {
            tunnelUp = newState == Tunnel.State.UP
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_STOP
        when (action) {
            ACTION_START, ACTION_RELOAD -> {
                val location = intent?.getStringExtra(EXTRA_LOCATION).orEmpty()
                val detail = intent?.getStringExtra(EXTRA_DETAIL).orEmpty()
                val isReload = action == ACTION_RELOAD
                cancelAttempt = false
                promoteForeground(location.ifBlank { "Proton VPN" })
                serviceScope.launch {
                    startOrReloadTunnel(location, detail, isReload)
                }
            }
            ACTION_STOP -> {
                abortInFlightNow()
                serviceScope.launch { stopTunnelAndSelf() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        abortInFlightNow()
        serviceScope.launch { stopTunnelAndSelf() }
        super.onRevoke()
    }

    override fun onDestroy() {
        abortInFlightNow()
        statsJob?.cancel()
        statsJob = null
        closeActiveRelay()
        powerLock.release()
        runCatching {
            if (tunnelUp) backend?.setState(wgTunnel, Tunnel.State.DOWN, null)
        }
        tunnelUp = false
        clearActiveConfigFile(this)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun abortInFlightNow() {
        cancelAttempt = true
        runCatching { activeProbeCall?.cancel() }
        activeProbeCall = null
        runCatching { probeClient.dispatcher.cancelAll() }
        closeActiveRelay()
    }

    private fun closeActiveRelay() {
        val r = activeRelay
        activeRelay = null
        runCatching { r?.close() }
    }

    private suspend fun startOrReloadTunnel(fallbackLocation: String, fallbackDetail: String, isReload: Boolean) {
        opMutex.withLock {
            try {
                val candidates = readCandidates(this, fallbackLocation, fallbackDetail)
                if (candidates.isEmpty()) {
                    throw IllegalStateException("Proton config missing — please tap Connect again")
                }
                // Every server was previously tested on only the saved/default UDP port. Keep
                // the user's transport/IP settings intact, but give the primary endpoint one
                // extra attempt on Proton's alternate WireGuard UDP port (normally 443).
                val alternatePortRetry = alternateUdpPortRecoveryCandidate(candidates)
                val attemptCandidates = if (alternatePortRetry == null) candidates else candidates + alternatePortRetry

                val goBackend = backend ?: GoBackend(applicationContext).also { backend = it }
                var sawAnyRx = false
                var sawAnyData = false
                var lastFailureMsg = ""
                var observedPhysicalIpv6: Boolean? = null

                for ((index, cand) in attemptCandidates.withIndex()) {
                    if (cancelAttempt) return@withLock
                    if (index == candidates.size && alternatePortRetry != null) {
                        emitLog(
                            "Configured Proton routes produced no data; retrying ${cand.label} on UDP port ${cand.port} with the selected transport/IP mode unchanged",
                            isWarn = true,
                        )
                    }
                    val modeLabel = when (cand.transportMode) {
                        "stealth" -> "Stealth"
                        "udp" -> "UDP"
                        else -> if (cand.entryIpv6.isNotBlank()) "Stealth+IPv6" else "Auto"
                    }
                    val stepDetail = "Testing ${cand.label} ($modeLabel)…"
                    if (!isReload) {
                        emitState(STATE_CONNECTING, cand.location, stepDetail, "")
                    }
                    promoteForeground(cand.location.ifBlank { "Proton VPN" })

                    // Tear down prior attempt cleanly BEFORE querying the physical (non-VPN) Network!
                    closeActiveRelay()
                    runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                    tunnelUp = false
                    if (index > 0) delay(180L)
                    if (cancelAttempt) return@withLock

                    // Start pure-Kotlin Stealth/UDP race relay on the real underlying physical network BEFORE GoBackend UP.
                    var relay: ProtonStealthRelay? = null
                    var effectiveConf = cand.wgConf
                    if (cand.useRelay && (cand.entryIp.isNotBlank() || cand.entryIpv6.isNotBlank())) {
                        val r = ProtonStealthRelay(
                            context = this,
                            entryIpv4 = cand.entryIp,
                            entryIpv6 = cand.entryIpv6,
                            wgPort = cand.port.takeIf { it > 0 } ?: 51820,
                            transportMode = cand.transportMode,
                            ipMode = cand.ipMode,
                            onLog = { msg, warn -> emitLog(msg, warn) },
                        )
                        observedPhysicalIpv6 = r.hasDeviceV6
                        if (r.enabledLanes.isEmpty()) {
                            r.close()
                            lastFailureMsg = "No compatible IP/transport lane (${r.lastNote})"
                            emitLog("Skipping ${cand.label}: $lastFailureMsg", isWarn = true)
                            continue
                        }
                        r.start()
                        relay = r
                        activeRelay = r
                        effectiveConf = rewriteEndpoint(cand.wgConf, "127.0.0.1:${r.localPort}")
                        emitLog(
                            "WG UP try ${cand.label} (${index + 1}/${attemptCandidates.size}) UDP=${cand.port} via relay 127.0.0.1:${r.localPort} lanes=${r.enabledLanes.joinToString(",") { it.id }}"
                        )
                    } else {
                        emitLog("WG UP direct try ${cand.label} port=${cand.port} (${index + 1}/${attemptCandidates.size})")
                    }

                    val parsed = try {
                        Config.parse(BufferedReader(StringReader(effectiveConf)))
                    } catch (t: Throwable) {
                        closeActiveRelay()
                        lastFailureMsg = describeFailure(t)
                        emitLog("Config parse failed for ${cand.label}: $lastFailureMsg", isWarn = true)
                        continue
                    }

                    try {
                        goBackend.setState(wgTunnel, Tunnel.State.UP, parsed)
                    } catch (t: Throwable) {
                        closeActiveRelay()
                        lastFailureMsg = describeFailure(t)
                        emitLog("WG setState(UP) failed ${cand.label}: $lastFailureMsg", isWarn = true)
                        writeLastProtonError(this, t)
                        if (t is BackendException && t.reason == BackendException.Reason.VPN_NOT_AUTHORIZED) {
                            break
                        }
                        continue
                    }

                    var verified = verifyHandshakeAndDataFlow(
                        goBackend = goBackend,
                        cand = cand,
                        relay = relay,
                        isReload = isReload,
                        onRxSeen = { sawAnyRx = true },
                        onDataSeen = { sawAnyData = true },
                    )
                    // If real data passed WireGuard yet HTTPS timed out and MTU > 1280, retry once at safe MTU=1280.
                    if (!verified.first && !cancelAttempt && verified.third.contains("HTTPS data probe failed")) {
                        val safeConf = forceSafeMtu1280(effectiveConf)
                        if (safeConf != null) {
                            emitLog("Retrying ${cand.label} with safe MTU=1280…", isWarn = true)
                            runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                            tunnelUp = false
                            delay(180L)
                            val reparsed = runCatching { Config.parse(BufferedReader(StringReader(safeConf))) }.getOrNull()
                            if (reparsed != null && runCatching { goBackend.setState(wgTunnel, Tunnel.State.UP, reparsed) }.isSuccess) {
                                verified = verifyHandshakeAndDataFlow(
                                    goBackend = goBackend,
                                    cand = cand,
                                    relay = relay,
                                    isReload = isReload,
                                    onRxSeen = { sawAnyRx = true },
                                    onDataSeen = { sawAnyData = true },
                                )
                            }
                        }
                    }
                    if (cancelAttempt) {
                        closeActiveRelay()
                        runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                        tunnelUp = false
                        return@withLock
                    }

                    if (verified.first) {
                        tunnelUp = true
                        powerLock.acquire(this)
                        val laneTag = relay?.winningLaneId?.takeIf { it.isNotBlank() } ?: "direct:${cand.port}"
                        activeLocation = cand.location
                        activeDetail = "${cand.label} • $laneTag (${verified.second}ms)"
                        promoteForeground(cand.location.ifBlank { "Proton VPN" })
                        emitState(STATE_CONNECTED, cand.location, activeDetail, "", workingPort = cand.port, workingTag = cand.tag)
                        startStatsLoop(goBackend)
                        return@withLock
                    } else {
                        lastFailureMsg = verified.third
                        closeActiveRelay()
                        runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                        tunnelUp = false
                    }
                }

                val finalError = protonConnectionFailureMessage(
                    candidates = attemptCandidates,
                    sawAnyRx = sawAnyRx,
                    sawAnyData = sawAnyData,
                    physicalIpv6Available = observedPhysicalIpv6,
                    alternateUdpPortRetried = alternatePortRetry != null,
                    lastFailureMsg = lastFailureMsg,
                )
                closeActiveRelay()
                tunnelUp = false
                if (!isReload) {
                    clearActiveConfigFile(this)
                    emitState(STATE_ERROR, "", "", finalError)
                    stopForegroundCompat()
                    stopSelf()
                } else {
                    emitState(STATE_ERROR, activeLocation, activeDetail, finalError)
                }
            } catch (t: Throwable) {
                val msg = describeFailure(t)
                writeLastProtonError(this, t)
                closeActiveRelay()
                tunnelUp = false
                if (!isReload) {
                    clearActiveConfigFile(this)
                    emitState(STATE_ERROR, "", "", msg)
                    stopForegroundCompat()
                    stopSelf()
                } else {
                    emitState(STATE_ERROR, activeLocation, activeDetail, msg)
                }
            }
        }
    }

    /**
     * Proves the tunnel ACTUALLY carries real encrypted payload + HTTPS end-to-end.
     * Crucially: when a [ProtonStealthRelay] is active, we do NOT break early on a lone
     * handshake reply (`rx == 92B` from an IPv4 blackhole) — we wait for `relay.dataSeen`
     * (real WG `type==4 && size>32`) so `V6` Stealth finishes winning cleanly!
     */
    private suspend fun verifyHandshakeAndDataFlow(
        goBackend: GoBackend,
        cand: Candidate,
        relay: ProtonStealthRelay?,
        isReload: Boolean,
        onRxSeen: () -> Unit,
        onDataSeen: () -> Unit,
    ): Triple<Boolean, Int, String> {
        val kickJob = serviceScope.launch {
            // Send lightweight raw-IP probes to provoke Noise_IK handshake + data immediately.
            delay(120L)
            repeat(3) {
                if (cancelAttempt || !isActive) return@launch
                runCatching {
                    java.net.Socket().use { s ->
                        s.soTimeout = 1_100
                        s.connect(java.net.InetSocketAddress("1.1.1.1", 443), 1_100)
                    }
                }
                delay(650L)
            }
        }

        val startAt = SystemClock.elapsedRealtime()
        // For relay attempts, allow one WireGuard initiation retransmission and a reply window;
        // the shorter deadline closed the relay as its replacement dial wave became usable.
        val maxDeadline = startAt + if (relay != null) {
            ProtonRelayRecoveryPolicy.RELAY_VERIFY_TIMEOUT_MS
        } else {
            HANDSHAKE_WAIT_MS
        }
        var handshakeLogged = false
        var handshakeAt = 0L
        var gotRealData = false
        var gotAnyRx = false

        while (SystemClock.elapsedRealtime() < maxDeadline && !cancelAttempt) {
            val stats = runCatching { goBackend.getStatistics(wgTunnel) }.getOrNull()
            val rx = stats?.totalRx() ?: 0L
            if (rx > 0L && !gotAnyRx) {
                gotAnyRx = true
                onRxSeen()
            }
            if (relay != null) {
                if (relay.handshakeSeen && !handshakeLogged) {
                    handshakeLogged = true
                    handshakeAt = SystemClock.elapsedRealtime()
                    emitLog("WG handshake seen on ${cand.label} — waiting for real WG data packet…")
                }
                if (relay.dataSeen) {
                    gotRealData = true
                    onDataSeen()
                    break
                }
                // After handshake reply arrives, give competing Stealth lanes 3.5s to return real data.
                if (handshakeLogged && SystemClock.elapsedRealtime() - handshakeAt > 3_500L) {
                    break
                }
            } else {
                if (rx > 0L) {
                    gotAnyRx = true
                    gotRealData = rx > 148L
                    if (gotRealData) onDataSeen()
                    break
                }
            }
            delay(200L)
        }
        kickJob.cancel()
        if (cancelAttempt) return Triple(false, 0, "Cancelled")

        val stats = runCatching { goBackend.getStatistics(wgTunnel) }.getOrNull()
        val tx = stats?.totalTx() ?: 0L
        val rx = stats?.totalRx() ?: 0L
        val laneSummary = relay?.winningLaneId?.takeIf { it.isNotBlank() } ?: (if (relay != null) "none" else "direct:${cand.port}")

        if (!gotAnyRx && relay?.handshakeSeen != true) {
            emitLog("No WG rx on ${cand.label} (tx=${tx}B rx=${rx}B up=${relay?.totalUpPackets ?: 0} down=${relay?.totalDownPackets ?: 0})", isWarn = true)
            return Triple(false, 0, "No WireGuard reply on ${cand.label}")
        }
        if (relay != null && !gotRealData) {
            emitLog("Handshake-only blackhole on ${cand.label} (tx=${tx}B rx=${rx}B lane=$laneSummary dataSeen=false)", isWarn = true)
            return Triple(false, 0, "Handshake reply only, data blocked on ${cand.label}")
        }

        emitLog("Real WG data OK on ${cand.label} (lane=$laneSummary tx=${tx}B rx=${rx}B) — verifying HTTPS…")
        if (!isReload) {
            emitState(STATE_CONNECTING, cand.location, "Verifying live traffic ($laneSummary)…", "")
        }

        val rtt = probeHttpsOnce()
        if (rtt > 0) {
            emitLog("Tunnel verified OK on ${cand.label} (lane=$laneSummary, ${rtt}ms)")
            return Triple(true, rtt, "")
        }
        val statsAfter = runCatching { goBackend.getStatistics(wgTunnel) }.getOrNull()
        emitLog(
            "HTTPS probe failed on ${cand.label} (lane=$laneSummary tx=${statsAfter?.totalTx() ?: 0L}B rx=${statsAfter?.totalRx() ?: 0L}B)",
            isWarn = true,
        )
        return Triple(false, 0, "HTTPS data probe failed")
    }

    /** Tight single-pass HTTPS verification (max ~8s, immediately cancellable on Disconnect). */
    private fun probeHttpsOnce(): Int {
        val urls = listOf(
            "https://1.1.1.1/cdn-cgi/trace",
            "https://cp.cloudflare.com/generate_204",
        )
        for (u in urls) {
            if (cancelAttempt) return -1
            val t0 = SystemClock.elapsedRealtime()
            val req = Request.Builder().url(u).header("Cache-Control", "no-cache").get().build()
            val call = probeClient.newCall(req)
            activeProbeCall = call
            val result = runCatching {
                call.execute().use { resp -> resp.code }
            }
            activeProbeCall = null
            if (cancelAttempt) return -1
            val code = result.getOrNull()
            val ms = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
            if (code != null && code in listOf(200, 204, 301, 302)) {
                emitLog("HTTPS OK $u ($code, ${ms}ms)")
                return ms
            } else {
                val reason = result.exceptionOrNull()?.let { "${it::class.java.simpleName}: ${it.message.orEmpty().take(60)}" }
                    ?: "HTTP $code"
                emitLog("HTTPS fail $u -> $reason", isWarn = true)
            }
        }
        if (cancelAttempt) return -1
        val t0 = SystemClock.elapsedRealtime()
        val ok = runCatching {
            java.net.Socket().use { s ->
                s.soTimeout = 2_000
                s.connect(java.net.InetSocketAddress("1.1.1.1", 443), 2_000)
            }
            true
        }.getOrDefault(false)
        if (ok && !cancelAttempt) {
            val ms = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
            emitLog("TCP/443 fallback OK 1.1.1.1 (${ms}ms)")
            return ms
        }
        return -1
    }

    private fun rewriteEndpoint(conf: String, newEndpoint: String): String {
        val regex = Regex("""(?im)^(\s*Endpoint\s*=\s*)(.+)$""")
        return regex.replace(conf) { m -> "${m.groupValues[1]}$newEndpoint" }
    }

    private fun forceSafeMtu1280(conf: String): String? {
        val regex = Regex("""(?im)^(\s*MTU\s*=\s*)(\d+)""")
        val match = regex.find(conf) ?: return null
        val cur = match.groupValues[2].toIntOrNull() ?: return null
        if (cur <= 1280) return null
        return regex.replace(conf) { m -> "${m.groupValues[1]}1280" }
    }

    private suspend fun stopTunnelAndSelf() {
        opMutex.withLock {
            statsJob?.cancel()
            statsJob = null
            abortInFlightNow()
            powerLock.release()
            runCatching {
                backend?.setState(wgTunnel, Tunnel.State.DOWN, null)
            }
            tunnelUp = false
            activeLocation = ""
            activeDetail = ""
            clearActiveConfigFile(this)
            emitState(STATE_DISCONNECTED, "", "", "")
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun startStatsLoop(goBackend: GoBackend) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            while (isActive && tunnelUp && !cancelAttempt) {
                runCatching {
                    val stats = goBackend.getStatistics(wgTunnel)
                    val intent = Intent(BROADCAST_STATE).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_STATE, STATE_STATS)
                        putExtra(EXTRA_RX_BYTES, stats.totalRx())
                        putExtra(EXTRA_TX_BYTES, stats.totalTx())
                    }
                    sendBroadcast(intent)
                }
                delay(1_500L)
            }
        }
    }

    private fun emitLog(msg: String, isWarn: Boolean = false) {
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, STATE_LOG)
            putExtra(EXTRA_DETAIL, msg)
            putExtra(EXTRA_ERROR, if (isWarn) "warn" else "info")
        }
        sendBroadcast(intent)
    }

    private fun emitState(state: String, location: String, detail: String, error: String, workingPort: Int = 0, workingTag: String = "") {
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_LOCATION, location)
            putExtra(EXTRA_DETAIL, detail)
            putExtra(EXTRA_ERROR, error)
            if (workingPort > 0) putExtra(EXTRA_WORKING_PORT, workingPort)
            if (workingTag.isNotBlank()) putExtra(EXTRA_WORKING_TAG, workingTag)
        }
        sendBroadcast(intent)
    }

    private fun describeFailure(t: Throwable): String = when (t) {
        is BackendException -> when (t.reason) {
            BackendException.Reason.VPN_NOT_AUTHORIZED -> "VPN permission not granted"
            BackendException.Reason.TUN_CREATION_ERROR -> "Could not create WireGuard TUN interface"
            BackendException.Reason.GO_ACTIVATION_ERROR_CODE -> "WireGuard activation failed"
            BackendException.Reason.UNABLE_TO_START_VPN -> "Could not start Proton tunnel service"
            BackendException.Reason.DNS_RESOLUTION_FAILURE -> "Could not resolve Proton server hostname"
            BackendException.Reason.TUNNEL_MISSING_CONFIG -> "Proton tunnel config is missing"
            else -> t.reason?.name ?: (t.message ?: "WireGuard error")
        }
        else -> t.message?.take(220) ?: t::class.java.simpleName
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            if (mgr.getNotificationChannel(AimobixVpnService.CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        AimobixVpnService.CHANNEL_ID,
                        getString(R.string.vpn_notification_channel),
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        setShowBadge(false)
                        enableVibration(false)
                    }
                )
            }
        }
    }

    private fun buildNotification(subtitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, AimobixVpnService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(subtitle)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun promoteForeground(subtitle: String) {
        val notif = buildNotification(subtitle)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, fgType)
        }.onFailure {
            runCatching { startForeground(NOTIFICATION_ID, notif) }
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    data class Candidate(
        val label: String,
        val location: String,
        val port: Int,
        val wgConf: String,
        val entryIp: String = "",
        val entryIpv6: String = "",
        val transportMode: String = "auto",
        val ipMode: String = "auto",
        val useRelay: Boolean = true,
        val tag: String = "",
    )

    companion object {
        const val ACTION_START = "io.aimobix.vpn.proton.ACTION_START"
        const val ACTION_RELOAD = "io.aimobix.vpn.proton.ACTION_RELOAD"
        const val ACTION_STOP = "io.aimobix.vpn.proton.ACTION_STOP"
        const val BROADCAST_STATE = "io.aimobix.vpn.proton.BROADCAST_STATE"

        const val EXTRA_STATE = "state"
        const val EXTRA_LOCATION = "location"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_ERROR = "error"
        const val EXTRA_WORKING_PORT = "working_port"
        const val EXTRA_WORKING_TAG = "working_tag"
        const val EXTRA_RX_BYTES = "rx_bytes"
        const val EXTRA_TX_BYTES = "tx_bytes"

        const val STATE_CONNECTING = "connecting"
        const val STATE_CONNECTED = "connected"
        const val STATE_DISCONNECTED = "disconnected"
        const val STATE_ERROR = "error"
        const val STATE_STATS = "stats"
        const val STATE_LOG = "log"

        /**
         * Builds one bounded recovery attempt for blocked common WireGuard UDP ports. It keeps
         * the chosen transport/IP mode and server intact; only the official WG UDP port changes.
         */
        internal fun alternateUdpPortRecoveryCandidate(candidates: List<Candidate>): Candidate? {
            val primary = candidates.firstOrNull { candidate ->
                candidate.useRelay &&
                    !candidate.transportMode.equals("stealth", ignoreCase = true) &&
                    (candidate.entryIp.isNotBlank() || candidate.entryIpv6.isNotBlank()) &&
                    (!candidate.ipMode.equals("ipv6", ignoreCase = true) || candidate.entryIpv6.isNotBlank())
            } ?: return null

            val preferredAlternates = listOf(443, 4500, 1224, 500, 88, 51820)
            val alternatePort = preferredAlternates.firstOrNull { port ->
                port != primary.port &&
                    port in ProtonSession.OFFICIAL_WG_PORTS &&
                    candidates.none { it.tag == primary.tag && it.port == port }
            } ?: return null

            return primary.copy(
                label = "${primary.label} (UDP $alternatePort retry)",
                port = alternatePort,
            )
        }

        /** Produces a cause-specific Proton error instead of always blaming a missing IPv6 sync. */
        internal fun protonConnectionFailureMessage(
            candidates: List<Candidate>,
            sawAnyRx: Boolean,
            sawAnyData: Boolean,
            physicalIpv6Available: Boolean?,
            alternateUdpPortRetried: Boolean,
            lastFailureMsg: String,
        ): String {
            if (lastFailureMsg.contains("permission", ignoreCase = true)) return lastFailureMsg
            if (sawAnyData) {
                return "Proton carried encrypted data, but HTTPS verification timed out. Try another country or set MTU to 1280."
            }

            val relayCandidates = candidates.filter { it.useRelay }
            val hasEntryIpv6 = relayCandidates.any { it.entryIpv6.isNotBlank() }
            if (sawAnyRx) {
                val nextStep = when {
                    relayCandidates.isEmpty() -> "Check the imported Proton config and try another network."
                    !hasEntryIpv6 -> "Try Auto/another transport, tap Sync IPv6 if the tested configs lack EntryIPv6, or use Lantern."
                    else -> "Try Auto/another transport or use Lantern."
                }
                return "The Proton server answered the WireGuard handshake but returned no data. $nextStep"
            }

            val attemptedEntryIpv6 = relayCandidates.any {
                !it.ipMode.equals("ipv4", ignoreCase = true) && it.entryIpv6.isNotBlank()
            }
            return when {
                relayCandidates.isEmpty() ->
                    "No WireGuard reply was received. Check the imported Proton config and endpoint, or try another network."
                !hasEntryIpv6 ->
                    "No EntryIPv6 address was available in the tested Proton configs. Tap Method Settings → Sync IPv6, then retry."
                !attemptedEntryIpv6 ->
                    "Proton has cached EntryIPv6 endpoints, but the selected IP mode excluded them. Choose Auto or IPv6 in Method Settings, then retry."
                physicalIpv6Available == false ->
                    "Proton has EntryIPv6 endpoints, but this network has no usable IPv6 route. Set IP mode to Auto/IPv4 or switch networks."
                else -> buildString {
                    append("No WireGuard reply was received from the tested Proton IPv4/IPv6 endpoints.")
                    if (alternateUdpPortRetried) append(" An alternate UDP port was also tested.")
                    append(" Refresh Proton configs or try another transport mode/network.")
                }
            }
        }

        private const val NOTIFICATION_ID = 1002
        private const val ACTIVE_WG_FILE = ".active_wg.enc"
        private const val ERROR_FILE = "last_proton_error.txt"
        private const val HANDSHAKE_WAIT_MS = 3_500L

        private fun activeConfigFile(context: Context): File =
            File(File(context.filesDir, "proton").apply { mkdirs() }, ACTIVE_WG_FILE)

        fun writeCandidatesFile(context: Context, candidates: List<Candidate>) {
            val arr = JSONArray()
            for (c in candidates) {
                arr.put(
                    JSONObject()
                        .put("label", c.label)
                        .put("location", c.location)
                        .put("port", c.port)
                        .put("wgConf", c.wgConf)
                        .put("entryIp", c.entryIp)
                        .put("entryIpv6", c.entryIpv6)
                        .put("transportMode", c.transportMode)
                        .put("ipMode", c.ipMode)
                        .put("useRelay", c.useRelay)
                        .put("tag", c.tag)
                )
            }
            val f = activeConfigFile(context)
            f.writeText(SecureVault.encrypt(arr.toString()), Charsets.UTF_8)
            SecureVault.restrictFilePermissions(f)
        }

        private fun readCandidates(
            context: Context,
            fallbackLocation: String,
            fallbackDetail: String,
        ): List<Candidate> {
            val f = activeConfigFile(context)
            if (!f.exists()) return emptyList()
            val raw = runCatching { SecureVault.decrypt(f.readText(Charsets.UTF_8)) }.getOrDefault("")
            if (raw.isBlank()) return emptyList()
            if (raw.trimStart().startsWith("[")) {
                return runCatching {
                    val arr = JSONArray(raw)
                    buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val conf = o.optString("wgConf")
                            if (conf.isBlank()) continue
                            add(
                                Candidate(
                                    label = o.optString("label").ifBlank { fallbackDetail.ifBlank { "Proton" } },
                                    location = o.optString("location").ifBlank { fallbackLocation },
                                    port = o.optInt("port", 51820),
                                    wgConf = conf,
                                    entryIp = o.optString("entryIp"),
                                    entryIpv6 = o.optString("entryIpv6"),
                                    transportMode = o.optString("transportMode", "auto"),
                                    ipMode = o.optString("ipMode", "auto"),
                                    useRelay = o.optBoolean("useRelay", false),
                                    tag = o.optString("tag"),
                                )
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }
            return listOf(Candidate(fallbackDetail.ifBlank { "Proton" }, fallbackLocation, 51820, raw, useRelay = false))
        }

        fun clearActiveConfigFile(context: Context) {
            runCatching { activeConfigFile(context).delete() }
        }

        private fun writeLastProtonError(context: Context, t: Throwable) {
            runCatching {
                val f = File(context.filesDir, ERROR_FILE)
                val msg = SecureVault.redactSensitive(
                    "${t::class.java.simpleName}: ${t.message ?: ""}\n${t.stackTraceToString().take(2000)}"
                )
                f.writeText(msg, Charsets.UTF_8)
                SecureVault.restrictFilePermissions(f)
            }
        }

        fun startWithCandidates(
            context: Context,
            candidates: List<Candidate>,
            location: String,
            detail: String,
            reload: Boolean = false,
        ) {
            writeCandidatesFile(context, candidates)
            val intent = Intent(context, ProtonTunnelService::class.java).apply {
                action = if (reload) ACTION_RELOAD else ACTION_START
                putExtra(EXTRA_LOCATION, location)
                putExtra(EXTRA_DETAIL, detail)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun start(context: Context, wgConf: String, location: String, detail: String, reload: Boolean = false) {
            startWithCandidates(
                context = context,
                candidates = listOf(Candidate(detail.ifBlank { "Proton" }, location, 51820, wgConf, useRelay = false)),
                location = location,
                detail = detail,
                reload = reload,
            )
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, ProtonTunnelService::class.java).apply {
                        action = ACTION_STOP
                    }
                )
            }
        }
    }
}
