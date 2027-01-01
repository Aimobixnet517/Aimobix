package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.SystemClock
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.MethodCapabilities
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.engine.core.VpnMethodEngine
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.model.ServerConfigItem
import io.aimobix.vpn.model.VpnMethodDescriptor
import io.aimobix.vpn.service.AppLog
import io.aimobix.vpn.service.VpnDataPathProbe
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Shared OpenVPN session helpers: certificate-failure classification, user-facing error
 * formatting, and the native-core -> Android bridge for one OpenVPN session.
 *
 * The native core drives Android's VpnService.Builder through [OpenVpnTunnelCallbackAdapter]
 * (address/route/DNS accumulation -> single establish()).
 */
internal fun isOpenVpnCertificateFailure(name: String, info: String): Boolean =
    name.contains("CERT_VERIFY_FAIL", ignoreCase = true) ||
        info.contains("X509 - Certificate verification failed", ignoreCase = true)

internal fun formatOpenVpnFailure(providerLabel: String, name: String, info: String): String {
    if (isOpenVpnCertificateFailure(name, info)) {
        return "$providerLabel server certificate could not be verified. Check the device date/time and refresh the VPN profiles. " +
            "TLS validation is never bypassed for an expired or untrusted certificate."
    }
    return "OpenVPN: $name${if (info.isNotBlank()) " — $info" else ""}"
}

private val IPV4_LITERAL = Regex("""^(?:[0-9]{1,3}[.]){3}[0-9]{1,3}$""")
private val IPV6_LITERAL = Regex("^[0-9a-fA-F:.]+$")

/** Parses only numeric addresses; never lets a pushed TUN/DNS value trigger a DNS lookup. */
internal fun parseOpenVpnIpLiteral(raw: String): InetAddress? {
    val address = raw.trim().removeSurrounding("[", "]")
    if (address.isBlank() || '%' in address || address.length > 45) return null
    val expectedBytes = when {
        IPV4_LITERAL.matches(address) -> {
            val octets = address.split('.')
            if (octets.any { it.toIntOrNull()?.let { value -> value in 0..255 } != true }) return null
            4
        }
        ':' in address && IPV6_LITERAL.matches(address) -> 16
        else -> return null
    }
    return runCatching { InetAddress.getByName(address) }
        .getOrNull()
        ?.takeIf { it.address.size == expectedBytes }
}

internal fun isValidOpenVpnTunAddress(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
    val parsed = parseOpenVpnIpLiteral(address) ?: return false
    val isIpv6Address = parsed is Inet6Address
    val maxPrefix = if (isIpv6Address) 128 else 32
    return isIpv6Address == ipv6 && prefixLength in 0..maxPrefix
}

/** Returns true for a default route or an OpenVPN `redirect-gateway def1` pair. */
internal fun hasOpenVpnInternetRoute(
    routes: List<Triple<String, Int, Boolean>>,
    ipv6: Boolean,
): Boolean {
    val familyRoutes = routes.filter { it.third == ipv6 }
    if (familyRoutes.any { it.second == 0 }) return true
    val halves = familyRoutes.asSequence()
        .filter { it.second == 1 }
        .mapNotNull { (address, _, _) ->
            val bytes = parseOpenVpnIpLiteral(address)?.address ?: return@mapNotNull null
            val expectedSize = if (ipv6) 16 else 4
            if (bytes.size != expectedSize) null
            else if ((bytes[0].toInt() and 0x80) == 0) 0 else 1
        }
        .toSet()
    return 0 in halves && 1 in halves
}

