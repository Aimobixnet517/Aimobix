package io.aimobix.vpn.data

import android.os.SystemClock
import io.aimobix.vpn.model.IpInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * HTTPS-only public IP resolver with multi-endpoint fallback so IP updates stay fast
 * immediately before and after the VPN tunnel comes up or tears down.
 */
class PublicIpService {

    private val client = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun fetchCurrentIp(): IpInfo = withContext(Dispatchers.IO) {
        val providers = listOf(
            ::fetchFromIpApi,
            ::fetchFromIpWhoIs,
            ::fetchFromCloudflareTrace,
            ::fetchFromIpify,
        )

        var lastError: String? = null
        for (provider in providers) {
            try {
                val result = provider()
                if (result.ip.isNotBlank()) {
                    return@withContext result
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
            }
        }

        IpInfo(
            updatedAtEpochMs = System.currentTimeMillis(),
            errorMessage = lastError ?: "Unable to resolve IP",
        )
    }

    private fun fetchFromIpApi(): IpInfo {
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

    private fun fetchFromCloudflareTrace(): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString("https://1.1.1.1/cdn-cgi/trace")
        val latency = SystemClock.elapsedRealtime() - start
        val map = body.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
            }
            .toMap()
        return IpInfo(
            ip = map["ip"].orEmpty(),
            countryCode = map["loc"].orEmpty(),
            countryName = map["loc"].orEmpty(),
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
            return response.body?.string().orEmpty()
        }
    }
}
