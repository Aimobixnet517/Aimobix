package io.aimobix.vpn.engine.proton

import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.model.ServerConfigItem
import java.util.Locale
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.SpeedConfigProfile

enum class ProtonProtocol(
    val key: String,
    val badge: String,
    val isConnectableInApp: Boolean,
    val defaultPorts: List<Int>,
) {
    WIREGUARD("wireguard", "WireGuard", true, listOf(51820, 443, 88, 1224, 500, 4500)),
    OPENVPN_UDP("openvpn_udp", "OpenVPN UDP", true, listOf(1194, 4569, 5060, 51820, 80)),
    OPENVPN_TCP("openvpn_tcp", "OpenVPN TCP", true, listOf(443, 7770, 8443));

    companion object {
        fun fromKey(raw: String?): ProtonProtocol =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: WIREGUARD
    }
}

/** Only fields sent in the certificate Features object trigger a refresh. */
internal fun ProtonSettings.certificateOptions(): String =
    "${netShieldLevel.coerceIn(0, 2)}:$moderateNat:$vpnAccelerator"

data class ProtonSession(
    val uid: String = "",
    val authToken: String = "",
    val sessionId: String = "",
    val appVersion: String = DEFAULT_WEB_APP_VERSION,
    val clientPrivateKey: String = "",
    val clientPublicKey: String = "",
    val ed25519SeedBase64: String = "",
    val ed25519PublicPem: String = "",
    val certRegistered: Boolean = false,
    val certExpiresAtEpochMs: Long = 0L,
    val clientAddress: String = "10.2.0.2/32",
    val deviceName: String = "Aimobix-Android",
    val accountEmail: String = "",
    val fetchedAtEpochMs: Long = 0L,
    val certificateId: String = "",
    val openVpnUsername: String = "",
    val openVpnPassword: String = "",
    val maxTier: Int = 0,
    val ovpnCaCertPem: String = "",
    val ovpnTlsCryptPem: String = "",
    val requestedCertOptions: String = "",
    val certUsedDefaults: Boolean = false,
) {
    fun needsCertificate(settings: ProtonSettings): Boolean =
        !hasValidCert || requestedCertOptions != settings.certificateOptions()

    val isLoggedIn: Boolean get() = uid.isNotBlank() && authToken.isNotBlank()
    val hasKeyPair: Boolean get() = clientPrivateKey.isNotBlank() && clientPublicKey.isNotBlank()
    val hasEd25519Identity: Boolean
        get() = ed25519SeedBase64.isNotBlank() &&
            ed25519PublicPem.contains("BEGIN PUBLIC KEY") &&
            hasKeyPair
    val hasValidCert: Boolean
        get() = certRegistered && hasEd25519Identity &&
            (certExpiresAtEpochMs == 0L || certExpiresAtEpochMs > System.currentTimeMillis() + 60_000L)
    val hasOpenVpnCreds: Boolean get() = openVpnUsername.isNotBlank() && openVpnPassword.isNotBlank()

    companion object {
        const val DEFAULT_WEB_APP_VERSION = "web-vpn-settings@5.0.432.0"
        const val FULL_LIST_APP_VERSION = "linux-vpn@4.14.1"
        val OFFICIAL_WG_PORTS: List<Int> = listOf(51820, 443, 4500, 1224, 500, 88)
    }
}

data class ProtonServer(
    val tag: String,
    val name: String,
    val countryCode: String,
    val country: String,
    val city: String,
    val entryIp: String,
    val entryIpv6: String = "",
    val exitIp: String,
    val publicKey: String,
    val domain: String = "",
    val logicalId: String = "",
    val protocol: ProtonProtocol = ProtonProtocol.WIREGUARD,
    val ports: List<Int> = protocol.defaultPorts,
    val loadPercent: Int = 0,
    val score: Double = 0.0,
    val tier: Int = 0, // 0 = Free, 1 = Basic, 2 = Plus/Visionary
    val features: Int = 0,
    val delayMs: Int = 0,
    val consecutiveFailures: Int = 0,
    val isCustomImported: Boolean = false,
    val customWgConf: String = "",
    val customOvpnConf: String = "",
) {
    val isFree: Boolean get() = tier == 0
    val isSecureCore: Boolean get() = (features and 1) != 0
    val isTor: Boolean get() = (features and 2) != 0
    val isP2p: Boolean get() = (features and 4) != 0
    val isXor: Boolean get() = (features and 8) != 0

    fun featureTags(): List<String> = buildList {
        if (isCustomImported) add("Imported")
        else if (isFree) add("Free")
        else if (tier >= 2) add("Plus")
        if (isSecureCore) add("SecureCore")
        if (isP2p) add("P2P")
        if (isTor) add("Tor")
    }

    fun toConfigItem(selectedTag: String, isTesting: Boolean): ServerConfigItem =
        ServerConfigItem(
            tag = tag,
            type = protocol.key,
            country = country.ifBlank { countryCode },
            countryCode = countryCode,
            city = city.ifBlank { name },
            serverHost = entryIp,
            delayMs = delayMs,
            consecutiveFailures = consecutiveFailures,
            isSelected = tag == selectedTag,
            isTesting = isTesting,
            isLantern = true,
            loadPercent = if (isCustomImported) -1 else loadPercent,
            tier = if (isCustomImported) -1 else tier,
            protocolBadge = if (protocol == ProtonProtocol.WIREGUARD && entryIpv6.isNotBlank()) "${protocol.badge} • IPv6" else protocol.badge,
            protocolKind = protocol.key,
            logicalId = logicalId,
            serverName = name,
            isConnectableInApp = protocol.isConnectableInApp,
            canExportOvpn = true,
        )
}

/**
 * Normalizes the shared probe filter. "all" must be explicit; an absent/blank
 * value is the safe default tab (WireGuard), never an accidental full sweep.
 */
internal fun normalizeProtonProbeFilter(protocolFilter: String): String {
    val filterKey = protocolFilter.trim().lowercase(Locale.ROOT)
    return filterKey.ifBlank { ProtonProtocol.WIREGUARD.key }
}

