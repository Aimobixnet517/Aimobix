package io.aimobix.vpn.engine

import android.os.SystemClock
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Official-protocol Proton VPN API client:
 *  1. Generates genuine **Ed25519** certificate identities (`ProtonCrypto`) and derives the exact
 *     matching **WireGuard X25519** keypair required by Proton VPN servers.
 *  2. Registers certificates via Proton's official `POST /api/vpn/v1/certificate` schema
 *     (`ClientPublicKey` = SPKI PEM, `ClientPublicKeyMode` = `"EC"`, `Mode` = `"session"`, `Features` = `[]`).
 *  3. Filters logical servers **strictly** to the user's actual Proton account tier (`tier <= maxTier`),
 *     excluding offline, SecureCore, and Tor servers — matching the official Proton VPN app.
 *  4. Measures **real** TLS `ClientHello -> ServerHello` round-trip latency (no fake SYN-ACK greens,
 *     no insecure TrustManager bypasses).
 */
object ProtonApiClient {

    private const val BASE_URL = "https://account.protonvpn.com"
    private val JSON_MEDIA = "application/json".toMediaType()
    private val rng = SecureRandom()

    private val client = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class SyncResult(
        val ok: Boolean,
        val serverCount: Int = 0,
        val wgCount: Int = 0,
        val ovpnUdpCount: Int = 0,
        val ovpnTcpCount: Int = 0,
        val countryCount: Int = 0,
        val hasRealOvpnCert: Boolean = false,
        val certRegistered: Boolean = false,
        val error: String? = null,
    )

    /** Ensures the session holds a Proton-compatible Ed25519 identity + derived WireGuard X25519 keypair. */
    fun ensureKeyPair(session: ProtonSession): ProtonSession {
        if (session.hasEd25519Identity) return session
        val id = ProtonCrypto.generateIdentity()
        AppLog.info(LogCategory.PROTON, "Generated Ed25519 identity + derived WireGuard X25519 keypair")
        return session.copy(
            clientPrivateKey = id.wgPrivateKeyBase64,
            clientPublicKey = id.wgPublicKeyBase64,
            ed25519SeedBase64 = id.ed25519SeedBase64,
            ed25519PublicPem = id.ed25519PublicPem,
            certRegistered = false,
            certExpiresAtEpochMs = 0L,
            certificateId = "",
        )
    }

    /** Builds the exact JSON payload expected by Proton's `POST /api/vpn/v1/certificate`. */
    fun buildCertificateRequestJson(ed25519PublicPem: String, deviceName: String): String =
        JSONObject()
            .put("ClientPublicKey", ed25519PublicPem)
            .put("ClientPublicKeyMode", "EC")
            .put("DeviceName", deviceName.ifBlank { "Aimobix-Android" })
            .put("Mode", "session")
            .put("Features", JSONArray())
            .toString()

