package io.aimobix.vpn.engine

import io.aimobix.vpn.model.AppRoutingMode
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.model.ServerConfigItem
import java.util.Locale

data class ProtonSession(
    val uid: String = "",
    val authToken: String = "",
    val sessionId: String = "",
    val appVersion: String = DEFAULT_WEB_APP_VERSION,
    val clientPrivateKey: String = "",
    val clientPublicKey: String = "",
    val clientAddress: String = "10.2.0.2/32",
    val deviceName: String = "Aimobix-Android",
    val accountEmail: String = "",
    val fetchedAtEpochMs: Long = 0L,
    val certificateId: String = "",
) {
    val isLoggedIn: Boolean get() = uid.isNotBlank() && authToken.isNotBlank()
    val hasKeyPair: Boolean get() = clientPrivateKey.isNotBlank() && clientPublicKey.isNotBlank()

    companion object {
        const val DEFAULT_WEB_APP_VERSION = "web-vpn-settings@5.0.2.0"
    }
}

data class ProtonServer(
    val tag: String,
    val name: String,
    val countryCode: String,
    val country: String,
    val city: String,
    val entryIp: String,
    val exitIp: String,
    val publicKey: String,
    val domain: String = "",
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

    fun toConfigItem(selectedTag: String, isTesting: Boolean): ServerConfigItem =
        ServerConfigItem(
            tag = tag,
            type = if (customOvpnConf.isNotBlank() && customWgConf.isBlank() && publicKey.isBlank()) "openvpn" else "wireguard",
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
            protocolBadge = if (customOvpnConf.isNotBlank() && publicKey.isBlank() && customWgConf.isBlank()) "OVPN" else "WG+OVPN",
            canExportOvpn = true,
        )
}

data class ProtonUiState(
    val isLoggedIn: Boolean = false,
    val isSyncing: Boolean = false,
    val accountHint: String = "",
    val serverCount: Int = 0,
    val wgReadyCount: Int = 0,
    val ovpnReadyCount: Int = 0,
    val lastSyncEpochMs: Long = 0L,
    val lastError: String? = null,
    val lastStatus: String = "",
)

/**
 * Pure-Kotlin helpers for Proton VPN API parsing, WireGuard `.conf` synthesis,
 * and OpenVPN `.ovpn` profile synthesis (100% unit-testable on JVM).
 */
object ProtonConfigBuilder {

    const val AUTO_TAG = "auto"
    const val PROTON_DEFAULT_DNS = "10.2.0.1"
    const val PROTON_DEFAULT_WG_PORT = 51820

    private val COUNTRY_NAMES = mapOf(
        "NL" to "Netherlands", "US" to "United States", "JP" to "Japan",
        "DE" to "Germany", "CH" to "Switzerland", "SE" to "Sweden",
        "NO" to "Norway", "FR" to "France", "GB" to "United Kingdom",
        "UK" to "United Kingdom", "CA" to "Canada", "PL" to "Poland",
        "RO" to "Romania", "IT" to "Italy", "ES" to "Spain", "FI" to "Finland",
        "AT" to "Austria", "BE" to "Belgium", "SG" to "Singapore",
        "TR" to "Turkey", "AE" to "UAE", "MX" to "Mexico",
    )

    fun resolveDnsList(policy: GlobalVpnPolicy): List<String> {
        // 1. User picked an explicit IPv4 or IPv6 DNS in global Settings -> honor it directly.
        val (mode, endpoints) = DnsConfigHelper.activeEndpoints(policy.dnsConfig)
        if ((mode == DnsMode.IPV4 || mode == DnsMode.IPV6) && endpoints.isNotEmpty()) {
            return endpoints
        }
        // 2. Gaming Mode ON + AUTO DNS -> apply verified Iranian anti-sanction gaming DNS!
        if (policy.gamingMode) {
            val preset = DnsConfigHelper.gamingPresetById(policy.gamingDnsId)
            return listOf(preset.primary, preset.secondary).filter { it.isNotBlank() }
        }
        // 3. Block ads ON + AUTO DNS -> AdGuard DNS guarantees real filtering even on Proton Free!
        if (policy.blockAds) {
            return SpeedConfigProfile.ADGUARD_DNS_IPV4
        }
        // 4. Default Proton tunnel DNS
        return listOf(PROTON_DEFAULT_DNS)
    }