internal fun openVpnTunConfigurationError(
    addresses: List<Triple<String, Int, Boolean>>,
    routes: List<Triple<String, Int, Boolean>>,
    requireFullTunnelRoute: Boolean,
): String? {
    if (addresses.isEmpty()) return "OpenVPN did not provide a TUN address"
    if (routes.isEmpty()) return "OpenVPN did not provide any TUN routes"
    if (requireFullTunnelRoute) {
        // The internet-carrying family must have its full-tunnel route: IPv4 whenever the
        // session holds a v4 address, otherwise IPv6. Servers such as the server and
        // Proton OpenVPN assign an IPv6 address WITHOUT pushing ::/0 — that is not fatal,
        // because tunEstablish installs a catch-all IPv6 route into the TUN (see
        // shouldInstallIpv6CatchAllRoute). Rejecting it here killed every OpenVPN
        // connection right after a successful TLS handshake ("cannot acquire tun
        // interface socket") on profiles that are otherwise perfectly healthy.
        val primaryFamilyIsIpv6 = addresses.all { it.third }
        if (!hasOpenVpnInternetRoute(routes, primaryFamilyIsIpv6)) {
            val family = if (primaryFamilyIsIpv6) "IPv6" else "IPv4"
            return "OpenVPN did not install a full-tunnel $family route"
        }
    }
    return null
}

/**
 * True when a full-tunnel OpenVPN session must carry IPv6 itself: the profile pushed no
 * IPv6 route at all, so without a TUN catch-all the device's native IPv6 would bypass the
 * tunnel (leak). Any pushed v6 route — including non-default ones like `2000::/3` — is
 * trusted as-is to avoid overlapping routes on the TUN.
 */
internal fun shouldInstallIpv6CatchAllRoute(
    routes: List<Triple<String, Int, Boolean>>,
    requireFullTunnelRoute: Boolean,
): Boolean = requireFullTunnelRoute && routes.none { it.third }

/**
 * Native-core → Android bridge for one OpenVPN session. Accumulates the
 * TunBuilder callbacks and applies them in a single [tunEstablish], honoring
 * the app's DNS settings (custom IPv4/IPv6 modes) with profile-pushed DNS as
 * the automatic fallback — plus split-tunnel exclusions from the policy.
 */