    /** Attempts to register the session's Ed25519 public key with Proton's VPN API. */
    suspend fun registerCertificate(session: ProtonSession): Pair<ProtonSession, String?> =
        withContext(Dispatchers.IO) {
            var active = ensureKeyPair(session)
            if (!active.isLoggedIn || active.authToken == "cookie-session") {
                return@withContext active to "Sign in again via Proton WebView to register your WireGuard certificate"
            }
            val webVer = active.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }
            val cookieHeader = buildString {
                append("AUTH-").append(active.uid).append('=').append(active.authToken)
                if (active.sessionId.isNotBlank()) {
                    append("; Session-Id=").append(active.sessionId)
                }
            }
            val body = buildCertificateRequestJson(active.ed25519PublicPem, active.deviceName)
            var lastErr: String? = null
            for (ver in listOf(webVer, ProtonSession.FULL_LIST_APP_VERSION).distinct()) {
                val attempt = runCatching {
                    val req = Request.Builder()
                        .url("$BASE_URL/api/vpn/v1/certificate")
                        .header("Accept", "application/vnd.protonmail.v1+json")
                        .header("Content-Type", "application/json")
                        .header("x-pm-appversion", ver)
                        .header("x-pm-uid", active.uid)
                        .header("Cookie", cookieHeader)
                        .post(body.toRequestBody(JSON_MEDIA))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                }.getOrNull()
                if (attempt == null) {
                    lastErr = "Network error contacting Proton certificate API"
                    continue
                }
                val (code, raw) = attempt
                if (code in 200..299 && raw.isNotBlank()) {
                    val parsed = parseCertificateJson(raw)
                    if (parsed.first) {
                        active = active.copy(
                            certRegistered = true,
                            certificateId = parsed.second.ifBlank { active.certificateId },
                            certExpiresAtEpochMs = parsed.third,
                        )
                        ProtonStore.saveSession(active)
                        AppLog.info(LogCategory.PROTON, "Ed25519 WireGuard certificate registered via $ver")
                        return@withContext active to null
                    }
                }
                lastErr = "Certificate HTTP $code: ${raw.take(120)}"
                AppLog.warn(LogCategory.PROTON, lastErr)
            }
            active to (lastErr ?: "Certificate registration failed")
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
     * Ingests raw API JSON/text fetched directly from the authenticated WebView on
     * `https://account.protonvpn.com/downloads` (same-origin cookies, zero Cloudflare drift!).
     */
    suspend fun ingestWebViewSyncPayload(
        session: ProtonSession,
        protonSettings: ProtonSettings,
        logicalsJson: String,
        vpnInfoJson: String = "",
        sampleOvpnText: String = "",
        certJson: String = "",
        certHttpStatus: Int = 0,
        appVersionUsed: String = "",
        userEmail: String = "",
    ): SyncResult = withContext(Dispatchers.IO) {
        try {
            var activeSession = ensureKeyPair(session)
            if (appVersionUsed.isNotBlank()) {
                activeSession = activeSession.copy(appVersion = appVersionUsed)
            }
            if (userEmail.isNotBlank()) {
                activeSession = activeSession.copy(accountEmail = userEmail.trim())
            }
            // Parse account tier FIRST so we strictly show ONLY countries inside the user's real Proton plan.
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

            // Strictly match the official Proton app: only servers within `maxTier`, no SecureCore, no Tor.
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
            // Only relax `hideHighLoad` if every eligible server was >80%; NEVER leak paid/SecureCore/Tor countries!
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

            val wg = merged.count { it.protocol == ProtonProtocol.WIREGUARD }
            val udp = merged.count { it.protocol == ProtonProtocol.OPENVPN_UDP }
            val tcp = merged.count { it.protocol == ProtonProtocol.OPENVPN_TCP }
            val countries = merged.mapNotNull { it.countryCode.takeIf { cc -> cc.isNotBlank() } }.toSet().size

            val summary = "Synced ${merged.size} configs ($wg WG, $udp UDP, $tcp TCP) in $countries countries [tier≤$effectiveMaxTier cert=${activeSession.certRegistered}]"
            ProtonStore.updateSyncStatus(syncing = false, status = summary, error = null)
            AppLog.info(LogCategory.PROTON, summary)

            SyncResult(
                ok = true,
                serverCount = merged.size,
                wgCount = wg,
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
            if (!session.isLoggedIn) {
                val msg = "Proton session missing — please sign in via WebView first"
                ProtonStore.updateSyncStatus(syncing = false, error = msg)
                return@withContext SyncResult(ok = false, error = msg)
            }

            val activeSession = ensureKeyPair(session)
            val cookieHeader = buildString {
                append("AUTH-").append(activeSession.uid).append('=').append(activeSession.authToken)
                if (activeSession.sessionId.isNotBlank()) {
                    append("; Session-Id=").append(activeSession.sessionId)
                }
            }
            val webVer = activeSession.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }

            // 1. Register Ed25519 certificate using Proton's official schema
            ProtonStore.updateSyncStatus(syncing = true, status = "Registering WireGuard certificate…")
            val certBody = buildCertificateRequestJson(activeSession.ed25519PublicPem, activeSession.deviceName)
            var certJson = ""
            var certStatus = 0
            for (ver in listOf(webVer, ProtonSession.FULL_LIST_APP_VERSION).distinct()) {
                val res = runCatching {
                    val certReq = Request.Builder()
                        .url("$BASE_URL/api/vpn/v1/certificate")
                        .header("Accept", "application/vnd.protonmail.v1+json")
                        .header("Content-Type", "application/json")
                        .header("x-pm-appversion", ver)
                        .header("x-pm-uid", activeSession.uid)
                        .header("Cookie", cookieHeader)
                        .post(certBody.toRequestBody(JSON_MEDIA))
                        .build()
                    client.newCall(certReq).execute().use { resp ->
                        resp.code to resp.body?.string().orEmpty()
                    }
                }.getOrNull()
                if (res != null) {
                    certStatus = res.first
                    if (res.first in 200..299 && res.second.isNotBlank()) {
                        certJson = res.second
                        break
                    } else {
                        AppLog.warn(LogCategory.PROTON, "Certificate HTTP ${res.first} ($ver): ${res.second.take(120)}")
                    }
                }
            }

            // 2. Fetch account plan & OpenVPN credentials (`/api/vpn/v2` -> `VPN.Name`, `VPN.Password`, `MaxTier`)
            var vpnInfoJson = ""
            for (ep in listOf("/api/vpn/v2", "/api/vpn/v1")) {
                val ok = runCatching {
                    val req = Request.Builder()
                        .url("$BASE_URL$ep")
                        .header("Accept", "application/vnd.protonmail.v1+json")
                        .header("x-pm-appversion", webVer)
                        .header("x-pm-uid", activeSession.uid)
                        .header("Cookie", cookieHeader)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            vpnInfoJson = resp.body?.string().orEmpty()
                            true
                        } else false
                    }
                }.getOrDefault(false)
                if (ok && vpnInfoJson.isNotBlank()) break
            }

