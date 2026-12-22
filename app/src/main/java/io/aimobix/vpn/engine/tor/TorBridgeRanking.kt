package io.aimobix.vpn.engine.tor

import android.content.Context
import org.json.JSONObject

/** Recent TCP measurements are only a preference, never a claim of a working Tor circuit. */
internal object TorBridgeRanking {
    private const val PREFS = "tor_bridge_measurements"
    private const val MAX_AGE_MS = 6 * 60 * 60 * 1000L

    fun save(context: Context, results: Map<String, TorBridgeReachability.Measurement>) {
        val json = JSONObject()
        results.forEach { (line, result) ->
            if (result.tested) json.put(line, result.latencyMs ?: -1L)
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("measurements", json.toString()).putLong("timestamp", System.currentTimeMillis()).apply()
    }

    fun order(context: Context, bridges: List<TorBridgeLines.Bridge>): List<TorBridgeLines.Bridge> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val age = System.currentTimeMillis() - prefs.getLong("timestamp", 0L)
        if (age !in 0..MAX_AGE_MS) return bridges.shuffled()
        val values = runCatching { JSONObject(prefs.getString("measurements", "{}").orEmpty()) }.getOrNull()
            ?: return bridges.shuffled()
        // Previously reachable first, untested second, previously unreachable last.
        // Shuffle ties so repeated attempts do not always pin to the same bridge.
        return bridges.shuffled().sortedWith(compareBy<TorBridgeLines.Bridge> {
            if (!values.has(it.torrc)) 1 else if (values.optLong(it.torrc, -1) > 0) 0 else 2
        }.thenBy { if (values.has(it.torrc)) values.optLong(it.torrc, Long.MAX_VALUE).takeIf { n -> n > 0 } ?: Long.MAX_VALUE else Long.MAX_VALUE })
    }
}
