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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Real Proton VPN API client operating against the user's own authenticated session captured
 * via the in-app WebView login/signup dialog (`AUTH-<uid>`, `Session-Id`, `x-pm-uid`):
 *  1. Generates a real Curve25519/X25519 WireGuard keypair locally (`com.wireguard.crypto.KeyPair`).
 *  2. Registers a persistent certificate (`POST /api/vpn/v1/certificate`) with NetShield,
 *     Moderate NAT, and VPN Accelerator features.
 *  3. Fetches ALL real servers (`GET /api/vpn/logicals`), synthesizes both WireGuard `.conf`
 *     AND OpenVPN `.ovpn` files on disk, and preserves any user-imported `.conf`/`.ovpn`.
 *  4. Probes real endpoint reachability + latency (parallel bounded TCP probes).
 */
object ProtonApiClient {

    private const val BASE_URL = "https://account.protonvpn.com"
    private val JSON_MEDIA = "application/json".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    data class SyncResult(
        val ok: Boolean,
        val serverCount: Int = 0,
        val wgCount: Int = 0,
        val ovpnCount: Int = 0,
        val error: String? = null,
    )

    suspend fun syncAccountConfigs(
        session: ProtonSession,
        protonSettings: ProtonSettings,
    ): SyncResult = withContext(Dispatchers.IO) {
        ProtonStore.updateSyncStatus(syncing = true, status = "Generating WireGuard keys…", error = null)
        AppLog.info(LogCategory.PROTON, "Starting Proton VPN config sync (freeOnly=${protonSettings.freeOnly} netShield=${protonSettings.netShieldLevel})")

        try {
            if (!session.isLoggedIn) {
                val msg = "Proton session missing — please sign in via WebView first"
                ProtonStore.updateSyncStatus(syncing = false, error = msg)
                return@withContext SyncResult(ok = false, error = msg)
            }

            // Step 1: Ensure we have a real Curve25519/X25519 keypair.
            var activeSession = session
            if (!activeSession.hasKeyPair) {
                val kp = KeyPair()
                activeSession = activeSession.copy(
                    clientPrivateKey = kp.privateKey.toBase64(),
                    clientPublicKey = kp.publicKey.toBase64(),
                )
                AppLog.info(LogCategory.PROTON, "Generated local WireGuard X25519 keypair")
            }

            val cookieHeader = buildString {
                append("AUTH-").append(activeSession.uid).append('=').append(activeSession.authToken)
                if (activeSession.sessionId.isNotBlank()) {
                    append("; Session-Id=").append(activeSession.sessionId)
                }
            }

            // Step 2: Register client public key with Proton certificate API.
            ProtonStore.updateSyncStatus(syncing = true, status = "Registering certificate with Proton…")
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

            val certReq = Request.Builder()
                .url("$BASE_URL/api/vpn/v1/certificate")
                .header("Accept", "application/vnd.protonmail.v1+json")
                .header("Content-Type", "application/json")
                .header("x-pm-appversion", activeSession.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION })
                .header("x-pm-uid", activeSession.uid)
                .header("Cookie", cookieHeader)
                .post(certBody.toRequestBody(JSON_MEDIA))
                .build()

            var certNote = ""
            client.newCall(certReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                    val serial = obj?.optString("SerialNumber").orEmpty()
                    activeSession = activeSession.copy(
                        certificateId = serial,
                        fetchedAtEpochMs = System.currentTimeMillis(),
                    )
                    AppLog.info(LogCategory.PROTON, "Proton WG certificate registered (serial=${serial.take(10)})")
                } else {
                    certNote = "cert HTTP ${resp.code}"
                    AppLog.warn(LogCategory.PROTON, "Certificate registration returned HTTP ${resp.code}: ${raw.take(140)}")
                }
            }

            // Step 3: Fetch ALL real logical servers for this account.
            ProtonStore.updateSyncStatus(syncing = true, status = "Fetching Proton servers…")
            val logicalsReq = Request.Builder()
                .url("$BASE_URL/api/vpn/logicals")
                .header("Accept", "application/vnd.protonmail.v1+json")
                .header("x-pm-appversion", activeSession.appVersion.ifBlank { ProtonSession.DEFAULT_WEB_APP_VERSION })
                .header("x-pm-uid", activeSession.uid)
                .header("Cookie", cookieHeader)
                .get()
                .build()

