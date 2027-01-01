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
    // onStartCommand and completion below both run on the main thread.
    private var queuedStart: Intent? = null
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
        GlobalDnsResolver.updateConfig(MethodRegistry.engineFor(settings.selectedMethodId).capabilities.effectiveDns(settings.dnsConfig))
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

    private fun currentPolicy(): GlobalVpnPolicy {
        val settings = preferencesStore.reloadFromDisk()
        val caps = MethodRegistry.engineFor(activeMethodId).capabilities
        val policy = caps.effectivePolicy(settings)
        AdBlockRepository.setEnabled(policy.blockAds)
        GlobalDnsResolver.updateConfig(policy.dnsConfig)
        return policy
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: "(null)"
        AppLog.info(LogCategory.VPN, "Service action=$action id=$startId")
        when (intent?.action) {
            ACTION_WARM_UP -> {
                serviceScope.launch {
                    val selected = preferencesStore.reloadFromDisk().selectedMethodId
                    runCatching { MethodRegistry.engineFor(selected).warmUp(this@AimobixVpnService) }
                        .onFailure { t ->
                            val msg = describeThrowable(t)
                            Log.w(TAG, "warmUp skipped: $msg")
                            ConnectTrace.record("warmUp skipped: $msg")
                        }
                }
            }
            ACTION_STOP -> {
                queuedStart = null
                userDisconnected = true
                startRequestGeneration++
                if (!userStopInProgress.compareAndSet(false, true)) {
                    ConnectTrace.record("Stop already requested; waiting for native teardown")
                    return START_NOT_STICKY
                }
                activeTestJob?.cancel()
                activeTestJob = null
                io.aimobix.vpn.engine.proton.ProtonApiClient.cancelInFlightCalls()
                // JNI cannot be interrupted safely. Report a slow stop instead of
                // claiming it finished or allowing a second tunnel to overlap it.
                val slowStopNotice = serviceScope.launch {
                    delay(16_000L)
                    if (userStopInProgress.get() && VpnStateBus.state.value.phase == ConnectionPhase.DISCONNECTING) {
                        val message = "VPN is still stopping; wait for cleanup before reconnecting"
                        ConnectTrace.record(message)
                        VpnStateBus.setError(message)
                    }
                }
                serviceScope.launch {
                    var clean = false
                    try {
                        clean = stopTunnel(stopServiceAfter = false)
                    } finally {
                        slowStopNotice.cancel()
                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                            userStopInProgress.set(false)
                            val next = queuedStart
                            queuedStart = null
                            if (!clean) {
                                VpnStateBus.setError("توقف تونل تأیید نشد")
                                stopSelf()
                            } else if (next != null) {
                                runCatching { androidx.core.content.ContextCompat.startForegroundService(this@AimobixVpnService, next) }
                                    .onFailure { VpnStateBus.setError(describeThrowable(it)) }
                            } else if (userDisconnected) stopSelf()
                        }
                    }
                }
            }
            ACTION_REFRESH_CONFIG -> {
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(activeMethodId).refreshConfig() }
                        .onFailure { t -> Log.w(TAG, "refreshConfig failed", t) }
                }
            }
            ACTION_APPLY_POLICY -> {
                val restart = intent.getBooleanExtra(EXTRA_RESTART_IF_NEEDED, false)
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val generation = startRequestGeneration
                serviceScope.launch {
                    recoveryMutex.withLock {
                        // A queued Apply must not revive a stopped VPN or change another engine.
                        fun stillCurrent() = !userDisconnected && generation == startRequestGeneration &&
                            activeMethodId == methodId
                        if (!stillCurrent() || ownedMethodId != methodId ||
                            VpnStateBus.state.value.phase != ConnectionPhase.CONNECTED
                        ) return@withLock
                        if (restart) {
                            // Routes, exclusions and native transport options are bound at startup.
                            stopTunnel(
                                stopServiceAfter = false, keepUnderlyingMonitor = true,
                                methodId = methodId, keepForeground = true, switchingTo = methodId,
                            )
                            if (!stillCurrent()) return@withLock
                            promoteForeground(connectingNotificationText(methodId))
                            startTunnel(methodId, currentPolicy())
                        } else {
                            val policy = currentPolicy()
                            if (policy.blockAds) AdBlockRepository.init(applicationContext)
                            if (!stillCurrent()) return@withLock
                            runCatching {
                                MethodRegistry.engineFor(methodId).applyPolicy(policy, false)
                            }.onFailure { t ->
                                AppLog.warn(LogCategory.VPN, "applyPolicy failed: ${describeThrowable(t)}")
                            }
                        }
                    }
                }
            }
            ACTION_REFRESH_SERVERS -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val fetchRemote = intent.getBooleanExtra(EXTRA_FETCH_REMOTE, false)
                val protocolFilter = intent.getStringExtra(EXTRA_PROTOCOL_FILTER).orEmpty()
                    .ifBlank { ProtonProtocol.WIREGUARD.key }
                serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(methodId).refreshServerConfigs(fetchRemote, protocolFilter) }
                        .onFailure { t ->
                            if (t !is kotlinx.coroutines.CancellationException) {
                                AppLog.warn(LogCategory.SERVER, "refreshServerConfigs failed: ${describeThrowable(t)}")
                            }
                        }
                }
            }
            ACTION_TEST_SERVERS -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val protocolFilter = intent.getStringExtra(EXTRA_PROTOCOL_FILTER).orEmpty()
                    .ifBlank { ProtonProtocol.WIREGUARD.key }
                // Repeated taps (or recomposition double-fires) used to cancel and
                // restart the sweep each time — the test never finished and the UI
                // looked dead. An in-flight sweep is now left alone.
                if (activeTestJob?.isActive == true) {
                    AppLog.info(LogCategory.SERVER, "testServerConfigs already running — tap ignored")
                } else {
                activeTestJob = serviceScope.launch {
                    runCatching { MethodRegistry.engineFor(methodId).testServerConfigs(protocolFilter) }
                        .onFailure { t ->
                            if (t !is kotlinx.coroutines.CancellationException) {
                                AppLog.warn(LogCategory.SERVER, "testServerConfigs failed: ${describeThrowable(t)}")
                            }
                        }
                }
                }
            }
            ACTION_TEST_SINGLE_SERVER -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val tag = intent.getStringExtra(EXTRA_SERVER_TAG).orEmpty()
                if (tag.isNotBlank()) {
                    serviceScope.launch {
                        runCatching { MethodRegistry.engineFor(methodId).testSingleServerConfig(tag) }
                            .onFailure { t -> AppLog.warn(LogCategory.SERVER, "testSingleServerConfig failed: ${describeThrowable(t)}") }
                    }
                }
            }
            ACTION_RECOVER_TUNNEL -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val reason = intent.getStringExtra(EXTRA_RECOVERY_REASON).orEmpty().ifBlank { "tunnel stopped passing data" }
                serviceScope.launch { attemptTunnelRecovery(methodId, reason) }
            }
            ACTION_DNS_FAILOVER -> {
                if (userDisconnected || activeMethodId != LanternEngine.ID) return START_NOT_STICKY
                val methodAtTrigger = activeMethodId
                val generationAtTrigger = startRequestGeneration
                serviceScope.launch {
                    recoveryMutex.withLock {
                        if (userDisconnected || activeMethodId != methodAtTrigger ||
                            startRequestGeneration != generationAtTrigger
                        ) return@withLock
                        DnsFailoverManager.runIfNeeded(
                            preferencesStore = preferencesStore,
                            activeMethodId = methodAtTrigger,
                            shouldContinue = {
                                !userDisconnected && activeMethodId == methodAtTrigger &&
                                    startRequestGeneration == generationAtTrigger
                            },
                            disconnectNow = { stopTunnel(stopServiceAfter = false) },
                            reconnectNow = {
                                if (!userDisconnected && activeMethodId == methodAtTrigger &&
                                    startRequestGeneration == generationAtTrigger
                                ) {
                                    promoteForeground(connectingNotificationText(methodAtTrigger))
                                    startTunnel(methodAtTrigger, currentPolicy())
                                }
                            },
                        )
                    }
                }
            }
            ACTION_SELECT_SERVER -> {
                val methodId = intent.getStringExtra(EXTRA_METHOD_ID) ?: activeMethodId
                val tag = intent.getStringExtra(EXTRA_SERVER_TAG).orEmpty()
                val protocolFilter = intent.getStringExtra(EXTRA_PROTOCOL_FILTER)
                serviceScope.launch {
                    // Serialize a live server switch with connect/recovery. Proton's selected
                    // tag+protocol are also written synchronously by selectServer() before the
                    // start intent is enqueued, so a rapid tap cannot connect the old protocol.
                    recoveryMutex.withLock {
                        runCatching { MethodRegistry.engineFor(methodId).selectServerConfig(tag, protocolFilter) }
                            .onFailure { t -> AppLog.warn(LogCategory.SERVER, "selectServerConfig failed: ${describeThrowable(t)}") }
                    }
                }
            }
            else -> {
                if (userStopInProgress.get()) {
                    queuedStart = intent?.let { Intent(it) }
                    promoteForeground(connectingNotificationText(activeMethodId))
                    VpnStateBus.updateDetail("در انتظار پایان قطع اتصال…")
                    return START_NOT_STICKY
                }
                userDisconnected = false
                val requestGeneration = ++startRequestGeneration
                // Always-on VPN and system restarts send no method: use the chosen one, not Lantern.
                val methodId = intent?.getStringExtra(EXTRA_METHOD_ID)
                    ?: preferencesStore.reloadFromDisk().selectedMethodId
                if (!MethodRegistry.engineFor(methodId).capabilities.isVpnTunnel) {
                    if (promoteForeground(connectingNotificationText(methodId))) {
                        stopForegroundCompat()
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                val previousMethod = ownedMethodId
                activeMethodId = methodId
                val promoted = promoteForeground(connectingNotificationText(methodId))
                if (!promoted) {
                    val msg = "Could not start VPN foreground service"
                    ConnectTrace.record(msg)
                    VpnStateBus.setError(msg)
                    stopSelf()
                    return START_NOT_STICKY
                }
                val policy = currentPolicy()
                serviceScope.launch {
                    if (requestGeneration != startRequestGeneration || userDisconnected || activeMethodId != methodId) {
                        return@launch
                    }
                    if (previousMethod != null && previousMethod != methodId) {
                        // Cancel any in-flight start/recovery for the old engine before waiting
                        // for its recovery lock, so changing methods remains responsive.
                        stopTunnel(
                            stopServiceAfter = false, methodId = previousMethod,
                            keepForeground = true, switchingTo = methodId,
                        )
                    }
                    recoveryMutex.withLock {
                        if (requestGeneration != startRequestGeneration || userDisconnected || activeMethodId != methodId) {
                            return@withLock
                        }
                        if (VpnStateBus.state.value.phase == ConnectionPhase.CONNECTED &&
                            VpnStateBus.state.value.activeMethodId == methodId
                        ) return@withLock

                        networkRecoveryJob?.cancel()
                        networkRecoveryJob = null
                        lastTunnelRecoveryAtMs = 0L
                        startTunnel(methodId, policy)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun backupFor(id: String): String? {
        val prefs = getSharedPreferences("chain",0)
        if (prefs.getString("primary", null) != id) return null
        return prefs.getString("backup", null)?.takeIf { backup ->
            backup != id && MethodRegistry.methods.any { it.id == backup && it.isAvailable }
        }
    }

    private var chainWatch: Job? = null

    private fun watchChain(id: String, backup: String, generation: Long) {
        chainWatch?.cancel()
        chainWatch = serviceScope.launch {
            fun current() = generation == startRequestGeneration && !userDisconnected &&
                activeMethodId == id && ownedMethodId == id &&
                VpnStateBus.state.value.phase == ConnectionPhase.CONNECTED
            val engine = MethodRegistry.engineFor(id)
            var failures = 0
            while (current()) {
                delay(30000)
                if (!current()) break
                val ok = runCatching {
                    engine.isRunning() && when (engine) {
                        is MozillaEngine -> engine.readExitIp(applicationContext).isSuccess
                        is io.aimobix.vpn.engine.tor.TorEngine -> engine.readExitIp().isSuccess
                        is io.aimobix.vpn.engine.psiphon.PsiphonEngine -> engine.readExitIp().isSuccess
                        is io.aimobix.vpn.engine.googlescript.GoogleScriptEngine ->
                            engine.readExitIp(applicationContext).isSuccess
                        else -> true
                    }
                }.getOrDefault(false)
                failures = if (ok) 0 else failures + 1
                if (failures < 3) continue
                recoveryMutex.withLock {
                    if (!current()) return@withLock
                    chainWatch = null
                    if (!stopTunnel(false, methodId=id, keepForeground=true, switchingTo=backup)) {
                        if (generation == startRequestGeneration && !userDisconnected) {
                            VpnStateBus.setError("توقف روش قبلی تأیید نشد")
                            stopForegroundCompat()
                            stopSelf()
                        }
                        return@withLock
                    }
                    if (generation == startRequestGeneration && !userDisconnected && activeMethodId == id) {
                        activeMethodId = backup
                        preferencesStore.setSelectedMethod(backup)
                        startTunnel(backup, currentPolicy())
                    }
                }
                break
            }
        }
    }

    private suspend fun startTunnel(methodId: String, policy: GlobalVpnPolicy) {
        val generation = startRequestGeneration
        val backup = backupFor(methodId)
        var switch = false
        val accepted = startGate.runStart(
            onDeclined = { reason ->
                ConnectTrace.record("startGate declined: $reason")
                if (reason == EngineStartGate.DeclineReason.STOPPING) {
                    stopForegroundCompat()
                }
            },
        ) { session ->
            // Wait inside the start gate, so Stop can cancel even while the
            // persisted rules are loading off the main thread.
            if (policy.blockAds) AdBlockRepository.init(applicationContext)
            if (!session.isCurrent()) return@runStart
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
            ownedMethodId = methodId
            session.publishIfCurrent { VpnStateBus.setConnecting(methodId, "Starting engine…") }
            try {
                // First connects race the network and the engine's own warm-up: a transient
                // failure is retried automatically instead of making the user toggle the
                // button (Lantern once needed ~10 manual tries; every method gets this).
                var startAttempt = 0
                var deadlineHit = false
                while (true) {
                    try {
                        session.executeWithDeadline(
                            timeoutMs = when (methodId) {
                                // dnstt walks a resolver scan and several slow batches after the fast
                                // transports fail; 900 s was consumed before the tunnel could finish.
                                "tor" -> 1_800_000L
                                "googlescript" -> 155_000L
                                "psiphon" -> if (getSharedPreferences("chain",0).getBoolean("torHop",false)) 2150000L else 330000L
                                else -> SpeedConfigProfile.CONNECT_TIMEOUT_MS
                            },
                            onDeadline = {
                                deadlineHit = true
                                val last = ConnectTrace.lastStep.value.ifBlank { "startup" }
                                val msg = "Connection timed out at: $last"
                                ConnectTrace.record("TIMEOUT: $msg")
                                ConnectTrace.refreshErrorDiagnostics()
                                VpnStateBus.setError(msg)
                            },
                        ) {
                            engine.start(
                                vpnService = this@AimobixVpnService,
                                createBuilder = { this@AimobixVpnService.Builder() },
                                policy = policy,
                            )
                        }
                        break
                    } catch (ce: kotlinx.coroutines.CancellationException) {
                        throw ce
                    } catch (failure: Throwable) {
                        val desc = describeThrowable(failure)
                        val retryable = methodId != "psiphon" && backup == null && !deadlineHit && startAttempt < MAX_START_RETRIES &&
                            !userDisconnected && ownedMethodId == methodId &&
                            !desc.contains("permission", ignoreCase = true) &&
                            // Deterministic config problems (empty cache, unsupported
                            // type, missing core) never fix themselves by retrying.
                            failure !is EngineConfigurationException
                        if (!retryable || !stopEngine(methodId)) throw failure
                        startAttempt++
                        ConnectTrace.record("Auto-retry $startAttempt/$MAX_START_RETRIES after: $desc")
                        session.publishIfCurrent {
                            VpnStateBus.setConnecting(methodId, "Retry $startAttempt/$MAX_START_RETRIES…")
                        }
                        delay(2_000L * startAttempt)
                    }
                }
                val location = runCatching { engine.currentLocation() }.getOrDefault("")
                val published = session.publishIfCurrent {
                    ConnectTrace.record("CONNECTED${if (location.isNotBlank()) " ($location)" else ""}")
                    powerLock.acquire(this@AimobixVpnService)
                    VpnStateBus.setConnected(methodId, location)
                    if (methodId == LanternEngine.ID) {
                        // Lantern owns a more detailed physical-network monitor in its native bridge.
                        UnderlyingNetworkMonitor.stop()
                    } else {
                        UnderlyingNetworkMonitor.start(this@AimobixVpnService) { online, reason ->
                            onUnderlyingNetworkChanged(methodId, online, reason)
                        }
                    }
                    // App UID bypasses the TUN for all of these (own-UID exclusion prevents loops),
                    // so a direct probe would measure the physical line and could trigger
                    // bogus DNS-failover / recovery actions. Do not probe.
                    LiveTelemetryTracker.start(
                        probeAppRoute = methodId != MozillaEngine.ID && methodId != "tor" &&
                            methodId != LanternEngine.ID && methodId != "googlescript" && methodId != "psiphon",
                    ) {
                        if (methodId == LanternEngine.ID) {
                            requestDnsFailover(this@AimobixVpnService)
                        } else {
                            requestTunnelRecovery(
                                this@AimobixVpnService,
                                methodId,
                                "live tunnel data probe stalled",
                            )
                        }
                    }
                    promoteForeground(connectedNotificationText(methodId))
                    if (backup != null) watchChain(methodId, backup, generation)
                    refreshQuickTile()
                }
                if (!published) {
                    ConnectTrace.record("Start finished after cancel; stopping engine")
                    runCatching { stopEngine(methodId) }
                }
            } catch (ce: CancellationException) {
                ConnectTrace.record("Start cancelled")
                withContext(NonCancellable) { runCatching { stopEngine(methodId) } }
                throw ce
            } catch (t: Throwable) {
                val desc = describeThrowable(t)
                Log.e(TAG, "Failed to start VPN engine ($methodId): $desc", t)
                ConnectTrace.record("ERROR: $desc")
                ConnectTrace.refreshErrorDiagnostics()
                val stopped = runCatching { stopEngine(methodId) }.getOrDefault(false)
                if (stopped && backup != null && !userDisconnected && generation == startRequestGeneration) {
                    switch = session.publishIfCurrent { VpnStateBus.setConnecting(backup, "اتصال به روش پشتیبان") }
                    return@runStart
                }
                session.publishIfCurrent { VpnStateBus.setError(desc) }
                stopForegroundCompat()
                refreshQuickTile()
                stopSelf()
            }
        }
        if (switch && backup != null && generation == startRequestGeneration && !userDisconnected &&
            activeMethodId == methodId) {
            activeMethodId = backup
            preferencesStore.setSelectedMethod(backup)
            startTunnel(backup, currentPolicy())
        }
        if (!accepted) {
            Log.d(TAG, "Ignored overlapping start request for $methodId")
        }
    }

    private fun onUnderlyingNetworkChanged(methodId: String, online: Boolean, reason: String) {
        networkRecoveryJob?.cancel()
        networkRecoveryJob = null
        runCatching { MethodRegistry.engineFor(methodId).onPhysicalNetworkChanged(online) }
            .onFailure { AppLog.warn(LogCategory.NET, "engine network-change hook failed: ${it.message}") }
        if (online) {
            // H+ / 5G / Wi-Fi handover: re-bind the VPN to the new physical uplink so the
            // platform routes new sockets (and validation) through it instead of the dead link.
            val phys = UnderlyingNetworkMonitor.currentPhysicalNetwork()
            if (phys != null) {
                runCatching { setUnderlyingNetworks(arrayOf(phys)) }
                    .onFailure { AppLog.warn(LogCategory.NET, "setUnderlyingNetworks failed: ${it.message}") }
            }
        }
        if (!online) {
            AppLog.warn(LogCategory.NET, "Physical network unavailable; holding $methodId tunnel for link recovery")
            return
        }
        VpnStateBus.requestIpRefresh()
        if (methodId == MozillaEngine.ID || methodId == "tor" || methodId == "googlescript" || methodId == "psiphon") {
            // These engines exclude this UID; app-route canaries are not VPN tests.
            AppLog.info(LogCategory.NET, "$methodId excludes the app UID; skipping direct-route recovery probe")
            return
        }
        networkRecoveryJob = serviceScope.launch {
            // Give OpenVPN/WireGuard their native handover window before deciding the tunnel is stale.
            delay(NETWORK_HANDOVER_SETTLE_MS)
            networkRecoveryJob = null
            attemptTunnelRecovery(methodId, reason)
        }
    }

    private suspend fun attemptTunnelRecovery(methodId: String, reason: String) {
        val generationAtTrigger = startRequestGeneration
        recoveryMutex.withLock {
            if (generationAtTrigger != startRequestGeneration || userDisconnected || activeMethodId != methodId) return@withLock
            if (!MethodRegistry.engineFor(methodId).capabilities.isVpnTunnel) return@withLock
            val phase = VpnStateBus.state.value.phase
            if (phase != ConnectionPhase.CONNECTED && phase != ConnectionPhase.ERROR) return@withLock
            if (!UnderlyingNetworkMonitor.hasPhysicalNetwork()) {
                AppLog.info(LogCategory.NET, "Recovery deferred ($reason): no validated physical uplink")
                return@withLock
            }
            // One failed request on a weak link is not a dead tunnel: tearing it down drops every
            // open stream, so require several consecutive failures before reconnecting.
            var alive = false
            if (phase == ConnectionPhase.CONNECTED) {
                for (attempt in 1..RECOVERY_PROBE_ATTEMPTS) {
                    alive = LiveTelemetryTracker.probeTunnelDataPath()
                    if (alive || attempt == RECOVERY_PROBE_ATTEMPTS) break
                    delay(RECOVERY_PROBE_RETRY_MS)
                }
            }
            if (alive) {
                AppLog.info(LogCategory.NET, "Tunnel data probe recovered after $reason; keeping the existing session")
                return@withLock
            }
            // The canary suspends while the user may disconnect or select another engine.
            if (generationAtTrigger != startRequestGeneration || userDisconnected || activeMethodId != methodId) return@withLock
            val phaseAfterProbe = VpnStateBus.state.value.phase
            if (phaseAfterProbe != ConnectionPhase.CONNECTED && phaseAfterProbe != ConnectionPhase.ERROR) return@withLock

            val now = SystemClock.elapsedRealtime()
            if (lastTunnelRecoveryAtMs > 0L && now - lastTunnelRecoveryAtMs < TUNNEL_RECOVERY_COOLDOWN_MS) {
                AppLog.info(LogCategory.NET, "Suppressing duplicate tunnel recovery ($reason)")
                return@withLock
            }
            lastTunnelRecoveryAtMs = now
            AppLog.warn(LogCategory.VPN, "Tunnel data path failed after $reason; reconnecting the same engine ($methodId)")
            ConnectTrace.record("Tunnel recovery: $methodId ($reason)")
            VpnStateBus.updateDetail("Reconnecting after network change…")

            // Keep the physical callback alive across this controlled restart. It is stopped
            // automatically on an intentional disconnect or when the service is destroyed.
            stopTunnel(
                stopServiceAfter = false,
                keepUnderlyingMonitor = true,
                methodId = methodId,
                keepForeground = true,
            )
            if (generationAtTrigger != startRequestGeneration || userDisconnected || activeMethodId != methodId) return@withLock
            if (!UnderlyingNetworkMonitor.hasPhysicalNetwork()) {
                lastTunnelRecoveryAtMs = 0L
                VpnStateBus.setError("Physical network unavailable; waiting for link recovery")
                promoteForeground(connectingNotificationText(methodId))
                AppLog.info(LogCategory.NET, "Uplink disappeared during recovery; waiting for the next network callback")
                return@withLock
            }
            promoteForeground(connectingNotificationText(methodId))
            startTunnel(methodId, currentPolicy())
        }
    }

    private suspend fun stopTunnel(
        stopServiceAfter: Boolean,
        keepUnderlyingMonitor: Boolean = false,
        methodId: String? = ownedMethodId,
        keepForeground: Boolean = false,
        switchingTo: String? = null,
    ): Boolean {
        var stopped = false
        chainWatch?.cancel()
        chainWatch = null
        if (!keepUnderlyingMonitor) {
            networkRecoveryJob?.cancel()
            networkRecoveryJob = null
            UnderlyingNetworkMonitor.stop()
        }
        startGate.runStop(
            onMarkStopping = {
                ConnectTrace.record("Stopping tunnel…")
                VpnStateBus.setDisconnecting()
            },
        ) {
            try {
                stopped = methodId == null || stopEngine(methodId)
                if (ownedMethodId == methodId) ownedMethodId = null
            } catch (t: Throwable) {
                if (ownedMethodId == methodId) ownedMethodId = null
                Log.w(TAG, "Error stopping engine", t)
                ConnectTrace.record("Stop warning: ${describeThrowable(t)}")
            }
            LiveTelemetryTracker.stop()
            powerLock.release()
            ConnectTrace.record("Disconnected")
            // During a method switch the button must keep showing the new attempt, not "off".
            if (switchingTo == null || userDisconnected) VpnStateBus.setDisconnected()
            else VpnStateBus.setConnecting(switchingTo, "Switching method…")
            if (!keepForeground) stopForegroundCompat()
            refreshQuickTile()
            if (stopServiceAfter) {
                stopSelf()
            }
        }
        return stopped
    }

    /** A core that will not stop is left behind after a few seconds so the app stays usable. */
    private suspend fun stopEngine(methodId: String): Boolean {
        if (!runAbandonable(ENGINE_STOP_TIMEOUT_MS) { MethodRegistry.engineFor(methodId).stop() }) {
            ConnectTrace.record("$methodId did not stop in ${ENGINE_STOP_TIMEOUT_MS / 1000}s; continuing without it")
            return false
        }
        return true
    }

    override fun onRevoke() {
        val currentMethod = ownedMethodId
        if (currentMethod == ProtonEngine.ID) {
            // WireGuard GoBackend$VpnService owns the live TUN interface when Proton is active;
            // Android fires onRevoke() on AimobixVpnService during Lantern -> Proton handoff.
            ConnectTrace.record("Service.onRevoke() ignored during Proton GoBackend ownership")
            super.onRevoke()
            return
        }
        userDisconnected = true
        startRequestGeneration++
        ConnectTrace.record("Service.onRevoke() (another VPN took over)")
        networkRecoveryJob?.cancel()
        networkRecoveryJob = null
        UnderlyingNetworkMonitor.stop()
        LiveTelemetryTracker.stop()
        teardownScope.launch {
            startGate.runStop(onMarkStopping = { VpnStateBus.setDisconnecting() }) {
                if (currentMethod != null) runCatching { stopEngine(currentMethod) }
                if (ownedMethodId == currentMethod) ownedMethodId = null
                VpnStateBus.setDisconnected()
                refreshQuickTile()
            }
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        userDisconnected = true
        startRequestGeneration++
        ConnectTrace.record("Service.onDestroy()")
        networkRecoveryJob?.cancel()
        networkRecoveryJob = null
        UnderlyingNetworkMonitor.stop()
        LiveTelemetryTracker.stop()
        powerLock.release()
        val currentMethod = ownedMethodId
        teardownScope.launch {
            startGate.runStop {
                if (currentMethod != null) runCatching { stopEngine(currentMethod) }
                if (ownedMethodId == currentMethod) ownedMethodId = null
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
            // A configuration error is written for the user, not for logging —
            // surface it without the class-name prefix (e.g. in the error banner).
            parts.add(
                if (cur is EngineConfigurationException && msg != null) msg
                else if (msg != null) "$kind: $msg" else kind,
            )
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
        const val ACTION_APPLY_POLICY = "io.aimobix.vpn.action.APPLY_POLICY"
        const val ACTION_REFRESH_SERVERS = "io.aimobix.vpn.action.REFRESH_SERVERS"
        const val ACTION_TEST_SERVERS = "io.aimobix.vpn.action.TEST_SERVERS"
        const val ACTION_TEST_SINGLE_SERVER = "io.aimobix.vpn.action.TEST_SINGLE_SERVER"
        const val ACTION_DNS_FAILOVER = "io.aimobix.vpn.action.DNS_FAILOVER"
        const val ACTION_RECOVER_TUNNEL = "io.aimobix.vpn.action.RECOVER_TUNNEL"
        const val ACTION_SELECT_SERVER = "io.aimobix.vpn.action.SELECT_SERVER"
        @Volatile
        private var userDisconnected: Boolean = false
        const val EXTRA_METHOD_ID = "extra_method_id"
        const val EXTRA_SMART_ROUTING = "extra_smart_routing"
        const val EXTRA_RESTART_IF_NEEDED = "extra_restart_if_needed"
        const val EXTRA_FETCH_REMOTE = "extra_fetch_remote"
        const val EXTRA_SERVER_TAG = "extra_server_tag"
        const val EXTRA_PROTOCOL_FILTER = "extra_protocol_filter"
        const val EXTRA_RECOVERY_REASON = "extra_recovery_reason"
        const val CHANNEL_ID = "aimobix_vpn_status"
        private const val NOTIFICATION_ID = 1001
        private const val NETWORK_HANDOVER_SETTLE_MS = 6_000L
        private const val ENGINE_STOP_TIMEOUT_MS = 8_000L
        private const val RECOVERY_PROBE_ATTEMPTS = 3
        private const val RECOVERY_PROBE_RETRY_MS = 4_000L
        private const val TUNNEL_RECOVERY_COOLDOWN_MS = 45_000L
        /** Automatic retries of a failed first connect, before the user sees an error. */
        private const val MAX_START_RETRIES = 3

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
            }
        }

        fun start(context: Context, methodId: String, @Suppress("UNUSED_PARAMETER") smartRouting: Boolean = true) {
            if (!MethodRegistry.engineFor(methodId).capabilities.isVpnTunnel) return
            val intent = Intent(context, AimobixVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_METHOD_ID, methodId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            checkNotNull(context.startService(Intent(context, AimobixVpnService::class.java).apply { action = ACTION_STOP }))
        }

        fun applyPolicy(
            context: Context,
            restartIfNeeded: Boolean = false,
            methodId: String = VpnStateBus.state.value.activeMethodId,
        ): Boolean = runCatching {
            context.startService(
                Intent(context, AimobixVpnService::class.java).apply {
                    action = ACTION_APPLY_POLICY
                    putExtra(EXTRA_METHOD_ID, methodId)
                    putExtra(EXTRA_RESTART_IF_NEEDED, restartIfNeeded)
                }
            ) != null
        }.getOrDefault(false)

        fun refreshServers(
            context: Context,
            methodId: String,
            fetchRemote: Boolean = false,
            protocolFilter: String = ProtonProtocol.WIREGUARD.key,
        ) {
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply {
                        action = ACTION_REFRESH_SERVERS
                        putExtra(EXTRA_METHOD_ID, methodId)
                        putExtra(EXTRA_FETCH_REMOTE, fetchRemote)
                        putExtra(EXTRA_PROTOCOL_FILTER, protocolFilter)
                    }
                )
            }
        }

        fun testServers(
            context: Context,
            methodId: String,
            protocolFilter: String = ProtonProtocol.WIREGUARD.key,
        ) {
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply {
                        action = ACTION_TEST_SERVERS
                        putExtra(EXTRA_METHOD_ID, methodId)
                        putExtra(EXTRA_PROTOCOL_FILTER, protocolFilter)
                    }
                )
            }
        }

        fun testSingleServer(context: Context, methodId: String, tag: String) {
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply {
                        action = ACTION_TEST_SINGLE_SERVER
                        putExtra(EXTRA_METHOD_ID, methodId)
                        putExtra(EXTRA_SERVER_TAG, tag)
                    }
                )
            }
        }

        fun requestDnsFailover(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply {
                        action = ACTION_DNS_FAILOVER
                    }
                )
            }
        }

        fun requestTunnelRecovery(context: Context, methodId: String, reason: String) {
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply {
                        action = ACTION_RECOVER_TUNNEL
                        putExtra(EXTRA_METHOD_ID, methodId)
                        putExtra(EXTRA_RECOVERY_REASON, reason)
                    }
                )
            }
        }

        fun selectServer(
            context: Context,
            methodId: String,
            tag: String,
            protocolFilter: String? = null,
        ) {
            if (methodId == ProtonEngine.ID) {
                runCatching {
                    ProtonStore.init(context.applicationContext)
                    ProtonStore.selectConfig(tag, protocolFilter)
                }.onFailure { error ->
                    val reason = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
                    AppLog.warn(LogCategory.PROTON, "Could not persist Proton server selection before dispatch: $reason")
                }
            }
            runCatching {
                context.startService(
                    Intent(context, AimobixVpnService::class.java).apply {
                        action = ACTION_SELECT_SERVER
                        putExtra(EXTRA_METHOD_ID, methodId)
                        putExtra(EXTRA_SERVER_TAG, tag)
                        if (!protocolFilter.isNullOrBlank()) {
                            putExtra(EXTRA_PROTOCOL_FILTER, protocolFilter)
                        }
                    }
                )
            }
        }
    }
}
