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
import android.service.quicksettings.TileService
import android.content.ComponentName
import androidx.core.app.NotificationCompat
import io.aimobix.vpn.MainActivity
import io.aimobix.vpn.R
import io.aimobix.vpn.engine.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.ConnectionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground Android VpnService driving Aimobix's pluggable engines (Lantern first).
 * Uses `foregroundServiceType="systemExempted"` per Android 14+ VPN guidance.
 */
class AimobixVpnService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val teardownScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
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
                    runCatching { MethodRegistry.engineFor(activeMethodId).refreshConfig() }
                }
            }
            else -> {
                val methodId = intent?.getStringExtra(EXTRA_METHOD_ID) ?: LanternEngine.ID
                val smartRouting = intent?.getBooleanExtra(EXTRA_SMART_ROUTING, true) ?: true
                activeMethodId = methodId
                promoteForeground(getString(R.string.vpn_notification_connecting))
                serviceScope.launch { startTunnel(methodId, smartRouting) }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun startTunnel(methodId: String, smartRouting: Boolean) {
        lifecycleMutex.withLock {
            val engine = MethodRegistry.engineFor(methodId)
            VpnStateBus.setConnecting(methodId)
            try {
                engine.start(
                    vpnService = this@AimobixVpnService,
                    createBuilder = { this@AimobixVpnService.Builder() },
                    smartRouting = smartRouting,
                )
                VpnStateBus.setConnected(methodId, engine.currentLocation())
                promoteForeground(getString(R.string.vpn_notification_connected))
                refreshQuickTile()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                VpnStateBus.setError(e.message ?: "Connection failed")
                stopForegroundCompat()
                refreshQuickTile()
                stopSelf()
            }
        }
    }

    private suspend fun stopTunnel(stopServiceAfter: Boolean) {
        lifecycleMutex.withLock {
            VpnStateBus.setDisconnecting()
            runCatching { MethodRegistry.engineFor(activeMethodId).stop() }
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
        // Blocking native stop runs on teardownScope so onDestroy never ANRs on the main thread.
        val currentMethod = activeMethodId
        teardownScope.launch {
            runCatching { MethodRegistry.engineFor(currentMethod).stop() }
            if (VpnStateBus.state.value.phase != ConnectionPhase.ERROR) {
                VpnStateBus.setDisconnected()
            }
            refreshQuickTile()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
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

    companion object {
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
