package io.aimobix.vpn.engine.slipnet

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local-only SlipNet state: connection overrides (mirroring the CLI flags and the
 * SlipNet app's own settings) plus the cached profile list fetched from sources.
 * The cache is what keeps the method usable during an internet outage — sources
 * only ever refresh it, never empty it.
 */
internal object SlipnetStore {
    private const val PREFS = "aimobix_slipnet_v1"
    private const val PROFILES_FILE = "slipnet_profiles.json"

    /** Upper bound on cached profiles (newest win, selected profile always kept). */
    private const val MAX_PROFILES = 4000

    data class Settings(
        /** Profile id to connect with; blank = first supported profile (auto). */
        val selectedProfileId: String = "",
        /** `--dns HOST[:PORT]` override; blank = resolver list from the profile. */
        val dnsOverride: String = "",
        /** `--direct` — authoritative mode, connect straight to the server. */
        val directMode: Boolean = false,
        /** `--max-query-size` for DNSTT/NoizDNS; 0 = profile/default. */
        val maxQuerySize: Int = 0,
        /** `--resolver-mode`: "", "fast" or "reliable". */
        val resolverMode: String = "",
        /** `--spread-count` 1..5; 0 = CLI default (3). */
        val spreadCount: Int = 0,
        /** `--utls FINGERPRINT`; blank = random from the distribution. */
        val utls: String = "",
        /** Local SOCKS5 port; 0 = pick a free port at connect. */
        val localPort: Int = 0,
        /** TUN + hev tunnel MTU. SlipNet's own guidance is 512 for DNS tunnels. */
        val mtu: Int = 512,
        /** Daily [SlipnetUpdateWorker] refresh of the source list. */
        val autoUpdateSources: Boolean = true,
        val lastSyncMs: Long = 0,
    )

    fun loadSettings(context: Context): Settings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Settings(
            selectedProfileId = prefs.getString("selected", "").orEmpty(),
            dnsOverride = prefs.getString("dns", "").orEmpty().take(256),
            directMode = prefs.getBoolean("direct", false),
            maxQuerySize = prefs.getInt("mqs", 0).coerceIn(0, 65535),
            resolverMode = prefs.getString("resolver_mode", "").orEmpty()
                .takeIf { it in setOf("", "fast", "reliable") }.orEmpty(),
            spreadCount = prefs.getInt("spread", 0).coerceIn(0, 5),
            utls = prefs.getString("utls", "").orEmpty().take(128),
            localPort = prefs.getInt("port", 0).coerceIn(0, 65535),
            mtu = prefs.getInt("mtu", 512).coerceIn(128, 9000),
            autoUpdateSources = prefs.getBoolean("auto_update", true),
            lastSyncMs = prefs.getLong("last_sync", 0L),
        )
    }

    fun saveSettings(context: Context, settings: Settings) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("selected", settings.selectedProfileId)
            .putString("dns", settings.dnsOverride)
            .putBoolean("direct", settings.directMode)
            .putInt("mqs", settings.maxQuerySize)
            .putString("resolver_mode", settings.resolverMode)
            .putInt("spread", settings.spreadCount)
            .putString("utls", settings.utls)
            .putInt("port", settings.localPort)
            .putInt("mtu", settings.mtu)
            .putBoolean("auto_update", settings.autoUpdateSources)
            .putLong("last_sync", settings.lastSyncMs)
            .apply()
    }

    private fun profilesFile(context: Context): File =
        File(context.applicationContext.filesDir, PROFILES_FILE)

    fun loadProfiles(context: Context): List<SlipnetProfile> {
        val file = profilesFile(context)
        if (!file.isFile) return emptyList()
        return runCatching {
            val array = JSONArray(file.readText())
            buildList {
                for (i in 0 until array.length()) {
                    val o = array.optJSONObject(i) ?: continue
                    val uri = o.optString("uri")
                    if (uri.isBlank()) continue
                    add(
                        SlipnetProfile(
                            id = o.optString("id").ifBlank { SlipnetProfile.idOf(uri) },
                            uri = uri,
                            tunnelType = o.optString("type").ifBlank { SlipnetProfile.TYPE_ENC },
                            name = o.optString("name"),
                            domain = o.optString("domain"),
                            port = o.optInt("port"),
                            cc = o.optString("cc"),
                            source = o.optString("source"),
                            addedMs = o.optLong("added"),
                            lastSeenMs = o.optLong("seen"),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveProfiles(context: Context, profiles: List<SlipnetProfile>) {
        val array = JSONArray()
        profiles.forEach { p ->
            array.put(
                JSONObject()
                    .put("id", p.id).put("uri", p.uri).put("type", p.tunnelType)
                    .put("name", p.name).put("domain", p.domain).put("port", p.port)
                    .put("cc", p.cc).put("source", p.source)
                    .put("added", p.addedMs).put("seen", p.lastSeenMs),
            )
        }
        runCatching {
            profilesFile(context).writeText(array.toString())
        }
    }

    /**
     * Merges a sync batch into the cache. Existing entries keep their id/addedMs,
     * refresh lastSeenMs and source; the cache is never emptied by a failed or
     * partial fetch so an offline device keeps its configs.
     *
     * @return number of newly added profiles.
     */
    fun upsertProfiles(context: Context, incoming: List<SlipnetProfile>): Int {
        if (incoming.isEmpty()) return 0
        val existing = loadProfiles(context).associateBy { it.id }.toMutableMap()
        var added = 0
        incoming.forEach { fresh ->
            val old = existing[fresh.id]
            if (old == null) {
                existing[fresh.id] = fresh
                added++
            } else {
                existing[fresh.id] = fresh.copy(addedMs = old.addedMs)
            }
        }
        // Busy collectors can publish thousands of URIs; keeping the newest slice
        // bounds the cache file while always retaining the user's picked profile.
        val selectedId = loadSettings(context).selectedProfileId
        val ordered = existing.values.sortedByDescending { it.lastSeenMs }
        val kept = if (ordered.size <= MAX_PROFILES) {
            ordered
        } else {
            ordered.take(MAX_PROFILES).toMutableList().also { list ->
                ordered.firstOrNull { it.id == selectedId && list.none { keptItem -> keptItem.id == selectedId } }
                    ?.let { list.add(it) }
            }
        }
        saveProfiles(context, kept)
        return added
    }

    /**
     * The URI to hand the CLI: explicit selection, else the first profile that works
     * without secrets. Plain configs are preferred over encrypted ones because a
     * keyless build cannot decrypt slipnet-enc:// links at all.
     */
    fun selectedUri(context: Context, settings: Settings = loadSettings(context)): String? {
        val profiles = loadProfiles(context)
        if (profiles.isEmpty()) return null
        settings.selectedProfileId.takeIf { id -> profiles.any { it.id == id } }
            ?.let { id -> return profiles.first { it.id == id }.uri }
        return profiles.firstOrNull { it.isSupportedByCli && !it.isEncrypted }?.uri
            ?: profiles.firstOrNull { it.isSupportedByCli }?.uri
            ?: profiles.first().uri
    }
}
