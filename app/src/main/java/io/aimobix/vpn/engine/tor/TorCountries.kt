package io.aimobix.vpn.engine.tor

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/** Exit countries offered to the user. Live relay counts replace the defaults after a connection. */
object TorCountries {
    private const val PREFS = "tor_exit_countries"
    private const val KEY = "relay_counts"

    /** Countries that usually host exit relays; a relay may still be unavailable at any moment. */
    private val DEFAULTS = listOf(
        "US", "NL", "DE", "SE", "AT", "LU", "RO", "FR", "NO", "SG", "CH", "UA", "IS", "HR",
        "HU", "BG", "IT", "DK", "FI", "ZA", "CZ", "PL", "GB", "ES", "ID", "HK", "CA",
    )

    /** Country code to relay count (null before the first connection), busiest first. */
    fun list(context: Context): List<Pair<String, Int?>> {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        val live = runCatching {
            val json = JSONObject(stored.orEmpty())
            json.keys().asSequence().map { it to json.getInt(it) }.toList()
        }.getOrDefault(emptyList())
        return if (live.isEmpty()) DEFAULTS.map { it to null }
        else live.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first })
    }

    internal fun save(context: Context, counts: Map<String, Int>) {
        if (counts.isEmpty()) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, JSONObject(counts as Map<*, *>).toString()).apply()
    }

    fun label(code: String, persian: Boolean): String {
        val flag = code.uppercase(Locale.ROOT).map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
        val name = Locale("", code).getDisplayCountry(if (persian) Locale("fa") else Locale.ENGLISH)
        return "$flag $name"
    }
}

/** [country] is empty when the address is a placeholder, as with domain-fronted bridges. */
data class TorHop(val name: String, val ip: String, val country: String, val via: String = "")

/** Implemented by the real Tor engine only, so preview builds need no stubs. */
interface TorCountryControl {
    /** SOCKS port of the connected Tor, or null. */
    val torSocksPort: Int?
    val isTorConnected: Boolean

    /** Switches the exit country of the running Tor without reconnecting. Empty means automatic. */
    suspend fun applyExitCountry(code: String)

    /** Moves to another exit relay (and so to another IP). */
    suspend fun newExit()

    /** The hops of the circuit carrying traffic now, entry first. */
    suspend fun route(): List<TorHop>

    /** Builds a real three-hop circuit to each country and reports its build time (null = failed). */
    suspend fun pingCountries(codes: List<String>, onResult: (String, Long?) -> Unit)
}