internal class OpenVpnTunnelCallbackAdapter(
    private val builder: VpnService.Builder,
    private val vpnService: VpnService,
    private val policy: GlobalVpnPolicy,
    private val context: Context,
    private val providerLabel: String,
    private val sessionLabel: String,
    private val authFailureMessage: String,
    private val requireFullTunnelRoute: Boolean = true,
    private val onConnected: () -> Unit,
    private val onCoreError: (message: String, certificateFailure: Boolean) -> Unit,
) : OpenVpnTunnelCallback {

    private class TunState {
        val addresses = mutableListOf<Triple<String, Int, Boolean>>() // addr, prefix, ipv6
        val routes = mutableListOf<Triple<String, Int, Boolean>>()
        var mtu: Int = 0
        var dnsServers: List<String> = emptyList()
        var searchDomains: List<String> = emptyList()
        var configurationError: String = ""
    }

    private val state = TunState()

    override fun tunNew(): Boolean {
        state.addresses.clear()
        state.routes.clear()
        state.mtu = 0
        state.dnsServers = emptyList()
        state.searchDomains = emptyList()
        state.configurationError = ""
        return true
    }

    override fun tunAddAddress(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
        if (!isValidOpenVpnTunAddress(address, prefixLength, ipv6)) {
            state.configurationError = "OpenVPN supplied an invalid TUN address or prefix"
            return false
        }
        state.addresses += Triple(address, prefixLength, ipv6)
        return true
    }

    override fun tunAddRoute(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
        if (!isValidOpenVpnTunAddress(address, prefixLength, ipv6)) {
            state.configurationError = "OpenVPN supplied an invalid route or prefix"
            return false
        }
        state.routes += Triple(address, prefixLength, ipv6)
        return true
    }

    override fun tunRerouteGw(ipv4: Boolean, ipv6: Boolean): Boolean {
        if (ipv4) state.routes += Triple("0.0.0.0", 0, false)
        if (ipv6) state.routes += Triple("::", 0, true)
        return true
    }

    override fun tunSetMtu(mtu: Int): Boolean {
        if (mtu == 0) return true
        if (mtu !in 576..9000) {
            state.configurationError = "OpenVPN supplied an invalid TUN MTU"
            return false
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val caps = network?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
        val link = network?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
        val isCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
        val linkMtu = link?.mtu?.takeIf { it in SpeedConfigProfile.MIN_VALID_MTU..9000 } ?: 1500
        val hasIpv6 = link?.linkAddresses?.any {
            it.address is java.net.Inet6Address && !it.address.isLinkLocalAddress
        } ?: false
        val networkSafeMtu = SpeedConfigProfile.resolveAutoMtu(
            requestedMtu = mtu,
            physicalLinkMtu = linkMtu,
            isCellular = isCellular,
            hasIpv6 = hasIpv6,
        )
        state.mtu = minOf(mtu, networkSafeMtu).coerceIn(576, 9000)
        AppLog.info(
            LogCategory.MTU,
            "OpenVPN TUN MTU requested=$mtu effective=${state.mtu} cellular=$isCellular ipv6=$hasIpv6 link=$linkMtu",
        )
        return true
    }

    override fun tunSetDns(servers: Array<String>, searchDomains: Array<String>): Boolean {
        state.dnsServers = servers.toList()
        state.searchDomains = searchDomains.toList()
        return true
    }

    override fun tunEstablish(): Int {
        return try {
            if (state.configurationError.isNotBlank()) {
                throw IllegalStateException(state.configurationError)
            }
            val routeError = openVpnTunConfigurationError(
                addresses = state.addresses,
                routes = state.routes,
                requireFullTunnelRoute = requireFullTunnelRoute,
            )
            if (routeError != null) throw IllegalStateException(routeError)

            // Do not silently swallow Builder errors: a CONNECTED event with a missing
            // address/default route/DNS server is a dead tunnel that can leak to uplink.
            state.addresses.distinct().forEach { (address, prefix, _) ->
                builder.addAddress(checkNotNull(parseOpenVpnIpLiteral(address)), prefix)
            }
            state.routes.distinct().forEach { (address, prefix, _) ->
                io.aimobix.vpn.engine.core.IranRoutes.add(context, builder, checkNotNull(parseOpenVpnIpLiteral(address)).hostAddress!!, prefix, policy.smartRouting)
            }

            // IPv6 leak guard: a full-tunnel session whose profile pushed no IPv6 route
            // carries ALL IPv6 inside the TUN (packets end there on v4-only servers)
            // instead of letting the device's native IPv6 bypass the VPN on the physical
            // uplink. Servers that assign a v6 address without ::/0 — the server and
            // Proton OpenVPN both do — now connect instead of failing TUN establishment.
            if (shouldInstallIpv6CatchAllRoute(state.routes, requireFullTunnelRoute)) {
                val catchAllV6 = parseOpenVpnIpLiteral("::")
                if (catchAllV6 != null) {
                    io.aimobix.vpn.engine.core.IranRoutes.add(context, builder, "::", 0, policy.smartRouting)
                    AppLog.info(
                        LogCategory.VPN,
                        "OpenVPN TUN installed IPv6 catch-all ::/0 (profile pushed no v6 route)",
                    )
                }
            }

            // DNS: honor the app's plain-IP setting, otherwise use profile-pushed DNS.
            // Reject hostnames here so Android never resolves a DNS server outside the TUN.
            val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
            val requestedDns = when (mode) {
                DnsMode.IPV4, DnsMode.IPV6 -> endpoints
                else -> state.dnsServers
            }
            val candidates = SpeedConfigProfile.sanitizeDnsServers(requestedDns)
            var dnsAddresses = candidates.mapNotNull(::parseOpenVpnIpLiteral).distinctBy { it.hostAddress }
            if (dnsAddresses.isEmpty()) {
                dnsAddresses = SpeedConfigProfile.FALLBACK_DNS.mapNotNull(::parseOpenVpnIpLiteral)
            }
            if (dnsAddresses.isEmpty()) throw IllegalStateException("OpenVPN has no usable numeric DNS server")
            dnsAddresses.forEach { builder.addDnsServer(it) }
            val dns = dnsAddresses.mapNotNull { it.hostAddress }
            AppLog.info(
                LogCategory.DNS,
                "OpenVPN TUN DNS: mode=${mode.name} servers=${dns.joinToString(",")} " +
                    "fallback=${state.dnsServers.joinToString(",")}",
            )

            state.searchDomains.filter { it.isNotBlank() }.distinct().forEach { builder.addSearchDomain(it) }
            if (state.mtu > 0) builder.setMtu(state.mtu)

            // Split tunnel: app exclusions are part of the requested security policy.
            policy.effectiveExcludedPackages(context.packageName).forEach { builder.addDisallowedApplication(it) }

            io.aimobix.vpn.engine.core.IranRoutes.exclude(context, builder, policy.smartRouting)
            val pfd = builder.establish() ?: throw IllegalStateException("Android refused to establish the OpenVPN TUN")
            pfd.detachFd()
        } catch (t: Throwable) {
            AppLog.warn(LogCategory.VPN, "OpenVPN TUN setup failed: ${t.message ?: t.javaClass.simpleName}")
            -1
        }
    }

    override fun tunTeardown(disconnect: Boolean) {
        if (disconnect) {
            AppLog.info(LogCategory.VPN, "OpenVPN tun teardown (final)")
        }
    }

    override fun socketProtect(fd: Int): Boolean = runCatching { vpnService.protect(fd) }.getOrDefault(false)

    override fun onEvent(name: String, error: Boolean, fatal: Boolean, info: String) {
        val event = name.uppercase(java.util.Locale.ROOT)
        val authRejected = event.contains("AUTH_FAILED") ||
            info.contains("AUTH_FAILED", ignoreCase = true) ||
            info.contains("authentication failed", ignoreCase = true)
        when {
            event == "CONNECTED" && !error && !fatal -> {
                AppLog.info(LogCategory.VPN, "$providerLabel OpenVPN event CONNECTED ($sessionLabel)")
                VpnStateBus.updateDetail("$providerLabel connected; securing the tunnel…")
                onConnected()
            }
            authRejected -> {
                AppLog.warn(LogCategory.VPN, "OpenVPN authentication rejected by $providerLabel")
                VpnStateBus.updateDetail(authFailureMessage)
                onCoreError(authFailureMessage, false)
            }
            fatal -> {
                val technicalMessage = "OpenVPN: $name${if (info.isNotBlank()) " — $info" else ""}"
                val certificateFailure = isOpenVpnCertificateFailure(name, info)
                val message = formatOpenVpnFailure(providerLabel, name, info)
                AppLog.warn(LogCategory.VPN, technicalMessage)
                if (certificateFailure) {
                    AppLog.warn(LogCategory.VPN, "$providerLabel TLS validation remained enabled; refusing the untrusted server certificate")
                }
                VpnStateBus.updateDetail(message)
                onCoreError(message, certificateFailure)
            }
            error -> {
                AppLog.warn(LogCategory.VPN, "OpenVPN error event: $name $info")
            }
            else -> {
                val progress = when (event) {
                    "RESOLVE" -> "Resolving $providerLabel server…"
                    "WAIT", "CONNECTING", "RECONNECTING" -> "Connecting to $providerLabel server…"
                    "AUTH", "AUTH_PENDING" -> "Authenticating with $providerLabel…"
                    "GET_CONFIG", "ASSIGN_IP", "ADD_ROUTES" -> "Preparing $providerLabel tunnel…"
                    else -> ""
                }
                if (progress.isNotBlank()) VpnStateBus.updateDetail(progress)
                AppLog.info(LogCategory.VPN, "OpenVPN event: $name $info")
            }
        }
    }

    override fun onLog(line: String) {
        when {
            line.contains("Server poll timeout", ignoreCase = true) ->
                VpnStateBus.updateDetail("No response from $providerLabel endpoint; trying the next server address…")
            line.contains("TLS Handshake", ignoreCase = true) ->
                VpnStateBus.updateDetail("Negotiating a secure $providerLabel connection…")
        }
        AppLog.info(LogCategory.VPN, "OVPN: $line")
    }
}
