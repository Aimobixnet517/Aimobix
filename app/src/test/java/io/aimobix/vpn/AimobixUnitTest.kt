package io.aimobix.vpn

import io.aimobix.vpn.data.AdBlockRepository
import io.aimobix.vpn.engine.core.AdBlockRuleServer
import io.aimobix.vpn.engine.core.DnsConfigHelper
import io.aimobix.vpn.engine.core.EngineStartGate
import io.aimobix.vpn.engine.core.runAbandonable
import kotlinx.coroutines.withTimeout
import io.aimobix.vpn.engine.core.IranBypassProfile
import io.aimobix.vpn.engine.core.IranianAppsDetector
import io.aimobix.vpn.engine.lantern.LanternEngine
import io.aimobix.vpn.engine.lantern.LanternServers
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.dnsscanner.DnsPacketCodec
import io.aimobix.vpn.engine.dnsscanner.DnsSafetyChecker
import io.aimobix.vpn.engine.dnsscanner.DnsScannerEngine
import io.aimobix.vpn.engine.dnsscanner.XboxDomains
import io.aimobix.vpn.engine.proton.ProtonApiClient
import io.aimobix.vpn.engine.proton.ProtonConfigBuilder
import io.aimobix.vpn.engine.proton.ProtonEngine
import io.aimobix.vpn.engine.proton.ProtonProtocol
import io.aimobix.vpn.engine.proton.ProtonServer
import io.aimobix.vpn.engine.proton.ProtonSession
import io.aimobix.vpn.engine.proton.ProtonStealthRelay
import io.aimobix.vpn.engine.proton.rankProtonServersForConnection
import io.aimobix.vpn.engine.core.SpeedConfigProfile
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.model.DnsConfig
import io.aimobix.vpn.model.DnsMode
import io.aimobix.vpn.model.GlobalVpnPolicy
import io.aimobix.vpn.model.ProtonSettings
import io.aimobix.vpn.model.ServerProbeStatus
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import io.aimobix.vpn.ui.strings.AimobixLinks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AimobixUnitTest {

    @Test
    fun methodRegistry_startsWithAutoFullWalk() {
        assertTrue(MethodRegistry.methods.isNotEmpty())
        // Full auto leads the roster; Lantern stays right behind it.
        assertEquals(io.aimobix.vpn.engine.AutoEngine.ID, MethodRegistry.methods.first().id)
        assertEquals(LanternEngine.ID, MethodRegistry.methods[1].id)
        assertEquals("Lantern", MethodRegistry.descriptorFor(LanternEngine.ID).nameEn)
    }

    @Test
    fun appLanguage_defaultsToPersianRtl() {
        assertEquals(AppLanguage.FA, AppLanguage.fromCode(null))
        assertEquals(AppLanguage.FA, AppLanguage.fromCode("unknown"))
        assertTrue(AppLanguage.FA.isRtl)
        assertFalse(AppLanguage.EN.isRtl)
    }

    @Test
    fun vpnStateBus_emitsIpRefreshSignalOnConnectAndDisconnect() {
        val before = VpnStateBus.ipRefreshSignal.value
        VpnStateBus.setConnected(LanternEngine.ID, "Frankfurt — DE")
        assertEquals(ConnectionPhase.CONNECTED, VpnStateBus.state.value.phase)
        assertEquals(before + 1L, VpnStateBus.ipRefreshSignal.value)

        VpnStateBus.setDisconnected()
        assertEquals(ConnectionPhase.DISCONNECTED, VpnStateBus.state.value.phase)
        assertEquals(before + 2L, VpnStateBus.ipRefreshSignal.value)
    }

    @Test
    fun speedConfigProfile_sanitizesDnsServersAndMtu() {
        val cleaned = SpeedConfigProfile.sanitizeDnsServers(
            listOf("", "127.0.0.1", "::1", "fe80::1%wlan0", "fe80::2", "1.1.1.1", "1.1.1.1", "8.8.4.4")
        )
        assertEquals(listOf("1.1.1.1", "8.8.4.4"), cleaned)

        val fallback = SpeedConfigProfile.sanitizeDnsServers(listOf("127.0.0.53", "fe80::1%rmnet0"))
        assertEquals(SpeedConfigProfile.FALLBACK_DNS, fallback)

        assertEquals(SpeedConfigProfile.OPTIMAL_LOCAL_MTU, SpeedConfigProfile.resolveTunMtu(0))
        assertEquals(9000, SpeedConfigProfile.resolveTunMtu(9000))
        assertEquals(1420, SpeedConfigProfile.resolveTunMtu(1420))
        assertEquals("fa_IR", SpeedConfigProfile.resolveEngineLocale("en", "US", "Asia/Tehran"))
        assertEquals("fa_IR", SpeedConfigProfile.resolveEngineLocale("fa", "IR", "Asia/Tehran"))
        assertEquals("en_US", SpeedConfigProfile.resolveEngineLocale("en", "US", "Europe/Berlin"))
    }

    @Test
    fun speedConfigProfile_upgradeResetOnlyAfterUpdate() {
        assertFalse(SpeedConfigProfile.needsUpgradeReset(1000L, 1000L, Long.MIN_VALUE))
        assertTrue(SpeedConfigProfile.needsUpgradeReset(1000L, 2000L, 1000L))
        assertFalse(SpeedConfigProfile.needsUpgradeReset(1000L, 2000L, 2000L))
        assertEquals("11.0.1-beta.4", SpeedConfigProfile.resolveEngineClientVersion("v11.0.1-beta.4"))
        assertEquals("11.0.0", SpeedConfigProfile.resolveEngineClientVersion("11.0.0"))
        assertEquals("11.0.0", SpeedConfigProfile.resolveEngineClientVersion(""))
        assertEquals("11.0.0", SpeedConfigProfile.resolveEngineClientVersion("invalid"))
    }

    @Test
    fun engineStartGate_stopPreventsStalePublishAndRejectsDuplicateStart() = runBlocking {
        val gate = EngineStartGate(Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var stalePublished = false
        var duplicateDeclined: EngineStartGate.DeclineReason? = null

        val first = launch {
            gate.runStart { session ->
                entered.complete(Unit)
                release.await()
                stalePublished = session.publishIfCurrent { }
            }
        }
        entered.await()

        val secondAccepted = gate.runStart(
            onDeclined = { duplicateDeclined = it },
        ) { }
        assertFalse(secondAccepted)
        assertEquals(EngineStartGate.DeclineReason.BUSY, duplicateDeclined)

        var stopped = false
        val stopper = launch {
            gate.runStop { stopped = true }
        }
        release.complete(Unit)
        first.join()
        stopper.join()

        assertFalse(stalePublished)
        assertTrue(stopped)
    }

    @Test
    fun engineStartGate_nativeCallThatNeverReturnsDoesNotBlockStopOrTheNextStart() = runBlocking {
        val gate = EngineStartGate(Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            val first = launch {
                gate.runStart { session ->
                    session.executeWithDeadline(timeoutMs = 60_000L, onDeadline = {}) {
                        entered.complete(Unit)
                        release.await() // stands for a JNI call: cancellation cannot interrupt it
                    }
                }
            }
            entered.await()
            var stopped = false
            withTimeout(20_000L) { gate.runStop { stopped = true } }
            assertTrue(stopped)
            first.join()
            assertTrue(gate.runStart { })
            assertFalse(runAbandonable(200L) { release.await() })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun connectTraceRecordsCapsAndFormatsSteps() {
        ConnectTrace.clear()
        ConnectTrace.setWarmUpSummary("radiance=ready cachedConfig=false servers=0")
        ConnectTrace.startAttempt("Tap A")
        for (i in 1..45) {
            ConnectTrace.record("step-$i")
        }
        val list = ConnectTrace.entries.value
        assertEquals(36, list.size)
        assertTrue(list.last().endsWith("step-45"))
        assertTrue(list.first().contains("ms "))
        assertEquals("step-45", ConnectTrace.lastStep.value)
        assertTrue(ConnectTrace.formattedReport(includeLanternLogs = false).contains("step-45"))

        val tmpRoot = java.nio.file.Files.createTempDirectory("aimobix-trace-test").toFile()
        try {
            val logDir = java.io.File(tmpRoot, ".lantern/logs").apply { mkdirs() }
            java.io.File(logDir, "lantern.log").writeText(
                buildString {
                    appendLine("time=\"2026-12-15 23:26:20.000 UTC\" level=INFO msg=\"startup ok\"")
                    repeat(12) { idx ->
                        appendLine("time=\"2026-12-15 23:26:21.000 UTC\" level=ERROR msg=\"Failed to dial outbound/samizdat id=$idx: context deadline exceeded\"")
                    }
                    appendLine("time=\"2026-12-15 23:26:22.000 UTC\" level=WARN msg=\"kindling smart dialer timeout host=df.getiantem.org\"")
                    repeat(40) { idx ->
                        appendLine("time=\"2026-12-15 23:26:23.000 UTC\" level=INFO msg=\"inbound DNS packet from 10.10.1.1:$idx\" tag=inbound/tun[tun-in]")
                        appendLine("time=\"2026-12-15 23:26:23.000 UTC\" level=INFO msg=\"samizdat transport created transport=$idx took=290ms\" tag=outbound/samizdat[s1]")
                        appendLine("time=\"2026-12-15 23:26:23.000 UTC\" level=INFO msg=\"failed to search process: Connection owner not found\" tag=router")
                    }
                    appendLine("time=\"2026-12-15 23:26:24.000 UTC\" level=WARN msg=\"User-message fetch failed\" service=user_messages http_status=429")
                }
            )
            ConnectTrace.attachStorage(tmpRoot, tmpRoot)
            val highlights = ConnectTrace.refreshErrorDiagnostics()
            assertTrue(highlights.contains("lantern.log"))
            assertTrue(highlights.contains("err=12 warn=2"))
            assertTrue(highlights.contains("-- ERRORS --"))
            assertTrue(highlights.contains("(x12)"))
            assertTrue(highlights.contains("context deadline exceeded"))
            assertTrue(highlights.contains("-- WARNS --"))
            assertTrue(highlights.contains("df.getiantem.org"))
            assertTrue(highlights.contains("-- TRAFFIC --"))
            assertTrue(highlights.contains("samizdat transport created"))
            assertFalse(highlights.contains("Connection owner not found"))
            assertFalse(highlights.contains("user_messages"))
            assertFalse(highlights.contains("inbound DNS packet"))
        } finally {
            tmpRoot.deleteRecursively()
        }
        ConnectTrace.clear()
        assertTrue(ConnectTrace.entries.value.isEmpty())
        assertEquals("", ConnectTrace.errorDiagnostics.value)
    }

    @Test
    fun iranBypassProfile_usesValidCanonicalDomainRulesAndUniquePackages() {
        val suffixes = IranBypassProfile.DOMAIN_SUFFIXES
        assertTrue(suffixes.contains("*.ir"))
        assertTrue(suffixes.contains("digikala.com"))
        assertTrue(suffixes.contains("aparat.com"))
        assertTrue(suffixes.contains("blubank.com"))
        assertEquals(suffixes.size, suffixes.toSet().size)
        for (s in suffixes) {
            assertFalse("Leading dot rejected by Lantern core: $s", s.startsWith("."))
            assertFalse("Whitespace not allowed: $s", s.contains(' '))
            if (s.startsWith("*.")) {
                assertEquals("*.ir", s)
            }
        }
        assertEquals(".ir", IranBypassProfile.canonicalSuffix("*.ir"))
        assertEquals("digikala.com", IranBypassProfile.canonicalSuffix("digikala.com"))

        val missing = IranBypassProfile.missingSuffixes("""[".ir","digikala.com"]""")
        assertFalse(missing.contains("*.ir"))
        assertFalse(missing.contains("digikala.com"))
        assertTrue(missing.contains("aparat.com"))
        assertEquals(suffixes.size - 2, missing.size)

        val pkgs = IranBypassProfile.BYPASS_PACKAGES
        assertEquals(pkgs.size, pkgs.toSet().size)
        assertFalse(pkgs.contains("io.aimobix.vpn"))
        assertTrue(pkgs.contains("cab.snapp.passenger"))
        assertTrue(pkgs.contains("com.digikala"))
        assertTrue(pkgs.contains("ir.divar"))

        val enabledJson = IranBypassProfile.buildSplitTunnelJson(enabled = true)
        assertTrue(enabledJson.contains("\"version\":3"))
        assertTrue(enabledJson.contains("\"mode\":\"or\""))
        assertTrue(enabledJson.contains("disable.rule"))
        assertTrue(enabledJson.contains("\".ir\""))
        assertTrue(enabledJson.contains("\"digikala.com\""))
        assertTrue(IranBypassProfile.hasAllCanonicalSuffixes(enabledJson))
        assertFalse(IranBypassProfile.hasAllCanonicalSuffixes("""{"version":3,"rules":[]}"""))

        val disabledJson = IranBypassProfile.buildSplitTunnelJson(enabled = false)
        assertTrue(disabledJson.contains("\"mode\":\"and\""))
        assertTrue(IranBypassProfile.hasAllCanonicalSuffixes(disabledJson))
    }

    @Test
    fun lanternServers_parsesSortsFiltersAndFormatsFlags() {
        val sampleJson = """
            [
              {"tag":"auto","type":"selector","location":{"country":"Auto","country_code":"","city":""}},
              {"tag":"helper-1","type":"samizdat","location":{"country":"Germany","country_code":"DE","city":"Berlin"}},
              {"tag":"nl-ams-1","type":"samizdat","location":{"country":"Netherlands","country_code":"NL","city":"Amsterdam"},"outbound":{"server":"1.2.3.4"},"selection_history":{"last_success_delay_ms":520,"consecutive_failures":0}},
              {"tag":"de-fra-1","type":"vless","location":{"country":"Germany","country_code":"DE","city":"Frankfurt"},"outbound":{"server":"5.6.7.8"},"selection_history":{"last_success_delay_ms":145,"consecutive_failures":0}},
              {"tag":"us-nyc-1","type":"hysteria2","location":{"country":"United States","country_code":"US","city":"New York"},"endpoint":{"server":"9.9.9.9"},"selection_history":{"last_success_delay_ms":0,"consecutive_failures":3}},
              {"tag":"fr-par-1","type":"samizdat","location":{"country":"France","country_code":"FR","city":"Paris"}}
            ]
        """.trimIndent()

        val nodes = LanternServers.parseServersJson(sampleJson, selectedTag = "de-fra-1", isTesting = false)
        assertEquals(4, nodes.size)
        // Fastest online first -> slow online -> untested -> failed
        assertEquals("de-fra-1", nodes[0].tag)
        assertTrue(nodes[0].isSelected)
        assertEquals(ServerProbeStatus.ONLINE_FAST, nodes[0].status)
        assertEquals("5.6.7.8", nodes[0].serverHost)

        assertEquals("nl-ams-1", nodes[1].tag)
        assertEquals(ServerProbeStatus.ONLINE_SLOW, nodes[1].status)

        assertEquals("fr-par-1", nodes[2].tag)
        assertEquals(ServerProbeStatus.UNTESTED, nodes[2].status)

        assertEquals("us-nyc-1", nodes[3].tag)
        assertEquals(ServerProbeStatus.FAILED, nodes[3].status)
        assertEquals("9.9.9.9", nodes[3].serverHost)

        assertEquals(emptyList<String>(), LanternServers.parseServersJson("not-json").map { it.tag })
        assertEquals("🇩🇪", LanternServers.countryFlag("de"))
        assertEquals("🌐", LanternServers.countryFlag(""))
        assertEquals("🇩🇪 Frankfurt, Germany", LanternServers.formatLocationText("""{"tag":"de-fra-1","location":{"country":"Germany","country_code":"DE","city":"Frankfurt"}}"""))
        assertEquals("Frankfurt — DE", LanternServers.formatLocationText("Frankfurt — DE"))
    }

    @Test
    fun localizedMethodName_isStrictlySingleLanguageAndLinksMatch() {
        val lantern = MethodRegistry.descriptorFor(LanternEngine.ID)
        assertEquals("لنترن", lantern.localizedName(AppLanguage.FA))
        assertEquals("Lantern", lantern.localizedName(AppLanguage.EN))
        assertFalse(lantern.localizedName(AppLanguage.FA).contains("Lantern"))
        assertFalse(lantern.localizedName(AppLanguage.EN).contains("لنترن"))
        assertTrue(lantern.supportsConfigs)

        assertEquals("https://github.com/Aimobixnet517/Aimobix", AimobixLinks.GITHUB_URL)
        assertEquals("https://t.me/aimobix", AimobixLinks.TELEGRAM_URL)
        assertEquals("https://youtube.com/@aimobix", AimobixLinks.YOUTUBE_1_URL)
        assertEquals("https://youtube.com/@aimobixnet", AimobixLinks.YOUTUBE_2_URL)
        assertTrue(lantern.supportsMethodSettings)
    }

    @Test
    fun dnsConfigHelper_validatesSingleAndDualCustomEndpointsAndWirePackets() {
        assertTrue(DnsConfigHelper.isValidDotHost("dns.quad9.net"))
        assertTrue(DnsConfigHelper.isValidDotHost("tls://dns.adguard-dns.com:853"))
        assertFalse(DnsConfigHelper.isValidDotHost("not a host"))

        assertTrue(DnsConfigHelper.isValidDohUrl("https://1.1.1.1/dns-query"))
        assertFalse(DnsConfigHelper.isValidDohUrl("http://1.1.1.1/dns-query"))

        assertTrue(DnsConfigHelper.isValidIpv4("1.1.1.1"))
        assertFalse(DnsConfigHelper.isValidIpv4("999.1.1.1"))

        assertTrue(DnsConfigHelper.isValidIpv6("2606:4700:4700::1111"))
        assertFalse(DnsConfigHelper.isValidIpv6("not-ipv6"))

        // Single custom IPv4 DNS MUST be accepted without requiring Secondary.
        val singleV4 = DnsConfig(
            mode = DnsMode.IPV4,
            presetId = DnsConfigHelper.CUSTOM_ID_IPV4,
            customIpv4Primary = "9.9.9.9",
            customIpv4Secondary = "",
        )
        val (m, eps) = DnsConfigHelper.activeEndpoints(singleV4)
        assertEquals(DnsMode.IPV4, m)
        assertEquals(listOf("9.9.9.9"), eps)

        // Wire round-trip check
        val query = DnsConfigHelper.buildQueryPacket("example.com", DnsConfigHelper.QTYPE_A)
        assertEquals("example.com", DnsConfigHelper.extractQueryDomain(query))
        val nx = DnsConfigHelper.buildSyntheticResponse(query, DnsConfigHelper.RCODE_NXDOMAIN)
        val (rcode, ips) = DnsConfigHelper.parseResponseAddresses(nx)
        assertEquals(DnsConfigHelper.RCODE_NXDOMAIN, rcode)
        assertTrue(ips.isEmpty())
    }

    @Test
    fun iranianAppsDetector_matchesPersianEnglishAndExcludesGlobalApps() {
        assertTrue(IranianAppsDetector.isIranianApp("cab.snapp.passenger", "Snapp"))
        assertTrue(IranianAppsDetector.isIranianApp("com.example.shop", "دیجی‌کالا"))
        assertTrue(IranianAppsDetector.isIranianApp("ir.divar", "دیوار"))
        assertTrue(IranianAppsDetector.isIranianApp("com.example.bank", "بانک ملت"))
        assertFalse(IranianAppsDetector.isIranianApp("com.whatsapp", "WhatsApp"))
        assertFalse(IranianAppsDetector.isIranianApp("org.telegram.messenger", "Telegram"))
        assertFalse(IranianAppsDetector.isIranianApp("com.instagram.android", "Instagram"))
    }

    @Test
    fun adBlockRepository_parsesMultipleFormatsAndRespectsAllowlist() {
        assertEquals("ads.example.com", AdBlockRepository.parseBlocklistLine("0.0.0.0 ads.example.com"))
        assertEquals("track.foo.bar", AdBlockRepository.parseBlocklistLine("127.0.0.1 track.foo.bar # comment"))
        assertEquals("banner.net", AdBlockRepository.parseBlocklistLine("||banner.net^"))
        assertEquals(null, AdBlockRepository.parseBlocklistLine("# pure comment"))
        assertEquals(null, AdBlockRepository.parseBlocklistLine("0.0.0.0 localhost"))
        assertTrue(AdBlockRepository.isAllowlisted("github.com"))
        assertFalse(AdBlockRepository.isAllowlisted("doubleclick.net"))
    }

    @Test
    fun speedConfigProfile_resolveAutoMtuRespectsCarrierAndIpv6Headroom() {
        assertEquals(1440, SpeedConfigProfile.resolveAutoMtu(0, 1500, isCellular = false, hasIpv6 = false))
        assertEquals(1340, SpeedConfigProfile.resolveAutoMtu(0, 0, isCellular = true, hasIpv6 = false))
        assertEquals(1340, SpeedConfigProfile.resolveAutoMtu(0, 0, isCellular = true, hasIpv6 = true))
        assertEquals(1340, SpeedConfigProfile.resolveAutoMtu(1500, 1420, isCellular = true, hasIpv6 = true))
        assertEquals(1280, SpeedConfigProfile.resolveAutoMtu(1200, 1280, isCellular = true, hasIpv6 = true))
    }

    @Test
    fun adBlockRuleServer_patchesConfigJsonIdempotently() {
        val raw = """{"options":{"outbounds":[]},"smart_routing":[]}"""
        val added = AdBlockRuleServer.patchConfigJson(raw, true, "http://127.0.0.1:41957/adblock.json")!!
        assertTrue(added.contains("\"aimobix_adblock\""))
        assertTrue(added.contains("http://127.0.0.1:41957/adblock.json"))
        // Second identical patch is a no-op
        assertEquals(null, AdBlockRuleServer.patchConfigJson(added, true, "http://127.0.0.1:41957/adblock.json"))
        // Disabling removes only our entry
        val removed = AdBlockRuleServer.patchConfigJson(added, false, "")!!
        assertFalse(removed.contains("aimobix_adblock"))
        assertTrue(removed.contains("\"options\""))
    }

    @Test
    fun protonMethodAndConfigBuilder_workEndToEnd() {
        val proton = MethodRegistry.descriptorFor(ProtonEngine.ID)
        assertEquals("پروتون", proton.localizedName(AppLanguage.FA))
        assertEquals("Proton VPN", proton.localizedName(AppLanguage.EN))
        assertTrue(proton.supportsAuthWebView)
        assertTrue(proton.supportsConfigs)

        val logicals = """
            {"LogicalServers":[
              {"Name":"NL-FREE#1","ExitCountry":"NL","City":"Amsterdam","Load":42,"Score":1.2,"Tier":0,"Status":1,"Features":0,"Servers":[{"EntryIP":"185.159.156.1","ExitIP":"185.159.156.2","X25519PublicKey":"abcPubKey123=","Status":1}]},
              {"Name":"CH#10","ExitCountry":"CH","City":"Zurich","Load":89,"Score":2.0,"Tier":2,"Status":1,"Features":4,"Servers":[{"EntryIP":"185.159.157.1","ExitIP":"185.159.157.2","X25519PublicKey":"xyzPubKey456=","Status":1}]}
            ]}
        """.trimIndent()
        val all = ProtonConfigBuilder.parseLogicalsJson(logicals)
        assertEquals(2, all.size)
        val filtered = ProtonConfigBuilder.parseLogicalsJson(logicals, freeOnly = true, hideHighLoad = true)
        assertEquals(1, filtered.size)
        assertEquals("NL-FREE#1", filtered.first().name)

        val session = ProtonSession(uid = "u1", authToken = "t1", clientPrivateKey = "privKey=", clientPublicKey = "pubKey=")
        val policy = GlobalVpnPolicy(excludedPackages = setOf("cab.snapp.passenger"), protonSettings = ProtonSettings(persistentKeepaliveSec = 15))
        val wg = ProtonConfigBuilder.buildWireGuardConf(filtered.first(), session, policy, mtu = 1340, selfPackage = "io.aimobix.vpn")
        assertTrue(wg.contains("PrivateKey = privKey="))
        assertTrue(wg.contains("ExcludedApplications = cab.snapp.passenger"))
        assertTrue(wg.contains("PersistentKeepalive = 15"))
        assertTrue(wg.contains("MTU = 1340"))

        val ovpn = ProtonConfigBuilder.buildOpenVpnProfile(filtered.first(), ProtonSettings())
        assertTrue(ovpn.contains("remote 185.159.156.1 1194"))
        assertTrue(ovpn.contains("AES-256-GCM"))

        // Multi-protocol expansion: WireGuard + OpenVPN UDP + OpenVPN TCP per logical server!
        val expanded = ProtonConfigBuilder.expandAllProtocols(filtered)
        assertEquals(3, expanded.size)
        assertEquals(io.aimobix.vpn.engine.proton.ProtonProtocol.WIREGUARD, expanded[0].protocol)
        assertEquals(io.aimobix.vpn.engine.proton.ProtonProtocol.OPENVPN_UDP, expanded[1].protocol)
        assertEquals(io.aimobix.vpn.engine.proton.ProtonProtocol.OPENVPN_TCP, expanded[2].protocol)
        val wgItem = expanded[0].toConfigItem("", false)
        val udpItem = expanded[1].toConfigItem("", false)
        val tcpItem = expanded[2].toConfigItem("", false)
        assertTrue(wgItem.isConnectableInApp)
        assertTrue(udpItem.isConnectableInApp)
        assertTrue(tcpItem.isConnectableInApp)
        assertEquals("WireGuard", wgItem.protocolBadge)
        assertEquals("OpenVPN UDP", udpItem.protocolBadge)
        assertEquals("OpenVPN TCP", tcpItem.protocolBadge)

        // Real OpenVPN profile embeds live CA/TLS-crypt certs and TCP ports when protocol is TCP
        val certSession = session.copy(
            openVpnUsername = "ovpnUser+f2",
            openVpnPassword = "ovpnPassword123",
            ovpnCaCertPem = "-----BEGIN CERTIFICATE-----\nFAKECA==\n-----END CERTIFICATE-----",
            ovpnTlsCryptPem = "-----BEGIN OpenVPN Static key V1-----\nFAKEKEY\n-----END OpenVPN Static key V1-----",
        )
        val tcpProfile = ProtonConfigBuilder.buildOpenVpnProfile(expanded[2], ProtonSettings(netShieldLevel = 2), certSession)
        assertTrue(tcpProfile.contains("proto tcp-client"))
        assertTrue(tcpProfile.contains("remote 185.159.156.1 443"))
        assertTrue(tcpProfile.contains("<ca>"))
        assertTrue(tcpProfile.contains("FAKECA=="))
        assertTrue(tcpProfile.contains("<tls-crypt>"))
        assertTrue(tcpProfile.contains("FAKEKEY"))
        assertTrue(tcpProfile.contains("ovpnUser+f2"))

        // extractPemBlock & parseVpnInfoJson
        assertTrue(ProtonConfigBuilder.extractPemBlock(tcpProfile, "ca").contains("FAKECA=="))
        assertTrue(ProtonConfigBuilder.extractPemBlock(tcpProfile, "tls-crypt").contains("FAKEKEY"))
        val vpnInfo = ProtonConfigBuilder.parseVpnInfoJson(
            """{"VPN":{"Name":"realOvpnUser","Password":"realOvpnPass","MaxTier":2,"PlanName":"vpn2022"}}"""
        )!!
        assertEquals("realOvpnUser", vpnInfo.first)
        assertEquals("realOvpnPass", vpnInfo.second)
        assertEquals(2, vpnInfo.third)

        // Auto-detect imported .conf (WireGuard) and .ovpn (OpenVPN UDP / TCP)
        val wgSample = """
            [Interface]
            PrivateKey = myPriv=
            Address = 10.2.0.2/32
            [Peer]
            PublicKey = srvPub=
            Endpoint = 185.159.156.5:51820
        """.trimIndent()
        val parsedWg = ProtonConfigBuilder.parseCustomConfig("de-fra.conf", wgSample)!!
        assertEquals(io.aimobix.vpn.engine.proton.ProtonProtocol.WIREGUARD, parsedWg.protocol)
        assertEquals("185.159.156.5", parsedWg.entryIp)

        val ovpnTcpSample = """
            client
            proto tcp-client
            remote 185.159.158.9 443
            <ca>
            -----BEGIN CERTIFICATE-----
            TEST==
            -----END CERTIFICATE-----
            </ca>
        """.trimIndent()
        val parsedTcp = ProtonConfigBuilder.parseCustomConfig("ch-zurich-tcp.ovpn", ovpnTcpSample)!!
        assertEquals(io.aimobix.vpn.engine.proton.ProtonProtocol.OPENVPN_TCP, parsedTcp.protocol)
        assertEquals("185.159.158.9", parsedTcp.entryIp)
        assertEquals(listOf(443), parsedTcp.ports)
    }

    @Test
    fun dnsConfigHelper_includesAntiSanctionPresetsInIpv4Catalog() {
        val electro = DnsConfigHelper.presetById("ir_electro")!!
        assertEquals("78.157.42.100", electro.primary)
        val radar = DnsConfigHelper.presetById("ir_radar")!!
        assertEquals("10.202.10.10", radar.primary)
        assertTrue(DnsConfigHelper.presetsFor(DnsMode.IPV4).any { it.id == "ir_shecan" })
    }

    @Test
    fun lanternServers_groupsByLocationAndSeparatesNonLantern() {
        val raw = """
            [
              {"tag":"de-fra-1","type":"samizdat","is_lantern":true,"location":{"country":"Germany","country_code":"DE","city":"Frankfurt"},"selection_history":{"last_success_delay_ms":210,"consecutive_failures":0}},
              {"tag":"de-fra-2","type":"vless","is_lantern":true,"location":{"country":"Germany","country_code":"DE","city":"Frankfurt"},"selection_history":{"last_success_delay_ms":120,"consecutive_failures":0}},
              {"tag":"custom-node","type":"shadowsocks","is_lantern":false,"location":{"country":"Netherlands","country_code":"NL","city":"Amsterdam"}}
            ]
        """.trimIndent()
        val servers = LanternServers.parseServersJson(raw, selectedTag = "auto", isTesting = false)
        assertEquals(3, servers.size)
        val groups = LanternServers.groupByLocation(servers)
        val lanternGroups = groups.filter { it.isLanternGroup }
        val otherGroups = groups.filterNot { it.isLanternGroup }
        assertEquals(1, lanternGroups.size)
        assertEquals("de-fra-2", lanternGroups.first().bestServer.tag)
        assertEquals(2, lanternGroups.first().servers.size)
        assertEquals(1, otherGroups.size)
        assertEquals("custom-node", otherGroups.first().bestServer.tag)
    }

    @Test
    fun protonAutoConnectionRankingKeepsIpv6ServersInsideTheBackupWindow() {
        val fastIpv4 = ProtonServer(
            tag = "nl-v4",
            name = "NL-FREE#1",
            countryCode = "NL",
            country = "Netherlands",
            city = "Amsterdam",
            entryIp = "185.159.156.1",
            exitIp = "185.159.156.2",
            publicKey = "v4Key=",
            delayMs = 20,
        )
        val slowerIpv6 = ProtonServer(
            tag = "de-v6",
            name = "DE-FREE#1",
            countryCode = "DE",
            country = "Germany",
            city = "Frankfurt",
            entryIp = "185.159.156.9",
            entryIpv6 = "2a07:b944::106",
            exitIp = "185.159.156.10",
            publicKey = "v6Key=",
            delayMs = 250,
        )

        val autoOrder = rankProtonServersForConnection(
            servers = listOf(fastIpv4, slowerIpv6),
            ipMode = "auto",
            lastWorkingTag = fastIpv4.tag,
            preferredCountries = listOf("NL", "US", "DE"),
        )
        assertEquals(slowerIpv6.tag, autoOrder.first().tag)

        val ipv4Order = rankProtonServersForConnection(
            servers = listOf(fastIpv4, slowerIpv6),
            ipMode = "ipv4",
            lastWorkingTag = fastIpv4.tag,
            preferredCountries = listOf("NL", "US", "DE"),
        )
        assertEquals(fastIpv4.tag, ipv4Order.first().tag)
    }

    @Test
    fun protonStealth_parsesEntryIpv6AndWiresRealSettings() {
        val raw = """
            {"LogicalServers":[
              {
                "ID":"srv-v6",
                "Name":"NL-FREE#106",
                "EntryCountry":"NL",
                "ExitCountry":"NL",
                "City":"Amsterdam",
                "Domain":"node-nl.protonvpn.net",
                "Tier":0,
                "Features":0,
                "Load":25,
                "Score":1.2,
                "Status":1,
                "Servers":[
                  {"Status":1,"EntryIP":"185.159.156.1","ExitIP":"185.159.156.2","X25519PublicKey":"v4OnlyKey="},
                  {"Status":1,"EntryIP":"185.159.156.9","EntryIPv6":"2a07:b944::106","ExitIP":"185.159.156.10","X25519PublicKey":"v6ReadyKey="}
                ]
              }
            ]}
        """.trimIndent()
        val parsed = ProtonConfigBuilder.parseLogicalsJson(raw, freeOnly = true, hideHighLoad = true)
        assertEquals(1, parsed.size)
        // Must prefer the online physical machine that advertises EntryIPv6!
        assertEquals("2a07:b944::106", parsed[0].entryIpv6)
        assertEquals("185.159.156.9", parsed[0].entryIp)
        assertEquals("v6ReadyKey=", parsed[0].publicKey)
        assertTrue(parsed[0].toConfigItem("", false).protocolBadge.contains("IPv6"))

        val session = io.aimobix.vpn.engine.proton.ProtonSession(
            clientPrivateKey = "priv=",
            clientAddress = "10.2.0.2/32",
        )
        val settings = ProtonSettings(
            transportMode = "stealth",
            ipMode = "ipv6",
            allowLan = true,
            persistentKeepaliveSec = 0,
            netShieldLevel = 1,
            moderateNat = false,
            mtuOverride = 1280,
        )
        val policy = GlobalVpnPolicy(protonSettings = settings)
        val wg = ProtonConfigBuilder.buildWireGuardConf(
            server = parsed[0],
            session = session,
            policy = policy,
            mtu = 1280,
            endpointOverride = "127.0.0.1:43210",
        )
        assertTrue(wg.contains("Endpoint = 127.0.0.1:43210"))
        assertTrue(wg.contains("10.2.0.1/32"))
        assertFalse(wg.contains("0.0.0.0/0"))
        assertFalse(wg.contains("PersistentKeepalive"))
    }

    @Test
    fun protonVpnInfoParserIsStrictlyScopedAndSafe() {
        // Must ignore unrelated Name/Password fields outside "VPN" or inside nested objects.
        val tricky = """
            {
              "Code": 1000,
              "Name": "WRONG_OUTER_NAME",
              "User": { "Name": "user@example.com", "Password": "WRONG_USER_PASS" },
              "VPN": {
                "Nested": { "Name": "WRONG_NESTED_NAME", "Password": "WRONG_NESTED_PASS" },
                "PlanName": "free",
                "MaxTier": 2,
                "Name": "ab12CD34ef",
                "Password": "p@ss\\\"word\\\\123"
              },
              "Other": { "Name": "WRONG_AFTER_NAME" }
            }
        """.trimIndent()
        val parsed = ProtonConfigBuilder.parseVpnInfoJson(tricky)
        assertNotNull(parsed)
        assertEquals("ab12CD34ef", parsed!!.first)
        assertEquals("p@ss\\\"word\\\\123", parsed.second)
        assertEquals(2, parsed.third)

        // When VPN object lacks Name/Password, NEVER fall back to outer/email fields!
        val missingCreds = """
            {
              "Code": 1000,
              "Name": "WRONG_OUTER",
              "VPN": { "PlanName": "free", "MaxTier": 0 },
              "After": { "Name": "WRONG_AFTER", "Password": "WRONG" }
            }
        """.trimIndent()
        assertNull(ProtonConfigBuilder.parseVpnInfoJson(missingCreds))

        // Reject email-like values inside VPN.Name.
        val emailInName = """{"VPN":{"Name":"alice@proton.me","Password":"secret","MaxTier":0}}"""
        val emailParsed = ProtonConfigBuilder.parseVpnInfoJson(emailInName)
        assertNotNull(emailParsed)
        assertEquals("", emailParsed!!.first)
        assertEquals("secret", emailParsed.second)
    }

    @Test
    fun methodCapabilitiesEnforceRealEngineLimitations() {
        val lantern = MethodRegistry.engineFor(LanternEngine.ID).capabilities
        assertTrue(lantern.supportsCustomAdBlockList)
        assertTrue(lantern.supportsEncryptedDns)
        assertTrue(lantern.supportsSplitTunnel)

        val proton = MethodRegistry.engineFor(ProtonEngine.ID).capabilities
        assertFalse(proton.supportsCustomAdBlockList)
        assertFalse(proton.supportsEncryptedDns)
        assertTrue(proton.hasBuiltInAdFilter)
        assertTrue(proton.supportsSplitTunnel)

        // Proton WireGuard resolver must NOT pretend DoH/DoT URLs work — falls back to 10.2.0.1.
        val dohPolicy = GlobalVpnPolicy(
            dnsConfig = DnsConfig(mode = DnsMode.DOH, presetId = "cloudflare_doh")
        )
        assertEquals(listOf("10.2.0.1"), ProtonConfigBuilder.resolveDnsList(dohPolicy))

        // Numeric IPv4 DNS IS genuinely honored by Proton WireGuard.
        val ipv4Policy = GlobalVpnPolicy(
            dnsConfig = DnsConfig(mode = DnsMode.IPV4, presetId = "quad9_v4")
        )
        val ipv4Dns = ProtonConfigBuilder.resolveDnsList(ipv4Policy)
        assertTrue(ipv4Dns.isNotEmpty() && ipv4Dns.all { !it.startsWith("https://") && !it.startsWith("tls://") })
    }

    @Test
    fun protonWireGuardConfigPreventsIpv6LeakInBothLanModes() {
        val srv = ProtonServer(
            tag = "nl_wg_1",
            name = "NL-FREE#1",
            country = "Netherlands",
            countryCode = "NL",
            city = "Amsterdam",
            domain = "nl-01.example.net",
            entryIp = "198.51.100.10",
            entryIpv6 = "2001:db8::10",
            exitIp = "198.51.100.11",
            publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            protocol = ProtonProtocol.WIREGUARD,
            tier = 0,
            loadPercent = 20,
            ports = listOf(51820),
        )
        val session = ProtonSession(
            clientPrivateKey = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
            clientAddress = "10.2.0.2/32",
        )
        val noLan = ProtonConfigBuilder.buildWireGuardConf(
            srv, session, GlobalVpnPolicy(protonSettings = ProtonSettings(allowLan = false)), 1280
        )
        assertTrue("Full tunnel must route ::/0 to stop IPv6 leaks", noLan.contains("AllowedIPs = 0.0.0.0/0, ::/0"))

        val withLan = ProtonConfigBuilder.buildWireGuardConf(
            srv, session, GlobalVpnPolicy(protonSettings = ProtonSettings(allowLan = true)), 1280
        )
        assertTrue("Allow LAN mode must still route public IPv6 (2000::/3)", withLan.contains("2000::/3"))
        assertTrue("Allow LAN mode must keep Proton DNS inside VPN", withLan.contains("10.2.0.1/32"))
    }

    @Test
    fun tlsClientHelloFragmentsIntoTwoValidRfc8446Records() {
        val payload = ByteArray(120) { (it and 0xFF).toByte() }
        val record = ByteArray(5 + payload.size)
        record[0] = 0x16 // Handshake
        record[1] = 0x03 // TLS major
        record[2] = 0x01 // TLS 1.0 record layer header for ClientHello
        record[3] = ((payload.size ushr 8) and 0xFF).toByte()
        record[4] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, record, 5, payload.size)

        val split = ProtonStealthRelay.fragmentClientHelloToTwoRecords(record, splitOffset = 2)
        assertNotNull(split)
        val (r1, r2) = split!!
        assertEquals(0x16, r1[0].toInt() and 0xFF)
        assertEquals(0x03, r1[1].toInt() and 0xFF)
        assertEquals(2, ((r1[3].toInt() and 0xFF) shl 8) or (r1[4].toInt() and 0xFF))
        assertEquals(0x16, r2[0].toInt() and 0xFF)
        assertEquals(0x03, r2[1].toInt() and 0xFF)
        assertEquals(118, ((r2[3].toInt() and 0xFF) shl 8) or (r2[4].toInt() and 0xFF))

        val reassembled = r1.copyOfRange(5, r1.size) + r2.copyOfRange(5, r2.size)
        assertTrue("Reassembled ClientHello payload must be byte-identical", reassembled.contentEquals(payload))
    }

    @Test
    fun protonCertRequestIncludesAllRealFeatureFlags() {
        val json = ProtonApiClient.buildCertificateRequestJson(
            ed25519PublicPem = "-----BEGIN PUBLIC KEY-----\nTEST\n-----END PUBLIC KEY-----",
            deviceName = "Aimobix-Test",
            protonSettings = ProtonSettings(netShieldLevel = 2, moderateNat = true, vpnAccelerator = false),
        )
        assertTrue(json.contains("\"netshield-level\":2"))
        assertTrue(json.contains("\"randomized-nat\":true"))
        assertTrue(json.contains("\"SplitTCP\":false"))
    }

    @Test
    fun dnsPacketCodecRoundTripsAQueryAndParsesCompressedReply() {
        val q = DnsPacketCodec.buildQueryA("xsts.auth.xboxlive.com", 0x4242)
        assertEquals(0x42, q[0].toInt() and 0xFF)
        assertEquals(0x42, q[1].toInt() and 0xFF)
        // Build a synthetic RFC 1035 response echoing question + compressed pointer answer 20.119.0.10
        val answer = byteArrayOf(
            0xC0.toByte(), 0x0C, // pointer to question name
            0x00, 0x01, // TYPE A
            0x00, 0x01, // CLASS IN
            0x00, 0x00, 0x00, 0x3C, // TTL 60s
            0x00, 0x04, // RDLENGTH 4
            20, 119, 0, 10,
        )
        val resp = q.copyOf()
        resp[2] = 0x81.toByte() // QR=1, RD=1
        resp[3] = 0x80.toByte() // RA=1, RCODE=0
        resp[6] = 0x00; resp[7] = 0x01 // ANCOUNT=1
        val full = resp + answer

        val parsed = DnsPacketCodec.parseReply(full)
        assertNotNull(parsed)
        assertEquals(0x4242, parsed!!.transactionId)
        assertEquals(DnsPacketCodec.RCODE_NOERROR, parsed.rcode)
        assertEquals(listOf("20.119.0.10"), parsed.ipv4Answers)
    }

    @Test
    fun dnsSafetyCheckerRejectsHijacksAndAllowsCuratedAntiSanctionResolvers() {
        // ISP hijack sinkholes & bogons must NEVER pass as clean answers
        assertFalse(DnsSafetyChecker.isCleanAnswerIp("10.10.34.36"))
        assertFalse(DnsSafetyChecker.isCleanAnswerIp("10.10.34.34"))
        assertFalse(DnsSafetyChecker.isCleanAnswerIp("127.0.0.1"))
        assertFalse(DnsSafetyChecker.isCleanAnswerIp("0.0.0.0"))
        assertFalse(DnsSafetyChecker.isCleanAnswerIp("224.0.0.1"))
        assertTrue(DnsSafetyChecker.isCleanAnswerIp("20.119.0.10"))

        // Curated legitimate private-range Iranian anti-sanction resolvers ARE allowed to be queried
        assertTrue(DnsSafetyChecker.isValidResolverIp("10.202.10.10"))
        assertTrue(DnsSafetyChecker.isValidResolverIp("10.202.10.202"))
        assertTrue(DnsSafetyChecker.isValidResolverIp("178.22.122.100"))
        // Unknown private LAN / hijack resolver IPs MUST be rejected
        assertFalse(DnsSafetyChecker.isValidResolverIp("192.168.1.1"))
        assertFalse(DnsSafetyChecker.isValidResolverIp("10.10.34.36"))
        assertFalse(DnsSafetyChecker.isValidResolverIp("127.0.0.1"))

        // NXDOMAIN hijack detection
        val hijacked = DnsPacketCodec.DnsReply(1, DnsPacketCodec.RCODE_NOERROR, listOf("1.2.3.4"), true, false)
        val cleanNx = DnsPacketCodec.DnsReply(1, DnsPacketCodec.RCODE_NXDOMAIN, emptyList(), false, false)
        assertTrue(DnsSafetyChecker.isNxDomainHijacked(hijacked))
        assertFalse(DnsSafetyChecker.isNxDomainHijacked(cleanNx))
    }

    @Test
    fun dnsScannerUsesRealXboxConsoleEndpointsAndIsCompletelyIsolated() {
        assertTrue(XboxDomains.CORE_CONSOLE_ENDPOINTS.contains("user.auth.xboxlive.com"))
        assertTrue(XboxDomains.CORE_CONSOLE_ENDPOINTS.contains("xsts.auth.xboxlive.com"))
        assertTrue(XboxDomains.CORE_CONSOLE_ENDPOINTS.contains("licensing.mp.microsoft.com"))
        assertFalse("Must test real console endpoints, not just xbox.com", XboxDomains.CORE_CONSOLE_ENDPOINTS.contains("xbox.com"))

        // DNS Scanner is temporarily unregistered from MethodRegistry (user request);
        // the engine class stays in the tree but must not appear in the roster.
        assertTrue(
            "DNS Scanner must be absent from the registry",
            MethodRegistry.methods.none { it.id == DnsScannerEngine.ID },
        )
        assertEquals(
            "Unknown ids fall back to the first (Auto) engine",
            io.aimobix.vpn.engine.AutoEngine.ID,
            MethodRegistry.engineFor(DnsScannerEngine.ID).descriptor.id,
        )
        assertTrue(MethodRegistry.engineFor(LanternEngine.ID).capabilities.isVpnTunnel)
        assertTrue(MethodRegistry.engineFor(ProtonEngine.ID).capabilities.isVpnTunnel)
    }
}
