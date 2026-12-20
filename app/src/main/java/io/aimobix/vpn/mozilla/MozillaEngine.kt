package io.aimobix.vpn.mozilla

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.AppLog
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Mozilla VPN method: the arman-vpn Firefox core (gomobile bind, core.aar) plus
 * hev-socks5-tunnel. We run the tunnel exactly like arman's CoreService does:
 * the Go core owns selection/pool/sign-in/relay and exposes a SOCKS5 endpoint;
 * we establish the TUN with its generated config and hand the fd to Tun2Socks,
 * which carries every flow over MASQUE to the selected Fastly relay.
 */
class MozillaEngine : VpnMethodEngine {
    override val descriptor = VpnMethodDescriptor(
        id = ID,
        nameFa = "موزیلا",
        nameEn = "Mozilla VPN",
        engineTag = "MASQUE",
        supportsConfigs = true,
        supportsMethodSettings = true,
        supportsAuthWebView = false,
        isAvailable = BuildConfig.MOZILLA_CORE_BUNDLED,
        isComingSoon = false,
    )

    override val capabilities: MethodCapabilities = MethodCapabilities(
        supportsCustomAdBlockList = false, // global AdBlock still flows via GlobalVpnPolicy in later slices
        supportsEncryptedDns = false,      // DoH/MTU/relay knobs ride inside the core config (method settings next slice)
        supportsIpv6Dns = false,
        supportsSplitTunnel = true,        // per-app routing enforced on our TUN builder
        supportsAutoMtu = true,            // MTU comes from the core (Mobile.tunMTU)
        hasBuiltInAdFilter = false,
        isVpnTunnel = true,
    )

    override val isCoreBundled: Boolean = BuildConfig.MOZILLA_CORE_BUNDLED

    private val testPool = Executors.newFixedThreadPool(6)!!
    private val started = AtomicBoolean(false)

    @Volatile private var lastExit: String = ""
    @Volatile private var tunUp: Boolean = false

    /** Rows currently shown in the configs sheet; probed in place and republished. */
    @Volatile private var cachedItems: List<ServerConfigItem> = emptyList()

    private fun appContext(): Context? = io.aimobix.vpn.AimobixApp.appContextOrNull

    private fun prefs(context: Context) =
        context.getSharedPreferences("mozilla_method", Context.MODE_PRIVATE)

    private fun selectedTag(context: Context): String =
        prefs(context).getString(KEY_SELECTED, "fastest") ?: "fastest"

    private fun publish() {
        val selected = appContext()?.let { selectedTag(it) } ?: "fastest"
        VpnStateBus.updateServerConfigs(cachedItems, selected, methodId = ID)
    }

    // ---------------------------------------------------------------- core lifecycle

    private fun dataDir(context: Context): File = File(context.filesDir, "core")

    private fun ensureCore(context: Context, on: Boolean): Boolean {
        if (io.aimobix.mozilla.Mobile.running()) return true
        return try {
            val tz = TimeZone.getDefault()
            io.aimobix.mozilla.Mobile.setTimeZone(tz.id, tz.getOffset(System.currentTimeMillis()) / 1000)
            io.aimobix.mozilla.Mobile.start(dataDir(context).absolutePath, on)
            ConnectTrace.record("Mozilla core started")
            true
        } catch (t: Throwable) {
            AppLog.warn(LogCategory.MOZILLA, "core start failed: ${t.message}")
            false
        }
    }

