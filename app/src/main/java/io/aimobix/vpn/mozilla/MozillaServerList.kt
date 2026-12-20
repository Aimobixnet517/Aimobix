package io.aimobix.vpn.mozilla

import android.content.Context
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.service.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Mozilla VPN server locations from Firefox Remote Settings — the same record
 * source the official Mozilla VPN app uses (`vpn-serverlist` bucket) — with a
 * bundled snapshot in assets/mozilla/vpn-serverlist.json so the method works
 * fully offline (round-9 point 9) and as a fallback when the live fetch fails.
 *
 * Every hostname is `*.m1.fastly-masque.net` on port 2499; the arman-vpn core
 * speaks Fastly MASQUE to those endpoints.
 */
object MozillaServerList {
    private const val REMOTE_URL =
        "https://firefox.settings.services.mozilla.com/v1/buckets/main/collections/vpn-serverlist/records"
    private const val BUNDLED_ASSET = "mozilla/vpn-serverlist.json"
    private const val DEFAULT_PORT = 2499
    private const val FETCH_TIMEOUT_MS = 12_000L

    /**
     * Firefox version the core pretends to be. Remote Settings records can carry
     * an `env.version|versionCompare("...") >= 0` filter so entries meant for
     * newer app versions stay hidden from older clients.
     */
    private const val DEFAULT_FIREFOX_VERSION = "160.0a1"

    data class MozillaLocation(
        val tag: String,       // country code, e.g. "DE" — the unit of selection
        val country: String,   // display name, e.g. "Germany"
        val city: String,      // primary city display name
        val hostname: String,  // e.g. "de01.m1.fastly-masque.net"
        val port: Int,
    )

    /** Loads the location list: live Remote Settings first, bundled snapshot as fallback. */
    fun load(context: Context, fetchRemote: Boolean = true): List<MozillaLocation> {
        if (fetchRemote) {
            runCatching { fetchRemote() }.getOrNull()?.let { remote ->
                if (remote.isNotEmpty()) return remote
            }
        }
        return runCatching { parse(bundledJson(context)) }
            .onFailure { AppLog.warn(LogCategory.MOZILLA, "bundled snapshot unreadable: ${it.message}") }
            .getOrDefault(emptyList())
    }

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(FETCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(FETCH_TIMEOUT_MS + 4_000L, TimeUnit.MILLISECONDS)
        .build()

    private fun fetchRemote(): List<MozillaLocation>? {
        val request = Request.Builder().url(REMOTE_URL).get().build()
        client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                AppLog.warn(LogCategory.MOZILLA, "remote settings HTTP ${response.code}")
                return null
            }
            val body = response.body?.string() ?: return null
            return parse(body)
        }
    }

    private fun bundledJson(context: Context): String =
        context.assets.open(BUNDLED_ASSET).bufferedReader().use { it.readText() }

    /** Parses the Remote Settings payload; returns one row per country (first city wins). */
    internal fun parse(json: String): List<MozillaLocation> {
        val records = JSONObject(json).getJSONArray("records")
        val byCountry = LinkedHashMap<String, MozillaLocation>()
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: continue
            val code = record.optString("code").trim()
            if (code.isEmpty() || code == "REC") continue // "REC" = Recommended Location (auto row)
            if (!passesVersionFilter(record.optString("filter_expression"))) continue
            val country = record.optString("name").ifBlank { code }
            if (byCountry.containsKey(code)) continue // dedupe: first record wins (drops the US anycast duplicate)
            val cities = record.optJSONArray("cities") ?: continue
            var hostname = ""
            var port = DEFAULT_PORT
            var city = country
            run breaking@{
                for (c in 0 until cities.length()) {
                    val cityObj = cities.optJSONObject(c) ?: continue
                    val servers = cityObj.optJSONArray("servers") ?: continue
                    if (servers.length() == 0) continue
                    val server = servers.optJSONObject(0) ?: continue
                    hostname = server.optString("hostname")
                    port = server.optInt("port", DEFAULT_PORT)
                    city = cityObj.optString("name").ifBlank { country }
                    if (hostname.isNotEmpty()) return@breaking
                }
            }
            if (hostname.isEmpty()) continue
            byCountry[code] = MozillaLocation(code, country, city, hostname, port)
        }
        return byCountry.values.toList()
    }

    /**
     * Evaluates the Remote Settings `env.version|versionCompare("X") OP N`
     * filter (e.g. `env.version|versionCompare("151.0a1") >= 0`) against
     * [DEFAULT_FIREFOX_VERSION]. Records without such a filter always pass.
     */
    private fun passesVersionFilter(expression: String): Boolean {
        if (expression.isBlank()) return true
        val match = Regex("""versionCompare\("([^"]+)"\)\s*(>=|<=|>|<|==)\s*(-?\d+)""").find(expression)
            ?: return true
        val (target, op, operandRaw) = match.destructured
        val operand = operandRaw.toInt()
        val cmp = compareVersions(DEFAULT_FIREFOX_VERSION, target)
        return when (op) {
            ">=" -> cmp >= operand
            "<=" -> cmp <= operand
            ">" -> cmp > operand
            "<" -> cmp < operand
            else -> cmp == operand
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.', '-', '+')
        val pb = b.split('.', '-', '+')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /** Rows for the server-configs sheet (auto row is synthesized by the sheet itself). */
    fun toServerConfigItems(locations: List<MozillaLocation>, selectedTag: String): List<ServerConfigItem> =
        locations.map { loc ->
            ServerConfigItem(
                tag = loc.tag,
                type = "muz",
                country = loc.country,
                countryCode = loc.tag,
                city = loc.city,
                serverHost = loc.hostname,
                serverPort = loc.port,
                protocolBadge = "MASQUE",
                protocolKind = "masque",
                isLantern = false,
                isSelected = loc.tag == selectedTag,
            )
        }
}