            val parsedServers: List<ProtonServer> = client.newCall(logicalsReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Proton logicals HTTP ${resp.code}${if (certNote.isNotBlank()) " ($certNote)" else ""}")
                }
                ProtonConfigBuilder.parseLogicalsJson(
                    rawJson = raw,
                    freeOnly = protonSettings.freeOnly,
                    hideHighLoad = protonSettings.hideHighLoad,
                )
            }

            if (parsedServers.isEmpty()) {
                throw IllegalStateException("No matching Proton servers returned (check login or Free/Load filters)")
            }

            // Preserve any user-imported custom `.conf` files and cap auto-exported files to keep disk lean.
            val customExisting = ProtonStore.getServers().filter { it.isCustomImported }
            val merged = customExisting + parsedServers
            activeSession = activeSession.copy(fetchedAtEpochMs = System.currentTimeMillis())
            ProtonStore.saveSession(activeSession)
            ProtonStore.saveServers(merged)

            // Persist a curated batch of ready-to-export WG/OVPN files immediately on disk.
            val exportSample = parsedServers.take(20)
            for (srv in exportSample) {
                val wg = ProtonConfigBuilder.buildWireGuardConf(
                    server = srv,
                    session = activeSession,
                    policy = io.aimobix.vpn.model.GlobalVpnPolicy(protonSettings = protonSettings),
                    mtu = SpeedConfigProfile.CELLULAR_SAFE_MTU,
                )
                val ovpn = ProtonConfigBuilder.buildOpenVpnProfile(srv, protonSettings)
                ProtonStore.writeExportFiles(srv, wg, ovpn)
            }

            val wgCount = merged.count { it.publicKey.isNotBlank() || it.customWgConf.isNotBlank() }
            val statusText = if (certNote.isNotBlank()) {
                "Loaded ${merged.size} servers ($certNote — check plan or import .conf)"
            } else {
                "Synced ${merged.size} WireGuard & OpenVPN configs"
            }
            ProtonStore.updateSyncStatus(syncing = false, status = statusText, error = if (certNote.isNotBlank()) certNote else null)
            AppLog.info(LogCategory.PROTON, statusText)
            SyncResult(ok = true, serverCount = merged.size, wgCount = wgCount, ovpnCount = merged.size)
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            AppLog.error(LogCategory.PROTON, "Proton sync failed: $msg")
            ProtonStore.updateSyncStatus(syncing = false, error = msg)
            SyncResult(ok = false, error = msg)
        }
    }

    /**
     * Real bounded parallel reachability & RTT latency probe across Proton servers
     * (probes TCP:443 / TCP:51820 fallback since Android apps cannot emit raw ICMP without root).
     */
    suspend fun probeServersLatency(
        servers: List<ProtonServer>,
        limit: Int = 32,
        onBatchUpdated: (List<ProtonServer>) -> Unit,
    ): List<ProtonServer> = withContext(Dispatchers.IO) {
        if (servers.isEmpty()) return@withContext emptyList()
        val semaphore = Semaphore(8)
        val targets = servers.take(limit)
        val measured = coroutineScope {
            targets.map { srv ->
                async {
                    semaphore.withPermit {
                        val rtt = probeSingleServer(srv.entryIp)
                        if (rtt > 0) srv.copy(delayMs = rtt, consecutiveFailures = 0)
                        else srv.copy(delayMs = 0, consecutiveFailures = srv.consecutiveFailures + 1)
                    }
                }
            }.awaitAll()
        }
        val measuredMap = measured.associateBy { it.tag }
        val updatedAll = servers.map { measuredMap[it.tag] ?: it }
            .sortedWith(
                compareBy<ProtonServer>(
                    { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
                    { if (it.delayMs > 0) it.delayMs else Int.MAX_VALUE },
                    { it.tier },
                    { it.loadPercent },
                )
            )
        ProtonStore.saveServers(updatedAll)
        onBatchUpdated(updatedAll)
        updatedAll
    }

    private fun probeSingleServer(host: String): Int {
        if (host.isBlank()) return -1
        for (port in listOf(443, 51820)) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 1_800)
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
