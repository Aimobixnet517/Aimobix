package io.aimobix.vpn.engine.dnsscanner

import android.content.Context
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Multi-source, daily auto-updating DNS resolver aggregator strictly isolated inside `dnsscanner`.
 *
 * Aggregates ALL major live, continuously validated internet sources + curated anti-sanction &
 * global seed resolvers so scans remain accurate every day even if individual URLs are unreachable:
 *  1. `SoroushMB/DNS-Master` (`assets/dns_catalog.json`) — Iranian anti-sanction, gaming & global
 *  2. `Mr-Meshky/dns-switcher` (`scripts/dns-switcher.sh`) — Iranian anti-sanction & gaming
 *  3. `farbod-s` Gist — gaming & anti-sanction community catalog
 *  4. `threatify/resolvers` (`resolvers-trusted.txt`) — trusted anycast validators
 *  5. `threatify/resolvers` (`resolvers.txt`) — 16,000+ resolvers validated every 6 hours
 *  6. `rathinadev/recon-resolvers` (`resolvers.txt`) — hourly validated non-hijacking resolvers
 *  7. `blacklanternsecurity/public-dns-servers` (`nameservers.txt`) — weekly verified `public-dns.info`
 *  8. `public-dns.info/nameservers.txt` — global public DNS directory
 */
object DnsSourceRepository {

    private const val DIR_NAME = "dnsscanner"
    private const val CACHE_FILE = "catalog_v1.json"
    private const val DAILY_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
    // Keep mass global resolver feeds bounded to keep on-device UDP scanning ultra-fast & carrier-safe.
    private const val MAX_PER_MASS_SOURCE = 220
    private const val MAX_TOTAL_CANDIDATES = 650

    private val IPV4_EXTRACT = Regex("""\b(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})\b""")

    private val httpClient = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private data class RemoteSource(
        val id: String,
        val url: String,
        val isMassFeed: Boolean,
        val isCatalogJson: Boolean = false,
        val isTrustedFeed: Boolean = false,
    )

    private val REMOTE_SOURCES = listOf(
        RemoteSource(
            id = "DNS-Master",
            url = "https://raw.githubusercontent.com/SoroushMB/DNS-Master/main/assets/dns_catalog.json",
            isMassFeed = false,
            isCatalogJson = true,
        ),
        RemoteSource(
            id = "dns-switcher",
            url = "https://raw.githubusercontent.com/Mr-Meshky/dns-switcher/main/scripts/dns-switcher.sh",
            isMassFeed = false,
        ),
        RemoteSource(
            id = "farbod-gaming",
            url = "https://gist.githubusercontent.com/farbod-s/9f543fb71286b75b95248ade18caea4e/raw",
            isMassFeed = false,
        ),
        RemoteSource(
            id = "threatify-trusted",
            url = "https://raw.githubusercontent.com/threatify/resolvers/main/resolvers-trusted.txt",
            isMassFeed = false,
            isTrustedFeed = true,
        ),
        RemoteSource(
            id = "threatify-6h",
            url = "https://raw.githubusercontent.com/threatify/resolvers/main/resolvers.txt",
            isMassFeed = true,
        ),
        RemoteSource(
            id = "rathinadev-1h",
            url = "https://raw.githubusercontent.com/rathinadev/recon-resolvers/main/resolvers.txt",
            isMassFeed = true,
        ),
        RemoteSource(
            id = "bls-public-dns",
            url = "https://raw.githubusercontent.com/blacklanternsecurity/public-dns-servers/master/nameservers.txt",
            isMassFeed = true,
        ),
        RemoteSource(
            id = "public-dns.info",
            url = "https://public-dns.info/nameservers.txt",
            isMassFeed = true,
        ),
    )

