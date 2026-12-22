package io.aimobix.vpn.engine.tor

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Offline-first bridge catalog, refreshed in the background once Tor is connected. */
internal object TorBridgeCatalog {
    private const val ASSET = "tor/builtin-bridges.json"
    private const val SNAPSHOT = "tor/snapshot-bridges.json"
    private const val CACHE = "tor-bridge-catalog.json"
    private const val MAX_BYTES = 512 * 1024
    private val updateMutex = Mutex()
    // These endpoints publish public defaults, not private/requested bridges.
    private val sources = listOf(
        "https://bridges.torproject.org/moat/circumvention/builtin",
        "https://tns1.bypasscensorship.org/moat/circumvention/builtin",
        "https://raw.githubusercontent.com/guardianproject/orbot-android/master/app/src/main/assets/builtin-bridges.json",
    )
    // Community-maintained lists are untrusted input, validated as bridge lines below.
    // These are not Tor Project sources and are never evidence of a working circuit.
    private val communitySources = listOf(
        "https://raw.githubusercontent.com/center2055/OnionHop-Bridges-Collector/main/bridge/obfs4_tested.txt",
        "https://raw.githubusercontent.com/center2055/OnionHop-Bridges-Collector/main/bridge/webtunnel_tested.txt",
        "https://raw.githubusercontent.com/scriptzteam/Tor-Bridges-Collector-v2/main/bridges/obfs4_tested.txt",
        "https://raw.githubusercontent.com/scriptzteam/Tor-Bridges-Collector-v2/main/bridges/webtunnel_tested.txt",
    )
    // Moat settings can include individually distributed WebTunnel bridges.
    // These are explicit user-triggered direct requests, not an anonymous Moat tunnel.
    private val settingsSources = listOf(
        "https://bridges.torproject.org/moat/circumvention/settings",
        "https://tns1.bypasscensorship.org/moat/circumvention/settings",
    )
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    data class Catalog(val byTransport: Map<String, List<TorBridgeLines.Bridge>>, val source: String)
    data class RefreshResult(val catalog: Catalog, val updatedSources: Int, val changed: Boolean = false)

    suspend fun load(context: Context): Catalog = withContext(Dispatchers.IO) {
        loadLocal(context.applicationContext)
    }