internal data class ProtonConfigSelection(
    val tag: String,
    val protocolFilter: String,
)

/**
 * Resolves a UI server selection to one atomic persisted tag/protocol pair. A concrete row's
 * protocol always wins over the tab's stale filter; Auto carries the selected protocol tab.
 */
internal fun resolveProtonConfigSelection(
    servers: List<ProtonServer>,
    requestedTag: String,
    requestedProtocolFilter: String?,
    currentProtocolFilter: String,
): ProtonConfigSelection {
    val tag = requestedTag.trim().ifBlank { ProtonConfigBuilder.AUTO_TAG }
    val current = normalizeStoredProtonProtocolFilter(currentProtocolFilter, ProtonProtocol.WIREGUARD.key)
    val requested = requestedProtocolFilter?.takeIf { it.isNotBlank() }
        ?.let { normalizeStoredProtonProtocolFilter(it, current) }
    val selectedServer = servers.firstOrNull { it.tag == tag }
    val filter = when {
        tag != ProtonConfigBuilder.AUTO_TAG && selectedServer != null -> selectedServer.protocol.key
        requested != null -> requested
        else -> current
    }
    return ProtonConfigSelection(tag = tag, protocolFilter = filter)
}

private fun normalizeStoredProtonProtocolFilter(raw: String, fallback: String): String {
    val normalized = raw.trim().lowercase(Locale.ROOT)
    if (normalized == "all" || ProtonProtocol.entries.any { it.key == normalized }) return normalized
    val normalizedFallback = fallback.trim().lowercase(Locale.ROOT)
    return if (normalizedFallback == "all" || ProtonProtocol.entries.any { it.key == normalizedFallback }) {
        normalizedFallback
    } else {
        ProtonProtocol.WIREGUARD.key
    }
}

/** Strict protocol filter shared by the live probe path, progress UI, and unit tests. */
internal fun matchesProtonProbeFilter(server: ProtonServer, protocolFilter: String): Boolean {
    val filterKey = normalizeProtonProbeFilter(protocolFilter)
    return filterKey == "all" || server.protocol.key == filterKey
}

internal fun selectProtonProbeTargets(
    allServers: List<ProtonServer>,
    protocolFilter: String,
): List<ProtonServer> = allServers.filter { matchesProtonProbeFilter(it, protocolFilter) }

/**
 * Connection ordering shared by Auto selection and backup candidates. Auto/IPv6 modes are
 * IPv6-first by contract; a fast historical IPv4 probe must not push the only usable IPv6
 * endpoints past the small backup window on networks that blackhole Proton IPv4 data.
 */
