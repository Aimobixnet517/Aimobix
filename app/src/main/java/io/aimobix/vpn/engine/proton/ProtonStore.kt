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
import java.util.UUID

/**
 * Encrypted local persistence for multiple Proton accounts. Each account has its
 * own session, server cache, selected server, and last-working WireGuard route.
 * Account metadata and credentials are encrypted with [SecureVault]. Imported
 * custom configs are shared across accounts. Exported configs are removed when
 * the active account changes and are purged after 24 hours.
 */
object ProtonStore {

    private const val PREFS_NAME = "aimobix_proton_v1"
    private const val ACCOUNT_PREFS_PREFIX = "aimobix_proton_account_"
    private const val KEY_ACCOUNTS = "accounts_v2"
    private const val KEY_ACTIVE_ACCOUNT_ID = "active_account_id"
    private const val KEY_UID = "uid"
    private const val KEY_AUTH = "auth_token"
    private const val KEY_SESSION_ID = "session_id"
    private const val KEY_APP_VER = "app_ver"
    private const val KEY_PRIV = "wg_priv"
    private const val KEY_PUB = "wg_pub"
    private const val KEY_ED_SEED = "ed25519_seed"
    private const val KEY_ED_PEM = "ed25519_pem"
    private const val KEY_CERT_OPTIONS = "cert_requested_options"
    private const val KEY_CERT_DEFAULTS = "cert_used_defaults"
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
    private const val KEY_SELECTED_PROTOCOL_FILTER = "selected_protocol_filter"
    private const val KEY_LAST_WG_PORT = "last_wg_port"
    private const val KEY_LAST_WG_TAG = "last_wg_tag"
    private const val KEY_NEEDS_WEB_WIPE = "needs_web_wipe"
    private const val DIR_NAME = "proton"
    private const val LEGACY_SERVERS_FILE = "servers.json"
    private const val CUSTOM_SERVERS_FILE = "custom-servers.json"
    private const val MAX_EXPORT_AGE_MS = 24L * 60L * 60L * 1000L
    private const val DEFAULT_ACCOUNT_ID = "default"

    private val lock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var rootDir: File? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    /** A pending login is isolated until a new account has fully synced successfully. */
    @Volatile
    private var pendingAccountId: String? = null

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
            appContext = appCtx
            val p = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            val dir = File(appCtx.filesDir, DIR_NAME).apply { mkdirs() }
            rootDir = dir
            if (!forceReload) purgeStaleExports(dir)

            migrateLegacyStateLocked(p, dir)

            var activeId = p.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
            val accountRows = readAccountSummariesLocked()
            if (activeId.isNotBlank() && accountRows.none { it.id == activeId }) {
                val stored = loadSessionLocked(activeId)
                if (stored.isLoggedIn) {
                    upsertAccountLocked(activeId, stored)
                } else {
                    activeId = ""
                }
            }
            if (activeId.isBlank()) {
                activeId = readAccountSummariesLocked().firstOrNull()?.id.orEmpty()
                p.edit().putString(KEY_ACTIVE_ACCOUNT_ID, activeId).apply()
            }