    /** Builds a full wg-quick `.conf` text consumable by `com.wireguard.config.Config.parse()`. */
    fun buildWireGuardConf(
        server: ProtonServer,
        session: ProtonSession,
        policy: GlobalVpnPolicy,
        mtu: Int,
        selfPackage: String = "",
    ): String {
        if (server.isCustomImported && server.customWgConf.isNotBlank()) {
            return injectPolicyIntoCustomWg(server.customWgConf, policy, mtu, selfPackage)
        }
        val dnsList = resolveDnsList(policy)
        val excluded = if (selfPackage.isNotBlank()) policy.effectiveExcludedPackages(selfPackage) else emptySet()
        val keepalive = when {
            policy.gamingMode -> 15
            policy.protonSettings.persistentKeepaliveSec in 10..120 -> policy.protonSettings.persistentKeepaliveSec
            else -> 0
        }
        return buildString {
            appendLine("[Interface]")
            appendLine("# Aimobix Proton VPN - ${server.name}")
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
            appendLine("AllowedIPs = 0.0.0.0/0")
            appendLine("Endpoint = ${server.entryIp.trim()}:$PROTON_DEFAULT_WG_PORT")
            if (keepalive > 0) {
                appendLine("PersistentKeepalive = $keepalive")
            }
        }
    }

    /** Patches DNS / MTU / ExcludedApplications / Keepalive cleanly into a user-imported `.conf`. */
    fun injectPolicyIntoCustomWg(
        rawConf: String,
        policy: GlobalVpnPolicy,
        mtu: Int,
        selfPackage: String = "",
    ): String {
        val excluded = if (selfPackage.isNotBlank()) policy.effectiveExcludedPackages(selfPackage) else emptySet()
        val hasCustomDns = DnsConfigHelper.activeEndpoints(policy.dnsConfig).first.let {
            it == DnsMode.IPV4 || it == DnsMode.IPV6
        } || policy.blockAds || policy.gamingMode
        val dnsOverride = if (hasCustomDns) resolveDnsList(policy).joinToString(", ") else null

        val lines = rawConf.lines().toMutableList()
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
                        // Drop IncludedApplications when user uses Aimobix global Split Tunnel exclude list.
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

    /** Generates a standard Proton-compatible OpenVPN `.ovpn` client profile for download/export. */
    fun buildOpenVpnProfile(
        server: ProtonServer,
        settings: ProtonSettings,
    ): String {
        if (server.isCustomImported && server.customOvpnConf.isNotBlank()) return server.customOvpnConf
        val remoteIp = server.entryIp.ifBlank { server.domain }
        return buildString {
            appendLine("# Aimobix Proton VPN OpenVPN Profile - ${server.name} (${server.countryCode})")
            appendLine("# Note: Use your Proton OpenVPN/IKEv2 username (+f2/+nr/+pm) from account.protonvpn.com")
            appendLine("client")
            appendLine("dev tun")
            appendLine("proto udp")
            appendLine("remote $remoteIp 1194")
            appendLine("remote $remoteIp 4569")
            appendLine("remote $remoteIp 5060")
            appendLine("remote $remoteIp 51820")
            appendLine("resolv-retry infinite")
            appendLine("nobind")
            appendLine("persist-key")
            appendLine("persist-tun")
            appendLine("cipher AES-256-GCM")
            appendLine("auth SHA512")
            appendLine("remote-cert-tls server")
            appendLine("setenv CLIENT_CERT 0")
            appendLine("tun-mtu 1400")
            appendLine("mssfix 1360")
            appendLine("reneg-sec 0")
            appendLine("verb 3")
            appendLine("auth-user-pass")
            appendLine("# Suggested suffixes: NetShield=${settings.netShieldLevel}, ModerateNAT=${settings.moderateNat}")
        }
    }

    /** Parses a user-imported WireGuard `.conf` file into a [ProtonServer] item. */
    fun parseCustomWgConfig(label: String, rawConf: String): ProtonServer? {
        val hasPriv = Regex("(?im)^\\s*PrivateKey\\s*=\\s*\\S+").containsMatchIn(rawConf)
        val hasPub = Regex("(?im)^\\s*PublicKey\\s*=\\s*\\S+").containsMatchIn(rawConf)
        val endpoint = Regex("(?im)^\\s*Endpoint\\s*=\\s*([^\\s]+)").find(rawConf)?.groupValues?.getOrNull(1).orEmpty()
        if (!hasPriv || !hasPub || endpoint.isBlank()) return null
        val host = endpoint.substringBeforeLast(':').trim('[', ']')
        val pubKey = Regex("(?im)^\\s*PublicKey\\s*=\\s*(\\S+)").find(rawConf)?.groupValues?.getOrNull(1).orEmpty()
        val safeId = label.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "custom" }
        return ProtonServer(
            tag = "wg_custom_${safeId}_${System.currentTimeMillis() % 10000}",
            name = label.removeSuffix(".conf").ifBlank { "Imported WireGuard" },
            countryCode = "",
            country = "Imported",
            city = label.removeSuffix(".conf").take(26),
            entryIp = host,
            exitIp = host,
            publicKey = pubKey,
            isCustomImported = true,
            customWgConf = rawConf.trim(),
        )
    }