internal fun rankProtonServersForConnection(
    servers: List<ProtonServer>,
    ipMode: String,
    lastWorkingTag: String,
    preferredCountries: List<String>,
): List<ProtonServer> {
    val preferIpv6 = !ipMode.equals("ipv4", ignoreCase = true)
    return servers.sortedWith(
        compareBy<ProtonServer>(
            { if (preferIpv6 && it.entryIpv6.isNotBlank()) 0 else 1 },
            { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
            { if (it.delayMs > 0 && it.consecutiveFailures == 0) it.delayMs else Int.MAX_VALUE },
            { if (lastWorkingTag.isNotBlank() && it.tag == lastWorkingTag) 0 else 1 },
            {
                val rank = preferredCountries.indexOf(it.countryCode.uppercase(Locale.ROOT))
                if (rank >= 0) rank else Int.MAX_VALUE
            },
            { it.loadPercent },
        )
    )
}

/**
 * Orders an Auto candidate set by measured endpoint RTT first, then the last-known-good
 * status and stable Proton metadata. In the explicit WireGuard tab retain IPv6-first policy;
 * for `all` the measured RTT compares the actual selected protocols in one shared set.
 */
internal fun rankProtonServersForAuto(
    servers: List<ProtonServer>,
    protocolFilter: String,
    ipMode: String,
    lastWorkingTag: String,
    preferredCountries: List<String>,
): List<ProtonServer> {
    val filter = normalizeProtonProbeFilter(protocolFilter)
    if (filter == ProtonProtocol.WIREGUARD.key) {
        return rankProtonServersForConnection(servers, ipMode, lastWorkingTag, preferredCountries)
    }
    val protocolPreference = mapOf(
        ProtonProtocol.WIREGUARD to 0,
        ProtonProtocol.OPENVPN_TCP to 1,
        ProtonProtocol.OPENVPN_UDP to 2,
    )
    return servers.sortedWith(
        compareBy<ProtonServer>(
            { if (it.consecutiveFailures > 0) 2 else if (it.delayMs > 0) 0 else 1 },
            { if (it.delayMs > 0 && it.consecutiveFailures == 0) it.delayMs else Int.MAX_VALUE },
            { protocolPreference[it.protocol] ?: Int.MAX_VALUE },
            { if (it.tag == lastWorkingTag) 0 else 1 },
            {
                val rank = preferredCountries.indexOf(it.countryCode.uppercase(Locale.ROOT))
                if (rank >= 0) rank else Int.MAX_VALUE
            },
            { it.loadPercent },
        )
    )
}

data class ProtonAccountSummary(
    val id: String,
    val email: String,
)

data class ProtonUiState(
    val certUsedDefaults: Boolean = false,
    val isLoggedIn: Boolean = false,
    val isSyncing: Boolean = false,
    val accountHint: String = "",
    val accountEmail: String = "",
    val accounts: List<ProtonAccountSummary> = emptyList(),
    val activeAccountId: String = "",
    val serverCount: Int = 0,
    val wgReadyCount: Int = 0,
    val ipv6ReadyCount: Int = 0,
    val ovpnUdpCount: Int = 0,
    val ovpnTcpCount: Int = 0,
    val ovpnReadyCount: Int = 0,
    val countryCount: Int = 0,
    val openVpnUsername: String = "",
    val openVpnPassword: String = "",
    val hasRealOvpnCert: Boolean = false,
    val lastSyncEpochMs: Long = 0L,
    val lastError: String? = null,
    val lastStatus: String = "",
)

/**
 * Pure-Kotlin helpers for Proton VPN API parsing, full multi-protocol expansion
 * (`WireGuard`, `OpenVPN UDP`, `OpenVPN TCP`), WireGuard `.conf` synthesis, OpenVPN `.ovpn`
 * profile synthesis with real CA/TLS-crypt blocks, and imported config auto-detection.
 */
object ProtonConfigBuilder {

    const val AUTO_TAG = "auto"
    const val PROTON_DEFAULT_DNS = "10.2.0.1"
    const val PROTON_DEFAULT_WG_PORT = 51820

    private val COUNTRY_NAMES = mapOf(
        "AE" to "UAE", "AL" to "Albania", "AR" to "Argentina", "AT" to "Austria",
        "AU" to "Australia", "AZ" to "Azerbaijan", "BA" to "Bosnia", "BE" to "Belgium",
        "BG" to "Bulgaria", "BR" to "Brazil", "CA" to "Canada", "CH" to "Switzerland",
        "CL" to "Chile", "CO" to "Colombia", "CR" to "Costa Rica", "CY" to "Cyprus",
        "CZ" to "Czechia", "DE" to "Germany", "DK" to "Denmark", "EC" to "Ecuador",
        "EE" to "Estonia", "EG" to "Egypt", "ES" to "Spain", "FI" to "Finland",
        "FR" to "France", "GB" to "United Kingdom", "GE" to "Georgia", "GR" to "Greece",
        "HK" to "Hong Kong", "HR" to "Croatia", "HU" to "Hungary", "ID" to "Indonesia",
        "IE" to "Ireland", "IL" to "Israel", "IN" to "India", "IS" to "Iceland",
        "IT" to "Italy", "JP" to "Japan", "KR" to "South Korea", "LT" to "Lithuania",
        "LU" to "Luxembourg", "LV" to "Latvia", "MD" to "Moldova", "ME" to "Montenegro",
        "MK" to "North Macedonia", "MX" to "Mexico", "MY" to "Malaysia", "NG" to "Nigeria",
        "NL" to "Netherlands", "NO" to "Norway", "NZ" to "New Zealand", "PE" to "Peru",
        "PH" to "Philippines", "PK" to "Pakistan", "PL" to "Poland", "PT" to "Portugal",
        "RO" to "Romania", "RS" to "Serbia", "SE" to "Sweden", "SG" to "Singapore",
        "SI" to "Slovenia", "SK" to "Slovakia", "TH" to "Thailand", "TR" to "Turkey",
        "TW" to "Taiwan", "UA" to "Ukraine", "UK" to "United Kingdom", "US" to "United States",
        "VN" to "Vietnam", "ZA" to "South Africa",
    )

    fun resolveDnsList(policy: GlobalVpnPolicy): List<String> {
        val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
        return when (mode) {
            DnsMode.IPV4, DnsMode.IPV6 -> {
                if (endpoints.isNotEmpty()) endpoints else listOf(PROTON_DEFAULT_DNS)
            }
            // WireGuard `[Interface] DNS` accepts numeric IPv4/IPv6 only — never DoT/DoH URLs.
            // Settings UI locks DoT/DoH while Proton is selected; fall back honestly to Proton's resolver.
            DnsMode.DOH, DnsMode.DOT, DnsMode.AUTO -> listOf(PROTON_DEFAULT_DNS)
        }
    }

    /**
     * Expands every Proton logical server from every country into real protocol-typed configs:
     *  - `WireGuard` (native in-app connection via `GoBackend`) whenever an X25519 key is present
     *  - `OpenVPN UDP` (complete `.ovpn` profile using Proton UDP ports `1194, 4569, 5060, 51820, 80`)
     *  - `OpenVPN TCP` (complete `.ovpn` profile using Proton TCP ports `443, 7770, 8443`)
     */
    fun expandAllProtocols(
        baseServers: List<ProtonServer>,
        previousByTag: Map<String, ProtonServer> = emptyMap(),
    ): List<ProtonServer> {
        val out = ArrayList<ProtonServer>(baseServers.size * 3)
        val seenTags = HashSet<String>(baseServers.size * 3)
        for (base in baseServers) {
            val slug = base.name.replace('#', '-').replace(' ', '_').replace(Regex("[^a-zA-Z0-9_-]"), "")
            val protocols = buildList {
                if (base.publicKey.isNotBlank()) add(ProtonProtocol.WIREGUARD)
                add(ProtonProtocol.OPENVPN_UDP)
                add(ProtonProtocol.OPENVPN_TCP)
            }
            for (proto in protocols) {
                val tag = when (proto) {
                    ProtonProtocol.WIREGUARD -> "wg_$slug"
                    ProtonProtocol.OPENVPN_UDP -> "ovpn_udp_$slug"
                    ProtonProtocol.OPENVPN_TCP -> "ovpn_tcp_$slug"
                }
                if (!seenTags.add(tag)) continue
                val prev = previousByTag[tag]
                out.add(
                    base.copy(
                        tag = tag,
                        protocol = proto,
                        ports = proto.defaultPorts,
                        delayMs = prev?.delayMs ?: base.delayMs,
                        consecutiveFailures = prev?.consecutiveFailures ?: base.consecutiveFailures,
                    )
                )
            }
        }
        return out.sortedWith(
            compareBy<ProtonServer>(
                { it.tier },
                { it.country },
                { it.city },
                { it.protocol.ordinal },
                { it.loadPercent },
            )
        )
    }

    /** Builds a full wg-quick `.conf` text consumable by `com.wireguard.config.Config.parse()`. */
    fun buildWireGuardConf(
        server: ProtonServer,
        session: ProtonSession,
        policy: GlobalVpnPolicy,
        mtu: Int,
        selfPackage: String = "",
        portOverride: Int? = null,
        endpointOverride: String? = null,
    ): String {
        if (server.isCustomImported && server.customWgConf.isNotBlank()) {
            return injectPolicyIntoCustomWg(server.customWgConf, policy, mtu, selfPackage)
        }
        val dnsList = resolveDnsList(policy)
        val excluded = if (selfPackage.isNotBlank()) policy.effectiveExcludedPackages(selfPackage) else emptySet()
        val keepalive = policy.protonSettings.persistentKeepaliveSec.coerceIn(0, 120)
        val wgPort = when {
            portOverride != null && portOverride > 0 -> portOverride
            server.protocol == ProtonProtocol.WIREGUARD ->
                server.ports.firstOrNull { it in ProtonSession.OFFICIAL_WG_PORTS } ?: PROTON_DEFAULT_WG_PORT
            else -> PROTON_DEFAULT_WG_PORT
        }
        val endpoint = endpointOverride?.takeIf { it.isNotBlank() } ?: "${server.entryIp.trim()}:$wgPort"
        // Always capture public IPv6 so traffic never leaks around the tunnel on dual-stack cellular lines.
        val allowedIps = if (policy.protonSettings.allowLan) {
            "$NON_LAN_ALLOWED_IPS_V4, 2000::/3"
        } else {
            "0.0.0.0/0, ::/0"
        }
        return buildString {
            appendLine("[Interface]")
            appendLine("# Aimobix Proton VPN (WireGuard) - ${server.name}")
            appendLine("PrivateKey = ${session.clientPrivateKey.trim()}")
            appendLine("Address = ${session.clientAddress.trim().ifBlank { "10.2.0.2/32" }}")
            appendLine("DNS = ${dnsList.joinToString(", ")}")
            appendLine("MTU = ${mtu.coerceIn(SpeedConfigProfile.MIN_VALID_MTU, SpeedConfigProfile.MAX_VALID_MTU)}")
            if (excluded.isNotEmpty()) {
                appendLine("ExcludedApplications = ${excluded.joinToString(", ")}")
            }
            appendLine()
            appendLine("[Peer]")
            appendLine("# ${server.name} (${server.countryCode})")
            appendLine("PublicKey = ${server.publicKey.trim()}")
            appendLine("AllowedIPs = $allowedIps")
            appendLine("Endpoint = $endpoint")
            if (keepalive > 0) {
                appendLine("PersistentKeepalive = $keepalive")
            }
        }
    }

    /** Public IPv4 space minus RFC1918 LANs (10/8, 172.16/12, 192.168/16), keeping Proton DNS 10.2.0.1/32 inside VPN. */
    const val NON_LAN_ALLOWED_IPS_V4 =
        "0.0.0.0/5, 8.0.0.0/7, 10.2.0.1/32, 11.0.0.0/8, 12.0.0.0/6, 16.0.0.0/4, 32.0.0.0/3, 64.0.0.0/2, " +
            "128.0.0.0/3, 160.0.0.0/5, 168.0.0.0/6, 172.0.0.0/12, 172.32.0.0/11, 172.64.0.0/10, 172.128.0.0/9, " +
            "173.0.0.0/8, 174.0.0.0/7, 176.0.0.0/4, 192.0.0.0/9, 192.128.0.0/11, 192.160.0.0/13, 192.169.0.0/16, " +
            "192.170.0.0/15, 192.172.0.0/14, 192.176.0.0/12, 192.192.0.0/10, 193.0.0.0/8, 194.0.0.0/7, 196.0.0.0/6, " +
            "200.0.0.0/5, 208.0.0.0/4"

    /** Patches DNS / MTU / ExcludedApplications cleanly into a user-imported `.conf`. */
    fun injectPolicyIntoCustomWg(
        rawConf: String,
        policy: GlobalVpnPolicy,
        mtu: Int,
        selfPackage: String = "",
    ): String {
        val excluded = if (selfPackage.isNotBlank()) policy.effectiveExcludedPackages(selfPackage) else emptySet()
        val hasCustomDns = DnsConfigHelper.activeEndpoints(policy.dnsConfig).first != DnsMode.AUTO
        val dnsOverride = if (hasCustomDns) resolveDnsList(policy).joinToString(", ") else null

        val lines = rawConf.lines()
        val out = mutableListOf<String>()
        var inInterface = false
        var wroteMtu = false
        var wroteExcluded = false
        var wroteDns = false

        for (raw in lines) {
            val trim = raw.trim()
            if (trim.equals("[Interface]", ignoreCase = true)) {
                inInterface = true
                out.add(raw)
                continue
            }
            if (trim.startsWith("[") && !trim.equals("[Interface]", ignoreCase = true)) {
                if (inInterface) {
                    if (!wroteMtu) out.add("MTU = ${mtu.coerceIn(1280, 1500)}")
                    if (!wroteExcluded && excluded.isNotEmpty()) out.add("ExcludedApplications = ${excluded.joinToString(", ")}")
                    if (!wroteDns && dnsOverride != null) out.add("DNS = $dnsOverride")
                }
                inInterface = false
                out.add(raw)
                continue
            }
            if (inInterface) {
                when {
                    trim.startsWith("MTU", ignoreCase = true) && trim.contains('=') -> {
                        out.add("MTU = ${mtu.coerceIn(1280, 1500)}")
                        wroteMtu = true
                    }
                    trim.startsWith("ExcludedApplications", ignoreCase = true) && trim.contains('=') -> {
                        if (excluded.isNotEmpty()) out.add("ExcludedApplications = ${excluded.joinToString(", ")}")
                        wroteExcluded = true
                    }
                    trim.startsWith("IncludedApplications", ignoreCase = true) && trim.contains('=') -> {
                        if (policy.appRoutingMode == AppRoutingMode.ALL_APPS && excluded.isEmpty()) out.add(raw)
                    }
                    trim.startsWith("DNS", ignoreCase = true) && trim.contains('=') && dnsOverride != null -> {
                        out.add("DNS = $dnsOverride")
                        wroteDns = true
                    }
                    else -> out.add(raw)
                }
            } else {
                out.add(raw)
            }
        }
        if (inInterface) {
            if (!wroteMtu) out.add("MTU = ${mtu.coerceIn(1280, 1500)}")
            if (!wroteExcluded && excluded.isNotEmpty()) out.add("ExcludedApplications = ${excluded.joinToString(", ")}")
            if (!wroteDns && dnsOverride != null) out.add("DNS = $dnsOverride")
        }
        return out.joinToString("\n")
    }

    /**
     * Returns the account OpenVPN username with Proton feature suffixes applied exactly once.
     * Proton's API username is the base credential; NetShield / Moderate NAT are encoded in
     * the username sent to the OpenVPN server, not just in the exported profile comments.
     */
    fun openVpnUsername(session: ProtonSession, settings: ProtonSettings): String {
        val base = session.openVpnUsername.trim()
        if (base.isBlank() || '+' in base) return base
        return buildString {
            append(base)
            when (settings.netShieldLevel) {
                1 -> append("+f1")
                in 2..Int.MAX_VALUE -> append("+f2")
            }
            if (settings.moderateNat) append("+nr")
        }
    }

    /**
     * Validates and lightly normalizes an official, server-specific Proton profile.
     * Never rewrites its remote addresses, ports, cipher, or embedded trust material.
     */
    fun prepareOfficialOpenVpnProfile(rawProfile: String, protocol: ProtonProtocol): String? {
        if (rawProfile.isBlank() || rawProfile.length > 512_000 || rawProfile.any { it.code == 0 }) return null
        if (protocol != ProtonProtocol.OPENVPN_UDP && protocol != ProtonProtocol.OPENVPN_TCP) return null
        val lines = rawProfile.lines()
        val directives = lines.map { it.substringBefore('#').substringBefore(';').trim() }
        val protoValues = directives.mapNotNull { directive ->
            val parts = directive.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (parts.firstOrNull()?.equals("proto", ignoreCase = true) == true) {
                parts.getOrNull(1)?.lowercase(Locale.ROOT)
            } else {
                null
            }
        }
        val allowedProtos = when (protocol) {
            ProtonProtocol.OPENVPN_UDP -> setOf("udp", "udp4", "udp6")
            ProtonProtocol.OPENVPN_TCP -> setOf("tcp", "tcp-client", "tcp4", "tcp4-client", "tcp6", "tcp6-client")
            else -> emptySet()
        }
        val hasClient = directives.any { it.equals("client", ignoreCase = true) }
        val hasRemote = directives.any { directive ->
            val parts = directive.split(Regex("\\s+")).filter { it.isNotBlank() }
            parts.size >= 2 && parts[0].equals("remote", ignoreCase = true) && parts[1].isNotBlank()
        }
        val caBody = extractPemBlock(rawProfile, "ca")
        val hasCa = Regex(
            "-----BEGIN CERTIFICATE-----[\\s\\S]+?-----END CERTIFICATE-----",
        ).containsMatchIn(caBody)
        if (!hasClient || !hasRemote || !hasCa || protoValues.isEmpty() || protoValues.any { it !in allowedProtos }) {
            return null
        }

        val output = mutableListOf<String>()
        var insertedAuth = false
        for (line in lines) {
            val directive = line.substringBefore('#').substringBefore(';').trim()
            val name = directive.split(Regex("\\s+"), limit = 2).firstOrNull()
            if (name.equals("auth-user-pass", ignoreCase = true)) {
                if (!insertedAuth) output += "auth-user-pass"
                insertedAuth = true
                continue
            }
            output += line
            if (!insertedAuth && directive.equals("client", ignoreCase = true)) {
                output += "auth-user-pass"
                insertedAuth = true
            }
        }
        if (!output.any { it.trim().equals("remote-cert-tls server", ignoreCase = true) } &&
            output.none { it.trim().startsWith("verify-x509-name", ignoreCase = true) }
        ) {
            output += "remote-cert-tls server"
        }
        // OpenVPN3's default server-poll-timeout is 10s PER remote entry. On networks that
        // blackhole some Proton OpenVPN endpoints, a 5-entry profile would burn its whole
        // connect budget before reaching a reachable entry — rotate in 8s instead so every
        // remote gets tried inside the handshake window.
        if (output.none { it.trim().startsWith("server-poll-timeout", ignoreCase = true) }) {
            output += "server-poll-timeout 8"
        }
        return output.joinToString("\n").trimEnd() + "\n"
    }

    /** Number of remote directives, used to budget a real handshake/failover window. */
    fun openVpnRemoteCount(profile: String): Int = profile.lineSequence().count { line ->
        val directive = line.substringBefore('#').substringBefore(';').trim()
        directive.split(Regex("\\s+"), limit = 2).firstOrNull()
            .equals("remote", ignoreCase = true)
    }.coerceAtLeast(1)

    /**
     * Generates a compatibility OpenVPN profile for export when no official profile is available.
     * Live connections use [prepareOfficialOpenVpnProfile] on Proton's server-specific API output.
     */
    fun buildOpenVpnProfile(
        server: ProtonServer,
        settings: ProtonSettings,
        session: ProtonSession = ProtonSession(),
    ): String {
        if (server.isCustomImported && server.customOvpnConf.isNotBlank()) return server.customOvpnConf
        val isTcp = server.protocol == ProtonProtocol.OPENVPN_TCP
        val protoLine = if (isTcp) "tcp-client" else "udp"
        val ports = if (isTcp) ProtonProtocol.OPENVPN_TCP.defaultPorts else ProtonProtocol.OPENVPN_UDP.defaultPorts
        // Prefer the service hostname (official configs use `remote <domain>`): a bare
        // EntryIP hosts the WireGuard entry, not the OpenVPN service, so dialling it can
        // time out every remote. Fall back to the entry IP only when no domain exists.
        val remoteIp = server.domain.ifBlank { server.entryIp }
        val baseUser = session.openVpnUsername.trim()
        val effectiveUser = openVpnUsername(session, settings)
        val suffix = effectiveUser.removePrefix(baseUser)
        val effectiveUserHint = when {
            baseUser.isEmpty() -> "(copy exact OpenVPN username from account.protonvpn.com)"
            else -> effectiveUser
        }

        return buildString {
            appendLine("# Aimobix Proton VPN - ${server.name} (${server.country}) [${if (isTcp) "OpenVPN TCP" else "OpenVPN UDP"}]")
            if (session.accountEmail.isNotBlank()) {
                appendLine("# Account Email: ${session.accountEmail}")
            }
            if (baseUser.isNotEmpty()) {
                appendLine("# Exact OpenVPN Username (raw from Proton API): $baseUser")
                if (suffix.isNotEmpty()) {
                    appendLine("# Optional Proton Feature Suffix Applied: $effectiveUserHint")
                }
            } else {
                appendLine("# OpenVPN Username: $effectiveUserHint")
            }
            if (session.openVpnPassword.isNotBlank()) {
                appendLine("# OpenVPN Password: exact value available in Aimobix Account card")
            } else {
                appendLine("# OpenVPN Password: copy from account.protonvpn.com/account-password")
            }
            appendLine("client")
            appendLine("dev tun")
            // Default routes must exist even when the server does not push them: without
            // this the TUN comes up and every probe still egresses on the real uplink
            // (exit IP stays the ISP's) — exactly the "connected but no real traffic" failure.
            appendLine("redirect-gateway def1")
            appendLine("proto $protoLine")
            for (p in ports) {
                appendLine("remote $remoteIp $p")
            }
            appendLine("remote-random")
            appendLine("resolv-retry infinite")
            appendLine("nobind")
            appendLine("persist-key")
            appendLine("persist-tun")
            appendLine("cipher AES-256-GCM")
            appendLine("data-ciphers AES-256-GCM:CHACHA20-POLY1305")
            appendLine("auth SHA512")
            appendLine("remote-cert-tls server")
            appendLine("setenv CLIENT_CERT 0")
            appendLine("tun-mtu ${if (isTcp) 1420 else 1400}")
            appendLine("mssfix ${if (isTcp) 1380 else 1360}")
            appendLine("reneg-sec 0")
            appendLine("verb 3")
            appendLine("auth-user-pass")
            if (session.ovpnCaCertPem.isNotBlank()) {
                appendLine("<ca>")
                appendLine(session.ovpnCaCertPem.trim())
                appendLine("</ca>")
            }
            if (session.ovpnTlsCryptPem.isNotBlank()) {
                appendLine("<tls-crypt>")
                appendLine(session.ovpnTlsCryptPem.trim())
                appendLine("</tls-crypt>")
            }
        }
    }

    /** Extracts a PEM block (`<ca>...</ca>`, `<tls-crypt>...</tls-crypt>`, etc.) from a live Proton `.ovpn`. */
    fun extractPemBlock(ovpnText: String, tagName: String): String {
        val m = Regex("<$tagName>\\s*([\\s\\S]*?)\\s*</$tagName>", RegexOption.IGNORE_CASE).find(ovpnText) ?: return ""
        return m.groupValues[1].trim()
    }

    /** Parses ANY user-imported or WebView-downloaded WireGuard `.conf` OR OpenVPN `.ovpn` (UDP/TCP). */
    fun parseCustomConfig(label: String, rawText: String): ProtonServer? {
        parseCustomWgConfig(label, rawText)?.let { return it }
        return parseCustomOvpnConfig(label, rawText)
    }

    /** Parses a user-imported WireGuard `.conf` file into a [ProtonServer] item. */
    fun parseCustomWgConfig(label: String, rawConf: String): ProtonServer? {
        val hasPriv = Regex("(?im)^\\s*PrivateKey\\s*=\\s*\\S+").containsMatchIn(rawConf)
        val hasPub = Regex("(?im)^\\s*PublicKey\\s*=\\s*\\S+").containsMatchIn(rawConf)
        val endpoint = Regex("(?im)^\\s*Endpoint\\s*=\\s*([^\\s]+)").find(rawConf)?.groupValues?.getOrNull(1).orEmpty()
        if (!hasPriv || !hasPub || endpoint.isBlank()) return null
        val host = endpoint.substringBeforeLast(':').trim('[', ']')
        val port = endpoint.substringAfterLast(':', "").toIntOrNull() ?: PROTON_DEFAULT_WG_PORT
        val pubKey = Regex("(?im)^\\s*PublicKey\\s*=\\s*(\\S+)").find(rawConf)?.groupValues?.getOrNull(1).orEmpty()
        val ccGuess = guessCountryCode(label)
        val cleanName = label.removeSuffix(".conf").ifBlank { "Imported WireGuard" }
        val safeId = cleanName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "custom" }
        return ProtonServer(
            tag = "wg_custom_${safeId}_${System.currentTimeMillis() % 10000}",
            name = cleanName,
            countryCode = ccGuess,
            country = if (ccGuess.isNotBlank()) countryNameFor(ccGuess) else "Imported",
            city = cleanName.take(28),
            entryIp = host,
            exitIp = host,
            publicKey = pubKey,
            protocol = ProtonProtocol.WIREGUARD,
            ports = listOf(port),
            isCustomImported = true,
            customWgConf = rawConf.trim(),
        )
    }

    /** Parses a user-imported or WebView-downloaded OpenVPN `.ovpn` file (auto-detects UDP vs TCP!). */
    fun parseCustomOvpnConfig(label: String, rawOvpn: String): ProtonServer? {
        val remoteMatch = Regex("(?im)^\\s*remote\\s+([^\\s]+)(?:\\s+(\\d+))?").find(rawOvpn) ?: return null
        val isOpenVpn = rawOvpn.contains("client", ignoreCase = true) ||
            rawOvpn.contains("<ca>", ignoreCase = true) ||
            rawOvpn.contains("dev tun", ignoreCase = true)
        if (!isOpenVpn) return null
        val host = remoteMatch.groupValues[1].trim()
        val firstPort = remoteMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: 1194
        val protoLine = Regex("(?im)^\\s*proto\\s+([^\\s]+)").find(rawOvpn)?.groupValues?.getOrNull(1).orEmpty()
        val isTcp = protoLine.contains("tcp", ignoreCase = true) ||
            label.contains(".tcp.", ignoreCase = true) ||
            label.contains("_tcp", ignoreCase = true) ||
            firstPort == 443 || firstPort == 8443 || firstPort == 7770
        val protocol = if (isTcp) ProtonProtocol.OPENVPN_TCP else ProtonProtocol.OPENVPN_UDP
        val ccGuess = guessCountryCode(label)
        val cleanName = label.removeSuffix(".ovpn").ifBlank { "Imported OpenVPN" }
        val safeId = cleanName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "ovpn" }
        val prefix = if (isTcp) "ovpn_tcp_custom" else "ovpn_udp_custom"
        return ProtonServer(
            tag = "${prefix}_${safeId}_${System.currentTimeMillis() % 10000}",
            name = cleanName,
            countryCode = ccGuess,
            country = if (ccGuess.isNotBlank()) countryNameFor(ccGuess) else "Imported",
            city = cleanName.take(28),
            entryIp = host,
            exitIp = host,
            publicKey = "",
            protocol = protocol,
            ports = listOf(firstPort),
            isCustomImported = true,
            customOvpnConf = rawOvpn.trim(),
        )
    }

    private fun guessCountryCode(label: String): String {
        val m = Regex("(?:^|[\\W_])([a-zA-Z]{2})(?:[-_#.]\\d|\\.(?:udp|tcp|conf|ovpn))").find(label)
            ?: return ""
        val code = m.groupValues[1].uppercase(Locale.US)
        return if (COUNTRY_NAMES.containsKey(code)) code else ""
    }

    fun countryNameFor(code: String): String {
        val up = code.trim().uppercase(Locale.US)
        return COUNTRY_NAMES[up] ?: up
    }

    /**
     * Strictly extracts exact Proton OpenVPN credentials (`VPN.Name`, `VPN.Password`, `VPN.MaxTier`)
     * from the top-level fields of the `"VPN": { ... }` object inside `/api/vpn/v2` (or `/api/vpn/v1`).
     * Never scans outside `"VPN"` and never fabricates, guesses, or alters credentials.
     */
    fun parseVpnInfoJson(rawJson: String): Triple<String, String, Int>? {
        if (rawJson.isBlank()) return null
        val vpnObj = extractDirectObjectForKey(rawJson, "VPN") ?: return null
        val fields = parseTopLevelJsonFields(vpnObj)
        val name = fields["Name"]?.trim().orEmpty()
        val pass = fields["Password"].orEmpty() // preserve exact characters including whitespace if any
        val maxTier = fields["MaxTier"]?.toIntOrNull() ?: 0
        // Reject implausible non-credential values (must come verbatim from Proton's VPN object).
        val safeName = if (name.contains('@') || name.contains(' ')) "" else name
        return if (safeName.isNotBlank() || pass.isNotBlank()) Triple(safeName, pass, maxTier) else null
    }

    /**
     * Parses Proton's `/api/vpn/v1/logicals` (or `/api/vpn/logicals`) JSON using pure Kotlin (JVM test safe).
     * Filters strictly to servers matching the account's actual Proton app tier (`tier <= maxTier`),
     * excluding offline nodes, SecureCore double-hop routes, and Tor-only nodes by default.
     */
    fun parseLogicalsJson(
        rawJson: String,
        freeOnly: Boolean = false,
        hideHighLoad: Boolean = false,
        maxTier: Int? = null,
        excludeSecureCore: Boolean = false,
        excludeTor: Boolean = false,
    ): List<ProtonServer> {
        if (rawJson.isBlank() || !rawJson.contains("LogicalServers")) return emptyList()
        val arrStart = rawJson.indexOf("[", rawJson.indexOf("LogicalServers"))
        if (arrStart < 0) return emptyList()
        val objects = splitObjectsInArray(rawJson, arrStart)
        val result = ArrayList<ProtonServer>(objects.size)
        for (obj in objects) {
            val status = extractInt(obj, "Status", 1)
            if (status == 0) continue
            val tier = extractInt(obj, "Tier", 0)
            if (freeOnly && tier > 0) continue
            if (maxTier != null && tier > maxTier) continue
            val features = extractInt(obj, "Features", 0)
            if (excludeSecureCore && (features and 1) != 0) continue
            if (excludeTor && (features and 2) != 0) continue
            val load = extractInt(obj, "Load", 50)
            if (hideHighLoad && load > 80) continue
            val name = extractString(obj, "Name") ?: continue
            val logicalId = extractString(obj, "ID").orEmpty()
            val exitCountry = extractString(obj, "ExitCountry").orEmpty()
            val city = extractString(obj, "City").orEmpty()
            val domain = extractString(obj, "Domain").orEmpty()
            val score = extractDouble(obj, "Score", 99.0)

            val srvArrIdx = obj.indexOf("\"Servers\"")
            if (srvArrIdx < 0) continue
            val subStart = obj.indexOf('[', srvArrIdx)
            if (subStart < 0) continue
            val nodes = splitObjectsInArray(obj, subStart)
            // Strictly prefer online physical machines that ALSO advertise EntryIPv6 (for Proton Stealth over IPv6!).
            val usableNode = nodes.firstOrNull {
                extractInt(it, "Status", 1) != 0 &&
                    !extractString(it, "EntryIP").isNullOrBlank() &&
                    !extractString(it, "EntryIPv6").isNullOrBlank() &&
                    !extractString(it, "X25519PublicKey").isNullOrBlank()
            } ?: nodes.firstOrNull {
                extractInt(it, "Status", 1) != 0 &&
                    !extractString(it, "EntryIP").isNullOrBlank() &&
                    !extractString(it, "X25519PublicKey").isNullOrBlank()
            } ?: nodes.firstOrNull {
                extractInt(it, "Status", 1) != 0 && !extractString(it, "EntryIP").isNullOrBlank()
            } ?: continue

            val entryIp = extractString(usableNode, "EntryIP") ?: continue
            val entryIpv6 = extractString(usableNode, "EntryIPv6").orEmpty()
            val exitIp = extractString(usableNode, "ExitIP") ?: entryIp
            val pubKey = extractString(usableNode, "X25519PublicKey").orEmpty()

            result.add(
                ProtonServer(
                    tag = "proton_${name.replace('#', '-').replace(' ', '_')}",
                    name = name,
                    countryCode = exitCountry.uppercase(Locale.US),
                    country = countryNameFor(exitCountry),
                    city = city.ifBlank { name },
                    entryIp = entryIp,
                    entryIpv6 = entryIpv6,
                    exitIp = exitIp,
                    publicKey = pubKey,
                    domain = domain,
                    logicalId = logicalId,
                    protocol = ProtonProtocol.WIREGUARD,
                    ports = ProtonProtocol.WIREGUARD.defaultPorts,
                    loadPercent = load,
                    score = score,
                    tier = tier,
                    features = features,
                )
            )
        }
        return result.sortedWith(compareBy<ProtonServer>({ it.tier }, { it.country }, { it.score }, { it.loadPercent }))
    }

    private fun splitObjectsInArray(json: String, arrayStart: Int): List<String> {
        val out = mutableListOf<String>()
        var i = arrayStart + 1
        var inStr = false
        var objDepth = 0
        var arrDepth = 1
        var objStart = -1
        while (i < json.length && arrDepth > 0) {
            val c = json[i]
            if (inStr) {
                if (c == '\\') i++
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '[' -> arrDepth++
                    ']' -> {
                        arrDepth--
                        if (arrDepth == 0) break
                    }
                    '{' -> {
                        if (arrDepth == 1 && objDepth == 0) objStart = i
                        objDepth++
                    }
                    '}' -> {
                        objDepth--
                        if (arrDepth == 1 && objDepth == 0 && objStart >= 0) {
                            out.add(json.substring(objStart, i + 1))
                            objStart = -1
                        }
                    }
                }
            }
            i++
        }
        return out
    }

    private fun extractString(json: String, key: String): String? {
        val m = Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").find(json) ?: return null
        return unescapeJsonString(m.groupValues[1])
    }

    private fun extractInt(json: String, key: String, default: Int): Int {
        val m = Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(json) ?: return default
        return m.groupValues[1].toIntOrNull() ?: default
    }

    private fun extractDouble(json: String, key: String, default: Double): Double {
        val m = Regex("\"$key\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").find(json) ?: return default
        return m.groupValues[1].toDoubleOrNull() ?: default
    }

    /** Finds a direct top-level object value (`{ ... }`) for [key] inside a JSON object string. */
    private fun extractDirectObjectForKey(json: String, key: String): String? {
        val n = json.length
        var i = 0
        while (i < n && json[i].isWhitespace()) i++
        if (i >= n || json[i] != '{') return null
        i++
        var depth = 1
        while (i < n && depth > 0) {
            i = skipWhitespace(json, i)
            if (i >= n) break
            val c = json[i]
            if (depth == 1 && c == '"') {
                val (fieldName, afterKey) = readJsonString(json, i) ?: return null
                var p = skipWhitespace(json, afterKey)
                if (p < n && json[p] == ':') {
                    p = skipWhitespace(json, p + 1)
                    if (fieldName == key && p < n && json[p] == '{') {
                        val end = findMatchingBrace(json, p) ?: return null
                        return json.substring(p, end + 1)
                    }
                    i = p
                    continue
                }
                i = afterKey
                continue
            }
            when (c) {
                '"' -> i = (readJsonString(json, i)?.second ?: (i + 1))
                '{' -> { depth++; i++ }
                '}' -> { depth--; i++ }
                else -> i++
            }
        }
        return null
    }

    /** Parses ONLY depth-1 scalar string/number fields from a JSON object string (never descends into nested objects/arrays). */
    private fun parseTopLevelJsonFields(objJson: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val n = objJson.length
        var i = skipWhitespace(objJson, 0)
        if (i >= n || objJson[i] != '{') return out
        i++
        while (i < n) {
            i = skipWhitespace(objJson, i)
            if (i >= n || objJson[i] == '}') break
            if (objJson[i] == ',') { i++; continue }
            if (objJson[i] != '"') break
            val (key, afterKey) = readJsonString(objJson, i) ?: break
            var p = skipWhitespace(objJson, afterKey)
            if (p >= n || objJson[p] != ':') break
            p = skipWhitespace(objJson, p + 1)
            if (p >= n) break
            when (objJson[p]) {
                '"' -> {
                    val (valStr, afterVal) = readJsonString(objJson, p) ?: break
                    out[key] = valStr
                    i = afterVal
                }
                '{' -> i = (findMatchingBrace(objJson, p)?.plus(1)) ?: break
                '[' -> i = (findMatchingBracket(objJson, p)?.plus(1)) ?: break
                else -> {
                    val start = p
                    while (p < n && objJson[p] != ',' && objJson[p] != '}') p++
                    out[key] = objJson.substring(start, p).trim()
                    i = p
                }
            }
        }
        return out
    }

    private fun skipWhitespace(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }

    private fun findMatchingBrace(s: String, openIdx: Int): Int? = findMatchingDelim(s, openIdx, '{', '}')
    private fun findMatchingBracket(s: String, openIdx: Int): Int? = findMatchingDelim(s, openIdx, '[', ']')

    private fun findMatchingDelim(s: String, openIdx: Int, open: Char, close: Char): Int? {
        var depth = 0
        var inStr = false
        var i = openIdx
        while (i < s.length) {
            val c = s[i]
            if (inStr) {
                if (c == '\\') i++
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return null
    }

    private fun readJsonString(s: String, quoteIdx: Int): Pair<String, Int>? {
        if (quoteIdx >= s.length || s[quoteIdx] != '"') return null
        val raw = StringBuilder()
        var i = quoteIdx + 1
        while (i < s.length) {
            val c = s[i]
            if (c == '\\') {
                if (i + 1 >= s.length) return null
                raw.append('\\').append(s[i + 1])
                i += 2
            } else if (c == '"') {
                return unescapeJsonString(raw.toString()) to (i + 1)
            } else {
                raw.append(c)
                i++
            }
        }
        return null
    }

    private fun unescapeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 6 <= raw.length) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) { sb.append(code.toChar()); i += 6 }
                            else { sb.append("\\u"); i += 2 }
                        } else { sb.append("\\u"); i += 2 }
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }
}
