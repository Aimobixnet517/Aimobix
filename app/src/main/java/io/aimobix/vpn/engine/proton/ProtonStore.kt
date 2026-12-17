package io.aimobix.vpn.engine.proton

import android.content.Context
import android.content.SharedPreferences
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.security.SecureVault
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Hardware-backed encrypted local persistence for Proton VPN session, OpenVPN credentials,
 * live Proton CA/TLS-crypt certificates, ALL multi-protocol servers (`WireGuard`, `OpenVPN UDP`,
 * `OpenVPN TCP`), and exported configs (`filesDir/proton/`, `0600`, `allowBackup=false`).
 *
 *  - Every sensitive preference & `servers.json` payload is AES-256-GCM encrypted via [SecureVault].
 *  - Legacy plaintext records from older builds migrate transparently on first read.
 *  - Stale exported `.conf`/`.ovpn` files older than 24h are purged automatically on startup,
 *    and signing out wipes ALL exported config files immediately.
 */
object ProtonStore {

    private const val PREFS_NAME = "aimobix_proton_v1"
    private const val KEY_UID = "uid"
    private const val KEY_AUTH = "auth_token"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_APP_VER = "app_ver"
    private const val KEY_PRIV = "wg_priv"
    private const val KEY_PUB = "wg_pub"
    private const val KEY_ED_SEED = "ed25519_seed"
    private const val KEY_ED_PEM = "ed25519_pem"
    private const val KEY_CERT_REG = "cert_registered"
    private const val KEY_CERT_EXP = "cert_expires_ms"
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
    private const val KEY_LAST_WG_PORT = "last_wg_port"
    private const val KEY_LAST_WG_TAG = "last_wg_tag"
    private const val KEY_NEEDS_WEB_WIPE = "needs_web_wipe"
    private const val DIR_NAME = "proton"
    private const val SERVERS_FILE = "servers.json"
    private const val MAX_EXPORT_AGE_MS = 24L * 60L * 60L * 1000L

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

    fun init(context: Context, forceReload: Boolean = false) {
        if (initialized && !forceReload) return
        synchronized(lock) {
            if (initialized && !forceReload) return
            val appCtx = context.applicationContext
            val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            val dir = File(appCtx.filesDir, DIR_NAME).apply { mkdirs() }
            rootDir = dir
            if (!forceReload) purgeStaleExports(dir)
            val loadedSession = readSession(p)
            sessionCache = loadedSession
            val serversFile = File(dir, SERVERS_FILE)
            val loadedServers = readServers(serversFile)
            // Keep ONLY servers matching the user's real Proton account tier (purge legacy paid/SecureCore/Tor).
            val filteredServers = loadedServers.filter { srv ->
                srv.isCustomImported || (srv.tier <= loadedSession.maxTier && !srv.isSecureCore && !srv.isTor)
            }
            serversCache = filteredServers
            if (filteredServers.size != loadedServers.size) {
                saveServersLocked(filteredServers)
            }
            // Transparent one-time encryption migration for existing plaintext installs
            if (needsPrefsMigration(p)) {
                saveSessionLocked(loadedSession)
            }
            if (serversFile.exists() && filteredServers.isNotEmpty()) {
                val raw = runCatching { serversFile.readText(Charsets.UTF_8) }.getOrDefault("")
                if (!SecureVault.isEncrypted(raw)) {
                    saveServersLocked(filteredServers)
                }
            }
            initialized = true
            publishUiState()
        }
    }

    fun getSession(): ProtonSession = synchronized(lock) { sessionCache }

    fun saveSession(session: ProtonSession) {
        synchronized(lock) {
            sessionCache = session
            saveSessionLocked(session)
            publishUiState()
        }
    }

