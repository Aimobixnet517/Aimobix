package io.aimobix.vpn

import android.app.Application
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.service.AimobixVpnService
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
        preferencesStore = PreferencesStore(this)
        publicIpService = PublicIpService()
        engineUpdateRepository = EngineUpdateRepository(this, preferencesStore)

        AimobixVpnService.ensureNotificationChannel(this)

        if (preferencesStore.settings.value.dailyEngineSync) {
            EngineUpdateWorker.schedule(this)
        }
    }

    /**
     * Records the last uncaught JVM exception locally inside app-private storage (no network,
     * no telemetry, no extra permission) so crashes on any device can be inspected in Settings.
     */
    private fun installLocalCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val body = "[$stamp] Thread=${thread.name}\n${sw.toString().take(3500)}"
                crashLogFile(this).writeText(body)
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
