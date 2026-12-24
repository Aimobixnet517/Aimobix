package io.aimobix.vpn.engine.googlescript

import android.content.Context
import android.os.ParcelFileDescriptor
import io.aimobix.vpn.engine.core.EngineConfigurationException
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google Apps Script relay method.
 *
 * Shape mirrors Tor: a loopback SOCKS5 server is bridged into the TUN by hev-socks5-tunnel,
 * but each connection goes through the user's own Apps Script deployment (SNI-fronted to a
 * Google edge IP) instead of a Tor circuit. HTTPS is terminated locally by the app's own CA
 * and re-assembled as plain HTTP requests inside Google's network.
 *
 * No server list exists — the control plane is the user's deployment id + AUTH_KEY, managed
 * in the method's settings panel.
 */
class GoogleScriptEngine : VpnMethodEngine {

    override val descriptor = VpnMethodDescriptor(
        id = ID, nameFa = "گوگل اسکریپت", nameEn = "Google Script", engineTag = "GScript",
        supportsConfigs = false, supportsMethodSettings = true, isAvailable = true,
    )
    override val capabilities = MethodCapabilities(
        supportsCustomAdBlockList = false,
        supportsEncryptedDns = false,
        supportsIpv6Dns = false,
        supportsSplitTunnel = true,
        supportsAutoMtu = false,
        // DNS is answered synthetically by hev (198.18.0.0/15) inside the TUN; numeric DNS
        // choices would do nothing, same as Tor.
        supportsCustomIpDns = false,
    )
    override val isCoreBundled = true

    private val running = AtomicBoolean(false)
    @Volatile private var proxy: GoogleScriptProxy? = null
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var tunConfig: File? = null

