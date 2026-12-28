package io.aimobix.vpn.engine.psiphon

import android.net.VpnService
import android.os.ParcelFileDescriptor
import ca.psiphon.PsiphonTunnel
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.core.*
import io.aimobix.vpn.engine.tor.TorEngine
import io.aimobix.vpn.engine.tor.TorSocksProbe
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI

class PsiphonEngine : VpnMethodEngine {
    override val descriptor = VpnMethodDescriptor("psiphon", "سایفون", "Psiphon", "Psiphon")
    override val capabilities = MethodCapabilities(false, false, false, true, false, supportsCustomIpDns = false)
    override val isCoreBundled = true
    @Volatile private var core: PsiphonTunnel? = null
    @Volatile private var tun: ParcelFileDescriptor? = null
    private var upstream: TorEngine? = null
    private var adapter: SecureProxy? = null
    private var config: File? = null
    @Volatile private var region = ""
    @Volatile private var connected = false

    override suspend fun start(vpnService: VpnService, createBuilder: () -> VpnService.Builder, policy: GlobalVpnPolicy) {
        withContext(Dispatchers.IO) {
            val ctx = vpnService.applicationContext
            val prefs = ctx.getSharedPreferences("psiphon", 0)
            fun value(key: String) = io.aimobix.vpn.security.SecureVault.decrypt(prefs.getString(key, "").orEmpty()).trim()
            val cfg = JSONObject(ctx.assets.open("psiphon.json").bufferedReader().use { it.readText() })
                .put("ClientVersion", BuildConfig.VERSION_CODE.toString())
                .put("DisableLocalHTTPProxy", true)
                .put("ConnectionWorkerPoolSize", 8)
                .put("EgressRegion", value("region").uppercase())
                .put("EstablishTunnelTimeoutSeconds", 100)
            fun protocols(vararg names: String) {
                cfg.put("LimitTunnelProtocols", JSONArray(names.toList()))
            }
            if (ctx.getSharedPreferences("chain",0).getBoolean("torHop",false)) {
                val tor = MethodRegistry.engineFor("tor") as TorEngine
                upstream = tor
                val port = tor.startUpstream(vpnService, createBuilder, policy)
                cfg.put("UpstreamProxyURL", "socks5://127.0.0.1:$port")
            } else when (value("mode")) {
                "cdn" -> protocols("FRONTED-MEEK-OSSH", "FRONTED-MEEK-HTTP-OSSH", "FRONTED-MEEK-QUIC-OSSH")
                "ip" -> {
                    val ip = value("ip")
                    val provider = value("provider")
                    if (!android.util.Patterns.IP_ADDRESS.matcher(ip).matches() || provider.isBlank())
                        throw EngineConfigurationException("آدرس IPv4 و شناسهٔ CDN را بررسی کنید")
                    protocols("FRONTED-MEEK-OSSH")
                    cfg.put("DNSResolverPreresolvedIPAddressCIDRs", JSONObject().put(provider, JSONArray().put("$ip/32")))
                    cfg.put("DNSResolverPreresolvedIPAddressProbability", 1.0)
                }
                "community", "personal" -> {
                    cfg.put("InproxyAllowClient", true).put("InproxyEnabled", true)
                        .put("InproxySkipAwaitFullyConnected", true)
                    protocols("INPROXY-WEBRTC-OSSH", "INPROXY-WEBRTC-SSH")
                    if (value("mode") == "personal") {
                        if (value("pair").isBlank()) throw EngineConfigurationException("شناسهٔ جفت‌سازی کاندوئیت لازم است")
                        cfg.put("InproxyClientPersonalCompartmentID", value("pair"))
                    }
                }
                "proxy" -> {
                    val uri = runCatching { URI(value("proxy")) }.getOrNull()
                    if (uri == null || uri.host.isNullOrEmpty() || uri.port !in 1..65535 ||
                        uri.scheme !in listOf("https","http","socks5") || uri.path.orEmpty().isNotEmpty() ||
                        uri.query != null || uri.fragment != null)
                        throw EngineConfigurationException("نشانی پراکسی باید شامل نوع، میزبان و پورت باشد")
                    val url = if (uri.scheme == "https") SecureProxy(uri).also { adapter = it }.url else uri.toASCIIString()
                    cfg.put("UpstreamProxyURL", url)
                }
            }
            val ready = CompletableDeferred<Unit>()
            val tunnel = PsiphonTunnel.newPsiphonTunnel(object : PsiphonTunnel.HostService {
                override fun getContext() = ctx
                override fun getPsiphonConfig() = cfg.toString()
                override fun bindToDevice(fileDescriptor: Long) { check(vpnService.protect(fileDescriptor.toInt())) }
                override fun onConnected() { connected = true; ready.complete(Unit) }
                override fun onConnecting() { connected = false }
                override fun onConnectedServerRegion(code: String) { region = code }
                override fun onExiting() {
                    connected = false
                    ready.completeExceptionally(IllegalStateException("سایفون متوقف شد"))
                }
            })
            core = tunnel
            tunnel.setVpnMode(true)
            tunnel.startTunneling("")
            check(withTimeoutOrNull(105000L) { ready.await() } != null) { "زمان اتصال سایفون تمام شد" }
            val port = tunnel.localSocksProxyPort
            check(port > 0)
            val latency = TorSocksProbe.measure(port, 12000)
            val file = File(ctx.noBackupFilesDir, "psiphon.yml")
            config = file
            file.writeText("""
                tunnel:
                  mtu: 1400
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
            """.trimIndent() + "\n")
            val builder = createBuilder().setSession("Aimobix · Psiphon").setMtu(1400)
                .addAddress("172.19.0.1",30).addAddress("fdfe:dcba:9876::1",126)
                .addRoute("0.0.0.0",0).addRoute("::",0).addDnsServer("172.19.0.2")
                .addDisallowedApplication(ctx.packageName)
            policy.effectiveExcludedPackages(ctx.packageName).forEach { runCatching { builder.addDisallowedApplication(it) } }
            ensureActive()
            val fd = checkNotNull(builder.establish())
            tun = fd
            check(Tun2Socks.start(file.absolutePath, fd))
            delay(300)
            check(isRunning())
            VpnStateBus.updatePingMs(latency)
        }
    }

    override suspend fun stop() {
        withContext(NonCancellable + Dispatchers.IO) {
            if (tun != null) runCatching { Tun2Socks.stop() }
            runCatching { tun?.close() }
            tun = null
            config?.delete()
            adapter?.close()
            adapter = null
            runCatching { core?.stop() }
            core = null
            upstream?.stop()
            upstream = null
            connected = false
            region = ""
        }
    }
    suspend fun readExitIp() = withContext(Dispatchers.IO) {
        runCatching { TorSocksProbe.exitIp(checkNotNull(core).localSocksProxyPort, requireTor = false) }
    }
    override fun isRunning() = connected && tun != null && Tun2Socks.running
    override fun currentLocation() = (if (upstream == null) "Psiphon " else "Tor → Psiphon ") + region
    override suspend fun refreshConfig() = Unit
}
