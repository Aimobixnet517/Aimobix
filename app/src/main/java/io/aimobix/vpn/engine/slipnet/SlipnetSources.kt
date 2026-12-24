package io.aimobix.vpn.engine.slipnet

import android.content.Context
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.tor.TorCountryControl
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Curated SlipNet config sources: the GitHub collectors plus the public Telegram
 * preview pages of the official channel and the config channels it recommends.
 * Sync is best-effort per source — one dead source never discards the cache, and
 * while SlipNet itself is connected the fetch rides the tunnel's own SOCKS port
 * so a filtered physical line still refreshes.
 */
internal object SlipnetSources {

    data class Source(val id: String, val name: String, val kind: String, val url: String) {
        /**
         * Fallback mirrors tried in order when the primary fails. GitHub raw is
         * mirrored on jsDelivr (itself usually reachable where GitHub is throttled);
         * Telegram previews are mirrored through public read-proxies because t.me is
         * filtered on most Iranian lines and users asked for the configs anyway.
         * Mirrors are public-web proxies of public content — no credentials involved.
         */
        val mirrors: List<String>
            get() = when {
                kind == "github" -> gitHubMirror(url)?.let { listOf(it) }.orEmpty()
                kind == "telegram" -> {
                    val enc = java.net.URLEncoder.encode(url, "UTF-8")
                    listOf(
                        "https://r.jina.ai/" + url,
                        "https://api.allorigins.win/raw?url=" + enc,
                        "https://corsproxy.io/?url=" + enc,
                        "https://api.cors.lol/raw?url=" + enc,
                        "https://everyorigin.workers.dev/?url=" + enc,
                        "https://corsproxy.org/?url=" + enc,
                        "https://cors.eu.org/" + url,
                    )
                }
                else -> emptyList()
            }

        private fun gitHubMirror(raw: String): String? {
            val prefix = "https://raw.githubusercontent.com/"
            if (!raw.startsWith(prefix)) return null
            val parts = raw.removePrefix(prefix).split('/', limit = 4)
            if (parts.size != 4) return null
            return "https://cdn.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts[3]}"
        }
    }

    data class SyncResult(val added: Int, val total: Int, val failedSources: Int, val atMs: Long)

    /** Plain-text URIs only; the CLI also speaks vless:// but those are not SlipNet configs. */
    private val LINK = Regex("slipnet(?:-enc)?://[A-Za-z0-9+/=_\\-]+")

