package io.aimobix.vpn.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.service.VpnStateBus
import java.util.concurrent.TimeUnit

/**
 * Periodic 15-minute WorkManager updater for Aimobix's global multi-source AdBlock engine.
 * (15 minutes is Android WorkManager's minimum supported periodic interval.)
 */
class AdBlockUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = PreferencesStore(applicationContext)
        val settings = prefs.settings.value
        val state = VpnStateBus.state.value
        val method = when (state.phase) {
            ConnectionPhase.CONNECTED, ConnectionPhase.CONNECTING -> state.activeMethodId
            else -> settings.selectedMethodId
        }
        if (!settings.blockAds || !MethodRegistry.engineFor(method).capabilities.supportsCustomAdBlockList)
            return Result.success()
        val updated = AdBlockRepository.updateLists(applicationContext, reason = "auto-15m")
        return if (updated.activeSources > 0) Result.success() else Result.retry()
    }

    companion object {
        private const val WORK_NAME = "aimobix_adblock_15m_sync"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<AdBlockUpdateWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
        }
    }
}
