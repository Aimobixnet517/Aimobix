package io.aimobix.vpn.engine.slipnet

import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.aimobix.vpn.AimobixApp
import io.aimobix.vpn.engine.core.EngineConfigurationException
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.engine.tor.TorSocksProbe
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.mozilla.Tun2Socks
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnStateBus
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SlipNet method: the upstream Go CLI ([libslipnet.so], built from the pinned
 * anonvector/SlipNet tag in CI) is exec'd from nativeLibraryDir exactly like the
 * SNI component, exposes a private SOCKS5 listener, and hev-socks5-tunnel bridges
 * the Aimobix TUN into it — the same proven shape as the Tor and Mozilla methods.
 *
 * The app UID is excluded from the TUN so the CLI's sockets cannot loop back
 * into their own tunnel; the exit IP must therefore be read through the SOCKS port.
 */
class SlipnetEngine : VpnMethodEngine {

    override val descriptor = VpnMethodDescriptor(
        id = ID, nameFa = "اسلیپ‌نت", nameEn = "SlipNet", engineTag = "Slipnet",
        supportsConfigs = true, supportsMethodSettings = true, isAvailable = true,
    )

    override val capabilities = MethodCapabilities(
        // DNS-over-tunnel profiles carry their own resolver path; the hev bridge
        // only maps DNS to the SOCKS endpoint, so global AdBlock/DoT do not apply.
        supportsCustomAdBlockList = false,
        supportsEncryptedDns = false,
        supportsIpv6Dns = false,
        supportsSplitTunnel = true,
        supportsAutoMtu = false,
        supportsCustomIpDns = false,
    )

    override val isCoreBundled = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = AtomicBoolean(false)
    private var maintenanceJob: Job? = null
    @Volatile private var process: Process? = null
    @Volatile private var vpn: ParcelFileDescriptor? = null
    @Volatile private var tunConfig: File? = null
    @Volatile private var activeSocks = 0
    @Volatile private var profileLabel = ""
    @Volatile private var userStop = false