    /** Applies the saved location through the core's dashboard API (fastest = empty country). */
    private fun applyLocation(context: Context, tag: String) {
        if (tag == "fastest" || tag == "auto" || tag.isBlank()) return
        runCatching {
            val token = File(dataDir(context), "local-api.token").takeIf { it.exists() }
                ?.readText()?.trim().orEmpty()
            val address = io.aimobix.mozilla.Mobile.dashboardAddress().ifBlank { return }
            val body = JSONObject().put("country", tag).toString()
            val client = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url("http://$address/api/location")
                .post(body.toRequestBody("application/json".toMediaType()))
                .apply { if (token.isNotEmpty()) header("X-Local-Token", token) }
                .build()
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) AppLog.warn(LogCategory.MOZILLA, "location POST HTTP ${r.code}")
            }
        }.onFailure { AppLog.warn(LogCategory.MOZILLA, "applyLocation($tag) failed: ${it.message}") }
    }

    // ---------------------------------------------------------------- engine contract

    override suspend fun warmUp(context: Context) = withContext(Dispatchers.IO) {
        runCatching { MozillaServerList.load(context, fetchRemote = false) }
            .onSuccess { ConnectTrace.record("Mozilla warmUp: ${it.size} locations preloaded") }
            .onFailure { ConnectTrace.record("Mozilla warmUp failed: ${it.message}") }
        ensureCore(context, on = false)
        Unit
    }

    override suspend fun refreshConfig() {
        val ctx = appContext() ?: return
        withContext(Dispatchers.IO) {
            val locations = MozillaServerList.load(ctx, fetchRemote = true)
            cachedItems = MozillaServerList.toServerConfigItems(locations, selectedTag(ctx))
            publish()
            ConnectTrace.record("Mozilla refreshConfig: ${cachedItems.size} locations")
        }
    }

    override suspend fun start(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
    ) = withContext(Dispatchers.IO) {
        val context = vpnService.applicationContext
        if (!ensureCore(context, on = true)) {
            throw IllegalStateException("Mozilla core failed to start")
        }
        if (Tun2Socks.running) {
            // Recovery/restart path: never stack a second bridge on a live TUN.
            runCatching { Tun2Socks.stop() }
        }

        val selected = selectedTag(context)
        applyLocation(context, selected)
        io.aimobix.mozilla.Mobile.setOn(true)
        io.aimobix.mozilla.Mobile.connect()
        started.set(true)
        ConnectTrace.record("Mozilla connect requested (location=$selected)")

        val mtu = io.aimobix.mozilla.Mobile.tunMTU().takeIf { it > 0 } ?: 1400
        val configPath = io.aimobix.mozilla.Mobile.tunConfig(mtu)
            ?: throw IllegalStateException("Mozilla core did not produce a TUN config")

        val builder = createBuilder()
            .setSession("Aimobix")
            .setMtu(mtu)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("172.19.0.2")
            .addAddress("fdfe:dcba:9876::1", 126)
            .addRoute("::", 0)
        applyApps(builder, policy, context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false) // metered=false -> system VPN is never a metered network
        }

        val tun = builder.establish()
            ?: throw IllegalStateException("VPN permission was revoked before TUN establishment")
        if (!Tun2Socks.start(configPath, tun)) {
            tun.close()
            throw IllegalStateException("Mozilla TUN bridge (hev-socks5-tunnel) did not start")
        }
        tunUp = true
        ConnectTrace.record("Mozilla TUN up (mtu=$mtu, config=$configPath)")

        // The core connects asynchronously; the session deadline in AimobixVpnService
        // bounds this loop, with our own guard as a second fence.
        val deadline = SystemClock.elapsedRealtime() + 90_000
        var lastError = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!io.aimobix.mozilla.Mobile.running()) {
                throw IllegalStateException("Mozilla core stopped unexpectedly")
            }
            val exit = io.aimobix.mozilla.Mobile.exitCountry()
            if (exit.length == 2) {
                lastExit = exit
                ConnectTrace.record("Mozilla connected (exit=$exit)")
                return@withContext
            }
            if (!io.aimobix.mozilla.Mobile.isOn() && !io.aimobix.mozilla.Mobile.connectPending()) {
                val err = io.aimobix.mozilla.Mobile.lastError().ifBlank { "connection was given up" }
                throw IllegalStateException("Mozilla: $err")
            }
            val err = io.aimobix.mozilla.Mobile.lastError()
            if (err.isNotBlank() && err != lastError) {
                lastError = err
                ConnectTrace.record("Mozilla core: $err")
            }
            delay(250)
        }
        val err = io.aimobix.mozilla.Mobile.lastError()
        throw IllegalStateException(
            if (err.isNotBlank()) "Mozilla: $err" else "Mozilla connect timed out",
        )
    }

    private fun applyApps(builder: VpnService.Builder, policy: GlobalVpnPolicy, context: Context) {
        if (policy.appRoutingMode != AppRoutingMode.EXCLUDE_SELECTED) return
        val self = context.packageName
        for (pkg in policy.effectiveExcludedPackages(self)) {
            runCatching { builder.addDisallowedApplication(pkg) }
                .onFailure { AppLog.warn(LogCategory.MOZILLA, "excluded app $pkg missing") }
        }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        runCatching { Tun2Socks.stop() }
            .onSuccess { ConnectTrace.record("Mozilla TUN bridge stopped") }
            .onFailure { AppLog.warn(LogCategory.MOZILLA, "tun bridge stop: ${it.message}") }
        runCatching {
            if (io.aimobix.mozilla.Mobile.running()) io.aimobix.mozilla.Mobile.setOn(false)
        }
        tunUp = false
        lastExit = ""
        started.set(false)
        Unit
    }

    override suspend fun refreshServerConfigs(
        fetchRemote: Boolean,
        protocolFilter: String,
    ): List<ServerConfigItem> = withContext(Dispatchers.IO) {
        val ctx = appContext() ?: return@withContext emptyList()
        if (fetchRemote) {
            VpnStateBus.setTestingConfigs(true, ID, emptySet())
            try {
                val locations = MozillaServerList.load(ctx, fetchRemote = true)
                cachedItems = MozillaServerList.toServerConfigItems(locations, selectedTag(ctx))
                publish()
                testServerConfigs(protocolFilter)
            } finally {
                VpnStateBus.setTestingConfigs(false, ID, emptySet())
                publish()
            }
        } else {
            val locations = MozillaServerList.load(ctx, fetchRemote = false)
            cachedItems = MozillaServerList.toServerConfigItems(locations, selectedTag(ctx))
            publish()
            ConnectTrace.record("Mozilla configs: ${cachedItems.size} locations")
        }
        cachedItems
    }

    override suspend fun testServerConfigs(protocolFilter: String) = coroutineScope {
        val targets = cachedItems.filter { !it.isAuto && it.serverHost.isNotBlank() }
        if (targets.isEmpty()) return@coroutineScope
        val tags = targets.mapTo(mutableSetOf()) { it.tag }
        VpnStateBus.setTestingConfigs(true, ID, tags)
        cachedItems = cachedItems.map { if (it.tag in tags) it.copy(isTesting = true) else it }
        publish()
        val completed = AtomicInteger(0)
        val total = targets.size
        val semaphore = Semaphore(6)
        val measured = ConcurrentHashMap<String, Int>()
        try {
            targets.forEach { item ->
                testPool.execute {
                    try {
                        semaphore.acquire()
                        runCatching {
                            val port = if (item.serverPort > 0) item.serverPort else 2499
                            val startedAt = System.currentTimeMillis()
                            val ok = runCatching {
                                java.net.Socket().use { socket ->
                                    socket.connect(
                                        java.net.InetSocketAddress(item.serverHost, port),
                                        SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS,
                                    )
                                }
                            }.isSuccess
                            val delayMs = if (ok) (System.currentTimeMillis() - startedAt).toInt() else 0
                            measured[item.tag] = delayMs
                            cachedItems = cachedItems.map {
                                if (it.tag == item.tag && delayMs > 0) {
                                    it.copy(delayMs = delayMs, isTesting = false)
                                } else it
                            }
                        }
                    } finally {
                        semaphore.release()
                        // Count in finally: a crashed worker must never hang the poll loop.
                        val done = completed.incrementAndGet()
                        if (done == total || done % 5 == 0) publish()
                    }
                }
            }
            while (completed.get() < total) delay(60)
            publish()
        } finally {
            cachedItems = cachedItems.map { if (it.isTesting) it.copy(isTesting = false) else it }
            VpnStateBus.setTestingConfigs(false, ID, tags)
            publish()
        }
        AppLog.info(LogCategory.MOZILLA, "probed ${measured.size} Mozilla locations")
    }

    override suspend fun testSingleServerConfig(tag: String) = withContext(Dispatchers.IO) {
        val item = cachedItems.firstOrNull { it.tag == tag } ?: return@withContext
        VpnStateBus.setSingleServerTesting(tag, true, ID)
        try {
            val port = if (item.serverPort > 0) item.serverPort else 2499
            val startedAt = System.currentTimeMillis()
            val ok = runCatching {
                java.net.Socket().use { socket ->
                    socket.connect(
                        java.net.InetSocketAddress(item.serverHost, port),
                        SpeedConfigProfile.HEALTH_PROBE_TIMEOUT_MS,
                    )
                }
            }.isSuccess
            val delay = if (ok) (System.currentTimeMillis() - startedAt).toInt() else 0
            cachedItems = cachedItems.map {
                if (it.tag == tag) it.copy(delayMs = delay, isTesting = false) else it
            }
            AppLog.info(LogCategory.MOZILLA, "probe $tag -> ${if (delay > 0) "${delay}ms" else "failed"}")
        } finally {
            VpnStateBus.setSingleServerTesting(tag, false, ID)
            publish()
        }
    }

    override suspend fun selectServerConfig(tag: String, protocolFilter: String?) = withContext(Dispatchers.IO) {
        val ctx = appContext() ?: return@withContext
        val clean = tag.trim().ifBlank { "fastest" }
        prefs(ctx).edit().putString(KEY_SELECTED, clean).apply()
        cachedItems = cachedItems.map { it.copy(isSelected = it.tag == clean) }
        VpnStateBus.setSelectedConfigTag(clean, ID)
        ConnectTrace.record("Mozilla location selected: $clean")
        if (io.aimobix.mozilla.Mobile.running()) applyLocation(ctx, clean)
        publish()
    }

    override fun selectedServerTag(): String {
        val ctx = appContext() ?: return "fastest"
        return selectedTag(ctx)
    }

    override fun isRunning(): Boolean = tunUp && io.aimobix.mozilla.Mobile.running()

    override fun currentLocation(): String {
        val exit = io.aimobix.mozilla.Mobile.exitCountry()
        if (exit.length == 2) {
            lastExit = exit
            val country = Locale("en", exit).getDisplayCountry(Locale.ENGLISH)
            return SpeedConfigProfile.countryFlagEmoji(exit) + " " + country
        }
        return ""
    }

    companion object {
        const val ID = "mozilla"
        private const val KEY_SELECTED = "selected_location"
    }
}
