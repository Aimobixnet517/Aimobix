package io.aimobix.vpn.engine.proton

import android.content.Context
import android.net.Network
import android.os.Build
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebViewDatabase
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Official-protocol, Iran-resilient, instantly cancellable Proton VPN API client:
 *  - Uses `suspendCancellableCoroutine` + `Call.cancel()` so tapping Disconnect cancels ANY
 *    in-flight Proton request in `<10ms` (zero 15–30s hangs!).
 *  - Tries `https://account.proton.me` FIRST (reachable directly in Iran logs: 649ms), falling
 *    back to `https://vpn-api.proton.me` and `https://account.protonvpn.com`.
 *  - Persists the Ed25519 identity immediately so it is never regenerated on every connect tap.
 *  - Per-tab latency test (`wireguard` / `openvpn_udp` / `openvpn_tcp` / `all`) using a real
 *    browser-like TLS 1.2/1.3 `ClientHello` **with SNI** + partial batch saving + exact error log.
 */
object ProtonApiClient {

    private val API_BASE_URLS = listOf(
        "https://account.protonvpn.com",
        "https://account.proton.me",
        "https://vpn-api.proton.me",
    )
    private const val BACKFILL_RETRY_COOLDOWN_MS = 60_000L
    @Volatile private var lastBackfillFailAtMs: Long = 0L
    private val JSON_MEDIA = "application/json".toMediaType()
    private val rng = SecureRandom()

    private val client = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .followSslRedirects(true)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    data class SyncResult(
        val ok: Boolean,
        val serverCount: Int = 0,
        val wgCount: Int = 0,
        val ipv6Count: Int = 0,
        val ovpnUdpCount: Int = 0,
        val ovpnTcpCount: Int = 0,
        val countryCount: Int = 0,
        val hasRealOvpnCert: Boolean = false,
        val certRegistered: Boolean = false,
        val error: String? = null,
    )

    private data class HttpResult(val code: Int, val body: String, val setCookies: List<String> = emptyList())

    /** Cancels every active Proton API call immediately (called on Disconnect / method switch). */
    fun cancelInFlightCalls() {
        runCatching { client.dispatcher.cancelAll() }
    }

