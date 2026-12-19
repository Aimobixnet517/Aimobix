package io.aimobix.vpn.engine.openvpn

import android.content.Context
import android.net.VpnService
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.LogCategory
import io.aimobix.vpn.service.AppLog
import java.net.InetAddress

/**
 * Shared native-core → Android bridge for one OpenVPN session (TunnelBear AND
 * Proton OpenVPN UDP/TCP both drive it). Accumulates the TunBuilder callbacks
 * and applies them in a single [tunEstablish], honoring the app's DNS settings
 * (custom IPv4/IPv6 modes) with profile-pushed DNS as the automatic fallback —
 * plus split-tunnel exclusions from the policy.
 */
internal class OpenVpnTunnelBridge(
    private val builder: VpnService.Builder,
    private val vpnService: VpnService,
    private val policy: io.aimobix.vpn.model.GlobalVpnPolicy,
    private val context: Context,
    private val profileCountry: String,
    private val onConnected: () -> Unit,
    private val onCoreError: (String) -> Unit,
) : OpenVpnTunnelCallback {

    private class TunState {
        val addresses = mutableListOf<Triple<String, Int, Boolean>>() // addr, prefix, ipv6
        val routes = mutableListOf<Triple<String, Int, Boolean>>() // addr, prefix, ipv6
        var mtu: Int = 0
        var dnsServers: List<String> = emptyList()
        var searchDomains: List<String> = emptyList()
    }

    private val state = TunState()

    override fun tunNew(): Boolean {
        state.addresses.clear()
        state.routes.clear()
        state.mtu = 0
        state.dnsServers = emptyList()
        state.searchDomains = emptyList()
        return true
    }

    override fun tunAddAddress(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
        state.addresses += Triple(address, prefixLength, ipv6)
        return true
    }

    override fun tunAddRoute(address: String, prefixLength: Int, ipv6: Boolean): Boolean {
        state.routes += Triple(address, prefixLength, ipv6)
        return true
    }

    override fun tunRerouteGw(ipv4: Boolean, ipv6: Boolean): Boolean {
        if (ipv4) state.routes += Triple("0.0.0.0", 0, false)
        if (ipv6) state.routes += Triple("::", 0, true)
        return true
    }

    override fun tunSetMtu(mtu: Int): Boolean {
        if (mtu in 576..9000) state.mtu = mtu
        return true
    }

    override fun tunSetDns(servers: Array<String>, searchDomains: Array<String>): Boolean {
        state.dnsServers = servers.toList()
        state.searchDomains = searchDomains.toList()
        return true
    }

    override fun tunEstablish(): Int {
        return try {
            for ((address, prefix, _) in state.addresses) {
                runCatching { builder.addAddress(InetAddress.getByName(address), prefix) }
            }
            for ((address, prefix, _) in state.routes) {
                runCatching { builder.addRoute(InetAddress.getByName(address), prefix) }
            }

            // DNS: honor the app's DNS settings when they resolve to plain IPs;
            // otherwise fall back to the servers the profile pushed through the
            // tunnel (same policy raw WireGuard uses — DoT/DoH stays disabled
            // for this method in Settings via supportsEncryptedDns=false).
            val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
            val dns = when (mode) {
                DnsMode.IPV4, DnsMode.IPV6 -> SpeedConfigProfile.sanitizeDnsServers(endpoints)
                else -> SpeedConfigProfile.sanitizeDnsServers(state.dnsServers)
            }
            for (server in dns) {
                runCatching { builder.addDnsServer(InetAddress.getByName(server)) }
            }
            AppLog.info(
                LogCategory.DNS,
                "OpenVPN TUN DNS: mode=${mode.name} servers=${dns.joinToString(",")} " +
                    "fallback=${state.dnsServers.joinToString(",")}",
            )

            for (domain in state.searchDomains) {
                runCatching { builder.addSearchDomain(domain) }
            }

            if (state.mtu > 0) runCatching { builder.setMtu(state.mtu) }

            // Split tunnel: apps the user excluded never enter this tunnel.
            for (pkg in policy.effectiveExcludedPackages(context.packageName)) {
                runCatching { builder.addDisallowedApplication(pkg) }
            }

            val pfd = builder.establish() ?: return -1
            pfd.detachFd()
        } catch (t: Throwable) {
            AppLog.warn(LogCategory.VPN, "OpenVPN tun establish failed: ${t.message}")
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
        when {
            name.equals("CONNECTED", ignoreCase = true) && !error -> {
                AppLog.info(LogCategory.VPN, "OpenVPN event CONNECTED ($profileCountry)")
                onConnected()
            }
            fatal -> {
                val message = "OpenVPN: $name${if (info.isNotBlank()) " — $info" else ""}"
                AppLog.warn(LogCategory.VPN, message)
                onCoreError(message)
            }
            error -> {
                AppLog.warn(LogCategory.VPN, "OpenVPN error event: $name $info")
            }
            else -> AppLog.info(LogCategory.VPN, "OpenVPN event: $name $info")
        }
    }

    override fun onLog(line: String) {
        AppLog.info(LogCategory.VPN, "OVPN: $line")
    }
}
