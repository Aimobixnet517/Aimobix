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
import io.aimobix.vpn.service.ConnectTrace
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
            // First run / wiped cache: the APK bundles a public-config snapshot —
            // import it so even a fully offline fresh install has profiles. Then a
            // bounded one-shot refresh from the GitHub collectors (raw GitHub is
            // usually reachable even where Telegram is filtered). If both come up
            // empty, fail fast with the actionable message below.
            AppLog.info(LogCategory.SLIPNET, "SlipNet cache is empty; importing bundled seed + trying GitHub sources once")
            runCatching { withTimeoutOrNull(5_000) { SlipnetSources.importSeed(context) } }
            runCatching { withTimeoutOrNull(20_000) { SlipnetSources.syncGitHub(context) } }
            uri = SlipnetStore.selectedUri(context, settings)
                ?: throw EngineConfigurationException(
                    "No SlipNet configs yet — open Method Settings and tap «Refresh now / بروزرسانی روزانه» " +
                        "for the SlipNet sources, then connect again",
                )
        }
        var profiles = SlipnetStore.loadProfiles(context)
        var profile = profiles.firstOrNull { it.uri == uri }
        // ── Data-plane proof gate ────────────────────────────────────────────
        // «Connected» used to mean the SOCKS listener bound locally — the user
        // saw CONNECTED with zero bytes moving. If the selected profile is not
        // known-good, deep-verify a bounded candidate set through the CLI and
        // switch to one that actually passes both a handshake AND a real HTTP
        // fetch. When nothing passes, fail with an honest message instead of a
        // fake connection.
        run {
            val sel = profile
            val verdict = sel?.let { probeVerdicts[it.id] }
            val selectedLooksAlive = verdict != null && verdict.second == 0 && verdict.first > 0
            if (!selectedLooksAlive && sel != null) {
                val keySet = settings.configKey.length == 64
                val binaryForGate = File(context.applicationInfo.nativeLibraryDir, "libslipnet.so")
                if (binaryForGate.isFile && profiles.isNotEmpty()) {
                    fun verdictOf(p: SlipnetProfile) = probeVerdicts[p.id]
                    val plain = profiles.filter { !it.isEncrypted }
                        .sortedWith(compareBy({ verdictOf(it)?.second ?: 0 }, { verdictOf(it)?.first?.takeIf { d -> d > 0 } ?: Int.MAX_VALUE }))
                    val enc = if (keySet) profiles.filter { it.isEncrypted && it.isSupportedByCli }
                        .sortedByDescending { it.lastSeenMs }.take(2) else emptyList()
                    val candidates = (listOf(sel) + plain + enc)
                        .distinctBy { it.id }
                        .filter { it.isSupportedByCli }
                        .take(6)
                    VpnStateBus.clearTestEvents()
                    VpnStateBus.recordTestEvent("بررسی عمیق قبل از اتصال (${candidates.size} کانفیگ)…")
                    var found: SlipnetProfile? = null
                    for (c in candidates) {
                        val (ms, fail) = verifyThroughCli(context, binaryForGate, c, settings, timeoutMs = 10_000)
                        probeVerdicts[c.id] = ms to fail
                        val name = (c.name.ifBlank { c.domain }).take(44)
                        if (fail == 0 && ms > 0) {
                            VpnStateBus.recordTestEvent("✓ $name · ${ms}ms · داده رد کرد")
                            found = c
                            break
                        }
                        VpnStateBus.recordTestEvent("✗ $name")
                    }
                    if (found == null) {
                        val encCount = profiles.count { it.isEncrypted }
                        throw EngineConfigurationException(
                            buildString {
                                append("هیچ‌کدام از ${candidates.size} کانفیگ دادهٔ واقعی از تونل رد نکردند. ")
                                if (!keySet && encCount > 0) {
                                    append("$encCount کانفیگ ENC بدون کلید قابل تست نیستند — کلید را در تنظیمات SlipNet وارد کنید. ")
                                }
                                append("اگر اینترنت داخلی‌تان DNS را بسته است، این روش فعلاً کار نمی‌کند؛ از Mozilla یا Tor استفاده کنید یا بعداً دوباره تست بزنید.")
                            },
                        )
                    }
                    val chosen = found!!
                    if (chosen.id != settings.selectedProfileId) {
                        SlipnetStore.saveSettings(context, settings.copy(selectedProfileId = chosen.id))
                    }
                    uri = chosen.uri
                    profile = chosen
                }
            }
        }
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
        val startUri = checkNotNull(uri) { "SlipNet: no config URI after selection gate" }
        val args = buildCliArgs(binary.absolutePath, settings, startUri, port)

        userStop = false
        ConnectTrace.record(
            "SlipNet: launching CLI (type=${profile?.tunnelType?.lowercase(Locale.US) ?: "?"}" +
                "${if (profile?.isEncrypted == true) ", encrypted" else ""})"
        )
        VpnStateBus.updateDetail("SlipNet · starting…")
        val spawnAt = SystemClock.elapsedRealtime()
        val child = cliProcessBuilder(args, log, settings).start()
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
                ConnectTrace.record("SlipNet: SOCKS5 listener never came up — ${tailOf(log).takeLast(120)}")
                error("SlipNet SOCKS5 did not start: ${tailOf(log)}")
            }
            ConnectTrace.record("SlipNet: SOCKS ready on 127.0.0.1:$port (${SystemClock.elapsedRealtime() - spawnAt}ms)")
            VpnStateBus.updateDetail("SlipNet · establishing tunnel…")

            // Same hev bridge shape as Tor: mapped DNS, UDP rejected (the profiles
            // are TCP/DNS based and the CLI owns resolution through the tunnel).
            // Android rejects IPv6 addresses on a TUN below 1280 MTU (RFC 8200), so
            // the value is clamped to >= 1280 here — a persisted 512 makes
            // establish() throw IllegalArgumentException("Cannot set address").
            val tunMtu = settings.mtu.coerceIn(1280, 9000)
            if (tunMtu != settings.mtu) {
                AppLog.warn(LogCategory.SLIPNET, "TUN MTU ${settings.mtu} clamped to $tunMtu (IPv6 minimum)")
            }
            val config = File(context.noBackupFilesDir, "aimobix-slipnet-hev.yml")
            config.writeText(tunnelConfig(tunMtu, port), Charsets.UTF_8)
            tunConfig = config
            fun buildTun(withIpv6: Boolean): android.net.VpnService.Builder {
                val built = createBuilder().setSession("Aimobix")
                    .setMtu(tunMtu)
                    .addAddress("172.19.0.1", 30).addRoute("0.0.0.0", 0)
                    .addDnsServer("172.19.0.2")
                if (withIpv6) {
                    built.addAddress("fdfe:dcba:9876::1", 126).addRoute("::", 0)
                }
                // The CLI runs under this app's UID; without the exclusion its sockets
                // would route back into the very TUN they are trying to feed.
                built.addDisallowedApplication(context.packageName)
                for (pkg in policy.effectiveExcludedPackages(context.packageName)) {
                    runCatching { built.addDisallowedApplication(pkg) }
                }
                if (Build.VERSION.SDK_INT >= 29) built.setMetered(false)
                return built
            }
            val tun = try {
                buildTun(withIpv6 = true).establish()
            } catch (failure: IllegalArgumentException) {
                // Some devices reject the IPv6 assignment on the TUN outright. The DNS
                // path is IPv4-mapped (172.19.0.2), so retry IPv4-only instead of
                // dropping the whole connection.
                AppLog.warn(LogCategory.SLIPNET, "IPv6 TUN setup rejected (${failure.message}); retrying IPv4-only")
                buildTun(withIpv6 = false).establish()
            } ?: error("VPN permission revoked")
            ConnectTrace.record("SlipNet: TUN up (mtu=$tunMtu)")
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
            ConnectTrace.record("SlipNet: hev-socks5 bridge up — traffic now flows through the tunnel")

            activeSocks = port
            ConnectTrace.record("SlipNet: engine running (port=$port)")
            profileLabel = profile?.let {
                it.name.ifBlank { it.tunnelType.uppercase(Locale.US) }
            } ?: "config"
            running.set(true)
            // Telegram preview pages are unreachable on a filtered line — but the
            // tunnel we just brought up carries them fine (the app rides the CLI's
            // SOCKS listener). Refresh the profile list through it in the background
            // so the cached list stays fed even where t.me is blocked.
            scope.launch(Dispatchers.IO) {
                runCatching { SlipnetSources.syncTelegram(context.applicationContext) }
                    .onFailure { AppLog.warn(LogCategory.SLIPNET, "Telegram sync via tunnel failed: ${it.message}") }
            }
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
                    ConnectTrace.record("SlipNet: CLI died (code $code) — tearing down tunnel")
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
        val settings = SlipnetStore.loadSettings(context)
        val keySet = settings.configKey.length == 64
        val selected = settings.selectedProfileId
        val profiles = SlipnetStore.loadProfiles(context)
        // ENC profiles carry no readable host, so a TCP connect probe is meaningless
        // for them. Verify them through the CLI instead (bounded: at most a dozen
        // newest, four at a time) — everything else stays TCP-probed.
        val encVerifyIds = if (keySet) {
            profiles.filter { it.isEncrypted && it.isSupportedByCli }
                .sortedByDescending { it.lastSeenMs }
                .take(12)
                .map { it.id }
                .toSet()
        } else {
            emptySet()
        }
        val gate = kotlinx.coroutines.sync.Semaphore(16)
        val handshakeGate = kotlinx.coroutines.sync.Semaphore(4)
        val binary = File(context.applicationInfo.nativeLibraryDir, "libslipnet.so")
        VpnStateBus.clearTestEvents()
        VpnStateBus.setTestingConfigs(true, methodId = ID)
        VpnStateBus.recordTestEvent("آغاز تست ${profiles.size} کانفیگ…")
        // Mark everyone as testing first so the sheet can show progress.
        profiles.forEach { profile ->
            VpnStateBus.updateServerConfig(ID, toItem(profile, selected).copy(isTesting = true))
        }
        val testOk = java.util.concurrent.atomic.AtomicInteger(0)
        val testFail = java.util.concurrent.atomic.AtomicInteger(0)
        val testSkip = java.util.concurrent.atomic.AtomicInteger(0)
        // Bounded parallelism: a few hundred cached profiles must not probe serially.
        try {
        coroutineScope {
            profiles.map { profile ->
                async {
                    val result: Pair<Int, Int> = when {
                        !profile.isEncrypted &&
                            profile.tunnelType.lowercase(Locale.US) in dnsTunnelTypes &&
                            binary.isFile -> {
                            // Iran filters port 53, so a TCP probe verdict is meaningless
                            // for DNS-tunnel configs — prove them with a real fetch.
                            handshakeGate.acquire()
                            try {
                                verifyThroughCli(context, binary, profile, settings, timeoutMs = 9_000)
                            } finally {
                                handshakeGate.release()
                            }
                        }
                        !profile.isEncrypted -> {
                            gate.acquire()
                            try {
                                probeProfile(profile, 3_000)
                            } finally {
                                gate.release()
                            }
                        }
                        profile.id in encVerifyIds && binary.isFile -> {
                            handshakeGate.acquire()
                            val started = SystemClock.elapsedRealtime()
                            val up = try {
                                handshakeOnce(context, binary, profile, settings, timeoutMs = 10_000)
                            } finally {
                                handshakeGate.release()
                            }
                            if (up) ((SystemClock.elapsedRealtime() - started).toInt() to 0) else (0 to 1)
                        }
                        // ENC without a key (or beyond the verify budget): leave as UNTESTED.
                        else -> 0 to 0
                    }
                    probeVerdicts[profile.id] = result
                    val name = (profile.name.ifBlank { profile.domain.ifBlank { profile.tunnelType } }).take(44)
                    when {
                        !profile.isEncrypted -> {
                            if (result.first > 0) { testOk.incrementAndGet(); VpnStateBus.recordTestEvent("✓ $name · ${result.first}ms") }
                            else { testFail.incrementAndGet(); VpnStateBus.recordTestEvent("✗ $name") }
                        }
                        result.first > 0 -> { testOk.incrementAndGet(); VpnStateBus.recordTestEvent("✓ $name · ${result.first}ms") }
                        result.second > 0 -> { testFail.incrementAndGet(); VpnStateBus.recordTestEvent("✗ $name") }
                        else -> { testSkip.incrementAndGet(); VpnStateBus.recordTestEvent("— $name · ENC بدون کلید") }
                    }
                    VpnStateBus.updateServerConfig(
                        ID,
                        toItem(profile, selected).copy(
                            delayMs = result.first,
                            consecutiveFailures = result.second,
                            isTesting = false,
                        ),
                    )
                }
            }.forEach { it.await() }
        }
        } finally {
            VpnStateBus.setTestingConfigs(false, methodId = ID)
        }
        VpnStateBus.recordTestEvent("پایان تست: ${testOk.get()} موفق · ${testFail.get()} ناموفق · ${testSkip.get()} بدون کلید")
        AppLog.info(LogCategory.SLIPNET, "test sweep: ${testOk.get()} ok, ${testFail.get()} failed, ${testSkip.get()} untested (no key)")
    }

    override suspend fun testSingleServerConfig(tag: String) = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull ?: return@withContext
        val settings = SlipnetStore.loadSettings(context)
        val selected = settings.selectedProfileId
        val profile = SlipnetStore.loadProfiles(context).firstOrNull { it.id == tag }
            ?: return@withContext
        VpnStateBus.setSingleServerTesting(tag, true, methodId = ID)
        VpnStateBus.updateServerConfig(ID, toItem(profile, selected).copy(isTesting = true))
        VpnStateBus.recordTestEvent("آغاز تست ${(profile.name.ifBlank { profile.domain }).take(44)}…")
        val result: Pair<Int, Int> = if (profile.isEncrypted) {
            val keySet = settings.configKey.length == 64
            val binary = File(context.applicationInfo.nativeLibraryDir, "libslipnet.so")
            if (keySet && binary.isFile) {
                val started = SystemClock.elapsedRealtime()
                if (handshakeOnce(context, binary, profile, settings, timeoutMs = 10_000)) {
                    ((SystemClock.elapsedRealtime() - started).toInt() to 0)
                } else {
                    0 to 1
                }
            } else {
                0 to 0 // UNTESTED — needs the decryption key
            }
        } else if (profile.tunnelType.lowercase(Locale.US) in dnsTunnelTypes &&
            File(context.applicationInfo.nativeLibraryDir, "libslipnet.so").isFile
        ) {
            // DNS-tunnel configs cannot be judged by a raw TCP connect — actually push
            // one tiny HTTP request through the CLI's SOCKS listener instead.
            verifyThroughCli(context, File(context.applicationInfo.nativeLibraryDir, "libslipnet.so"), profile, settings, timeoutMs = 12_000)
        } else {
            probeProfile(profile)
        }
        val singleName = (profile.name.ifBlank { profile.domain.ifBlank { profile.tunnelType } }).take(44)
        when {
            result.first > 0 -> VpnStateBus.recordTestEvent("✓ $singleName · ${result.first}ms")
            result.second > 0 -> VpnStateBus.recordTestEvent("✗ $singleName")
            else -> VpnStateBus.recordTestEvent("— $singleName · بدون نتیجه (نیاز به کلید؟)")
        }
        VpnStateBus.setSingleServerTesting(tag, false, methodId = ID)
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

    /**
     * «تست و انتخاب خودکار»: probes every cached profile (NS-delegation for DNS
     * tunnels, TCP for direct types; bounded-parallel),
     * then asks the top few candidates to actually come up — spawn the CLI, wait
     * for its SOCKS listener, tear it down — and selects the first that connects.
     * Falls back to the fastest TCP responder (clearly reported as such) when no
     * CLI handshake succeeds. Safe to call only while the method is stopped.
     */
    suspend fun autoSelectProfile(): String = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull
            ?: return@withContext "App context is unavailable"
        if (isRunning()) {
            return@withContext "ابتدا اتصال فعلی را قطع کنید؛ تست خودکار همزمان با اتصال انجام نمی‌شود"
        }
        VpnStateBus.clearTestEvents()
        val settings = SlipnetStore.loadSettings(context)
        val keySet = settings.configKey.length == 64
        val profiles = SlipnetStore.loadProfiles(context)
        if (profiles.isEmpty()) {
            return@withContext "هیچ کانفیگی موجود نیست؛ ابتدا «بروزرسانی روزانه» را بزنید"
        }
        // ENC profiles are undecryptable without a key: skip them unless one is set.
        val usable = profiles.filter { it.isSupportedByCli && (!it.isEncrypted || keySet) }
        if (usable.isEmpty()) {
            return@withContext "هیچ کانفیگ قابل آزمایش نیست — کانفیگ‌های رمزنگاری‌شده بدون کلید " +
                "قابل استفاده نیستند؛ کلید را در تنظیمات وارد کنید یا کانفیگ ساده بخواهید"
        }
        val label: (SlipnetProfile) -> String = { p ->
            (p.name.ifBlank { p.domain.ifBlank { p.tunnelType } }).take(48)
        }
        // Plain profiles: DNS-tunnel types via NS-delegation probe, direct types via TCP.
        // ENC payloads carry no readable host, so they go straight to a CLI handshake attempt.
        val plain = usable.filterNot { it.isEncrypted }
        val enc = if (keySet) usable.filter { it.isEncrypted }.sortedByDescending { it.lastSeenMs } else emptyList()
        val gate = kotlinx.coroutines.sync.Semaphore(16)
        val online = if (plain.isEmpty()) {
            emptyList()
        } else {
            val scored = coroutineScope {
                plain.map { profile ->
                    async {
                        gate.acquire()
                        try {
                            profile to probeProfile(profile, 3_000)
                        } finally {
                            gate.release()
                        }
                    }
                }.awaitAll()
            }
            scored.filter { it.second.first > 0 }.sortedBy { it.second.first }
        }
        if (online.isEmpty() && enc.isEmpty()) {
            VpnStateBus.recordTestEvent("✗ هیچ‌کدام از ${usable.size} کانفیگ پاسخ نداد")
            return@withContext "هیچ‌یک از ${usable.size} کانفیگ پاسخ نداد — احتمالاً همه مرده‌اند؛ بروزرسانی بزنید"
        }
        VpnStateBus.recordTestEvent("probe: ${online.size} پاسخ دادند از ${plain.size} کانفیگ ساده")
        val binary = File(context.applicationInfo.nativeLibraryDir, "libslipnet.so")
        if (binary.isFile) {
            // Fastest plain talkers first; fresh ENC configs appended (they cannot be TCP-probed).
            val handshakeCandidates: List<Pair<SlipnetProfile, Int>> =
                online.take(2).map { it.first to it.second.first } + enc.take(2).map { it to 0 }
            for ((candidate, _) in handshakeCandidates) {
                VpnStateBus.recordTestEvent("CLI در حال بررسی عمیق: ${label(candidate)}…")
                val (ms, fail) = verifyThroughCli(context, binary, candidate, settings, timeoutMs = 15_000)
                if (fail == 0 && ms > 0) {
                    SlipnetStore.saveSettings(context, settings.copy(selectedProfileId = candidate.id))
                    publishSnapshot(context)
                    VpnStateBus.recordTestEvent("✓ ${label(candidate)} · ${ms}ms · وصل و دیتا رد شد")
                    return@withContext "وصل شد و داده رد کرد — انتخاب شد: ${label(candidate)}"
                }
                VpnStateBus.recordTestEvent("✗ ${label(candidate)} · تانل کامل رد نکرد")
            }
        }
        if (online.isEmpty()) {
            return@withContext "هیچ کانفیگی با تونل کامل بالا نیامد — اتصال را دوباره تلاش کنید یا بروزرسانی بزنید"
        }
        val (best, probe) = online.first()
        SlipnetStore.saveSettings(context, settings.copy(selectedProfileId = best.id))
        publishSnapshot(context)
        "سریع‌ترین پاسخ‌دهنده انتخاب شد: ${label(best)} (${probe.first}ms) — تونل کامل هنگام اتصال تأیید می‌شود"
    }

    /**
     * Data-plane proof that a config actually carries traffic: spawn the CLI on a
     * scratch port, wait for its SOCKS listener, then pull one tiny plain-HTTP page
     * through that SOCKS (remote DNS stays inside the tunnel) and time the whole
     * thing. This is the difference between «NS exists» and «this profile really
     * browses». Same spawn discipline as [handshakeOnce]; kills the child always.
     */
    private suspend fun verifyThroughCli(
        context: android.content.Context,
        binary: File,
        profile: SlipnetProfile,
        settings: SlipnetStore.Settings,
        timeoutMs: Long = 15_000,
    ): Pair<Int, Int> {
        val port = ServerSocket(0).use { it.localPort }
        val args = buildCliArgs(binary.absolutePath, settings, profile.uri, port)
        val log = File(context.cacheDir, "slipnet-verify-$port.log")
        val child = cliProcessBuilder(args, log, settings).start()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val name = (profile.name.ifBlank { profile.domain }).take(44)
        try {
            // Stage 1: wait for the SOCKS listener (the CLI exits fast on a dead config).
            var socksPort: Int? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!child.isAlive) return 0 to 1
                val up = runCatching {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 150) }
                }.isSuccess
                if (up) { socksPort = port; break }
                delay(200)
            }
            val via = socksPort ?: return 0 to 1
            // Stage 2: one small HTTP fetch through the tunnel; remote DNS resolution
            // also happens inside the CLI (neverssl.com is a tiny plain-HTTP page).
            val started = SystemClock.elapsedRealtime()
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val conn = java.net.URL("http://neverssl.com/").openConnection(
                        java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", via)),
                    ) as java.net.HttpURLConnection
                    conn.connectTimeout = 10_000
                    conn.readTimeout = 10_000
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("User-Agent", "Aimobix-verify")
                    val code = conn.responseCode
                    conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    code in 200..399
                }.getOrDefault(false)
            }
            if (ok) {
                return (((SystemClock.elapsedRealtime() - started).toInt()).coerceAtLeast(1)) to 0
            }
            // Some lines block plain HTTP egress; try one tiny HTTPS page before giving up.
            val okHttps = withContext(Dispatchers.IO) {
                runCatching {
                    val conn = java.net.URL("https://example.com/").openConnection(
                        java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", via)),
                    ) as java.net.HttpURLConnection
                    conn.connectTimeout = 8_000
                    conn.readTimeout = 8_000
                    conn.setRequestProperty("User-Agent", "Aimobix-verify")
                    val code = conn.responseCode
                    conn.inputStream.use { it.readBytes() }
                    conn.disconnect()
                    code in 200..399
                }.getOrDefault(false)
            }
            return if (okHttps) {
                (((SystemClock.elapsedRealtime() - started).toInt()).coerceAtLeast(1)) to 0
            } else {
                AppLog.warn(LogCategory.SLIPNET, "verify $name: SOCKS came up but no data flowed")
                0 to 1
            }
        } finally {
            runCatching { child.destroy() }
            val exited = runCatching { child.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }
                .getOrDefault(true)
            if (!exited) runCatching { child.destroyForcibly() }
        }
    }

    /** Deletes the given profiles (by id/tag) from the cache; returns how many were removed. */
    suspend fun deleteServerConfigs(tags: Set<String>): Int = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull ?: return@withContext 0
        val removed = SlipnetStore.deleteProfiles(context, tags)
        if (removed > 0) {
            runCatching { refreshServerConfigs(fetchRemote = false) }
            VpnStateBus.recordTestEvent("🗑 $removed کانفیگ منفی حذف شد")
            AppLog.info(LogCategory.SLIPNET, "deleted $removed failed configs")
        }
        removed
    }

    /** Spawns the CLI on a free port and waits up to [timeoutMs] for the SOCKS listener. */
    private suspend fun handshakeOnce(
        context: android.content.Context,
        binary: File,
        profile: SlipnetProfile,
        settings: SlipnetStore.Settings,
        timeoutMs: Long = 12_000,
    ): Boolean {
        val port = ServerSocket(0).use { it.localPort }
        val args = buildCliArgs(binary.absolutePath, settings, profile.uri, port)
        val log = File(context.cacheDir, "slipnet-autotest-$port.log")
        val child = cliProcessBuilder(args, log, settings).start()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        return try {
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!child.isAlive) return false
                val up = runCatching {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 150) }
                }.isSuccess
                if (up) return true
                delay(200)
            }
            false
        } finally {
            runCatching { child.destroy() }
            val exited = runCatching { child.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }
                .getOrDefault(true)
            if (!exited) runCatching { child.destroyForcibly() }
        }
    }

    /**
     * Result of the resolver scan (mirrors the upstream app's "Scan resolvers"
     * screen): which of the built-in DNS resolver pool actually answers the
     * tunnel domain for the selected profile.
     */
    data class ScanResult(val ok: Boolean, val message: String, val resolvers: List<String>)

    /**
     * Runs the CLI's `scan` subcommand against [uri] (or the stored selection when
     * blank) with `--verify` (pubkey e2e from the profile, when present) and the
     * built-in resolver list. Writes results to a temp file (`--output` also keeps
     * the CLI non-interactive), then returns the working resolvers.
     */
    suspend fun scanResolvers(uri: String = ""): ScanResult = withContext(Dispatchers.IO) {
        val context = AimobixApp.appContextOrNull
            ?: return@withContext ScanResult(false, "App context is unavailable", emptyList())
        val settings = SlipnetStore.loadSettings(context)
        val binary = File(context.applicationInfo.nativeLibraryDir, "libslipnet.so")
        if (!binary.isFile) {
            return@withContext ScanResult(false, "The SlipNet component is not included in this build", emptyList())
        }
        val target = uri.trim().ifBlank {
            val profiles = SlipnetStore.loadProfiles(context)
            (profiles.firstOrNull { it.id == settings.selectedProfileId }
                ?: profiles.firstOrNull { it.isSupportedByCli })?.uri.orEmpty()
        }
        if (!target.startsWith("slipnet://") && !target.startsWith("slipnet-enc://")) {
            return@withContext ScanResult(false, "هیچ کانفیگ معتبری انتخاب نشده — ابتدا یک کانفیگ انتخاب کنید", emptyList())
        }
        val outFile = File(context.noBackupFilesDir, "slipnet_scan.txt")
        outFile.delete()
        val log = File(context.cacheDir, "slipnet-scan.log")
        val args = buildList {
            add(binary.absolutePath)
            add("scan")
            add("--config"); add(target)
            add("--verify")
            add("--timeout"); add("1500")
            add("--concurrency"); add("200")
            add("--e2e-timeout"); add("8000")
            add("--output"); add(outFile.absolutePath)
        }
        val child = cliProcessBuilder(args, log, settings).start()
        val deadline = SystemClock.elapsedRealtime() + 240_000L
        var exited = false
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!child.isAlive) {
                    exited = true
                    break
                }
                delay(400)
            }
        } finally {
            if (!exited && child.isAlive) {
                runCatching { child.destroy() }
                val drained = runCatching { child.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(true)
                if (!drained) runCatching { child.destroyForcibly() }
            }
        }
        val resolvers = runCatching {
            outFile.takeIf { it.isFile }?.readLines()
                ?.map { it.trim() }
                ?.filter { it.matches(Regex("^[0-9.]+(:\\d+)?$|^[0-9a-fA-F:]+$")) }
                ?.distinct()
                .orEmpty()
        }.getOrDefault(emptyList())
        if (resolvers.isNotEmpty()) {
            ScanResult(true, "${resolvers.size} رزولوور کارآمد پیدا شد", resolvers)
        } else if (!exited) {
            ScanResult(false, "مهلت اسکن تمام شد — دوباره تلاش کنید", emptyList())
        } else {
            val tail = tailOf(log).takeLast(160)
            ScanResult(false, "رزولوور کارآمدی پیدا نشد${if (tail.isNotBlank()) " — $tail" else ""}", emptyList())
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

    private fun cliProcessBuilder(
        args: List<String>,
        log: File,
        settings: SlipnetStore.Settings,
    ): ProcessBuilder =
        ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log).apply {
            // Runtime config key (see scripts/slipnet-cli/key_stub.go): the CLI
            // reads SLIPNET_CONFIG_KEY from its environment, so slipnet-enc://
            // profiles decrypt without rebuilding the CLI.
            if (settings.configKey.length == 64) {
                environment()["SLIPNET_CONFIG_KEY"] = settings.configKey
            }
        }

    private fun buildCliArgs(
        binaryPath: String,
        settings: SlipnetStore.Settings,
        uri: String,
        port: Int,
    ): List<String> = buildList {
        add(binaryPath)
        add("--port"); add("$port")
        add("--host"); add("127.0.0.1")
        if (settings.dnsOverride.isNotBlank()) {
            add("--dns"); add(settings.dnsOverride)
        }
        if (settings.directMode) add("--direct")
            if (settings.maxQuerySize in 50..65535) {
                add("--max-query-size"); add("${settings.maxQuerySize}")
            }
            if (settings.maxQnameLen in 10..255) {
                add("--max-qname-len"); add("${settings.maxQnameLen}")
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
        if (settings.vaydnsRecordType.isNotBlank()) {
            add("--vaydns-record-type"); add(settings.vaydnsRecordType)
        }
        if (settings.vaydnsRps > 0.0) {
            add("--vaydns-rps"); add(settings.vaydnsRps.toString())
        }
        if (settings.vaydnsDnsttCompat) {
            add("--vaydns-dnstt-compat")
        }
        if (settings.vaydnsIdleTimeout > 0) {
            add("--vaydns-idle-timeout"); add("${settings.vaydnsIdleTimeout}")
        }
        if (settings.vaydnsKeepalive > 0) {
            add("--vaydns-keepalive"); add("${settings.vaydnsKeepalive}")
        }
        if (settings.vaydnsUdpTimeout > 0) {
            add("--vaydns-udp-timeout"); add("${settings.vaydnsUdpTimeout}")
        }
        if (settings.vaydnsMaxLabels in 1..63) {
            add("--vaydns-max-labels"); add("${settings.vaydnsMaxLabels}")
        }
        if (settings.vaydnsClientIdSize in 1..64) {
            add("--vaydns-client-id-size"); add("${settings.vaydnsClientIdSize}")
        }
        add(uri)
    }

    /**
     * Types whose server is reached through recursive DNS resolvers, not by direct TCP.
     * A TCP connect to the config domain is guaranteed to fail for these even when the
     * tunnel is healthy — which is why «Test» used to show everything as dead.
     */
    /**
     * In-process memory of the last probe verdict per profile id (id -> delayMs to
     * consecutiveFailures; delayMs <= 0 means dead). Unlike [ServerConfigItem] this
     * lives on the profile side, which is what the engine can consult at connect time.
     * Cold start simply means "no idea" and forces a deep verify of the selection.
     */
    private val probeVerdicts = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Int>>()

    private val dnsTunnelTypes = setOf(
        "dnstt", "dnstt_ssh", "sayedns", "sayedns_ssh", "vaydns", "vaydns_ssh",
    )

    /** Public resolvers used for the NS-delegation liveness probe. */
    private val probeResolvers = listOf("8.8.8.8", "1.1.1.1", "9.9.9.9", "208.67.222.222")

    /** @return (delayMs, consecutiveFailures) — 0/1 when the profile cannot be probed. */
    private fun probeProfile(profile: SlipnetProfile, timeoutMs: Int = 4_000): Pair<Int, Int> {
        if (profile.domain.isBlank()) return 0 to 1
        if (profile.tunnelType.lowercase(Locale.US) in dnsTunnelTypes) {
            return nsDelegationProbe(profile.domain, timeoutMs)
        }
        val target = profile.port.takeIf { it in 1..65535 } ?: 443
        val started = SystemClock.elapsedRealtime()
        return try {
            Socket().use { socket ->
                socket.soTimeout = timeoutMs
                socket.connect(InetSocketAddress(profile.domain, target), timeoutMs)
                val delay = (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
                delay to 0
            }
        } catch (_: Exception) {
            0 to 1
        }
    }

    /**
     * Liveness signal for DNS-tunnel configs: the tunnel domain must be delegated
     * (NS records present) on at least one public recursor. Works under filtering and
     * does not reveal or probe the hidden tunnel server. NOERROR + ≥1 answer ⇒ alive.
     * This is a reachability check, not an end-to-end tunnel handshake (the CLI's own
     * bootstrap does that at connect time).
     */
    private fun nsDelegationProbe(domain: String, timeoutMs: Int): Pair<Int, Int> {
        val perTry = (timeoutMs / 2).coerceIn(800, 2_000)
        for (resolver in probeResolvers) {
            val query = io.aimobix.vpn.engine.dnsscanner.DnsPacketCodec.buildQuery(
                domain,
                io.aimobix.vpn.engine.dnsscanner.DnsPacketCodec.QTYPE_NS,
                (System.nanoTime() and 0x7FFF).toInt(),
            )
            val started = SystemClock.elapsedRealtime()
            try {
                java.net.DatagramSocket().use { sock ->
                    sock.soTimeout = perTry
                    val target = InetSocketAddress(resolver, 53)
                    sock.send(java.net.DatagramPacket(query, query.size, target))
                    val buf = ByteArray(512)
                    val resp = java.net.DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    val reply = io.aimobix.vpn.engine.dnsscanner.DnsPacketCodec.parseReply(resp.data, resp.length)
                    if (reply != null && reply.rcode == 0 && reply.hasAnswerRecords) {
                        val delay = (SystemClock.elapsedRealtime() - started).toInt().coerceAtLeast(1)
                        return delay to 0
                    }
                }
            } catch (_: Exception) {
                // try the next resolver
            }
        }
        return 0 to 1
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
