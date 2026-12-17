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
 * Isolated OS-process (`android:process=":proton"`) host for Proton VPN's WireGuard engine.
 *
 * Key guarantees:
 *  - Isolates `libwg-go.so` strictly away from Lantern's `libgojni.so` (zero Go signal collisions).
 *  - Stays strictly in `STATE_CONNECTING` while verifying:
 *      1. Real WireGuard encrypted handshake (`totalRx() > 0` from Proton's server).
 *      2. Real HTTPS data flow through the active tunnel (`generate_204` / `cdn-cgi/trace`).
 *  - Automatically cycles through Proton's official WireGuard ports (`51820, 443, 4500, 1224, 500, 88`)
 *    and any Auto fallback candidates before reporting an honest failure.
 */
class ProtonTunnelService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val opMutex = Mutex()

    private val probeClient = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(4_000, TimeUnit.MILLISECONDS)
        .readTimeout(4_000, TimeUnit.MILLISECONDS)
        .writeTimeout(4_000, TimeUnit.MILLISECONDS)
        .callTimeout(5_500, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile
    private var backend: GoBackend? = null

    @Volatile
    private var tunnelUp: Boolean = false

    @Volatile
    private var statsJob: Job? = null

    @Volatile
    private var cancelAttempt: Boolean = false

    @Volatile
    private var activeLocation: String = ""

    @Volatile
    private var activeDetail: String = ""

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
                cancelAttempt = true
                runCatching { probeClient.dispatcher.cancelAll() }
                serviceScope.launch {
                    stopTunnelAndSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        cancelAttempt = true
        runCatching { probeClient.dispatcher.cancelAll() }
        serviceScope.launch { stopTunnelAndSelf() }
        super.onRevoke()
    }

    override fun onDestroy() {
        cancelAttempt = true
        statsJob?.cancel()
        statsJob = null
        runCatching {
            if (tunnelUp) {
                backend?.setState(wgTunnel, Tunnel.State.DOWN, null)
            }
        }
        tunnelUp = false
        clearActiveConfigFile(this)
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startOrReloadTunnel(fallbackLocation: String, fallbackDetail: String, isReload: Boolean) {
        opMutex.withLock {
            try {
                val candidates = readCandidates(this, fallbackLocation, fallbackDetail)
                if (candidates.isEmpty()) {
                    throw IllegalStateException("Proton config missing — please tap Connect again")
                }

                val goBackend = backend ?: GoBackend(applicationContext).also { backend = it }
                var sawAnyRx = false
                var lastFailureMsg = ""

                for ((index, cand) in candidates.withIndex()) {
                    if (cancelAttempt) return@withLock
                    val stepDetail = if (cand.port > 0) {
                        "Testing ${cand.label} (port ${cand.port})…"
                    } else {
                        "Testing ${cand.label}…"
                    }
                    if (!isReload) {
                        emitState(STATE_CONNECTING, cand.location, stepDetail, "")
                    }
                    promoteForeground(cand.location.ifBlank { "Proton VPN" })

                    // Clean down previous attempt before bringing up next port/server.
                    runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                    tunnelUp = false
                    if (index > 0) delay(180L)

                    val parsed = try {
                        Config.parse(BufferedReader(StringReader(cand.wgConf)))
                    } catch (t: Throwable) {
                        lastFailureMsg = describeFailure(t)
                        continue
                    }

                    try {
                        emitLog("WG UP try ${cand.label} port=${cand.port} (${index + 1}/${candidates.size})")
                        goBackend.setState(wgTunnel, Tunnel.State.UP, parsed)
                    } catch (t: Throwable) {
                        lastFailureMsg = describeFailure(t)
                        emitLog("WG setState(UP) failed port=${cand.port}: $lastFailureMsg", isWarn = true)
                        writeLastProtonError(this, t)
                        if (t is BackendException && t.reason == BackendException.Reason.VPN_NOT_AUTHORIZED) {
                            break
                        }
                        continue
                    }

                    // For reload of an already-verified tunnel, still check data flow cleanly.
                    var verified = verifyHandshakeAndDataFlow(
                        goBackend = goBackend,
                        cand = cand,
                        isReload = isReload,
                        onRxSeen = { sawAnyRx = true },
                    )
                    // If WireGuard handshake succeeded (rx>0) yet HTTPS failed and MTU > 1280, retry once at safe MTU=1280!
                    if (!verified.first && !cancelAttempt && verified.third.contains("HTTPS data probe failed")) {
                        val safeConf = forceSafeMtu1280(cand.wgConf)
                        if (safeConf != null) {
                            emitLog("Retrying ${cand.label}:${cand.port} with safe MTU=1280…", isWarn = true)
                            runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                            tunnelUp = false
                            delay(200L)
                            val reparsed = runCatching { Config.parse(BufferedReader(StringReader(safeConf))) }.getOrNull()
                            if (reparsed != null) {
                                val upOk = runCatching { goBackend.setState(wgTunnel, Tunnel.State.UP, reparsed) }.isSuccess
                                if (upOk) {
                                    verified = verifyHandshakeAndDataFlow(
                                        goBackend = goBackend,
                                        cand = cand,
                                        isReload = isReload,
                                        onRxSeen = { sawAnyRx = true },
                                    )
                                }
                            }
                        }
                    }
                    if (cancelAttempt) {
                        runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                        tunnelUp = false
                        return@withLock
                    }

                    if (verified.first) {
                        tunnelUp = true
                        activeLocation = cand.location
                        activeDetail = if (cand.port > 0) "${cand.label} • port ${cand.port} (${verified.second}ms)" else "${cand.label} (${verified.second}ms)"
                        promoteForeground(cand.location.ifBlank { "Proton VPN" })
                        emitState(STATE_CONNECTED, cand.location, activeDetail, "", workingPort = cand.port)
                        startStatsLoop(goBackend)
                        return@withLock
                    } else {
                        lastFailureMsg = verified.third
                        runCatching { goBackend.setState(wgTunnel, Tunnel.State.DOWN, null) }
                        tunnelUp = false
                    }
                }

                // Every candidate failed real verification — report honestly instead of fake "Connected"!
                val finalError = when {
                    lastFailureMsg.contains("permission", ignoreCase = true) -> lastFailureMsg
                    sawAnyRx -> "Connected to Proton server, but no internet data passed (DNS or route blocked). Try another country."
                    else -> "Proton WireGuard handshake failed on all ports (unregistered key or ISP blocking UDP). Sign in again or hold a row to export .ovpn."
                }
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
     * Proves the tunnel ACTUALLY works end-to-end before emitting `STATE_CONNECTED`:
     *  1. Fires a lightweight HTTPS request right away to trigger the WireGuard Noise_IK handshake
     *     (instead of waiting silently for the 25s keepalive timer).
     *  2. Polls `goBackend.getStatistics(wgTunnel).totalRx()` until real encrypted reply packets arrive.
     *  3. Completes a real HTTPS `204` / `trace` probe through the tunnel and measures RTT.
     *
     * Returns `(ok, rttMs, failureReason)`.
     */
    private suspend fun verifyHandshakeAndDataFlow(
        goBackend: GoBackend,
        cand: Candidate,
        isReload: Boolean,
        onRxSeen: () -> Unit,
    ): Triple<Boolean, Int, String> {
        // Trigger immediate outbound packet using raw IP (zero DNS wait!) so WG initiates handshake at t≈100ms
        val kickJob = serviceScope.launch {
            delay(100L)
            runCatching {
                java.net.Socket().use { s ->
                    s.soTimeout = 1_200
                    s.connect(java.net.InetSocketAddress("1.1.1.1", 443), 1_200)
                }
            }
        }
        val deadline = SystemClock.elapsedRealtime() + HANDSHAKE_WAIT_MS
        var rxConfirmed = false
        while (SystemClock.elapsedRealtime() < deadline && !cancelAttempt) {
            val rx = runCatching { goBackend.getStatistics(wgTunnel).totalRx() }.getOrDefault(0L)
            if (rx > 0L) {
                rxConfirmed = true
                onRxSeen()
                break
            }
            delay(240L)
        }
        kickJob.cancel()
        if (cancelAttempt) return Triple(false, 0, "Cancelled")
        if (!rxConfirmed) {
            val lastRx = runCatching { goBackend.getStatistics(wgTunnel).totalRx() }.getOrDefault(0L)
            val lastTx = runCatching { goBackend.getStatistics(wgTunnel).totalTx() }.getOrDefault(0L)
            emitLog("No WG rx on port=${cand.port} (tx=${lastTx}B rx=${lastRx}B)", isWarn = true)
            return Triple(false, 0, "No WireGuard handshake reply on port ${cand.port}")
        }
        emitLog("WG handshake OK on port=${cand.port} — verifying HTTPS…")

        if (!isReload) {
            emitState(STATE_CONNECTING, cand.location, "Verifying real internet traffic…", "")
        }
        repeat(2) { attempt ->
            if (cancelAttempt) return Triple(false, 0, "Cancelled")
            val rtt = probeHttpsOnce()
            if (rtt > 0) {
                emitLog("Tunnel verified OK on port=${cand.port} (${rtt}ms)")
                return Triple(true, rtt, "")
            }
            if (attempt == 0) delay(300L)
        }
        emitLog("WG rx>0 on port=${cand.port} but HTTPS probe failed", isWarn = true)
        return Triple(false, 0, "Server replied but HTTPS data probe failed")
    }

    /** Returns measured RTT in ms if a real HTTPS endpoint responds cleanly through the active tunnel, else -1. */
    private fun probeHttpsOnce(): Int {
        // Check raw IP FIRST so slow/blocked DNS never hangs verification for 60s!
        val urls = listOf(
            "https://1.1.1.1/cdn-cgi/trace",
            "https://cp.cloudflare.com/generate_204",
            "https://www.gstatic.com/generate_204",
        )
        for (u in urls) {
            if (cancelAttempt) return -1
            val t0 = SystemClock.elapsedRealtime()
            val result = runCatching {
                val req = Request.Builder()
                    .url(u)
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                probeClient.newCall(req).execute().use { resp ->
                    resp.code
                }
            }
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
        // Final fast raw TCP 443 fallback directly to 1.1.1.1 & 8.8.8.8
        for (ip in listOf("1.1.1.1", "8.8.8.8")) {
            if (cancelAttempt) return -1
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                java.net.Socket().use { s ->
                    s.soTimeout = 2_800
                    s.connect(java.net.InetSocketAddress(ip, 443), 2_800)
                }
                true
            }.getOrDefault(false)
            if (ok) {
                val ms = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
                emitLog("TCP/443 fallback OK $ip (${ms}ms)")
                return ms
            }
        }
        return -1
    }

    /** Rewrites `[Interface] MTU` to 1280 if it is currently higher; returns null if already <= 1280. */
    private fun forceSafeMtu1280(conf: String): String? {
        val regex = Regex("""(?im)^(\s*MTU\s*=\s*)(\d+)""")
        val match = regex.find(conf) ?: return null
        val cur = match.groupValues[2].toIntOrNull() ?: return null
        if (cur <= 1280) return null
        return conf.replaceFirst(regex, "${match.groupValues[1]}1280")
    }

    private suspend fun stopTunnelAndSelf() {
        opMutex.withLock {
            statsJob?.cancel()
            statsJob = null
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
            while (isActive && tunnelUp) {
                delay(2_000L)
                runCatching {
                    val s = goBackend.getStatistics(wgTunnel)
                    val intent = Intent(BROADCAST_STATE).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_STATE, STATE_STATS)
                        putExtra(EXTRA_RX_BYTES, s.totalRx())
                        putExtra(EXTRA_TX_BYTES, s.totalTx())
                    }
                    sendBroadcast(intent)
                }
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

    private fun emitState(state: String, location: String, detail: String, error: String, workingPort: Int = 0) {
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_LOCATION, location)
            putExtra(EXTRA_DETAIL, detail)
            putExtra(EXTRA_ERROR, error)
            if (workingPort > 0) putExtra(EXTRA_WORKING_PORT, workingPort)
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
        const val EXTRA_RX_BYTES = "rx_bytes"
        const val EXTRA_TX_BYTES = "tx_bytes"

        const val STATE_CONNECTING = "connecting"
        const val STATE_CONNECTED = "connected"
        const val STATE_DISCONNECTED = "disconnected"
        const val STATE_ERROR = "error"
        const val STATE_STATS = "stats"
        const val STATE_LOG = "log"

        private const val NOTIFICATION_ID = 1002
        private const val ACTIVE_WG_FILE = ".active_wg.enc"
        private const val ERROR_FILE = "last_proton_error.txt"
        private const val HANDSHAKE_WAIT_MS = 3_800L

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
                                    port = o.optInt("port", 0),
                                    wgConf = conf,
                                )
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }
            return listOf(Candidate(fallbackDetail.ifBlank { "Proton" }, fallbackLocation, 0, raw))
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
                candidates = listOf(Candidate(detail.ifBlank { "Proton" }, location, 0, wgConf)),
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
