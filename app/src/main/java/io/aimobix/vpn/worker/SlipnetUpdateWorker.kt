package io.aimobix.vpn.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.aimobix.vpn.engine.slipnet.SlipnetSources
import io.aimobix.vpn.engine.slipnet.SlipnetStore
import java.util.concurrent.TimeUnit

/**
 * Daily refresh of the SlipNet config sources (GitHub collectors + Telegram
 * previews). The cache itself is never cleared, so a failed/offline run leaves
 * every previously fetched config intact and connectable.
 */
class SlipnetUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!SlipnetStore.loadSettings(applicationContext).autoUpdateSources) {
            return Result.success()
        }
        val result = runCatching { SlipnetSources.syncAll(applicationContext) }.getOrNull()
            ?: return Result.retry()
        // Every source failing usually means the network is gone; the cache stays
        // untouched either way, so retrying later is safe and cheap.
        return if (result.failedSources >= SlipnetSources.DEFAULT.size) Result.retry() else Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "aimobix_daily_slipnet_sync"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<SlipnetUpdateWorker>(24, TimeUnit.HOURS)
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
