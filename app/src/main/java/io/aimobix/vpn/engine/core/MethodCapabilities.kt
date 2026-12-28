package io.aimobix.vpn.engine.core

import io.aimobix.vpn.model.AppSettings
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode

/**
 * Declares the real, runtime-enforced capabilities of each VPN connection method.
 * Settings UI reads this directly to disable/lock unsupported controls honestly
 * instead of pretending a global toggle works inside a method that ignores it.
 */
data class MethodCapabilities(
    /** True when the method actually routes traffic through Aimobix's 140k-domain AdBlock rule-set. */
    val supportsCustomAdBlockList: Boolean,
    /** True when the method natively honors DoT (tls://) and DoH (https://) DNS endpoints. */
    val supportsEncryptedDns: Boolean,
    /** True when the method supports custom IPv6 DNS server addresses. */
    val supportsIpv6Dns: Boolean,
    /** True when per-app Split Tunnel (`addDisallowedApplication`) is enforced. */
    val supportsSplitTunnel: Boolean,
    /** True when Auto MTU calculation is enforced on the tunnel interface. */
    val supportsAutoMtu: Boolean,
    /** True when the method offers its own built-in ad/tracker filter (e.g. Proton NetShield). */
    val hasBuiltInAdFilter: Boolean = false,
    /** False for non-VPN utility methods (e.g. DNS Scanner) so VPN tunnels & permissions stay isolated. */
    val isVpnTunnel: Boolean = true,
    /** True only if numeric DNS choices actually configure device-traffic DNS. */
    val supportsCustomIpDns: Boolean = true,
) {
    fun supportsDns(mode: DnsMode): Boolean = when (mode) {
        DnsMode.AUTO -> true
        DnsMode.DOT, DnsMode.DOH -> supportsEncryptedDns
        DnsMode.IPV4 -> supportsCustomIpDns
        DnsMode.IPV6 -> supportsCustomIpDns && supportsIpv6Dns
    }

    // Never overwrite the user's saved preset when switching methods.
    fun effectiveDns(config: DnsConfig): DnsConfig =
        if (supportsDns(config.mode)) config else DnsConfig()

    fun effectivePolicy(settings: AppSettings): GlobalVpnPolicy = settings.toPolicy().copy(
        dnsConfig = effectiveDns(settings.dnsConfig),
        blockAds = supportsCustomAdBlockList && settings.blockAds,
        excludedPackages = if (supportsSplitTunnel) settings.excludedPackages else emptySet(),
    )
}