    private fun saveSessionLocked(session: ProtonSession) {
        prefs?.edit()
            ?.putString(KEY_UID, SecureVault.encrypt(session.uid))
            ?.putString(KEY_AUTH, SecureVault.encrypt(session.authToken))
            ?.putString(KEY_SESSION_ID, SecureVault.encrypt(session.sessionId))
            ?.putString(KEY_APP_VER, session.appVersion)
            ?.putString(KEY_PRIV, SecureVault.encrypt(session.clientPrivateKey))
            ?.putString(KEY_PUB, session.clientPublicKey)
            ?.putString(KEY_ED_SEED, SecureVault.encrypt(session.ed25519SeedBase64))
            ?.putString(KEY_ED_PEM, session.ed25519PublicPem)
            ?.putBoolean(KEY_CERT_REG, session.certRegistered)
            ?.putLong(KEY_CERT_EXP, session.certExpiresAtEpochMs)
            ?.putString(KEY_ADDR, session.clientAddress)
            ?.putString(KEY_CERT_ID, session.certificateId)
            ?.putString(KEY_EMAIL, SecureVault.encrypt(session.accountEmail))
            ?.putLong(KEY_FETCHED_MS, session.fetchedAtEpochMs)
            ?.putString(KEY_OVPN_USER, SecureVault.encrypt(session.openVpnUsername))
            ?.putString(KEY_OVPN_PASS, SecureVault.encrypt(session.openVpnPassword))
            ?.putInt(KEY_MAX_TIER, session.maxTier)
            ?.putString(KEY_OVPN_CA, SecureVault.encrypt(session.ovpnCaCertPem))
            ?.putString(KEY_OVPN_TLS_CRYPT, SecureVault.encrypt(session.ovpnTlsCryptPem))
            ?.apply()
    }

