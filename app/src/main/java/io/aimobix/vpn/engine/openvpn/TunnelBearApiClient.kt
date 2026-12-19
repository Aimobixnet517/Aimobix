package io.aimobix.vpn.engine.openvpn

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Network layer for the TunnelBear method:
 *  - [isSiteReachable]  pre-login reachability check (filtered-site reminder)
 *  - [verifyCredentials] optional credential validation against TunnelBear's web login API
 *    (kept for account diagnostics; the connect path uses OpenVPN auth directly to avoid delay)
 *  - [downloadConfigs]   official OpenVPN config bundle fetch + parse
 *
 * All calls are suspend functions on IO; nothing here touches the TUN.
 */
object TunnelBearApiClient {

    const val LOGIN_URL = "https://www.tunnelbear.com/core/api/login"
    const val SITE_URL = "https://www.tunnelbear.com/"
    const val CONFIGS_URL = "https://s3.amazonaws.com/tunnelbear/linux/openvpn.zip"

    /** Realistic browser UA — TunnelBear sits behind Cloudflare which challenges empty UAs. */
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Aimobix) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val SUCCESS_USER_OBJECT = Regex("\"user\"\\s*:\\s*\\{")

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    enum class Reachability { REACHABLE, BLOCKED }

    enum class CredentialResult {
        /** Credentials accepted by TunnelBear. */
        VALID,

        /** Explicit rejection (wrong email/password). */
        INVALID,

        /** Account needs a one-time code (2FA) — in-app check cannot complete it. */
        TWO_FACTOR,

        /** Network/Cloudflare/unknown outcome — neither accepted nor rejected. */
        UNKNOWN,
    }

    /**
     * Checks whether the TunnelBear website answers at all. A filtered site
     * fails the TCP/TLS handshake or times out → [Reachability.BLOCKED].
     * A response of any HTTP status (including a Cloudflare challenge) means
     * the site is reachable from the current network.
     */
    suspend fun isSiteReachable(): Reachability = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(SITE_URL)
            .header("User-Agent", BROWSER_UA)
            .get()
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful || response.code in 400..599) Reachability.REACHABLE
                else Reachability.BLOCKED
            }
        } catch (_: IOException) {
            Reachability.BLOCKED
        } catch (_: Exception) {
            Reachability.BLOCKED
        }
    }

    /**
     * Validates email/password against TunnelBear's web login endpoint.
     * HTTP 200 is returned for both outcomes, so the body decides:
     *   - contains `"user":`      → VALID (full user details returned)
     *   - contains "Access denied"→ INVALID
     *   - mentions a one-time/2FA code → TWO_FACTOR
     *   - anything else            → UNKNOWN (never treated as valid)
     */
    suspend fun verifyCredentials(email: String, password: String): CredentialResult =
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("username", email.trim())
                .add("password", password)
                .add("withUserDetails", "true")
                .add("v", "web-1.0")
                .build()
            val request = Request.Builder()
                .url(LOGIN_URL)
                .header("User-Agent", BROWSER_UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Origin", "https://www.tunnelbear.com")
                .header("Referer", "https://www.tunnelbear.com/login")
                .post(body)
                .build()
            val responseText = try {
                client.newCall(request).execute().use { response ->
                    response.body?.string().orEmpty()
                }
            } catch (_: Exception) {
                return@withContext CredentialResult.UNKNOWN
            }
            classifyLoginResponse(responseText)
        }

    /** Pure response classifier — unit-tested without any network. */
    fun classifyLoginResponse(responseText: String): CredentialResult {
        if (responseText.isBlank()) return CredentialResult.UNKNOWN
        val lower = responseText.lowercase()
        if (lower.contains("access denied") || lower.contains("invalid password") ||
            lower.contains("incorrect password") || lower.contains("wrong password")
        ) {
            return CredentialResult.INVALID
        }
        if (lower.contains("one-time") || lower.contains("one time") ||
            lower.contains("2fa") || lower.contains("two-factor") ||
            lower.contains("two factor") || lower.contains("twofactor") ||
            lower.contains("verification code")
        ) {
            return CredentialResult.TWO_FACTOR
        }
        // Success payload carries an actual user object: {"user":{...}, ...}; a
        // string field named user in an error/challenge body is not sufficient.
        if (SUCCESS_USER_OBJECT.containsMatchIn(responseText)) return CredentialResult.VALID
        return CredentialResult.UNKNOWN
    }

    /**
     * Downloads the official config bundle and parses it into self-contained
     * profiles. Throws [IOException] on network/zip failures.
     */
    suspend fun downloadConfigs(): List<TunnelBearProfile> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(CONFIGS_URL)
            .header("User-Agent", BROWSER_UA)
            .get()
            .build()
        val bytes = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Config download HTTP ${response.code}")
            response.body?.bytes() ?: throw IOException("Empty config bundle")
        }
        val entries = readZip(bytes)
        val profiles = TunnelBearProfileParser.completeLocationList(
            TunnelBearProfileParser.parseZipEntries(entries),
        )
        if (profiles.isEmpty()) throw IOException("No .ovpn profiles found in bundle")
        profiles
    }

    /** Reads a zip archive into an archive-path → text-content map; paths stay intact for junk filtering. */
    fun readZip(bytes: ByteArray): Map<String, String> {
        val out = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                // Preserve archive paths until profile parsing has a chance to reject
                // AppleDouble/__MACOSX entries. Flattening here can let a resource-fork
                // copy named CACertificate.crt overwrite the real CA PEM and trigger
                // OpenVPN CERT_VERIFY_FAIL for otherwise valid profiles.
                val name = entry.name.replace('\\', '/')
                val data = zip.readBytes()
                // Only text companions are needed; cap size to avoid pathological entries.
                if (data.size <= 512 * 1024) {
                    out[name] = data.toString(Charsets.UTF_8)
                }
                zip.closeEntry()
            }
        }
        return out
    }
}
