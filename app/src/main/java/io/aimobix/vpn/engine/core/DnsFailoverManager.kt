package io.aimobix.vpn.engine.core

import android.os.SystemClock
import io.aimobix.vpn.data.PreferencesStore
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Automatic DNS failover recovery when a connected VPN method stops passing traffic:
 *  1. First tests the **currently active DNS** directly to check whether it pings/responds.
 *  2. If the active DNS responds, does NOTHING (avoids disrupting a live DNS configuration).
 *  3. If the active DNS fails:
 *       - Disconnects the active VPN cleanly.
 *       - Tests EVERY available DNS preset **row by row** (`DnsConfigHelper.PRESETS`).
 *       - Applies the FIRST responding DNS to [PreferencesStore] & [GlobalDnsResolver].
 *       - Reconnects the same active VPN method automatically!
 */
object DnsFailoverManager {

    private val running = AtomicBoolean(false)
    private val lastAttemptMs = AtomicLong(0L)

    suspend fun runIfNeeded(
        preferencesStore: PreferencesStore,
        activeMethodId: String,
        disconnectNow: suspend () -> Unit,
        reconnectNow: suspend () -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        val now = SystemClock.elapsedRealtime()
        val prev = lastAttemptMs.get()
        if (prev > 0L && now - prev < SpeedConfigProfile.DNS_FAILOVER_COOLDOWN_MS) {
            return@withContext false
        }
        if (!running.compareAndSet(false, true)) return@withContext false

        try {
            lastAttemptMs.set(now)
            val currentCfg = preferencesStore.settings.value.dnsConfig
            val currentResult = testConfig(currentCfg)
            if (currentResult.ok) {
                AppLog.info(
                    LogCategory.DNS,
                    "Failover check: active DNS (${DnsConfigHelper.summaryLabel(currentCfg)}) OK (${currentResult.latencyMs}ms)"
                )
                return@withContext false
            }

            AppLog.warn(
                LogCategory.DNS,
                "Active DNS unreachable (${DnsConfigHelper.summaryLabel(currentCfg)}: ${currentResult.error}) — disconnecting to probe DNS list row by row"
            )
            VpnStateBus.updateDetail("DNS check failed — disconnecting…")
            disconnectNow()

            // Test every available DNS preset row by row until one responds!
            val currentKey = "${currentCfg.mode.key}:${currentCfg.presetId}"
            var winner: DnsConfig? = null
            var winnerMs = 0L

            for (preset in DnsConfigHelper.PRESETS) {
                val candidateKey = "${preset.mode.key}:${preset.id}"
                if (candidateKey == currentKey) continue
                VpnStateBus.updateDetail("Testing DNS: ${preset.labelEn}…")
                val res = GlobalDnsResolver.testDns(
                    targetId = preset.id,
                    mode = preset.mode,
                    primary = preset.primary,
                    secondary = preset.secondary,
                )
                if (res.ok) {
                    winner = DnsConfig(
                        mode = preset.mode,
                        presetId = preset.id,
                        customDot = currentCfg.customDot,
                        customDoh = currentCfg.customDoh,
                        customIpv4Primary = currentCfg.customIpv4Primary,
                        customIpv4Secondary = currentCfg.customIpv4Secondary,
                        customIpv6Primary = currentCfg.customIpv6Primary,
                        customIpv6Secondary = currentCfg.customIpv6Secondary,
                    )
                    winnerMs = res.latencyMs
                    AppLog.info(LogCategory.DNS, "DNS failover winner: ${preset.labelEn} (${res.latencyMs}ms)")
                    break
                }
            }

            if (winner != null) {
                preferencesStore.setDnsConfig(winner)
                GlobalDnsResolver.updateConfig(winner)
                VpnStateBus.updateDetail("Switched DNS -> ${DnsConfigHelper.summaryLabel(winner)} (${winnerMs}ms), reconnecting…")
            } else {
                AppLog.warn(LogCategory.DNS, "No alternative DNS responded; reconnecting $activeMethodId with current config")
                VpnStateBus.updateDetail("Reconnecting $activeMethodId…")
            }

            reconnectNow()
            winner != null
        } finally {
            running.set(false)
        }
    }

    private suspend fun testConfig(cfg: DnsConfig) = when (cfg.mode) {
        DnsMode.AUTO -> GlobalDnsResolver.testDns("active_auto", DnsMode.AUTO, "")
        DnsMode.DOT -> {
            val ep = DnsConfigHelper.activeEndpoints(cfg).second.firstOrNull().orEmpty()
            GlobalDnsResolver.testDns("active_dot", DnsMode.DOT, ep)
        }
        DnsMode.DOH -> {
            val ep = DnsConfigHelper.activeEndpoints(cfg).second.firstOrNull().orEmpty()
            GlobalDnsResolver.testDns("active_doh", DnsMode.DOH, ep)
        }
        DnsMode.IPV4 -> {
            val eps = DnsConfigHelper.activeEndpoints(cfg).second
            GlobalDnsResolver.testDns("active_v4", DnsMode.IPV4, eps.getOrElse(0) { "" }, eps.getOrElse(1) { "" })
        }
        DnsMode.IPV6 -> {
            val eps = DnsConfigHelper.activeEndpoints(cfg).second
            GlobalDnsResolver.testDns("active_v6", DnsMode.IPV6, eps.getOrElse(0) { "" }, eps.getOrElse(1) { "" })
        }
    }
}