    val DEFAULT: List<Source> = listOf(
        // ---- GitHub collectors (raw files, updated by their own bots) ----
        Source(
            "gh-mrmatioo", "MrMatioo Collector", "github",
            "https://raw.githubusercontent.com/MrMatioo/CONFIG-COLLECTOR-v2ray-slipnet-mtprotoproxy-/main/slipnet_configs.txt",
        ),
        Source(
            "gh-slipnetbank", "Slipnetbank", "github",
            "https://raw.githubusercontent.com/shervinofpersia/Slipnetbank/main/slipnet_db.json",
        ),
        Source(
            "gh-slipnetbank-html", "Slipnetbank board (HTML)", "github",
            "https://raw.githubusercontent.com/shervinofpersia/Slipnetbank/main/index.html",
        ),
        Source(
            "gh-shen", "SHΞN Text-Config", "github",
            "https://raw.githubusercontent.com/shervinofpersia/SlipNet/main/%E2%98%ACSH%CE%9EN%E2%84%A2.txt",
        ),
        // ---- GitHub mirrors of Telegram SlipNet channels. t.me is filtered in
        // Iran; these collectors (bots that scrape the channels) carry the same
        // content over raw.githubusercontent.com, which stays reachable. ----
        Source(
            "gh-test-slip", "test-slip (TG parse)", "github",
            "https://raw.githubusercontent.com/Surfboardv2ray/test-slip/main/tg/config.txt",
        ),
        Source(
            "gh-v2raycollector-azadnet", "V2rayCollector · AzadNet", "github",
            "https://raw.githubusercontent.com/RaminTabriz/V2rayCollector/main/%F0%9F%93%A1%20telegram/AzadNet/%F0%9F%95%B8%EF%B8%8F%20Slipnet.txt",
        ),
        Source(
            "gh-v2raycollector-v2rayngvpn", "V2rayCollector · v2rayngvpn", "github",
            "https://raw.githubusercontent.com/RaminTabriz/V2rayCollector/main/%F0%9F%93%A1%20telegram/v2rayngvpn/%F0%9F%95%B8%EF%B8%8F%20Slipnet.txt",
        ),
        Source(
            "gh-slipnet-sub-1", "SLIPNET_SUB 1", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no1.txt",
        ),
        Source(
            "gh-slipnet-sub-2", "SLIPNET_SUB 2", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no2.txt",
        ),
        Source(
            "gh-slipnet-sub-3", "SLIPNET_SUB 3", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no3.txt",
        ),
        Source(
            "gh-slipnet-sub-4", "SLIPNET_SUB 4", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no4.txt",
        ),
        Source(
            "gh-slipnet-sub-5", "SLIPNET_SUB 5", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no5.txt",
        ),
        Source(
            "gh-slipnet-sub-6", "SLIPNET_SUB 6", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no6.txt",
        ),
        Source(
            "gh-slipnet-sub-7", "SLIPNET_SUB 7", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no7.txt",
        ),
        Source(
            "gh-slipnet-sub-8", "SLIPNET_SUB 8", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no8.txt",
        ),
        Source(
            "gh-slipnet-sub-9", "SLIPNET_SUB 9", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no9.txt",
        ),
        Source(
            "gh-slipnet-sub-10", "SLIPNET_SUB 10", "github",
            "https://raw.githubusercontent.com/mahdiboybird/SLIPNET_SUB/main/slipnet_no10.txt",
        ),
        Source(
            "gh-trust6401", "Trust6401 Collector", "github",
            "https://raw.githubusercontent.com/Trust6401/slipnet-collector/main/SAZ%F0%9F%8F%B4%E2%80%8D%E2%98%A0%EF%B8%8F.TXT",
        ),
        Source(
            "gh-radikal", "Free-v2ray-Configs", "github",
            "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/protocols/slipnet-enc.txt",
        ),
        Source(
            "gh-meshky", "Vify (Mr-Meshky)", "github",
            "https://raw.githubusercontent.com/Mr-Meshky/vify/main/configs/slipnet-enc.txt",
        ),
        Source(
            "gh-vpnclash-speedsvpn", "VpnClashFa · Speeds VPN (TG mirror)", "github",
            "https://raw.githubusercontent.com/10ium/VpnClashFaCollector/main/src/telegram/Speeds_vpn1/messages.txt",
        ),
        // ---- Telegram public previews: official channel first, then the config
        // channels SlipNet's own announcement recommends. These load directly
        // when SlipNet or Tor is connected (the sync rides their SOCKS port) and
        // fail cleanly otherwise — the GitHub collectors above mirror them. ----
        Source("tg-official", "@SlipNet_app", "telegram", "https://t.me/s/SlipNet_app"),
        Source("tg-btb", "@Break_The_Barriers", "telegram", "https://t.me/s/Break_The_Barriers"),
        Source("tg-wallweb", "@WallWeb", "telegram", "https://t.me/s/WallWeb"),
        Source("tg-tirex", "@TirexNet", "telegram", "https://t.me/s/TirexNet"),
        Source("tg-masir", "@Masir_Sefid", "telegram", "https://t.me/s/Masir_Sefid"),
        Source("tg-baraye", "@Baraye_azadi_Info", "telegram", "https://t.me/s/Baraye_azadi_Info"),
        Source("tg-mers", "@mersvpn", "telegram", "https://t.me/s/mersvpn"),
        Source("tg-sos", "@SOSIranConnect", "telegram", "https://t.me/s/SOSIranConnect"),
        Source("tg-mehdi", "@MehdiBudam", "telegram", "https://t.me/s/MehdiBudam"),
        Source("tg-veneno", "@veneno_ir", "telegram", "https://t.me/s/veneno_ir"),
        Source("tg-deamnet", "@deamnet", "telegram", "https://t.me/s/deamnet"),
        // Official-endorsed by @SlipNet_app for config distribution (2026-12) + channels
        // confirmed to publish slipnet URIs (verified via web search 2026-12-24).
        Source("tg-sparrk", "@SparrK_VPN", "telegram", "https://t.me/s/SparrK_VPN"),
        Source("tg-king", "@King_Network7", "telegram", "https://t.me/s/King_Network7"),
        Source("tg-zed", "@Zed_NetMeli", "telegram", "https://t.me/s/Zed_NetMeli"),
        Source("tg-shahrm", "@ShahrMafia", "telegram", "https://t.me/s/ShahrMafia"),
        // Confirmed community sources from earlier collector recon.
        Source("tg-v2raypool", "@v2ray_configs_pool", "telegram", "https://t.me/s/v2ray_configs_pool"),
        Source("tg-persianvpnhub", "@persianvpnhub", "telegram", "https://t.me/s/persianvpnhub"),
        Source("tg-azadi", "@azadi_az_inja_migzare", "telegram", "https://t.me/s/azadi_az_inja_migzare"),
        Source("tg-webpackclub", "@WebPackClub", "telegram", "https://t.me/s/WebPackClub"),
    )

