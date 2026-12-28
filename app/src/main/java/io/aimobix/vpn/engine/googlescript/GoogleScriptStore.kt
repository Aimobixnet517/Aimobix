package io.aimobix.vpn.engine.googlescript
import io.aimobix.vpn.security.SecureVault

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** One deployed Google Apps Script relay (a /exec web-app of the user's own Google account). */
data class GoogleScriptRelay(
    val id: String,
    /** Bare deployment id, e.g. "AKfycby..." (normalized; never a full URL). */
    val deploymentId: String,
    /** The shared secret that equals AUTH_KEY inside the deployed Code.gs. */
    val authKey: String,
    /** Wall clock of the last successful relay round-trip (0 = never). */
    val lastOkMs: Long = 0L,
    /** Wall clock until which the relay is skipped (quota / auth failures). */
    val cooldownUntilMs: Long = 0L,
)

/**
 * Persistent configuration for the Google Apps Script relay method.
 * Stored in SharedPreferences; the relay list is JSON so arbitrary relay counts round-trip.
 */
object GoogleScriptStore {
    private const val PREFS = "aimobix_googlescript"
    private const val PENDING_KEY = "pending_script_key"

    fun pendingKey(context: Context) = SecureVault.decrypt(prefs(context).getString(PENDING_KEY, null).orEmpty())

    // Keep repeated copies paired with the add dialog across process restarts.
    @Synchronized
    fun setupKey(context: Context): String = pendingKey(context).ifBlank {
        RelayScript.newKey().also {
            prefs(context).edit().putString(PENDING_KEY, SecureVault.encrypt(it)).apply()
        }
    }

    private const val KEY_RELAYS = "relays"
    private const val KEY_FRONT_DOMAIN = "front_domain"
    private const val KEY_PINNED_IP = "pinned_ip"
    private const val KEY_WORKING_IPS = "working_ips"
    private const val KEY_SCAN_LAST_MS = "scan_last_ms"
    private const val KEY_HYBRID = "mozilla_apps"
    fun hybrid(context: Context) = prefs(context).getBoolean(KEY_HYBRID, false)
    fun setHybrid(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HYBRID, enabled).apply()
    }

    private const val KEY_STANDARD = "standard_https"

    fun standardHttps(context: Context) = prefs(context).getBoolean(KEY_STANDARD, true)

    fun setStandardHttps(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_STANDARD, enabled).apply()
    }

    /** Empty means resolve the official Apps Script hosts using system DNS. */
    fun relayIp(context: Context) = if (standardHttps(context)) "" else nextActiveIp(context)


    const val DEFAULT_FRONT_DOMAIN = "www.google.com"
    /** Well-known Google edge frontends (Google's own anycast IPs). Fallback when DNS is unavailable. */
    val KNOWN_GOOGLE_FRONTEND_IPS = listOf(
        "216.239.38.120", "216.239.32.120", "216.239.34.120", "216.239.36.120",
        "142.250.186.110", "142.251.37.110", "172.217.18.238", "142.250.181.142", "142.251.32.14",
    )
    /** SNI names that serve a valid Google cert and pass DPI in common Iranian networks. */
    val DEFAULT_SNI_POOL = listOf(
        "www.google.com", "drive.google.com", "translate.google.com", "play.google.com",
        "maps.google.com", "youtubei.googleapis.com",
    )
    /** Cap on stored scanner results so prefs never grows unbounded. */
    const val MAX_WORKING_IPS = 128

    private val rr = AtomicInteger(0)

    // ── Relays ──────────────────────────────────────────────────────────

    fun relays(context: Context): List<GoogleScriptRelay> {
        val raw = SecureVault.decrypt(prefs(context).getString(KEY_RELAYS, "[]") ?: "[]")
        val out = mutableListOf<GoogleScriptRelay>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val d = normalizeDeploymentId(o.optString("d"))
                val k = o.optString("k")
                if (d.isNotBlank() && k.isNotBlank()) {
                    out += GoogleScriptRelay(
                        id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                        deploymentId = d,
                        authKey = k,
                        lastOkMs = o.optLong("ok", 0L),
                        cooldownUntilMs = o.optLong("cool", 0L),
                    )
                }
            }
        }
        return out
    }

    private fun saveRelays(context: Context, list: List<GoogleScriptRelay>, consumeKey: Boolean = false) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(JSONObject().apply {
                put("id", r.id); put("d", r.deploymentId); put("k", r.authKey)
                put("ok", r.lastOkMs); put("cool", r.cooldownUntilMs)
            })
        }
        val edit = prefs(context).edit().putString(KEY_RELAYS, SecureVault.encrypt(arr.toString()))
        if (consumeKey) edit.remove(PENDING_KEY)
        edit.apply()
    }

    @Synchronized
    fun addRelay(context: Context, deploymentIdRaw: String, authKeyRaw: String): GoogleScriptRelay {
        val relay = GoogleScriptRelay(
            id = java.util.UUID.randomUUID().toString(),
            deploymentId = normalizeDeploymentId(deploymentIdRaw),
            authKey = normalizeAuthKey(authKeyRaw),
        )
        require(relay.deploymentId.isNotBlank()) { "شناسهٔ استقرار یا لینک /exec معتبر نیست" }
        require(relay.authKey.isNotBlank() && relay.authKey != "CHANGE_ME_TO_A_STRONG_SECRET") {
            "ابتدا AUTH_KEY اختصاصی را در اسکریپت تنظیم کنید"
        }
        val list = relays(context).toMutableList()
        list.removeAll { it.deploymentId == relay.deploymentId }
        list += relay
        saveRelays(context, list, consumeKey = relay.authKey == pendingKey(context))
        return relay
    }

    @Synchronized
    fun removeRelay(context: Context, id: String) {
        saveRelays(context, relays(context).filterNot { it.id == id })
    }

    fun activeRelays(context: Context): List<GoogleScriptRelay> {
        val now = System.currentTimeMillis()
        return relays(context).filter { it.cooldownUntilMs <= now }
    }

    /** Round-robin over the healthy relay pool; returns null when nothing is usable. */
    fun nextRelay(context: Context): GoogleScriptRelay? {
        val pool = activeRelays(context)
        if (pool.isEmpty()) return null
        return pool[rr.getAndIncrement().mod(pool.size).let { if (it < 0) it + pool.size else it }]
    }

    @Synchronized
    fun markRelayOk(context: Context, relay: GoogleScriptRelay) {
        val now = System.currentTimeMillis()
        if (relay.cooldownUntilMs == 0L && now - relay.lastOkMs in 0L..59_999L) return
        val list = relays(context).toMutableList()
        val i = list.indexOfFirst { it.id == relay.id }
        if (i < 0) return
        val current = list[i]
        if (current.cooldownUntilMs == 0L && now - current.lastOkMs in 0L..59_999L) return
        list[i] = current.copy(lastOkMs = now, cooldownUntilMs = 0L)
        saveRelays(context, list)
    }

    @Synchronized
    fun cooldownRelay(context: Context, relay: GoogleScriptRelay, minutes: Int = 10) {
        val list = relays(context).map {
            if (it.id == relay.id) it.copy(cooldownUntilMs = System.currentTimeMillis() + minutes * 60_000L) else it
        }
        saveRelays(context, list)
    }

    // ── Google edge IP pool ─────────────────────────────────────────────

    fun workingIps(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_WORKING_IPS, "") ?: ""
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_WORKING_IPS)
    }

    fun setWorkingIps(context: Context, ips: List<String>, scanMs: Long = System.currentTimeMillis()) {
        prefs(context).edit()
            .putString(KEY_WORKING_IPS, ips.distinct().take(MAX_WORKING_IPS).joinToString(","))
            .putLong(KEY_SCAN_LAST_MS, scanMs)
            .apply()
    }

    fun lastScanMs(context: Context): Long = prefs(context).getLong(KEY_SCAN_LAST_MS, 0L)

    /** User-pinned single IP; empty = use the fastest measured address (falls back to defaults). */
    fun pinnedIp(context: Context): String = prefs(context).getString(KEY_PINNED_IP, "") ?: ""
    fun validPin(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty()) return true
        if (':' in value) return value.matches(Regex("[a-fA-F0-9:]+")) &&
            runCatching { java.net.InetAddress.getByName(value) is java.net.Inet6Address }.getOrDefault(false)
        val parts = value.split('.')
        return parts.size == 4 && parts.all {
            it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() <= 255
        }
    }

    fun setPinnedIp(context: Context, ip: String): Boolean {
        if (!validPin(ip)) return false
        prefs(context).edit().putString(KEY_PINNED_IP, ip.trim()).apply()
        return true
    }

    fun frontDomain(context: Context): String =
        normalizeFrontDomain(prefs(context).getString(KEY_FRONT_DOMAIN, DEFAULT_FRONT_DOMAIN) ?: DEFAULT_FRONT_DOMAIN)
            .ifBlank { DEFAULT_FRONT_DOMAIN }

    fun setFrontDomain(context: Context, domain: String): Boolean {
        val clean = normalizeFrontDomain(domain)
        if (clean.isEmpty()) return false
        if (clean != frontDomain(context)) {
            prefs(context).edit().putString(KEY_FRONT_DOMAIN, clean)
                .remove(KEY_WORKING_IPS).remove(KEY_SCAN_LAST_MS).apply()
        }
        return true
    }

    /** IPs the tunnel may dial right now, in ascending response time. Never empty. */
    fun activeIpPool(context: Context): List<String> {
        val pinned = pinnedIp(context)
        if (pinned.isNotBlank() && validPin(pinned)) return listOf(pinned)
        val scanned = workingIps(context)
        return if (scanned.isNotEmpty()) scanned else KNOWN_GOOGLE_FRONTEND_IPS
    }

    fun nextActiveIp(context: Context): String {
        val pool = activeIpPool(context)
        return pool.first()
    }

    @Synchronized
    fun penalizeIp(context: Context, ip: String) {
        if (ip.isBlank() || pinnedIp(context).isNotBlank()) return
        val pool = activeIpPool(context)
        if (pool.size > 1 && pool.first() == ip)
            setWorkingIps(context, pool.drop(1) + ip, lastScanMs(context))
    }

    // ── Normalization (pure, unit-tested) ───────────────────────────────

    /** Accepts "AKfyc..." or a full /exec URL and returns the bare deployment id. */
    fun normalizeDeploymentId(raw: String): String {
        val text = raw.trim()
        val id = if (text.startsWith("https://")) {
            val uri = runCatching { java.net.URI(text) }.getOrNull() ?: return ""
            if (uri.host != "script.google.com" || uri.userInfo != null || uri.port != -1) return ""
            Regex("/macros/(?:s|u/[0-9]+/s)/([A-Za-z0-9_-]+)/exec/?")
                .matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1) ?: return ""
        } else text
        return id.takeIf { it.matches(Regex("AKfy[A-Za-z0-9_-]+")) }.orEmpty()
    }

    // Apps Script checks exact equality. Never rewrite punctuation, spaces or digits.
    fun normalizeAuthKey(raw: String): String = if (raw.isBlank()) "" else raw

    fun normalizeFrontDomain(raw: String): String {
        val text = raw.trim().lowercase()
        val uri = runCatching {
            java.net.URI(if ("://" in text) text else "https://$text")
        }.getOrNull() ?: return ""
        if (uri.scheme != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443)) return ""
        val host = uri.host ?: return ""
        // This hostname authenticates the recipient of the relay payload.
        return host.takeIf { it == "google.com" || it.endsWith(".google.com") ||
            it.endsWith(".googleapis.com") } ?: ""
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