    /** Curated offline-ready seed of verified Iranian anti-sanction, gaming, and global DNS servers. */
    val CURATED_SEED: List<DnsCandidate> = buildList {
        fun addPair(name: String, anti: Boolean, trusted: Boolean, vararg ips: String) {
            ips.forEach { ip ->
                add(DnsCandidate(ip = ip, providerName = name, sourceName = "Curated", hintAntiSanction = anti, isTrustedCatalog = trusted))
            }
        }
        // Iranian anti-sanction & gaming resolvers (verified from 2026 catalogs & live docs)
        addPair("Shecan", true, true, "178.22.122.100", "185.51.200.2")
        addPair("Shecan Pro", true, true, "178.22.122.101", "185.51.200.1")
        addPair("Electro", true, true, "78.157.42.100", "78.157.42.101", "78.157.108.21", "78.157.108.22")
        addPair("Electro Public", true, true, "194.5.193.5", "194.5.193.6")
        addPair("403.online", true, true, "10.202.10.202", "10.202.10.102")
        addPair("Radar Game", true, true, "10.202.10.10", "10.202.10.11")
        addPair("Begzar", true, true, "185.55.226.26", "185.55.225.25", "185.55.224.24")
        addPair("Shelter", true, true, "94.103.125.157", "94.103.125.158", "185.86.136.241", "185.86.136.242")
        addPair("Zeus", true, true, "37.32.5.60", "37.32.5.61")
        addPair("Level 15", true, true, "185.105.238.167", "185.105.239.167")
        addPair("Vanilla", true, true, "10.139.177.21", "10.139.177.22", "10.202.10.100", "10.202.10.101")
        addPair("Hostiran", true, true, "172.29.0.100", "172.29.2.100")
        addPair("Pishgaman", true, true, "5.202.100.100", "5.202.100.101")
        addPair("Shatel", true, true, "85.15.1.14", "85.15.1.15")
        addPair("Server.ir", true, true, "194.104.158.48", "194.104.158.78")
        // Major global, privacy, security & gaming resolvers
        addPair("Cloudflare", false, true, "1.1.1.1", "1.0.0.1")
        addPair("Cloudflare Security", false, true, "1.1.1.2", "1.0.0.2")
        addPair("Google DNS", false, true, "8.8.8.8", "8.8.4.4")
        addPair("Quad9 Secure", false, true, "9.9.9.9", "149.112.112.112")
        addPair("Quad9 Open", false, true, "9.9.9.10", "149.112.112.10")
        addPair("OpenDNS", false, true, "208.67.222.222", "208.67.220.220")
        addPair("AdGuard DNS", false, true, "94.140.14.14", "94.140.15.15")
        addPair("AdGuard Unfiltered", false, true, "94.140.14.140", "94.140.14.141")
        addPair("Control D", false, true, "76.76.2.0", "76.76.10.0")
        addPair("Control D Malware", false, true, "76.76.2.1", "76.76.10.1")
        addPair("NextDNS", false, true, "45.90.28.0", "45.90.30.0")
        addPair("DNS.SB", false, true, "185.222.222.222", "45.11.45.11")
        addPair("DNS.WATCH", false, true, "84.200.69.80", "84.200.70.40")
        addPair("UncensoredDNS", false, true, "91.239.100.100", "89.233.43.71")
        addPair("DNS4EU", false, true, "86.54.11.100", "86.54.11.200")
        addPair("CleanBrowsing Sec", false, true, "185.228.168.9", "185.228.169.9")
        addPair("Comodo Secure", false, true, "8.26.56.26", "8.20.247.20")
        addPair("Verisign", false, true, "64.6.64.6", "64.6.65.6")
        addPair("Hurricane Electric", false, true, "74.82.42.42")
        addPair("UltraDNS", false, true, "156.154.70.1", "156.154.71.1")
        addPair("Yandex Basic", false, true, "77.88.8.8", "77.88.8.1")
        addPair("Yandex Safe", false, true, "77.88.8.88", "77.88.8.2")
        addPair("NTT", false, true, "129.250.35.250", "129.250.35.251")
        addPair("SafeDNS", false, true, "195.46.39.39", "195.46.39.40")
        addPair("CZ.NIC ODVR", false, true, "193.17.47.1", "185.43.135.1")
        addPair("dnsforge", false, true, "176.9.93.198", "176.9.1.117")
    }

