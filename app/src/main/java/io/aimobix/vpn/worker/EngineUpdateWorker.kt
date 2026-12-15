package io.aimobix.vpn.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.aimobix.vpn.AimobixApp
import java.util.concurrent.TimeUnit

/**
 * Runs once every 24 hours on a metered/unmetered network to keep Lantern engine metadata fresh
 * without downloading or executing untrusted binaries.
 */
class EngineUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as AimobixApp
        if (!app.preferencesStore.settings.value.dailyEngineSync) {
            return Result.success()
        }
        val result = app.engineUpdateRepository.syncDailyManifest()
        return if (result.lastCheckError == null) Result.success() else Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "aimobix_daily_lantern_sync"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<EngineUpdateWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }
}