    /**
     * Keep last good data if all downloads fail. With a running Tor the requests go through its
     * SOCKS listener. A null port means a direct request, only made when the user asks to find
     * bridges before connecting.
     */
    suspend fun refresh(context: Context, torSocksPort: Int?): RefreshResult = withContext(Dispatchers.IO) {
        updateMutex.withLock {
            val app = context.applicationContext
            val current = loadLocal(app)
            val fresh = linkedMapOf<String, MutableList<TorBridgeLines.Bridge>>()
            var success = 0
            // A blocked source must not delay every other source by its full timeout.
            val requests = sources.map { it to "builtin" } + settingsSources.map { it to "settings" } + communitySources.map { it to "community" }
            val http = if (torSocksPort == null) client else client.newBuilder()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", torSocksPort)))
                .callTimeout(45, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).connectTimeout(30, TimeUnit.SECONDS)
                .build()
            val responses = coroutineScope {
                requests.map { (source, kind) ->
                    async {
                        try {
                            val body = download(http, source, settingsRequest = kind == "settings")
                            when (kind) { "settings" -> parseSettings(body); "community" -> parseCommunity(body); else -> parse(body) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) { emptyMap() }
                    }
                }.awaitAll()
            }
            for (parsed in responses) {
                coroutineContext.ensureActive()
                if (parsed.isNotEmpty()) {
                    success++
                    for ((key, bridges) in parsed) fresh.getOrPut(key) { mutableListOf() }.addAll(bridges)
                }
            }
            if (success == 0) return@withLock RefreshResult(current, 0)
            val merged = current.byTransport.toMutableMap()
            for ((key, bridges) in fresh) {
                // A partial outage must not erase previously saved bridges.
                merged[key] = (bridges + current.byTransport[key].orEmpty()).distinctBy { it.torrc }.take(400)
            }
            val changed = merged.keys.any { key ->
                merged[key].orEmpty().map { it.torrc }.toSet() != current.byTransport[key].orEmpty().map { it.torrc }.toSet()
            }
            val json = JSONObject()
            for ((key, bridges) in merged) {
                val list = org.json.JSONArray()
                bridges.forEach { list.put(it.torrc.removePrefix("Bridge ")) }
                json.put(key, list)
            }
            val target = File(app.filesDir, CACHE)
            val tmp = File(app.filesDir, "$CACHE.tmp")
            val serialized = json.toString()
            check(serialized.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "Bridge catalog too large" }
            tmp.writeText(serialized, Charsets.UTF_8)
            check(tmp.renameTo(target)) { "Could not save bridge catalog" }
            RefreshResult(Catalog(merged, "Tor Project / community"), success, changed)
        }
    }

    /** When the saved list was last downloaded, or null if only the bundled one exists. */
    fun updatedAt(context: Context): Long? = File(context.filesDir, CACHE).lastModified().takeIf { it > 0 }

    private fun loadLocal(context: Context): Catalog {
        fun asset(name: String) = context.assets.open(name).bufferedReader(Charsets.UTF_8).use { parse(it.readText()) }
        val bundled = asset(ASSET)
        val snapshot = runCatching { asset(SNAPSHOT) }.getOrDefault(emptyMap())
        val cached = File(context.filesDir, CACHE)
        val update = runCatching {
            if (!cached.isFile || cached.length() > MAX_BYTES) emptyMap()
            else parse(cached.readText(Charsets.UTF_8))
        }.getOrDefault(emptyMap())
        // Downloaded first, then the list shipped with this build, then the Tor defaults.
        val merged = (update.keys + snapshot.keys + bundled.keys).associateWith { key ->
            (update[key].orEmpty() + snapshot[key].orEmpty() + bundled[key].orEmpty()).distinctBy { it.torrc }.take(400)
        }
        return Catalog(merged, if (update.isEmpty()) "bundled" else "updated")
    }

    private suspend fun download(http: OkHttpClient, url: String, settingsRequest: Boolean = false): String = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (settingsRequest) {
            val json = """{"transports":["obfs4","snowflake","webtunnel","meek_lite","dnstt"]}"""
            builder.post(json.toRequestBody("application/vnd.api+json".toMediaType()))
        }
        val request = builder.build()
        val call = http.newCall(request)
        // Cancellation must abort the socket rather than waiting for all source timeouts.
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use {
                        check(it.isSuccessful) { "Bridge source HTTP ${it.code}" }
                        val body = it.body ?: error("Empty bridge source")
                        check(body.contentLength() <= MAX_BYTES) { "Bridge source too large" }
                        val out = ByteArrayOutputStream()
                        body.byteStream().use { input ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                check(out.size() + read <= MAX_BYTES) { "Bridge source too large" }
                                out.write(buffer, 0, read)
                            }
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                    if (continuation.isActive) continuation.resume(text)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }
        })
    }

    internal fun parseCommunity(data: String): Map<String, List<TorBridgeLines.Bridge>> {
        require(data.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val output = linkedMapOf<String, MutableList<TorBridgeLines.Bridge>>()
        // Validate lines independently: one malformed entry cannot poison a source.
        data.lineSequence().take(5000).forEach { line ->
            val parsed = runCatching { TorBridgeLines.parse(line) }.getOrDefault(emptyList())
            val bridge = parsed.singleOrNull() ?: return@forEach
            if (TorBridgeReachability.publicEndpoint(bridge) == null) return@forEach
            val key = when (bridge.transport) { "obfs4" -> "obfs4"; "webtunnel" -> "webtunnel"; else -> return@forEach }
            val list = output.getOrPut(key) { mutableListOf() }
            if (list.size < 400 && list.none { it.torrc == bridge.torrc }) list.add(bridge)
        }
        return output
    }

    private fun parseSettings(data: String): Map<String, List<TorBridgeLines.Bridge>> {
        require(data.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val settings = JSONObject(data).optJSONArray("settings") ?: return emptyMap()
        val output = linkedMapOf<String, MutableList<TorBridgeLines.Bridge>>()
        val types = mapOf("obfs4" to "obfs4", "snowflake" to "snowflake", "meek_lite" to "meek", "webtunnel" to "webtunnel", "dnstt" to "dnstt")
        for (i in 0 until minOf(settings.length(), 100)) {
            val item = settings.optJSONObject(i)?.optJSONObject("bridges") ?: continue
            val transport = item.optString("type")
            val key = types[transport] ?: continue
            val lines = item.optJSONArray("bridge_strings") ?: continue
            for (j in 0 until minOf(lines.length(), 100)) {
                val parsed = runCatching { TorBridgeLines.parse(lines.optString(j).orEmpty()) }.getOrDefault(emptyList())
                if (parsed.size == 1 && parsed[0].transport == transport) {
                    output.getOrPut(key) { mutableListOf() }.add(parsed[0])
                }
            }
        }
        return output.mapValues { (_, lines) -> lines.distinctBy { it.torrc }.take(100) }
    }

    private fun parse(data: String): Map<String, List<TorBridgeLines.Bridge>> {
        require(data.toByteArray(Charsets.UTF_8).size <= MAX_BYTES)
        val json = JSONObject(data)
        val result = linkedMapOf<String, List<TorBridgeLines.Bridge>>()
        for ((key, transport) in mapOf("obfs4" to "obfs4", "snowflake" to "snowflake", "meek" to "meek_lite", "webtunnel" to "webtunnel", "dnstt" to "dnstt")) {
            val entries = json.optJSONArray(key) ?: continue
            val valid = mutableListOf<TorBridgeLines.Bridge>()
            for (i in 0 until minOf(entries.length(), 400)) {
                val line = entries.optString(i).orEmpty()
                val parsed = runCatching { TorBridgeLines.parse(line) }.getOrDefault(emptyList())
                if (parsed.size == 1 && parsed[0].transport == transport) valid.add(parsed[0])
            }
            if (valid.isNotEmpty()) result[key] = valid.distinctBy { it.torrc }
        }
        return result
    }
}
