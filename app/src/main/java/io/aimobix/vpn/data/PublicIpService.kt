package io.aimobix.vpn.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import io.aimobix.vpn.model.IpInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Fast parallel public-IP resolver with FULL dual-stack support.
 *
 *  - [fetchCurrentIp] races several providers for the primary address AND, in
 *    parallel, resolves the IPv4 and the IPv6 public address separately by
 *    forcing each lookup onto its own address family (DNS filtered to A or
 *    AAAA records only) — so the IP tab can show a real IPv4 row and a real
 *    IPv6 row, each with its own country/flag.
 */
class PublicIpService(context: Context? = null) {

    private data class RouteClient(val client: OkHttpClient, val network: Network?)

    // Bound DNS/TLS work across all three provider races on a cold device.
    private val lookupDispatcher = Dispatchers.IO.limitedParallelism(4)
    private val appContext = context?.applicationContext
    private val client = OkHttpClient.Builder()
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .callTimeout(4500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    suspend fun fetchCurrentIp(requireVpn: Boolean = false): IpInfo = withContext(Dispatchers.IO) {
        val route = clientForCurrentRoute(requireVpn)
            ?: return@withContext IpInfo(errorMessage = "VPN route is not available for IP lookup")
        supervisorScope {
            val primaryJob = async(Dispatchers.IO) { racePrimary(route.client) }
            val v4Job = async(Dispatchers.IO) { runCatching { raceFamily(4, route) }.getOrNull() }
            val v6Job = async(Dispatchers.IO) { runCatching { raceFamily(6, route) }.getOrNull() }

            val base = primaryJob.await()
            val v4 = v4Job.await()?.takeIf { isFamilyIp(it.ip, 4) }
            val v6 = v6Job.await()?.takeIf { isFamilyIp(it.ip, 6) }
            val primaryIsV6 = base.ip.contains(':')

            val v4Addr = v4?.ip ?: base.ip.takeIf { !primaryIsV6 && it.isNotBlank() }.orEmpty()
            val v4cc = v4?.countryCode
                ?: base.countryCode.takeIf { v4Addr == base.ip && v4Addr.isNotBlank() }.orEmpty()
            val v4name = v4?.countryName?.takeIf { it.isNotBlank() }
                ?: base.countryName.takeIf { v4Addr == base.ip && v4Addr.isNotBlank() }.orEmpty().ifBlank { countryNameFor(v4cc) }

            val v6Addr = v6?.ip ?: base.ip.takeIf { primaryIsV6 && it.isNotBlank() }.orEmpty()
            val v6cc = v6?.countryCode
                ?: base.countryCode.takeIf { v6Addr == base.ip && v6Addr.isNotBlank() }.orEmpty()
            val v6name = v6?.countryName?.takeIf { it.isNotBlank() }
                ?: base.countryName.takeIf { v6Addr == base.ip && v6Addr.isNotBlank() }.orEmpty().ifBlank { countryNameFor(v6cc) }

            base.copy(
                ipV4 = v4Addr,
                ipV6 = v6Addr,
                v4CountryCode = v4cc,
                v6CountryCode = v6cc,
                v4CountryName = v4name,
                v6CountryName = v6name,
            )
        }
    }

    /**
     * Bind lookups to the active VPN Network when Android exposes one. In particular, an IPv6
     * lookup must not silently escape over the physical network when the tunnel has no IPv6 route.
     */
    private fun clientForCurrentRoute(requireVpn: Boolean): RouteClient? {
        val context = appContext ?: return if (requireVpn) null else RouteClient(client, null)
        val manager = context.getSystemService(ConnectivityManager::class.java)
            ?: return if (requireVpn) null else RouteClient(client, null)
        val network = manager.activeNetwork ?: return if (requireVpn) null else RouteClient(client, null)
        val isVpn = runCatching {
            manager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }.getOrDefault(false)
        if (!isVpn) return if (requireVpn) null else RouteClient(client, null)
        return RouteClient(client.newBuilder().socketFactory(network.socketFactory).build(), network)
    }

    /** Races the general providers for the primary (whichever family answers first). */
    private suspend fun racePrimary(http: OkHttpClient): IpInfo {
        val providers: List<Pair<String, () -> IpInfo>> = listOf(
            "cf-ip" to { fetchFromCloudflareIpTrace(http) },
            "cf-host" to { fetchFromCloudflareHostTrace(http) },
            "ip-sb" to { fetchFromIpSb(http) },
            "ipwho" to { fetchFromIpWhoIs(http) },
            "ipify64" to { fetchFromIpify("https://api64.ipify.org?format=json", http) },
        )
        var lastError: String? = null
        return supervisorScope {
            val jobs = providers.map { (name, fn) ->
                async(lookupDispatcher) { name to runCatching { fn() } }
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

    /**
     * Resolves the public address of ONE address family: every provider request
     * is forced onto A records (family 4) or AAAA records (family 6) only, so
     * the returned IP is genuinely v4 / genuinely v6 even on dual-stack networks.
     */
    private suspend fun raceFamily(family: Int, route: RouteClient): IpInfo {
        val forced = forcedFamilyClient(family, route.client, route.network)
        val providers: List<Pair<String, () -> IpInfo>> = if (family == 4) {
            listOf(
                "cf4" to { parseCloudflareTrace("https://1.1.1.1/cdn-cgi/trace", forced) },
                "who4" to { fetchFromIpWhoIs(forced) },
                "sb4" to { fetchFromIpSb(forced) },
                "ipify4" to { fetchFromIpify("https://api.ipify.org?format=json", forced) },
            )
        } else {
            listOf(
                "who6" to { fetchFromIpWhoIs(forced) },
                "sb6" to { fetchFromIpSb(forced) },
                "ipify6" to { fetchFromIpify("https://api6.ipify.org?format=json", forced) },
                "cf6" to { parseCloudflareTrace("https://one.one.one.one/cdn-cgi/trace", forced) },
            )
        }
        var lastError: String? = null
        return supervisorScope {
            val jobs = providers.map { (name, fn) ->
                async(lookupDispatcher) { name to runCatching { fn() } }
            }
            val remaining = jobs.toMutableList()
            var firstFamilyAddress: IpInfo? = null
            while (remaining.isNotEmpty()) {
                val (completedJob, outcome) = select {
                    remaining.forEach { d ->
                        d.onAwait { res -> d to res }
                    }
                }
                remaining.remove(completedJob)
                val (_, result) = outcome
                result.onSuccess { info ->
                    if (isPublicIpString(info.ip) && isFamilyIp(info.ip, family)) {
                        if (firstFamilyAddress == null) firstFamilyAddress = info
                        // Prefer an independently geolocated response for this address family.
                        // ipify is a useful fallback for the address, but it doesn't return a country.
                        if (info.countryCode.isNotBlank()) {
                            remaining.forEach { it.cancel() }
                            return@supervisorScope info
                        }
                    }
                }.onFailure { t ->
                    lastError = t.message ?: t.javaClass.simpleName
                }
            }
            firstFamilyAddress ?: error(lastError ?: "Unable to resolve IPv$family")
        }
    }

    /** Client whose DNS resolves hosts to ONE address family, on the same Network as its sockets. */
    private fun forcedFamilyClient(
        family: Int,
        base: OkHttpClient = client,
        network: Network? = null,
    ): OkHttpClient = base.newBuilder()
        .dns(
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val resolved = if (network != null) network.getAllByName(hostname).toList()
                    else InetAddress.getAllByName(hostname).toList()
                    return resolved
                        .filter { if (family == 4) it is Inet4Address else it is Inet6Address }
                        .ifEmpty { error("no IPv$family address for $hostname") }
                }
            },
        )
        .build()

    private fun fetchFromCloudflareIpTrace(http: OkHttpClient): IpInfo =
        parseCloudflareTrace("https://1.1.1.1/cdn-cgi/trace", http)

    private fun fetchFromCloudflareHostTrace(http: OkHttpClient): IpInfo =
        parseCloudflareTrace("https://one.one.one.one/cdn-cgi/trace", http)

    private fun parseCloudflareTrace(url: String, http: OkHttpClient = client): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString(url, http)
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

    private fun fetchFromIpSb(http: OkHttpClient = client): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString("https://api.ip.sb/geoip", http)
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

    private fun fetchFromIpWhoIs(http: OkHttpClient = client): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString("https://ipwho.is/", http)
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

    private fun fetchFromIpify(url: String, http: OkHttpClient = client): IpInfo {
        val start = SystemClock.elapsedRealtime()
        val body = getString(url, http)
        val latency = SystemClock.elapsedRealtime() - start
        val json = JSONObject(body)
        return IpInfo(
            ip = json.optString("ip"),
            latencyMs = latency,
            updatedAtEpochMs = System.currentTimeMillis(),
        )
    }

    private fun getString(url: String, http: OkHttpClient = client): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Aimobix/1.0.0")
            .header("Cache-Control", "no-cache")
            .build()
        http.newCall(request).execute().use { response ->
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

    private fun countryNameFor(code: String): String {
        val clean = code.trim().uppercase(Locale.US)
        if (clean.length != 2) return ""
        return runCatching { Locale("", clean).getDisplayCountry(Locale.ENGLISH) }
            .getOrDefault("")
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

    private fun isFamilyIp(raw: String, family: Int): Boolean = runCatching {
        val addr = InetAddress.getByName(raw.trim())
        if (family == 4) addr is Inet4Address else addr is Inet6Address
    }.getOrDefault(false)

    private companion object {
        const val MAX_BODY_BYTES = 8_192
    }
}
