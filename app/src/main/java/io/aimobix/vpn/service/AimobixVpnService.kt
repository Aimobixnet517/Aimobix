package io.aimobix.vpn.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import io.aimobix.vpn.MainActivity
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.ConnectionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground Android VpnService driving Aimobix's pluggable engines (Lantern first).
 * Uses `foregroundServiceType="systemExempted"` per Android 14+ VPN guidance with defensive
 * Throwable handling so native/JNI failures surface in UI instead of crashing the app.
 */
class AimobixVpnService : VpnService() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught exception in VPN service coroutine", throwable)
        VpnStateBus.setError(describeThrowable(throwable))
        runCatching { stopForegroundCompat() }
        runCatching { refreshQuickTile() }
        runCatching { stopSelf() }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)
    private val teardownScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Error during VPN teardown", t)
    })
    private val lifecycleMutex = Mutex()
    @Volatile private var activeMethodId: String = LanternEngine.ID

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch { stopTunnel(stopServiceAfter = true) }
            }
            ACTION_REFRESH_CONFIG -> {
                serviceScope.launch {
                    try {
                        MethodRegistry.engineFor(activeMethodId).refreshConfig()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Log.w(TAG, "refreshConfig failed", t)
                    }
                }
            }
            else -> {
                val methodId = intent?.getStringExtra(EXTRA_METHOD_ID) ?: LanternEngine.ID
                val smartRouting = intent?.getBooleanExtra(EXTRA_SMART_ROUTING, true) ?: true
                activeMethodId = methodId
                val promoted = promoteForeground(getString(R.string.vpn_notification_connecting))
                if (!promoted) {
                    VpnStateBus.setError("Could not start VPN foreground service")
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch { startTunnel(methodId, smartRouting) }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun startTunnel(methodId: String, smartRouting: Boolean) {
        lifecycleMutex.withLock {
            if (runCatching { prepare(this@AimobixVpnService) }.getOrNull() != null) {
                VpnStateBus.setError("VPN permission is not granted")
                stopForegroundCompat()
                refreshQuickTile()
                stopSelf()
                return
            }

            val engine = MethodRegistry.engineFor(methodId)
            VpnStateBus.setConnecting(methodId)
            try {
                engine.start(
                    vpnService = this@AimobixVpnService,
                    createBuilder = { this@AimobixVpnService.Builder() },
                    smartRouting = smartRouting,
                )
                val location = runCatching { engine.currentLocation() }.getOrDefault("")
                VpnStateBus.setConnected(methodId, location)
                promoteForeground(getString(R.string.vpn_notification_connected))
                refreshQuickTile()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start VPN engine ($methodId)", t)
                VpnStateBus.setError(describeThrowable(t))
                runCatching { engine.stop() }
                stopForegroundCompat()
                refreshQuickTile()
                stopSelf()
            }
        }
    }

    private suspend fun stopTunnel(stopServiceAfter: Boolean) {
        lifecycleMutex.withLock {
            VpnStateBus.setDisconnecting()
            try {
                MethodRegistry.engineFor(activeMethodId).stop()
            } catch (t: Throwable) {
                Log.w(TAG, "Error stopping engine", t)
            }
            VpnStateBus.setDisconnected()
            stopForegroundCompat()
            refreshQuickTile()
            if (stopServiceAfter) {
                stopSelf()
            }
        }
    }

    override fun onRevoke() {
        teardownScope.launch { stopTunnel(stopServiceAfter = true) }
        super.onRevoke()
    }

    override fun onDestroy() {
        val currentMethod = activeMethodId
        teardownScope.launch {
            try {
                MethodRegistry.engineFor(currentMethod).stop()
            } catch (t: Throwable) {
                Log.w(TAG, "Error stopping engine onDestroy", t)
            }
            if (VpnStateBus.state.value.phase != ConnectionPhase.ERROR) {
                VpnStateBus.setDisconnected()
            }
            refreshQuickTile()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteForeground(text: String): Boolean {
        val notification = buildNotification(text)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground(SYSTEM_EXEMPTED) failed; trying fallback", t)
            try {
                startForeground(NOTIFICATION_ID, notification)
                true
            } catch (fallback: Throwable) {
                Log.e(TAG, "startForeground fallback failed", fallback)
                false
            }
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, AimobixVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.vpn_action_disconnect), stopIntent)
            .build()
    }

    private fun refreshQuickTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                TileService.requestListeningState(
                    this,
                    ComponentName(this, AimobixTileService::class.java),
                )
            }
        }
    }

    private fun describeThrowable(t: Throwable): String {
        val parts = mutableListOf<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 3) {
            val kind = cur::class.java.simpleName.ifBlank { "Error" }
            val msg = cur.message?.takeIf { it.isNotBlank() }
            parts.add(if (msg != null) "$kind: $msg" else kind)
            cur = cur.cause
            depth++
        }
        return parts.joinToString(" ← ")
    }

    companion object {
        private const val TAG = "AimobixVpnService"
        const val ACTION_START = "io.aimobix.vpn.action.START"
        const val ACTION_STOP = "io.aimobix.vpn.action.STOP"
        const val ACTION_REFRESH_CONFIG = "io.aimobix.vpn.action.REFRESH_CONFIG"
        const val EXTRA_METHOD_ID = "extra_method_id"
        const val EXTRA_SMART_ROUTING = "extra_smart_routing"
        const val CHANNEL_ID = "aimobix_vpn_status"
        private const val NOTIFICATION_ID = 1001

        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.vpn_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    setShowBadge(false)
                    enableVibration(false)
                }
                manager.createNotificationChannel(channel)
            }
        }

        fun start(context: Context, methodId: String, smartRouting: Boolean) {
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_METHOD_ID, methodId)
                putExtra(EXTRA_SMART_ROUTING, smartRouting)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
