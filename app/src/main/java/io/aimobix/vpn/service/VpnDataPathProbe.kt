package io.aimobix.vpn.service

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Result of a fresh end-to-end HTTPS request (not just a TCP socket check). */
data class VpnDataPathProbeResult(
    val isHealthy: Boolean,
    val latencyMs: Long = -1L,
    val endpoint: String = "",
    val detail: String = "",
    val attempts: Int = 0,
)

/**
 * Fresh HTTPS canaries shared by connect-time validation and live tunnel health checks.
 *
 * Every call uses a new connection and sends `Connection: close`; this prevents a pooled
 * socket opened before a VpnService route change from making a broken tunnel look healthy.
 * A 2xx response proves DNS, TLS, and HTTP data all completed through the app's current
 * network route. Raw socket connects and WireGuard/OpenVPN handshake events are not enough.
 */
object VpnDataPathProbe {

    private const val MAX_CALL_TIMEOUT_MS = 3_500L
    private const val RETRY_DELAY_MS = 250L
    private const val MIN_VERIFY_BUDGET_MS = 14_000L

    // Put Google first: the attached device log shows Google returns HTTP 204 through
    // Proton on this carrier while Cloudflare times out. The old order spent the entire
    // 7s verification budget on gstatic + Cloudflare without reaching the known-good URL.
    private val endpoints = listOf(
        "https://www.google.com/generate_204",
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://www.msftconnecttest.com/connecttest.txt",
        // Plain-HTTP canaries: no TLS flight to spend on a cold H+/5G link — if the
        // tunnel routes, these answer inside the first second and the check passes.
        "http://cp.cloudflare.com/generate_204",
        "http://www.msftconnecttest.com/connecttest.txt",
        "http://neverssl.com/",
    )

    // On networks where the first endpoint times out, avoid paying that
    // timeout on every health check. Only promote verified HTTPS responses.
    @Volatile private var lastHealthyHttps: String? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Force A records: the OpenVPN TUN installs an IPv6 catch-all (leak guard)
            // that a v4-only server cannot serve, so a v6-first connect black-holes until
            // the call timeout (InterruptedIOException) before OkHttp ever tries the
            // working IPv4 route. Same for WireGuard tunnels without native v6 egress.
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val v4 = InetAddress.getAllByName(hostname).filter { it is Inet4Address }
                    if (v4.isEmpty()) throw java.io.IOException("No IPv4 address for $hostname")
                    return v4
                }
            })
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(MAX_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(MAX_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(MAX_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** Never substitute the underlying network for a missing VPN during a handover. */
    fun vpnLatency(context: android.content.Context): Long {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return -1
        val network = cm.activeNetwork ?: return -1
        if (cm.getNetworkCapabilities(network)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) != true) return -1
        val bound = client.newBuilder().socketFactory(network.socketFactory)
            .proxy(java.net.Proxy.NO_PROXY)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    network.getAllByName(hostname).filterIsInstance<Inet4Address>()
            }).build()
        val result = probeUntil(SystemClock.elapsedRealtime() + MAX_CALL_TIMEOUT_MS * 3, bound, true)
        return if (result.isHealthy && cm.activeNetwork == network) result.latencyMs else -1
    }

    /** Performs one bounded round across the canaries, returning its real HTTP RTT. */
    fun probeOnce(): VpnDataPathProbeResult = probeUntil(SystemClock.elapsedRealtime() + MAX_CALL_TIMEOUT_MS * 2L)

    /**
     * Retries independent HTTPS canaries until one returns 2xx or the overall deadline expires.
     * [timeoutMs] bounds the whole verification window, not each individual URL.
     */
    suspend fun verify(timeoutMs: Long): VpnDataPathProbeResult = withContext(Dispatchers.IO) {
        // Success returns on the first answered canary, so a generous floor only delays the
        // FAILURE verdict — it never slows a working tunnel. On H+/5G the first TLS flight
        // alone can eat the whole nominal 7-8s budget and fake a dead data path.
        val budget = timeoutMs.coerceAtLeast(MIN_VERIFY_BUDGET_MS)
        val deadline = SystemClock.elapsedRealtime() + budget
        var last = VpnDataPathProbeResult(
            isHealthy = false,
            detail = "no HTTPS response",
        )
        var attempts = 0
        do {
            val result = probeUntil(deadline)
            attempts += result.attempts
            if (result.isHealthy) return@withContext result.copy(attempts = attempts)
            last = result.copy(attempts = attempts)
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            delay(minOf(RETRY_DELAY_MS, remaining))
        } while (SystemClock.elapsedRealtime() < deadline)
        last
    }

    private fun probeUntil(deadlineMs: Long, transport: OkHttpClient = client, httpsOnly: Boolean = false): VpnDataPathProbeResult {
        var attempts = 0
        var lastEndpoint = ""
        var lastDetail = "no HTTPS response"
        val preferred = lastHealthyHttps
        val ordered = if (preferred == null || preferred == endpoints.first()) endpoints
            else listOf(preferred) + endpoints.filterNot { it == preferred }
        for (url in ordered) {
            if (httpsOnly && !url.startsWith("https://")) continue
            val remaining = deadlineMs - SystemClock.elapsedRealtime()
            if (remaining <= 0L) break
            attempts++
            lastEndpoint = url.substringAfter("://").substringBefore('/')
            val startedAt = SystemClock.elapsedRealtime()
            val request = Request.Builder()
                .url(url)
                .head()
                .header("Cache-Control", "no-cache, no-store")
                .header("Connection", "close")
                .build()
            val call = transport.newCall(request)
            call.timeout().timeout(minOf(MAX_CALL_TIMEOUT_MS, remaining), TimeUnit.MILLISECONDS)
            val outcome = runCatching {
                call.execute().use { response ->
                    if (response.code in 200..299) {
                        VpnDataPathProbeResult(
                            isHealthy = true,
                            latencyMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                            endpoint = lastEndpoint,
                            detail = "HTTP ${response.code}",
                            attempts = attempts,
                        )
                    } else {
                        lastDetail = "HTTP ${response.code}"
                        null
                    }
                }
            }.onFailure { error ->
                lastDetail = error.javaClass.simpleName
            }.getOrNull()
            if (outcome != null) {
                if (url.startsWith("https://")) lastHealthyHttps = url
                return outcome
            }
            if (url == preferred) lastHealthyHttps = null
        }
        return VpnDataPathProbeResult(
            isHealthy = false,
            endpoint = lastEndpoint,
            detail = lastDetail,
            attempts = attempts,
        )
    }
}