    data class CatalogSnapshot(
        val candidates: List<DnsCandidate>,
        val sourcesConnected: Int,
        val lastUpdatedEpochMs: Long,
    )

    fun loadCachedOrSeed(context: Context): CatalogSnapshot {
        val file = cacheFile(context)
        if (file.exists()) {
            val parsed = runCatching { decodeCache(file.readText(Charsets.UTF_8)) }.getOrNull()
            if (parsed != null && parsed.candidates.isNotEmpty()) {
                return parsed
            }
        }
        return CatalogSnapshot(
            candidates = CURATED_SEED.filter { DnsSafetyChecker.isValidResolverIp(it.ip) }.distinctBy { it.ip },
            sourcesConnected = 0,
            lastUpdatedEpochMs = 0L,
        )
    }

    fun isDailyRefreshDue(lastUpdatedEpochMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        lastUpdatedEpochMs <= 0L || (nowMs - lastUpdatedEpochMs) >= DAILY_REFRESH_INTERVAL_MS

    /**
     * Fetches all configured remote DNS lists in parallel, filters out invalid/malicious IPs,
     * merges with [CURATED_SEED], persists to disk for 24h reuse, and returns the merged snapshot.
     */
    suspend fun refreshAllSources(context: Context): CatalogSnapshot = withContext(Dispatchers.IO) {
        val seedMap = LinkedHashMap<String, DnsCandidate>()
        for (c in CURATED_SEED) {
            if (DnsSafetyChecker.isValidResolverIp(c.ip)) seedMap[c.ip] = c
        }

        val fetched = coroutineScope {
            REMOTE_SOURCES.map { src ->
                async {
                    val body = fetchText(src.url) ?: return@async (src to emptyList<DnsCandidate>())
                    val items = if (src.isCatalogJson) {
                        parseDnsMasterJson(body, src.id)
                    } else {
                        extractIpsFromText(body, src)
                    }
                    src to items
                }
            }.awaitAll()
        }

        var okSources = 0
        // Priority 1: curated anti-sanction & named feeds first.
        for ((src, items) in fetched) {
            if (items.isNotEmpty()) okSources++
            if (src.isMassFeed) continue
            for (c in items) {
                if (!DnsSafetyChecker.isValidResolverIp(c.ip)) continue
                val existing = seedMap[c.ip]
                seedMap[c.ip] = if (existing == null) c else existing.copy(
                    providerName = existing.providerName.ifBlank { c.providerName },
                    hintAntiSanction = existing.hintAntiSanction || c.hintAntiSanction,
                    isTrustedCatalog = existing.isTrustedCatalog || c.isTrustedCatalog,
                )
            }
        }
        // Priority 2: mass continuously-validated feeds (bounded slice so scans stay blazingly fast!).
        for ((src, items) in fetched) {
            if (!src.isMassFeed) continue
            for (c in items) {
                if (seedMap.size >= MAX_TOTAL_CANDIDATES) break
                if (!DnsSafetyChecker.isValidResolverIp(c.ip)) continue
                if (!seedMap.containsKey(c.ip)) seedMap[c.ip] = c
            }
        }

        val now = System.currentTimeMillis()
        val snap = CatalogSnapshot(
            candidates = seedMap.values.toList(),
            sourcesConnected = okSources,
            lastUpdatedEpochMs = if (okSources > 0) now else loadCachedOrSeed(context).lastUpdatedEpochMs,
        )
        if (okSources > 0) {
            runCatching {
                val f = cacheFile(context)
                f.parentFile?.mkdirs()
                f.writeText(encodeCache(snap), Charsets.UTF_8)
            }
        }
        AppLog.info(LogCategory.DNS, "DNS Scanner daily sources refreshed: ok=$okSources/${REMOTE_SOURCES.size} total=${snap.candidates.size}")
        snap
    }

    private fun fetchText(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Aimobix-DnsScanner/1.0")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            // Read bounded head (<= 512KB) so huge feeds never spike RAM on mobile devices.
            val stream = resp.body?.byteStream() ?: return null
            val buf = ByteArray(512 * 1024)
            var total = 0
            while (total < buf.size) {
                val n = stream.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            String(buf, 0, total, Charsets.UTF_8)
        }
    }.getOrNull()

    private fun parseDnsMasterJson(jsonText: String, sourceName: String): List<DnsCandidate> = runCatching {
        val root = JSONObject(jsonText)
        val entries = root.optJSONArray("entries") ?: return emptyList()
        val out = mutableListOf<DnsCandidate>()
        for (i in 0 until entries.length()) {
            val obj = entries.optJSONObject(i) ?: continue
            val name = obj.optString("name").trim()
            val cat = obj.optString("category").lowercase().trim()
            val isAnti = cat == "antisanction" || cat == "gaming"
            val ips = obj.optJSONArray("ips") ?: continue
            for (j in 0 until ips.length()) {
                val ip = ips.optString(j).trim()
                if (DnsSafetyChecker.isValidResolverIp(ip)) {
                    out.add(
                        DnsCandidate(
                            ip = ip,
                            providerName = name,
                            sourceName = sourceName,
                            hintAntiSanction = isAnti,
                            isTrustedCatalog = true,
                        )
                    )
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun extractIpsFromText(text: String, src: RemoteSource): List<DnsCandidate> {
        val cap = if (src.isMassFeed) MAX_PER_MASS_SOURCE else 400
        val unique = LinkedHashSet<String>()
        for (match in IPV4_EXTRACT.findAll(text)) {
            val ip = match.groupValues[1]
            if (DnsSafetyChecker.isValidResolverIp(ip)) {
                unique.add(ip)
                if (unique.size >= cap) break
            }
        }
        return unique.map { ip ->
            DnsCandidate(
                ip = ip,
                providerName = "",
                sourceName = src.id,
                hintAntiSanction = false,
                isTrustedCatalog = src.isTrustedFeed,
            )
        }
    }

    private fun cacheFile(context: Context): File = File(File(context.filesDir, DIR_NAME), CACHE_FILE)

    private fun encodeCache(snap: CatalogSnapshot): String {
        val arr = org.json.JSONArray()
        for (c in snap.candidates) {
            arr.put(
                JSONObject()
                    .put("ip", c.ip)
                    .put("p", c.providerName)
                    .put("s", c.sourceName)
                    .put("a", c.hintAntiSanction)
                    .put("t", c.isTrustedCatalog)
            )
        }
        return JSONObject()
            .put("sources", snap.sourcesConnected)
            .put("updated", snap.lastUpdatedEpochMs)
            .put("items", arr)
            .toString()
    }

    private fun decodeCache(raw: String): CatalogSnapshot {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("items") ?: return CatalogSnapshot(emptyList(), 0, 0L)
        val list = ArrayList<DnsCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ip = o.optString("ip").trim()
            if (!DnsSafetyChecker.isValidResolverIp(ip)) continue
            list.add(
                DnsCandidate(
                    ip = ip,
                    providerName = o.optString("p"),
                    sourceName = o.optString("s"),
                    hintAntiSanction = o.optBoolean("a", false),
                    isTrustedCatalog = o.optBoolean("t", false),
                )
            )
        }
        return CatalogSnapshot(
            candidates = list,
            sourcesConnected = root.optInt("sources", 0),
            lastUpdatedEpochMs = root.optLong("updated", 0L),
        )
    }
}
