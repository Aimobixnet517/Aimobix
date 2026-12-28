package io.aimobix.vpn.engine.googlescript

import android.content.Context
import android.os.ParcelFileDescriptor
import io.aimobix.vpn.engine.core.EngineConfigurationException
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.mozilla.MozillaEngine
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** One Android TUN. In hybrid mode only TCP/80 uses the user's Apps Script. */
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

    @Volatile private var companionEngine: MozillaEngine? = null
    val hybridActive: Boolean get() = companionEngine != null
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
        val configured = GoogleScriptStore.relays(context)
        if (configured.isEmpty()) {
            throw EngineConfigurationException(
                "هیچ رلهٔ گوگل اسکریپت تنظیم نشده. از تنظیمات همین متد یک رله اضافه کنید و «تست رله» را بزنید.",
            )
        }
        // Preflight: at least one configured relay must answer *now* — otherwise the user
        // sees a "connected" state with zero traffic. Deterministic problem → no retry loop.
        val now = System.currentTimeMillis()
        val relays = configured.filter { it.cooldownUntilMs <= now }.sortedByDescending { it.lastOkMs }
        if (relays.isEmpty()) throw EngineConfigurationException(
            "همهٔ رله‌ها موقتاً غیرفعال‌اند. تنظیمات را بررسی و «تست رله» را اجرا کنید.",
        )
        var pingMs = -1L
        val sni = GoogleScriptStore.frontDomain(context)
        if (!GoogleScriptStore.standardHttps(context) && GoogleScriptStore.pinnedIp(context).isBlank()) {
            GoogleIpScanner.scan(context, sni)
        }
        var preflightOk: GoogleScriptRelay? = null
        val failures = mutableListOf<String>()
        val attempts = if (relays.size == 1 && !GoogleScriptStore.standardHttps(context) &&
            GoogleScriptStore.pinnedIp(context).isBlank()) List(3) { relays.first() } else relays.take(3)
        for (relay in attempts) {
            if (GoogleScriptStore.activeRelays(context).none { it.id == relay.id }) continue
            val ip = GoogleScriptStore.relayIp(context)
            val startedAt = System.nanoTime()
            val result = withTimeoutOrNull(18_000) {
                withContext(Dispatchers.IO) { RelayClient.probe(context, relay, ip, sni) }
            }
            when (result) {
                is RelayResult.Success -> {
                    GoogleScriptStore.markRelayOk(context, relay)
                    pingMs = (System.nanoTime() - startedAt) / 1_000_000L
                    preflightOk = relay
                    break
                }
                is RelayResult.AuthFailure -> GoogleScriptStore.cooldownRelay(context, relay, 60)
                is RelayResult.QuotaExhausted -> GoogleScriptStore.cooldownRelay(context, relay, 120)
                else -> GoogleScriptStore.penalizeIp(context, ip)
            }
            failures.add(result?.detail ?: "زمان تست رله تمام شد")
        }
        if (preflightOk == null) {
            throw EngineConfigurationException(
                "تست گوگل اسکریپت ناموفق بود — " + failures.distinct().joinToString(" / "),
            )
        }

        val hybrid = GoogleScriptStore.hybrid(context)
        val mozilla = if (hybrid) MethodRegistry.engineFor(MozillaEngine.ID) as? MozillaEngine else null
        if (hybrid && (mozilla == null || !mozilla.isCoreBundled || !mozilla.hasUsableAccount(context))) {
            throw EngineConfigurationException("برای حالت ترکیبی ابتدا در متد موزیلا وارد حساب شوید.")
        }
        val proxyInstance = GoogleScriptProxy(context, httpOnly = hybrid)
        val socksPort = proxyInstance.start()
        proxy = proxyInstance
        withContext(Dispatchers.IO) { proxyInstance.bridge.verifyListener(socksPort) }
        if (mozilla != null) {
            companionEngine = mozilla
            tunConfig = File(vpnService.noBackupFilesDir, "aimobix-hybrid.yml")
            mozilla.startWithRelay(vpnService, createBuilder, policy, proxyInstance)
            check(mozilla.isRunning() && Tun2Socks.running) { "Hybrid TUN stopped during startup" }
            running.set(true)
            ConnectTrace.record("Google Script HTTP + Mozilla VPN")
            return
        }

        val config = File(vpnService.noBackupFilesDir, HEV_CONFIG_NAME)
        config.writeText(hevConfig(socksPort, proxyInstance.bridge.token), Charsets.UTF_8)
        tunConfig = config

        val builder = createBuilder().setSession("Aimobix")
            .setMtu(1400)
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
        ConnectTrace.record("Google Script: تست رله موفق بود ($pingMs ms)")
        VpnStateBus.updatePingMs(pingMs)
    }

    override suspend fun stop() {
        running.set(false)
        val mozilla = companionEngine
        companionEngine = null
        try {
            if (mozilla != null) mozilla.stop()
            else if (tun != null) runCatching { Tun2Socks.stop() }
        } finally {
            runCatching { proxy?.close() }
            proxy = null
            tunConfig?.delete()
            tunConfig = null
            runCatching { tun?.close() }
            tun = null
        }
    }

    override suspend fun refreshConfig() {
        // Nothing to fetch — the user's deployment is the source of truth.
    }

    override fun onPhysicalNetworkChanged(online: Boolean) {
        FastGoogleDns.invalidate()
        companionEngine?.onPhysicalNetworkChanged(online)
    }

    override fun isRunning(): Boolean = running.get() && Tun2Socks.running &&
        (companionEngine?.isRunning() ?: true)

    override fun currentLocation(): String = if (hybridActive)
        "گوگل اسکریپت + موزیلا" else "گوگل اسکریپت (فقط وب)"

    /** Public exit address, read through the relay — the app UID bypasses the TUN. */
    suspend fun readExitIp(context: Context): Result<IpInfo> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        companionEngine?.let { engine ->
            for (attempt in 1..5) {
                val answer = engine.readExitIp(appContext)
                if (answer.isSuccess || attempt == 5) return@withContext answer
                delay(1200)
            }
        }
        val ip = GoogleScriptStore.relayIp(appContext)
        val sni = GoogleScriptStore.frontDomain(appContext)
        val relay = GoogleScriptStore.nextRelay(appContext)
            ?: return@withContext Result.failure(IllegalStateException("no relay configured"))
        val result = RelayClient.relay(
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
                if (result.status != 200 || body.isBlank() || ':' in body || !GoogleScriptStore.validPin(body))
                    Result.failure(IllegalStateException("invalid exit IP answer"))
                else Result.success(
                    IpInfo(
                        ip = body,
                        ipV4 = body,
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

    private fun hevConfig(port: Int, token: String) = """
        tunnel:
          mtu: 1400
        socks5:
          address: '127.0.0.1'
          port: $port
          username: 'relay'
          password: '$token'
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