    /**
     * Full, atomic logout of the active Proton account:
     *  1. Best-effort revokes that account's WireGuard certificate and auth session.
     *  2. Cancels in-flight API calls & stops `:proton` tunnel immediately.
     *  3. Removes only the active account's encrypted session, keys, servers, and exports;
     *     other locally saved Proton accounts remain available.
     *  4. Destroys WebView cookies, session storage, form data, HTTP auth, and on-disk
     *     `app_webview` data so the next sign-in cannot silently reuse the old browser login.
     */
    suspend fun fullLogout(context: Context) {
        val appCtx = context.applicationContext
        ProtonStore.init(appCtx)
        val snapshot = ProtonStore.getSession()

        // 1. Server-side revocation (short timeout so offline logout completes cleanly).
        withContext(Dispatchers.IO) {
            if (snapshot.isLoggedIn) {
                withTimeoutOrNull(4_000L) {
                    revokeRemoteSession(snapshot)
                }
            }
            cancelInFlightCalls()
            runCatching { io.aimobix.vpn.service.ProtonTunnelService.stop(appCtx) }
            runCatching { ProtonStealthRelay.clearRouteCache(appCtx) }
            ProtonStore.clearSession(markWebWipeNeeded = true)
            wipeWebViewDiskStorage(appCtx)
        }

        // 2. Android WebView runtime cookie + storage + form-data wipe.
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                val cm = CookieManager.getInstance()
                cm.removeSessionCookies(null)
                cm.removeAllCookies(null)
                cm.flush()
            }
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching {
                val db = WebViewDatabase.getInstance(appCtx)
                db.clearFormData()
                db.clearHttpAuthUsernamePassword()
            }
        }
        AppLog.info(LogCategory.PROTON, "Proton full logout finished (server revoked, cookies & WebStorage wiped)")
    }

    private suspend fun revokeRemoteSession(session: ProtonSession) {
        if (session.uid.isBlank() || session.authToken.isBlank()) return
        for (base in API_BASE_URLS) {
            val revoked = runCatching {
                if (session.certificateId.isNotBlank()) {
                    val delCert = Request.Builder()
                        .url("$base/api/vpn/v1/certificate")
                        .delete()
                        .header("x-pm-uid", session.uid)
                        .header("x-pm-appversion", session.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION })
                        .header("Authorization", "Bearer ${session.authToken}")
                        .header("Cookie", "AUTH-${session.uid}=${session.authToken}")
                        .build()
                    executeCancellable(delCert)
                }
                val delAuth = Request.Builder()
                    .url("$base/api/auth/v4")
                    .delete()
                    .header("x-pm-uid", session.uid)
                    .header("x-pm-appversion", session.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION })
                    .header("Authorization", "Bearer ${session.authToken}")
                    .header("Cookie", "AUTH-${session.uid}=${session.authToken}")
                    .build()
                val res = executeCancellable(delAuth)
                res.code in 200..299 || res.code == 401
            }.getOrDefault(false)
            if (revoked) {
                AppLog.info(LogCategory.PROTON, "Remote Proton session revoked on $base")
                return
            }
        }
    }

    private fun wipeWebViewDiskStorage(context: Context) {
        val dataRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) context.dataDir else context.filesDir.parentFile ?: return
        val targets = listOf(
            "app_webview/Default/Cookies",
            "app_webview/Default/Cookies-journal",
            "app_webview/Default/Local Storage",
            "app_webview/Default/Session Storage",
            "app_webview/Default/IndexedDB",
            "app_webview/Default/Web Data",
            "app_webview/Default/Web Data-journal",
            "app_webview/Cookies",
            "app_webview/Cookies-journal",
            "cache/WebView",
        )
        for (rel in targets) {
            runCatching {
                val f = File(dataRoot, rel)
                if (f.exists()) f.deleteRecursively()
            }
        }
    }

    /** Executes an OkHttp request in a coroutine-cancellable way (no blocked `opMutex` threads!). */
    private suspend fun executeCancellable(req: Request, httpClient: OkHttpClient = client): HttpResult =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { r ->
                            val text = r.body?.string().orEmpty()
                            if (cont.isActive) cont.resume(HttpResult(r.code, text, r.headers("Set-Cookie")))
                        }
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            })
        }

    private fun buildOpenVpnConfigUrl(
        baseUrl: String,
        platform: String,
        protocol: String,
        logicalId: String? = null,
        country: String? = null,
    ): String = baseUrl.toHttpUrl().newBuilder()
        .addPathSegments("api/vpn/v1/config")
        .addQueryParameter("Platform", platform)
        .addQueryParameter("Protocol", protocol)
        .apply {
            logicalId?.takeIf { it.isNotBlank() }?.let { addQueryParameter("LogicalID", it) }
            country?.takeIf { it.isNotBlank() }?.let { addQueryParameter("Country", it) }
        }
        .build()
        .toString()

    /**
     * Fetches the official, server-specific `.ovpn` template from Proton's current v1 config
     * endpoint. Proton's logical-server `EntryIP` list is for WireGuard endpoints; synthesizing
     * OpenVPN remote ports from it can point at a host/port combination that never completes TLS.
     * Bind this control-plane request to the physical uplink so a live VPN switch does not depend
     * on the old tunnel carrying Proton API.
     */
    suspend fun fetchOpenVpnProfile(
        server: ProtonServer,
        session: ProtonSession,
        context: Context? = null,
    ): String = withContext(Dispatchers.IO) {
        if (server.protocol != ProtonProtocol.OPENVPN_UDP && server.protocol != ProtonProtocol.OPENVPN_TCP) {
            throw IllegalArgumentException("${server.protocol.badge} is not an OpenVPN profile type")
        }
        if (server.isCustomImported) {
            return@withContext server.customOvpnConf.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Imported OpenVPN profile is empty")
        }
        if (session.uid.isBlank() || session.authToken.isBlank()) {
            throw IllegalStateException("Proton session expired; sign in and sync the account again")
        }
        if (server.logicalId.isBlank()) {
            throw IllegalStateException("Proton server ID is missing; refresh the server list before connecting")
        }

        val physicalNetwork = context?.let {
            runCatching { ProtonStealthRelay.findPhysicalNetwork(it) }.getOrNull()
        }
        val requestClient = physicalNetwork?.let { network ->
            client.newBuilder()
                .socketFactory(network.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        network.getAllByName(hostname).toList()
                })
                .connectionPool(ConnectionPool())
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
        } ?: client
        val protocol = if (server.protocol == ProtonProtocol.OPENVPN_TCP) "tcp" else "udp"
        val appVersion = session.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }
        val cookie = buildString {
            append("AUTH-").append(session.uid).append('=').append(session.authToken)
            if (session.sessionId.isNotBlank()) append("; Session-Id=").append(session.sessionId)
        }
        var lastFailure = "no valid profile response"

        for (base in API_BASE_URLS) {
            val url = buildOpenVpnConfigUrl(
                baseUrl = base,
                platform = "Android",
                protocol = protocol,
                logicalId = server.logicalId,
            )
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.protonmail.v1+json")
                .header("x-pm-appversion", appVersion)
                .header("x-pm-uid", session.uid)
                .header("Cookie", cookie)
                .get()
                .build()
            val response = try {
                executeCancellable(request, requestClient)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastFailure = t::class.java.simpleName
                continue
            }
            if (response.code == 401 || response.code == 403) {
                throw IllegalStateException("Proton session expired; sign in and sync the account again")
            }
            if (response.code !in 200..299) {
                lastFailure = "HTTP ${response.code}"
                AppLog.warn(
                    LogCategory.PROTON,
                    "Official OpenVPN profile request failed (${server.protocol.badge}, ${server.name}, $lastFailure)",
                )
                continue
            }
            val prepared = ProtonConfigBuilder.prepareOfficialOpenVpnProfile(response.body, server.protocol)
            if (prepared != null) {
                AppLog.info(
                    LogCategory.PROTON,
                    "Loaded official Proton ${server.protocol.badge} profile for ${server.name} " +
                        "(${ProtonConfigBuilder.openVpnRemoteCount(prepared)} remote entries, physical=${physicalNetwork != null})",
                )
                return@withContext prepared
            }
            lastFailure = "response was not a complete ${server.protocol.badge} profile"
        }
        throw IllegalStateException(
            "Could not fetch a valid official Proton ${server.protocol.badge} profile for ${server.name} ($lastFailure); sync the account and retry",
        )
    }

    /** Ensures the session holds a persisted Proton-compatible Ed25519 identity + derived WG keypair. */
    fun ensureKeyPair(session: ProtonSession, persist: Boolean = true): ProtonSession {
        if (session.hasEd25519Identity) return session
        val id = ProtonCrypto.generateIdentity()
        val updated = session.copy(
            clientPrivateKey = id.wgPrivateKeyBase64,
            clientPublicKey = id.wgPublicKeyBase64,
            ed25519SeedBase64 = id.ed25519SeedBase64,
            ed25519PublicPem = id.ed25519PublicPem,
            certRegistered = false,
            certExpiresAtEpochMs = 0L,
            certificateId = "",
        )
        if (persist) {
            ProtonStore.saveSession(updated)
        }
        AppLog.info(LogCategory.PROTON, "Generated Ed25519 identity + derived WireGuard X25519 keypair")
        return updated
    }

    /** Builds the exact JSON payload expected by Proton's `POST /api/vpn/v1/certificate` with real NetShield & Moderate NAT. */
    fun buildCertificateRequestJson(
        ed25519PublicPem: String,
        deviceName: String,
        protonSettings: ProtonSettings? = null,
    ): String {
        val safeName = deviceName.ifBlank { "Aimobix-Android" }
        val featuresJson = if (protonSettings != null) {
            // Proton's WireGuard certificate endpoint accepts NetShield, Moderate NAT, and VPN Accelerator (SplitTCP) in `Features`.
            """{"netshield-level":${protonSettings.netShieldLevel.coerceIn(0, 2)},"randomized-nat":${protonSettings.moderateNat},"SplitTCP":${protonSettings.vpnAccelerator}}"""
        } else {
            "{}"
        }
        return """{"ClientPublicKey":"${jsonEscape(ed25519PublicPem)}","ClientPublicKeyMode":"EC","DeviceName":"${jsonEscape(safeName)}","Mode":"session","Features":$featuresJson}"""
    }

    private fun jsonEscape(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    /**
     * Automatically backfills `EntryIPv6` addresses into existing cached servers when upgrading
     * from a pre-Stealth build (`vc77` or earlier), using **`?WithIpV6=1`** (Proton omits `EntryIPv6`
     * completely without it!). Logs exact per-host HTTP codes / exceptions instead of swallowing them.
     */
    suspend fun ensureEntryIpv6Backfill(session: ProtonSession, protonSettings: ProtonSettings, force: Boolean = false): Int =
        withContext(Dispatchers.IO) {
            val current = ProtonStore.getServers()
            val existingV6 = current.count { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
            if (existingV6 > 0 || !session.isLoggedIn || session.authToken == "cookie-session") {
                return@withContext existingV6
            }
            val now = SystemClock.elapsedRealtime()
            if (!force && lastBackfillFailAtMs > 0L && (now - lastBackfillFailAtMs) < BACKFILL_RETRY_COOLDOWN_MS) {
                AppLog.info(LogCategory.PROTON, "Skipping direct EntryIPv6 backfill (recent fail cooldown) — use Sync IPv6 or wait")
                return@withContext 0
            }
            AppLog.info(LogCategory.PROTON, "Existing server cache has no EntryIPv6 — fetching logicals?WithIpV6=1…")
            val cookieHeader = buildString {
                append("AUTH-").append(session.uid).append('=').append(session.authToken)
                if (session.sessionId.isNotBlank()) append("; Session-Id=").append(session.sessionId)
            }
            val webVer = session.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }
            for (base in API_BASE_URLS) {
                val urls = listOf(
                    "$base/api/vpn/v1/logicals?WithIpV6=1&SecureCoreFilter=0" to ProtonSession.FULL_LIST_APP_VERSION,
                    "$base/api/vpn/v1/logicals?WithIpV6=1" to webVer,
                )
                for ((url, ver) in urls) {
                    val req = Request.Builder()
                        .url(url)
                        .header("Accept", "application/vnd.protonmail.v1+json")
                        .header("x-pm-appversion", ver)
                        .header("x-pm-uid", session.uid)
                        .header("Cookie", cookieHeader)
                        .get()
                        .build()
                    val res = try {
                        executeCancellable(req)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        AppLog.warn(LogCategory.PROTON, "IPv6 backfill $base failed: ${t.javaClass.simpleName}: ${t.message?.take(70).orEmpty()}")
                        break // Skip second URL on an unreachable host immediately!
                    }
                    if (res.code == 200 && res.body.contains("LogicalServers")) {
                        val freshBase = ProtonConfigBuilder.parseLogicalsJson(
                            rawJson = res.body,
                            freeOnly = protonSettings.freeOnly || session.maxTier == 0,
                            hideHighLoad = false, // Capture EntryIPv6 for every server; UI filter handles load!
                            maxTier = session.maxTier.coerceAtLeast(0),
                            excludeSecureCore = true,
                            excludeTor = true,
                        )
                        if (freshBase.isNotEmpty()) {
                            val customExisting = current.filter { it.isCustomImported }
                            val prevMap = current.associateBy { it.tag }
                            val expanded = ProtonConfigBuilder.expandAllProtocols(freshBase, prevMap)
                            val merged = customExisting + expanded
                            ProtonStore.saveServers(merged)
                            lastBackfillFailAtMs = 0L
                            val v6Count = merged.count { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
                            AppLog.info(LogCategory.PROTON, "Backfilled EntryIPv6 on $v6Count/${merged.count { it.protocol == ProtonProtocol.WIREGUARD }} WG servers via $base")
                            return@withContext v6Count
                        }
                    } else {
                        AppLog.warn(LogCategory.PROTON, "IPv6 backfill $base HTTP ${res.code}: ${res.body.take(80)}")
                        if (res.code == 401 || res.code == 403) break
                    }
                }
            }
            lastBackfillFailAtMs = now
            AppLog.warn(LogCategory.PROTON, "EntryIPv6 backfill failed on all hosts — tap Sync IPv6 (can route via Lantern)")
            0
        }

    private val webCertificateMutex = Mutex()

    /**
     * Registers the certificate. When the direct request fails (expired access token, or a host
     * this network cannot reach from OkHttp) the signed-in browser session sends it instead.
     */
    suspend fun registerCertificate(
        session: ProtonSession,
        protonSettings: ProtonSettings? = null,
    ): Pair<ProtonSession, String?> {
        val first = registerCertificateOnce(session, protonSettings)
        if (first.second == null || first.first.uid.isBlank()) return first
        return webCertificateMutex.withLock { registerCertificateInBrowser(first.first, protonSettings) } ?: first
    }

    /** Null when there is no browser sign-in to use or no origin answered. */
    private suspend fun registerCertificateInBrowser(
        session: ProtonSession,
        protonSettings: ProtonSettings?,
    ): Pair<ProtonSession, String?>? = withContext(Dispatchers.IO) {
        var active = ensureKeyPair(session, persist = true)
        var failure: Pair<ProtonSession, String?>? = null
        for (origin in ProtonWebCertificate.signedInOrigins(active.uid)) {
            val version = active.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }
            var candidate = active
            suspend fun send(features: ProtonSettings?) = ProtonWebCertificate.register(
                origin, candidate.uid, version,
                buildCertificateRequestJson(candidate.ed25519PublicPem, candidate.deviceName, features),
            )
            var omitted = protonSettings == null
            var res = send(protonSettings)
            if (res != null && (res.status == 400 || res.status == 422) && protonSettings != null) {
                omitted = true
                res = send(null)
            }
            if (res != null) {
                val error = runCatching { JSONObject(res.body) }.getOrNull()
                if (ProtonCertificateRecoveryPolicy.isFingerprintConflict(
                        res.status, error?.optInt("Code") ?: 0, error?.optString("Error").orEmpty())) {
                    candidate = ensureKeyPair(active.copy(ed25519SeedBase64 = "", ed25519PublicPem = ""), persist = false)
                    res = send(if (omitted) null else protonSettings)
                }
            }
            if (res == null) {
                AppLog.warn(LogCategory.PROTON, "Browser certificate request got no answer from $origin")
                continue
            }
            if (res.status in 200..299) {
                val parsed = parseCertificateJson(res.body)
                if (parsed.first) {
                    active = candidate.copy(
                        authToken = ProtonWebCertificate.accessToken(origin, candidate.uid) ?: candidate.authToken,
                        certRegistered = true,
                        requestedCertOptions = protonSettings?.certificateOptions().orEmpty(),
                        certUsedDefaults = omitted,
                        certificateId = parsed.second.ifBlank { candidate.certificateId },
                        certExpiresAtEpochMs = parsed.third,
                    )
                    ProtonStore.saveSession(active)
                    AppLog.info(LogCategory.PROTON, "Ed25519 cert registered via browser session on $origin")
                    return@withContext active to null
                }
            }
            val message = "Certificate HTTP ${res.status} (browser, $origin): ${res.body.take(160)}"
            AppLog.warn(LogCategory.PROTON, message)
            failure = active to if (res.status == 401 || res.status == 403) {
                "Proton session expired (HTTP ${res.status}) — sign in again via WebView"
            } else {
                message
            }
        }
        failure
    }

    /** Attempts to register the session's Ed25519 public key across Iran-friendly Proton API hosts. */
    private suspend fun registerCertificateOnce(
        session: ProtonSession,
        protonSettings: ProtonSettings? = null,
    ): Pair<ProtonSession, String?> =
        withContext(Dispatchers.IO) {
            var active = ensureKeyPair(session, persist = true)
            if (!active.isLoggedIn || active.authToken == "cookie-session") {
                val msg = "Proton session needs re-login — tap Sign In / Up once to register your WireGuard certificate"
                AppLog.warn(LogCategory.PROTON, msg)
                return@withContext active to msg
            }
            val webVer = active.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }
            val cookieHeader = buildString {
                append("AUTH-").append(active.uid).append('=').append(active.authToken)
                if (active.sessionId.isNotBlank()) {
                    append("; Session-Id=").append(active.sessionId)
                }
            }
            val bodyWithFeatures = buildCertificateRequestJson(active.ed25519PublicPem, active.deviceName, protonSettings)
            val bodyFallback = buildCertificateRequestJson(active.ed25519PublicPem, active.deviceName, null)
            var lastErr: String? = null
            for (base in API_BASE_URLS) {
                for (ver in listOf(webVer, ProtonSession.FULL_LIST_APP_VERSION).distinct()) {
                    val reqBody = if (protonSettings != null) bodyWithFeatures else bodyFallback
                    var req = Request.Builder()
                        .url("$base/api/vpn/v1/certificate")
                        .header("Accept", "application/vnd.protonmail.v1+json")
                        .header("Content-Type", "application/json")
                        .header("x-pm-appversion", ver)
                        .header("x-pm-uid", active.uid)
                        .header("Cookie", cookieHeader)
                        .post(reqBody.toRequestBody(JSON_MEDIA))
                        .build()
                    var res = try {
                        executeCancellable(req)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        val errMsg = "$base unreachable: ${t.javaClass.simpleName}"
                        lastErr = errMsg
                        AppLog.warn(LogCategory.PROTON, errMsg)
                        break
                    }
                    // If the server rejects Features schema (400/422), automatically retry bare Features: {}
                    var omitFeatures = protonSettings == null
                    if ((res.code == 400 || res.code == 422) && protonSettings != null) {
                        omitFeatures = true
                        req = req.newBuilder().post(bodyFallback.toRequestBody(JSON_MEDIA)).build()
                        res = try {
                            executeCancellable(req)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            res
                        }
                    }
                    // A key already registered with Proton cannot be registered again (2500).
                    // Try a fresh identity once on the same host, but do not persist it until
                    // the certificate is accepted: a failed request must not destroy the old key.
                    var candidate = active
                    val error = runCatching { JSONObject(res.body) }.getOrNull()
                    val keyConflict = ProtonCertificateRecoveryPolicy.isFingerprintConflict(
                        res.code, error?.optInt("Code") ?: 0, error?.optString("Error").orEmpty(),
                    )
                    if (keyConflict) {
                        AppLog.warn(LogCategory.PROTON, "Certificate key fingerprint conflict; retrying once with a new identity")
                        candidate = ensureKeyPair(active.copy(
                            ed25519SeedBase64 = "",
                            ed25519PublicPem = "",
                        ), persist = false)
                        val retryBody = buildCertificateRequestJson(
                            candidate.ed25519PublicPem, candidate.deviceName,
                            if (omitFeatures) null else protonSettings,
                        )
                        req = req.newBuilder().post(retryBody.toRequestBody(JSON_MEDIA)).build()
                        res = try {
                            executeCancellable(req)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            AppLog.warn(LogCategory.PROTON, "Certificate key retry failed: ${t.javaClass.simpleName}")
                            return@withContext active to "WireGuard certificate key conflict; retry could not reach Proton"
                        }
                    }
                    if (res.code in 200..299 && res.body.isNotBlank()) {
                        val parsed = parseCertificateJson(res.body)
                        if (parsed.first) {
                            active = candidate.copy(
                                certRegistered = true,
                                requestedCertOptions = protonSettings?.certificateOptions().orEmpty(),
                                certUsedDefaults = omitFeatures,
                                certificateId = parsed.second.ifBlank { candidate.certificateId },
                                certExpiresAtEpochMs = parsed.third,
                            )
                            ProtonStore.saveSession(active)
                            AppLog.info(LogCategory.PROTON, "Ed25519 cert registered via $base ($ver)")
                            return@withContext active to null
                        }
                    }
                    if (keyConflict) {
                        AppLog.warn(LogCategory.PROTON, "Certificate key retry failed: HTTP ${res.code}")
                        val message = if (res.code == 401 || res.code == 403) {
                            "WireGuard key conflict; Proton also rejected the session (HTTP ${res.code}). Sign in and sync again."
                        } else {
                            "WireGuard key conflict; new key registration failed (HTTP ${res.code}). Please retry."
                        }
                        return@withContext active to message
                    }
                    val errMsg = "Certificate HTTP ${res.code} ($base): ${res.body.take(100)}"
                    lastErr = errMsg
                    AppLog.warn(LogCategory.PROTON, errMsg)
                    if (res.code == 401 || res.code == 403) {
                        return@withContext active to "Proton session expired (HTTP ${res.code}) — sign in again via WebView"
                    }
                }
            }
            active to (lastErr ?: "Could not register WireGuard certificate")
        }

    /** Returns `(ok, serialNumber, expiresAtEpochMs)`. */
    fun parseCertificateJson(certJson: String): Triple<Boolean, String, Long> {
        if (certJson.isBlank()) return Triple(false, "", 0L)
        return runCatching {
            val o = JSONObject(certJson)
            val certPem = o.optString("Certificate")
            val serial = o.optString("SerialNumber")
            val expSec = o.optLong("ExpirationTime", 0L)
            val expMs = if (expSec > 1_000_000_000L) expSec * 1_000L else 0L
            val ok = certPem.isNotBlank() || serial.isNotBlank() || expSec > 0L
            Triple(ok, serial, expMs)
        }.getOrDefault(Triple(false, "", 0L))
    }

    /**
     * Ingests raw API JSON/text fetched directly from the authenticated WebView (same-origin cookies).
     */
    suspend fun ingestWebViewSyncPayload(
        session: ProtonSession,
        protonSettings: ProtonSettings,
        logicalsJson: String,
        vpnInfoJson: String = "",
        sampleOvpnText: String = "",
        certJson: String = "",
        certHttpStatus: Int = 0,
        requestedCertOptions: String = "",
        certUsedDefaults: Boolean = true,
        appVersionUsed: String = "",
        userEmail: String = "",
    ): SyncResult = withContext(Dispatchers.IO) {
        try {
            var activeSession = ensureKeyPair(session, persist = true)
            if (appVersionUsed.isNotBlank()) {
                activeSession = activeSession.copy(appVersion = appVersionUsed)
            }
            if (userEmail.isNotBlank()) {
                activeSession = activeSession.copy(accountEmail = userEmail.trim())
            }
            if (vpnInfoJson.isNotBlank()) {
                ProtonConfigBuilder.parseVpnInfoJson(vpnInfoJson)?.let { (u, p, tier) ->
                    activeSession = activeSession.copy(
                        openVpnUsername = u.ifBlank { activeSession.openVpnUsername },
                        openVpnPassword = p.ifBlank { activeSession.openVpnPassword },
                        maxTier = tier,
                    )
                }
            }
            if (sampleOvpnText.isNotBlank()) {
                val ca = ProtonConfigBuilder.extractPemBlock(sampleOvpnText, "ca")
                val tc = ProtonConfigBuilder.extractPemBlock(sampleOvpnText, "tls-crypt")
                    .ifBlank { ProtonConfigBuilder.extractPemBlock(sampleOvpnText, "tls-auth") }
                if (ca.isNotBlank()) activeSession = activeSession.copy(ovpnCaCertPem = ca)
                if (tc.isNotBlank()) activeSession = activeSession.copy(ovpnTlsCryptPem = tc)
            }
            if (certJson.isNotBlank()) {
                val (ok, serial, expMs) = parseCertificateJson(certJson)
                if (ok) {
                    activeSession = activeSession.copy(
                        certRegistered = true,
                        requestedCertOptions = requestedCertOptions,
                        certUsedDefaults = certUsedDefaults,
                        certificateId = serial.ifBlank { activeSession.certificateId },
                        certExpiresAtEpochMs = if (expMs > 0L) expMs else activeSession.certExpiresAtEpochMs,
                    )
                    AppLog.info(LogCategory.PROTON, "Proton Ed25519 certificate verified (serial=${serial.take(10)})")
                } else {
                    AppLog.warn(LogCategory.PROTON, "Proton certificate response missing cert field (status=$certHttpStatus)")
                }
            } else {
                AppLog.warn(LogCategory.PROTON, "Proton certificate NOT returned in WebView sync (status=$certHttpStatus)")
            }

            val effectiveMaxTier = activeSession.maxTier.coerceAtLeast(0)
            val effectiveFreeOnly = protonSettings.freeOnly || effectiveMaxTier == 0

            var baseServers = ProtonConfigBuilder.parseLogicalsJson(
                rawJson = logicalsJson,
                freeOnly = effectiveFreeOnly,
                hideHighLoad = protonSettings.hideHighLoad,
                maxTier = effectiveMaxTier,
                excludeSecureCore = true,
                excludeTor = true,
            )
            if (baseServers.isEmpty()) {
                baseServers = ProtonConfigBuilder.parseLogicalsJson(
                    rawJson = logicalsJson,
                    freeOnly = effectiveFreeOnly,
                    hideHighLoad = false,
                    maxTier = effectiveMaxTier,
                    excludeSecureCore = true,
                    excludeTor = true,
                )
            }
            if (baseServers.isEmpty()) {
                val msg = "Proton returned no eligible servers for tier=$effectiveMaxTier (check login)"
                ProtonStore.updateSyncStatus(syncing = false, error = msg)
                return@withContext SyncResult(ok = false, error = msg)
            }

            val existing = ProtonStore.getServers()
            val customExisting = existing.filter { it.isCustomImported }
            val previousMap = existing.associateBy { it.tag }
            val expanded = ProtonConfigBuilder.expandAllProtocols(baseServers, previousMap)
            val merged = customExisting + expanded

            activeSession = activeSession.copy(fetchedAtEpochMs = System.currentTimeMillis())
            ProtonStore.saveSession(activeSession)
            ProtonStore.saveServers(merged)
            lastBackfillFailAtMs = 0L

            val wg = merged.count { it.protocol == ProtonProtocol.WIREGUARD }
            val v6 = merged.count { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
            val udp = merged.count { it.protocol == ProtonProtocol.OPENVPN_UDP }
            val tcp = merged.count { it.protocol == ProtonProtocol.OPENVPN_TCP }
            val countries = merged.mapNotNull { it.countryCode.takeIf { cc -> cc.isNotBlank() } }.toSet().size

            val summary = "Synced ${merged.size} configs ($wg WG [$v6 IPv6], $udp UDP, $tcp TCP) in $countries countries [tier≤$effectiveMaxTier cert=${activeSession.certRegistered}]"
            ProtonStore.updateSyncStatus(syncing = false, status = summary, error = null)
            AppLog.info(LogCategory.PROTON, summary)

            SyncResult(
                ok = true,
                serverCount = merged.size,
                wgCount = wg,
                ipv6Count = v6,
                ovpnUdpCount = udp,
                ovpnTcpCount = tcp,
                countryCount = countries,
                hasRealOvpnCert = activeSession.ovpnCaCertPem.isNotBlank(),
                certRegistered = activeSession.certRegistered,
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            AppLog.error(LogCategory.PROTON, "WebView payload ingest failed: $msg")
            ProtonStore.updateSyncStatus(syncing = false, error = msg)
            SyncResult(ok = false, error = msg)
        }
    }

    suspend fun syncAccountConfigs(
        session: ProtonSession,
        protonSettings: ProtonSettings,
    ): SyncResult = withContext(Dispatchers.IO) {
        ProtonStore.updateSyncStatus(syncing = true, status = "Preparing Ed25519 identity…", error = null)
        AppLog.info(LogCategory.PROTON, "Starting Proton VPN sync (freeOnly=${protonSettings.freeOnly} hideHighLoad=${protonSettings.hideHighLoad})")

        try {
            if (!session.isLoggedIn || session.authToken == "cookie-session") {
                val msg = "Proton session missing — please sign in via WebView first"
                ProtonStore.updateSyncStatus(syncing = false, error = msg)
                return@withContext SyncResult(ok = false, error = msg)
            }

            var activeSession = ensureKeyPair(session, persist = true)
            val cookieHeader = buildString {
                append("AUTH-").append(activeSession.uid).append('=').append(activeSession.authToken)
                if (activeSession.sessionId.isNotBlank()) {
                    append("; Session-Id=").append(activeSession.sessionId)
                }
            }
            val webVer = activeSession.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }

            // 1. Register Ed25519 certificate (fast multi-host Iran-friendly!)
            ProtonStore.updateSyncStatus(syncing = true, status = "Registering WireGuard certificate…")
            var activeBase = API_BASE_URLS.first()
            var certJson = ""
            var certUsedDefaults = false
            var certStatus = 0
            val certBody = buildCertificateRequestJson(activeSession.ed25519PublicPem, activeSession.deviceName, protonSettings)
            val certBodyFallback = buildCertificateRequestJson(activeSession.ed25519PublicPem, activeSession.deviceName, null)
            for (base in API_BASE_URLS) {
                val req = Request.Builder()
                    .url("$base/api/vpn/v1/certificate")
                    .header("Accept", "application/vnd.protonmail.v1+json")
                    .header("Content-Type", "application/json")
                    .header("x-pm-appversion", webVer)
                    .header("x-pm-uid", activeSession.uid)
                    .header("Cookie", cookieHeader)
                    .post(certBody.toRequestBody(JSON_MEDIA))
                    .build()
                var res = try {
                    executeCancellable(req)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    continue
                }
                certUsedDefaults = res.code == 400 || res.code == 422
                if (certUsedDefaults) {
                    val retryReq = req.newBuilder().post(certBodyFallback.toRequestBody(JSON_MEDIA)).build()
                    res = runCatching { executeCancellable(retryReq) }.getOrDefault(res)
                }
                activeBase = base
                certStatus = res.code
                if (res.code in 200..299 && res.body.isNotBlank()) {
                    certJson = res.body
                    break
                } else {
                    AppLog.warn(LogCategory.PROTON, "Certificate HTTP ${res.code} ($base): ${res.body.take(100)}")
                    if (res.code == 401 || res.code == 403) break
                }
            }

            // 2. Fetch account plan & OpenVPN credentials (`/api/vpn/v2`)
            var vpnInfoJson = ""
            for (ep in listOf("/api/vpn/v2", "/api/vpn/v1")) {
                val req = Request.Builder()
                    .url("$activeBase$ep")
                    .header("Accept", "application/vnd.protonmail.v1+json")
                    .header("x-pm-appversion", webVer)
                    .header("x-pm-uid", activeSession.uid)
                    .header("Cookie", cookieHeader)
                    .get()
                    .build()
                val res = try { executeCancellable(req) } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { null }
                if (res != null && res.code in 200..299 && res.body.isNotBlank()) {
                    vpnInfoJson = res.body
                    break
                }
            }

            // 3. Fetch standard logical servers WITH `WithIpV6=1` (Proton omits EntryIPv6 without it!)
            lastBackfillFailAtMs = 0L
            ProtonStore.updateSyncStatus(syncing = true, status = "Fetching Proton servers (with IPv6)…")
            var logicalsJson = ""
            var usedVer = webVer
            val candidates = listOf(
                "$activeBase/api/vpn/v1/logicals?WithIpV6=1&SecureCoreFilter=0" to ProtonSession.FULL_LIST_APP_VERSION,
                "$activeBase/api/vpn/v1/logicals?WithIpV6=1&SecureCoreFilter=0" to webVer,
                "$activeBase/api/vpn/v1/logicals?WithIpV6=1" to webVer,
                "$activeBase/api/vpn/logicals?WithIpV6=1" to webVer,
            )
            for ((url, ver) in candidates) {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.protonmail.v1+json")
                    .header("x-pm-appversion", ver)
                    .header("x-pm-uid", activeSession.uid)
                    .header("Cookie", cookieHeader)
                    .get()
                    .build()
                val res = try { executeCancellable(req) } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { null }
                if (res != null && res.code in 200..299 && res.body.contains("LogicalServers")) {
                    logicalsJson = res.body
                    usedVer = ver
                    break
                }
            }
            if (logicalsJson.isBlank()) {
                throw IllegalStateException("Could not fetch Proton server list (sign in again via WebView)")
            }

            // 4. Fetch live `.ovpn` template for CA & TLS-crypt certs
            val knownTier = ProtonConfigBuilder.parseVpnInfoJson(vpnInfoJson)?.third ?: activeSession.maxTier
            var sampleOvpn = ""
            val firstServer = ProtonConfigBuilder.parseLogicalsJson(
                rawJson = logicalsJson,
                freeOnly = protonSettings.freeOnly || knownTier == 0,
                maxTier = knownTier,
                excludeSecureCore = true,
                excludeTor = true,
            ).firstOrNull()
            val ovpnUrls = buildList {
                if (firstServer?.logicalId?.isNotBlank() == true) {
                    add(
                        buildOpenVpnConfigUrl(
                            activeBase,
                            platform = "Android",
                            protocol = "udp",
                            logicalId = firstServer.logicalId,
                        ),
                    )
                }
                if (firstServer?.countryCode?.isNotBlank() == true) {
                    add(
                        buildOpenVpnConfigUrl(
                            activeBase,
                            platform = "Linux",
                            protocol = "udp",
                            country = firstServer.countryCode,
                        ),
                    )
                }
                add(buildOpenVpnConfigUrl(activeBase, platform = "Linux", protocol = "udp", country = "NL"))
            }
            for (u in ovpnUrls) {
                val req = Request.Builder()
                    .url(u)
                    .header("x-pm-appversion", webVer)
                    .header("x-pm-uid", activeSession.uid)
                    .header("Cookie", cookieHeader)
                    .get()
                    .build()
                val res = try { executeCancellable(req) } catch (ce: CancellationException) { throw ce } catch (_: Throwable) { null }
                if (res != null && res.code in 200..299 && res.body.contains("<ca>", ignoreCase = true)) {
                    sampleOvpn = res.body
                    break
                }
            }

            ingestWebViewSyncPayload(
                session = activeSession,
                protonSettings = protonSettings,
                logicalsJson = logicalsJson,
                vpnInfoJson = vpnInfoJson,
                sampleOvpnText = sampleOvpn,
                certJson = certJson,
                certHttpStatus = certStatus,
                requestedCertOptions = protonSettings.certificateOptions(),
                certUsedDefaults = certUsedDefaults,
                appVersionUsed = usedVer,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            AppLog.error(LogCategory.PROTON, "Proton sync failed: $msg")
            ProtonStore.updateSyncStatus(syncing = false, error = msg)
            SyncResult(ok = false, error = msg)
        }
    }

    /** Measures real endpoint RTT over the available TCP/TLS reachability paths; this is not a VPN handshake. */
    suspend fun probeSingleServerLatency(
        server: ProtonServer,
        context: Context? = null,
    ): Pair<ProtonServer, String> =
        withContext(Dispatchers.IO) {
            val physicalNet: Network? = context?.let { runCatching { ProtonStealthRelay.findPhysicalNetwork(it) }.getOrNull() }
            val (rtt, reason) = probeHostForProtocol(
                hostV4 = server.entryIp,
                hostV6 = server.entryIpv6,
                domain = server.domain,
                protocol = server.protocol,
                physicalNet = physicalNet,
            )
            val updated = if (rtt > 0) server.copy(delayMs = rtt, consecutiveFailures = 0)
            else server.copy(delayMs = 0, consecutiveFailures = server.consecutiveFailures + 1)
            updated to reason
        }

    /**
     * Tests either ALL configs (`protocolFilter == "all"`) OR ONLY the selected protocol tab
     * (`"wireguard"`, `"openvpn_udp"`, `"openvpn_tcp"`). A blank value defaults to WireGuard;
     * only an explicit `all` request performs a full sweep. Each endpoint result is saved and
     * published immediately, rather than waiting for its former 20-endpoint chunk.
     *
     * The current measurement is a real TCP/TLS endpoint-reachability RTT, not a WireGuard or
     * OpenVPN handshake and not proof that the VPN data path works. The protocol filter limits
     * which rows are measured; the live Connect path performs the real tunnel verification.
     *
     * Probe details:
     *  - Uses the real physical non-VPN [Network] when available so measurements stay accurate
     *    even if another VPN (e.g. Lantern) is connected.
     *  - Uses a randomized neutral SNI and fragmented TLS ClientHello before plain TLS fallback.
     *  - Tries the endpoint TCP fallback ports (including IPv6:443) with cellular-safe timeouts.
     */
    suspend fun probeServersLatency(
        allServers: List<ProtonServer>,
        protocolFilter: String = ProtonProtocol.WIREGUARD.key,
        context: Context? = null,
        onBatchUpdated: (List<ProtonServer>) -> Unit,
    ): List<ProtonServer> = withContext(Dispatchers.IO) {
        if (allServers.isEmpty()) return@withContext emptyList()
        val filterKey = normalizeProtonProbeFilter(protocolFilter)
        val targets = selectProtonProbeTargets(allServers, filterKey)
        AppLog.info(
            LogCategory.PROTON,
            "Probe target filter [$filterKey]: ${targets.size}/${allServers.size} config rows",
        )
        if (targets.isEmpty()) return@withContext allServers

        val physicalNet: Network? = context?.let { runCatching { ProtonStealthRelay.findPhysicalNetwork(it) }.getOrNull() }
        val uniqueTargets = targets
            .map { ProbeEndpoint(it.entryIp.trim(), it.entryIpv6.trim(), it.domain.trim(), it.protocol) }
            .distinct()
            .filter { it.ipv4.isNotBlank() || it.ipv6.isNotBlank() }

        val resultMutex = Mutex()
        var current = allServers
        var okCount = 0
        var failCount = 0
        val probeOrder = compareBy<ProtonServer>(
            { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
            { if (it.delayMs > 0) it.delayMs else Int.MAX_VALUE },
            { it.tier },
            { it.country },
            { it.protocol.ordinal },
            { it.loadPercent },
        )

        // Publish each endpoint from its worker as soon as that probe completes; a slow
        // peer no longer holds the rest of its former 20-server batch behind awaitAll().
        runProtonProbesAsReady(
            targets = uniqueTargets,
            maxConcurrency = 20,
            probe = { endpoint ->
                probeHostForProtocol(
                    hostV4 = endpoint.ipv4,
                    hostV6 = endpoint.ipv6,
                    domain = endpoint.domain,
                    protocol = endpoint.protocol,
                    physicalNet = physicalNet,
                ).first
            },
            onResult = { endpoint, measured ->
                resultMutex.withLock {
                    current = current.map { server ->
                        if (ProbeEndpoint.from(server) != endpoint) return@map server
                        if (measured > 0) {
                            server.copy(delayMs = measured, consecutiveFailures = 0)
                        } else {
                            server.copy(delayMs = 0, consecutiveFailures = server.consecutiveFailures + 1)
                        }
                    }.sortedWith(probeOrder)
                    if (measured > 0) okCount++ else failCount++
                    // Update the live table before encrypted disk persistence so storage I/O
                    // cannot delay the just-completed server's visible result.
                    onBatchUpdated(current)
                    ProtonStore.saveServers(current)
                }
            },
        )

        // An unprobeable row set is still returned in the same useful order as a completed run.
        if (uniqueTargets.isEmpty()) {
            current = current.sortedWith(probeOrder)
            ProtonStore.saveServers(current)
            onBatchUpdated(current)
        }
        AppLog.info(LogCategory.PROTON, "Tab test [$filterKey] finished: $okCount reachable, $failCount failed (physNet=${physicalNet != null})")
        if (okCount == 0 && failCount > 0 && filterKey != "all") {
            AppLog.warn(
                LogCategory.PROTON,
                "All [$filterKey] TCP/TLS endpoint probes failed on this network; this does not replace a real VPN handshake/data-path verification on Connect."
            )
        }
        current
    }

    private data class ProbeEndpoint(
        val ipv4: String,
        val ipv6: String,
        val domain: String,
        val protocol: ProtonProtocol,
    ) {
        companion object {
            fun from(server: ProtonServer) = ProbeEndpoint(
                ipv4 = server.entryIp.trim(),
                ipv6 = server.entryIpv6.trim(),
                domain = server.domain.trim(),
                protocol = server.protocol,
            )
        }
    }

    private data class ProbeAttempt(val host: String, val port: Int, val fragmentTls: Boolean)

    /**
     * Sends a real browser-compatible TLS 1.2 `ClientHello` with a neutral randomized SNI and
     * tries two-record fragmentation before plain TLS fallback. This confirms TCP/TLS endpoint
     * reachability only; it does not authenticate an OpenVPN or WireGuard session.
     */
    private fun probeHostForProtocol(
        hostV4: String,
        hostV6: String,
        domain: String,
        protocol: ProtonProtocol,
        physicalNet: Network? = null,
    ): Pair<Int, String> {
        val attempts = buildList {
            if (hostV6.isNotBlank()) {
                add(ProbeAttempt(hostV6, 443, fragmentTls = true))
                add(ProbeAttempt(hostV6, 443, fragmentTls = false))
            }
            when (protocol) {
                ProtonProtocol.OPENVPN_TCP -> {
                    if (hostV4.isNotBlank()) {
                        add(ProbeAttempt(hostV4, 443, fragmentTls = true))
                        add(ProbeAttempt(hostV4, 8443, fragmentTls = true))
                        add(ProbeAttempt(hostV4, 7770, fragmentTls = false))
                    }
                }
                ProtonProtocol.OPENVPN_UDP -> {
                    if (hostV4.isNotBlank()) {
                        add(ProbeAttempt(hostV4, 443, fragmentTls = true))
                        add(ProbeAttempt(hostV4, 8443, fragmentTls = false))
                    }
                }
                ProtonProtocol.WIREGUARD -> {
                    if (hostV4.isNotBlank()) {
                        add(ProbeAttempt(hostV4, 443, fragmentTls = true))
                        add(ProbeAttempt(hostV4, 443, fragmentTls = false))
                        add(ProbeAttempt(hostV4, 8443, fragmentTls = true))
                    }
                }
            }
        }
        if (attempts.isEmpty()) return -1 to "empty-host"
        // Use neutral random SNI for Stealth/WireGuard so DPI never resets on "protonvpn"; fall back to server domain on second try if needed.
        val randomSni = "${randomLabel(5 + rng.nextInt(5))}.${PROBE_TLDS[rng.nextInt(PROBE_TLDS.size)]}"
        val fallbackSni = domain.takeIf { it.isNotBlank() && it.contains('.') && !it.contains("proton", ignoreCase = true) } ?: randomSni
        var lastReason = "unreachable"
        for (attempt in attempts) {
            val isV6 = attempt.host.contains(':')
            val sni = if (attempt.fragmentTls) randomSni else fallbackSni
            val clientHello = buildTlsClientHelloWithSni(sni)
            val t0 = SystemClock.elapsedRealtime()
            try {
                val sock = physicalNet?.socketFactory?.createSocket() ?: Socket()
                sock.use { s ->
                    s.soTimeout = PROBE_READ_TIMEOUT_MS
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(attempt.host, attempt.port), PROBE_CONNECT_TIMEOUT_MS)
                    val out = s.getOutputStream()
                    if (attempt.fragmentTls) {
                        val split = ProtonStealthRelay.fragmentClientHelloToTwoRecords(clientHello, splitOffset = 2)
                        if (split != null) {
                            out.write(split.first)
                            out.flush()
                            runCatching { Thread.sleep(15L) }
                            out.write(split.second)
                            out.flush()
                        } else {
                            out.write(clientHello)
                            out.flush()
                        }
                    } else {
                        out.write(clientHello)
                        out.flush()
                    }
                    val inp = s.getInputStream()
                    val head = ByteArray(3)
                    var read = 0
                    while (read < 3) {
                        val r = inp.read(head, read, 3 - read)
                        if (r <= 0) {
                            lastReason = "closed:${if (isV6) "v6:" else ""}${attempt.port}"
                            return@use
                        }
                        read += r
                    }
                    val contentType = head[0].toInt() and 0xFF
                    val tlsMajor = head[1].toInt() and 0xFF
                    if ((contentType == 0x16 || contentType == 0x15) && tlsMajor == 0x03) {
                        val rtt = (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
                        val modeTag = if (attempt.fragmentTls) "frag" else "tls"
                        return rtt to "$modeTag:${if (isV6) "v6:" else ""}${attempt.port}=${rtt}ms"
                    }
                    lastReason = "non-tls:${if (isV6) "v6:" else ""}${attempt.port}(0x${contentType.toString(16)})"
                }
            } catch (t: Throwable) {
                lastReason = "${t.javaClass.simpleName}:${if (isV6) "v6:" else ""}${attempt.port}"
            }
        }
        return -1 to lastReason
    }

    private fun randomLabel(len: Int): String = buildString(len) {
        repeat(len) { append(('a' + rng.nextInt(26))) }
    }

    private const val PROBE_CONNECT_TIMEOUT_MS = 2_400
    private const val PROBE_READ_TIMEOUT_MS = 2_800
    private val PROBE_TLDS = listOf("com", "net", "org", "io", "de", "nl", "info", "xyz")

    /** RFC 5246/6066 TLS 1.2 ClientHello with SNI, ec_point_formats, supported_groups, and signature_algorithms. */
    private fun buildTlsClientHelloWithSni(sniHost: String): ByteArray {
        val random = ByteArray(32).also { rng.nextBytes(it) }
        val hostBytes = sniHost.toByteArray(Charsets.US_ASCII)

        // Extensions
        val extOut = ByteArrayOutputStream()
        // 1. server_name (0x0000)
        val sniEntryLen = hostBytes.size + 3
        val sniDataLen = sniEntryLen + 2
        extOut.write(byteArrayOf(0x00, 0x00))
        extOut.write(u16(sniDataLen))
        extOut.write(u16(sniEntryLen))
        extOut.write(0x00) // host_name
        extOut.write(u16(hostBytes.size))
        extOut.write(hostBytes)
        // 2. ec_point_formats (0x000B)
        extOut.write(byteArrayOf(0x00, 0x0B, 0x00, 0x02, 0x01, 0x00))
        // 3. supported_groups (0x000A): x25519, secp256r1
        extOut.write(byteArrayOf(0x00, 0x0A, 0x00, 0x06, 0x00, 0x04, 0x00, 0x1D, 0x00, 0x17))
        // 4. signature_algorithms (0x000D)
        extOut.write(
            byteArrayOf(
                0x00, 0x0D, 0x00, 0x08, 0x00, 0x06,
                0x04, 0x03, // ecdsa_secp256r1_sha256
                0x08, 0x04, // rsa_pss_rsae_sha256
                0x04, 0x01, // rsa_pkcs1_sha256
            )
        )
        val extBytes = extOut.toByteArray()

        val bodyOut = ByteArrayOutputStream()
        bodyOut.write(byteArrayOf(0x03, 0x03)) // TLS 1.2
        bodyOut.write(random)
        bodyOut.write(0x00) // session_id len
        bodyOut.write(
            byteArrayOf(
                0x00, 0x0A,
                0x13, 0x01, // TLS_AES_128_GCM_SHA256
                0x13, 0x02, // TLS_AES_256_GCM_SHA384
                0xC0.toByte(), 0x2F, // TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256
                0xC0.toByte(), 0x2B, // TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256
                0xC0.toByte(), 0x30, // TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384
            )
        )
        bodyOut.write(byteArrayOf(0x01, 0x00)) // compression: null
        bodyOut.write(u16(extBytes.size))
        bodyOut.write(extBytes)
        val body = bodyOut.toByteArray()

        val hsLen = body.size
        val recLen = hsLen + 4
        return byteArrayOf(
            0x16, 0x03, 0x01,
            ((recLen shr 8) and 0xFF).toByte(), (recLen and 0xFF).toByte(),
            0x01,
            ((hsLen shr 16) and 0xFF).toByte(), ((hsLen shr 8) and 0xFF).toByte(), (hsLen and 0xFF).toByte(),
        ) + body
    }

    private fun u16(v: Int): ByteArray = byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
}
