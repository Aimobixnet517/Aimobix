package io.aimobix.vpn.engine.tor

import android.content.Context

/** Country of IPv4 addresses from the bundled Tor database, so bridges are never looked up online. */
internal object TorGeoIp {
    fun number(ip: String): Long? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        return parts.fold(0L) { total, part ->
            val value = part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
            total * 256 + value
        }
    }

    /** `low,high,CC` lines sorted by address; one pass answers every address. */
    fun match(lines: Sequence<String>, addresses: Collection<String>): Map<String, String> {
        val wanted = addresses.mapNotNull { ip -> number(ip)?.let { it to ip } }.sortedBy { it.first }
        val result = HashMap<String, String>()
        var next = 0
        for (line in lines) {
            if (next >= wanted.size) break
            if (line.startsWith('#')) continue
            val parts = line.split(',')
            if (parts.size < 3) continue
            val low = parts[0].toLongOrNull() ?: continue
            val high = parts[1].toLongOrNull() ?: continue
            while (next < wanted.size && wanted[next].first < low) next++
            while (next < wanted.size && wanted[next].first <= high) {
                if (parts[2].length == 2 && parts[2] != "??") result[wanted[next].second] = parts[2]
                next++
            }
        }
        return result
    }

    fun lookup(context: Context, addresses: Collection<String>): Map<String, String> = runCatching {
        context.assets.open("tor-geoip/geoip").bufferedReader().useLines { match(it, addresses) }
    }.getOrDefault(emptyMap())
}
