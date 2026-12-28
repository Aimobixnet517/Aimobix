package io.aimobix.vpn.data

import android.content.Context
import io.aimobix.vpn.model.AdBlockStatus
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared Global AdBlock Repository wired across Aimobix and ALL current/future VPN methods.
 *  - Pulls from 5 independent, daily-updated open-source ad/tracker blocklists in parallel.
 *  - Auto-updates every 15 minutes via [io.aimobix.vpn.worker.AdBlockUpdateWorker] AND supports
 *    manual user-triggered refresh from Settings.
 *  - Deduplicates atomically into `filesDir/adblock/domains.txt` (capped at [MAX_DOMAINS] for
 *    predictable low RAM footprint) and exposes O(1) suffix matching via [shouldBlock].
 *  - Ships a compact baseline seed (including global + Iranian ad networks) so blocking works
 *    from second zero even before the first online sync completes.
 *  - Strictly allowlists Aimobix, Lantern, update CDNs, and essential OS/Google infra.
 */
object AdBlockRepository {

    data class BlocklistSource(
        val id: String,
        val name: String,
        val url: String,
        /** CDN mirror tried when the primary is unreachable (DNS-filtered lines). */
        val mirrorUrl: String? = null,
    )

    val SOURCES: List<BlocklistSource> = listOf(
        BlocklistSource("adaway", "AdAway", "https://adaway.org/hosts.txt"),
        BlocklistSource(
            "stevenblack", "StevenBlack",
            "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
            "https://cdn.jsdelivr.net/gh/StevenBlack/hosts@master/hosts",
        ),
        BlocklistSource("peterlowe", "Peter Lowe", "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext"),
        BlocklistSource(
            "hagezi_light", "Hagezi Light",
            "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/light-onlydomains.txt",
            "https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@main/wildcard/light-onlydomains.txt",
        ),
        // 1Hosts Lite — the o0.pages.dev copy resolves to a poisoned address on
        // filtered DNS; upstream's own GitHub repo carries the identical file.
        BlocklistSource(
            "onehosts_lite", "1Hosts Lite",
            "https://raw.githubusercontent.com/badmojr/1Hosts/master/Lite/hosts.txt",
            "https://cdn.jsdelivr.net/gh/badmojr/1Hosts@master/Lite/hosts.txt",
        ),
    )

    private const val PREFS_NAME = "aimobix_adblock_v1"
    private const val BACKOFF_KEY = "backoff:"
    private const val BACKOFF_MS = 6L * 3_600_000L
    private const val KEY_ACTIVE_SOURCES = "active_sources"
    private const val KEY_LAST_UPDATED_MS = "last_updated_ms"
    private const val KEY_IS_BASELINE = "is_baseline"
    private const val KEY_LAST_ERROR = "last_error"
    private const val MAX_DOMAINS = 140_000
    private const val MAX_SINGLE_SOURCE_BYTES = 14 * 1024 * 1024
    private const val CACHE_DIR = "adblock"
    private const val CACHE_FILE = "domains.txt"
    private const val RULESET_FILE = "adblock-ruleset.json"

    private val ALLOWLIST_SUFFIXES: Set<String> = setOf(
        "localhost",
        "local",
        "aimobix.io",
        "getlantern.org",
        "lantern.io",
        "getiantem.org",
        "github.com",
        "raw.githubusercontent.com",
        "api.github.com",
        "adaway.org",
        "pgl.yoyo.org",
        "jsdelivr.net",
        "cloudflare.com",
        "cloudflare-dns.com",
        "gstatic.com",
        "googleapis.com",
        "google.com",
        "android.com",
        "shaparak.ir",
        "bmi.ir",
        "bankmellat.ir",
        "digikala.com",
        "snapp.taxi",
        "snapp.cab",
    )