    /** Local SOCKS5 port while connected; used by the source sync and exit-IP probe. */
    val activeSocksPort: Int get() = activeSocks

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) = withContext(Dispatchers.IO) {
        if (running.get() || vpn != null || process != null) {
            throw EngineConfigurationException("SlipNet is already running")
        }
        val context = vpnService.applicationContext
        val settings = SlipnetStore.loadSettings(context)
        var uri = SlipnetStore.selectedUri(context, settings)
        if (uri == null) {
            // First run / wiped cache: give the GitHub collectors one bounded shot —
            // raw GitHub is usually reachable even where Telegram is filtered. If it
            // still finds nothing, fail fast with the actionable message below instead
            // of looping the caller's automatic retry attempts.
            AppLog.info(LogCategory.SLIPNET, "SlipNet cache is empty; trying GitHub sources once before failing")
            runCatching { withTimeoutOrNull(20_000) { SlipnetSources.syncGitHub(context) } }
            uri = SlipnetStore.selectedUri(context, settings)
                ?: throw EngineConfigurationException(
                    "No SlipNet configs yet — open Method Settings and tap «Refresh now / بروزرسانی روزانه» " +
                        "for the SlipNet sources, then connect again",
                )
        }
        val profiles = SlipnetStore.loadProfiles(context)
        val profile = profiles.firstOrNull { it.uri == uri }
        if (profile != null && !profile.isSupportedByCli) {
            throw EngineConfigurationException(
                "SlipNet tunnel type \"${profile.tunnelType}\" is not supported by this build's CLI " +
                    "(supported: ${SlipnetProfile.SUPPORTED_TYPES.joinToString()})",
            )
        }
        val binary = File(context.applicationInfo.nativeLibraryDir, "libslipnet.so")
        if (!binary.isFile) throw EngineConfigurationException(
            "The SlipNet component is not included in this build",
        )

        val port = settings.localPort.takeIf { it in 1..65535 }
            ?: ServerSocket(0).use { it.localPort }
        val log = File(context.cacheDir, "slipnet.log")
        val args = buildList {
            add(binary.absolutePath)
            add("--port"); add("$port")
            add("--host"); add("127.0.0.1")
            if (settings.dnsOverride.isNotBlank()) {
                add("--dns"); add(settings.dnsOverride)
            }
            if (settings.directMode) add("--direct")
            if (settings.maxQuerySize in 1..65535) {
                add("--max-query-size"); add("${settings.maxQuerySize}")
            }
            if (settings.resolverMode in setOf("fast", "reliable")) {
                add("--resolver-mode"); add(settings.resolverMode)
            }
            if (settings.spreadCount in 1..5) {
                add("--spread-count"); add("${settings.spreadCount}")
            }
            if (settings.utls.isNotBlank()) {
                add("--utls"); add(settings.utls)
            }
            add(uri)
        }

        userStop = false
        VpnStateBus.updateDetail("SlipNet · starting…")
        val child = ProcessBuilder(args)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .start()
        process = child
        try {
            // DNS-tunnel handshakes can take a while; the CLI exits fast on a bad
            // config, so a dead process surfaces the log tail instead of waiting.
            var ready = false
            val deadline = SystemClock.elapsedRealtime() + 60_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!child.isAlive) error("SlipNet CLI exited: ${tailOf(log)}")
                if (runCatching {
                        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 100) }
                    }.isSuccess
                ) {
                    ready = true
                    break
                }
                delay(250)
            }
            if (!ready) {
                child.destroy()
                error("SlipNet SOCKS5 did not start: ${tailOf(log)}")
            }
            VpnStateBus.updateDetail("SlipNet · establishing tunnel…")

            // Same hev bridge shape as Tor: mapped DNS, UDP rejected (the profiles
            // are TCP/DNS based and the CLI owns resolution through the tunnel).
            val config = File(context.noBackupFilesDir, "aimobix-slipnet-hev.yml")
            config.writeText(tunnelConfig(settings.mtu, port), Charsets.UTF_8)
            tunConfig = config
            val builder = createBuilder().setSession("Aimobix")
                .setMtu(settings.mtu)
                .addAddress("172.19.0.1", 30).addRoute("0.0.0.0", 0)
                .addDnsServer("172.19.0.2").addAddress("fdfe:dcba:9876::1", 126).addRoute("::", 0)
            // The CLI runs under this app's UID; without the exclusion its sockets
            // would route back into the very TUN they are trying to feed.
            builder.addDisallowedApplication(context.packageName)
            for (pkg in policy.effectiveExcludedPackages(context.packageName)) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }
            if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
            val tun = builder.establish() ?: error("VPN permission revoked")
            vpn = tun
            val started = try {
                Tun2Socks.start(config.absolutePath, tun)
            } catch (failure: Throwable) {
                runCatching { tun.close() }
                vpn = null
                throw failure
            }
            check(started) { "SlipNet TUN bridge did not start" }
            delay(250)
            check(Tun2Socks.running) { "SlipNet TUN bridge stopped during startup" }

            activeSocks = port
            profileLabel = profile?.let {
                it.name.ifBlank { it.tunnelType.uppercase(Locale.US) }
            } ?: "config"
            running.set(true)
            VpnStateBus.updatePingMs(
                runCatching { TorSocksProbe.measure(port, 20_000) }.getOrDefault(-1L),
            )

            // If the CLI dies under a live TUN (server gone, network cut) the
            // bridge would black-hole silently — tear down and surface it instead.
            maintenanceJob = scope.launch {
                val code = runCatching { child.waitFor() }.getOrDefault(-1)
                val expected = userStop || !running.get()
                if (!expected) {
                    // Detach first: stop() cancels this job, and a cancelled job
                    // would otherwise skip the error publish below.
                    maintenanceJob = null
                    AppLog.warn(
                        LogCategory.SLIPNET,
                        "SlipNet CLI exited (code $code): ${tailOf(log)}",
                    )
                    runCatching { stop() }
                    VpnStateBus.setError("SlipNet connection lost — ${tailOf(log).takeLast(160)}")
                }
            }
        } catch (failure: Throwable) {
            userStop = true
            runCatching { child.destroy() }
            process = null
            activeSocks = 0
            runCatching { Tun2Socks.stop() }
            runCatching { vpn?.close() }
            vpn = null
            tunConfig?.delete()
            tunConfig = null
            throw failure
        }
    }

    override suspend fun stop() = withContext(NonCancellable + Dispatchers.IO) {
        userStop = true
        running.set(false)
        activeSocks = 0
        maintenanceJob?.cancel()
        maintenanceJob = null
        // End the CLI first: traffic fails closed while the TUN is still up and
        // every socket closes at once (same ordering as the Tor method).
        process?.let { child ->
            runCatching { child.destroy() }
            runCatching {
                if (!child.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    child.destroyForcibly()
                }
            }
        }
        process = null
        if (vpn != null) {
            val stopped = runCatching { Tun2Socks.stop() }.getOrDefault(false)
            if (!stopped) {
                AppLog.warn(LogCategory.SLIPNET, "SlipNet TUN bridge stop could not be confirmed")
            }
            runCatching { vpn?.close() }
            vpn = null
        }
        tunConfig?.delete()
        tunConfig = null
        profileLabel = ""
    }

    /**
     * Publishes the cached profile list as soon as the method is selected, so the
     * Configs sheet is populated offline and before any network call.
     */
    override suspend fun warmUp(context: android.content.Context) = withContext(Dispatchers.IO) {
        publishSnapshot(context)
        Unit
    }

    override suspend fun refreshConfig() {
        refreshServerConfigs(fetchRemote = false)
    }

    override suspend fun refreshServerConfigs(
        fetchRemote: Boolean,
        protocolFilter: String,
    ): List<ServerConfigItem> = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull ?: return@withContext emptyList()
        if (fetchRemote) runCatching { SlipnetSources.syncAll(context) }
        publishSnapshot(context)
    }

    override suspend fun testServerConfigs(protocolFilter: String) = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull ?: return@withContext
        val selected = SlipnetStore.loadSettings(context).selectedProfileId
        SlipnetStore.loadProfiles(context).forEach { profile ->
            val item = toItem(profile, selected).copy(isTesting = true)
            VpnStateBus.updateServerConfig(ID, item)
            val result = probeProfile(profile)
            VpnStateBus.updateServerConfig(
                ID,
                toItem(profile, selected).copy(
                    delayMs = result.first,
                    consecutiveFailures = result.second,
                    isTesting = false,
                ),
            )
        }
    }

    override suspend fun testSingleServerConfig(tag: String) = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull ?: return@withContext
        val selected = SlipnetStore.loadSettings(context).selectedProfileId
        val profile = SlipnetStore.loadProfiles(context).firstOrNull { it.id == tag }
            ?: return@withContext
        VpnStateBus.updateServerConfig(ID, toItem(profile, selected).copy(isTesting = true))
        val result = probeProfile(profile)
        VpnStateBus.updateServerConfig(
            ID,
            toItem(profile, selected).copy(
                delayMs = result.first,
                consecutiveFailures = result.second,
                isTesting = false,
            ),
        )
    }

    override suspend fun selectServerConfig(tag: String, protocolFilter: String?) {
        val context = AimobixApp.appContextOrNull ?: return
        val settings = SlipnetStore.loadSettings(context)
        val id = if (tag.isBlank() || tag == VpnMethodEngine.AUTO_SERVER_TAG) "" else tag
        if (id != settings.selectedProfileId) {
            SlipnetStore.saveSettings(context, settings.copy(selectedProfileId = id))
            publishSnapshot(context)
        }
    }

    override fun selectedServerTag(): String {
        val context = AimobixApp.appContextOrNull ?: return VpnMethodEngine.AUTO_SERVER_TAG
        return SlipnetStore.loadSettings(context).selectedProfileId.ifBlank { VpnMethodEngine.AUTO_SERVER_TAG }
    }

    override fun isRunning(): Boolean = running.get() && runCatching { Tun2Socks.running }.getOrDefault(false)

    override fun currentLocation(): String =
        if (running.get()) "SlipNet · $profileLabel" else ""

    /** Exit IP only through the SOCKS listener — the app itself bypasses the TUN. */
    suspend fun readExitIp(): Result<IpInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val port = activeSocks
            check(running.get() && port in 1..65535) { "SlipNet is not connected" }
            val plain = TorSocksProbe.connect(port, EXIT_HOST, 443, 15_000)
            try {
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, EXIT_HOST, 443, true) as SSLSocket
                tls.use { socket ->
                    socket.soTimeout = 15_000
                    val params = socket.sslParameters ?: javax.net.ssl.SSLParameters()
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    socket.sslParameters = params
                    socket.startHandshake()
                    socket.outputStream.write(
                        "GET / HTTP/1.1\r\nHost: $EXIT_HOST\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.US_ASCII),
                    )
                    socket.outputStream.flush()
                    val body = socket.inputStream.readBytes()
                        .toString(Charsets.UTF_8)
                        .substringAfter("\r\n\r\n")
                        .trim()
                    // Numeric-only parsing avoids any app-side DNS lookup.
                    if (body.isEmpty() || body.length > 64 ||
                        body.any { it !in "0123456789abcdefABCDEF:." }
                    ) {
                        error("Invalid exit IP")
                    }
                    if (body.contains(':')) IpInfo(ip = body, ipV6 = body)
                    else IpInfo(ip = body, ipV4 = body)
                }
            } finally {
                runCatching { plain.close() }
            }
        }
    }

    /** @return (delayMs, consecutiveFailures) — 0/1 when the profile cannot be probed. */
    private fun probeProfile(profile: SlipnetProfile): Pair<Int, Int> {
        if (profile.domain.isBlank()) return 0 to 1
        val target = profile.port.takeIf { it in 1..65535 } ?: 443
        val started = SystemClock.elapsedRealtime()
        return try {
            Socket().use { socket ->
                socket.soTimeout = 4_000
                socket.connect(InetSocketAddress(profile.domain, target), 4_000)
                val delay = (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
                delay to 0
            }
        } catch (_: Exception) {
            0 to 1
        }
    }

    private fun publishSnapshot(context: android.content.Context): List<ServerConfigItem> {
        val selected = SlipnetStore.loadSettings(context).selectedProfileId
        val items = SlipnetStore.loadProfiles(context).map { toItem(it, selected) }
        VpnStateBus.updateServerConfigs(
            items,
            selected.ifBlank { VpnMethodEngine.AUTO_SERVER_TAG },
            methodId = ID,
        )
        return items
    }

    private fun toItem(profile: SlipnetProfile, selectedId: String): ServerConfigItem =
        ServerConfigItem(
            tag = profile.id,
            type = if (profile.isEncrypted) SlipnetProfile.TYPE_ENC else profile.tunnelType,
            // The shared configs sheet groups by location; each profile is its own
            // group header, so the profile name stands in for the country name.
            country = profile.name.ifBlank { "SlipNet" },
            countryCode = profile.cc.take(2).uppercase(Locale.US),
            serverHost = profile.domain,
            serverPort = profile.port,
            isSelected = profile.id == selectedId,
            isAuto = false,
            isLantern = false,
            protocolBadge = (if (profile.isEncrypted) "ENC" else profile.tunnelType)
                .uppercase(Locale.US),
            serverName = profile.name.ifBlank {
                profile.domain.ifBlank { profile.id }
            },
        )

    private fun tailOf(log: File): String = runCatching {
        log.takeIf { it.isFile }?.readText()?.takeLast(600)?.trim().orEmpty()
    }.getOrDefault("")

    companion object {
        const val ID = "slipnet"
        private const val EXIT_HOST = "api.ipify.org"

        private fun tunnelConfig(mtu: Int, port: Int) = """
            tunnel:
              mtu: $mtu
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
    }
}
