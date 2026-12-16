package io.aimobix.vpn.engine

import android.content.Context
import android.content.SharedPreferences
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local-only private persistence for Proton VPN session, OpenVPN credentials, live Proton
 * CA/TLS-crypt certificates, ALL multi-protocol servers (`WireGuard`, `OpenVPN UDP`, `OpenVPN TCP`),
 * and user-imported / WebView-downloaded configs (`filesDir/proton/`, `allowBackup=false`).
 */
object ProtonStore {

    private const val PREFS_NAME = "aimobix_proton_v1"
    private const val KEY_UID = "uid"
    private const val KEY_AUTH = "auth_token"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_APP_VER = "app_ver"
    private const val KEY_PRIV = "wg_priv"
    private const val KEY_PUB = "wg_pub"
    private const val KEY_ADDR = "wg_addr"
    private const val KEY_CERT_ID = "cert_id"
    private const val KEY_EMAIL = "email"
    private const val KEY_FETCHED_MS = "fetched_ms"
    private const val KEY_OVPN_USER = "ovpn_user"
    private const val KEY_OVPN_PASS = "ovpn_pass"
    private const val KEY_MAX_TIER = "max_tier"
    private const val KEY_OVPN_CA = "ovpn_ca_pem"
    private const val KEY_OVPN_TLS_CRYPT = "ovpn_tls_crypt_pem"
    private const val KEY_SELECTED_TAG = "selected_tag"
    private const val DIR_NAME = "proton"
    private const val SERVERS_FILE = "servers.json"

    private val lock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var rootDir: File? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var sessionCache: ProtonSession = ProtonSession()

    @Volatile
    private var serversCache: List<ProtonServer> = emptyList()