    // Curated offline baseline so AdBlock works immediately on second zero before first sync.
    private val BASELINE_DOMAINS: Set<String> = setOf(
        "doubleclick.net", "googleadservices.com", "googlesyndication.com", "adservice.google.com",
        "pagead2.googlesyndication.com", "admob.com", "ads.youtube.com", "analytics.google.com",
        "app-measurement.com", "google-analytics.com", "googletagmanager.com", "unityads.unity3d.com",
        "applovin.com", "rt.applovin.com", "ms.applovin.com", "chartboost.com", "vungle.com",
        "ads.vungle.com", "ironsrc.com", "outcome-ssp.supersonicads.com", "mopub.com", "taboola.com",
        "outbrain.com", "criteo.com", "criteo.net", "adsrvr.org", "adnxs.com", "pubmatic.com",
        "rubiconproject.com", "openx.net", "casalemedia.com", "media.net", "scorecardresearch.com",
        "quantserve.com", "branch.io", "adjust.com", "app.adjust.com", "appsflyer.com",
        "t.appsflyer.com", "inmobi.com", "tapjoy.com", "flurry.com", "smaato.net", "adcolony.com",
        "mintegral.com", "pangle.io", "bytedance.com", "pangleglobal.com", "adform.net",
        "advertising.com", "smartadserver.com", "teads.tv", "mgid.com", "revcontent.com",
        "propellerads.com", "popads.net", "popcash.net", "exoclick.com", "juicyads.com",
        "adsterra.com", "monetag.com", "adroll.com", "hotjar.com", "mixpanel.com", "amplitude.com",
        "segment.io", "segment.com", "braze.com", "onesignal.com", "bugsnag.com", "clarity.ms",
        "ads.twitter.com", "ads.tiktok.com", "analytics.tiktok.com", "ads.linkedin.com",
        "ads.pinterest.com", "ads.yahoo.com", "ads.msn.com", "ad.doubleclick.net",
        "stats.g.doubleclick.net", "pixel.facebook.com", "an.facebook.com", "ads.facebook.com",
        "graph.instagram.com", "events.data.microsoft.com", "telemetry.microsoft.com",
        "vortex.data.microsoft.com", "settings-win.data.microsoft.com", "metrics.icloud.com",
        // Iranian mobile/web ad & tracker networks
        "yektanet.com", "cdn.yektanet.com", "ua.yektanet.com", "mediaad.org", "s1.mediaad.org",
        "tapsell.ir", "api.tapsell.ir", "adivery.com", "api.adivery.com", "sanjagh.com",
        "najva.com", "app.najva.com", "sabavision.com", "plus.sabavision.com", "adtrace.io",
        "metrix.ir", "chabok.io", "magnetadservices.com", "adp.ir", "anetwork.ir", "poshtiban.ir",
        "farhadexchange-ads.invalid", "kaprila.com", "dezh.io", "clickyab.com",
        // Spam / pop-under / crypto-mining trackers
        "coinhive.com", "coin-hive.com", "crypto-loot.com", "jsecoin.com", "minero.cc",
        "2mdn.net", "adbrite.com", "adblade.com", "bidswitch.net", "contextweb.com",
        "demdex.net", "everesttech.net", "exponential.com", "imrworldwide.com", "krxd.net",
        "lijit.com", "mathtag.com", "mookie1.com", "nexac.com", "rfihub.com", "rlcdn.com",
        "serving-sys.com", "sharethrough.com", "simpli.fi", "spotxchange.com", "stickyadstv.com",
        "tapad.com", "tremorhub.com", "tribalfusion.com", "turn.com", "yieldmo.com",
    )

    private val HOSTS_WHITESPACE = Regex("\\s+")
    private val DOMAIN_LINE_REGEX = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$")

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val updateMutex = Mutex()
    private val hitCounter = AtomicLong(0L)

    @Volatile
    private var initialized = false

    @Volatile
    private var enabledFlag = false

    @Volatile
    private var domainSet: Set<String> = BASELINE_DOMAINS.filterTo(HashSet()) { isValidBlockDomain(it) }

    @Volatile
    private var ruleSetFile: File? = null

