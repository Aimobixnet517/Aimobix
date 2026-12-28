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
 * Server locations from the Firefox Remote Settings `vpn-serverlist` collection
 * — the same record source the official Mozilla VPN client uses — with a bundled
 * snapshot in assets/mozilla/vpn-serverlist.json so the method works fully
 * offline and as a fallback when the live fetch fails.
 *
 * EVERY record, city and server is kept (no sampling): one row per city-server,
 * each on `*.m1.fastly-masque.net` port 2499. Quarantined servers are skipped.
 */
object MozillaServerList {
    private const val REMOTE_URL =
        "https://firefox.settings.services.mozilla.com/v1/buckets/main/collections/vpn-serverlist/records"
    private const val BUNDLED_ASSET = "mozilla/vpn-serverlist.json"
    private const val DEFAULT_PORT = 2499
    private const val FETCH_TIMEOUT_MS = 12_000L

    /**
     * Firefox version the core reports. Remote Settings records can carry an
     * `env.version|versionCompare("...") OP N` filter so entries meant for newer
     * clients stay hidden from older ones.
     */
    private const val DEFAULT_FIREFOX_VERSION = "160.0a1"

    data class MozillaServer(
        val tag: String,       // "DE/MUC" — country/city; selection maps to the country
        val countryCode: String,
        val country: String,
        val city: String,      // city code when the record's city name equals the country
        val hostname: String,
        val port: Int,
    ) {
        val countryTag: String get() = countryCode
    }

    /** Loads every server: live Remote Settings first, bundled snapshot as fallback. */
    fun load(context: Context, fetchRemote: Boolean = true): List<MozillaServer> {
        if (fetchRemote) {
            runCatching { refresh(context) }.getOrNull()?.let { remote ->
                if (remote.isNotEmpty()) return remote
            }
        }
        context.getSharedPreferences("moz-directory",0).getString("list",null)?.let { json ->
            runCatching { parse(json) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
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

    internal fun refresh(context: Context): List<MozillaServer>? {
        val request = Request.Builder().url(REMOTE_URL).get().build()
        client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                AppLog.warn(LogCategory.MOZILLA, "remote settings HTTP ${response.code}")
                return null
            }
            val body = response.body?.string() ?: return null
            return parse(body).also { list ->
                if (list.isNotEmpty()) context.getSharedPreferences("moz-directory",0).edit().putString("list",body).apply()
            }
        }
    }

    private fun bundledJson(context: Context): String =
        context.assets.open(BUNDLED_ASSET).bufferedReader().use { it.readText() }

    /** Parses the Remote Settings payload into one row per city-server. */
    internal fun parse(json: String): List<MozillaServer> {
        val root = JSONObject(json)
        val records: JSONArray = when {
            root.has("records") -> root.getJSONArray("records")
            root.has("data") -> root.getJSONArray("data") // single-chunk responses
            else -> JSONArray()
        }
        val out = ArrayList<MozillaServer>(64)
        val seenCountry = HashSet<String>()
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: continue
            val code = record.optString("code").trim()
            if (code.isEmpty() || code == "REC") continue // "REC" = recommended location (auto row)
            if (!passesVersionFilter(record.optString("filter_expression"))) continue
            if (!seenCountry.add(code)) continue // second record for a country (anycast) — first wins
            val country = record.optString("name").ifBlank { code }
            val cities = record.optJSONArray("cities") ?: continue
            for (c in 0 until cities.length()) {
                val cityObj = cities.optJSONObject(c) ?: continue
                val cityCode = cityObj.optString("code").ifBlank { code }
                val cityNameRaw = cityObj.optString("name").ifBlank { cityCode }
                val city = if (cityNameRaw.equals(country, ignoreCase = true)) cityCode else cityNameRaw
                val servers = cityObj.optJSONArray("servers") ?: continue
                for (s in 0 until servers.length()) {
                    val server = servers.optJSONObject(s) ?: continue
                    if (server.optBoolean("quarantined", false)) continue
                    val hostname = server.optString("hostname")
                    if (hostname.isBlank()) continue
                    val port = server.optInt("port", DEFAULT_PORT)
                    out.add(
                        MozillaServer(
                            tag = "$code/$cityCode",
                            countryCode = code,
                            country = country,
                            city = city,
                            hostname = hostname,
                            port = port,
                        ),
                    )
                }
            }
        }
        return out
    }

    /**
     * Evaluates the Remote Settings `env.version|versionCompare("X") OP N`
     * filter against [DEFAULT_FIREFOX_VERSION]. Records without one always pass.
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

    /** Rows for the server-configs sheet (the sheet synthesizes the auto row). */
    fun toServerConfigItems(servers: List<MozillaServer>, selectedTag: String): List<ServerConfigItem> =
        servers.map { srv ->
            ServerConfigItem(
                tag = srv.tag,
                type = "muz",
                country = srv.country,
                countryCode = srv.countryCode,
                city = srv.city,
                serverHost = srv.hostname,
                serverPort = srv.port,
                protocolBadge = "MASQUE",
                protocolKind = "masque",
                isLantern = false,
                isSelected = srv.tag == selectedTag || srv.countryTag == selectedTag,
                serverName = srv.hostname,
            )
        }
}
