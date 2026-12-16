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
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

/**
 * Isolated OS-process (`android:process=":proton"`) host for Proton VPN's WireGuard engine.
 *
 * Why separate process?
 *  - Aimobix's main process loads Lantern's Go runtime (`libgojni.so`).
 *  - WireGuard's `GoBackend` loads a second Go runtime (`libwg-go.so`).
 *  - Running two Go runtimes in the same Android process causes native `sigaction` / signal
 *    handler conflicts (`SIGABRT` / instant app exit). Isolating `GoBackend` + `GoBackend$VpnService`
 *    in `:proton` guarantees `libgojni.so` and `libwg-go.so` NEVER share an address space.
 *
 * Security:
 *  - Non-exported, `BIND_VPN_SERVICE` protected, `foregroundServiceType="systemExempted"`.
 *  - Reads WireGuard config exclusively from the app-private AES-256-GCM encrypted vault file
 *    (`filesDir/proton/.active_wg.enc`, `0600`) — private keys never travel via Binder/Intents.
 *  - Reports state back strictly via explicit `setPackage(packageName)` broadcasts.
 */
class ProtonTunnelService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val opMutex = Mutex()

    @Volatile
    private var backend: GoBackend? = null

    @Volatile
    private var tunnelUp: Boolean = false

    @Volatile
    private var statsJob: Job? = null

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
                promoteForeground(location.ifBlank { "Proton VPN" })
                serviceScope.launch {
                    startOrReloadTunnel(location, detail, isReload)
                }
            }
            ACTION_STOP -> {
                serviceScope.launch {
                    stopTunnelAndSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        serviceScope.launch { stopTunnelAndSelf() }
        super.onRevoke()
    }

    override fun onDestroy() {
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

    private suspend fun startOrReloadTunnel(location: String, detail: String, isReload: Boolean) {
        opMutex.withLock {
            try {
                if (!isReload) {
                    emitState(STATE_CONNECTING, location, detail.ifBlank { "Starting Proton WireGuard…" }, "")
                }
                val confText = readActiveConfigFile(this)
                if (confText.isBlank()) {
                    throw IllegalStateException("Proton config missing — please tap Connect again")
                }
                val parsed = Config.parse(BufferedReader(StringReader(confText)))
                val goBackend = backend ?: GoBackend(applicationContext).also { backend = it }
                goBackend.setState(wgTunnel, Tunnel.State.UP, parsed)

                tunnelUp = true
                activeLocation = location
                activeDetail = detail
                promoteForeground(location.ifBlank { "Proton VPN" })
                emitState(STATE_CONNECTED, location, detail, "")
                startStatsLoop(goBackend)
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
                    val rx = s.totalRx()
                    val tx = s.totalTx()
                    val intent = Intent(BROADCAST_STATE).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_STATE, STATE_STATS)
                        putExtra(EXTRA_RX_BYTES, rx)
                        putExtra(EXTRA_TX_BYTES, tx)
                    }
                    sendBroadcast(intent)
                }
            }
        }
    }

    private fun emitState(state: String, location: String, detail: String, error: String) {
        val intent = Intent(BROADCAST_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATE, state)
            putExtra(EXTRA_LOCATION, location)
            putExtra(EXTRA_DETAIL, detail)
            putExtra(EXTRA_ERROR, error)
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

    companion object {
        const val ACTION_START = "io.aimobix.vpn.proton.ACTION_START"
        const val ACTION_RELOAD = "io.aimobix.vpn.proton.ACTION_RELOAD"
        const val ACTION_STOP = "io.aimobix.vpn.proton.ACTION_STOP"
        const val BROADCAST_STATE = "io.aimobix.vpn.proton.BROADCAST_STATE"

        const val EXTRA_STATE = "state"
        const val EXTRA_LOCATION = "location"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_ERROR = "error"
        const val EXTRA_RX_BYTES = "rx_bytes"
        const val EXTRA_TX_BYTES = "tx_bytes"

        const val STATE_CONNECTING = "connecting"
        const val STATE_CONNECTED = "connected"
        const val STATE_DISCONNECTED = "disconnected"
        const val STATE_ERROR = "error"
        const val STATE_STATS = "stats"

        private const val NOTIFICATION_ID = 1002
        private const val ACTIVE_WG_FILE = ".active_wg.enc"
        private const val ERROR_FILE = "last_proton_error.txt"

        private fun activeConfigFile(context: Context): File =
            File(File(context.filesDir, "proton").apply { mkdirs() }, ACTIVE_WG_FILE)

        fun writeActiveConfigFile(context: Context, wgConf: String) {
            val f = activeConfigFile(context)
            val enc = SecureVault.encrypt(wgConf)
            f.writeText(enc, Charsets.UTF_8)
            SecureVault.restrictFilePermissions(f)
        }

        fun readActiveConfigFile(context: Context): String {
            val f = activeConfigFile(context)
            if (!f.exists()) return ""
            return runCatching { SecureVault.decrypt(f.readText(Charsets.UTF_8)) }.getOrDefault("")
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

        fun start(context: Context, wgConf: String, location: String, detail: String, reload: Boolean = false) {
            writeActiveConfigFile(context, wgConf)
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