            // 3. Fetch standard Proton logical servers (SecureCoreFilter=0 matches official app country list)
            ProtonStore.updateSyncStatus(syncing = true, status = "Fetching Proton servers…")
            var logicalsJson = ""
            var usedVer = webVer
            val candidates = listOf(
                "$BASE_URL/api/vpn/v1/logicals?SecureCoreFilter=0" to ProtonSession.FULL_LIST_APP_VERSION,
                "$BASE_URL/api/vpn/v1/logicals?SecureCoreFilter=0" to webVer,
                "$BASE_URL/api/vpn/logicals" to webVer,
            )
            for ((url, ver) in candidates) {
                val got = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("Accept", "application/vnd.protonmail.v1+json")
                        .header("x-pm-appversion", ver)
                        .header("x-pm-uid", activeSession.uid)
                        .header("Cookie", cookieHeader)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                    }
                }.getOrDefault("")
                if (got.contains("LogicalServers")) {
                    logicalsJson = got
                    usedVer = ver
                    break
                }
            }
            if (logicalsJson.isBlank()) {
                throw IllegalStateException("Could not fetch Proton server list (sign in again via WebView)")
            }

            // 4. Fetch a real live `.ovpn` template from `/api/vpn/config` to extract Proton's CA & TLS-crypt key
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
                    add("$BASE_URL/api/vpn/config?Platform=Android&LogicalID=${firstServer.logicalId}&Protocol=udp")
                }
                if (firstServer?.countryCode?.isNotBlank() == true) {
                    add("$BASE_URL/api/vpn/config?Country=${firstServer.countryCode}&Platform=Linux&Protocol=udp")
                }
                add("$BASE_URL/api/vpn/config?Country=NL&Platform=Linux&Protocol=udp")
            }
            for (u in ovpnUrls) {
                val txt = runCatching {
                    val req = Request.Builder()
                        .url(u)
                        .header("x-pm-appversion", webVer)
                        .header("x-pm-uid", activeSession.uid)
                        .header("Cookie", cookieHeader)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                    }
                }.getOrDefault("")
                if (txt.contains("<ca>", ignoreCase = true)) {
                    sampleOvpn = txt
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
                appVersionUsed = usedVer,
            )
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            AppLog.error(LogCategory.PROTON, "Proton sync failed: $msg")
            ProtonStore.updateSyncStatus(syncing = false, error = msg)
            SyncResult(ok = false, error = msg)
        }
    }

    /** Real protocol-aware single-config TLS reachability & RTT ping test (rejects fake SYN proxies). */
    suspend fun probeSingleServerLatency(server: ProtonServer): ProtonServer =
        withContext(Dispatchers.IO) {
            val rtt = probeHostForProtocol(server.entryIp, server.protocol)
            if (rtt > 0) server.copy(delayMs = rtt, consecutiveFailures = 0)
            else server.copy(delayMs = 0, consecutiveFailures = server.consecutiveFailures + 1)
        }

    /** Tests ALL Proton configs in parallel batches, deduplicating probes by `(entryIp, protocol)`. */
    suspend fun probeServersLatency(
        servers: List<ProtonServer>,
        onBatchUpdated: (List<ProtonServer>) -> Unit,
    ): List<ProtonServer> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyList()
        val semaphore = Semaphore(16)
        val uniqueTargets = servers
            .map { it.entryIp to it.protocol }
            .distinct()
            .filter { it.first.isNotBlank() }

        val rttMap = java.util.concurrent.ConcurrentHashMap<Pair<String, ProtonProtocol>, Int>()
        val chunks = uniqueTargets.chunked(20)
        var current = servers
        for (chunk in chunks) {
            coroutineScope {
                chunk.map { key ->
                    async {
                        semaphore.withPermit {
                            val rtt = probeHostForProtocol(key.first, key.second)
                            rttMap[key] = rtt
                        }
                    }
                }.awaitAll()
            }
            current = current.map { srv ->
                val measured = rttMap[srv.entryIp to srv.protocol] ?: return@map srv
                if (measured > 0) srv.copy(delayMs = measured, consecutiveFailures = 0)
                else srv.copy(delayMs = 0, consecutiveFailures = srv.consecutiveFailures + 1)
            }
            onBatchUpdated(current)
        }
        val sorted = current.sortedWith(
            compareBy<ProtonServer>(
                { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
                { if (it.delayMs > 0) it.delayMs else Int.MAX_VALUE },
                { it.tier },
                { it.country },
                { it.protocol.ordinal },
                { it.loadPercent },
            )
        )
        ProtonStore.saveServers(sorted)
        onBatchUpdated(sorted)
        sorted
    }

    /**
     * Sends a real minimal TLS 1.2 ClientHello and verifies a real TLS record (`0x16 0x03`, ServerHello
     * or TLS Alert `0x15 0x03`) returns before recording RTT. Unlike a bare TCP `connect()`, this
     * rejects silent blackholes and fake DPI SYN-ACK responders without disabling TLS verification.
     */
    private fun probeHostForProtocol(host: String, protocol: ProtonProtocol): Int {
        if (host.isBlank()) return -1
        val ports = when (protocol) {
            ProtonProtocol.OPENVPN_TCP -> listOf(443, 8443, 7770)
            ProtonProtocol.OPENVPN_UDP -> listOf(443, 8443)
            ProtonProtocol.WIREGUARD -> listOf(443, 8443)
        }
        val clientHello = buildMinimalTlsClientHello()
        for (port in ports) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                Socket().use { s ->
                    s.soTimeout = 1_800
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(host, port), 1_600)
                    val out = s.getOutputStream()
                    out.write(clientHello)
                    out.flush()
                    val inp = s.getInputStream()
                    val head = ByteArray(3)
                    var read = 0
                    while (read < 3) {
                        val r = inp.read(head, read, 3 - read)
                        if (r <= 0) return@use false
                        read += r
                    }
                    val contentType = head[0].toInt() and 0xFF
                    val tlsMajor = head[1].toInt() and 0xFF
                    // 0x16 = Handshake (ServerHello), 0x15 = TLS Alert (valid peer rejecting hello), major = 0x03
                    (contentType == 0x16 || contentType == 0x15) && tlsMajor == 0x03
                }
            }.getOrDefault(false)
            if (ok) {
                return (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
            }
        }
        return -1
    }

    /** Minimal RFC 5246 TLS 1.2 ClientHello payload (~63 bytes) for honest L7 reachability probing. */
    private fun buildMinimalTlsClientHello(): ByteArray {
        val random = ByteArray(32).also { rng.nextBytes(it) }
        val body = byteArrayOf(
            // ClientHello version: TLS 1.2 (0x0303)
            0x03, 0x03,
        ) + random + byteArrayOf(
            // Session ID length = 0
            0x00,
            // Cipher suites length = 6 (3 modern suites)
            0x00, 0x06,
            0xC0.toByte(), 0x2F, // TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256
            0xC0.toByte(), 0x2B, // TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256
            0x00, 0x9C.toByte(), // TLS_RSA_WITH_AES_128_GCM_SHA256
            // Compression methods length = 1 (null)
            0x01, 0x00,
            // Extensions length = 0
            0x00, 0x00,
        )
        val hsLen = body.size
        val recLen = hsLen + 4
        return byteArrayOf(
            0x16, 0x03, 0x01,
            ((recLen shr 8) and 0xFF).toByte(), (recLen and 0xFF).toByte(),
            0x01,
            ((hsLen shr 16) and 0xFF).toByte(), ((hsLen shr 8) and 0xFF).toByte(), (hsLen and 0xFF).toByte(),
        ) + body
    }
}