    override suspend fun start(
        vpnService: android.net.VpnService,
        createBuilder: () -> android.net.VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) {
        val context = vpnService.applicationContext

        // Fail fast with an actionable message instead of a tunnel that carries nothing.
        if (!GoogleScriptStore.hasRelays(context)) {
            throw EngineConfigurationException(
                "هیچ رلهٔ گوگل اسکریپت تنظیم نشده. از تنظیمات همین متد یک رله اضافه کنید و «تست رله» را بزنید.",
            )
        }
        // Preflight: at least one configured relay must answer *now* — otherwise the user
        // sees a "connected" state with zero traffic. Deterministic problem → no retry loop.
        val relays = GoogleScriptStore.relays(context)
        val sni = GoogleScriptStore.frontDomain(context)
        var preflightOk: GoogleScriptRelay? = null
        for (relay in relays.take(3)) {
            val ip = GoogleScriptStore.nextActiveIp(context)
            val result = withTimeoutOrNull(18_000) {
                withContext(Dispatchers.IO) { GoogleScriptRelay.probe(context, relay, ip, sni) }
            }
            when (result) {
                is RelayResult.Success -> {
                    GoogleScriptStore.markRelayOk(context, relay)
                    preflightOk = relay
                    break
                }
                is RelayResult.AuthFailure -> GoogleScriptStore.cooldownRelay(context, relay, 60)
                is RelayResult.QuotaExhausted -> GoogleScriptStore.cooldownRelay(context, relay, 120)
                else -> Unit
            }
        }
        if (preflightOk == null) {
            throw EngineConfigurationException(
                "رله پاسخ نداد. «تست رله» را بزنید، سپس آی‌پی گوگل را با «اسکن آی‌پی‌های گوگل» دوباره پیدا کنید و AUTH_KEY را چک کنید.",
            )
        }

        val proxyInstance = GoogleScriptProxy(context)
        val socksPort = proxyInstance.start()
        proxy = proxyInstance

        val config = File(vpnService.noBackupFilesDir, HEV_CONFIG_NAME)
        config.writeText(hevConfig(socksPort), Charsets.UTF_8)
        tunConfig = config

        val builder = createBuilder().setSession("Aimobix")
            .setMtu(8500)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("172.19.0.2")
            .addAddress("fdfe:dcba:9876::1", 126)
            .addRoute("::", 0)
        builder.addDisallowedApplication(context.packageName)
        for (pkg in policy.effectiveExcludedPackages(context.packageName)) {
            runCatching { builder.addDisallowedApplication(pkg) }
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        val descriptorFd = builder.establish() ?: error("VPN permission revoked")
        tun = descriptorFd

        val started = try {
            Tun2Socks.start(config.absolutePath, descriptorFd)
        } catch (failure: Throwable) {
            runCatching { proxyInstance.close() }
            proxy = null
            runCatching { descriptorFd.close() }
            tun = null
            throw failure
        }
        if (!started) {
            runCatching { proxyInstance.close() }
            proxy = null
            runCatching { descriptorFd.close() }
            tun = null
            error("hev-socks5-tunnel did not start")
        }
        delay(250)
        check(Tun2Socks.running) { "hev-socks5-tunnel stopped during startup" }
        running.set(true)
        ConnectTrace.record("Google Script: relay ${preflightOk.deploymentId.take(10)}… متصل شد — ${GoogleScriptStore.activeIpPool(context).size} آی‌پی در چرخش")
        VpnStateBus.updatePingMs(measureRelayPing(context))
    }

    override suspend fun stop() {
        running.set(false)
        runCatching { Tun2Socks.stop() }
        runCatching { proxy?.close() }
        proxy = null
        runCatching { tun?.close() }
        tun = null
    }

    override suspend fun refreshConfig() {
        // Nothing to fetch — the user's deployment is the source of truth.
    }

    override fun isRunning(): Boolean = running.get()

    override fun currentLocation(): String = "گوگل اسکریپت (رلهٔ حساب شما)"

    /** Public exit address, read through the relay — the app UID bypasses the TUN. */
    suspend fun readExitIp(context: Context): Result<IpInfo> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val ip = GoogleScriptStore.nextActiveIp(appContext)
        val sni = GoogleScriptStore.frontDomain(appContext)
        val relay = GoogleScriptStore.nextRelay(appContext)
            ?: return@withContext Result.failure(IllegalStateException("no relay configured"))
        val result = GoogleScriptRelay.relay(
            relay = relay,
            method = "GET",
            url = "https://api.ipify.org",
            headers = emptyMap(),
            body = null,
            googleIp = ip,
            sni = sni,
        )
        when (result) {
            is RelayResult.Success -> {
                val body = String(result.body, Charsets.UTF_8).trim()
                if (body.isBlank()) Result.failure(IllegalStateException("empty exit IP answer"))
                else Result.success(
                    IpInfo(
                        ip = body,
                        ipV4 = if ('.' in body) body else "",
                        ipV6 = if (':' in body) body else "",
                        latencyMs = 0L,
                        updatedAtEpochMs = System.currentTimeMillis(),
                    ),
                )
            }
            is RelayResult.AuthFailure -> Result.failure(IllegalStateException("relay auth mismatch"))
            is RelayResult.QuotaExhausted -> Result.failure(IllegalStateException("relay quota exceeded"))
            is RelayResult.Failure -> Result.failure(IllegalStateException(result.detail))
        }
    }

    /** One relay round-trip timing in ms, or -1. */
    private suspend fun measureRelayPing(context: Context): Long {
        val relay = GoogleScriptStore.nextRelay(context) ?: return -1
        val ip = GoogleScriptStore.nextActiveIp(context)
        val sni = GoogleScriptStore.frontDomain(context)
        val start = System.nanoTime()
        val result = withTimeoutOrNull(15_000) {
            withContext(Dispatchers.IO) { GoogleScriptRelay.probe(context, relay, ip, sni) }
        }
        return if (result is RelayResult.Success) (System.nanoTime() - start) / 1_000_000 else -1L
    }

    private fun hevConfig(port: Int) = """
        tunnel:
          mtu: 8500
        socks5:
          address: '127.0.0.1'
          port: $port
          udp: 'reject'
        mapdns:
          address: 172.19.0.2
          port: 53
          network: 198.18.0.0
          netmask: 255.254.0.0
          cache-size: 10000
        misc:
          connect-timeout: 30000
          tcp-read-write-timeout: 300000
          udp-read-write-timeout: 30000
          max-session-count: 3000
    """.trimIndent() + "\n"

    companion object {
        const val ID = "googlescript"
        private const val HEV_CONFIG_NAME = "aimobix-gscript-hev.yml"
    }
}
