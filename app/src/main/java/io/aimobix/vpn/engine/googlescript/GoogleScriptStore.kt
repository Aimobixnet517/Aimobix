package io.aimobix.vpn.engine.googlescript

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
    private const val KEY_RELAYS = "relays"
    private const val KEY_FRONT_DOMAIN = "front_domain"
    private const val KEY_PINNED_IP = "pinned_ip"
    private const val KEY_WORKING_IPS = "working_ips"
    private const val KEY_SCAN_LAST_MS = "scan_last_ms"
    private val ipCursor = AtomicInteger(0)

    const val DEFAULT_FRONT_DOMAIN = "www.google.com"
    /** Well-known Google edge frontends (Google's own anycast IPs). Used when goog.json cannot be fetched. */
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
        val raw = prefs(context).getString(KEY_RELAYS, "[]") ?: "[]"
        val out = mutableListOf<GoogleScriptRelay>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val d = normalizeDeploymentId(o.optString("d"))
                val k = o.optString("k").trim()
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

    private fun saveRelays(context: Context, list: List<GoogleScriptRelay>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(JSONObject().apply {
                put("id", r.id); put("d", r.deploymentId); put("k", r.authKey)
                put("ok", r.lastOkMs); put("cool", r.cooldownUntilMs)
            })
        }
        prefs(context).edit().putString(KEY_RELAYS, arr.toString()).apply()
    }

    @Synchronized
    fun addRelay(context: Context, deploymentIdRaw: String, authKeyRaw: String): GoogleScriptRelay {
        val relay = GoogleScriptRelay(
            id = java.util.UUID.randomUUID().toString(),
            deploymentId = normalizeDeploymentId(deploymentIdRaw),
            authKey = normalizeAuthKey(authKeyRaw),
        )
        require(relay.deploymentId.isNotBlank()) { "شناسهٔ استقرار خالی است" }
        require(relay.authKey.isNotBlank()) { "رمز کلید خالی است" }
        val list = relays(context).toMutableList()
        list.removeAll { it.deploymentId == relay.deploymentId }
        list += relay
        saveRelays(context, list)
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

    fun hasRelays(context: Context): Boolean = activeRelays(context).isNotEmpty()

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

    /** User-pinned single IP; empty = rotate across the scanned pool (falls back to defaults). */
    fun pinnedIp(context: Context): String = prefs(context).getString(KEY_PINNED_IP, "") ?: ""
    fun setPinnedIp(context: Context, ip: String) =
        prefs(context).edit().putString(KEY_PINNED_IP, ip.trim()).apply()

    fun frontDomain(context: Context): String =
        normalizeFrontDomain(prefs(context).getString(KEY_FRONT_DOMAIN, DEFAULT_FRONT_DOMAIN) ?: DEFAULT_FRONT_DOMAIN)
            .ifBlank { DEFAULT_FRONT_DOMAIN }

    fun setFrontDomain(context: Context, domain: String) {
        val clean = normalizeFrontDomain(domain)
        prefs(context).edit().putString(KEY_FRONT_DOMAIN, clean.ifBlank { DEFAULT_FRONT_DOMAIN }).apply()
    }

    /** IPs the tunnel may dial right now, in rotation order. Never empty. */
    fun activeIpPool(context: Context): List<String> {
        val pinned = pinnedIp(context)
        if (pinned.isNotBlank()) return listOf(pinned)
        val scanned = workingIps(context)
        return if (scanned.isNotEmpty()) scanned else KNOWN_GOOGLE_FRONTEND_IPS
    }

    fun nextActiveIp(context: Context): String {
        val pool = activeIpPool(context)
        if (pool.size == 1) return pool[0]
        return pool[ipCursor.getAndIncrement().mod(pool.size)]
    }

    // ── Normalization (pure, unit-tested) ───────────────────────────────

    /** Accepts "AKfyc..." or a full /exec URL and returns the bare deployment id. */
    fun normalizeDeploymentId(raw: String): String {
        val text = raw.trim()
        Regex("/macros/s/([A-Za-z0-9_\\-]+)").find(text)?.let { return it.groupValues[1] }
        // Strip anything that is not a valid Apps Script id character.
        return buildString {
            for (c in text) {
                if (c.isLetterOrDigit() && c.code < 128 || c == '_' || c == '-') append(c)
            }
        }
    }

    /** Persian/Arabic digits become Latin; quotes, spaces and invisible chars are dropped. */
    fun normalizeAuthKey(raw: String): String = buildString {
        for (c in raw.trim()) {
            when {
                c in '۰'..'۹' -> append('0' + (c - '۰'))
                c in '٠'..'٩' -> append('0' + (c - '٠'))
                c == '\u200c' || c == '\u200f' || c == '\u200e' || c == '\ufeff' -> Unit
                c == ' ' || c == '\t' || c == '\n' || c == '\r' -> Unit
                c.code in 33..126 && c !in "\"'\\" -> append(c)
            }
        }
    }

    /** "https://Sub.Example.com/path?q=1 " -> "sub.example.com" (empty when nothing usable). */
    fun normalizeFrontDomain(raw: String): String {
        var text = raw.trim().lowercase()
        text = text.removePrefix("https://").removePrefix("http://")
        text = text.substringBefore('/').substringBefore('?').substringBefore(':')
        return text.filter { it.isLetterOrDigit() || it == '.' || it == '-' }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
