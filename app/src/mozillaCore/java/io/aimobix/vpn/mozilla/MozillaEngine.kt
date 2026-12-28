package io.aimobix.vpn.mozilla

import android.content.Context
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import io.aimobix.vpn.engine.sni.SniShield
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.IpInfo
import io.aimobix.vpn.model.MozillaSettings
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Mozilla VPN method: the bundled Firefox core (gomobile bind, core.aar) plus
 * hev-socks5-tunnel. The Go core owns selection/pool/sign-in/relay and exposes
 * a SOCKS5 endpoint; we establish the TUN with its generated config and hand
 * the fd to Tun2Socks, which carries every flow over MASQUE to the selected
 * Fastly relay.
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
        supportsCustomAdBlockList = true, // ordinary DNS only; encrypted DNS and hard-coded IPs bypass it
        supportsEncryptedDns = true,       // DoH/DoT resolved through the tunnel by the patched core
        supportsIpv6Dns = true,
        supportsSplitTunnel = true,        // per-app routing enforced on our TUN builder
        supportsAutoMtu = true,            // MTU comes from the core (Mobile.tunMTU)
        hasBuiltInAdFilter = false,
        isVpnTunnel = true,
        supportsCustomIpDns = true,
    )

    override val isCoreBundled: Boolean = BuildConfig.MOZILLA_CORE_BUNDLED

    private val testPool = Executors.newFixedThreadPool(6)!!
    private val started = AtomicBoolean(false)
    private val pingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pingJob: Job? = null

    @Volatile private var lastExit: String = ""
    @Volatile private var tunUp: Boolean = false
    private var tunDescriptor: ParcelFileDescriptor? = null

    /** Rows currently shown in the configs sheet; probed in place and republished. */
    @Volatile private var cachedItems: List<ServerConfigItem> = emptyList()

    private fun appContext(): Context? = io.aimobix.vpn.AimobixApp.appContextOrNull

    private fun prefs(context: Context) =
        context.getSharedPreferences("mozilla_method", Context.MODE_PRIVATE)

    private fun selectedTag(context: Context): String =
        prefs(context).getString(KEY_SELECTED, "auto").orEmpty().let {
            if (it.isBlank() || it == "fastest") "auto" else it
        }

    private fun publish() {
        val selected = appContext()?.let { selectedTag(it) } ?: "fastest"
        VpnStateBus.updateServerConfigs(cachedItems, selected, methodId = ID)
    }

    // ---------------------------------------------------------------- core lifecycle

    private fun dataDir(context: Context): File = File(context.filesDir, "core")

    @Synchronized
    private fun ensureCore(context: Context, on: Boolean): Boolean {
        // Everything, including Mobile.running(), stays inside the catch:
        // a failed native class init throws Error (NoClassDefFoundError), which
        // would otherwise escape to the caller and crash the app.
        return try {
            if (mobile.Mobile.running()) return true
            val tz = TimeZone.getDefault()
            mobile.Mobile.setTimeZone(tz.id, tz.getOffset(System.currentTimeMillis()) / 1000)
            mobile.Mobile.start(dataDir(context).absolutePath, on)
            ConnectTrace.record("Mozilla core started")
            clearSniProxy(context) // left by Vc254, whose SNI proxy stopped Mozilla from working
            true
        } catch (t: Throwable) {
            AppLog.warn(LogCategory.MOZILLA, "core start failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun clearSniProxy(context: Context) {
        if (!prefs(context).getBoolean(KEY_SNI_PROXY, false)) return
        runCatching {
            updateCoreConfig(context) { config ->
                config.optJSONObject("network")?.put("upstream_proxy_enabled", false)?.put("upstream_proxy", "")
            }
            prefs(context).edit().putBoolean(KEY_SNI_PROXY, false).apply()
        }.onFailure { AppLog.warn(LogCategory.MOZILLA, "could not clear the SNI proxy: ${it.message}") }
    }

    /** Applies the saved location through the core's dashboard API (fastest = empty country). */
    private fun applyLocation(context: Context, tag: String) {
        val country = if (tag == "fastest" || tag == "auto" || tag.isBlank()) "" else tag.substringBefore('/') // "DE/MUC" -> country code the API expects
        runCatching {
            val token = File(dataDir(context), "local-api.token").takeIf { it.exists() }
                ?.readText()?.trim().orEmpty()
            val address = mobile.Mobile.dashboardAddress().ifBlank { error("Mozilla dashboard unavailable") }
            val body = JSONObject().put("country", country).toString()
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
                check(r.isSuccessful) { "Mozilla location POST HTTP ${r.code}" }
            }
        }.getOrThrow()
    }

    /**
     * GET the core's full config, let [mutate] edit it, PUT it back — the same
     * GET/modify/PUT round-trip the bundled dashboard performs.
     */
    private fun updateCoreConfig(context: Context, mutate: (JSONObject) -> Unit) {
        runCatching {
            check(ensureCore(context, on = false)) { "Mozilla core failed to start" }
            val token = File(dataDir(context), "local-api.token").takeIf { it.exists() }
                ?.readText()?.trim().orEmpty()
            val address = mobile.Mobile.dashboardAddress().ifBlank { error("Mozilla dashboard unavailable") }
            val client = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            fun auth(b: Request.Builder): Request.Builder =
                b.apply { if (token.isNotEmpty()) header("X-Local-Token", token) }
            val get = auth(Request.Builder().url("http://$address/api/settings")).build()
            client.newCall(get).execute().use { r ->
                if (!r.isSuccessful) {
                    error("Mozilla settings GET HTTP ${r.code}")
                }
                val payload = r.body?.string() ?: error("Empty Mozilla settings response")
                val config = JSONObject(payload).getJSONObject("config")
                mutate(config)
                val putBody = JSONObject().put("config", config).toString()
                val put = auth(
                    Request.Builder()
                        .url("http://$address/api/settings")
                        .put(putBody.toRequestBody("application/json".toMediaType())),
                ).build()
                client.newCall(put).execute().use { pr ->
                    if (!pr.isSuccessful) {
                        error("Mozilla settings PUT HTTP ${pr.code}")
                    } else {
                        ConnectTrace.record("Mozilla core settings updated")
                    }
                }
            }
        }.getOrThrow()
    }

    /** Remove only the resolver installed by older Aimobix versions. The core's
     * dns.servers controls its own connections, not device traffic DNS. */
    private fun removeLegacyBlockingDns(context: Context) {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_PUSHED_BLOCKING_DNS, false)) return
        updateCoreConfig(context) { config ->
            val dns = config.optJSONObject("dns") ?: return@updateCoreConfig
            val servers = dns.optJSONArray("servers") ?: return@updateCoreConfig
            if (servers.length() == 1 && servers.optString(0) == BLOCKING_DOH) {
                dns.put("servers", JSONArray())
            }
        }
        prefs.edit().putBoolean(KEY_PUSHED_BLOCKING_DNS, false).apply()
    }

    /**
     * Pushes the method settings into the core's `network.*` config — the real
     * Relay (`api_relay` + `api_relay_enabled` + ECH) and TLS fragmentation
     * (`hello_split`). Runs at connect and whenever the sheet saves, so the
     * toggles drive the core itself, never a decorative label.
     */
    private fun applyNetworkSettings(context: Context, s: MozillaSettings) {
        updateCoreConfig(context) { config ->
            val net = config.optJSONObject("network") ?: JSONObject().also { config.put("network", it) }
            val url = s.relayUrl.trim()
            net.put("api_relay", url)
            net.put("api_relay_enabled", s.relayEnabled && url.isNotEmpty())
            net.put("api_relay_ech", s.relayECH.ifBlank { "on" })
            net.put("hello_split", s.helloSplit.ifBlank { "auto" })

            // The SNI setting names the WARP path's handshake; Mozilla's own names are fixed by
            // their certificates. Only a name the test reached is used, and only ours is cleared.
            val sni = SniShield.load(context).takeIf { it.enabled && SniShield.verified(context, "name", it.sni) }?.sni
            if (sni != null) {
                net.put("warp_sni", sni)
                prefs(context).edit().putBoolean(KEY_WARP_SNI, true).apply()
            } else if (prefs(context).getBoolean(KEY_WARP_SNI, false)) {
                net.put("warp_sni", "")
                prefs(context).edit().putBoolean(KEY_WARP_SNI, false).apply()
            }

            // Transport (h1/h2/h3 — h3 is QUIC) and IP strategy for Mozilla connections.
            val proxy = config.optJSONObject("proxy") ?: JSONObject().also { config.put("proxy", it) }
            // This core has no automatic transport mode: h2 is its documented default.
            proxy.put("transport", if (s.transport == "auto") "h2" else s.transport)
            proxy.put("ip_version", if (s.ipVersion == "auto") "auto" else s.ipVersion)
        }
    }

    /** Public entry used when the settings sheet saves: boots the core if needed. */
    suspend fun applySettingsNow(context: Context, settings: MozillaSettings) {
        withContext(Dispatchers.IO) {
            runCatching {
                ensureCore(context, on = false)
                applyNetworkSettings(context, settings)
            }.onFailure {
                AppLog.warn(LogCategory.MOZILLA, "applySettingsNow failed: ${it.message}")
            }
        }
    }

    /**
     * Reads the core's REAL `network.*` config so the sheet shows what is
     * actually applied (the sheet seeds itself from this on open).
     */
    suspend fun readNetworkSettings(context: Context): Result<MozillaSettings> =
        coreCall(context, "GET", "/api/settings", null).mapCatching { body ->
            val config = JSONObject(body).optJSONObject("config") ?: JSONObject()
            val net = config.optJSONObject("network") ?: JSONObject()
            val dns = config.optJSONObject("dns") ?: JSONObject()
            val proxy = config.optJSONObject("proxy") ?: JSONObject()
            val servers = dns.optJSONArray("servers")
            val first = servers?.optString(0).orEmpty()
            val dnsPreset = when {
                servers == null || servers.length() == 0 -> "auto"
                first == BLOCKING_DOH -> "adguard"
                else -> "custom"
            }
            MozillaSettings(
                relayEnabled = net.optBoolean("api_relay_enabled", false),
                relayUrl = net.optString("api_relay"),
                relayECH = net.optString("api_relay_ech").ifBlank { "on" },
                helloSplit = net.optString("hello_split").ifBlank { "auto" },
                dnsPreset = dnsPreset,
                dnsCustom = if (dnsPreset == "custom") first else "",
                transport = proxy.optString("transport").ifBlank { "auto" },
                ipVersion = proxy.optString("ip_version").ifBlank { "auto" },
            )
        }

    /**
     * True when the core has an account that can actually connect — the home
     * screen hides the server configs until sign-in/sign-up completes.
     */
    suspend fun hasUsableAccount(context: Context): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            if (!ensureCore(context, on = false)) return@runCatching false
            val st = engineState(context).getOrNull() ?: return@runCatching false
            !(st.first == "waiting" &&
                (st.second == "no_accounts" || st.second == "no_usable_account"))
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------------
    // Firefox Account sign-in (the core's interactive /api/signin flow)
    // ---------------------------------------------------------------------

    data class SignInState(
        val id: String,
        val step: String,
        val message: String,
        val error: String,
        val errorCode: String,
        val passwordAccepted: Boolean,
        val captcha: String,
        val accountId: String,
    ) {
        val isDone: Boolean get() = step == "done"
        val isFailed: Boolean get() = step == "failed" || step == "cancelled"
        val needsAnswer: Boolean get() =
            step == "need_email_code" || step == "need_totp" ||
                step == "need_unblock_code" || step == "need_captcha" ||
                step == "need_email_link"
        val isRunning: Boolean get() = step == "working" || needsAnswer
    }

    data class AccountRow(
        val id: String,
        val email: String,
        val status: String,
        val active: Boolean,
        val enabled: Boolean,
        val usedPercent: Double,
        val usageKnown: Boolean = false,
        val unlimited: Boolean = false,
    )

    private fun signInStateFrom(json: JSONObject): SignInState = SignInState(
        id = json.optString("id"),
        step = json.optString("step"),
        message = json.optString("message"),
        error = json.optString("error"),
        errorCode = json.optString("error_code"),
        passwordAccepted = json.optBoolean("password_accepted"),
        captcha = json.optString("captcha"),
        accountId = json.optString("account_id"),
    )

    /**
     * Adds an account from the in-app browser: the WebView took the person
     * through accounts.firefox.com and captured the session token (the
     * fxaccounts:login WebChannel message — a real device session, so
     * Mozilla sees a normal sign-in); the core exchanges it for tokens.
     * Polled like any sign-in.
     */
    suspend fun startBrowserSignIn(
        context: Context,
        email: String,
        sessionToken: String,
    ): Result<SignInState> =
        coreCall(
            context, "POST", "/api/signin/browser",
            JSONObject().put("email", email).put("session_token", sessionToken).toString(),
        ).mapCatching { body -> signInStateFrom(JSONObject(body)) }

    /**
     * Opens the core's proxy for the browser sign-in and returns its
     * address ("127.0.0.1:port"): the WebView reaches Mozilla's pages the
     * way the core's own account requests do — with no account and the VPN
     * off — instead of the one address the system's DNS gives.
     */
    suspend fun openSignInProxy(context: Context): Result<String> =
        coreCall(context, "POST", "/api/signin/browser/proxy",
            JSONObject().put("port", 0).toString(),
        ).mapCatching { body ->
            JSONObject(body).optString("address").ifBlank { error("no sign-in proxy address") }
        }

    /** The sign-in page closed: the proxy stops serving. */
    suspend fun closeSignInProxy(context: Context): Result<Boolean> =
        coreCall(context, "DELETE", "/api/signin/browser/proxy", null).map { true }

    /** Starts an interactive FxA sign-in; poll [signInPoll] until it settles. */
    suspend fun signInStart(context: Context, email: String, password: String): Result<SignInState> =
        coreCall(context, "POST", "/api/signin",
            JSONObject().put("email", email).put("password", password).toString(),
        ).mapCatching { body -> signInStateFrom(JSONObject(body)) }

    suspend fun signInPoll(context: Context, id: String): Result<SignInState> =
        coreCall(context, "GET", "/api/signin/$id", null)
            .mapCatching { body -> signInStateFrom(JSONObject(body)) }

    /** Answers the current challenge (email code / TOTP / unblock / CAPTCHA / link). */
    suspend fun signInAnswer(context: Context, id: String, value: String): Result<SignInState> =
        coreCall(context, "POST", "/api/signin/$id",
            JSONObject().put("value", value).toString(),
        ).mapCatching { body -> signInStateFrom(JSONObject(body)) }

    suspend fun signInCancel(context: Context, id: String): Result<Boolean> =
        coreCall(context, "DELETE", "/api/signin/$id", null).map { true }

    /** Accounts in priority order (status + usage straight from the core). */
    suspend fun listAccounts(context: Context): Result<List<AccountRow>> =
        coreCall(context, "GET", "/api/accounts", null).mapCatching { body ->
            val arr = when {
                body.isBlank() -> JSONArray()
                JSONObject(body).has("accounts") -> JSONObject(body).getJSONArray("accounts")
                else -> JSONArray(body)
            }
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                AccountRow(
                    id = o.optString("id"),
                    email = o.optString("email").ifBlank { o.optString("name") },
                    status = o.optString("status"),
                    active = o.optBoolean("active"),
                    enabled = o.optBoolean("enabled"),
                    usedPercent = o.optDouble("used_percent", 0.0),
                    usageKnown = o.optJSONObject("usage") != null,
                    unlimited = o.optJSONObject("usage")?.optBoolean("unlimited") == true,
                )
            }
        }

    suspend fun activateAccount(context: Context, id: String): Result<Boolean> =
        coreCall(context, "POST", "/api/accounts/$id/activate", "{}").map { true }

    suspend fun removeAccount(context: Context, id: String): Result<Boolean> =
        coreCall(context, "DELETE", "/api/accounts/$id", null).map { true }

    /** The core's exit probe runs through Mozilla, not this excluded app's physical route. */
    suspend fun readExitIp(context: Context): Result<IpInfo> =
        coreCall(context, "GET", "/api/status", null).mapCatching { body ->
            val exit = JSONObject(body).optJSONObject("exit") ?: error("Mozilla exit IP not available yet")
            val v4 = exit.optString("ipv4")
            val v6 = exit.optString("ipv6")
            check(v4.isNotBlank() || v6.isNotBlank()) { "Mozilla exit IP not available yet" }
            val country = exit.optString("country_code")
            val name = exit.optString("country_name")
            IpInfo(
                ip = v4.ifBlank { v6 }, ipV4 = v4, ipV6 = v6,
                countryCode = country, countryName = name, city = exit.optString("city"),
                v4CountryCode = if (v4.isNotBlank()) country else "",
                v6CountryCode = if (v6.isNotBlank()) country else "",
                v4CountryName = if (v4.isNotBlank()) name else "",
                v6CountryName = if (v6.isNotBlank()) name else "",
                updatedAtEpochMs = System.currentTimeMillis(),
            )
        }

    /** Engine phase: `waiting` + `no_accounts` means an account must be added. */
    suspend fun engineState(context: Context): Result<Pair<String, String>> =
        coreCall(context, "GET", "/api/status", null).mapCatching { body ->
            val state = JSONObject(body).optJSONObject("state") ?: JSONObject()
            state.optString("phase") to state.optString("code")
        }

    /** One authenticated call against the core's dashboard API. */
    private suspend fun coreCall(
        context: Context,
        method: String,
        path: String,
        body: String?,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            // The dashboard must work before the first connect too (account
            // sign-in, settings): boot the daemon on demand, proxy stays off.
            check(ensureCore(context, on = false)) { "Mozilla core failed to start" }
            // Startup is asynchronous; the dashboard address/token may not exist yet.
            var address = ""
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (address.isBlank() && SystemClock.elapsedRealtime() < deadline) {
                address = mobile.Mobile.dashboardAddress()
                if (address.isBlank()) delay(100)
            }
            check(address.isNotBlank()) { "core dashboard is not running" }
            val token = File(dataDir(context), "local-api.token").takeIf { it.exists() }
                ?.readText()?.trim().orEmpty()
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
            val builder = Request.Builder().url("http://$address$path")
            if (token.isNotEmpty()) builder.header("X-Local-Token", token)
            when (method) {
                "POST" -> builder.post((body ?: "{}").toRequestBody("application/json".toMediaType()))
                "PUT" -> builder.put((body ?: "{}").toRequestBody("application/json".toMediaType()))
                "DELETE" -> builder.delete((body ?: "{}").toRequestBody("application/json".toMediaType()))
                else -> builder.get()
            }
            client.newCall(builder.build()).execute().use { r ->
                val payload = r.body?.string().orEmpty()
                if (!r.isSuccessful) error("HTTP ${r.code}: ${payload.take(160)}")
                payload
            }
        }.onFailure {
            AppLog.warn(LogCategory.MOZILLA, "$method $path failed: ${it.message}")
        }
    }

    override fun onPhysicalNetworkChanged(online: Boolean) {
        runCatching {
            if (mobile.Mobile.running()) mobile.Mobile.networkChanged(online)
        }.onFailure { AppLog.warn(LogCategory.MOZILLA, "networkChanged($online) failed: ${it.message}") }
    }

    override suspend fun applyPolicy(policy: GlobalVpnPolicy, restartIfNeeded: Boolean) {
        withContext(Dispatchers.IO) {
            val ctx = appContext() ?: return@withContext
            removeLegacyBlockingDns(ctx)
            val path = if (policy.blockAds) AdBlockRepository.exportEffectiveDomainList(ctx) else ""
            mobile.Mobile.setAimobixAdBlock(path, policy.blockAds)
            applyCustomDns(policy)
        }
    }

    /** Selects the user's resolver in the core. True when one is active. */
    private fun applyCustomDns(policy: GlobalVpnPolicy): Boolean {
        val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
        val endpoint = when (mode) {
            DnsMode.DOH -> endpoints.firstOrNull().orEmpty()
            DnsMode.DOT -> endpoints.firstOrNull()?.let { "tls://$it" }.orEmpty()
            // Port 53 cannot enter Mozilla's proxy: the core uses the operator's DoH for
            // well-known public addresses and asks any other address directly.
            DnsMode.IPV4, DnsMode.IPV6 -> endpoints.takeIf { it.isNotEmpty() }
                ?.joinToString(",", prefix = "udp:").orEmpty()
            else -> ""
        }
        mobile.Mobile.setAimobixDNS(endpoint)
        return endpoint.isNotEmpty()
    }

    /**
     * Mapped DNS answers with placeholder addresses and lets Mozilla resolve names at the exit,
     * which would bypass the chosen resolver. Drop that section so real queries reach the core.
     */
    private fun withoutMappedDns(context: Context, configPath: String): String {
        var skipping = false
        val lines = File(configPath).readLines(Charsets.UTF_8).filter { line ->
            if (!line.startsWith(" ")) skipping = line.trim() == "mapdns:"
            !skipping
        }
        val target = File(context.noBackupFilesDir, "aimobix-mozilla-dns-hev.yml")
        target.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        return target.absolutePath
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
    ) = startWithRelay(vpnService, createBuilder, policy, null)

    internal suspend fun startWithRelay(
        vpnService: VpnService,
        createBuilder: () -> VpnService.Builder,
        policy: GlobalVpnPolicy,
        relay: io.aimobix.vpn.engine.googlescript.GoogleScriptProxy?,
    ) = withContext(Dispatchers.IO) {
        val context = vpnService.applicationContext
        if (!ensureCore(context, on = false)) {
            throw IllegalStateException("Mozilla core failed to start")
        }
        if (Tun2Socks.running) {
            // Recovery/restart path: never stack a second bridge on a live TUN.
            runCatching { Tun2Socks.stop() }
        }
        // A previous attempt may have left its descriptor behind even if the worker exited.
        tunDescriptor?.close()
        tunDescriptor = null

        // No usable account -> refuse BEFORE the TUN comes up. A TUN whose core
        // is waiting blackholes all traffic; that must never look connected.
        run {
            var phase = ""
            var code = ""
            val settleDeadline = SystemClock.elapsedRealtime() + 6_000
            while (SystemClock.elapsedRealtime() < settleDeadline) {
                val st = engineState(context).getOrNull() ?: break
                phase = st.first
                code = st.second
                if (phase.isNotEmpty() && phase != "starting") break
                delay(400)
            }
            if (phase == "waiting" && (code == "no_accounts" || code == "no_usable_account")) {
                throw IllegalStateException(
                    "Mozilla needs a signed-in account: add one in Method Settings (no usable account)",
                )
            }
        }

        val selected = selectedTag(context)
        removeLegacyBlockingDns(context)
        val blocklistPath = if (policy.blockAds) AdBlockRepository.exportEffectiveDomainList(context) else ""
        mobile.Mobile.setAimobixAdBlock(blocklistPath, policy.blockAds)
        val customDns = applyCustomDns(policy)
        applyNetworkSettings(context, policy.mozillaSettings)
        applyLocation(context, selected)
        mobile.Mobile.setOn(true)
        mobile.Mobile.connect()
        started.set(true)
        ConnectTrace.record("Mozilla connect requested (location=$selected)")

        val mtu = mobile.Mobile.tunMTU().takeIf { it > 0 } ?: 1400
        val coreConfigPath = mobile.Mobile.tunConfig(mtu)
            ?: throw IllegalStateException("Mozilla core did not produce a TUN config")
        val basePath = if (customDns) withoutMappedDns(context, coreConfigPath) else coreConfigPath
        val configPath = if (relay == null) basePath else {
            val merged = relay.bridge.attachTo(File(basePath).readText(), relay.port)
            File(context.noBackupFilesDir, "aimobix-hybrid.yml").apply { writeText(merged) }.absolutePath
        }

        val builder = createBuilder()
            .setSession("Aimobix")
            .setMtu(mtu)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            // Without mapped DNS the address only needs to route into the TUN; the core
            // answers port 53 itself, whatever the destination.
            .addDnsServer(if (customDns) "1.1.1.1" else "172.19.0.2")
            .addAddress("fdfe:dcba:9876::1", 126)
            .addRoute("::", 0)
        applyApps(builder, policy, context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false) // metered=false -> system VPN is never a metered network
        }

        val tun = builder.establish()
            ?: throw IllegalStateException("VPN permission was revoked before TUN establishment")
        try {
            if (!Tun2Socks.start(configPath, tun)) {
                throw IllegalStateException("Mozilla TUN bridge (hev-socks5-tunnel) did not start")
            }
            // Keep the descriptor alive for as long as the native worker uses its fd.
            tunDescriptor = tun
        } catch (t: Throwable) {
            runCatching { tun.close() }
            throw t
        }
        tunUp = true
        ConnectTrace.record("Mozilla TUN up (mtu=$mtu, config=$configPath)")

        // The core connects asynchronously; the session deadline in AimobixVpnService
        // bounds this loop, with our own guard as a second fence.
        val deadline = SystemClock.elapsedRealtime() + 90_000
        var lastError = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!mobile.Mobile.running()) {
                throw IllegalStateException("Mozilla core stopped unexpectedly")
            }
            val exit = runCatching { mobile.Mobile.exitCountry() }.getOrDefault("")
            if (exit.length == 2) {
                lastExit = exit
                ConnectTrace.record("Mozilla connected (exit=$exit)")
                startTunnelPing(configPath)
                return@withContext
            }
            if (!mobile.Mobile.isOn() && !mobile.Mobile.connectPending()) {
                val err = mobile.Mobile.lastError().ifBlank { "connection was given up" }
                throw IllegalStateException("Mozilla: $err")
            }
            val err = mobile.Mobile.lastError()
            if (err.isNotBlank() && err != lastError) {
                lastError = err
                ConnectTrace.record("Mozilla core: $err")
            }
            delay(250)
        }
        val err = mobile.Mobile.lastError()
        throw IllegalStateException(
            if (err.isNotBlank()) "Mozilla: $err" else "Mozilla connect timed out",
        )
    }

    private fun applyApps(builder: VpnService.Builder, policy: GlobalVpnPolicy, context: Context) {
        val self = context.packageName
        // The core's outbound sockets must never loop back into its own VPN.
        builder.addDisallowedApplication(self)
        for (pkg in policy.effectiveExcludedPackages(self)) {
            runCatching { builder.addDisallowedApplication(pkg) }
                .onFailure { AppLog.warn(LogCategory.MOZILLA, "excluded app $pkg missing") }
        }
    }

    /** Probe the core's authenticated loopback TUN listener, not the excluded app route. */
    private fun startTunnelPing(configPath: String) {
        pingJob?.cancel()
        val config = runCatching { File(configPath).readText(Charsets.UTF_8) }.getOrNull() ?: return
        val section = config.substringAfter("socks5:\n", "").substringBefore("\nmapdns:")
        fun value(key: String): String? = section.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim()?.removeSurrounding("'")
        if (value("address") != "127.0.0.1") return
        val port = value("port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        val username = value("username")?.takeIf { it.isNotEmpty() } ?: return
        val password = value("password")?.takeIf { it.isNotEmpty() } ?: return
        pingJob = pingScope.launch {
            while (isActive && started.get()) {
                val ping = runCatching {
                    io.aimobix.vpn.engine.tor.TorSocksProbe.measure(port, 12_000, username, password)
                }.getOrDefault(-1L)
                if (isActive && started.get()) VpnStateBus.updatePingMs(ping)
                delay(30_000)
            }
        }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        pingJob?.cancel()
        pingJob = null
        runCatching { Tun2Socks.stop() }
            .onSuccess { ConnectTrace.record("Mozilla TUN bridge stopped") }
            .onFailure { AppLog.warn(LogCategory.MOZILLA, "tun bridge stop: ${it.message}") }
        runCatching { tunDescriptor?.close() }
            .onFailure { AppLog.warn(LogCategory.MOZILLA, "tun close: ${it.message}") }
        tunDescriptor = null
        runCatching {
            if (mobile.Mobile.running()) {
                mobile.Mobile.stopTun()
                mobile.Mobile.setOn(false)
            }
        }
        runCatching { mobile.Mobile.setAimobixAdBlock("", false) }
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
        // Persist offline; the next connection applies the choice.
        if (tunUp) ConnectTrace.record("Mozilla location saved; reconnect to apply")
        publish()
    }

    override fun selectedServerTag(): String {
        val ctx = appContext() ?: return "fastest"
        return selectedTag(ctx)
    }

    override fun isRunning(): Boolean = tunUp && runCatching { mobile.Mobile.running() }.getOrDefault(false)

    override fun currentLocation(): String {
        val exit = runCatching { mobile.Mobile.exitCountry() }.getOrDefault("")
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
        private const val KEY_SNI_PROXY = "sni_upstream"
        private const val KEY_WARP_SNI = "sni_warp"
        private const val KEY_PUSHED_BLOCKING_DNS = "pushed_blocking_dns"

        /** Filtering DoH resolver: ads, trackers and malware, no content filters. */
        private const val BLOCKING_DOH = "https://dns.adguard-dns.com/dns-query"
    }
}
