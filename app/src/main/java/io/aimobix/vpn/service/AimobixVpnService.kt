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
import io.aimobix.vpn.engine.EngineStartGate
import io.aimobix.vpn.engine.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.SpeedConfigProfile
import io.aimobix.vpn.model.ConnectionPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground Android VpnService driving Aimobix's pluggable engines.
 * Uses [EngineStartGate] (non-deadlocking cancel/timeout gate), [ConnectTrace] step logging,
 * and a process-lifetime teardown scope so native stop calls never block the UI thread or ANR.
 */
class AimobixVpnService : VpnService() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        val desc = describeThrowable(throwable)
        Log.e(TAG, "Uncaught exception in VPN service coroutine: $desc", throwable)
        ConnectTrace.record("Uncaught service error: $desc")
        ConnectTrace.refreshErrorDiagnostics()
        VpnStateBus.setError(desc)
        runCatching { stopForegroundCompat() }
        runCatching { refreshQuickTile() }
        runCatching { stopSelf() }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + exceptionHandler)
    @Volatile private var activeMethodId: String = LanternEngine.ID

    override fun onCreate() {
        super.onCreate()
        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) dataDir else filesDir
        ConnectTrace.attachStorage(filesDir, dataRoot)
        ensureNotificationChannel(this)
        ConnectTrace.record("Service.onCreate()")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: "(null)"
        ConnectTrace.record("Service.onStartCommand(action=$action, id=$startId)")
        when (intent?.action) {
            ACTION_WARM_UP -> {
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(activeMethodId).warmUp(this@AimobixVpnService) }
                        .onFailure { t ->
                            val msg = describeThrowable(t)
                            Log.w(TAG, "warmUp skipped: $msg")
                            ConnectTrace.record("warmUp skipped: $msg")
                        }
                }
            }
            ACTION_STOP -> {
                serviceScope.launch { stopTunnel(stopServiceAfter = true) }
            }
            ACTION_REFRESH_CONFIG -> {
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(activeMethodId).refreshConfig() }
                        .onFailure { t -> Log.w(TAG, "refreshConfig failed", t) }
                }
            }
            ACTION_SET_SMART_ROUTING -> {
                val enabled = intent.getBooleanExtra(EXTRA_SMART_ROUTING, true)
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(activeMethodId).setSmartRouting(enabled) }
                        .onFailure { t -> Log.w(TAG, "setSmartRouting failed", t) }
                }
            }
            ACTION_REFRESH_SERVERS -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(methodId).refreshServerConfigs() }
                        .onFailure { t -> Log.w(TAG, "refreshServerConfigs failed", t) }
                }
            }
            ACTION_TEST_SERVERS -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(methodId).testServerConfigs() }
                        .onFailure { t -> Log.w(TAG, "testServerConfigs failed", t) }
                }
            }
            ACTION_SELECT_SERVER -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val tag = intent.getStringExtra(EXTRA_SERVER_TAG).orEmpty()
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(methodId).selectServerConfig(tag) }
                        .onFailure { t -> Log.w(TAG, "selectServerConfig failed", t) }
                }
            }
            else -> {
                val methodId = intent?.getStringExtra(EXTRA_METHOD_ID) ?: LanternEngine.ID
                val smartRouting = intent?.getBooleanExtra(EXTRA_SMART_ROUTING, true) ?: true
                activeMethodId = methodId
                // Always promote immediately on startForegroundService intent to avoid ForegroundServiceDidNotStartInTimeException.
                val promoted = promoteForeground(getString(R.string.vpn_notification_connecting))
                if (!promoted) {
                    val msg = "Could not start VPN foreground service"
                    ConnectTrace.record(msg)
                    VpnStateBus.setError(msg)
                    stopSelf()
                    return START_NOT_STICKY
                }
                serviceScope.launch { startTunnel(methodId, smartRouting) }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun startTunnel(methodId: String, smartRouting: Boolean) {
        val accepted = startGate.runStart(
            onDeclined = { reason ->
                ConnectTrace.record("startGate declined: $reason")
                Log.i(TAG, "VPN start declined: $reason")
                if (reason == EngineStartGate.DeclineReason.STOPPING) {
                    stopForegroundCompat()
                }
            },
        ) { session ->
            ConnectTrace.record("startGate admitted ($methodId)")
            val prep = runCatching { prepare(this@AimobixVpnService) }.getOrNull()
            if (prep != null) {
                val msg = "VPN permission is not granted (service check)"
                ConnectTrace.record(msg)
                session.publishIfCurrent { VpnStateBus.setError(msg) }
                stopForegroundCompat()
                refreshQuickTile()
                stopSelf()
                return@runStart
            }

            val engine = MethodRegistry.engineFor(methodId)
            session.publishIfCurrent { VpnStateBus.setConnecting(methodId, "Starting engine…") }
            try {
                // Run blocking native startup under a strict deadline so the Connect button never hangs.
                session.executeWithDeadline(
                    timeoutMs = SpeedConfigProfile.CONNECT_TIMEOUT_MS,
                    onDeadline = {
                        val last = ConnectTrace.lastStep.value.ifBlank { "startup" }
                        val msg = "Timed out after ${SpeedConfigProfile.CONNECT_TIMEOUT_MS / 1000}s at: $last"
                        ConnectTrace.record("TIMEOUT: $msg")
                        ConnectTrace.refreshErrorDiagnostics()
                        VpnStateBus.setError(msg)
                    },
                ) {
                    engine.start(
                        vpnService = this@AimobixVpnService,
                        createBuilder = { this@AimobixVpnService.Builder() },
                        smartRouting = smartRouting,
                    )
                }
                val location = runCatching { engine.currentLocation() }.getOrDefault("")
                val published = session.publishIfCurrent {
                    ConnectTrace.record("CONNECTED${if (location.isNotBlank()) " ($location)" else ""}")
                    VpnStateBus.setConnected(methodId, location)
                    promoteForeground(getString(R.string.vpn_notification_connected))
                    refreshQuickTile()
                }
                if (!published) {
                    ConnectTrace.record("Start finished after cancel; stopping engine")
                    runCatching { engine.stop() }
                }
            } catch (ce: CancellationException) {
                ConnectTrace.record("Start cancelled")
                runCatching { engine.stop() }
                throw ce
            } catch (t: Throwable) {
                val desc = describeThrowable(t)
                Log.e(TAG, "Failed to start VPN engine ($methodId): $desc", t)
                ConnectTrace.record("ERROR: $desc")
                ConnectTrace.refreshErrorDiagnostics()
                session.publishIfCurrent {
                    VpnStateBus.setError(desc)
                }
                runCatching { engine.stop() }
                stopForegroundCompat()
                refreshQuickTile()
                stopSelf()
            }
        }
        if (!accepted) {
            Log.d(TAG, "Ignored overlapping start request for $methodId")
        }
    }

    private suspend fun stopTunnel(stopServiceAfter: Boolean) {
        startGate.runStop(
            onMarkStopping = {
                ConnectTrace.record("Stopping tunnel…")
                VpnStateBus.setDisconnecting()
            },
        ) {
            try {
                MethodRegistry.engineFor(activeMethodId).stop()
            } catch (t: Throwable) {
                Log.w(TAG, "Error stopping engine", t)
                ConnectTrace.record("Stop warning: ${describeThrowable(t)}")
            }
            ConnectTrace.record("Disconnected")
            VpnStateBus.setDisconnected()
            stopForegroundCompat()
            refreshQuickTile()
            if (stopServiceAfter) {
                stopSelf()
            }
        }
    }

    override fun onRevoke() {
        ConnectTrace.record("Service.onRevoke() (another VPN took over)")
        val currentMethod = activeMethodId
        teardownScope.launch {
            startGate.runStop(onMarkStopping = { VpnStateBus.setDisconnecting() }) {
                runCatching { MethodRegistry.engineFor(currentMethod).stop() }
                VpnStateBus.setDisconnected()
                refreshQuickTile()
            }
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        ConnectTrace.record("Service.onDestroy()")
        val currentMethod = activeMethodId
        teardownScope.launch {
            startGate.runStop {
                runCatching { MethodRegistry.engineFor(currentMethod).stop() }
                if (VpnStateBus.state.value.phase != ConnectionPhase.ERROR) {
                    VpnStateBus.setDisconnected()
                }
                refreshQuickTile()
            }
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
                ConnectTrace.record("promoteForeground(SYSTEM_EXEMPTED) OK")
            } else {
                startForeground(NOTIFICATION_ID, notification)
                ConnectTrace.record("promoteForeground() OK")
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground(SYSTEM_EXEMPTED) failed; trying fallback", t)
            ConnectTrace.record("promoteForeground typed failed: ${t::class.java.simpleName}")
            try {
                startForeground(NOTIFICATION_ID, notification)
                ConnectTrace.record("promoteForeground fallback OK")
                true
            } catch (fallback: Throwable) {
                Log.e(TAG, "startForeground fallback failed", fallback)
                ConnectTrace.record("promoteForeground fallback failed: ${describeThrowable(fallback)}")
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
        const val ACTION_WARM_UP = "io.aimobix.vpn.action.WARM_UP"
        const val ACTION_START = "io.aimobix.vpn.action.START"
        const val ACTION_STOP = "io.aimobix.vpn.action.STOP"
        const val ACTION_REFRESH_CONFIG = "io.aimobix.vpn.action.REFRESH_CONFIG"
        const val ACTION_SET_SMART_ROUTING = "io.aimobix.vpn.action.SET_SMART_ROUTING"
        const val ACTION_REFRESH_SERVERS = "io.aimobix.vpn.action.REFRESH_SERVERS"
        const val ACTION_TEST_SERVERS = "io.aimobix.vpn.action.TEST_SERVERS"
        const val ACTION_SELECT_SERVER = "io.aimobix.vpn.action.SELECT_SERVER"
        const val EXTRA_METHOD_ID = "extra_method_id"
        const val EXTRA_SMART_ROUTING = "extra_smart_routing"
        const val EXTRA_SERVER_TAG = "extra_server_tag"
        const val CHANNEL_ID = "aimobix_vpn_status"
        private const val NOTIFICATION_ID = 1001

        // Process-lifetime gate & teardown scope shared across service restarts.
        private val startGate = EngineStartGate()
        private val teardownScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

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

        fun warmUp(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply { action = ACTION_WARM_UP }
                )
            }.onFailure { t ->
                ConnectTrace.record("warmUp startService ignored: ${t::class.java.simpleName}")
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
            runCatching { context.startService(intent) }
                .onFailure { t ->
                    Log.w(TAG, "Failed to dispatch ACTION_STOP", t)
                    ConnectTrace.record("ACTION_STOP failed: ${t::class.java.simpleName}")
                }
        }

        fun setSmartRouting(context: Context, enabled: Boolean) {
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_SET_SMART_ROUTING
                putExtra(EXTRA_SMART_ROUTING, enabled)
            }
            runCatching { context.startService(intent) }
                .onFailure { t ->
                    Log.w(TAG, "Failed to dispatch ACTION_SET_SMART_ROUTING", t)
                }
        }

        fun refreshServers(context: Context, methodId: String) {
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_REFRESH_SERVERS
                putExtra(EXTRA_METHOD_ID, methodId)
            }
            runCatching { context.startService(intent) }
                .onFailure { t -> Log.w(TAG, "Failed to dispatch ACTION_REFRESH_SERVERS", t) }
        }

        fun testServers(context: Context, methodId: String) {
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_TEST_SERVERS
                putExtra(EXTRA_METHOD_ID, methodId)
            }
            runCatching { context.startService(intent) }
                .onFailure { t -> Log.w(TAG, "Failed to dispatch ACTION_TEST_SERVERS", t) }
        }

        fun selectServer(context: Context, methodId: String, tag: String) {
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_SELECT_SERVER
                putExtra(EXTRA_METHOD_ID, methodId)
                putExtra(EXTRA_SERVER_TAG, tag)
            }
            runCatching { context.startService(intent) }
                .onFailure { t -> Log.w(TAG, "Failed to dispatch ACTION_SELECT_SERVER", t) }
        }
    }
}