    fun clearSession(markWebWipeNeeded: Boolean = true) {
        synchronized(lock) {
            sessionCache = ProtonSession()
            serversCache = serversCache.filter { it.isCustomImported }
            prefs?.edit()
                ?.clear()
                ?.putBoolean(KEY_NEEDS_WEB_WIPE, markWebWipeNeeded)
                ?.commit()
            saveServersLocked(serversCache)
            rootDir?.let { dir ->
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && (f.name.endsWith(".conf") || f.name.endsWith(".ovpn"))) {
                        runCatching { f.delete() }
                    }
                }
            }
            publishUiState(status = "Signed out")
        }
        AppLog.info(LogCategory.PROTON, "Proton session, keys & exported files wiped securely (webWipe=$markWebWipeNeeded)")
    }

    fun needsWebCookieWipe(): Boolean = synchronized(lock) {
        prefs?.getBoolean(KEY_NEEDS_WEB_WIPE, false) ?: false
    }

    fun clearWebCookieWipeFlag() {
        synchronized(lock) {
            prefs?.edit()?.putBoolean(KEY_NEEDS_WEB_WIPE, false)?.commit()
        }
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

    fun getLastWorkingWgPort(): Int = synchronized(lock) {
        prefs?.getInt(KEY_LAST_WG_PORT, 0) ?: 0
    }

    fun setLastWorkingWgPort(port: Int) {
        if (port <= 0) return
        synchronized(lock) {
            prefs?.edit()?.putInt(KEY_LAST_WG_PORT, port)?.apply()
        }
    }

    fun getLastWorkingWgTag(): String = synchronized(lock) {
        prefs?.getString(KEY_LAST_WG_TAG, "").orEmpty()
    }

    fun setLastWorkingWgTag(tag: String) {
        if (tag.isBlank()) return
        synchronized(lock) {
            prefs?.edit()?.putString(KEY_LAST_WG_TAG, tag)?.apply()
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
            SecureVault.restrictFilePermissions(target)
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

    private fun purgeStaleExports(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_EXPORT_AGE_MS
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".conf") || f.name.endsWith(".ovpn")) && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        }
    }

    private fun needsPrefsMigration(p: SharedPreferences): Boolean {
        val keys = listOf(KEY_UID, KEY_AUTH, KEY_PRIV, KEY_OVPN_PASS)
        return keys.any { k ->
            val v = p.getString(k, "").orEmpty()
            v.isNotEmpty() && !SecureVault.isEncrypted(v)
        }
    }

    private fun publishUiState(status: String = _uiState.value.lastStatus, error: String? = _uiState.value.lastError) {
        val wgCount = serversCache.count { it.protocol == ProtonProtocol.WIREGUARD }
        val v6Count = serversCache.count { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val udpCount = serversCache.count { it.protocol == ProtonProtocol.OPENVPN_UDP }
        val tcpCount = serversCache.count { it.protocol == ProtonProtocol.OPENVPN_TCP }
        val countries = serversCache.mapNotNull { it.countryCode.takeIf { cc -> cc.isNotBlank() } }.toSet().size
        _uiState.value = ProtonUiState(
            isLoggedIn = sessionCache.isLoggedIn,
            isSyncing = _uiState.value.isSyncing,
            accountHint = sessionCache.accountEmail.ifBlank {
                if (sessionCache.isLoggedIn) "UID ••••${sessionCache.uid.takeLast(4)}" else ""
            },
            accountEmail = sessionCache.accountEmail,
            serverCount = serversCache.size,
            wgReadyCount = wgCount,
            ipv6ReadyCount = v6Count,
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
        uid = SecureVault.decrypt(p.getString(KEY_UID, "").orEmpty()),
        authToken = SecureVault.decrypt(p.getString(KEY_AUTH, "").orEmpty()),
        sessionId = SecureVault.decrypt(p.getString(KEY_SESSION_ID, "").orEmpty()),
        appVersion = p.getString(KEY_APP_VER, ProtonSession.DEFAULT_WEB_APP_VERSION)
            ?: ProtonSession.DEFAULT_WEB_APP_VERSION,
        clientPrivateKey = SecureVault.decrypt(p.getString(KEY_PRIV, "").orEmpty()),
        clientPublicKey = p.getString(KEY_PUB, "").orEmpty(),
        ed25519SeedBase64 = SecureVault.decrypt(p.getString(KEY_ED_SEED, "").orEmpty()),
        ed25519PublicPem = p.getString(KEY_ED_PEM, "").orEmpty(),
        certRegistered = p.getBoolean(KEY_CERT_REG, false),
        certExpiresAtEpochMs = p.getLong(KEY_CERT_EXP, 0L),
        clientAddress = p.getString(KEY_ADDR, "10.2.0.2/32") ?: "10.2.0.2/32",
        certificateId = p.getString(KEY_CERT_ID, "").orEmpty(),
        accountEmail = SecureVault.decrypt(p.getString(KEY_EMAIL, "").orEmpty()),
        fetchedAtEpochMs = p.getLong(KEY_FETCHED_MS, 0L),
        openVpnUsername = SecureVault.decrypt(p.getString(KEY_OVPN_USER, "").orEmpty()),
        openVpnPassword = SecureVault.decrypt(p.getString(KEY_OVPN_PASS, "").orEmpty()),
        maxTier = p.getInt(KEY_MAX_TIER, 0),
        ovpnCaCertPem = SecureVault.decrypt(p.getString(KEY_OVPN_CA, "").orEmpty()),
        ovpnTlsCryptPem = SecureVault.decrypt(p.getString(KEY_OVPN_TLS_CRYPT, "").orEmpty()),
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
                        .put("entryIpv6", s.entryIpv6)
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
            val encrypted = SecureVault.encrypt(arr.toString())
            val file = File(dir, SERVERS_FILE)
            val tmp = File(dir, "$SERVERS_FILE.tmp")
            tmp.writeText(encrypted, Charsets.UTF_8)
            SecureVault.restrictFilePermissions(tmp)
            if (!tmp.renameTo(file)) {
                file.writeText(encrypted, Charsets.UTF_8)
                SecureVault.restrictFilePermissions(file)
                tmp.delete()
            }
        }
    }

    private fun readServers(file: File): List<ProtonServer> {
        if (!file.exists() || file.length() < 4L) return emptyList()
        return runCatching {
            val raw = SecureVault.decrypt(file.readText(Charsets.UTF_8))
            if (raw.length < 2) return@runCatching emptyList()
            val arr = JSONArray(raw)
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
                        entryIpv6 = o.optString("entryIpv6"),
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
