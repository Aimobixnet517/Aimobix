package io.aimobix.vpn.engine

import android.os.SystemClock
import com.wireguard.crypto.KeyPair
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
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Real Proton VPN API client handling:
 *  1. Same-origin WebView payload ingestion (directly from `https://account.protonvpn.com/downloads`)
 *     AND OkHttp fallback sync using the user's own `AUTH-<uid>` / `Session-Id` / `x-pm-uid`.
 *  2. Full global server list via `/api/vpn/v1/logicals?SecureCoreFilter=all` with
 *     `linux-vpn@4.14.1` (fallback `web-vpn-settings@5.0.432.0` / `/api/vpn/logicals`).
 *  3. OpenVPN credentials from `/api/vpn/v2` + real 2026 CA/TLS-crypt certs from `/api/vpn/config`.
 *  4. WireGuard X25519 keypair + persistent certificate registration (`POST /api/vpn/v1/certificate`).
 *  5. Expanding ALL countries into **WireGuard**, **OpenVPN UDP**, and **OpenVPN TCP** configs.
 *  6. Protocol-aware single-config RTT test AND fast deduped parallel "Test All" across ALL nodes.
 */
object ProtonApiClient {

    private const val BASE_URL = "https://account.protonvpn.com"
    private val JSON_MEDIA = "application/json".toMediaType()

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
        val error: String? = null,
    )

    fun ensureKeyPair(session: ProtonSession): ProtonSession {
        if (session.hasKeyPair) return session
        val kp = KeyPair()
        AppLog.info(LogCategory.PROTON, "Generated local WireGuard X25519 keypair")
        return session.copy(
            clientPrivateKey = kp.privateKey.toBase64(),
            clientPublicKey = kp.publicKey.toBase64(),
        )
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
                val serial = runCatching { JSONObject(certJson).optString("SerialNumber") }.getOrDefault("")
                if (serial.isNotBlank()) activeSession = activeSession.copy(certificateId = serial)
            }

            var baseServers = ProtonConfigBuilder.parseLogicalsJson(
                rawJson = logicalsJson,
                freeOnly = protonSettings.freeOnly,
                hideHighLoad = protonSettings.hideHighLoad,
            )
            // Fallback so valid Proton accounts never show an empty list if strict filters excluded everything
            if (baseServers.isEmpty()) {
                baseServers = ProtonConfigBuilder.parseLogicalsJson(
                    rawJson = logicalsJson,
                    freeOnly = false,
                    hideHighLoad = false,
                )
            }
            if (baseServers.isEmpty()) {
                val msg = "Proton returned no servers in /downloads sync (check login or filters)"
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

            val summary = "Synced ${merged.size} configs ($wg WG, $udp UDP, $tcp TCP) across $countries countries"
            ProtonStore.updateSyncStatus(syncing = false, status = summary, error = null)
            AppLog.info(LogCategory.PROTON, "$summary [realOvpnCert=${activeSession.ovpnCaCertPem.isNotBlank()}]")

            SyncResult(
                ok = true,
                serverCount = merged.size,
                wgCount = wg,
                ovpnUdpCount = udp,
                ovpnTcpCount = tcp,
                countryCount = countries,
                hasRealOvpnCert = activeSession.ovpnCaCertPem.isNotBlank(),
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
        ProtonStore.updateSyncStatus(syncing = true, status = "Generating WireGuard keys…", error = null)
        AppLog.info(LogCategory.PROTON, "Starting Proton VPN full sync (freeOnly=${protonSettings.freeOnly} hideHighLoad=${protonSettings.hideHighLoad})")

        try {
            if (!session.isLoggedIn) {
                val msg = "Proton session missing — please sign in via WebView first"
                ProtonStore.updateSyncStatus(syncing = false, error = msg)
                return@withContext SyncResult(ok = false, error = msg)
            }

            var activeSession = ensureKeyPair(session)
            val cookieHeader = buildString {
                append("AUTH-").append(activeSession.uid).append('=').append(activeSession.authToken)
                if (activeSession.sessionId.isNotBlank()) {
                    append("; Session-Id=").append(activeSession.sessionId)
                }
            }
            val webVer = activeSession.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION }

            // 1. Register WireGuard persistent certificate
            ProtonStore.updateSyncStatus(syncing = true, status = "Registering WireGuard key…")
            val certBody = JSONObject()
                .put("ClientPublicKey", activeSession.clientPublicKey)
                .put("Mode", "persistent")
                .put("DeviceName", activeSession.deviceName.ifBlank { "Aimobix-Android" })
                .put(
                    "Features",
                    JSONObject()
                        .put("NetShieldLevel", protonSettings.netShieldLevel.coerceIn(0, 2))
                        .put("RandomNAT", protonSettings.moderateNat)
                        .put("SafeMode", false)
                        .put("SplitTCP", protonSettings.vpnAccelerator)
                )
                .toString()

            var certJson = ""
            runCatching {
                val certReq = Request.Builder()
                    .url("$BASE_URL/api/vpn/v1/certificate")
                    .header("Accept", "application/vnd.protonmail.v1+json")
                    .header("Content-Type", "application/json")
                    .header("x-pm-appversion", webVer)
                    .header("x-pm-uid", activeSession.uid)
                    .header("Cookie", cookieHeader)
                    .post(certBody.toRequestBody(JSON_MEDIA))
                    .build()
                client.newCall(certReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        certJson = raw
                        AppLog.info(LogCategory.PROTON, "Proton WG certificate registered")
                    } else {
                        AppLog.warn(LogCategory.PROTON, "Certificate HTTP ${resp.code}: ${raw.take(120)}")
                    }
                }
            }

            // 2. Fetch OpenVPN credentials (`/api/vpn/v2` -> `VPN.Name`, `VPN.Password`, `MaxTier`)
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

            // 3. Fetch ALL logical servers across ALL countries (`linux-vpn@4.14.1` returns complete list!)
            ProtonStore.updateSyncStatus(syncing = true, status = "Fetching all Proton servers…")
            var logicalsJson = ""
            var usedVer = webVer
            val candidates = listOf(
                "$BASE_URL/api/vpn/v1/logicals?SecureCoreFilter=all" to ProtonSession.FULL_LIST_APP_VERSION,
                "$BASE_URL/api/vpn/v1/logicals?SecureCoreFilter=all" to webVer,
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
                throw IllegalStateException("Could not fetch Proton server list (session may be expired — sign in again via WebView)")
            }

            // 4. Fetch a real live `.ovpn` template from `/api/vpn/config` to extract Proton's current CA & TLS-crypt key!
            var sampleOvpn = ""
            val firstServer = ProtonConfigBuilder.parseLogicalsJson(logicalsJson).firstOrNull()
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

            // 5. Ingest, expand ALL 3 protocols (`WireGuard`, `OpenVPN UDP`, `OpenVPN TCP`), persist!
            ingestWebViewSyncPayload(
                session = activeSession,
                protonSettings = protonSettings,
                logicalsJson = logicalsJson,
                vpnInfoJson = vpnInfoJson,
                sampleOvpnText = sampleOvpn,
                certJson = certJson,
                appVersionUsed = webVer,
            ).also {
                if (it.ok) {
                    AppLog.info(LogCategory.PROTON, "Logicals fetched with appVersion=$usedVer")
                }
            }
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            AppLog.error(LogCategory.PROTON, "Proton sync failed: $msg")
            ProtonStore.updateSyncStatus(syncing = false, error = msg)
            SyncResult(ok = false, error = msg)
        }
    }

    /** Real protocol-aware single-config reachability & RTT latency test. */
    suspend fun probeSingleServerLatency(server: ProtonServer): ProtonServer =
        withContext(Dispatchers.IO) {
            val rtt = probeHostForProtocol(server.entryIp, server.protocol)
            if (rtt > 0) server.copy(delayMs = rtt, consecutiveFailures = 0)
            else server.copy(delayMs = 0, consecutiveFailures = server.consecutiveFailures + 1)
        }

    /**
     * Tests **ALL** Proton configs in parallel batches, deduplicating probes by `(entryIp, protocol)`
     * so testing 1,000+ configs across all countries stays fast and responsive.
     */
    suspend fun probeServersLatency(
        servers: List<ProtonServer>,
        onBatchUpdated: (List<ProtonServer>) -> Unit,
    ): List<ProtonServer> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyList()
        val semaphore = Semaphore(18)
        val uniqueTargets = servers
            .map { it.entryIp to it.protocol }
            .distinct()
            .filter { it.first.isNotBlank() }

        val rttMap = java.util.concurrent.ConcurrentHashMap<Pair<String, ProtonProtocol>, Int>()
        val chunks = uniqueTargets.chunked(24)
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

    private fun probeHostForProtocol(host: String, protocol: ProtonProtocol): Int {
        if (host.isBlank()) return -1
        val ports = when (protocol) {
            ProtonProtocol.OPENVPN_TCP -> listOf(443, 8443, 7770)
            ProtonProtocol.OPENVPN_UDP -> listOf(443, 1194, 5060)
            ProtonProtocol.WIREGUARD -> listOf(443, 51820)
        }
        for (port in ports) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 1_400)
                    true
                }
            }.getOrDefault(false)
            if (ok) {
                return (SystemClock.elapsedRealtime() - t0).toInt().coerceAtLeast(1)
            }
        }
        return -1
    }
}
