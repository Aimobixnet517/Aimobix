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
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import io.aimobix.vpn.MainActivity
import io.aimobix.vpn.R
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.engine.core.DnsFailoverManager
import io.aimobix.vpn.engine.core.EngineConfigurationException
import io.aimobix.vpn.engine.core.EngineStartGate
import io.aimobix.vpn.engine.core.runAbandonable
import io.aimobix.vpn.engine.core.GlobalDnsResolver
import io.aimobix.vpn.engine.lantern.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.proton.ProtonEngine
import io.aimobix.vpn.engine.proton.ProtonProtocol
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.mozilla.MozillaEngine
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Android VpnService driving Aimobix's pluggable engines and shared [GlobalVpnPolicy]
 * (global AdBlock, global DNS, Split Tunnel app exclusions, Smart Routing, Auto MTU).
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
    private val powerLock = TunnelPowerLock("vpn_wakelock")
    @Volatile private var activeMethodId: String = LanternEngine.ID
    // activeMethodId is a requested destination, not proof that an engine was started.
    @Volatile private var ownedMethodId: String? = null
    @Volatile private var activeTestJob: kotlinx.coroutines.Job? = null
    @Volatile private var networkRecoveryJob: Job? = null
    @Volatile private var lastTunnelRecoveryAtMs: Long = 0L
    @Volatile private var startRequestGeneration: Long = 0L
    private val userStopInProgress = AtomicBoolean(false)
    /** Serializes engine starts with automatic failover/recovery so stale signals cannot stop a new method. */
    private val recoveryMutex = Mutex()
    private lateinit var preferencesStore: PreferencesStore

    override fun onCreate() {
        super.onCreate()
        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) dataDir else filesDir
        ConnectTrace.attachStorage(filesDir, dataRoot)
        preferencesStore = (application as? io.aimobix.vpn.AimobixApp)?.preferencesStore ?: PreferencesStore(this)
        ProtonStore.init(this)
        val settings = preferencesStore.reloadFromDisk()
        GlobalDnsResolver.updateConfig(settings.dnsConfig)
        ensureNotificationChannel(this)
        ConnectTrace.record("Service.onCreate()")
    }

    /** The chosen method's own name, in the app language — never a hard-coded one. */
    private fun methodName(methodId: String): String = runCatching {
        MethodRegistry.descriptorFor(methodId)
            .localizedName(preferencesStore.reloadFromDisk().language)
    }.getOrDefault("VPN")

    private fun connectingNotificationText(methodId: String): String =
        getString(R.string.vpn_notification_connecting, methodName(methodId))

    private fun connectedNotificationText(methodId: String): String =
        getString(R.string.vpn_notification_connected, methodName(methodId))