    private val _status = MutableStateFlow(
        AdBlockStatus(
            enabled = false,
            totalDomains = BASELINE_DOMAINS.size,
            totalSources = SOURCES.size,
            isBaselineOnly = true,
        )
    )
    val status: StateFlow<AdBlockStatus> = _status.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val appCtx = context.applicationContext
        val dir = File(appCtx.filesDir, CACHE_DIR).apply { mkdirs() }
        val file = File(dir, CACHE_FILE)
        ruleSetFile = File(dir, RULESET_FILE)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val loaded = if (file.exists() && file.length() > 0L) {
            runCatching {
                val set = HashSet<String>(minOf(MAX_DOMAINS, 64_000))
                file.useLines(Charsets.UTF_8) { seq ->
                    for (line in seq) {
                        val d = line.trim()
                        if (isValidBlockDomain(d)) {
                            set.add(d)
                            if (set.size >= MAX_DOMAINS) break
                        }
                    }
                }
                set
            }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        if (loaded.size >= BASELINE_DOMAINS.size) {
            domainSet = loaded
        } else {
            domainSet = BASELINE_DOMAINS.filterTo(HashSet()) { isValidBlockDomain(it) }
        }
        // Ensure sing-box v3 ruleset file always exists immediately on startup (not only after sync!)
        val rs = ruleSetFile
        if (rs != null) {
            // Regenerate on startup to remove stale/invalid entries and keep the
            // exported rule set consistent with the authoritative cached list.
            writeSingBoxRuleSet(rs, domainSet)
        }
        _status.value = AdBlockStatus(
            enabled = enabledFlag,
            totalDomains = domainSet.size,
            activeSources = prefs.getInt(KEY_ACTIVE_SOURCES, 0),
            totalSources = SOURCES.size,
            blockedHits = hitCounter.get(),
            lastUpdatedEpochMs = prefs.getLong(KEY_LAST_UPDATED_MS, 0L),
            lastError = prefs.getString(KEY_LAST_ERROR, null),
            isBaselineOnly = prefs.getBoolean(KEY_IS_BASELINE, loaded.size < BASELINE_DOMAINS.size),
        )
        initialized = true
        AppLog.info(
            LogCategory.ADBLOCK,
            "Initialized (enabled=$enabledFlag domains=${domainSet.size} baseline=${_status.value.isBaselineOnly} durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt})"
        )
    }

    fun setEnabled(enabled: Boolean) {
        if (enabledFlag == enabled && _status.value.enabled == enabled) return
        enabledFlag = enabled
        _status.update { it.copy(enabled = enabled) }
        AppLog.info(LogCategory.ADBLOCK, "Global Block ads set to $enabled (domains=${domainSet.size})")
    }

    fun isEnabled(): Boolean = enabledFlag

    /** Absolute path to a sing-box v3 rule-set JSON for future VPN methods (Xray/sing-box). */
    fun ruleSetPath(): String? = ruleSetFile?.takeIf { it.exists() }?.absolutePath