            sessionCache = loadSessionLocked(activeId.ifBlank { DEFAULT_ACCOUNT_ID })
            if (sessionCache.isLoggedIn && activeId.isNotBlank()) {
                upsertAccountLocked(activeId, sessionCache)
            }
            serversCache = loadServersForLocked(activeId.ifBlank { DEFAULT_ACCOUNT_ID }, sessionCache)
            initialized = true
            publishUiState()
        }
    }

    /** Encrypted account rows, suitable for masked account-management UI. */
    fun accounts(): List<ProtonAccountSummary> = synchronized(lock) {
        readAccountSummariesLocked()
    }

    fun activeAccountId(): String = synchronized(lock) {
        prefs?.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
    }

    /**
     * Select a previously saved account. The active Proton tunnel should be
     * disconnected by the caller before switching. Account-specific servers and
     * credentials are loaded atomically; temporary exported configs are wiped.
     */
    fun selectAccount(id: String): Boolean = synchronized(lock) {
        if (pendingAccountId != null) return@synchronized false
        val account = readAccountSummariesLocked().firstOrNull { it.id == id }
            ?: return@synchronized false
        if (prefs?.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty() == account.id) return@synchronized true

        prefs?.edit()?.putString(KEY_ACTIVE_ACCOUNT_ID, account.id)?.apply()
        sessionCache = loadSessionLocked(account.id)
        serversCache = loadServersForLocked(account.id, sessionCache)
        clearExportFilesLocked()
        publishUiState()
        true
    }

    /** Start a separate WebView login without exposing or overwriting the current account. */
    fun beginAddAccountLogin(): Boolean = synchronized(lock) {
        if (pendingAccountId != null) return@synchronized true
        val id = UUID.randomUUID().toString()
        pendingAccountId = id
        accountPrefs(id)?.edit()?.clear()?.commit()
        serverFile(id)?.delete()
        true
    }

    fun hasPendingAccountLogin(): Boolean = synchronized(lock) { pendingAccountId != null }

    /** Promote a successfully authenticated and synced pending account to active. */
    fun completePendingAccountLogin(): Boolean = synchronized(lock) {
        val id = pendingAccountId ?: return@synchronized false
        val pendingSession = loadSessionLocked(id)
        if (!pendingSession.isLoggedIn) return@synchronized false

        upsertAccountLocked(id, pendingSession)
        prefs?.edit()?.putString(KEY_ACTIVE_ACCOUNT_ID, id)?.apply()
        sessionCache = pendingSession
        serversCache = loadServersForLocked(id, pendingSession)
        pendingAccountId = null
        clearExportFilesLocked()
        publishUiState(status = "Account added")
        true
    }

    /** Abandon a cancelled/failed add-account WebView flow, preserving the old active account. */
    fun cancelPendingAccountLogin() {
        synchronized(lock) {
            val id = pendingAccountId ?: return
            pendingAccountId = null
            accountPrefs(id)?.edit()?.clear()?.commit()
            serverFile(id)?.delete()
            publishUiState()
        }
    }

    /** Returns the pending login session to WebView/API code, otherwise the active session. */
    fun getSession(): ProtonSession = synchronized(lock) {
        val id = pendingAccountId ?: activeStorageIdLocked()
        if (pendingAccountId != null) loadSessionLocked(id) else sessionCache
    }

    fun saveSession(session: ProtonSession) {
        synchronized(lock) {
            val pendingId = pendingAccountId
            if (pendingId != null) {
                accountPrefs(pendingId)?.let { saveSessionLocked(session, it) }
                return
            }

            var activeId = prefs?.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
            if (session.isLoggedIn && activeId.isBlank()) {
                // First sign-in: keep the pre-login local identity in its own bucket,
                // then create a stable account ID for this Proton session.
                activeId = UUID.randomUUID().toString()
                prefs?.edit()?.putString(KEY_ACTIVE_ACCOUNT_ID, activeId)?.apply()
                val defaultPrefs = accountPrefs(DEFAULT_ACCOUNT_ID)
                val initialSelection = defaultPrefs?.getString(KEY_SELECTED_TAG, ProtonConfigBuilder.AUTO_TAG)
                    ?: ProtonConfigBuilder.AUTO_TAG
                accountPrefs(activeId)?.edit()
                    ?.putString(KEY_SELECTED_TAG, initialSelection)
                    ?.apply()
            }

            val storageId = activeId.ifBlank { DEFAULT_ACCOUNT_ID }
            val targetPrefs = accountPrefs(storageId)
            if (targetPrefs != null) saveSessionLocked(session, targetPrefs)
            if (activeId.isBlank() || storageId == activeId) sessionCache = session

            if (session.isLoggedIn && activeId.isNotBlank()) {
                upsertAccountLocked(activeId, session)
                serversCache = loadServersForLocked(activeId, session)
            }
            publishUiState()
        }
    }

    /** Sign out and remove only the active account; other saved accounts remain available. */
    fun clearSession(markWebWipeNeeded: Boolean = true) {
        synchronized(lock) {
            pendingAccountId?.let { pending ->
                accountPrefs(pending)?.edit()?.clear()?.commit()
                serverFile(pending)?.delete()
            }
            pendingAccountId = null

            val activeId = prefs?.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty()
            val remaining = readAccountSummariesLocked().filterNot { it.id == activeId }
            if (activeId.isNotBlank()) {
                accountPrefs(activeId)?.edit()?.clear()?.commit()
                serverFile(activeId)?.delete()
            }
            writeAccountSummariesLocked(remaining)
            val nextId = remaining.firstOrNull()?.id.orEmpty()
            prefs?.edit()
                ?.putString(KEY_ACTIVE_ACCOUNT_ID, nextId)
                ?.putBoolean(KEY_NEEDS_WEB_WIPE, markWebWipeNeeded)
                ?.apply()

            sessionCache = loadSessionLocked(nextId.ifBlank { DEFAULT_ACCOUNT_ID })
            serversCache = loadServersForLocked(nextId.ifBlank { DEFAULT_ACCOUNT_ID }, sessionCache)
            clearExportFilesLocked()
            publishUiState(status = "Signed out")
        }
        AppLog.info(LogCategory.PROTON, "Active Proton account removed locally; other saved accounts retained (webWipe=$markWebWipeNeeded)")
    }

    fun needsWebCookieWipe(): Boolean = synchronized(lock) {
        prefs?.getBoolean(KEY_NEEDS_WEB_WIPE, false) ?: false
    }

    fun clearWebCookieWipeFlag() {
        synchronized(lock) {
            prefs?.edit()?.putBoolean(KEY_NEEDS_WEB_WIPE, false)?.commit()
        }
    }

    fun getServers(): List<ProtonServer> = synchronized(lock) {
        val pending = pendingAccountId
        if (pending != null) loadServersForLocked(pending, loadSessionLocked(pending)) else serversCache
    }

    fun saveServers(servers: List<ProtonServer>) {
        synchronized(lock) {
            val storageId = activeStorageIdLocked()
            persistServersLocked(storageId, servers)
            val effective = mergeWithCustomServersLocked(servers.filterNot { it.isCustomImported })
            if (pendingAccountId == null) {
                serversCache = effective
                publishUiState()
            }
        }
    }

    fun updateSingleServer(updated: ProtonServer) {
        synchronized(lock) {
            val current = getServersLocked()
            val next = current.map { if (it.tag == updated.tag) updated else it }
            val merged = if (current.none { it.tag == updated.tag }) listOf(updated) + current else next
            val storageId = activeStorageIdLocked()
            persistServersLocked(storageId, merged)
            if (pendingAccountId == null) {
                serversCache = mergeWithCustomServersLocked(merged.filterNot { it.isCustomImported })
                publishUiState()
            }
        }
    }

    fun addCustomServer(server: ProtonServer) {
        synchronized(lock) {
            val current = getServersLocked()
            val next = listOf(server) + current.filterNot { it.tag == server.tag }
            val storageId = activeStorageIdLocked()
            persistServersLocked(storageId, next)
            if (pendingAccountId == null) {
                serversCache = mergeWithCustomServersLocked(next.filterNot { it.isCustomImported })
                publishUiState(status = "Imported ${server.name} (${server.protocol.badge})")
            }
        }
    }

    fun getSelectedTag(): String = synchronized(lock) {
        val targetPrefs = accountPrefs(activeStorageIdLocked())
        targetPrefs?.getString(KEY_SELECTED_TAG, ProtonConfigBuilder.AUTO_TAG)
            ?: ProtonConfigBuilder.AUTO_TAG
    }

    fun setSelectedTag(tag: String) {
        synchronized(lock) {
            accountPrefs(activeStorageIdLocked())?.edit()
                ?.putString(KEY_SELECTED_TAG, tag.ifBlank { ProtonConfigBuilder.AUTO_TAG })
                ?.apply()
        }
    }

    /** Persists the selected server and protocol together before async service dispatch. */
    fun selectConfig(tag: String, protocolFilter: String? = null): String = synchronized(lock) {
        val targetPrefs = accountPrefs(activeStorageIdLocked())
        val currentFilter = targetPrefs
            ?.getString(KEY_SELECTED_PROTOCOL_FILTER, ProtonProtocol.WIREGUARD.key)
            .orEmpty()
        val selection = resolveProtonConfigSelection(
            servers = getServersLocked(),
            requestedTag = tag,
            requestedProtocolFilter = protocolFilter,
            currentProtocolFilter = currentFilter,
        )
        targetPrefs?.edit()
            ?.putString(KEY_SELECTED_TAG, selection.tag)
            ?.putString(KEY_SELECTED_PROTOCOL_FILTER, selection.protocolFilter)
            ?.apply()
        selection.protocolFilter
    }

    fun getSelectedProtocolFilter(): String = synchronized(lock) {
        val stored = accountPrefs(activeStorageIdLocked())
            ?.getString(KEY_SELECTED_PROTOCOL_FILTER, ProtonProtocol.WIREGUARD.key)
            .orEmpty()
        normalizeStoredProtocolFilter(stored)
    }

    fun setSelectedProtocolFilter(protocolFilter: String) {
        val safeFilter = normalizeStoredProtocolFilter(protocolFilter)
        synchronized(lock) {
            accountPrefs(activeStorageIdLocked())?.edit()
                ?.putString(KEY_SELECTED_PROTOCOL_FILTER, safeFilter)
                ?.apply()
        }
    }

    private fun normalizeStoredProtocolFilter(protocolFilter: String): String {
        val normalized = protocolFilter.trim().lowercase(java.util.Locale.ROOT)
        return if (normalized == "all" || ProtonProtocol.entries.any { it.key == normalized }) {
            normalized
        } else {
            ProtonProtocol.WIREGUARD.key
        }
    }

    fun getLastWorkingWgPort(): Int = synchronized(lock) {
        accountPrefs(activeStorageIdLocked())?.getInt(KEY_LAST_WG_PORT, 0) ?: 0
    }

    fun setLastWorkingWgPort(port: Int) {
        if (port <= 0) return
        synchronized(lock) {
            accountPrefs(activeStorageIdLocked())?.edit()?.putInt(KEY_LAST_WG_PORT, port)?.apply()
        }
    }

    fun getLastWorkingWgTag(): String = synchronized(lock) {
        accountPrefs(activeStorageIdLocked())?.getString(KEY_LAST_WG_TAG, "").orEmpty()
    }

    fun setLastWorkingWgTag(tag: String) {
        if (tag.isBlank()) return
        synchronized(lock) {
            accountPrefs(activeStorageIdLocked())?.edit()?.putString(KEY_LAST_WG_TAG, tag)?.apply()
        }
    }

    fun updateSyncStatus(syncing: Boolean, status: String = "", error: String? = null) {
        synchronized(lock) {
            _uiState.value = _uiState.value.copy(
                isSyncing = syncing,
                lastStatus = status.ifBlank { _uiState.value.lastStatus },
                lastError = error,
            )
            publishUiState()
        }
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

    private fun activeStorageIdLocked(): String =
        pendingAccountId ?: prefs?.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty().ifBlank { DEFAULT_ACCOUNT_ID }

    private fun getServersLocked(): List<ProtonServer> {
        val pending = pendingAccountId
        return if (pending != null) {
            loadServersForLocked(pending, loadSessionLocked(pending))
        } else {
            serversCache
        }
    }

    private fun accountPrefs(id: String): SharedPreferences? {
        val ctx = appContext ?: return null
        return ctx.getSharedPreferences("$ACCOUNT_PREFS_PREFIX${safeId(id)}", Context.MODE_PRIVATE)
    }

    private fun serverFile(id: String): File? = rootDir?.let { dir ->
        File(dir, "servers_${safeId(id)}.json")
    }

    private fun safeId(id: String): String = id.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)

    private fun loadSessionLocked(id: String): ProtonSession {
        val p = accountPrefs(id) ?: return ProtonSession()
        val loaded = readSession(p)
        if (needsPrefsMigration(p)) saveSessionLocked(loaded, p)
        return loaded
    }

    private fun saveSessionLocked(session: ProtonSession, target: SharedPreferences) {
        target.edit()
            .putString(KEY_UID, SecureVault.encrypt(session.uid))
            .putString(KEY_AUTH, SecureVault.encrypt(session.authToken))
            .putString(KEY_SESSION_ID, SecureVault.encrypt(session.sessionId))
            .putString(KEY_APP_VER, session.appVersion)
            .putString(KEY_PRIV, SecureVault.encrypt(session.clientPrivateKey))
            .putString(KEY_PUB, session.clientPublicKey)
            .putString(KEY_ED_SEED, SecureVault.encrypt(session.ed25519SeedBase64))
            .putString(KEY_ED_PEM, session.ed25519PublicPem)
            .putString(KEY_CERT_OPTIONS, session.requestedCertOptions)
            .putBoolean(KEY_CERT_DEFAULTS, session.certUsedDefaults)
            .putBoolean(KEY_CERT_REG, session.certRegistered)
            .putLong(KEY_CERT_EXP, session.certExpiresAtEpochMs)
            .putString(KEY_ADDR, session.clientAddress)
            .putString(KEY_CERT_ID, session.certificateId)
            .putString(KEY_EMAIL, SecureVault.encrypt(session.accountEmail))
            .putLong(KEY_FETCHED_MS, session.fetchedAtEpochMs)
            .putString(KEY_OVPN_USER, SecureVault.encrypt(session.openVpnUsername))
            .putString(KEY_OVPN_PASS, SecureVault.encrypt(session.openVpnPassword))
            .putInt(KEY_MAX_TIER, session.maxTier)
            .putString(KEY_OVPN_CA, SecureVault.encrypt(session.ovpnCaCertPem))
            .putString(KEY_OVPN_TLS_CRYPT, SecureVault.encrypt(session.ovpnTlsCryptPem))
            .apply()
    }

    private fun migrateLegacyStateLocked(rootPrefs: SharedPreferences, dir: File) {
        val alreadyMigrated = rootPrefs.contains(KEY_ACTIVE_ACCOUNT_ID) ||
            rootPrefs.getString(KEY_ACCOUNTS, "").orEmpty().isNotBlank()
        if (alreadyMigrated) return

        val legacySession = readSession(rootPrefs)
        val legacyServersFile = File(dir, LEGACY_SERVERS_FILE)
        val legacyServers = readServers(legacyServersFile)
        val oldSelectedTag = rootPrefs.getString(KEY_SELECTED_TAG, ProtonConfigBuilder.AUTO_TAG)
            ?: ProtonConfigBuilder.AUTO_TAG
        val oldWgPort = rootPrefs.getInt(KEY_LAST_WG_PORT, 0)
        val oldWgTag = rootPrefs.getString(KEY_LAST_WG_TAG, "").orEmpty()
        val mustWipeWeb = rootPrefs.getBoolean(KEY_NEEDS_WEB_WIPE, false)
        val id = if (legacySession.isLoggedIn) UUID.randomUUID().toString() else DEFAULT_ACCOUNT_ID
        val storage = accountPrefs(id)

        if (storage != null) {
            saveSessionLocked(legacySession, storage)
            storage.edit()
                .putString(KEY_SELECTED_TAG, oldSelectedTag)
                .putInt(KEY_LAST_WG_PORT, oldWgPort)
                .putString(KEY_LAST_WG_TAG, oldWgTag)
                .apply()
        }

        val existingCustom = readServers(File(dir, CUSTOM_SERVERS_FILE)).filter { it.isCustomImported }
        val custom = (existingCustom + legacyServers.filter { it.isCustomImported }).distinctBy { it.tag }
        writeEncryptedServerFile(File(dir, CUSTOM_SERVERS_FILE), custom)
        val accountServers = legacyServers.filterNot { it.isCustomImported }
        val destination = serverFile(id)
        if (destination != null && !destination.exists() && accountServers.isNotEmpty()) {
            writeEncryptedServerFile(destination, accountServers)
        }

        rootPrefs.edit()
            .clear()
            .putBoolean(KEY_NEEDS_WEB_WIPE, mustWipeWeb)
            .putString(KEY_ACTIVE_ACCOUNT_ID, if (legacySession.isLoggedIn) id else "")
            .commit()
        if (legacySession.isLoggedIn) {
            writeAccountSummariesLocked(listOf(summaryFor(id, legacySession)))
        }
        legacyServersFile.delete()
    }

    private fun readAccountSummariesLocked(): List<ProtonAccountSummary> {
        val raw = prefs?.getString(KEY_ACCOUNTS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val plain = SecureVault.decrypt(raw)
        if (plain.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(plain)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id").orEmpty()
                    val email = item.optString("email").orEmpty()
                    if (id.isNotBlank()) add(ProtonAccountSummary(id, email))
                }
            }.distinctBy { it.id }
        }.getOrDefault(emptyList())
    }

    private fun writeAccountSummariesLocked(accounts: List<ProtonAccountSummary>) {
        val array = JSONArray()
        accounts.distinctBy { it.id }.forEach { account ->
            array.put(JSONObject().put("id", account.id).put("email", account.email))
        }
        prefs?.edit()?.putString(KEY_ACCOUNTS, SecureVault.encrypt(array.toString()))?.apply()
    }

    private fun summaryFor(id: String, session: ProtonSession): ProtonAccountSummary =
        ProtonAccountSummary(
            id = id,
            email = session.accountEmail.ifBlank { "UID ••••${session.uid.takeLast(4)}" },
        )

    private fun upsertAccountLocked(id: String, session: ProtonSession) {
        if (id.isBlank() || !session.isLoggedIn) return
        val rows = readAccountSummariesLocked().toMutableList()
        val summary = summaryFor(id, session)
        val index = rows.indexOfFirst { it.id == id }
        if (index >= 0) rows[index] = summary else rows += summary
        writeAccountSummariesLocked(rows)
    }

    private fun loadServersForLocked(id: String, session: ProtonSession): List<ProtonServer> {
        val accountServers = serverFile(id)?.let(::readServers).orEmpty()
        val filtered = accountServers.filter { server ->
            server.isCustomImported || (server.tier <= session.maxTier && !server.isSecureCore && !server.isTor)
        }
        return mergeWithCustomServersLocked(filtered.filterNot { it.isCustomImported })
    }

    private fun mergeWithCustomServersLocked(accountServers: List<ProtonServer>): List<ProtonServer> {
        val customFile = rootDir?.let { File(it, CUSTOM_SERVERS_FILE) }
        val custom = customFile?.let(::readServers).orEmpty().filter { it.isCustomImported }
        val customByTag = custom.associateBy { it.tag }
        return (customByTag.values + accountServers.filterNot { it.isCustomImported })
            .distinctBy { it.tag }
    }

    private fun persistServersLocked(id: String, servers: List<ProtonServer>) {
        val currentCustom = rootDir?.let { File(it, CUSTOM_SERVERS_FILE) }
            ?.let(::readServers).orEmpty().filter { it.isCustomImported }
        val suppliedCustom = servers.filter { it.isCustomImported }
        val customByTag = (currentCustom + suppliedCustom).associateBy { it.tag }
        val accountServers = servers.filterNot { it.isCustomImported }
        serverFile(id)?.let { writeEncryptedServerFile(it, accountServers) }
        rootDir?.let { writeEncryptedServerFile(File(it, CUSTOM_SERVERS_FILE), customByTag.values.toList()) }
    }

    private fun writeEncryptedServerFile(file: File, servers: List<ProtonServer>) {
        runCatching {
            val array = encodeServers(servers)
            val encrypted = SecureVault.encrypt(array.toString())
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(encrypted, Charsets.UTF_8)
            SecureVault.restrictFilePermissions(temp)
            if (!temp.renameTo(file)) {
                file.writeText(encrypted, Charsets.UTF_8)
                SecureVault.restrictFilePermissions(file)
                temp.delete()
            }
        }
    }

    private fun readServers(file: File): List<ProtonServer> {
        if (!file.exists() || file.length() < 2L) return emptyList()
        return runCatching {
            val raw = SecureVault.decrypt(file.readText(Charsets.UTF_8))
            if (raw.length < 2) return@runCatching emptyList()
            decodeServers(JSONArray(raw))
        }.getOrDefault(emptyList())
    }

    private fun encodeServers(servers: List<ProtonServer>): JSONArray {
        val array = JSONArray()
        for (server in servers) {
            array.put(
                JSONObject()
                    .put("tag", server.tag)
                    .put("name", server.name)
                    .put("cc", server.countryCode)
                    .put("country", server.country)
                    .put("city", server.city)
                    .put("entryIp", server.entryIp)
                    .put("entryIpv6", server.entryIpv6)
                    .put("exitIp", server.exitIp)
                    .put("pubKey", server.publicKey)
                    .put("domain", server.domain)
                    .put("logicalId", server.logicalId)
                    .put("protocol", server.protocol.key)
                    .put("ports", JSONArray(server.ports))
                    .put("load", server.loadPercent)
                    .put("score", server.score)
                    .put("tier", server.tier)
                    .put("features", server.features)
                    .put("delayMs", server.delayMs)
                    .put("fails", server.consecutiveFailures)
                    .put("custom", server.isCustomImported)
                    .put("wgConf", server.customWgConf)
                    .put("ovpnConf", server.customOvpnConf)
            )
        }
        return array
    }

    private fun decodeServers(array: JSONArray): List<ProtonServer> {
        val out = ArrayList<ProtonServer>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val protocol = ProtonProtocol.fromKey(item.optString("protocol"))
            val portArray = item.optJSONArray("ports")
            val ports = if (portArray != null && portArray.length() > 0) {
                (0 until portArray.length()).mapNotNull { index ->
                    portArray.optInt(index).takeIf { it > 0 }
                }
            } else {
                protocol.defaultPorts
            }
            out += ProtonServer(
                tag = item.optString("tag"),
                name = item.optString("name"),
                countryCode = item.optString("cc"),
                country = item.optString("country"),
                city = item.optString("city"),
                entryIp = item.optString("entryIp"),
                entryIpv6 = item.optString("entryIpv6"),
                exitIp = item.optString("exitIp"),
                publicKey = item.optString("pubKey"),
                domain = item.optString("domain"),
                logicalId = item.optString("logicalId"),
                protocol = protocol,
                ports = ports,
                loadPercent = item.optInt("load", 0),
                score = item.optDouble("score", 99.0),
                tier = item.optInt("tier", 0),
                features = item.optInt("features", 0),
                delayMs = item.optInt("delayMs", 0),
                consecutiveFailures = item.optInt("fails", 0),
                isCustomImported = item.optBoolean("custom", false),
                customWgConf = item.optString("wgConf"),
                customOvpnConf = item.optString("ovpnConf"),
            )
        }
        return out
    }

    private fun readSession(source: SharedPreferences): ProtonSession = ProtonSession(
        uid = SecureVault.decrypt(source.getString(KEY_UID, "").orEmpty()),
        authToken = SecureVault.decrypt(source.getString(KEY_AUTH, "").orEmpty()),
        sessionId = SecureVault.decrypt(source.getString(KEY_SESSION_ID, "").orEmpty()),
        appVersion = source.getString(KEY_APP_VER, ProtonSession.DEFAULT_WEB_APP_VERSION)
            ?: ProtonSession.DEFAULT_WEB_APP_VERSION,
        clientPrivateKey = SecureVault.decrypt(source.getString(KEY_PRIV, "").orEmpty()),
        clientPublicKey = source.getString(KEY_PUB, "").orEmpty(),
        ed25519SeedBase64 = SecureVault.decrypt(source.getString(KEY_ED_SEED, "").orEmpty()),
        ed25519PublicPem = source.getString(KEY_ED_PEM, "").orEmpty(),
        requestedCertOptions = source.getString(KEY_CERT_OPTIONS, "").orEmpty(),
        certUsedDefaults = source.getBoolean(KEY_CERT_DEFAULTS, false),
        certRegistered = source.getBoolean(KEY_CERT_REG, false),
        certExpiresAtEpochMs = source.getLong(KEY_CERT_EXP, 0L),
        clientAddress = source.getString(KEY_ADDR, "10.2.0.2/32") ?: "10.2.0.2/32",
        certificateId = source.getString(KEY_CERT_ID, "").orEmpty(),
        accountEmail = SecureVault.decrypt(source.getString(KEY_EMAIL, "").orEmpty()),
        fetchedAtEpochMs = source.getLong(KEY_FETCHED_MS, 0L),
        openVpnUsername = SecureVault.decrypt(source.getString(KEY_OVPN_USER, "").orEmpty()),
        openVpnPassword = SecureVault.decrypt(source.getString(KEY_OVPN_PASS, "").orEmpty()),
        maxTier = source.getInt(KEY_MAX_TIER, 0),
        ovpnCaCertPem = SecureVault.decrypt(source.getString(KEY_OVPN_CA, "").orEmpty()),
        ovpnTlsCryptPem = SecureVault.decrypt(source.getString(KEY_OVPN_TLS_CRYPT, "").orEmpty()),
    )

    private fun needsPrefsMigration(source: SharedPreferences): Boolean {
        val secretKeys = listOf(KEY_UID, KEY_AUTH, KEY_PRIV, KEY_OVPN_PASS)
        return secretKeys.any { key ->
            val value = source.getString(key, "").orEmpty()
            value.isNotEmpty() && !SecureVault.isEncrypted(value)
        }
    }

    private fun publishUiState(
        status: String = _uiState.value.lastStatus,
        error: String? = _uiState.value.lastError,
    ) {
        val current = sessionCache
        val wgCount = serversCache.count { it.protocol == ProtonProtocol.WIREGUARD }
        val v6Count = serversCache.count { it.protocol == ProtonProtocol.WIREGUARD && it.entryIpv6.isNotBlank() }
        val udpCount = serversCache.count { it.protocol == ProtonProtocol.OPENVPN_UDP }
        val tcpCount = serversCache.count { it.protocol == ProtonProtocol.OPENVPN_TCP }
        val countries = serversCache.mapNotNull { it.countryCode.takeIf(String::isNotBlank) }.toSet().size
        _uiState.value = ProtonUiState(
            isLoggedIn = current.isLoggedIn,
            certUsedDefaults = current.certUsedDefaults,
            isSyncing = _uiState.value.isSyncing,
            accountHint = current.accountEmail.ifBlank {
                if (current.isLoggedIn) "UID ••••${current.uid.takeLast(4)}" else ""
            },
            accountEmail = current.accountEmail,
            accounts = readAccountSummariesLocked(),
            activeAccountId = prefs?.getString(KEY_ACTIVE_ACCOUNT_ID, "").orEmpty(),
            serverCount = serversCache.size,
            wgReadyCount = wgCount,
            ipv6ReadyCount = v6Count,
            ovpnUdpCount = udpCount,
            ovpnTcpCount = tcpCount,
            ovpnReadyCount = udpCount + tcpCount,
            countryCount = countries,
            openVpnUsername = current.openVpnUsername,
            openVpnPassword = current.openVpnPassword,
            hasRealOvpnCert = current.ovpnCaCertPem.isNotBlank(),
            lastSyncEpochMs = current.fetchedAtEpochMs,
            lastError = error,
            lastStatus = status,
        )
    }

    private fun purgeStaleExports(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_EXPORT_AGE_MS
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".conf") || file.name.endsWith(".ovpn")) &&
                    file.lastModified() < cutoff
                ) {
                    file.delete()
                }
            }
        }
    }

    private fun clearExportFilesLocked() {
        rootDir?.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".conf") || file.name.endsWith(".ovpn"))) {
                runCatching { file.delete() }
            }
        }
    }
}
