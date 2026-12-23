package io.aimobix.vpn.engine.slipnet

import android.content.Context
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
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

    data class Source(val id: String, val name: String, val kind: String, val url: String)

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
            "gh-shen", "SHΞN Text-Config", "github",
            "https://raw.githubusercontent.com/shervinofpersia/SlipNet/main/%E2%98%ACSH%CE%9EN%E2%84%A2.txt",
        ),
        // ---- Telegram public previews: official channel first, then the config
        // channels SlipNet's own announcement recommends ----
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
    )

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** When SlipNet is up, route the sync through its own tunnel (app UID is excluded from the TUN). */
    private fun activeProxy(): Proxy? {
        val engine = runCatching { MethodRegistry.engineFor(SlipnetEngine.ID) }.getOrNull() as? SlipnetEngine
            ?: return null
        val port = engine.activeSocksPort
        return if (engine.isRunning() && port in 1..65535) {
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
        } else {
            null
        }
    }

    /**
     * Fetches every source, extracts slipnet:// / slipnet-enc:// URIs and merges
     * them into the local cache. Never clears the cache: a fully offline run keeps
     * every previously seen config so connecting still works during an outage.
     */
    suspend fun syncAll(context: Context): SyncResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val httpClient = client()
        val proxy = activeProxy()
        var failed = 0
        // Collected across sources and written once: a busy collector can carry
        // thousands of URIs, and rewriting the cache per source would stall IO.
        val collected = ArrayList<SlipnetProfile>(512)
        val seen = HashSet<String>()
        for (source in DEFAULT) {
            val uris = runCatching {
                val request = Request.Builder()
                    .url(source.url)
                    .header("User-Agent", "Aimobix/SlipnetSync")
                    .build()
                val call = if (proxy != null) httpClient.newBuilder().proxy(proxy).build().newCall(request)
                else httpClient.newCall(request)
                call.execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.string().orEmpty()
                }
            }.mapCatching { body ->
                LINK.findAll(body).map { it.value }.filter { seen.add(it) }.toList()
            }.getOrElse {
                failed++
                AppLog.warn(LogCategory.SLIPNET, "SlipNet source ${source.id} failed: ${it.message}")
                emptyList()
            }
            if (uris.isNotEmpty()) {
                val now = System.currentTimeMillis()
                uris.mapNotNullTo(collected) { SlipnetProfile.parse(it, source.id, now) }
            }
        }
        val added = SlipnetStore.upsertProfiles(appContext, collected)
        val settings = SlipnetStore.loadSettings(appContext)
        val at = System.currentTimeMillis()
        SlipnetStore.saveSettings(appContext, settings.copy(lastSyncMs = at))
        val total = SlipnetStore.loadProfiles(appContext).size
        AppLog.info(LogCategory.SLIPNET, "SlipNet sync: +$added new, $total total, $failed source(s) failed")
        SyncResult(added = added, total = total, failedSources = failed, atMs = at)
    }
}