    /** Export exactly the validated active set for engines that filter ordinary DNS. */
    @Synchronized
    fun exportEffectiveDomainList(context: Context): String {
        val dir = File(context.applicationContext.filesDir, CACHE_DIR).apply { mkdirs() }
        val target = File(dir, "effective-domains.txt")
        val tmp = File(dir, "effective-domains.txt.tmp")
        val snapshot = domainSet
        check(snapshot.isNotEmpty()) { "Ad-block domain list is empty" }
        tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (domain in snapshot) {
                if (isValidBlockDomain(domain)) {
                    writer.write(domain)
                    writer.newLine()
                }
            }
        }
        check(tmp.renameTo(target)) { "Could not install ad-block domain list" }
        return target.absolutePath
    }

    /** Changes when a new rule-set is installed, for invalidating the tunnel's remote cache. */
    fun ruleSetVersion(): Long = ruleSetFile?.lastModified()?.coerceAtLeast(0L) ?: 0L

    /** Reads the compact sing-box v3 AdBlock rule-set JSON bytes served by [io.aimobix.vpn.engine.core.AdBlockRuleServer]. */
    fun readRuleSetBytes(): ByteArray {
        val rs = ruleSetFile
        if (rs != null && (!rs.exists() || rs.length() < 32L)) {
            writeSingBoxRuleSet(rs, domainSet)
        }
        return runCatching {
            if (rs != null && rs.exists() && rs.length() >= 32L) {
                rs.readBytes()
            } else {
                buildSingBoxRuleSetBytes(BASELINE_DOMAINS)
            }
        }.getOrElse {
            buildSingBoxRuleSetBytes(BASELINE_DOMAINS)
        }
    }

    private fun buildSingBoxRuleSetBytes(domains: Set<String>): ByteArray {
        val sb = StringBuilder(domains.size * 24 + 48)
        sb.append("""{"version":3,"rules":[{"domain_suffix":[""")
        var first = true
        var count = 0
        for (d in domains) {
            if (count >= MAX_DOMAINS) break
            if (!isValidBlockDomain(d)) continue
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(d).append('"')
            count++
        }
        sb.append("]}]}")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * O(1) domain & parent-domain suffix check (e.g. `foo.bar.doubleclick.net` matches `doubleclick.net`).
     * Never blocks allowlisted infrastructure domains.
     */
    fun shouldBlock(domain: String): Boolean {
        if (!enabledFlag) return false
        val clean = domain.trim().trimEnd('.').lowercase(Locale.US)
        if (clean.isEmpty() || !clean.contains('.')) return false
        if (isAllowlisted(clean)) return false
        val set = domainSet
        var candidate = clean
        var depth = 0
        while (depth < 8) {
            if (candidate in set) {
                val hits = hitCounter.incrementAndGet()
                if (hits <= 20L || hits % 25L == 0L) {
                    _status.update { it.copy(blockedHits = hits) }
                }
                return true
            }
            val dot = candidate.indexOf('.')
            if (dot < 0 || dot >= candidate.length - 1) break
            candidate = candidate.substring(dot + 1)
            if (!candidate.contains('.')) break
            depth++
        }
        return false
    }

    fun isAllowlisted(domain: String): Boolean {
        val clean = domain.trim().trimEnd('.').lowercase(Locale.US)
        // Walk parent labels without allocating a new suffix per allowlist entry.
        var suffix = clean
        while (true) {
            if (suffix in ALLOWLIST_SUFFIXES) return true
            val dot = suffix.indexOf('.')
            if (dot < 0) return false
            suffix = suffix.substring(dot + 1)
        }
    }

    /** Parses hosts-file lines (`0.0.0.0 ad.example`, `127.0.0.1 ad.example`) AND plain domain lists. */
    fun parseBlocklistLine(rawLine: String): String? {
        var line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("!") || line.startsWith("[")) return null
        val hashIdx = line.indexOf('#')
        if (hashIdx >= 0) line = line.substring(0, hashIdx).trim()
        if (line.isEmpty()) return null
        // Adblock Plus syntax (`||example.com^`)
        if (line.startsWith("||") && line.contains('^')) {
            val host = line.removePrefix("||").substringBefore('^').substringBefore('$').trim().lowercase(Locale.US)
            return host.takeIf { isValidBlockDomain(it) }
        }
        val parts = line.split(HOSTS_WHITESPACE, limit = 3)
        val token = when {
            parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1" || parts[0] == "::" || parts[0] == "::1") -> parts[1]
            parts.size == 1 -> parts[0]
            else -> return null
        }.trim().trimEnd('.').lowercase(Locale.US)
        return token.takeIf { isValidBlockDomain(it) }
    }

    private fun isValidBlockDomain(d: String): Boolean {
        if (d.length < 4 || d.length > 253) return false
        if (d == "localhost" || d == "localhost.localdomain" || d == "local" || d == "broadcasthost") return false
        if (!DOMAIN_LINE_REGEX.matches(d)) return false
        if (isAllowlisted(d)) return false
        return true
    }

    suspend fun updateLists(context: Context, reason: String): AdBlockStatus = withContext(Dispatchers.IO) {
        init(context)
        if (!updateMutex.tryLock()) {
            return@withContext _status.value
        }
        try {
            _status.update { it.copy(isUpdating = true, lastError = null) }
            AppLog.info(LogCategory.ADBLOCK, "Updating ${SOURCES.size} blocklists ($reason)…")

            // The 15-minute worker used to re-hit dead sources forever, spamming
            // the log every quarter hour. A source that failed goes into a 6-hour
            // backoff; manual refresh ("manual"/"toggle-on") always tries it again.
            val backoffPrefs = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val auto = reason == "auto-15m"
            val nowMs = System.currentTimeMillis()
            val skipped = mutableListOf<String>()
            val toFetch = ArrayList<BlocklistSource>(SOURCES.size)
            for (src in SOURCES) {
                if (auto && backoffPrefs.getLong(BACKOFF_KEY + src.id, 0L).let { it != 0L && nowMs - it < BACKOFF_MS }) {
                    skipped.add(src.name)
                } else {
                    toFetch.add(src)
                }
            }
            if (skipped.isNotEmpty()) {
                AppLog.info(LogCategory.ADBLOCK, "Backoff skip (${BACKOFF_MS / 3_600_000}h): ${skipped.joinToString()}")
            }

            val merged = HashSet<String>(minOf(MAX_DOMAINS, 85_000))
            merged.addAll(BASELINE_DOMAINS.filter { isValidBlockDomain(it) })
            var okSources = 0
            val errors = mutableListOf<String>()

            // Merge in source order. Keep at most two parsed sources in memory.
            for (batch in toFetch.chunked(2)) {
                val results = coroutineScope { batch.map { src -> async { fetchSource(src) } }.awaitAll() }
                for ((src, domains, err) in results) {
                    if (domains != null && domains.isNotEmpty()) {
                        okSources++
                        backoffPrefs.edit().remove(BACKOFF_KEY + src.id).apply()
                        for (d in domains) {
                            if (merged.size >= MAX_DOMAINS) break
                            merged.add(d)
                        }
                        AppLog.info(LogCategory.ADBLOCK, "Source OK: ${src.name} (+${domains.size} domains)")
                    } else {
                        backoffPrefs.edit().putLong(BACKOFF_KEY + src.id, System.currentTimeMillis()).apply()
                        val msg = "${src.name}: ${err ?: "empty"}"
                        errors.add(msg)
                        AppLog.warn(LogCategory.ADBLOCK, "Source failed: $msg")
                    }
                }
            }

            // A partial refresh must not discard previously cached protection
            // simply because one source is temporarily unreachable. A fully
            // successful refresh is allowed to remove domains no longer listed.
            if (okSources > 0 && errors.isNotEmpty()) {
                for (d in domainSet) {
                    if (merged.size >= MAX_DOMAINS) break
                    if (isValidBlockDomain(d)) merged.add(d)
                }
            }

            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            if (okSources > 0) {
                val dir = File(appCtx.filesDir, CACHE_DIR).apply { mkdirs() }
                val tmp = File(dir, "$CACHE_FILE.tmp")
                tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for (d in merged) {
                        writer.write(d)
                        writer.newLine()
                    }
                }
                val target = File(dir, CACHE_FILE)
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                    tmp.delete()
                }
                // Export the same validated domain set that the repository uses.
                writeSingBoxRuleSet(File(dir, RULESET_FILE), merged)

                domainSet = merged
                prefs.edit()
                    .putInt(KEY_ACTIVE_SOURCES, okSources)
                    .putLong(KEY_LAST_UPDATED_MS, now)
                    .putBoolean(KEY_IS_BASELINE, false)
                    .putString(KEY_LAST_ERROR, if (errors.isNotEmpty()) errors.joinToString("; ").take(180) else null)
                    .apply()

                val updated = AdBlockStatus(
                    enabled = enabledFlag,
                    isUpdating = false,
                    totalDomains = merged.size,
                    activeSources = okSources,
                    totalSources = SOURCES.size,
                    blockedHits = hitCounter.get(),
                    lastUpdatedEpochMs = now,
                    lastError = if (errors.isNotEmpty()) errors.joinToString("; ").take(180) else null,
                    isBaselineOnly = false,
                )
                _status.value = updated
                AppLog.info(
                    LogCategory.ADBLOCK,
                    "Update complete: ${merged.size} unique domains from $okSources/${SOURCES.size} sources"
                )
                return@withContext updated
            } else {
                if (errors.isEmpty() && skipped.isNotEmpty()) {
                    // Nothing tried — everything is in backoff; keep the cached list.
                    AppLog.info(LogCategory.ADBLOCK, "All sources in backoff (${skipped.joinToString()}); keeping cached list")
                    return@withContext _status.value.copy(isUpdating = false)
                }
                val errSummary = errors.joinToString("; ").take(180)
                prefs.edit().putString(KEY_LAST_ERROR, errSummary).apply()
                val failed = _status.value.copy(
                    isUpdating = false,
                    lastError = errSummary,
                )
                _status.value = failed
                AppLog.error(LogCategory.ADBLOCK, "All ${SOURCES.size} sources failed: $errSummary")
                return@withContext failed
            }
        } catch (e: java.io.IOException) {
            AppLog.warn(LogCategory.ADBLOCK, "Could not save filter list: ${e.javaClass.simpleName}")
            _status.update { it.copy(isUpdating = false, lastError = e.message ?: "Storage error") }
            _status.value
        } finally {
            _status.update { it.copy(isUpdating = false) }
            updateMutex.unlock()
        }
    }

    private data class SourceResult(
        val source: BlocklistSource,
        val domains: List<String>?,
        val error: String?,
    )

    private fun fetchSource(source: BlocklistSource): SourceResult {
        // Primary, then the CDN mirror — one dead host must not take the source down.
        val candidates = listOfNotNull(source.url, source.mirrorUrl?.takeIf { it != source.url })
        var body: okhttp3.ResponseBody? = null
        var responseToClose: okhttp3.Response? = null
        var error: String? = null
        for (url in candidates) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Aimobix/1.0.0")
                    .header("Cache-Control", "no-cache")
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    resp.close()
                    error = "HTTP ${resp.code}"
                    continue
                }
                body = resp.body
                if (body != null) {
                    responseToClose = resp
                    if (url != source.url) {
                        AppLog.info(LogCategory.ADBLOCK, "${source.name}: using mirror ${url.substringBefore('?')}")
                    }
                    break
                }
                resp.close()
                error = "empty body"
            } catch (t: Throwable) {
                error = t.message ?: t::class.java.simpleName
            }
        }
        if (body == null) {
            return SourceResult(source, null, error ?: "unreachable")
        }
        return try {
            val collected = try {
                val list = ArrayList<String>(4096)
                var bytesRead = 0L
                body.byteStream().bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        bytesRead += line.length + 1
                        if (bytesRead > MAX_SINGLE_SOURCE_BYTES) break
                        val domain = parseBlocklistLine(line) ?: continue
                        list.add(domain)
                        if (list.size >= MAX_DOMAINS) break
                    }
                }
                list
            } finally {
                // Returns the connection to the pool (and releases it on parse errors).
                runCatching { responseToClose?.close() }
            }
            SourceResult(source, collected, null)
        } catch (t: Throwable) {
            SourceResult(source, null, t.message ?: t::class.java.simpleName)
        }
    }

    private fun writeSingBoxRuleSet(target: File, domains: Set<String>) {
        runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeBytes(buildSingBoxRuleSetBytes(domains))
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }
}