    /**
     * `quick=true` keeps first-connect probes snappy: short connect/call budgets.
     * Riding the tunnel (proxy != null) always gets the generous budget — a vaydns
     * link carries a few KBs/s, so a full preview page can take tens of seconds.
     */
    private fun client(quick: Boolean = false): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(if (quick) 5 else 20, TimeUnit.SECONDS)
        .readTimeout(if (quick) 10 else 45, TimeUnit.SECONDS)
        .callTimeout(if (quick) 12 else 75, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * When a tunnel is up, route the sync through SOCKS — the TUN excludes the app
     * UID, but the engines still run a local SOCKS listener the app can ride.
     * SlipNet first (the source of truth while it's connected), then Tor (its TUN
     * excludes the app too; its SOCKS port reaches t.me where the physical line is
     * filtered). Falls back to direct when neither tunnel is up.
     */
    private fun activeProxy(): Proxy? {
        val slipnet = runCatching { MethodRegistry.engineFor(SlipnetEngine.ID) }.getOrNull() as? SlipnetEngine
        if (slipnet != null && slipnet.isRunning() && slipnet.activeSocksPort in 1..65535) {
            return Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", slipnet.activeSocksPort))
        }
        val tor = runCatching { MethodRegistry.engineFor("tor") as? TorCountryControl }.getOrNull()
        if (tor != null && tor.isTorConnected) {
            tor.torSocksPort?.takeIf { it in 1..65535 }
                ?.let { return Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", it)) }
        }
        return null
    }

    /**
     * Imports the public-config snapshot bundled in the APK (assets/slipnet_seed.txt).
     * Runs offline — this is what lets a fresh install (or a total blackout with a
     * cold cache) connect, ping and handshake-test without any reachable source.
     * Idempotent: existing cache entries keep their addedMs, and the user's picked
     * profile is never displaced by the seed.
     */
    suspend fun importSeed(context: Context): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val profiles = runCatching {
            appContext.assets.open("slipnet_seed.txt")
                .bufferedReader(Charsets.UTF_8).useLines { lines ->
                    val now = System.currentTimeMillis()
                    lines.mapNotNull { line ->
                        LINK.find(line)?.value?.let { SlipnetProfile.parse(it, "seed", now) }
                    }.toList()
                }
        }.getOrElse {
            AppLog.warn(LogCategory.SLIPNET, "SlipNet seed import failed: ${it.message}")
            emptyList()
        }
        if (profiles.isEmpty()) return@withContext 0
        val added = SlipnetStore.upsertProfiles(appContext, profiles)
        if (added > 0) {
            AppLog.info(LogCategory.SLIPNET, "SlipNet seed: +$added config(s) imported from bundled snapshot")
        }
        added
    }

    suspend fun syncAll(context: Context): SyncResult {
        importSeed(context)
        return sync(context, DEFAULT, quick = false)
    }

    /**
     * Bounded refresh of only the GitHub collectors — used as a one-shot fallback
     * on the very first connect, when the cache is empty. Raw GitHub is usually
     * reachable even where Telegram is filtered, so a fresh install can connect
     * without the user hunting for the Refresh button first.
     */
    suspend fun syncGitHub(context: Context): SyncResult {
        importSeed(context)
        return sync(context, DEFAULT.filter { it.kind == "github" }, quick = true)
    }

    /**
     * Telegram preview pages only — meant to run once the SlipNet (or Tor) tunnel
     * is up, because the sync rides its SOCKS port. On a line where t.me is filtered
     * this is the reliable way in: the fetch is tunneled, not blocked.
     */
    suspend fun syncTelegram(context: Context): SyncResult =
        sync(context, DEFAULT.filter { it.kind == "telegram" }, quick = true)

    /**
     * Fetches the given sources, extracts slipnet:// / slipnet-enc:// URIs and merges
     * them into the local cache. Never clears the cache: a fully offline run keeps
     * every previously seen config so connecting still works during an outage.
     *
     * Sources are fetched concurrently (bounded): Telegram previews on a filtered
     * line die on connect timeout, and running 14 of those sequentially would stall
     * the refresh — and the "Refresh now" button — for minutes.
     */
    private suspend fun sync(
        context: Context,
        sources: List<Source>,
        quick: Boolean,
    ): SyncResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val proxy = activeProxy()
        val httpClient = client(quick = quick && proxy == null)
        val gate = Semaphore(6)
        // Collected across sources and written once: a busy collector can carry
        // thousands of URIs, and rewriting the cache per source would stall IO.
        val collected = ArrayList<SlipnetProfile>(512)
        coroutineScope {
            val perSource = sources.map { source ->
                async {
                    gate.acquire()
                    try {
                        fetchUris(source, httpClient, proxy)
                    } finally {
                        gate.release()
                    }
                }
            }.map { it.await() }
            val seen = HashSet<String>()
            var failed = 0
            for ((source, result) in sources.zip(perSource)) {
                result.getOrNull()?.let { uris ->
                    uris.filter { seen.add(it) }.forEach { uri ->
                        SlipnetProfile.parse(uri, source.id, System.currentTimeMillis())
                            ?.let(collected::add)
                    }
                } ?: run {
                    failed++
                }
            }
            val added = SlipnetStore.upsertProfiles(appContext, collected)
            val settings = SlipnetStore.loadSettings(appContext)
            val at = System.currentTimeMillis()
            SlipnetStore.saveSettings(appContext, settings.copy(lastSyncMs = at))
            val total = SlipnetStore.loadProfiles(appContext).size
            AppLog.info(
                LogCategory.SLIPNET,
                "SlipNet sync: +$added new, $total total, $failed source(s) failed",
            )
            SyncResult(added = added, total = total, failedSources = failed, atMs = at)
        }
    }

