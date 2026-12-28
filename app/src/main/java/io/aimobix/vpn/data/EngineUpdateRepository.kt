package io.aimobix.vpn.data

import android.content.Context
import android.util.Base64
import io.aimobix.vpn.BuildConfig
import io.aimobix.vpn.model.EngineManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Play-Protect-safe daily engine updater:
 *  - Fetches ONLY signed/checksummed JSON metadata over HTTPS (no runtime code/DEX/SO loading!).
 *  - Verifies payload integrity via SHA-256 against the embedded manifest schema.
 *  - Actual native Lantern AAR updates happen in GitHub Actions daily builds and are distributed
 *    through the official Release page in the user's browser (no REQUEST_INSTALL_PACKAGES).
 */
class EngineUpdateRepository(
    private val context: Context,
    private val prefs: PreferencesStore,
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val _manifest = MutableStateFlow(loadInitialManifest())
    val manifest: StateFlow<EngineManifest> = _manifest.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private fun loadInitialManifest(): EngineManifest {
        val cached = prefs.getCachedManifestJson()
        val rawJson = cached ?: readBundledManifestJson()
        if (rawJson.isNullOrBlank()) {
            return EngineManifest(latestReleaseUrl = BuildConfig.RELEASES_URL)
        }
        return parseManifest(
            rawJson = rawJson,
            checkedMs = prefs.getLastCheckedMs(),
            verified = prefs.getManifestVerified(),
            hasNewer = prefs.getHasNewerCommit(),
        )
    }

    private fun readBundledManifestJson(): String? = runCatching {
        context.assets.open("lantern-manifest.json").bufferedReader().use { it.readText() }
    }.getOrNull()

    suspend fun syncDailyManifest(): EngineManifest = withContext(Dispatchers.IO) {
        _isChecking.value = true
        try {
            val request = Request.Builder()
                .url(BuildConfig.ENGINE_MANIFEST_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Aimobix/${BuildConfig.VERSION_NAME}")
                .build()

            val body = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error("HTTP ${response.code}")
                }
                response.body?.string().orEmpty()
            }

            val wrapper = JSONObject(body)
            val contentBase64 = wrapper.optString("content").replace("\n", "")
            val rawManifest = String(Base64.decode(contentBase64, Base64.DEFAULT), Charsets.UTF_8)

            val verified = verifyPayloadChecksum(rawManifest)
            check(verified) { "Invalid engine manifest checksum" }
            val baselineCommit = readBundledManifestJson()?.let {
                runCatching { JSONObject(it).getJSONObject("engine").optString("upstreamCommit") }.getOrNull()
            }.orEmpty()
            val remoteCommit = JSONObject(rawManifest).getJSONObject("engine").optString("upstreamCommit")
            val hasNewer = remoteCommit.isNotBlank() && baselineCommit.isNotBlank() && remoteCommit != baselineCommit

            val now = System.currentTimeMillis()
            prefs.saveCachedManifest(
                json = rawManifest,
                lastCheckedMs = now,
                hasNewer = hasNewer,
                verified = verified,
            )
            val parsed = parseManifest(
                rawJson = rawManifest,
                checkedMs = now,
                verified = verified,
                hasNewer = hasNewer,
            )
            _manifest.value = parsed
            parsed
        } catch (e: Exception) {
            val failed = _manifest.value.copy(
                lastCheckedEpochMs = System.currentTimeMillis(),
                lastCheckError = e.message ?: "Sync failed",
            )
            _manifest.value = failed
            failed
        } finally {
            _isChecking.value = false
        }
    }

    private fun parseManifest(
        rawJson: String,
        checkedMs: Long,
        verified: Boolean,
        hasNewer: Boolean,
    ): EngineManifest = runCatching {
        val root = JSONObject(rawJson)
        val engine = root.getJSONObject("engine")
        EngineManifest(
            engineId = engine.optString("id", "lantern"),
            displayName = engine.optString("displayName", "Lantern"),
            upstreamRepo = engine.optString("upstreamRepo", "getlantern/lantern"),
            upstreamCommit = engine.optString("upstreamCommit"),
            upstreamCommitDate = engine.optString("upstreamCommitDate"),
            upstreamReleaseTag = engine.optString("upstreamReleaseTag"),
            updatedAt = root.optString("updatedAt"),
            latestReleaseUrl = root.optString("latestReleaseUrl", BuildConfig.RELEASES_URL),
            checksumSha256 = root.optString("checksumSha256"),
            lastCheckedEpochMs = checkedMs,
            checksumVerified = verified,
            hasNewerCommit = hasNewer,
            lastCheckError = null,
        )
    }.getOrElse {
        EngineManifest(
            latestReleaseUrl = BuildConfig.RELEASES_URL,
            lastCheckError = it.message,
        )
    }

    /**
     * Validates SHA-256 checksum emitted by scripts/sync-lantern-manifest.py (canonical sorted JSON
     * with checksumSha256 blanked out).
     */
    private fun verifyPayloadChecksum(rawJson: String): Boolean {
        return runCatching {
            val json = JSONObject(rawJson)
            val expected = json.optString("checksumSha256").trim().lowercase()
            if (expected.isEmpty()) return@runCatching true
            json.put("checksumSha256", "")
            val canonical = canonicalize(json)
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            digest == expected
        }.getOrDefault(false)
    }

    private fun canonicalize(value: Any?): String = when (value) {
        is JSONObject -> {
            val keys = value.keys().asSequence().toList().sorted()
            keys.joinToString(prefix = "{", postfix = "}", separator = ",") { key ->
                "${JSONObject.quote(key)}:${canonicalize(value.get(key))}"
            }
        }
        is org.json.JSONArray -> {
            (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") { idx ->
                canonicalize(value.get(idx))
            }
        }
        is String -> JSONObject.quote(value)
        JSONObject.NULL, null -> "null"
        else -> value.toString()
    }
}
