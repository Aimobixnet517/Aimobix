package io.aimobix.vpn

import io.aimobix.vpn.engine.EngineStartGate
import io.aimobix.vpn.engine.IranBypassProfile
import io.aimobix.vpn.engine.LanternEngine
import io.aimobix.vpn.engine.MethodRegistry
import io.aimobix.vpn.engine.SpeedConfigProfile
import io.aimobix.vpn.model.AppLanguage
import io.aimobix.vpn.model.ConnectionPhase
import io.aimobix.vpn.service.ConnectTrace
import io.aimobix.vpn.service.VpnStateBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AimobixUnitTest {

    @Test
    fun methodRegistry_startsWithLantern() {
        assertTrue(MethodRegistry.methods.isNotEmpty())
        assertEquals(LanternEngine.ID, MethodRegistry.methods.first().id)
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
}
