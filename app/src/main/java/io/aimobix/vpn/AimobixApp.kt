package io.aimobix.vpn

import android.app.Application
import io.aimobix.vpn.data.EngineUpdateRepository
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.data.PublicIpService
import io.aimobix.vpn.service.AimobixVpnService
import io.aimobix.vpn.worker.EngineUpdateWorker

class AimobixApp : Application() {

    lateinit var preferencesStore: PreferencesStore
        private set

    lateinit var publicIpService: PublicIpService
        private set

    lateinit var engineUpdateRepository: EngineUpdateRepository
        private set

    override fun onCreate() {
        super.onCreate()
        preferencesStore = PreferencesStore(this)
        publicIpService = PublicIpService()
        engineUpdateRepository = EngineUpdateRepository(this, preferencesStore)

        AimobixVpnService.ensureNotificationChannel(this)

        if (preferencesStore.settings.value.dailyEngineSync) {
            EngineUpdateWorker.schedule(this)
        }
    }
}