    private val _uiState = MutableStateFlow(ProtonUiState())
    val uiState: StateFlow<ProtonUiState> = _uiState.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext
            val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            val dir = File(appCtx.filesDir, DIR_NAME).apply { mkdirs() }
            rootDir = dir
            sessionCache = readSession(p)
            serversCache = readServers(File(dir, SERVERS_FILE))
            initialized = true
            publishUiState()
        }
    }

    fun getSession(): ProtonSession = synchronized(lock) { sessionCache }

    fun saveSession(session: ProtonSession) {
        synchronized(lock) {
            sessionCache = session
            prefs?.edit()
                ?.putString(KEY_UID, session.uid)
                ?.putString(KEY_AUTH, session.authToken)
                ?.putString(KEY_SESSION_ID, session.sessionId)
                ?.putString(KEY_APP_VER, session.appVersion)
                ?.putString(KEY_PRIV, session.clientPrivateKey)
                ?.putString(KEY_PUB, session.clientPublicKey)
                ?.putString(KEY_ADDR, session.clientAddress)
                ?.putString(KEY_CERT_ID, session.certificateId)
                ?.putString(KEY_EMAIL, session.accountEmail)
                ?.putLong(KEY_FETCHED_MS, session.fetchedAtEpochMs)
                ?.putString(KEY_OVPN_USER, session.openVpnUsername)
                ?.putString(KEY_OVPN_PASS, session.openVpnPassword)
                ?.putInt(KEY_MAX_TIER, session.maxTier)
                ?.putString(KEY_OVPN_CA, session.ovpnCaCertPem)
                ?.putString(KEY_OVPN_TLS_CRYPT, session.ovpnTlsCryptPem)
                ?.apply()
            publishUiState()
        }
    }

    fun clearSession() {
        synchronized(lock) {
            sessionCache = ProtonSession()
            serversCache = serversCache.filter { it.isCustomImported }
            prefs?.edit()?.clear()?.apply()
            saveServersLocked(serversCache)
            publishUiState(status = "Signed out")
        }
        AppLog.info(LogCategory.PROTON, "Proton session cleared")
    }

    fun getServers(): List<ProtonServer> = synchronized(lock) { serversCache }

    fun saveServers(servers: List<ProtonServer>) {
        synchronized(lock) {
            serversCache = servers
            saveServersLocked(servers)
            publishUiState()
        }
    }

    fun updateSingleServer(updated: ProtonServer) {
        synchronized(lock) {
            val next = serversCache.map { if (it.tag == updated.tag) updated else it }
            serversCache = next
            saveServersLocked(next)
            publishUiState()
        }
    }

    fun addCustomServer(server: ProtonServer) {
        synchronized(lock) {
            val next = listOf(server) + serversCache.filterNot { it.tag == server.tag }
            serversCache = next
            saveServersLocked(next)
            publishUiState(status = "Imported ${server.name} (${server.protocol.badge})")
        }
    }

    fun getSelectedTag(): String = synchronized(lock) {
        prefs?.getString(KEY_SELECTED_TAG, ProtonConfigBuilder.AUTO_TAG) ?: ProtonConfigBuilder.AUTO_TAG
    }

    fun setSelectedTag(tag: String) {
        synchronized(lock) {
            prefs?.edit()?.putString(KEY_SELECTED_TAG, tag.ifBlank { ProtonConfigBuilder.AUTO_TAG })?.apply()
        }
    }

    fun updateSyncStatus(syncing: Boolean, status: String = "", error: String? = null) {
        _uiState.value = _uiState.value.copy(
            isSyncing = syncing,
            lastStatus = status.ifBlank { _uiState.value.lastStatus },
            lastError = error,
        )
    }

    fun exportDirectory(): File? = rootDir

    fun writeExportFile(fileName: String, content: String): File? {
        val dir = rootDir ?: return null
        val safe = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "proton_config.ovpn" }
        val target = File(dir, safe)
        return runCatching {
            target.writeText(content, Charsets.UTF_8)
            target
        }.getOrNull()
    }

    fun writeExportFiles(server: ProtonServer, wgConf: String, ovpnConf: String): Pair<File?, File?> {
        val safeName = server.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40).ifBlank { server.tag }
        val wgFile = if (wgConf.isNotBlank()) writeExportFile("wg_$safeName.conf", wgConf) else null
        val suffix = if (server.protocol == ProtonProtocol.OPENVPN_TCP) "tcp" else "udp"
        val ovpnFile = if (ovpnConf.isNotBlank()) writeExportFile("proton_${safeName}_$suffix.ovpn", ovpnConf) else null
        return wgFile to ovpnFile
    }

    private fun publishUiState(status: String = _uiState.value.lastStatus, error: String? = _uiState.value.lastError) {
        val wgCount = serversCache.count { it.protocol == ProtonProtocol.WIREGUARD }
        val udpCount = serversCache.count { it.protocol == ProtonProtocol.OPENVPN_UDP }
        val tcpCount = serversCache.count { it.protocol == ProtonProtocol.OPENVPN_TCP }
        val countries = serversCache.mapNotNull { it.countryCode.takeIf { cc -> cc.isNotBlank() } }.toSet().size
        _uiState.value = ProtonUiState(
            isLoggedIn = sessionCache.isLoggedIn,
            isSyncing = _uiState.value.isSyncing,
            accountHint = sessionCache.accountEmail.ifBlank {
                if (sessionCache.isLoggedIn) "UID ••••${sessionCache.uid.takeLast(4)}" else ""
            },
            serverCount = serversCache.size,
            wgReadyCount = wgCount,
            ovpnUdpCount = udpCount,
            ovpnTcpCount = tcpCount,
            ovpnReadyCount = udpCount + tcpCount,
            countryCount = countries,
            openVpnUsername = sessionCache.openVpnUsername,
            openVpnPassword = sessionCache.openVpnPassword,
            hasRealOvpnCert = sessionCache.ovpnCaCertPem.isNotBlank(),
            lastSyncEpochMs = sessionCache.fetchedAtEpochMs,
            lastError = error,
            lastStatus = status,
        )
    }

    private fun readSession(p: SharedPreferences): ProtonSession = ProtonSession(
        uid = p.getString(KEY_UID, "").orEmpty(),
        authToken = p.getString(KEY_AUTH, "").orEmpty(),
        sessionId = p.getString(KEY_SESSION_ID, "").orEmpty(),
        appVersion = p.getString(KEY_APP_VER, ProtonSession.DEFAULT_WEB_APP_VERSION)
            ?: ProtonSession.DEFAULT_WEB_APP_VERSION,
        clientPrivateKey = p.getString(KEY_PRIV, "").orEmpty(),
        clientPublicKey = p.getString(KEY_PUB, "").orEmpty(),
        clientAddress = p.getString(KEY_ADDR, "10.2.0.2/32") ?: "10.2.0.2/32",
        certificateId = p.getString(KEY_CERT_ID, "").orEmpty(),
        accountEmail = p.getString(KEY_EMAIL, "").orEmpty(),
        fetchedAtEpochMs = p.getLong(KEY_FETCHED_MS, 0L),
        openVpnUsername = p.getString(KEY_OVPN_USER, "").orEmpty(),
        openVpnPassword = p.getString(KEY_OVPN_PASS, "").orEmpty(),
        maxTier = p.getInt(KEY_MAX_TIER, 0),
        ovpnCaCertPem = p.getString(KEY_OVPN_CA, "").orEmpty(),
        ovpnTlsCryptPem = p.getString(KEY_OVPN_TLS_CRYPT, "").orEmpty(),
    )

    private fun saveServersLocked(list: List<ProtonServer>) {
        val dir = rootDir ?: return
        runCatching {
            val arr = JSONArray()
            for (s in list) {
                arr.put(
                    JSONObject()
                        .put("tag", s.tag)
                        .put("name", s.name)
                        .put("cc", s.countryCode)
                        .put("country", s.country)
                        .put("city", s.city)
                        .put("entryIp", s.entryIp)
                        .put("exitIp", s.exitIp)
                        .put("pubKey", s.publicKey)
                        .put("domain", s.domain)
                        .put("logicalId", s.logicalId)
                        .put("protocol", s.protocol.key)
                        .put("ports", JSONArray(s.ports))
                        .put("load", s.loadPercent)
                        .put("score", s.score)
                        .put("tier", s.tier)
                        .put("features", s.features)
                        .put("delayMs", s.delayMs)
                        .put("fails", s.consecutiveFailures)
                        .put("custom", s.isCustomImported)
                        .put("wgConf", s.customWgConf)
                        .put("ovpnConf", s.customOvpnConf)
                )
            }
            val file = File(dir, SERVERS_FILE)
            val tmp = File(dir, "$SERVERS_FILE.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun readServers(file: File): List<ProtonServer> {
        if (!file.exists() || file.length() < 4L) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val out = ArrayList<ProtonServer>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val proto = ProtonProtocol.fromKey(o.optString("protocol"))
                val portsArr = o.optJSONArray("ports")
                val ports = if (portsArr != null && portsArr.length() > 0) {
                    (0 until portsArr.length()).mapNotNull { idx -> portsArr.optInt(idx).takeIf { it > 0 } }
                } else {
                    proto.defaultPorts
                }
                out.add(
                    ProtonServer(
                        tag = o.optString("tag"),
                        name = o.optString("name"),
                        countryCode = o.optString("cc"),
                        country = o.optString("country"),
                        city = o.optString("city"),
                        entryIp = o.optString("entryIp"),
                        exitIp = o.optString("exitIp"),
                        publicKey = o.optString("pubKey"),
                        domain = o.optString("domain"),
                        logicalId = o.optString("logicalId"),
                        protocol = proto,
                        ports = ports,
                        loadPercent = o.optInt("load", 0),
                        score = o.optDouble("score", 99.0),
                        tier = o.optInt("tier", 0),
                        features = o.optInt("features", 0),
                        delayMs = o.optInt("delayMs", 0),
                        consecutiveFailures = o.optInt("fails", 0),
                        isCustomImported = o.optBoolean("custom", false),
                        customWgConf = o.optString("wgConf"),
                        customOvpnConf = o.optString("ovpnConf"),
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }
}
