package io.aimobix.vpn.data

import android.os.SystemClock
import io.aimobix.vpn.model.IpInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fast parallel HTTPS public-IP resolver.
 * Races multiple independent endpoints concurrently (inspired by `myip` & `GetMyIPLocation`)
 * and returns the first valid, globally routable IP immediately (cancelling slower stragglers)
 * instead of stalling 6–24 seconds on a blocked sequential provider.
 */
class PublicIpService {

    private val client = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .callTimeout(4500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun fetchCurrentIp(): IpInfo = withContext(Dispatchers.IO) {
        val providers: List<Pair<String, () -> IpInfo>> = listOf(
            "cf-ip" to ::fetchFromCloudflareIpTrace,
            "cf-host" to ::fetchFromCloudflareHostTrace,
            "ip-sb" to ::fetchFromIpSb,
            "ipwho" to ::fetchFromIpWhoIs,
            "ipify64" to ::fetchFromIpify,
        )

        var lastError: String? = null
        supervisorScope {
            val jobs = providers.map { (name, fn) ->
                async(Dispatchers.IO) {
                    name to runCatching { fn() }
                }
            }
            val remaining = jobs.toMutableList()
            while (remaining.isNotEmpty()) {
                val (completedJob, outcome) = select {
                    remaining.forEach { d ->
                        d.onAwait { res -> d to res }
                    }
                }
                remaining.remove(completedJob)
                val (_, result) = outcome
                result.onSuccess { info ->
                    if (isPublicIpString(info.ip)) {
                        remaining.forEach { it.cancel() }
                        return@supervisorScope info
                    }
                }.onFailure { t ->
                    lastError = t.message ?: t.javaClass.simpleName
                }
            }
            IpInfo(
                updatedAtEpochMs = System.currentTimeMillis(),
                errorMessage = lastError ?: "Unable to resolve IP",
            )
        }
    }

    private fun fetchFromCloudflareIpTrace(): IpInfo = parseCloudflareTrace("https://1.1.1.1/cdn-cgi/trace")

    private fun fetchFromCloudflareHostTrace(): IpInfo = parseCloudflareTrace("https://one.one.one.one/cdn-cgi/trace")

    private fun parseCloudflareTrace(url: String): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString(url)
        val latency = SystemClock.elapsedRealtime() - start
        val map = body.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()
        val code = map["loc"].orEmpty().uppercase(Locale.US)
        val country = if (code.length == 2) {
            runCatching { Locale("", code).getDisplayCountry(Locale.ENGLISH) }.getOrNull().orEmpty().ifBlank { code }
        } else code
        return IpInfo(
            ip = map["ip"].orEmpty(),
            countryCode = code,
            countryName = country,
            latencyMs = latency,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun fetchFromIpSb(): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString("https://api.ip.sb/geoip")
        val latency = SystemClock.elapsedRealtime() - start
        val json = JSONObject(body)
        return IpInfo(
            ip = json.optString("ip"),
            countryCode = json.optString("country_code"),
            countryName = json.optString("country"),
            city = json.optString("city"),
            latencyMs = latency,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun fetchFromIpWhoIs(): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString("https://ipwho.is/")
        val latency = SystemClock.elapsedRealtime() - start
        val json = JSONObject(body)
        if (!json.optBoolean("success", true)) {
            error("ipwho.is returned failure")
        }
        return IpInfo(
            ip = json.optString("ip"),
            countryCode = json.optString("country_code"),
            countryName = json.optString("country"),
            city = json.optString("city"),
            latencyMs = latency,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun fetchFromIpify(): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString("https://api64.ipify.org?format=json")
        val latency = SystemClock.elapsedRealtime() - start
        val json = JSONObject(body)
        return IpInfo(
            ip = json.optString("ip"),
            latencyMs = latency,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun getString(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Aimobix/1.0.0")
            .header("Cache-Control", "no-cache")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("HTTP ${response.code}")
            }
            val src = response.body?.byteStream() ?: return ""
            val buf = ByteArray(MAX_BODY_BYTES)
            var total = 0
            while (total < MAX_BODY_BYTES) {
                val r = src.read(buf, total, MAX_BODY_BYTES - total)
                if (r <= 0) break
                total += r
            }
            return String(buf, 0, total, Charsets.UTF_8)
        }
    }

    private fun isPublicIpString(raw: String): Boolean {
        val s = raw.trim()
        if (s.isEmpty() || s.length > 64) return false
        return runCatching {
            val addr = InetAddress.getByName(s)
            !addr.isAnyLocalAddress &&
                !addr.isLoopbackAddress &&
                !addr.isLinkLocalAddress &&
                !addr.isSiteLocalAddress &&
                !addr.isMulticastAddress
        }.getOrDefault(false)
    }

    private companion object {
        const val MAX_BODY_BYTES = 8_192
    }
}
