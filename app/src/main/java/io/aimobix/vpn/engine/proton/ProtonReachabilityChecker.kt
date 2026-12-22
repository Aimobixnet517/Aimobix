package io.aimobix.vpn.engine.proton

import android.os.SystemClock
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Real pre-flight reachability & tunnel data-flow verifier for Proton VPN access.
 * Checks whether the user's current network (direct OR via an active in-app VPN method)
 * can actually reach `account.protonvpn.com` or `account.proton.me` and pass live data.
 */
object ProtonReachabilityChecker {

    private val CANDIDATE_URLS = listOf(
        "https://account.proton.me/login",
        "https://account.protonvpn.com/login",
    )

    private val DATA_PROBE_URLS = listOf(
        "https://cp.cloudflare.com/generate_204",
        "https://www.gstatic.com/generate_204",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .followRedirects(true)
        .retryOnConnectionFailure(false)
        .build()

    data class ReachabilityResult(
        val reachable: Boolean,
        val matchedUrl: String = "",
        val httpCode: Int = 0,
        val latencyMs: Long = 0L,
        val error: String = "",
    )

    /** Tests real HTTPS reachability to Proton's login page (tries `.com` then `.me`). */
    suspend fun checkProtonAccess(): ReachabilityResult = withContext(Dispatchers.IO) {
        var lastError = "Unreachable"
        for (url in CANDIDATE_URLS) {
            val t0 = SystemClock.elapsedRealtime()
            val attempt = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml")
                    .header("Cache-Control", "no-cache")
                    .build()
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    val len = resp.body?.source()?.let { src ->
                        src.request(2048)
                        src.buffer.size
                    } ?: 0L
                    val ms = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    // Consider reachable if TLS + HTTP answered cleanly (200..399) with non-empty payload
                    if (code in 200..399 && len > 0L) {
                        ReachabilityResult(
                            reachable = true,
                            matchedUrl = url,
                            httpCode = code,
                            latencyMs = ms,
                        )
                    } else {
                        lastError = "HTTP $code (${len}B) on $url"
                        null
                    }
                }
            }.getOrElse { t ->
                lastError = "${t::class.java.simpleName}: ${t.message.orEmpty().take(90)}"
                null
            }
            if (attempt != null) {
                AppLog.info(LogCategory.PROTON, "Proton reachability OK: ${attempt.matchedUrl} (${attempt.httpCode}, ${attempt.latencyMs}ms)")
                return@withContext attempt
            }
        }
        AppLog.warn(LogCategory.PROTON, "Proton unreachable: $lastError")
        ReachabilityResult(reachable = false, error = lastError)
    }

    /** Verifies that real data is flowing through the active connection (204 probe). */
    suspend fun checkDataFlowMs(): Long = withContext(Dispatchers.IO) {
        for (url in DATA_PROBE_URLS) {
            val t0 = SystemClock.elapsedRealtime()
            val ok = runCatching {
                val req = Request.Builder()
                    .url(url)
                    .head()
                    .header("Cache-Control", "no-cache")
                    .build()
                client.newCall(req).execute().use { resp -> resp.code in 200..399 }
            }.getOrDefault(false)
            if (ok) return@withContext (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
        }
        -1L
    }
}
