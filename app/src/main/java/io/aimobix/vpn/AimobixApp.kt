package io.aimobix.vpn

import android.app.Application
import android.os.Build
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.engine.GlobalDnsResolver
import io.aimobix.vpn.engine.ProtonStore
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.worker.AdBlockUpdateWorker
import io.aimobix.vpn.worker.EngineUpdateWorker
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AimobixApp : Application() {

    lateinit var preferencesStore: PreferencesStore
        private set

    lateinit var publicIpService: PublicIpService
        private set

    lateinit var engineUpdateRepository: EngineUpdateRepository
        private set

    override fun onCreate() {
        super.onCreate()
        installLocalCrashRecorder()
        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) dataDir else filesDir
        ConnectTrace.attachStorage(filesDir, dataRoot)
        AppLog.info(LogCategory.APP, "Aimobix starting (sdk=${Build.VERSION.SDK_INT})")

        preferencesStore = PreferencesStore(this)
        publicIpService = PublicIpService()
        engineUpdateRepository = EngineUpdateRepository(this, preferencesStore)

        val current = preferencesStore.settings.value
        ProtonStore.init(this)
        AdBlockRepository.init(this, current.blockAds)
        GlobalDnsResolver.updateConfig(current.dnsConfig)
        AppLog.setLowOverheadMode(current.gamingMode)

        AimobixVpnService.ensureNotificationChannel(this)

        if (current.dailyEngineSync) {
            EngineUpdateWorker.schedule(this)
        }
        if (current.blockAds) {
            AdBlockUpdateWorker.schedule(this)
        }
    }

    private fun installLocalCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val body = "[$stamp] Thread=${thread.name}\n${sw.toString().take(3500)}"
                crashLogFile(this).writeText(body)
                AppLog.error(LogCategory.APP, "CRASH on ${thread.name}: ${throwable::class.java.simpleName}: ${throwable.message}")
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        fun crashLogFile(app: android.content.Context): File =
            File(app.filesDir, "last_crash.txt")

        fun readLastCrash(context: android.content.Context): String =
            runCatching {
                val f = crashLogFile(context)
                if (f.exists()) f.readText().trim() else ""
            }.getOrDefault("")

        fun clearLastCrash(context: android.content.Context) {
            runCatching { crashLogFile(context).delete() }
        }
    }
}