    /** Fetches one source and returns its raw slipnet URIs; logs and returns null on failure. */
    private fun fetchUris(
        source: Source,
        httpClient: OkHttpClient,
        proxy: Proxy?,
    ): Result<List<String>> = runCatching {
        val candidates = listOf(source.url) + source.mirrors
        var body: String? = null
        var lastError: String? = null
        // Try the primary, then each mirror — the line decides which survive.
        for (url in candidates) {
            body = runCatching {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Aimobix/SlipnetSync")
                    .build()
                val call = if (proxy != null) httpClient.newBuilder().proxy(proxy).build().newCall(request)
                else httpClient.newCall(request)
                call.execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.string().orEmpty()
                }
            }.onFailure { lastError = it.message ?: it::class.java.simpleName }.getOrNull()
            if (body != null) {
                if (url != source.url) {
                    // Debug-grade signal for support logs: which mirror saved the day.
                    AppLog.info(LogCategory.SLIPNET, "${source.id}: via mirror ${url.substringBefore('?')}")
                }
                return@runCatching body
            }
        }
        error(lastError ?: "unreachable")
    }.mapCatching { body ->
        // Read-proxy mirrors (r.jina.ai) backslash-escape base64 punctuation in
        // markdown — strip \ so a config URI survives intact.
        LINK.findAll(body.replace("\\", "")).map { it.value }.toList()
    }.onFailure {
        AppLog.warn(LogCategory.SLIPNET, "SlipNet source ${source.id} failed (${source.mirrors.size} mirrors tried): ${it.message}")
    }
}
