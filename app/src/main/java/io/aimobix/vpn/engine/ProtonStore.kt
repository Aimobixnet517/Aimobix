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
 * Local-only private persistence for Proton VPN session, fetched logical servers,
 * generated WireGuard `.conf` / OpenVPN `.ovpn` files, and user-imported configs.
 * Stored inside `filesDir/proton/` (`allowBackup=false`, zero external storage).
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

    fun addCustomServer(server: ProtonServer) {
        synchronized(lock) {
            val next = (listOf(server) + serversCache.filterNot { it.tag == server.tag })
            serversCache = next
            saveServersLocked(next)
            publishUiState(status = "Imported ${server.name}")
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

    fun writeExportFiles(server: ProtonServer, wgConf: String, ovpnConf: String): Pair<File?, File?> {
        val dir = rootDir ?: return null to null
        val safeName = server.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40).ifBlank { server.tag }
        val wgFile = File(dir, "wg_$safeName.conf")
        val ovpnFile = File(dir, "ovpn_$safeName.ovpn")
        runCatching { wgFile.writeText(wgConf, Charsets.UTF_8) }
        runCatching { ovpnFile.writeText(ovpnConf, Charsets.UTF_8) }
        return wgFile.takeIf { it.exists() } to ovpnFile.takeIf { it.exists() }
    }

    private fun publishUiState(status: String = _uiState.value.lastStatus, error: String? = _uiState.value.lastError) {
        val wgCount = serversCache.count { it.publicKey.isNotBlank() || it.customWgConf.isNotBlank() }
        val ovpnCount = serversCache.size
        _uiState.value = ProtonUiState(
            isLoggedIn = sessionCache.isLoggedIn,
            isSyncing = _uiState.value.isSyncing,
            accountHint = sessionCache.accountEmail.ifBlank {
                if (sessionCache.isLoggedIn) "UID ••••${sessionCache.uid.takeLast(4)}" else ""
            },
            serverCount = serversCache.size,
            wgReadyCount = wgCount,
            ovpnReadyCount = ovpnCount,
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