    /** Extracts a country name cleanly from ISO code when API returns null. */
    fun countryNameFor(code: String): String {
        val up = code.trim().uppercase(Locale.US)
        return COUNTRY_NAMES[up] ?: up
    }

    /** Parses Proton's `/api/vpn/logicals` JSON using pure Kotlin string matching (JVM test safe). */
    fun parseLogicalsJson(rawJson: String, freeOnly: Boolean = false, hideHighLoad: Boolean = false): List<ProtonServer> {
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
            val load = extractInt(obj, "Load", 50)
            if (hideHighLoad && load > 80) continue
            val name = extractString(obj, "Name") ?: continue
            val exitCountry = extractString(obj, "ExitCountry") ?: ""
            val city = extractString(obj, "City") ?: ""
            val domain = extractString(obj, "Domain") ?: ""
            val features = extractInt(obj, "Features", 0)
            val score = extractDouble(obj, "Score", 99.0)

            // Grab the first online node entry inside "Servers": [...]
            val srvArrIdx = obj.indexOf("\"Servers\"")
            if (srvArrIdx < 0) continue
            val subStart = obj.indexOf('[', srvArrIdx)
            if (subStart < 0) continue
            val nodes = splitObjectsInArray(obj, subStart)
            val usableNode = nodes.firstOrNull { extractInt(it, "Status", 1) != 0 && !extractString(it, "X25519PublicKey").isNullOrBlank() }
                ?: nodes.firstOrNull { !extractString(it, "X25519PublicKey").isNullOrBlank() }
                ?: continue

            val entryIp = extractString(usableNode, "EntryIP") ?: continue
            val exitIp = extractString(usableNode, "ExitIP") ?: entryIp
            val pubKey = extractString(usableNode, "X25519PublicKey") ?: continue

            result.add(
                ProtonServer(
                    tag = "proton_${name.replace('#', '-').replace(' ', '_')}",
                    name = name,
                    countryCode = exitCountry.uppercase(Locale.US),
                    country = countryNameFor(exitCountry),
                    city = city.ifBlank { name },
                    entryIp = entryIp,
                    exitIp = exitIp,
                    publicKey = pubKey,
                    domain = domain,
                    loadPercent = load,
                    score = score,
                    tier = tier,
                    features = features,
                )
            )
        }
        return result.sortedWith(compareBy<ProtonServer>({ it.tier }, { it.score }, { it.loadPercent }))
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
        return m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\").replace("\\/", "/")
    }

    private fun extractInt(json: String, key: String, default: Int): Int {
        val m = Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(json) ?: return default
        return m.groupValues[1].toIntOrNull() ?: default
    }

    private fun extractDouble(json: String, key: String, default: Double): Double {
        val m = Regex("\"$key\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)").find(json) ?: return default
        return m.groupValues[1].toDoubleOrNull() ?: default
    }
}
