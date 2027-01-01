package io.aimobix.vpn.engine.psiphon
import io.aimobix.vpn.engine.core.TunnelDns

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
    private var dnsBridge: TunnelDns? = null
    override val capabilities = MethodCapabilities(false, true, true, true, false)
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
            val regionCode = value("region").uppercase()
            if (regionCode.isNotEmpty() && regionCode !in java.util.Locale.getISOCountries())
                throw EngineConfigurationException("کد کشور خروجی معتبر نیست")
            val root = File(ctx.filesDir, "psi").apply { mkdirs() }
            val entries = ctx.assets.open("server_entries.txt").bufferedReader().use { it.readText().trim() }
            val chained = ctx.getSharedPreferences("chain",0).getBoolean("torHop",false)
            val requested = value("mode").ifEmpty { "auto" }
            val modes = if (requested == "auto") {
                val last = prefs.getString("last-$chained", "")
                buildList<String> {
                    add("cdn")
                    if (value("provider").isNotBlank() && (DnsConfigHelper.isValidIpv4(value("ip")) || DnsConfigHelper.isValidIpv6(value("ip")))) add("ip")
                    add("direct")
                    if (!chained) add("community")
                }.sortedByDescending { it == last }
            } else listOf(requested)
            if (chained && requested in listOf("personal", "community", "proxy"))
                throw EngineConfigurationException("برای این روش، تور سپس سایفون را خاموش کنید")
            val torPort = if (chained) {
                val tor = MethodRegistry.engineFor("tor") as TorEngine
                upstream = tor
                tor.startUpstream(vpnService, createBuilder, policy)
            } else null
            for (mode in modes) {
                ensureActive()
                region = ""
                val seconds = when(mode) {
                    "cdn" -> 60
                    "community" -> 75
                    "personal" -> 90
                    else -> 45
                }
                VpnStateBus.updateDetail("Psiphon · $mode · ${regionCode.ifEmpty { "Auto" }}")
                val cfg = JSONObject(ctx.assets.open("psiphon.json").bufferedReader().use { it.readText() })
                    .put("ClientVersion", BuildConfig.VERSION_CODE.toString())
                    .put("DisableLocalHTTPProxy", true)
                    .put("ConnectionWorkerPoolSize", 12)
                    .put("DataDirectory", root.absolutePath)
                    .put("RemoteServerListDownloadFilename", File(root, "servers").absolutePath)
                    .put("ObfuscatedServerListDownloadDirectory", File(root,"osl").apply { mkdirs() }.absolutePath)
                    .put("DNSResolverPreferredAlternateServers", JSONArray(listOf("208.67.222.222:5353","9.9.9.9:9953","208.67.220.220:5353")))
                    .put("DNSResolverPreferAlternateServerProbability", 1.0)
                    .put("DNSResolverAttemptsPerPreferredServer", 2)
                    .put("EgressRegion", regionCode)
                    .put("EstablishTunnelTimeoutSeconds", seconds)
                fun protocols(vararg names: String) {
                    cfg.put("LimitTunnelProtocols", JSONArray(names.toList()))
                }
                if (torPort != null) cfg.put("UpstreamProxyURL", "socks5://127.0.0.1:$torPort")
                when (mode) {
                    "cdn" -> protocols("FRONTED-MEEK-OSSH", "FRONTED-MEEK-HTTP-OSSH", "FRONTED-MEEK-QUIC-OSSH")
                    "ip" -> {
                        val ip = value("ip")
                        val provider = value("provider")
                        val prefix = if (DnsConfigHelper.isValidIpv6(ip)) 128 else 32
                        if ((prefix == 32 && !DnsConfigHelper.isValidIpv4(ip)) || provider.isBlank())
                            throw EngineConfigurationException("آدرس IP و شناسهٔ CDN را بررسی کنید")
                        protocols("FRONTED-MEEK-OSSH")
                        cfg.put("DNSResolverPreresolvedIPAddressCIDRs", JSONObject().put(provider, JSONArray().put("$ip/$prefix")))
                        cfg.put("DNSResolverPreresolvedIPAddressProbability", 1.0)
                    }
                    "community", "personal" -> {
                        cfg.put("InproxyAllowClient", true).put("InproxyEnabled", true)
                            .put("InproxySkipAwaitFullyConnected", true)
                        protocols("INPROXY-WEBRTC-OSSH", "INPROXY-WEBRTC-SSH")
                        if (mode == "personal") {
                            if (value("pair").isBlank()) throw EngineConfigurationException("شناسهٔ جفت‌سازی کاندوئیت لازم است")
                            cfg.put("InproxyClientPersonalCompartmentID", pairingId(value("pair")))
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
                if (mode == "cdn" || mode == "ip") {
                    if (chained && mode == "cdn") protocols("FRONTED-MEEK-OSSH", "FRONTED-MEEK-HTTP-OSSH")
                    cfg.put("InitialLimitTunnelProtocols", cfg.getJSONArray("LimitTunnelProtocols"))
                        .put("InitialLimitTunnelProtocolsCandidateCount", 30).put("NetworkLatencyMultiplier", 2.0)
                } else if (chained || mode == "proxy") {
                    protocols("FRONTED-MEEK-OSSH","FRONTED-MEEK-HTTP-OSSH","TLS-OSSH",
                        "UNFRONTED-MEEK-HTTPS-OSSH","UNFRONTED-MEEK-OSSH","SHADOWSOCKS-OSSH","OSSH","SSH")
                    cfg.put("InproxyAllowClient", false).put("InproxyEnabled", false)
                }
                if (requested == "direct" && value("protocol").isNotEmpty()) {
                    val pin = value("protocol")
                    if (chained && pin == "QUIC-OSSH")
                        throw EngineConfigurationException("تور از QUIC پشتیبانی نمی‌کند")
                    protocols(pin)
                }
                val ready = CompletableDeferred<Unit>()
                val tunnel = PsiphonTunnel.newPsiphonTunnel(object : PsiphonTunnel.HostService {
                    override fun getContext() = ctx
                    override fun getPsiphonConfig() = cfg.toString()
                    override fun bindToDevice(fileDescriptor: Long) { check(vpnService.protect(fileDescriptor.toInt())) }
                    override fun onConnected() { connected = true; ready.complete(Unit) }
                    override fun onConnecting() { connected = false }
                    override fun onAvailableEgressRegions(regions: MutableList<String>?) {
                        if (!regions.isNullOrEmpty()) prefs.edit().putStringSet("regions", regions.toSet()).apply()
                    }
                    override fun onConnectedServerRegion(code: String) { region = code }
                    override fun onExiting() {
                        connected = false
                        ready.completeExceptionally(IllegalStateException("سایفون متوقف شد"))
                    }
                })
                core = tunnel
                tunnel.setVpnMode(false)
                val port = try {
                    tunnel.startTunneling(entries)
                    check(withTimeoutOrNull((seconds + 5) * 1000L) { ready.await() } != null) { "زمان اتصال سایفون تمام شد" }
                    ensureActive()
                    tunnel.localSocksProxyPort.also { check(it > 0) }
                } catch (failure: Exception) {
                    ensureActive()
                    if (mode == modes.last()) throw failure
                    tunnel.stop()
                    core = null
                    continue
                }
                // The Tor status API may be unavailable even on a working Psiphon exit.
                val latency = runCatching { TorSocksProbe.measure(port, 3500) }.getOrNull()
                ensureActive()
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
                if (policy.dnsConfig.mode != io.aimobix.vpn.model.DnsMode.AUTO) dnsBridge = TunnelDns(fd, port, policy.dnsConfig)
                check(Tun2Socks.start(file.absolutePath, dnsBridge?.native ?: fd))
                delay(300)
                check(isRunning())
                latency?.let { VpnStateBus.updatePingMs(it) }
                if (requested == "auto") prefs.edit().putString("last-$chained", mode).apply()
                break
            }
        }
    }

    private fun pairingId(raw: String): String {
        val id = if (raw.length == 43) raw else runCatching {
            val token = raw.substringAfter("/pair/").substringBefore('?').substringBefore('#')
            val json = JSONObject(String(android.util.Base64.decode(token, android.util.Base64.URL_SAFE), Charsets.UTF_8))
            require(json.getString("v") == "1")
            json.getJSONObject("data").getString("id")
        }.getOrNull()
        if (id == null || !Regex("[A-Za-z0-9+/]{43}").matches(id))
            throw EngineConfigurationException("لینک جفت‌سازی کاندوئیت معتبر نیست")
        return id
    }

    override suspend fun stop() {
        withContext(NonCancellable + Dispatchers.IO) {
            if (tun != null) runCatching { Tun2Socks.stop() }
            dnsBridge?.close()
            dnsBridge = null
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
