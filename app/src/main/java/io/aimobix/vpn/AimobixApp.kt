package io.aimobix.vpn

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.engine.core.GlobalDnsResolver
import io.aimobix.vpn.engine.proton.ProtonStore
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.security.SecureVault
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.worker.AdBlockUpdateWorker
import io.aimobix.vpn.worker.EngineUpdateWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AimobixApp : Application() {

    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var adBlockStartup: kotlinx.coroutines.Deferred<Unit>? = null

    suspend fun awaitAdBlock() {
        adBlockStartup?.await()
    }

    lateinit var preferencesStore: PreferencesStore
        private set

    lateinit var publicIpService: PublicIpService
        private set

    lateinit var engineUpdateRepository: EngineUpdateRepository
        private set

    override fun onCreate() {
        super.onCreate()
        appContextRef = this
        val processName = currentProcessName(this)
        val inProtonProcess = processName.endsWith(":proton")

        installLocalCrashRecorder(inProtonProcess)
        AimobixVpnService.ensureNotificationChannel(this)

        // Isolate WireGuard's Go runtime (`libwg-go.so`) strictly inside `:proton`.
        // Skipping Lantern, AdBlock, and WorkManager here guarantees `libgojni.so` NEVER
        // loads into the same OS process as `libwg-go.so`, preventing Go signal collisions.
        if (inProtonProcess || processName.endsWith(":torpt") || processName.endsWith(":tor")) {
            return
        }

        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) dataDir else filesDir
        ConnectTrace.attachStorage(filesDir, dataRoot)
        AppLog.info(LogCategory.APP, "Aimobix starting (sdk=${Build.VERSION.SDK_INT}, proc=$processName)")
        // Java's uncaught-exception handler cannot capture native crashes or OS kills.
        // Record Android's previous-process exit metadata without dumping private traces.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = getSystemService(ActivityManager::class.java)
                val previous = am?.getHistoricalProcessExitReasons(packageName, 0, 5)
                    ?.firstOrNull { it.processName == processName && it.pid != Process.myPid() }
                if (previous != null) {
                    AppLog.warn(LogCategory.APP,
                        "Previous process exit: reason=${previous.reason}, status=${previous.status}, " +
                            "time=${previous.timestamp}, importance=${previous.importance}, " +
                            "description=${SecureVault.redactSensitive(previous.description.orEmpty()).take(200)}, " +
                            "pssKb=${previous.pss}, rssKb=${previous.rss}")
                }
            }
        }

        // Warm up hardware-backed AES-256-GCM key before `:proton` ever accesses the vault.
        SecureVault.encrypt("init")

        preferencesStore = PreferencesStore(this)
        // Promote any theme queued via "بعداً" on the previous run BEFORE any UI or splash draws!
        preferencesStore.consumePendingThemeIfAny()
        val initialPalette = io.aimobix.vpn.ui.theme.AimobixThemePalettes.resolve(preferencesStore.settings.value)
        io.aimobix.vpn.ui.theme.AimobixColors.applyPalette(initialPalette)
        // ALWAYS reconcile the launcher icon on cold start (idempotent, state-checked):
        // self-heals any previously failed/missed apply so the home-screen icon can never
        // stay stuck on a random/old color while the in-app theme already changed.
        io.aimobix.vpn.ui.theme.AppIconSwitcher.applyIconForPalette(this, initialPalette)
        publicIpService = PublicIpService(this)
        engineUpdateRepository = EngineUpdateRepository(this, preferencesStore)

        val current = preferencesStore.settings.value
        ProtonStore.init(this)
        adBlockStartup = startupScope.async { AdBlockRepository.init(this@AimobixApp, current.blockAds) }
        GlobalDnsResolver.updateConfig(current.dnsConfig)

        if (current.dailyEngineSync) {
            EngineUpdateWorker.schedule(this)
        }
        // SlipNet's own worker checks its per-method toggle inside doWork, so the
        // schedule survives the user flipping the setting on after app start.
        io.aimobix.vpn.worker.SlipnetUpdateWorker.schedule(this)
        // Bundled public-config snapshot — keeps SlipNet connectable from the very
        // first launch, even with a cold cache and zero network (total blackout).
        startupScope.launch {
            runCatching { io.aimobix.vpn.engine.slipnet.SlipnetSources.importSeed(this@AimobixApp) }
        }
        if (current.blockAds) {
            AdBlockUpdateWorker.schedule(this)
        }
    }

    private fun installLocalCrashRecorder(inProtonProcess: Boolean) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val redacted = SecureVault.redactSensitive(sw.toString().take(3500))
                val tag = if (inProtonProcess) ":proton" else "main"
                val body = "[$stamp] Proc=$tag Thread=${thread.name}\n$redacted"
                val f = crashLogFile(this)
                f.writeText(body)
                SecureVault.restrictFilePermissions(f)
                if (!inProtonProcess) {
                    AppLog.error(LogCategory.APP, "CRASH on ${thread.name}: ${throwable::class.java.simpleName}: ${throwable.message}")
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        /**
         * Process-wide application context. Engines that receive a refresh/test
         * dispatch from the VPN service BEFORE any warmUp()/start() ran (e.g.
         * opening the configs sheet right after app launch) use this as fallback
         * so they can still load & publish their own server list.
         */
        @Volatile
        private var appContextRef: Context? = null

        val appContextOrNull: Context?
            get() = appContextRef

        fun currentProcessName(context: Context): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { Application.getProcessName() }.getOrNull()?.let {
                    if (it.isNotBlank()) return it
                }
            }
            runCatching {
                val pid = Process.myPid()
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
            }.getOrNull()?.let { if (it.isNotBlank()) return it }
            return runCatching {
                File("/proc/self/cmdline").readText().trim { it <= ' ' || it == '\u0000' }
            }.getOrDefault(context.packageName)
        }

        fun crashLogFile(app: Context): File =
            File(app.filesDir, "last_crash.txt")

        fun readLastCrash(context: Context): String =
            runCatching {
                val f = crashLogFile(context)
                if (f.exists()) f.readText().trim() else ""
            }.getOrDefault("")

        fun clearLastCrash(context: Context) {
            runCatching { crashLogFile(context).delete() }
        }
    }
}
